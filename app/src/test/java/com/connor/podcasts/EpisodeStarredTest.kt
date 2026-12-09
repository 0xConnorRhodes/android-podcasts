package com.connor.podcasts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.connor.podcasts.data.EpisodeState
import com.connor.podcasts.data.EpisodeStore
import com.connor.podcasts.data.SubsStore
import com.connor.podcasts.data.episodeStateFromJson
import com.connor.podcasts.data.toJson
import com.connor.podcasts.net.epDocToState
import com.connor.podcasts.net.SyncSnapshot
import com.connor.podcasts.sync.SyncEngine
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The starred flag's sync contract: it rides the ep doc like `finished`
 * (JSON codecs, doc decode, push body), and a star/unstar from another
 * device adopts through the pull's reconcile guard WITHOUT rewinding the
 * playhead — the guard that keeps a star push from a device that never
 * played the episode (positionMs 0) from clobbering the listening
 * device's position.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EpisodeStarredTest {

    private class FakeBackend(vararg pairs: JSONObject) : com.connor.podcasts.net.SyncBackend {
        var epDocs: List<JSONObject> = pairs.toList()
        var pushedEp: MutableList<EpisodeState> = mutableListOf()
        override suspend fun allDocs() = SyncSnapshot(emptyList(), epDocs, null)
        override suspend fun putSub(
            sub: com.connor.podcasts.data.Subscription,
            device: String
        ): String? = null
        override suspend fun putEp(state: EpisodeState, device: String): String? {
            pushedEp.add(state); return state.updatedAt
        }
        override suspend fun putPlayer(
            state: com.connor.podcasts.sync.PlayerState,
            device: String
        ): String? = null
        override suspend fun fetchEpDoc(slug: String, guid: String): JSONObject? = null
        override suspend fun putEpsBulk(
            states: List<EpisodeState>,
            device: String
        ): List<EpisodeState>? = states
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
            subs = SubsStore(context),
            episodes = episodes,
            online = { true },
            deviceName = { "test" }
        )
    }

    /** Crafted local state; update() would stamp nowIso but these tests
     *  need explicit timestamps to drive the updatedAt/lastSync guards. */
    private fun crafted(
        slug: String,
        guid: String,
        positionMs: Long,
        updatedAt: String,
        lastSync: String = "",
        starred: Boolean = false
    ) = EpisodeState(
        slug = slug, guid = guid, positionMs = positionMs, durationMs = 1000,
        updatedAt = updatedAt, lastSync = lastSync, starred = starred
    )

    private fun remoteDoc(
        slug: String,
        guid: String,
        positionMs: Long,
        updatedAt: String,
        starred: Boolean? = null
    ) = JSONObject().apply {
        put("_id", "ep:${slug}_$guid")
        put("type", "ep"); put("slug", slug); put("guid", guid)
        put("positionMs", positionMs); put("durationMs", 1000)
        put("speed", 1.0); put("finished", false)
        put("device", "other"); put("updatedAt", updatedAt)
        if (starred != null) put("starred", starred)
    }

    // --- codecs ---

    @Test
    fun `state json round trips starred`() {
        val s = crafted("s", "g", 10, "2026-01-01T00:00:00Z", starred = true)
        val back = episodeStateFromJson(s.toJson())
        assertTrue(back.starred)
    }

    @Test
    fun `unstarred state json omits the field and reads back false`() {
        val s = crafted("s", "g", 10, "2026-01-01T00:00:00Z", starred = false)
        assertFalse(s.toJson().has("starred"))
        assertFalse(episodeStateFromJson(s.toJson()).starred)
    }

    @Test
    fun `ep doc decode reads starred and defaults to false when absent`() {
        assertTrue(epDocToState(remoteDoc("s", "g", 5, "2026-01-01T00:00:00Z", starred = true))!!.starred)
        assertFalse(epDocToState(remoteDoc("s", "g", 5, "2026-01-01T00:00:00Z"))!!.starred)
    }

    // --- push path: the update-and-push shape callers use ---

    @Test
    fun `toggle star updates the store and pushes the starred state`() = runBlocking {
        val st = episodes.update("s", "g") { it.copy(starred = true) }
        assertTrue(st.starred)
        assertEquals(st.updatedAt, engine.pushEp(st))
        assertTrue(backend.pushedEp.single().starred)
        assertTrue(episodes.get("s", "g")!!.starred)
    }

    // --- pull path: stars cross devices through the reconcile guard ---

    @Test
    fun `newer remote star adopts without rewinding the playhead`() = runBlocking {
        // this device is halfway through; another device (never played the
        // episode, positionMs 0) starred it, later
        episodes.adopt(crafted("s", "g1", 600_000, "2026-01-01T00:00:00Z"))
        engine.pushEp(episodes.get("s", "g1")!!) // lastSync = 2026-01-01
        backend.epDocs = listOf(remoteDoc("s", "g1", 0, "2026-01-05T00:00:00Z", starred = true))

        engine.pull()

        val local = episodes.get("s", "g1")!!
        assertTrue(local.starred)
        assertEquals(600_000, local.positionMs)
        assertEquals("2026-01-05T00:00:00Z", local.lastSync)
    }

    @Test
    fun `newer remote unstar adopts`() = runBlocking {
        episodes.adopt(crafted("s", "g1", 100, "2026-01-01T00:00:00Z", starred = true))
        engine.pushEp(episodes.get("s", "g1")!!)
        backend.epDocs = listOf(remoteDoc("s", "g1", 100, "2026-01-05T00:00:00Z", starred = false))

        engine.pull()

        assertFalse(episodes.get("s", "g1")!!.starred)
    }

    @Test
    fun `stale remote does not clear a local star`() = runBlocking {
        episodes.adopt(crafted("s", "g1", 100, "2026-01-05T00:00:00Z", starred = true))
        engine.pushEp(episodes.get("s", "g1")!!)
        backend.epDocs = listOf(remoteDoc("s", "g1", 100, "2026-01-02T00:00:00Z"))

        engine.pull()

        assertTrue(episodes.get("s", "g1")!!.starred)
    }

    @Test
    fun `own push of a star never reads as newer remote`() = runBlocking {
        episodes.adopt(crafted("s", "g1", 500, "2026-01-02T00:00:00Z", starred = true))
        val at = engine.pushEp(episodes.get("s", "g1")!!)
        assertEquals("2026-01-02T00:00:00Z", at)
        backend.epDocs = listOf(remoteDoc("s", "g1", 500, "2026-01-02T00:00:00Z", starred = true))

        engine.pull()

        val local = episodes.get("s", "g1")!!
        assertTrue(local.starred)
        assertEquals(500, local.positionMs)
    }

    @Test
    fun `never-played episode with a remote star adopts as-is`() = runBlocking {
        assertNull(episodes.get("s", "g2"))
        backend.epDocs = listOf(remoteDoc("s", "g2", 42_000, "2026-01-05T00:00:00Z", starred = true))

        engine.pull()

        val local = episodes.get("s", "g2")!!
        assertTrue(local.starred)
        assertEquals(42_000, local.positionMs)
    }
}
