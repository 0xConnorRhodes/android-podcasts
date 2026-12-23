package com.connor.podcasts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.connor.podcasts.data.EpisodeState
import com.connor.podcasts.data.FolderStore
import com.connor.podcasts.data.PodcastFolder
import com.connor.podcasts.data.Subscription
import com.connor.podcasts.net.SyncBackend
import com.connor.podcasts.net.SyncSnapshot
import com.connor.podcasts.sync.FolderStateSync
import com.connor.podcasts.sync.FolderSyncState
import com.connor.podcasts.sync.PlayerState
import com.connor.podcasts.sync.folderDocToState
import com.connor.podcasts.sync.folderStateToJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FolderStateSyncTest {

    private class FakeBackend : SyncBackend {
        val pushedFolders = mutableListOf<FolderSyncState>()
        override suspend fun allDocs() = SyncSnapshot(emptyList(), emptyList(), null)
        override suspend fun putSub(sub: Subscription, device: String) = sub.updatedAt
        override suspend fun putEp(state: EpisodeState, device: String) = state.updatedAt
        override suspend fun putPlayer(state: PlayerState, device: String) = state.updatedAt
        override suspend fun putFolders(state: FolderSyncState, device: String): String? {
            pushedFolders.add(state)
            return state.updatedAt
        }
        override suspend fun fetchEpDoc(slug: String, guid: String): JSONObject? = null
        override suspend fun putEpsBulk(states: List<EpisodeState>, device: String) = states
    }

    private lateinit var context: Context
    private lateinit var folders: FolderStore
    private lateinit var backend: FakeBackend
    private lateinit var sync: FolderStateSync

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        // Clear any folder state a previous test in this sandbox persisted.
        context.getSharedPreferences("folders", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("folder_sync_meta", Context.MODE_PRIVATE).edit().clear().commit()
        folders = FolderStore(context)
        backend = FakeBackend()
        sync = FolderStateSync(
            context = context,
            api = backend,
            folders = folders,
            online = { true },
            deviceName = { "test-device" },
            scope = CoroutineScope(Dispatchers.Unconfined)
        )
        folders.onChanged = { sync.onLocalChange() }
    }

    private fun remoteDoc(state: FolderStore.State, updatedAt: Instant): JSONObject =
        folderStateToJson(FolderSyncState(state, updatedAt.toString(), "other-device"))
            .put("_id", "folders:state")

    private fun remoteState(): FolderStore.State = FolderStore.State(
        folders = listOf(PodcastFolder("r1", "Remote One"), PodcastFolder("r2", "Remote Two")),
        assignments = mapOf("slug-a" to "r1", "slug-b" to "r2"),
        homeOrder = listOf("f:r2", "f:r1", "p:slug-c"),
        folderOrders = mapOf("r1" to listOf("slug-a"), "r2" to listOf("slug-b"))
    )

    // --- serialization --------------------------------------------

    @Test
    fun jsonRoundTripPreservesEverything() {
        val state = remoteState()
        val parsed = folderDocToState(remoteDoc(state, Instant.now()))
        assertEquals(state, parsed?.state)
        assertEquals("other-device", parsed?.device)
    }

    @Test
    fun docWithWrongTypeOrNoTimestampIsUnusable() {
        val wrongType = remoteDoc(remoteState(), Instant.now()).put("type", "player")
        assertNull(folderDocToState(wrongType))
        val noTs = folderStateToJson(FolderSyncState(remoteState(), "", "d"))
        assertNull(folderDocToState(noTs))
    }

    // --- merge ------------------------------------------------------

    @Test
    fun remoteNewerIsAdoptedWholesale() = runBlocking {
        folders.createFolder("Local Only")
        val remote = remoteState()
        sync.onPulled(remoteDoc(remote, Instant.now().plusSeconds(3600)))
        assertEquals(remote, folders.state.value)
    }

    @Test
    fun localNewerIsKept() = runBlocking {
        val local = folders.createFolder("Mine")
        folders.setAssignment("slug-a", local.id)
        val before = folders.state.value
        sync.onPulled(remoteDoc(remoteState(), Instant.now().minusSeconds(3600)))
        assertEquals(before, folders.state.value)
    }

    @Test
    fun absentRemoteLeavesLocalUntouched() = runBlocking {
        folders.createFolder("Keep Me")
        val before = folders.state.value
        sync.onPulled(null)
        assertEquals(before, folders.state.value)
        assertTrue(backend.pushedFolders.isEmpty())
    }

    @Test
    fun absentRemoteOnFreshDevicePushesLocalAsFirstDoc() = runBlocking {
        // No local change has happened on this device yet (fresh meta):
        // the absent doc triggers a publish, never a clear.
        val freshFolders = FolderStore(context)
        val freshSync = FolderStateSync(
            context = context, api = backend, folders = freshFolders,
            online = { true }, deviceName = { "test-device" },
            scope = CoroutineScope(Dispatchers.Unconfined)
        )
        freshSync.onPulled(null)
        assertEquals(1, backend.pushedFolders.size)
        assertEquals(freshFolders.state.value, backend.pushedFolders[0].state)
    }

    @Test
    fun folderDeletedRemotelyDisappearsLocally() = runBlocking {
        val a = folders.createFolder("Alpha")
        val b = folders.createFolder("Beta")
        folders.setAssignment("slug-a", a.id)
        folders.setAssignment("slug-b", b.id)
        // Remote state (newer) holds only Alpha: Beta was deleted there.
        val remote = FolderStore.State(
            folders = listOf(a),
            assignments = mapOf("slug-a" to a.id),
            homeOrder = listOf("f:" + a.id),
            folderOrders = emptyMap()
        )
        sync.onPulled(remoteDoc(remote, Instant.now().plusSeconds(3600)))
        assertEquals(remote, folders.state.value)
        assertTrue(folders.state.value.folders.none { it.id == b.id })
    }

    @Test
    fun ownPushDoesNotReadBackAsNewerRemote() = runBlocking {
        folders.createFolder("Echo Guard")
        assertTrue(sync.pushNow())
        val before = folders.state.value
        // The server hands back the doc this device just pushed.
        val echoed = folderStateToJson(backend.pushedFolders.last()).put("_id", "folders:state")
        sync.onPulled(echoed)
        assertEquals(before, folders.state.value)
        assertEquals(1, backend.pushedFolders.size)
    }

    @Test
    fun localDeleteFolderUnfilesMembers() {
        val a = folders.createFolder("Doomed")
        folders.setAssignment("slug-a", a.id)
        folders.setHomeOrder(listOf("f:" + a.id, "p:slug-b"))
        folders.deleteFolder(a.id)
        val s = folders.state.value
        assertTrue(s.folders.isEmpty())
        assertTrue(s.assignments.isEmpty())
        assertEquals(listOf("p:slug-b"), s.homeOrder)
    }
}
