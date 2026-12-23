package com.connor.podcasts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.connor.podcasts.data.EpisodeState
import com.connor.podcasts.data.EpisodeStore
import com.connor.podcasts.data.LastPlayedStore
import com.connor.podcasts.data.QueueItem
import com.connor.podcasts.data.QueueStore
import com.connor.podcasts.data.SettingsStore
import com.connor.podcasts.net.SyncSnapshot
import com.connor.podcasts.sync.BeforePlayReconciler
import com.connor.podcasts.sync.PLAYER_DOC_ID
import com.connor.podcasts.sync.PlayerState
import com.connor.podcasts.sync.PlayerStateSync
import com.connor.podcasts.sync.ViewState
import com.connor.podcasts.sync.filterFromCanonical
import com.connor.podcasts.sync.isNewerTs
import com.connor.podcasts.sync.playerDocToState
import com.connor.podcasts.sync.playerStateToJson
import com.connor.podcasts.sync.sortFromCanonical
import com.connor.podcasts.sync.sortToCanonical
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayerStateSyncTest {

    private class FakeBackend : com.connor.podcasts.net.SyncBackend {
        var playerDoc: JSONObject? = null
        var pushedPlayer: MutableList<PlayerState> = mutableListOf()
        var failPlayerPut = false
        var epDocs: List<JSONObject> = emptyList()
        var subDocs: List<JSONObject> = emptyList()

        override suspend fun allDocs() = SyncSnapshot(subDocs, epDocs, playerDoc)
        override suspend fun putSub(sub: com.connor.podcasts.data.Subscription, device: String) = sub.updatedAt
        override suspend fun putEp(state: EpisodeState, device: String) = state.updatedAt
        override suspend fun putPlayer(state: PlayerState, device: String): String? {
            if (failPlayerPut) return null
            pushedPlayer.add(state)
            return state.updatedAt
        }
        override suspend fun fetchEpDoc(slug: String, guid: String): JSONObject? = null
        override suspend fun putEpsBulk(states: List<EpisodeState>, device: String) = states
    }

    private lateinit var context: Context
    private lateinit var queue: QueueStore
    private lateinit var lastPlayed: LastPlayedStore
    private lateinit var settings: SettingsStore
    private lateinit var episodes: EpisodeStore
    private lateinit var backend: FakeBackend
    private lateinit var playerSync: PlayerStateSync

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        queue = QueueStore(context)
        lastPlayed = LastPlayedStore(context)
        settings = SettingsStore(context)
        episodes = EpisodeStore(context)
        backend = FakeBackend()
        queue.onChanged = null
        settings.onPlayerStateChanged = null
    }

    /** Build the sync with App-style wiring (store mutations republish;
     *  PlayerStateSync suppresses the echo while it adopts remote state).
     *  Tests that pre-set local state BEFORE first contact build the sync
     *  afterwards, so the meta starts fresh, then call this to wire. */
    private fun newSync(): PlayerStateSync {
        val s = PlayerStateSync(
            context = context,
            api = backend,
            queue = queue,
            lastPlayed = lastPlayed,
            settings = settings,
            online = { true },
            deviceName = { "test-device" },
            scope = CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        )
        queue.onChanged = { s.onLocalChange() }
        settings.onPlayerStateChanged = { s.onLocalChange() }
        playerSync = s
        return s
    }

    // --- serialization ----------------------------------------------------

    private fun doc(
        queue: List<QueueItem> = listOf(QueueItem("s1", "g1"), QueueItem("s2", "g2")),
        current: QueueItem? = QueueItem("s1", "g1"),
        speed: Double = 1.5,
        newExcluded: List<String> = listOf("a", "b"),
        viewState: Map<String, ViewState> = mapOf("pod" to ViewState("all", "oldest")),
        updatedAt: String = "2026-11-21T10:00:00Z",
        device: String = "web"
    ) = JSONObject().apply {
        put("_id", PLAYER_DOC_ID)
        put("type", "player")
        put("queue", JSONArray().apply {
            for (q in queue) put(JSONObject().put("slug", q.slug).put("guid", q.guid))
        })
        put("current", current?.let {
            JSONObject().put("slug", it.slug).put("guid", it.guid)
        } ?: JSONObject.NULL)
        put("speed", speed)
        put("newExcluded", JSONArray().apply { newExcluded.forEach { put(it) } })
        put("viewState", JSONObject().apply {
            viewState.forEach { (slug, vs) ->
                put(slug, JSONObject().put("filter", vs.filter).put("sort", vs.sort))
            }
        })
        put("updatedAt", updatedAt)
        put("device", device)
    }

    @Test
    fun `doc round-trips through parse and build`() {
        val parsed = playerDocToState(doc())!!
        assertEquals(listOf(QueueItem("s1", "g1"), QueueItem("s2", "g2")), parsed.queue)
        assertEquals(QueueItem("s1", "g1"), parsed.current)
        assertEquals(1.5f, parsed.speed)
        assertEquals(setOf("a", "b"), parsed.newExcluded)
        assertEquals(mapOf("pod" to ViewState("all", "oldest")), parsed.viewState)
        assertEquals("2026-11-21T10:00:00Z", parsed.updatedAt)
        assertEquals("web", parsed.device)

        val built = playerStateToJson(parsed)
        val reparsed = playerDocToState(built.put("_id", PLAYER_DOC_ID))!!
        assertEquals(parsed, reparsed)
    }

    @Test
    fun `null current parses to null`() {
        val raw = doc(current = null)
        assertNull(playerDocToState(raw)!!.current)
        // built doc carries explicit JSON null for current
        assertEquals(
            JSONObject.NULL,
            playerStateToJson(playerDocToState(raw)!!).get("current")
        )
    }

    @Test
    fun `wrong type or missing updatedAt rejected`() {
        assertNull(playerDocToState(doc().put("type", "ep")))
        assertNull(playerDocToState(doc().apply { remove("updatedAt") }))
    }

    @Test
    fun `bad queue rows and blank slugs dropped`() {
        val raw = doc().put(
            "queue",
            JSONArray()
                .put(JSONObject().put("slug", "ok").put("guid", "g"))
                .put(JSONObject().put("slug", "").put("guid", "g"))
                .put("not-an-object")
        )
        assertEquals(listOf(QueueItem("ok", "g")), playerDocToState(raw)!!.queue)
    }

    // --- canonical translation --------------------------------------------

    @Test
    fun `sort translates between local null and feed`() {
        assertEquals("feed", sortToCanonical(null))
        assertEquals("newest", sortToCanonical("newest"))
        assertEquals(null, sortFromCanonical("feed"))
        assertEquals("oldest", sortFromCanonical("oldest"))
    }

    @Test
    fun `unknown canonical filter falls back to unplayed`() {
        assertEquals("unplayed", filterFromCanonical("bogus"))
        assertEquals("all", filterFromCanonical("all"))
    }

    // --- guard + adopt ------------------------------------------------------

    @Test
    fun `fresh device with no remote doc bootstraps local state`() = runBlocking {
        // local state first (no sync attached yet — meta still fresh)
        queue.addLast(QueueItem("s", "g"))
        settings.setPlaybackSpeed(1.75f)
        settings.setNewExcluded("pod-a", true)
        settings.setEpisodeFilter("pod-b", "all")
        val sync = newSync()

        sync.onPulled(null)

        assertEquals(1, backend.pushedPlayer.size)
        val pushed = backend.pushedPlayer[0]
        assertEquals(listOf(QueueItem("s", "g")), pushed.queue)
        assertEquals(1.75f, pushed.speed)
        assertEquals(setOf("pod-a"), pushed.newExcluded)
        assertEquals(mapOf("pod-b" to ViewState("all", "feed")), pushed.viewState)
        assertEquals("test-device", pushed.device)
    }

    @Test
    fun `fresh device with local state merges with a remote doc instead of overwriting it`() = runBlocking {
        // years of local state, then first contact with a shared doc
        queue.addLast(QueueItem("mine", "g1"))
        settings.setPlaybackSpeed(2f)
        val sync = newSync()
        // a seed doc arrives (web provisioned it before this device synced)
        backend.playerDoc = doc(queue = emptyList(), current = null, speed = 1.0)

        sync.onPulled(backend.playerDoc)

        // local queue/speed preserved, and the remote exclusions are
        // adopted (unioned), never overwritten by the local publish
        assertEquals(listOf(QueueItem("mine", "g1")), queue.items.value)
        assertEquals(2f, settings.playbackSpeed.value)
        assertEquals(setOf("a", "b"), settings.newExcluded.value)
        assertEquals(1, backend.pushedPlayer.size)
        val pushed = backend.pushedPlayer[0]
        assertEquals(listOf(QueueItem("mine", "g1")), pushed.queue)
        assertEquals(2f, pushed.speed)
        assertEquals(setOf("a", "b"), pushed.newExcluded)
    }

    @Test
    fun `reinstall adopts the remote exclusion set and does not clobber it`() = runBlocking {
        // The reinstall sequence: no local state at all, sync meta fresh,
        // and the server already carries a doc with hidden podcasts.
        val sync = newSync()
        backend.playerDoc = doc(newExcluded = listOf("pod-a", "pod-b"))

        sync.onPulled(backend.playerDoc)

        assertEquals(setOf("pod-a", "pod-b"), settings.newExcluded.value)
        // no publish may carry an exclusion set missing the remote slugs
        for (pushed in backend.pushedPlayer) {
            assertTrue(pushed.newExcluded.containsAll(setOf("pod-a", "pod-b")))
        }
    }

    @Test
    fun `first contact unions local and remote exclusion sets`() = runBlocking {
        // hidden on this device before sync was ever configured, and
        // hidden on another device: both hides survive first contact
        settings.setNewExcluded("local-pod", true)
        val sync = newSync()
        backend.playerDoc = doc(newExcluded = listOf("remote-pod"))

        sync.onPulled(backend.playerDoc)

        assertEquals(setOf("local-pod", "remote-pod"), settings.newExcluded.value)
        assertEquals(1, backend.pushedPlayer.size)
        assertEquals(setOf("local-pod", "remote-pod"), backend.pushedPlayer[0].newExcluded)
    }

    @Test
    fun `un-hide after the reinstall pull still publishes`() = runBlocking {
        val sync = newSync()
        backend.playerDoc = doc(newExcluded = listOf("pod-a", "pod-b"))
        sync.onPulled(backend.playerDoc)
        assertEquals(setOf("pod-a", "pod-b"), settings.newExcluded.value)
        backend.pushedPlayer.clear()

        settings.setNewExcluded("pod-a", false)
        sync.pushIfDirty()

        assertEquals(1, backend.pushedPlayer.size)
        assertEquals(setOf("pod-b"), backend.pushedPlayer[0].newExcluded)
    }

    @Test
    fun `first publish before any pull merges the server doc instead of overwriting it`() = runBlocking {
        // A local change lands before the first pull ever runs (the app
        // publishes dirty state on open): the publish must fetch and
        // merge the shared doc first, not overwrite it blind.
        val sync = newSync()
        backend.playerDoc = doc(newExcluded = listOf("pod-a", "pod-b"))
        settings.setNewExcluded("local-pod", true)

        assertTrue(sync.pushIfDirty())

        assertEquals(setOf("local-pod", "pod-a", "pod-b"), settings.newExcluded.value)
        assertEquals(1, backend.pushedPlayer.size)
        assertEquals(
            setOf("local-pod", "pod-a", "pod-b"),
            backend.pushedPlayer[0].newExcluded
        )
    }

    @Test
    fun `newer remote adopts wholesale`() = runBlocking {
        // device already synced once (not fresh)
        val sync = newSync()
        sync.onPulled(null) // bootstrap push sets lastSync
        backend.pushedPlayer.clear()

        queue.addLast(QueueItem("old", "g"))
        settings.setPlaybackSpeed(1f)
        backend.playerDoc = doc(updatedAt = "2030-01-01T12:00:00Z")

        sync.onPulled(backend.playerDoc)

        // remote queue replaces local wholesale (whole-doc LWW)
        assertEquals(listOf(QueueItem("s1", "g1"), QueueItem("s2", "g2")), queue.items.value)
        assertEquals(QueueItem("s1", "g1"), lastPlayed.get()?.let { QueueItem(it.slug, it.guid) })
        assertEquals(1.5f, settings.playbackSpeed.value)
        assertEquals(setOf("a", "b"), settings.newExcluded.value)
        assertEquals("all", settings.episodeFilter("pod"))
        assertEquals("oldest", settings.episodeSort("pod"))
        assertEquals("2030-01-01T12:00:00Z", playerSync.lastSync())
    }

    @Test
    fun `own push echo does not re-adopt`() = runBlocking {
        val sync = newSync()
        queue.addLast(QueueItem("s", "g"))
        sync.pushNow()
        assertEquals(1, backend.pushedPlayer.size)
        // pull back the exact doc we pushed (echo)
        backend.playerDoc = doc(updatedAt = backend.pushedPlayer[0].updatedAt)
        backend.pushedPlayer.clear()

        sync.onPulled(backend.playerDoc)

        // queue unchanged (same content, but crucially no publish loop)
        assertEquals(0, backend.pushedPlayer.size)
    }

    @Test
    fun `older remote loses to newer local write`() = runBlocking {
        val sync = newSync()
        sync.onPulled(null) // not fresh anymore
        backend.pushedPlayer.clear()
        settings.setPlaybackSpeed(2f) // local write stamps localUpdatedAt
        backend.playerDoc = doc(speed = 1.25, updatedAt = "2026-01-01T00:00:00Z")

        sync.onPulled(backend.playerDoc)

        assertEquals(2f, settings.playbackSpeed.value)
    }

    @Test
    fun `local change during adoption does not republish`() = runBlocking {
        val sync = newSync()
        sync.onPulled(null)
        backend.pushedPlayer.clear()
        backend.playerDoc = doc(updatedAt = "2030-01-01T12:00:00Z")
        sync.onPulled(backend.playerDoc)
        // adoption writes through the same setters; no echo push scheduled
        assertEquals(0, backend.pushedPlayer.size)
    }

    @Test
    fun `viewState adopt clears stale local picks (whole doc)`() {
        settings.setEpisodeFilter("kept", "all")
        settings.setEpisodeSort("kept", "newest")
        settings.setEpisodeFilter("stale", "played")
        settings.setEpisodeSort("stale", "oldest")

        settings.setViewStateAll(mapOf("kept" to ViewState("all", "newest")))

        assertEquals("all", settings.episodeFilter("kept"))
        assertEquals("newest", settings.episodeSort("kept"))
        assertEquals("unplayed", settings.episodeFilter("stale")) // back to default
        assertNull(settings.episodeSort("stale"))
    }

    @Test
    fun `feed sort adopt clears the local sort key`() {
        settings.setEpisodeSort("pod", "oldest")
        settings.setViewStateAll(mapOf("pod" to ViewState("unplayed", "feed")))
        assertNull(settings.episodeSort("pod"))
    }

    @Test
    fun `onLocalChange stamps dirty and push carries all fields`() = runBlocking {
        val sync = newSync()
        lastPlayed.set("s", "g") // pointer fires no callback; publish below
        queue.addNext(QueueItem("s", "g")) // wired store mutation
        assertEquals(0, backend.pushedPlayer.size) // debounce: not yet pushed
        sync.pushIfDirty()
        assertEquals(1, backend.pushedPlayer.size)
        assertEquals(listOf(QueueItem("s", "g")), backend.pushedPlayer[0].queue)
        assertEquals(QueueItem("s", "g"), backend.pushedPlayer[0].current) // pointer published
    }

    @Test
    fun `failed push stays dirty and retries`() = runBlocking {
        val sync = newSync()
        queue.addLast(QueueItem("s", "g"))
        backend.failPlayerPut = true
        assertFalse(sync.pushNow())
        backend.failPlayerPut = false
        assertTrue(sync.pushIfDirty())
        assertEquals(1, backend.pushedPlayer.size)
    }

    // --- timestamp helper ---------------------------------------------------

    @Test
    fun `timestamps compare across offset spellings`() {
        // same instant, different spelling: not newer
        assertFalse(isNewerTs("2026-11-21T11:00:00+01:00", "2026-11-21T10:00:00Z"))
        assertTrue(isNewerTs("2026-11-21T10:00:00.500Z", "2026-11-21T10:00:00Z"))
        // unparseable side falls back to string compare (old behavior)
        assertTrue(isNewerTs("b", "a"))
    }

    // --- before-play reconcile ----------------------------------------------

    private fun epDoc(positionMs: Long, updatedAt: String, device: String = "web") =
        JSONObject().apply {
            put("_id", "ep:s%09g")
            put("type", "ep"); put("slug", "s"); put("guid", "g")
            put("positionMs", positionMs); put("durationMs", 3600_000)
            put("speed", 1.0); put("finished", false)
            put("updatedAt", updatedAt); put("device", device)
        }

    @Test
    fun `before-play further newer remote jumps`() = runBlocking {
        episodes.adopt(EpisodeState(slug = "s", guid = "g", positionMs = 100, lastSync = "2026-01-01T00:00:00Z"))
        val reconciler = BeforePlayReconciler(episodes, { _, _ -> epDoc(5000, "2026-01-05T00:00:00Z") })

        val jump = reconciler.reconcile("s", "g")

        assertEquals(5000, jump!!.positionMs)
        assertEquals("web", jump.device)
        assertEquals(5000, episodes.get("s", "g")!!.positionMs)
        assertEquals("2026-01-05T00:00:00Z", episodes.get("s", "g")!!.lastSync)
    }

    @Test
    fun `before-play local further wins, no jump`() = runBlocking {
        episodes.adopt(EpisodeState(slug = "s", guid = "g", positionMs = 9000, lastSync = "2026-01-01T00:00:00Z"))
        val reconciler = BeforePlayReconciler(episodes, { _, _ -> epDoc(5000, "2026-01-05T00:00:00Z") })
        assertNull(reconciler.reconcile("s", "g"))
        assertEquals(9000, episodes.get("s", "g")!!.positionMs)
    }

    @Test
    fun `before-play own echo (not newer) does not jump`() = runBlocking {
        episodes.adopt(
            EpisodeState(
                slug = "s", guid = "g", positionMs = 100,
                lastSync = "2026-01-05T00:00:00Z"
            )
        )
        val reconciler = BeforePlayReconciler(episodes, { _, _ -> epDoc(5000, "2026-01-05T00:00:00Z") })
        assertNull(reconciler.reconcile("s", "g"))
    }

    @Test
    fun `before-play no local state, remote position jumps`() = runBlocking {
        val reconciler = BeforePlayReconciler(episodes, { _, _ -> epDoc(1234, "2026-01-05T00:00:00Z") })
        val jump = reconciler.reconcile("s", "g")
        assertEquals(1234, jump!!.positionMs)
        assertEquals(1234, episodes.get("s", "g")!!.positionMs)
    }

    @Test
    fun `before-play missing doc is a no-op`() = runBlocking {
        val reconciler = BeforePlayReconciler(episodes, { _, _ -> null })
        assertNull(reconciler.reconcile("s", "g"))
    }
}
