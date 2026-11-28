package com.connor.podcasts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.connor.podcasts.data.Episode
import com.connor.podcasts.data.EpisodeState
import com.connor.podcasts.data.EpisodeStore
import com.connor.podcasts.data.FeedCache
import com.connor.podcasts.data.FeedSnapshot
import com.connor.podcasts.data.NewInboxModel
import com.connor.podcasts.data.SubsStore
import com.connor.podcasts.data.Subscription
import com.connor.podcasts.data.readFeed
import com.connor.podcasts.data.toJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * The New inbox model (v305): built off the main thread from the in-memory
 * feed caches only, one cancellable build at a time, filling in as the
 * loader lands cold caches — the shape that replaced the per-emission
 * LaunchedEffect rebuild which fanned concurrent multi-MB parses across
 * Dispatchers.Default and OOM'd the New page on the large library.
 *
 * Robolectric: FeedCache/EpisodeStore/SubsStore persist through the
 * Android framework (filesDir, SharedPreferences, org.json).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NewInboxModelTest {

    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val excluded = MutableStateFlow<Set<String>>(emptySet())
    private var nowMs = 1_800_000_000_000L // fixed clock: the 7-day window is deterministic
    private lateinit var feeds: FeedCache
    private lateinit var subs: SubsStore

    /** The default store, created on first use and waited into `loaded` —
     *  lazily, so a test can seed the persisted blob BEFORE any store's
     *  background persist (its init rewrites the blob from its empty map)
     *  races that seed. */
    private val episodes: EpisodeStore by lazy {
        EpisodeStore(ctx).also { s -> runBlocking { withTimeout(5_000) { s.loaded.first { it } } } }
    }

    @Before
    fun setup() {
        for (name in listOf("subs", "episodes")) {
            ctx.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        File(ctx.filesDir, "feeds").deleteRecursively()
        feeds = FeedCache(ctx)
        subs = SubsStore(ctx)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun sub(slug: String) = Subscription(slug = slug, title = slug, feedUrl = "https://x/$slug")

    private fun feed(slug: String, vararg eps: Episode) = FeedSnapshot(
        title = slug, coverUrl = null, fetchedAtMs = 1L, episodes = eps.toList()
    )

    private fun ep(slug: String, guid: String, daysAgo: Int) = Episode(
        guid = guid, title = guid,
        pubDate = OffsetDateTime.ofInstant(
            Instant.ofEpochMilli(nowMs - daysAgo * 86_400_000L), ZoneOffset.UTC
        ).toString(),
        enclosureUrl = "https://x/$guid.mp3"
    )

    private fun markFinished(slug: String, guid: String) =
        episodes.update(slug, guid) { it.copy(finished = true) }

    private fun model(store: EpisodeStore = episodes) = NewInboxModel(
        scope = scope, subs = subs.subs, episodes = store, excluded = excluded, feeds = feeds,
        now = { nowMs }, dispatcher = Dispatchers.Unconfined
    )

    private fun awaitInbox(m: NewInboxModel, done: Boolean = true) {
        runBlocking { withTimeout(5_000) { m.inbox.first { it != null && (!done || it.pending == 0) } } }
    }

    @Test
    fun `inbox lists unfinished episodes inside the window across warm feeds, newest first`() {
        feeds.put("a", feed("a", ep("a", "a-new", 1), ep("a", "a-old", 9)))
        feeds.put("b", feed("b", ep("b", "b-newest", 0)))
        feeds.put("c", feed("c", ep("c", "c-done", 2)))
        markFinished("c", "c-done") // finished inside the window drops out
        subs.upsert(sub("a")); subs.upsert(sub("b")); subs.upsert(sub("c"))
        val m = model()
        awaitInbox(m)
        assertEquals(listOf("b-newest", "a-new"), m.inbox.value!!.entries.map { it.episode.guid })
        assertEquals(0, m.inbox.value!!.pending)
    }

    @Test
    fun `cold caches are counted as pending, loaded by the loader, and filled in on its version bump`() {
        // A cache file on disk that nothing has read yet (the cold-start state).
        File(ctx.filesDir, "feeds/a.json").writeText(feed("a", ep("a", "a-new", 1)).toJson().toString())
        subs.upsert(sub("a"))
        val m = model()
        val first = m.inbox.value!!
        assertEquals("nothing warm yet: empty but pending, never 'no new episodes'", 0, first.entries.size)
        assertEquals(1, first.pending)
        // The model asked the loader; its bump rebuilds the inbox with the row.
        awaitInbox(m)
        assertEquals(listOf("a-new"), m.inbox.value!!.entries.map { it.episode.guid })
        assertEquals(0, m.inbox.value!!.pending)
    }

    @Test
    fun `a subscription with no cache file is not pending`() {
        subs.upsert(sub("never-fetched"))
        val m = model()
        awaitInbox(m)
        assertEquals(0, m.inbox.value!!.pending)
        assertEquals(0, m.inbox.value!!.entries.size)
    }

    @Test
    fun `excluded, archived and deleted subscriptions are left out`() {
        for (s in listOf("a", "b", "c", "d")) {
            feeds.put(s, feed(s, ep(s, "$s-new", 1)))
            subs.upsert(sub(s))
        }
        subs.upsert(sub("c").copy(archived = true))
        subs.upsert(sub("d").copy(deleted = true))
        excluded.value = setOf("b")
        val m = model()
        assertEquals(listOf("a-new"), m.inbox.value!!.entries.map { it.episode.guid })
    }

    @Test
    fun `a burst of a thousand state emissions ends on the final state with no stale rows`() {
        feeds.put("a", feed("a", ep("a", "a-new", 1), ep("a", "a-two", 2)))
        subs.upsert(sub("a"))
        val m = model()
        awaitInbox(m)
        assertEquals(2, m.inbox.value!!.entries.size)
        // What a first pull of a merged server history did on 2026-11-27:
        // one emission per adopted doc. Every rebuild must see the latest
        // map and the inbox must settle on it, not on a stale build.
        repeat(1_000) { i -> episodes.adopt(EpisodeState("a", "x$i")) }
        markFinished("a", "a-new")
        runBlocking { withTimeout(5_000) { m.inbox.first { it?.entries?.size == 1 } } }
        assertEquals(listOf("a-two"), m.inbox.value!!.entries.map { it.episode.guid })
    }

    @Test
    fun `the first build waits for the states load`() {
        // A store whose persisted map has not been parsed yet: finished
        // flags unknown, so nothing is published until `loaded`.
        ctx.getSharedPreferences("episodes", Context.MODE_PRIVATE).edit().putString(
            "states",
            """[{"slug":"a","guid":"a-new","positionMs":1,"durationMs":1,"speed":1.0,"finished":true,"updatedAt":"","lastSync":""}]"""
        ).commit()
        val store = EpisodeStore(ctx) // parses on its own thread
        feeds.put("a", feed("a", ep("a", "a-new", 1)))
        subs.upsert(sub("a"))
        val m = model(store)
        awaitInbox(m)
        assertEquals("the finished episode never flashed in", 0, m.inbox.value!!.entries.size)
    }

    @Test
    fun `readFeed streams back exactly what toJson writes`() {
        val snapshot = FeedSnapshot(
            title = "Tést", coverUrl = "https://x/c.png", fetchedAtMs = 42L,
            episodes = listOf(
                Episode(
                    guid = "g1", title = "t1", pubDate = "Mon, 02 Jan 2006 15:04:05 GMT", durationSec = 61,
                    enclosureUrl = "https://x/1.mp3", enclosureType = "audio/mpeg", sizeBytes = 9,
                    description = "<p>notes — “quoted” &amp; more</p>", chaptersUrl = "https://x/c.json"
                ),
                Episode(guid = "g2", title = "t2", enclosureUrl = "https://x/2.mp3")
            )
        )
        val f = File.createTempFile("feed", ".json")
        f.writeText(snapshot.toJson().toString())
        assertEquals(snapshot, readFeed(f))
        f.delete()
    }
}
