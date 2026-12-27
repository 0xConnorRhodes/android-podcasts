package com.connor.podcasts

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import android.content.Context
import android.os.StrictMode
import com.connor.podcasts.data.DownloadStore
import com.connor.podcasts.data.EpisodeStore
import com.connor.podcasts.data.FeedCache
import com.connor.podcasts.data.SubsStore
import com.connor.podcasts.data.Subscription
import com.connor.podcasts.data.archiveHiddenGuids
import com.connor.podcasts.data.sameFeedUrl
import com.connor.podcasts.data.slugFromFeedUrl
import com.connor.podcasts.data.matchesContentFilter
import com.connor.podcasts.data.nowIso
import com.connor.podcasts.data.sessionGainAfterSubWrite
import com.connor.podcasts.download.DownloadManager
import com.connor.podcasts.net.FeedFetcher
import com.connor.podcasts.net.NetworkMonitor
import com.connor.podcasts.net.SyncApi
import com.connor.podcasts.net.SyncConfig
import com.connor.podcasts.net.podcastsHttpClient
import com.connor.podcasts.player.PlayerConnection
import com.connor.podcasts.player.Preamp
import com.connor.podcasts.sync.SyncEngine
import com.connor.podcasts.telemetry.Telemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class App : Application() {

    /** A settings bundle opened from outside (the synced settings
     *  folder): MainActivity captures the VIEW intent here, navigation
     *  pushes Settings, and the import section takes the file with
     *  one approval tap, then this clears. */
    val pendingImportUri = mutableStateOf<android.net.Uri?>(null)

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
    lateinit var folderSync: com.connor.podcasts.sync.FolderStateSync
        private set
    lateinit var downloadManager: DownloadManager
        private set
    lateinit var player: PlayerConnection
        private set
    lateinit var chapters: com.connor.podcasts.player.ChaptersStore
        private set
    lateinit var homeRows: com.connor.podcasts.data.HomeRowModel
    lateinit var folders: com.connor.podcasts.data.FolderStore
        private set

    override fun onCreate() {
        val t0 = android.os.SystemClock.uptimeMillis()
        super.onCreate()
        instance = this

        // Kick every prefs file's async disk load BEFORE anything else reads
        // them: SharedPreferencesImpl starts loading on a background thread
        // at getSharedPreferences(), so the main thread then waits on
        // max(I/O) instead of paying each store's serial read (the small
        // stores cost 186ms serially on the phone at ~4.6k states; the
        // episodes blob's background parse also starts ~20ms earlier).
        // Small files first: the loads are serialized behind the multi-MB
        // episodes XML on the phone (the stores stage below waited
        // 220-290ms on queue/downloads/lastplayed/seek_history when it was
        // kicked ahead of them), and EpisodeStore parses off main anyway.
        for (name in listOf(
            "settings", "subs", "lastplayed", "queue", "downloads", "seek_history",
            "episodes"
        )) {
            getSharedPreferences(name, Context.MODE_PRIVATE)
        }

        // Debug builds only: flag every main-thread disk read/write and every
        // closable leak in logcat (tags StrictMode) — the startup profiler
        // reads these to name exactly what blocks the first frame.
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder().detectAll().penaltyLog().build()
            )
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder().detectAll().penaltyLog().build()
            )
        }

        fun trace(stage: String, block: () -> Unit) {
            val s = android.os.SystemClock.uptimeMillis()
            block()
            android.util.Log.d(
                "StartupTrace",
                "+${android.os.SystemClock.uptimeMillis() - t0}ms $stage " +
                    "+${android.os.SystemClock.uptimeMillis() - s}ms"
            )
        }

        // Settings first (lightweight prefs), then telemetry + crash capture
        // so even an early crash is logged. event() is queue-only on the
        // caller; the dedicated telemetry thread does all JSON + file writes,
        // so nothing here can take frame time. Recording itself is off by
        // default (Settings > Diagnostics); the flag is read per event, so
        // enabling it needs no restart.
        trace("stores.settings", { settings = com.connor.podcasts.data.SettingsStore(this); folders = com.connor.podcasts.data.FolderStore(this) })
        Telemetry.init(this) { settings.diagnosticsEnabled.value }
        Telemetry.flushPendingCrash()
        Telemetry.flushPendingAnr()
        installCrashHandler()
        Telemetry.installAnrWatcher()

        trace("stores.subs", { subs = SubsStore(this) })
        trace("stores.episodes", { episodes = EpisodeStore(this) })
        trace("stores.feeds+downloads+queue+lastplayed+seek", {
            feeds = FeedCache(this)
            downloads = DownloadStore(this)
            queue = com.connor.podcasts.data.QueueStore(this)
            lastPlayed = com.connor.podcasts.data.LastPlayedStore(this)
            seekHistory = com.connor.podcasts.data.SeekHistoryStore(this)
        })
        // The last-played feed goes FIRST in the feed loader's (serial) queue:
        // the cold-start restore needs it to resolve the episode, and the
        // home rows queue every other subscription right after this. The
        // mini player itself no longer waits for it (it renders from the
        // persisted card), but the restore — and so a play press on the
        // bar — does.
        lastPlayed.get()?.let { feeds.loadAsync(it.slug) }
        trace("network", { network = NetworkMonitor(this) })
        val client = podcastsHttpClient()
        trace("fetcher+sync-engines", {
            fetcher = FeedFetcher(client, network, settings)
            // E2E hermeticity: `adb shell settings put global podcasts_disable_sync 1`
            // makes every sync call a no-op so fixtures can never read or
            // write the real CouchDB. Nothing else checks this flag.
            // Sync runs only when the connection is configured in Settings;
            // that gate is re-read per call, so filling the fields in turns
            // sync on without a process restart. (The flag itself is read
            // once at process start, like the rest of onCreate wiring.)
            // The flag is honored ONLY by the e2etest build (applicationId
            // com.connor.podcasts2.e2etest — the only build the e2e harness
            // installs): `settings put global` writes a device-global that
            // persists across reboots, and scenarios that die before their
            // restore step leave it behind. v347 read it in every build, so
            // a device carrying a stale flag pulled nothing forever while
            // Settings still showed "Configured — sync on" and both Test
            // connection buttons returned 200 — the 2026-12-22
            // zero-subscriptions bug. Production (release AND debug) builds
            // ignore the flag completely.
            val e2eNoSync = BuildConfig.APPLICATION_ID.endsWith(".e2etest") &&
                runCatching {
                    android.provider.Settings.Global.getString(contentResolver, "podcasts_disable_sync")
                }.getOrNull() == "1"
            val api = SyncApi(client) {
                if (settings.syncConfigured()) SyncConfig(
                    url = settings.couchUrl.value,
                    db = settings.couchDbName.value,
                    user = settings.couchUser.value,
                    password = settings.couchPassword.value
                ) else null
            }
            sync = SyncEngine(
                api = api,
                subs = subs,
                episodes = episodes,
                online = { network.online.value && !e2eNoSync && settings.syncConfigured() },
                deviceName = { settings.deviceName.value },
                offlineReason = {
                    when {
                        !network.online.value -> "device offline"
                        e2eNoSync -> "sync disabled by the podcasts_disable_sync test flag (e2e builds only)"
                        !settings.syncConfigured() -> "sync not configured"
                        else -> null
                    }
                }
            )
            playerSync = com.connor.podcasts.sync.PlayerStateSync(
                context = this,
                api = api,
                queue = queue,
                lastPlayed = lastPlayed,
                settings = settings,
                online = { network.online.value && !e2eNoSync && settings.syncConfigured() },
                deviceName = { settings.deviceName.value },
                scope = applicationScope
            )
            sync.playerSync = playerSync
            folderSync = com.connor.podcasts.sync.FolderStateSync(
                context = this,
                api = api,
                folders = folders,
                online = { network.online.value && !e2eNoSync && settings.syncConfigured() },
                deviceName = { settings.deviceName.value },
                scope = applicationScope
            )
            sync.folderSync = folderSync
            // Local folder mutations republish the shared folders:state
            // doc (FolderStateSync suppresses the echo while it adopts).
            folders.onChanged = { folderSync.onLocalChange() }
            // Local queue/settings mutations republish the shared player:state
            // doc (PlayerStateSync suppresses the echo while it adopts remote).
            queue.onChanged = { playerSync.onLocalChange() }
            settings.onPlayerStateChanged = { playerSync.onLocalChange() }
            downloadManager = DownloadManager(this, client, downloads, fetcher)
            // Re-arm downloads a dead process left QUEUED/RUNNING (e.g. the
            // pre-v310 in-process transfer killed by sleep/Doze). Progress
            // is re-derived from the .part files; the worker resumes them.
            downloadManager.resumePending()
        })
        trace("player.connect", {
            player = PlayerConnection(this, sync)
            playerSync.player = player
            player.connect()
        })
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

        // Cache-first home rows: counts + cover URLs derived off the main
        // thread (see HomeRowModel). Construction arms the loader; the UI
        // fills as snapshots land.
        homeRows = com.connor.podcasts.data.HomeRowModel(applicationScope, subs.subs, episodes, feeds)

        // app_open's counts need the episode states parsed — async now, so
        // emit when they land instead of reading an empty store at +0ms.
        applicationScope.launch {
            episodes.loaded.first { it }
            Telemetry.event(
                "app_open",
                mapOf(
                    "subs" to subs.live().size,
                    "episodes" to episodes.all().size
                )
            )
        }

        applicationScope.launch {
            sync.pull()
            sync.flushSubs()
            sync.flushOutdated()
            playerSync.pushIfDirty()
            folderSync.pushIfDirty()
        }
    }

    /** True while MainActivity is resumed (between onResume and onPause):
     *  the only state in which an in-app control can be touched. Written
     *  on the main thread by [onActivityResumed] / [onActivityPaused]; read
     *  by playback telemetry (`player_command`, `play_when_ready`), which
     *  needs it to tell a UI press from something else. */
    @Volatile
    var uiResumed = false
        private set

    fun onActivityResumed() {
        uiResumed = true
        // The counterpart of app_background: the 2026-12-03 analysis could
        // not say when the activity had last come to the foreground.
        Telemetry.event("app_foreground", mapOf("screenInteractive" to screenInteractive()))
    }

    fun onActivityPaused() {
        uiResumed = false
    }

    /** PowerManager.isInteractive: the screen is on (an in-app control can
     *  only be touched while this AND [uiResumed] hold). */
    fun screenInteractive(): Boolean =
        (getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isInteractive == true

    /** App came to the foreground: pull (so a web-player listen or another
     *  device's queue/speed changes land without waiting for the next
     *  open), then flush anything local written while backgrounded. Same
     *  scan-time-pull role MediaScanTrigger plays in the Audiobooks app. */
    fun onForeground() {
        applicationScope.launch {
            sync.pull()
            playerSync.pushIfDirty()
            folderSync.pushIfDirty()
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

    /** Add a subscription: local write + best-effort push. The identity of
     *  "already subscribed" is the feed URL (query/fragment stripped), not the
     *  slug: slugs of subscriptions added before a slug-format change don't
     *  match newly computed ones, and pre-hash slugs could collide across two
     *  distinct shows on one host — the Power On add then overwrote the Shell
     *  Game subscription wholesale (2026-12). Re-adding a feed that belongs to
     *  an archived podcast unarchives that podcast in place; re-adding a live
     *  one returns it untouched (title edits and per-podcast settings keep)
     *  and refreshes so a stale cache heals. */
    fun addSubscription(feedUrl: String, title: String, source: String): Subscription {
        val slug = slugFromFeedUrl(feedUrl)
        val existing = subs.subs.value.firstOrNull { !it.deleted && sameFeedUrl(it.feedUrl, feedUrl) }
        if (existing != null) {
            if (existing.archived) {
                val next = existing.copy(archived = false, updatedAt = nowIso())
                subs.upsert(next)
                applicationScope.launch { sync.pushSub(next) }
                applicationScope.launch { refreshSubscription(next) }
                return next
            }
            applicationScope.launch { refreshSubscription(existing) }
            return existing
        }
        val sub = Subscription(
            slug = slug,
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
        // A gain write to the loaded podcast must reach the live session
        // preamp: the player derives the gain only on episode load, so a
        // stored-only write (Use default, the podcast screen's GainPanel)
        // would leave the playing volume at the old gain until the next
        // episode. sessionGainAfterSubWrite is null for other podcasts —
        // their writes cannot change what's audible — and a re-asserted
        // equal value is a no-op on the service's appliedGain guard.
        sessionGainAfterSubWrite(next, settings.defaultGainDb.value, player.nowPlaying.value?.slug)
            ?.let { Preamp.set(it) }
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

    /** Archive a podcast: parks it out of the automatic updates, the
     *  subscriptions list and the New inbox. Nothing else changes —
     *  episodes, played state, positions, downloads and queue entries
     *  stay untouched, and playback is not interrupted. */
    fun archiveSubscription(sub: Subscription) {
        val next = sub.copy(archived = true, archivedAt = nowIso(), updatedAt = nowIso())
        subs.upsert(next)
        applicationScope.launch { sync.pushSub(next) }
    }

    /** Unarchive: back in the subscriptions list exactly as it was. Does
     *  NOT refresh — that happens on the next pull-to-refresh or normal
     *  update cycle, whose fetch closes the archive window (see
     *  refreshSubscription) so episodes published while parked stay out
     *  of New. */
    fun unarchiveSubscription(sub: Subscription) {
        val next = sub.copy(archived = false, updatedAt = nowIso())
        subs.upsert(next)
        applicationScope.launch { sync.pushSub(next) }
    }

    /** Fetch a feed, cache it, auto-download when enabled. Returns the
     *  snapshot or null on failure. When an archive window is open on
     *  this podcast (archived now, or unarchived with its first refresh
     *  still pending), episodes published during the window are recorded
     *  into newHiddenGuids so they never surface in New — archiving
     *  parks a podcast, it does not backfill its inbox. */
    suspend fun refreshSubscription(sub: Subscription) = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val snapshot = fetcher.fetch(sub.feedUrl) ?: return@withContext null
        feeds.put(sub.slug, snapshot)
        if (sub.archivedAt != null) {
            val hidden = archiveHiddenGuids(sub, snapshot)
            val closed = if (sub.archived) sub else sub.copy(archivedAt = null)
            val next = if (hidden.isEmpty()) closed
            else closed.copy(newHiddenGuids = sub.newHiddenGuids + hidden, updatedAt = nowIso())
            if (next != sub) {
                subs.upsert(next)
                applicationScope.launch { sync.pushSub(next) }
            }
        }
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

    /** Refresh every live subscription (manual pull-to-refresh). Archived
     *  podcasts are skipped: they only refresh from their own page. */
    suspend fun refreshAll(): Int {
        var ok = 0
        for (sub in subs.live().filter { !it.archived }) {
            if (refreshSubscription(sub) != null) ok++
        }
        return ok
    }

    companion object {
        private lateinit var instance: App
        fun get(): App = instance
    }
}
