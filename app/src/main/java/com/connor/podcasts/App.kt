package com.connor.podcasts

import android.app.Application
import com.connor.podcasts.data.DownloadStore
import com.connor.podcasts.data.EpisodeStore
import com.connor.podcasts.data.FeedCache
import com.connor.podcasts.data.SubsStore
import com.connor.podcasts.data.Subscription
import com.connor.podcasts.data.slugFromFeedUrl
import com.connor.podcasts.data.matchesContentFilter
import com.connor.podcasts.data.nowIso
import com.connor.podcasts.download.DownloadManager
import com.connor.podcasts.net.FeedFetcher
import com.connor.podcasts.net.NetworkMonitor
import com.connor.podcasts.net.SyncApi
import com.connor.podcasts.net.podcastsHttpClient
import com.connor.podcasts.player.PlayerConnection
import com.connor.podcasts.sync.SyncEngine
import com.connor.podcasts.telemetry.Telemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class App : Application() {
    /** Scope for background work that outlives a screen. */
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var settings: com.connor.podcasts.data.SettingsStore
        private set
    lateinit var subs: SubsStore
        private set
    lateinit var episodes: EpisodeStore
        private set
    lateinit var feeds: FeedCache
        private set
    lateinit var downloads: DownloadStore
        private set
    lateinit var queue: com.connor.podcasts.data.QueueStore
        private set
    lateinit var lastPlayed: com.connor.podcasts.data.LastPlayedStore
        private set
    lateinit var seekHistory: com.connor.podcasts.data.SeekHistoryStore
        private set
    lateinit var network: NetworkMonitor
        private set
    lateinit var fetcher: FeedFetcher
        private set
    lateinit var sync: SyncEngine
        private set
    lateinit var playerSync: com.connor.podcasts.sync.PlayerStateSync
        private set
    lateinit var downloadManager: DownloadManager
        private set
    lateinit var player: PlayerConnection
        private set
    lateinit var chapters: com.connor.podcasts.player.ChaptersStore
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this

        // Telemetry + crash capture first, so even an early crash is logged.
        // event() is queue-only on the caller; the dedicated telemetry thread
        // does all JSON + network, so nothing here can take frame time.
        Telemetry.init(this)
        Telemetry.ensureDb()
        Telemetry.flushPendingCrash()
        Telemetry.flushPendingAnr()
        installCrashHandler()
        Telemetry.installAnrWatcher()

        settings = com.connor.podcasts.data.SettingsStore(this)
        subs = SubsStore(this)
        episodes = EpisodeStore(this)
        feeds = FeedCache(this)
        downloads = DownloadStore(this)
        queue = com.connor.podcasts.data.QueueStore(this)
        lastPlayed = com.connor.podcasts.data.LastPlayedStore(this)
        seekHistory = com.connor.podcasts.data.SeekHistoryStore(this)
        network = NetworkMonitor(this)
        val client = podcastsHttpClient()
        fetcher = FeedFetcher(client, network)
        // E2E hermeticity: `adb shell settings put global podcasts_disable_sync 1`
        // (on the emulator) makes every sync call a no-op so fixtures can never
        // read or write the real CouchDB. Nothing else checks this flag.
        val e2eNoSync = runCatching {
            android.provider.Settings.Global.getString(contentResolver, "podcasts_disable_sync")
        }.getOrNull() == "1"
        val api = SyncApi(client)
        sync = SyncEngine(
            api = api,
            subs = subs,
            episodes = episodes,
            online = { network.online.value && !e2eNoSync },
            deviceName = { settings.deviceName.value }
        )
        playerSync = com.connor.podcasts.sync.PlayerStateSync(
            context = this,
            api = api,
            queue = queue,
            lastPlayed = lastPlayed,
            settings = settings,
            online = { network.online.value && !e2eNoSync },
            deviceName = { settings.deviceName.value },
            scope = applicationScope
        )
        sync.playerSync = playerSync
        // Local queue/settings mutations republish the shared player:state
        // doc (PlayerStateSync suppresses the echo while it adopts remote).
        queue.onChanged = { playerSync.onLocalChange() }
        settings.onPlayerStateChanged = { playerSync.onLocalChange() }
        downloadManager = DownloadManager(this, client, downloads, fetcher)
        player = PlayerConnection(this, sync)
        playerSync.player = player
        player.connect()
        chapters = com.connor.podcasts.player.ChaptersStore(
            client = client,
            episodeOf = { slug, guid ->
                feeds.get(slug)?.episodes?.firstOrNull { it.guid == guid }
            },
            fileFor = { slug, guid ->
                val sub = subs.bySlug(slug) ?: return@ChaptersStore null
                val ep = feeds.get(slug)?.episodes?.firstOrNull { it.guid == guid } ?: return@ChaptersStore null
                downloadManager.fileFor(sub, ep)
            }
        )
        chapters.attach(player)

        Telemetry.event(
            "app_open",
            mapOf(
                "subs" to subs.live().size,
                "episodes" to episodes.all().size
            )
        )

        applicationScope.launch {
            sync.pull()
            sync.flushSubs()
            sync.flushOutdated()
            playerSync.pushIfDirty()
        }
    }

    /** App came to the foreground: pull (so a web-player listen or another
     *  device's queue/speed changes land without waiting for the next
     *  open), then flush anything local written while backgrounded. Same
     *  scan-time-pull role MediaScanTrigger plays in the Audiobooks app. */
    fun onForeground() {
        applicationScope.launch {
            sync.pull()
            playerSync.pushIfDirty()
        }
    }

    /** Capture every uncaught exception, ship the stack trace to the
     *  telemetry DB, then defer to the platform's default handler (terminates
     *  the process). The report is persisted locally first so it survives even
     *  if the network call fails mid-crash. */
    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { Telemetry.reportCrash(thread, throwable) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /** Add a subscription: local write + best-effort push. */
    fun addSubscription(feedUrl: String, title: String, source: String): Subscription {
        val sub = Subscription(
            slug = slugFromFeedUrl(feedUrl),
            title = title.ifBlank { feedUrl },
            feedUrl = feedUrl,
            source = source,
            addedAt = nowIso(),
            updatedAt = nowIso()
        )
        subs.upsert(sub)
        applicationScope.launch { sync.pushSub(sub) }
        applicationScope.launch { refreshSubscription(sub) }
        return sub
    }

    /** Update a subscription (gain, auto-download, title). */
    fun updateSubscription(sub: Subscription) {
        val next = sub.copy(updatedAt = nowIso())
        subs.upsert(next)
        applicationScope.launch { sync.pushSub(next) }
    }

    fun unsubscribe(slug: String) {
        val sub = subs.bySlug(slug)
        subs.remove(slug)
        // An exclusion without a subscription is dead weight and would
        // surprise a resubscriber with an empty inbox — clear it.
        settings.setNewExcluded(slug, false)
        sub?.let { applicationScope.launch { sync.pushSub(it.copy(deleted = true, updatedAt = nowIso())) } }
    }

    /** Fetch a feed, cache it, auto-download when enabled. Returns the
     *  snapshot or null on failure. */
    suspend fun refreshSubscription(sub: Subscription) = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val snapshot = fetcher.fetch(sub.feedUrl) ?: return@withContext null
        feeds.put(sub.slug, snapshot)
        if (sub.autoDownload && (network.unmetered() || !settings.refreshUnmeteredOnly.value)) {
            for (ep in snapshot.episodes) {
                if (!ep.matchesContentFilter(sub)) continue
                val state = episodes.get(sub.slug, ep.guid)
                if (state?.finished == true) continue
                if (downloadManager.fileFor(sub, ep) == null) {
                    val rec = downloads.get(sub.slug, ep.guid)
                    if (rec == null || rec.state == com.connor.podcasts.data.DownloadState.FAILED) {
                        downloadManager.enqueue(sub, ep)
                        break // one new episode at a time; next refresh catches up
                    }
                }
            }
        }
        snapshot
    }

    /** Refresh every live subscription (manual pull-to-refresh). */
    suspend fun refreshAll(): Int {
        var ok = 0
        for (sub in subs.live()) {
            if (refreshSubscription(sub) != null) ok++
        }
        return ok
    }

    companion object {
        private lateinit var instance: App
        fun get(): App = instance
    }
}
