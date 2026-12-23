package com.connor.podcasts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.connor.podcasts.data.EpisodeState
import com.connor.podcasts.data.EpisodeStore
import com.connor.podcasts.data.Subscription
import com.connor.podcasts.data.nowIso
import com.connor.podcasts.sync.SyncEngine
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
        var snapshotError: String? = null

        override suspend fun allDocs() =
            com.connor.podcasts.net.SyncSnapshot(subDocs, epDocs, playerDoc, error = snapshotError)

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
    private lateinit var subsStore: com.connor.podcasts.data.SubsStore
    private lateinit var engine: SyncEngine
    private lateinit var backend: FakeBackend

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        episodes = EpisodeStore(context)
        subsStore = com.connor.podcasts.data.SubsStore(context)
        backend = FakeBackend()
        engine = SyncEngine(
            api = backend,
            subs = subsStore,
            episodes = episodes,
            online = { true },
            deviceName = { "test" }
        )
    }

    private fun remoteSubDoc(slug: String) = JSONObject().apply {
        put("_id", "sub:$slug")
        put("type", "sub"); put("slug", slug); put("title", slug)
        put("feedUrl", "https://example.com/$slug.xml"); put("source", "rss")
        put("addedAt", "2026-01-01T00:00:00Z"); put("updatedAt", "2026-01-01T00:00:00Z")
    }

    @Test
    fun `failed pull records the raw error and adopts nothing`() = runBlocking {
        backend.snapshotError = "Failed: HTTP 401 Unauthorized\n{\"error\":\"unauthorized\"}"
        backend.subDocs = listOf(remoteSubDoc("hidden-feed"))
        val r = engine.pull()
        assertEquals(backend.snapshotError, r.error)
        assertEquals(null, r.skippedReason)
        assertEquals(backend.snapshotError, engine.lastPullError.value)
        assertTrue(subsStore.live().isEmpty())
    }

    @Test
    fun `successful pull adopts subs and clears a recorded error`() = runBlocking {
        backend.snapshotError = "Failed: HTTP 500 Server Error\nboom"
        engine.pull()
        assertEquals(backend.snapshotError, engine.lastPullError.value)
        backend.snapshotError = null
        backend.subDocs = listOf(remoteSubDoc("adopted-feed"))
        val r = engine.pull()
        assertEquals(null, r.error)
        assertEquals(null, r.skippedReason)
        assertEquals(null, engine.lastPullError.value)
        assertEquals(listOf("adopted-feed"), subsStore.live().map { it.slug })
    }

    @Test
    fun `skipped pull reports why and never reads as success`() = runBlocking {
        // The 2026-12-22 zero-subscriptions bug: pull() returned null both
        // for "merged clean" and for "skipped by a gate", so a device with
        // sync silently disabled (a stale device-global test flag) showed
        // "Sync pull: OK" in the settings import while adopting nothing —
        // with no error anywhere, probes passing, and zero requests sent.
        // A skipped pull must name its gate.
        backend.subDocs = listOf(remoteSubDoc("never-adopted"))
        val gated = SyncEngine(
            api = backend,
            subs = subsStore,
            episodes = episodes,
            online = { false },
            deviceName = { "test" },
            offlineReason = { "sync disabled by the podcasts_disable_sync test flag (e2e builds only)" }
        )
        val r = gated.pull()
        assertEquals(null, r.error)
        assertEquals(
            "sync disabled by the podcasts_disable_sync test flag (e2e builds only)",
            r.skippedReason
        )
        // Nothing adopted, and a skip is not an error: the store and the
        // error surface both stay clean.
        assertTrue(subsStore.live().isEmpty())
        assertEquals(null, gated.lastPullError.value)
    }

    @Test
    fun `skipped pull without a named reason falls back to the generic wording`() = runBlocking {
        val gated = SyncEngine(
            api = backend,
            subs = subsStore,
            episodes = episodes,
            online = { false },
            deviceName = { "test" }
        )
        assertEquals("sync offline", gated.pull().skippedReason)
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

    @Test
    fun `pull waits for the states load so a slow parse cannot adopt over local state`() = runBlocking {
        // The app-open pull races the store's background parse. Against an
        // unparsed store every doc reads as "never played here" and is
        // adopted; the store's merge then lets that pre-load adopt win over
        // the persisted local state (v306 bench: "adopted 4995").
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = ctx.getSharedPreferences("episodes", Context.MODE_PRIVATE)
        // Let the @Before store finish its own empty persist before seeding.
        withTimeout(5_000) { while (prefs.getString("states", null) != "[]") delay(10) }
        prefs.edit().putString(
            "states",
            """[{"slug":"s","guid":"g1","positionMs":900,"durationMs":1000,"speed":1.0,"finished":true,"updatedAt":"2026-01-02T00:00:00Z","lastSync":"2026-01-02T00:00:00Z"}]"""
        ).commit()
        val store = EpisodeStore(ctx) // parses on its own thread; NOT waited for
        backend.epDocs = listOf(remoteDoc("s", "g1", 0, "2026-01-01T00:00:00Z"))
        val engine = SyncEngine(api = backend, subs = com.connor.podcasts.data.SubsStore(ctx), episodes = store,
            online = { true }, deviceName = { "test" })
        engine.pull()
        assertTrue("local finished mark survived the pull", store.get("s", "g1")!!.finished)
        assertEquals(900L, store.get("s", "g1")!!.positionMs)
    }

    @Test
    fun `a pull adopts a whole history in one states emission`() = runBlocking {
        // The 2026-11-27 shape: 1,729 migration docs this device never had.
        // One emission per adopted state restarted the New inbox build per
        // doc (v306 OOM); the batch must land as ONE change.
        backend.epDocs = (1..1_729).map { remoteDoc("s", "g$it", it.toLong(), "2026-09-15T00:00:00Z") }
        var emissions = 0
        // Undispatched + unconfined: the collector counts inline, on the
        // thread that emits, so no emission hides behind runBlocking's loop.
        val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            episodes.states.collect { emissions++ }
        }
        engine.pull()
        collector.cancel()
        assertEquals(1_729, episodes.all().count { it.slug == "s" })
        assertEquals("1 emission for the whole pull (plus the collector's initial value)", 2, emissions)
    }
}
