package com.connor.podcasts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.connor.podcasts.data.EpisodeState
import com.connor.podcasts.data.EpisodeStore
import com.connor.podcasts.data.Subscription
import com.connor.podcasts.data.nowIso
import com.connor.podcasts.sync.SyncEngine
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The reconcile guard: own pushes must never read as "newer remote" (the v1
 * podcast_player data-loss bug), genuinely-newer remote states win, stale
 * remotes lose, and local offline progress flushes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncEngineTest {

    private class FakeBackend(vararg pairs: JSONObject) : com.connor.podcasts.net.SyncBackend {
        var epDocs: List<JSONObject> = pairs.toList()
        var subDocs: List<JSONObject> = emptyList()
        var playerDoc: JSONObject? = null
        var pushedEp: MutableList<EpisodeState> = mutableListOf()
        var pushedSub: MutableList<Subscription> = mutableListOf()
        var pushedPlayer: MutableList<com.connor.podcasts.sync.PlayerState> = mutableListOf()
        var failPuts = false

        override suspend fun allDocs() = com.connor.podcasts.net.SyncSnapshot(subDocs, epDocs, playerDoc)

        override suspend fun putSub(sub: Subscription, device: String): String? {
            if (failPuts) return null
            pushedSub.add(sub); return sub.updatedAt
        }

        override suspend fun putEp(state: EpisodeState, device: String): String? {
            if (failPuts) return null
            pushedEp.add(state); return state.updatedAt
        }

        override suspend fun putPlayer(
            state: com.connor.podcasts.sync.PlayerState,
            device: String
        ): String? {
            if (failPuts) return null
            pushedPlayer.add(state); return state.updatedAt
        }

        /** slug\tguid -> doc, for the before-play reconcile's targeted GET. */
        var epDocById: Map<String, JSONObject> = emptyMap()

        override suspend fun fetchEpDoc(slug: String, guid: String): JSONObject? {
            if (failPuts) return null
            return epDocById["$slug\t$guid"]
        }

        var failBulk = false
        /** null = commit everything; non-null = only these guids commit. */
        var bulkCommitOnly: Set<String>? = null

        override suspend fun putEpsBulk(
            states: List<EpisodeState>,
            device: String
        ): List<EpisodeState>? {
            if (failBulk) return null
            return bulkCommitOnly?.let { only -> states.filter { it.guid in only } } ?: states
        }
    }

    private lateinit var episodes: EpisodeStore
    private lateinit var engine: SyncEngine
    private lateinit var backend: FakeBackend

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        episodes = EpisodeStore(context)
        backend = FakeBackend()
        engine = SyncEngine(
            api = backend,
            subs = com.connor.podcasts.data.SubsStore(context),
            episodes = episodes,
            online = { true },
            deviceName = { "test" }
        )
    }

    private fun remoteDoc(slug: String, guid: String, positionMs: Long, updatedAt: String) =
        JSONObject().apply {
            put("_id", "ep:${slug}_$guid")
            put("type", "ep"); put("slug", slug); put("guid", guid)
            put("positionMs", positionMs); put("durationMs", 1000)
            put("speed", 1.0); put("finished", false)
            put("device", "emacs"); put("updatedAt", updatedAt)
        }

    /** Crafted local state (update() would stamp nowIso; we need explicit
     *  timestamps to drive the updatedAt/lastSync comparisons). */
    private fun crafted(slug: String, guid: String, positionMs: Long, updatedAt: String, lastSync: String = "") =
        EpisodeState(slug = slug, guid = guid, positionMs = positionMs,
            durationMs = 1000, updatedAt = updatedAt, lastSync = lastSync)

    @Test
    fun `own push never reads as newer remote`() = runBlocking {
        // play locally, push, then pull back the exact doc we pushed
        episodes.adopt(crafted("s", "g1", 500, "2026-01-02T00:00:00Z"))
        val state = episodes.get("s", "g1")!!
        val at = engine.pushEp(state)
        assertEquals("2026-01-02T00:00:00Z", at)
        backend.epDocs = listOf(remoteDoc("s", "g1", 500, "2026-01-02T00:00:00Z"))

        engine.pull()

        // position must NOT be rewound — remote was our own push
        assertEquals(500, episodes.get("s", "g1")!!.positionMs)
    }

    @Test
    fun `genuinely newer remote wins`() = runBlocking {
        episodes.adopt(crafted("s", "g1", 100, "2026-01-01T00:00:00Z"))
        engine.pushEp(episodes.get("s", "g1")!!) // lastSync = 2026-01-01

        // emacs played further, later
        backend.epDocs = listOf(remoteDoc("s", "g1", 900, "2026-01-05T00:00:00Z"))
        engine.pull()

        assertEquals(900, episodes.get("s", "g1")!!.positionMs)
        assertEquals("2026-01-05T00:00:00Z", episodes.get("s", "g1")!!.lastSync)
    }

    @Test
    fun `newer but behind remote does not rewind further local position`() = runBlocking {
        // this device listened to 900, pushed; another device (web) paused
        // at 200 with a NEWER timestamp
        episodes.adopt(crafted("s", "g1", 900, "2026-01-01T00:00:00Z"))
        engine.pushEp(episodes.get("s", "g1")!!) // lastSync = 2026-01-01
        backend.epDocs = listOf(remoteDoc("s", "g1", 200, "2026-01-05T00:00:00Z"))

        engine.pull()

        assertEquals(900, episodes.get("s", "g1")!!.positionMs)
    }

    @Test
    fun `equal remote position adopts (duration refresh, timestamp guard intact)`() = runBlocking {
        episodes.adopt(crafted("s", "g1", 500, "2026-01-01T00:00:00Z", lastSync = "2026-01-01T00:00:00Z"))
        backend.epDocs = listOf(
            remoteDoc("s", "g1", 500, "2026-01-05T00:00:00Z").put("durationMs", 4321)
        )
        engine.pull()
        assertEquals(500, episodes.get("s", "g1")!!.positionMs)
        assertEquals(4321, episodes.get("s", "g1")!!.durationMs)
    }

    @Test
    fun `stale remote loses to local`() = runBlocking {
        episodes.adopt(crafted("s", "g1", 700, "2026-01-05T00:00:00Z"))
        engine.pushEp(episodes.get("s", "g1")!!)

        backend.epDocs = listOf(remoteDoc("s", "g1", 200, "2026-01-02T00:00:00Z"))
        engine.pull()

        assertEquals(700, episodes.get("s", "g1")!!.positionMs)
    }

    @Test
    fun `remote only seen here is adopted`() = runBlocking {
        backend.epDocs = listOf(remoteDoc("s", "new", 12345, "2026-01-03T00:00:00Z"))
        engine.pull()
        val adopted = episodes.get("s", "new")!!
        assertEquals(12345, adopted.positionMs)
        assertEquals("2026-01-03T00:00:00Z", adopted.lastSync)
    }

    @Test
    fun `offline progress flushes`() = runBlocking {
        episodes.update("s", "g1") {
            it.copy(positionMs = 42, updatedAt = "2026-01-04T00:00:00Z")
        }
        engine.flushOutdated()
        assertEquals(1, backend.pushedEp.size)
        assertEquals(42, backend.pushedEp[0].positionMs)

        // after a successful flush the state is no longer dirty
        backend.pushedEp.clear()
        engine.flushOutdated()
        assertTrue(backend.pushedEp.isEmpty())
    }

    @Test
    fun `bulk push records lastSync only for committed states`() = runBlocking {
        episodes.adopt(crafted("s", "g1", 100, "2026-01-01T00:00:00Z"))
        episodes.adopt(crafted("s", "g2", 200, "2026-01-02T00:00:00Z"))
        val states = listOf(episodes.get("s", "g1")!!, episodes.get("s", "g2")!!)

        // Transport failure: nothing committed, nothing marked as synced.
        backend.failBulk = true
        assertEquals(0, engine.pushEpsBulk(states))
        assertEquals("", episodes.get("s", "g1")!!.lastSync)
        assertEquals("", episodes.get("s", "g2")!!.lastSync)

        // Partial commit: only g1's lastSync moves (g2 stays dirty so
        // flushOutdated retries it).
        backend.failBulk = false
        backend.bulkCommitOnly = setOf("g1")
        assertEquals(1, engine.pushEpsBulk(states))
        assertEquals("2026-01-01T00:00:00Z", episodes.get("s", "g1")!!.lastSync)
        assertEquals("", episodes.get("s", "g2")!!.lastSync)
    }

    @Test
    fun `failed push keeps state dirty`() = runBlocking {
        episodes.update("s", "g1") {
            it.copy(positionMs = 42, updatedAt = "2026-01-04T00:00:00Z")
        }
        backend.failPuts = true
        engine.flushOutdated()
        backend.failPuts = false
        engine.flushOutdated()
        assertEquals(1, backend.pushedEp.size)
        assertFalse(episodes.get("s", "g1")!!.lastSync.isEmpty())
    }
}
