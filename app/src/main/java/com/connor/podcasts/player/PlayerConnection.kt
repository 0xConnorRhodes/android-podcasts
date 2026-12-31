package com.connor.podcasts.player

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.connor.podcasts.App
import com.connor.podcasts.BuildConfig
import com.connor.podcasts.data.Episode
import com.connor.podcasts.data.LastPlayed
import com.connor.podcasts.data.LastPlayedStore
import com.connor.podcasts.data.QueueItem
import com.connor.podcasts.data.RestoreDecision
import com.connor.podcasts.data.SeekHistoryEntry
import com.connor.podcasts.data.Subscription
import com.connor.podcasts.data.enclosureTransportUrl
import com.connor.podcasts.data.decideRestore
import com.connor.podcasts.data.effectiveGainDb
import com.connor.podcasts.sync.BeforePlayReconciler
import com.connor.podcasts.sync.SyncEngine
import com.connor.podcasts.telemetry.Telemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

import kotlin.math.abs

/** What's loaded in the player, for now-playing UI. */
data class NowPlaying(
    val slug: String,
    val guid: String,
    val title: String,
    val podcast: String,
    val isPlaying: Boolean,
    val durationMs: Long,
    /** Cover art of the podcast (from the feed snapshot), for the miniplayer
     *  and player screen. */
    val coverUrl: String? = null,
    /** True while this is the persisted mini-player card shown at cold start,
     *  before the live player holds the episode (the restore is resolving).
     *  Same episode as the live value to come; [isPlaying] may already
     *  reflect a play press made on the card. */
    val restoring: Boolean = false
)

/** The cold-start mini player for a persisted pointer: the card
 *  [LastPlayedStore] wrote at the last load/save, as now-playing state the
 *  UI can draw at first frame — only when the card is complete and the
 *  episode is restorable (a finished one restores nothing, so it must not
 *  flash a bar that then vanishes). */
internal fun miniPlayerCard(last: LastPlayed?): NowPlaying? = last
    ?.takeIf { it.hasCard }
    ?.let {
        NowPlaying(
            slug = it.slug, guid = it.guid, title = it.title!!, podcast = it.podcast!!,
            isPlaying = false, durationMs = it.durationMs, coverUrl = it.coverUrl,
            restoring = true
        )
    }

/**
 * The queue-keep decision for a play press on [pressedKey] while
 * [currentKey] was loaded: the outgoing episode is kept (as a QueueItem for
 * the queue head) unless there is none, the press replays the loaded
 * episode, or the loaded episode is finished (a finished episode must never
 * re-enter the queue — the auto-advance replaced it on purpose).
 */
internal fun outgoingQueueItem(
    currentKey: Pair<String, String>?,
    pressedKey: Pair<String, String>,
    isFinished: Boolean?
): QueueItem? = currentKey
    ?.takeIf { it != pressedKey && isFinished != true }
    ?.let { QueueItem(it.first, it.second) }

/**
 * MediaController wrapper that owns playback-state persistence + sync:
 * writes positions to the local EpisodeStore every tick (local-first),
 * pushes to CouchDB on pause / every 5s while playing, and marks finished
 * at end of stream, advancing to the next unfinished episode.
 */
class PlayerConnection(
    private val app: Context,
    private val sync: SyncEngine
) {
    val controller: StateFlow<MediaController?> get() = _controller
    private val _controller = MutableStateFlow<MediaController?>(null)

    val nowPlaying: StateFlow<NowPlaying?> get() = _nowPlaying
    private val _nowPlaying = MutableStateFlow<NowPlaying?>(null)

    /** Position of the current item, ticked ~2x/second for the seek bar. */
    val positionMs: StateFlow<Long> get() = _positionMs
    private val _positionMs = MutableStateFlow(0L)

    private var currentKey: Pair<String, String>? = null // slug to guid
    /** The episode the skip-last finish already fired for, so the ticker
     *  cannot fire it twice (a fired episode that stays loaded because
     *  the queue was empty must end naturally if Connor resumes it). */
    private var skipLastFiredKey: Pair<String, String>? = null
    /** The episode the hold-to-mark-played button finished. Its mark is an
     *  explicit UI act, not a STATE_ENDED write, so saveCurrent must not
     *  let the pause-path write (isPlaying=false, finished=false) clear it
     *  while the episode stays loaded — the empty-queue hold pauses on a
     *  READY (not ENDED) player, where the ENDED guard is off. Cleared by
     *  the next load, so replaying the episode later un-finishes on pause
     *  again (the existing replay semantics). */
    private var markPlayedKey: Pair<String, String>? = null

    /** The episode whose natural end fired onEnded (auto transition into the
     *  end sentinel or STATE_ENDED). Protects its finished mark from the
     *  isPlaying=false save that follows: with the sentinel timeline the
     *  player sits on a sentinel window afterwards, so the old
     *  playbackState == STATE_ENDED clause of the guard never matches —
     *  see saveCurrent. Cleared on every load. */
    private var endedKey: Pair<String, String>? = null

    /** The episode item as last built by [loadEpisode] — the current window
     *  may be a sentinel when the natural end fires, and onEnded's
     *  empty-queue fallback rebuilds the timeline around this. */
    private var lastEpisodeItem: MediaItem? = null
    private var pendingPlay: Pair<Subscription, Episode>? = null
    private var ticker: Job? = null
    private var pushJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * Saves must not trust the controller's raw position read while the
     * current load hasn't played yet — that read is 0/stale during the
     * setMediaItem window and on items that never prepared, and writing it
     * reset resume positions to the beginning (see PlaybackPositionTracker).
     */
    private val positionTracker = PlaybackPositionTracker()
    private var guardedSaveLogged = false

    /** The persisted mini-player card for the last-played episode, shown as
     *  [nowPlaying] from construction until the live player holds an episode
     *  (cold start: the restore waits on the states load, the feed cache and
     *  the controller connect — the bar used to pop in only after all of
     *  them, seconds after first frame). Null once any live value replaced
     *  it or the restore decided nothing plays. */
    private var card: NowPlaying? = null

    /** A play press landed on the card before the restore resolved: the
     *  restore then starts playback instead of loading paused, so the press
     *  is never swallowed the way a controller.play() on an empty player is. */
    private var playWhenRestored = false

    init {
        val last = (app.applicationContext as? App)?.lastPlayed?.get()
        card = miniPlayerCard(last)
        if (card != null) {
            _nowPlaying.value = card
            _positionMs.value = last!!.positionMs
        }
        // A cover that was still cold at publish time (coverFor) fills in
        // when the loader lands the feed.
        (app.applicationContext as? App)?.feeds?.version?.let { version ->
            scope.launch {
                version.collect {
                    if (card == null && _nowPlaying.value?.coverUrl == null) publish()
                }
            }
        }
    }

    /** Startup/interaction bench markers (tag StartupTrace), wall-clock so a
     *  device-side bench can line them up with its own launch timestamp. */
    private fun trace(stage: String) {
        Log.d("StartupTrace", "$stage at=${System.currentTimeMillis()}")
    }

    /** Remote reconcile for the loaded episode (before-play jump source). */
    private val reconciler by lazy {
        BeforePlayReconciler((app.applicationContext as App).episodes, ::fetchEpDocForReconcile)
    }

    /** Wall-clock (monotonic) time of the last remote reconcile for the
     *  loaded episode. Set at load: the load→play hop needs no reconcile
     *  (the app-open/foreground pull just ran); a resume after hours
     *  paused re-checks the server. Same throttle as the Audiobooks app. */
    private var lastReconciledElapsedMs = 0L

    /** The loaded episode's position as another device wrote it, when this
     *  session's playhead got there via a remote adopt/jump — the history
     *  dropdown shows it as a labeled entry so the jump is visible (and
     *  undoable). Cleared on every fresh load. */
    private var syncedRemotePosition: Pair<Long, String>? = null

    fun connect() {
        if (_controller.value != null) return
        val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()
        future.addListener({
            try {
                val c = future.get()
                c.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (BuildConfig.DEBUG) trace("state=$playbackState")
                        publish()
                        if (playbackState == Player.STATE_ENDED) onEnded()
                    }

                    override fun onPlayWhenReadyChanged(
                        playWhenReady: Boolean,
                        reason: Int
                    ) {
                        if (BuildConfig.DEBUG) trace("playWhenReady=$playWhenReady reason=$reason")
                        // setPauseAtEndOfMediaItems (PlaybackService) turns
                        // the natural end into this pause instead of a
                        // transition into the end sentinel — so it IS the
                        // end-of-episode edge: run the exact finish sequence
                        // STATE_ENDED used to run (mark finished, push,
                        // queue-strict advance).
                        if (!playWhenReady &&
                            reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM
                        ) {
                            onEnded()
                        }
                    }

                    override fun onMediaItemTransition(
                        mediaItem: MediaItem?,
                        reason: Int
                    ) {
                        publish()
                        // Safety net for the same edge: an AUTOMATIC window
                        // change can only be the episode running into the end
                        // sentinel (our own loads transition with
                        // PLAYLIST_CHANGED and the seek entry points are all
                        // remapped to ±30 s skips). With
                        // setPauseAtEndOfMediaItems this never fires — kept
                        // so the finish sequence cannot be skipped if the
                        // flag ever fails to apply.
                        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO &&
                            mediaItem?.mediaId?.startsWith(SENTINEL_MEDIA_ID_PREFIX) == true
                        ) {
                            onEnded()
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        publish()
                        if (isPlaying) {
                            trace("playing")
                            positionTracker.onPlayed()
                        }
                        // Any real playback ends the natural-end guard window
                        // (see endedKey): a replayed finished episode must
                        // un-finish on pause again, exactly as it did when
                        // STATE_ENDED was the end edge.
                        if (isPlaying) endedKey = null
                        saveCurrent(finished = false)
                        if (!isPlaying) pushCurrent(finished = false)
                        // Rollup timer runs only while listening; a final
                        // rollup flushes on pause.
                        Telemetry.setActive(isPlaying)
                    }

                    override fun onPlaybackParametersChanged(params: PlaybackParameters) {
                        // The global last-chosen speed is the source of
                        // truth every load initializes from, so keep it
                        // current no matter where the change came from
                        // (player UI, media session, clip preview restore).
                        (app.applicationContext as? App)?.settings
                            ?.setPlaybackSpeed(params.speed)
                        saveCurrent(finished = false) { it.copy(speed = params.speed) }
                    }

                    override fun onEvents(player: Player, events: Player.Events) {
                        publish()
                    }
                })
                _controller.value = c
                publish()
                startTicker()
                // Fresh process (overnight kill, update, crash): the live
                // session is empty, so bring back what was last playing —
                // paused, at its saved position. LastPlayedStore is the
                // persistent pointer; nothing in the live controller
                // survives process death.
                tryRestoreLastPlayed(c)
                pendingPlay?.let { pair: Pair<Subscription, Episode> ->
                    pendingPlay = null
                    play(pair.first, pair.second)
                }
            } catch (e: Exception) {
                Log.w(TAG, "controller connect failed", e)
            }
        }, ContextCompat.getMainExecutor(app))
    }

    /** Play an episode now: local file if downloaded, else stream the
     *  enclosure. If the episode is queued, it leaves the queue (it is the
     *  current episode); the rest of the queue stays behind it.
     *  [startPositionMs] overrides the saved resume position (chapter taps).
     *  [fromQueueAdvance] marks the queue-driven plays (end-of-episode
     *  advance, skip-last, skip-to-next): the outgoing episode was already
     *  dealt with — finished, or deliberately skipped past — and must not
     *  be re-queued. A user play press on a new episode keeps the loaded
     *  episode in the queue right after the one just pressed. */
    fun play(
        sub: Subscription,
        episode: Episode,
        startPositionMs: Long? = null,
        fromQueueAdvance: Boolean = false
    ) {
        val a = app.applicationContext as App
        val pressedKey = sub.slug to episode.guid
        val outgoing = if (fromQueueAdvance) null else outgoingQueueItem(
            currentKey = currentKey,
            pressedKey = pressedKey,
            isFinished = currentKey?.let { a.episodes.get(it.first, it.second)?.finished }
        )
        if (outgoing != null) {
            // Persist the outgoing episode's exact position under its own
            // key BEFORE the load switches currentKey: the 5 s tick can
            // leave the saved position seconds stale, and this is the
            // position the queue advance resumes from later. Its tracker
            // state is valid here — after onLoad it would not be.
            saveCurrent(finished = false)
        }
        a.queue.playReplacesCurrent(
            pressed = QueueItem(sub.slug, episode.guid),
            current = outgoing
        )
        // The durable "what was I playing" pointer (survives process death,
        // app updates, days of inactivity). Written on every playback start,
        // including queue auto-advance (that goes through here too).
        a.lastPlayed.set(sub.slug, episode.guid)
        // playReplacesCurrent can no-op (empty queue, replaying the loaded
        // episode) — the pointer write above is the change to publish.
        a.playerSync.onLocalChange()

        val c = _controller.value ?: run {
            pendingPlay = sub to episode
            connect()
            return
        }
        val state = a.episodes.get(sub.slug, episode.guid)
        val startMs = when {
            state == null || state.finished -> 0L
            else -> state.positionMs
        }
        // An explicit start (chapter tap, show-notes timestamp) is the
        // position Connor asked for: the intro skip must not move it.
        loadEpisode(
            c, sub, episode, startPositionMs ?: startMs, startPlayback = true,
            applySkipFirst = startPositionMs == null,
            coverUrl = a.feeds.peek(sub.slug)?.coverUrl,
            playOrigin = if (fromQueueAdvance) "queue_advance" else "play_pressed"
        )
    }

    // --- seek history -----------------------------------------------------

    /** Previous positions of the currently-playing episode, newest first,
     *  for the player screen's "previous positions" dropdown (same behavior
     *  as the audiobook player's history menu). When the loaded episode's
     *  playhead came from another device (a remote adopt/jump), the synced
     *  position is appended as a labeled entry — unless a local entry
     *  already sits within dedupe distance of it. */
    fun seekHistoryEntries(): List<SeekHistoryEntry> {
        val key = currentKey ?: return emptyList()
        val a = app.applicationContext as App
        val local = a.seekHistory.entries(key.first, key.second)
        val synced = syncedRemotePosition ?: return local
        val (positionMs, device) = synced
        if (positionMs <= 0) return local
        if (local.any { abs(it.positionMs - positionMs) < SEEK_HISTORY_DEDUP_MS }) return local
        return local + SeekHistoryEntry(positionMs, source = device.ifBlank { "another device" })
    }

    /** Jump back to a previous position: the current position is snapshotted
     *  FIRST (same chain semantics as the audiobook player — every jump can
     *  itself be undone from the same menu). */
    fun jumpToHistoryEntry(entry: SeekHistoryEntry) {
        recordCurrentPositionForHistory()
        seekTo(entry.positionMs, recordHistory = false)
    }

    /** Snapshot where playback is right now into the seek history, so the
     *  seek that is about to land can be undone. Skips when nothing is
     *  loaded or there is no meaningful position (never played). */
    private fun recordCurrentPositionForHistory() {
        val key = currentKey ?: return
        val c = _controller.value ?: return
        if (c.currentMediaItem == null) return
        val pos = positionTracker.effectivePositionMs(c.currentPosition)
        if (pos <= 0) return
        val a = app.applicationContext as App
        a.seekHistory.add(key.first, key.second, SeekHistoryEntry(pos))
    }

    // --- remote reconcile (the web player / other devices) ----------------

    /** Called on every play/resume (PlaybackService sees the session-side
     *  playWhenReady flip, so notification/wear/UI all funnel here).
     *  Audiobooks' reconcileBeforeResume mechanics with Connor's deliberate
     *  difference — NO prompt: when the server has a genuinely newer write
     *  at a further position for the loaded episode, the player auto-jumps
     *  there (pre-jump position snapshotted into the seek history). Never
     *  blocks: playback resumes from the local position at once; the check
     *  runs in the background, capped at 2 s. Skipped within 5 s of the
     *  last reconcile (right after a load, when a pull just ran). */
    fun reconcileBeforeResume() {
        val key = currentKey ?: return
        val now = SystemClock.elapsedRealtime()
        if (now < lastReconciledElapsedMs + RECONCILE_MIN_INTERVAL_MS) return
        // Set eagerly so overlapping resumes or a hung pull don't stack.
        lastReconciledElapsedMs = now
        scope.launch {
            val jump = try {
                withTimeout(REMOTE_PULL_TIMEOUT_MS) { reconciler.reconcile(key.first, key.second) }
            } catch (e: Exception) {
                null // offline/slow server: local position is already playing
            } ?: return@launch
            if (currentKey != key) return@launch // episode changed mid-check
            recordCurrentPositionForHistory()
            seekTo(jump.positionMs, recordHistory = false)
            syncedRemotePosition = jump.positionMs to jump.device
            Telemetry.event(
                "before_play_jump",
                mapOf(
                    "positionMs" to jump.positionMs,
                    "device" to jump.device
                )
            )
        }
    }

    private suspend fun fetchEpDocForReconcile(slug: String, guid: String): JSONObject? =
        sync.fetchEpDoc(slug, guid)

    /** The shared `player:state` doc was adopted (the web player or another
     *  device moved the pointer/speed). Restore the remote current episode
     *  paused — only when nothing is playing and something else is loaded
     *  (a fresh process restore picks it up through LastPlayedStore's
     *  normal path instead). A remote speed applies to the live player.
     *
     *  Called from SyncEngine.pull on a Default worker (crash of
     *  2026-11-22: `MediaController method is called from a wrong thread`,
     *  telemetry): resolve the episode off main, then touch the controller
     *  on main only, re-checking the guards there — the live player may
     *  have changed while the feed cache was consulted. */
    fun onRemoteStateAdopted(state: com.connor.podcasts.sync.PlayerState) {
        val remote = state.current ?: return
        val a = app.applicationContext as App
        scope.launch {
            // Main from here. Live speed adopt, whatever else happens below.
            _controller.value?.let { it.playbackParameters = PlaybackParameters(a.settings.playbackSpeed.value) }
            val c = _controller.value ?: return@launch // fresh process: normal restore path
            // The intent to play is playWhenReady, not isPlaying: a transient
            // focus loss or a buffering stall reads isPlaying=false while the
            // listener still expects this episode to come back. See
            // remoteAdoptDecision (the 2026-12-03 device run: a pulled
            // player:state replaced the loaded episode mid-suppression and
            // the replacement started playing before the loss ended).
            val decision = remoteAdoptDecision(remote.slug, remote.guid, currentKey, c.playWhenReady)
            if (decision != RemoteAdoptDecision.ADOPT) {
                // The listener keeps this episode, so the last-played pointer
                // must keep it too: PlayerStateSync.onPulled already moved the
                // pointer to the remote current, and saveProgress only
                // follows the pointer — left alone, progress stops landing on
                // the card and the next cold start restores the OTHER
                // device's episode instead of the one being listened to.
                // Re-point (card included) and republish: this device is the
                // one playing, last writer wins.
                if (decision == RemoteAdoptDecision.PLAYBACK_INTENDED && currentKey != null) {
                    val key = currentKey!!
                    a.lastPlayed.set(key.first, key.second)
                    _nowPlaying.value?.takeIf { (it.slug to it.guid) == key }?.let {
                        a.lastPlayed.setCard(
                            it.slug, it.guid, it.title, it.podcast, it.coverUrl,
                            _positionMs.value, it.durationMs
                        )
                    }
                    a.playerSync.onLocalChange()
                }
                Telemetry.event(
                    "remote_current_kept",
                    mapOf(
                        "decision" to decision.name,
                        "remote" to remote.guid,
                        "loaded" to currentKey?.second,
                        "playWhenReady" to c.playWhenReady,
                        "isPlaying" to c.isPlaying,
                        "device" to state.device
                    )
                )
                return@launch
            }
            val sub = a.subs.bySlug(remote.slug) ?: return@launch
            // Memory hit, else the loader's parse (bounded), off main —
            // never a cold file read on main below.
            val episode = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                a.feeds.getOrLoad(remote.slug)?.episodes?.firstOrNull { it.guid == remote.guid }
            } ?: return@launch
            // The live player may have moved on while the cache was consulted.
            if (_controller.value !== c) return@launch
            if (remoteAdoptDecision(remote.slug, remote.guid, currentKey, c.playWhenReady) !=
                RemoteAdoptDecision.ADOPT
            ) return@launch
            val position = a.episodes.get(remote.slug, remote.guid)
            when (decideRestore(sub, episode, position)) {
                RestoreDecision.RESTORE_PAUSED -> {
                    loadEpisode(c, sub, episode, position?.positionMs ?: 0L, startPlayback = false)
                    // loadEpisode cleared it; set AFTER the load so it survives.
                    val restoredPos = a.episodes.get(remote.slug, remote.guid)?.positionMs ?: 0L
                    if (restoredPos > 0) {
                        syncedRemotePosition = restoredPos to state.device.ifBlank { "another device" }
                    }
                    Telemetry.event(
                        "remote_current_restore",
                        mapOf(
                            "slug" to remote.slug,
                            "device" to state.device,
                            "decision" to RestoreDecision.RESTORE_PAUSED.name
                        )
                    )
                }
                RestoreDecision.SKIP_FINISHED -> Unit
                RestoreDecision.UNRESTORABLE_CLEAR -> Unit
            }
        }
    }

    /** Bring back the last-played episode after process death. Paused — the
     *  user taps play to continue (Connor's call: no surprise audio on
     *  open). Kept separate from [play]: a restore must NOT consume a queue
     *  entry and must NOT overwrite the pointer.
     *
     *  Runs off the main thread: resolving the episode means a feed-cache
     *  read (up to a multi-MB cold file read + parse) and an episode-states
     *  read that may wait out the async store load. Only the media3 calls
     *  hop back to main. */
    private fun tryRestoreLastPlayed(c: MediaController) {
        if (c.currentMediaItem != null) return // live playback, nothing to do
        val a = app.applicationContext as App
        val last = a.lastPlayed.get() ?: run { dropCard(); return }
        scope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                // Wait out the async states load so the decision sees real
                // playback state, not an empty map (position 0 restore bug).
                a.episodes.loaded.first { it }
                val sub = a.subs.bySlug(last.slug)
                // App.onCreate queued this feed first on the loader thread,
                // so the bounded wait normally rides that parse instead of
                // re-reading the file here; the sync read is the fallback
                // that keeps the decision exactly what it was (a null here
                // would read as UNRESTORABLE and clear the pointer).
                val snapshot = a.feeds.getOrLoad(last.slug) ?: a.feeds.get(last.slug)
                val episode = snapshot?.episodes?.firstOrNull { it.guid == last.guid }
                val decision = decideRestore(sub, episode, a.episodes.get(last.slug, last.guid))
                Telemetry.event(
                    "last_played_restore",
                    mapOf(
                        "result" to decision.name,
                        "ageMs" to (System.currentTimeMillis() - last.savedAtMs),
                        "playWhenRestored" to playWhenRestored
                    )
                )
                Triple(decision, sub to episode, snapshot?.coverUrl)
            }.let { (decision, resolved, cover) ->
                val (sub, episode) = resolved
                val startPlayback = playWhenRestored
                playWhenRestored = false
                // A session-side playback resumption (watch/Bluetooth press
                // resolved by PlaybackService) may have landed while we
                // waited out the stores — the session already holds its
                // episode. Loading over it would restart it PAUSED (the
                // v211 cold-play regression): skip the restore entirely.
                if (c.currentMediaItem != null) {
                    if (startPlayback && !c.isPlaying) commandPlay("restore_card_press")
                    return@let
                }
                // Whatever the decision, the live state is authoritative
                // from here: the card must not outlive it.
                dropCard()
                trace("restore landed ${decision.name} startPlayback=$startPlayback")
                when (decision) {
                    RestoreDecision.RESTORE_PAUSED -> loadEpisode(
                        c, sub!!, episode!!,
                        a.episodes.get(last.slug, last.guid)?.positionMs ?: 0L,
                        startPlayback = startPlayback,
                        coverUrl = cover
                    )
                    RestoreDecision.SKIP_FINISHED -> Unit // pointer kept, nothing restored
                    RestoreDecision.UNRESTORABLE_CLEAR -> {
                        // The episode itself is gone (unsubscribed / refreshed
                        // away) — the documented legitimate clear. Every other
                        // path keeps the pointer, forever.
                        a.lastPlayed.clear()
                    }
                }
            }
        }
    }

    /** The live player (or the restore's decision) supersedes the cold-start
     *  card: stop serving it, and take the bar away when nothing live took
     *  its place. */
    private fun dropCard() {
        if (card == null) return
        card = null
        if (_nowPlaying.value?.restoring == true) _nowPlaying.value = null
    }

    /** The session player received an item this side didn't load — media
     *  button / Wear / Bluetooth playback resumption resolved by
     *  [resolveResumptionItems] and applied by the system resolver.
     *  Adopt its key and start position so position tracking, persistence,
     *  skip bookkeeping and end-of-episode handling treat it as current
     *  (same semantics as loadEpisode's onLoad, without controller calls).
     *  Main thread. */
    fun adoptSessionItem(slug: String, guid: String, startMs: Long) {
        currentKey = slug to guid
        skipLastFiredKey = null
        markPlayedKey = null
        endedKey = null
        syncedRemotePosition = null
        positionTracker.onLoad(startMs)
        Telemetry.event(
            "session_resumption",
            mapOf("slug" to slug, "positionMs" to startMs)
        )
    }

    /** What an external play (watch, Bluetooth, assistant) should resume
     *  when the session player is empty after process death: the last-played
     *  episode, at its saved position, with full session metadata (title,
     *  podcast, artwork). Called OFF the main thread by
     *  PlaybackService.onPlaybackResumption — a watch cold start races the
     *  async stores here, so this waits (bounded) for the states load and
     *  the feed cache. Throws when there is nothing to resume, which fails
     *  the future and the resolver gives up. */
    fun resolveResumptionItems(): androidx.media3.session.MediaSession.MediaItemsWithStartPosition {
        val a = app.applicationContext as App
        // All of this runs on the resumption executor thread (never main):
        // a watch cold start races the async stores here, so wait (bounded)
        // for the states load and the feed cache.
        val resolved = kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeoutOrNull(2_000) { a.episodes.loaded.first { it } }
            val last = a.lastPlayed.get()
                ?: throw java.io.IOException("nothing to resume: no last-played pointer")
            val sub = a.subs.bySlug(last.slug)
                ?: throw java.io.IOException("nothing to resume: subscription gone")
            val episode = a.feeds.getOrLoad(last.slug)?.episodes?.firstOrNull { it.guid == last.guid }
                ?: throw java.io.IOException("nothing to resume: episode gone from feed")
            val decision = decideRestore(sub, episode, a.episodes.get(last.slug, last.guid))
            if (decision != RestoreDecision.RESTORE_PAUSED) {
                throw java.io.IOException("nothing to resume: $decision")
            }
            val state = a.episodes.get(last.slug, last.guid)
            val positionMs = state?.positionMs ?: 0L
            val cover = a.feeds.getOrLoad(last.slug)?.coverUrl
            // Card first: a process death between this resolve and the
            // session applying the item still cold-starts with the bar.
            a.lastPlayed.setCard(
                last.slug, last.guid, episode.title, sub.title, cover, positionMs,
                state?.durationMs?.takeIf { it > 0 } ?: episode.durationSec?.times(1000L) ?: 0L
            )
            ResolvedResume(last, sub, episode, positionMs, cover)
        }
        val file = a.downloadManager.fileFor(resolved.sub, resolved.episode)
        val uri: Uri = file?.let { Uri.fromFile(it) }
            ?: Uri.parse(enclosureTransportUrl(resolved.episode.enclosureUrl))
        val item = MediaItem.Builder()
            .setMediaId("${resolved.sub.slug}\t${resolved.episode.guid}")
            .setUri(uri)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(resolved.episode.title)
                    .setArtist(resolved.sub.title)
                    .also { m -> resolved.cover?.let { c -> m.setArtworkUri(Uri.parse(c)) } }
                    .build()
            )
            .build()
        // Adopt the bookkeeping on main once the resolver is handed the
        // item, and apply this podcast's preamp for the session. The
        // triggering play press is replayed by media3 only on the
        // controller path; legacy media-button dispatches apply the items
        // PAUSED — so this side presses play once the session player
        // actually holds the item (resumption is only ever triggered BY a
        // play request, so playing matches the user's intent).
        scope.launch {
            adoptSessionItem(resolved.sub.slug, resolved.episode.guid, resolved.positionMs)
            Preamp.set(effectiveGainDb(resolved.sub, a.settings.defaultGainDb.value))
            val c = kotlinx.coroutines.withTimeoutOrNull(4_000) {
                var cc: MediaController? = _controller.value
                while (cc == null) {
                    kotlinx.coroutines.delay(100)
                    cc = _controller.value
                }
                cc
            } ?: return@launch
            kotlinx.coroutines.withTimeoutOrNull(4_000) {
                while (c.currentMediaItem == null) kotlinx.coroutines.delay(100)
            } ?: return@launch
            commandPlay("session_resumption")
        }
        Telemetry.event(
            "playback_resumption",
            mapOf(
                "slug" to resolved.sub.slug,
                "positionMs" to resolved.positionMs
            )
        )
        // Same sentinel windows as loadEpisode: a watch cold start resolves
        // the session before the app side loads anything, and the card's
        // arrows read the timeline from the first update on.
        return androidx.media3.session.MediaSession.MediaItemsWithStartPosition(
            listOf(
                sentinelItem("before"),
                item,
                sentinelItem("after")
            ),
            /* startIndex = */ 1,
            resolved.positionMs
        )
    }

    private data class ResolvedResume(
        val last: com.connor.podcasts.data.LastPlayed,
        val sub: Subscription,
        val episode: Episode,
        val positionMs: Long,
        val cover: String?
    )

    /** Shared load path for play + restore: build the MediaItem, seek to
     *  [startMs], prepare; play only when [startPlayback].
     *  [applySkipFirst] applies the podcast's skip-first setting to the
     *  start position (SkipPolicy decides the edge cases). */
    private fun loadEpisode(
        c: MediaController,
        sub: Subscription,
        episode: Episode,
        startMs: Long,
        startPlayback: Boolean,
        applySkipFirst: Boolean = true,
        /** Cover art for the session metadata (Wear/lockscreen). Resolve
         *  off main before calling — callers on main pass [FeedCache.peek]. */
        coverUrl: String? = null,
        /** Who asked for playback — the command ledger / telemetry origin
         *  when [startPlayback] holds (PlaybackCommands). */
        playOrigin: String = "load"
    ) {
        val a = app.applicationContext as App
        val file = a.downloadManager.fileFor(sub, episode)
        val uri: Uri = file?.let { Uri.fromFile(it) }
            ?: Uri.parse(enclosureTransportUrl(episode.enclosureUrl))
        val state = a.episodes.get(sub.slug, episode.guid)
        // Duration as known before the player reports its own: the saved
        // state's, else the feed's declared episode duration.
        val knownDurationMs = when {
            state != null && state.durationMs > 0 -> state.durationMs
            episode.durationSec != null && episode.durationSec > 0 ->
                episode.durationSec * 1000L
            else -> 0L
        }
        val effectiveStartMs = if (applySkipFirst) {
            SkipPolicy.startPositionMs(
                startMs, sub.skipFirstSec, sub.skipLastSec, knownDurationMs
            )
        } else {
            startMs.coerceAtLeast(0)
        }
        currentKey = sub.slug to episode.guid
        skipLastFiredKey = null
        markPlayedKey = null
        endedKey = null
        syncedRemotePosition = null
        // From here until playback actually starts, the intended position is
        // what persists — never the controller's transient read (0 while the
        // item loads, stale on a failed prepare). This is the resume-position
        // bug fix: the restore's own playbackParameters set used to fire a
        // saveCurrent that wrote 0 over the stored position milliseconds
        // after restoring it.
        positionTracker.onLoad(effectiveStartMs)
        guardedSaveLogged = false
        lastReconciledElapsedMs = SystemClock.elapsedRealtime()
        // The seek bar reads the intended position at once (the controller's
        // counter lags the setMediaItems below), and the persisted mini-player
        // card — what the next cold start draws before the live player is
        // back — gets this load's title/podcast/cover/position/duration.
        _positionMs.value = effectiveStartMs
        a.lastPlayed.setCard(
            sub.slug, episode.guid, episode.title, sub.title, coverUrl,
            effectiveStartMs, knownDurationMs
        )

        val item = MediaItem.Builder()
            .setMediaId("${sub.slug}\t${episode.guid}")
            .setUri(uri)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(episode.title)
                    .setArtist(sub.title)
                    .also { m -> coverUrl?.let { m.setArtworkUri(Uri.parse(it)) } }
                    .build()
            )
            .build()

        // The session timeline carries a silent window on each side of the
        // episode. Load-bearing for the Wear OS media card: its companion
        // derives the card's skip-arrow support from TIMELINE FACTS (native
        // ExoPlayer rules — next/previous window exists?), NOT from the
        // session's advertised commands, so a single-item timeline keeps the
        // watch arrows dim and their taps ignored even though WearSkipPlayer
        // advertises and maps every seek command (decoded live off the
        // watch's MediaUpdate: SEEK_TO_NEXT/PREVIOUS[_MEDIA_ITEM] false for
        // the one-item timeline). The dispatches never actually navigate —
        // WearSkipPlayer maps all four seek entry points to the ±30 s skip —
        // the windows only exist so the support booleans flip true. The end
        // sentinel also takes over the end-of-episode edge: ExoPlayer auto-
        // transitions into it instead of reaching STATE_ENDED, and the
        // controller listener routes that transition into onEnded.
        c.setMediaItems(
            listOf(
                sentinelItem("before"),
                item,
                sentinelItem("after")
            ),
            /* startIndex = */ 1,
            /* startPositionMs = */ effectiveStartMs
        )
        lastEpisodeItem = item
        // Root fix for the speed reset: playback parameters initialize
        // from the one global last-chosen speed, never from the incoming
        // episode's own EpisodeState. That per-episode read was the bug:
        // a fresh next episode's state still holds the 1f default, so
        // every queue advance re-initialized the player at 1x no matter
        // what speed the previous episode was playing at.
        c.playbackParameters = PlaybackParameters(a.settings.playbackSpeed.value)
        c.prepare()
        if (startPlayback) commandPlay(playOrigin)
        publish()

        // Apply this subscription's preamp (also for a paused restore —
        // resuming goes through controller.play(), which never re-sets it).
        Preamp.set(effectiveGainDb(sub, a.settings.defaultGainDb.value))
    }

    /**
     * Seek the current item to [ms]. Records the pre-seek position into the
     * seek history unless [recordHistory] is false (history jumps and the
     * clip preview's temporary seeks must not pollute the undo list — the
     * audiobook player records on the same boundaries: bar/chapter/notes
     * seeks and history jumps, not ±30s skips).
     */
    fun seekTo(ms: Long, recordHistory: Boolean = true) {
        if (recordHistory) recordCurrentPositionForHistory()
        val target = ms.coerceAtLeast(0)
        _controller.value?.seekTo(target)
        // The target is the persisted truth immediately: the controller's
        // counter still reads the pre-seek position until the seek lands, and
        // paused seeks get no later save to correct it.
        positionTracker.onSeek(target, isPlayingNow = _controller.value?.isPlaying == true)
        saveCurrent(finished = false)
    }

    fun skip(deltaSec: Int) {
        val c = _controller.value ?: return
        val target = (c.currentPosition + deltaSec * 1000L).coerceAtLeast(0)
        c.seekTo(target)
        positionTracker.onSeek(target, isPlayingNow = c.isPlaying)
        saveCurrent(finished = false)
    }

    fun setSpeed(speed: Float) {
        // Persist first: this is the value the next item's load
        // initializes from, whichever episode is playing when it is set.
        (app.applicationContext as? App)?.settings?.setPlaybackSpeed(speed)
        _controller.value?.playbackParameters = PlaybackParameters(speed)
    }

    fun togglePlayPause(control: String = "unknown") {
        // Play/pause on the cold-start card: the live player does not hold the
        // episode yet, so a controller call would be a no-op on an empty
        // player (a swallowed press). Remember the intent — the restore then
        // starts playback — and flip the icon so the press reads as taken.
        if (_nowPlaying.value?.restoring == true) {
            playWhenRestored = !_nowPlaying.value!!.isPlaying
            _nowPlaying.value = _nowPlaying.value!!.copy(isPlaying = playWhenRestored)
            trace("play pressed on card")
            return
        }
        val c = _controller.value ?: return
        if (c.isPlaying) commandPause(control) else commandPlay(control)
    }

    /** Remote `play` (the assistant's launcher intent → RemoteCommandActivity): the
     *  stand-in for a play press. A loaded episode just plays; otherwise the
     *  last-played restore runs with playback — same pointer, same saved
     *  position as the app's own resume (the cold-start card's play press
     *  does the same via [playWhenRestored]). Nothing ever played / nothing
     *  restorable: a no-op, the app simply opens. */
    fun remotePlay() {
        val c = _controller.value
        if (c?.currentMediaItem != null) {
            commandPlay("remote_command")
            return
        }
        // Controller still connecting (cold start) or restore in flight (the
        // card is up): the pending restore reads the flag and starts playback.
        if (c == null || _nowPlaying.value?.restoring == true) {
            playWhenRestored = true
            if (_nowPlaying.value?.restoring == true) {
                _nowPlaying.value = _nowPlaying.value!!.copy(isPlaying = true)
            }
            trace("remote play cold start/card")
        }
        // Warm with an empty player: the restore already ran and restored
        // nothing (finished episode or no pointer) — nothing to press.
    }

    /** Direct play, for the clip preview path. */
    fun play() = commandPlay("clip_preview_play")

    /** Direct pause, for the clip preview's auto-stop. */
    fun pause() = commandPause("clip_preview_stop")

    /**
     * The two choke points for every play/pause this app issues. Each
     * records the command and its [origin] in [PlaybackCommands] (the
     * service-side session player attributes the binder command that
     * follows to it) and emits `player_command` with the activity and
     * screen state at the press, so the telemetry stream can say WHO
     * stopped playback — the question the 2026-12-03 background stop left
     * open (`play_when_ready false USER_REQUEST`, nothing else: see
     * PlaybackCommands for why the reason alone cannot answer it).
     */
    private fun commandPause(origin: String) {
        val c = _controller.value ?: return
        PlaybackCommands.record(PlaybackCommands.Cmd.PAUSE, origin)
        Telemetry.event("player_command", commandPayload("pause", origin, c))
        c.pause()
    }

    private fun commandPlay(origin: String) {
        val c = _controller.value ?: return
        PlaybackCommands.record(PlaybackCommands.Cmd.PLAY, origin)
        Telemetry.event("player_command", commandPayload("play", origin, c))
        c.play()
    }

    private fun commandPayload(cmd: String, origin: String, c: MediaController): Map<String, Any?> {
        val app = app.applicationContext as? App
        return mapOf(
            "cmd" to cmd,
            "origin" to origin,
            "via" to "app",
            "positionMs" to positionTracker.effectivePositionMs(c.currentPosition),
            "playWhenReady" to c.playWhenReady,
            "isPlaying" to c.isPlaying,
            "foreground" to (app?.uiResumed == true),
            "screenInteractive" to (app?.screenInteractive() == true)
        )
    }

    /** Hold-to-mark-played (player header): mark the loaded episode played
     *  (finished) and advance to the queue head — the same finish sequence
     *  the natural end and skip-last take. Empty queue: pause on the
     *  finished episode (skip-last's end-of-queue behavior). Returns true
     *  if a queued episode started. */
    fun markPlayedAndAdvance(): Boolean {
        if (_controller.value == null) return false
        val key = currentKey ?: return false
        markPlayedKey = key
        saveCurrent(finished = true)
        pushCurrent(finished = true)
        return if (advanceToQueueHead()) true else {
            commandPause("mark_played_queue_empty")
            false
        }
    }

    /** Advance to the queue head (the same move the end-of-episode
     *  auto-advance makes, minus the finished mark). With an empty queue
     *  playback stops — the queue is the only episode sequence.
     *  Returns true if a queued episode started. */
    fun skipToNext(): Boolean {
        saveCurrent(finished = false)
        return advanceToQueueHead()
    }

    /** Resolve a queue entry to its episode and play it, skipping entries
     *  whose feed or episode vanished (unsubscribed / refreshed away).
     *  Consumes entries as it goes; returns false when the queue is empty. */
    private fun advanceToQueueHead(): Boolean {
        val a = app.applicationContext as App
        while (true) {
            val item = a.queue.popHead() ?: return false
            val sub = a.subs.bySlug(item.slug) ?: continue
            val episode = a.feeds.get(item.slug)?.episodes?.firstOrNull { it.guid == item.guid }
                ?: continue
            if (a.downloadManager.fileFor(sub, episode) == null) {
                a.downloadManager.enqueue(sub, episode)
            }
            play(sub, episode, fromQueueAdvance = true)
            return true
        }
    }

    // --- persistence -----------------------------------------------------

    private fun startTicker() {
        ticker?.cancel()
        val stallWatch = StallWatch()
        val suspendGapWatch = SuspendGapWatch()
        ticker = scope.launch {
            while (true) {
                val c = _controller.value
                // No item on the player (cold start, restore pending): keep the
                // card's saved position rather than overwriting it with the
                // empty player's 0.
                if (c?.currentMediaItem != null) _positionMs.value = c.currentPosition
                checkSkipLast()
                val now = SystemClock.elapsedRealtime()
                // Whole-process suspension: the ticker runs at a 500 ms cadence,
                // so a far larger gap means every thread of this process stopped
                // at once — the cached-app freezer suspending a process demoted
                // to cached state (the 2026-12-30 stops: media3 had lost the
                // foreground service and could not regain it from the
                // background, and the player kept claiming isPlaying while the
                // frozen process produced no audio). A frozen process records
                // nothing while frozen, so this only lands on unfreeze, with the
                // evidence the frozen state left behind. A long main-thread
                // stall stretches the same gap; the anr watcher's events tell
                // the two apart in analysis.
                suspendGapWatch.onTick(c?.currentPosition ?: -1L, now)?.let { gap ->
                    Telemetry.event(
                        "playback_suspend",
                        mapOf(
                            "gapMs" to gap.gapMs,
                            "positionBeforeMs" to gap.positionMsBefore,
                            "positionMs" to gap.positionMsAfter,
                            "positionAdvancedMs" to (gap.positionMsAfter - gap.positionMsBefore)
                                .coerceAtLeast(0)
                        ) + stallEvidence(c)
                    )
                }
                if (c != null && c.currentMediaItem?.mediaId?.startsWith(SENTINEL_MEDIA_ID_PREFIX) != true) {
                    // Sink stall: READY + isPlaying, but the playhead crawls (no
                    // BUFFERING event exists for it). Reported once per stall and
                    // once on recovery — the 2026-12-03 stop ran on 16 s of media
                    // in 54 s of wall time and nothing recorded that.
                    stallWatch.onTick(c.currentPosition, c.isPlaying, c.playbackParameters.speed, now)
                        ?.let { s ->
                            Telemetry.event(
                                "playback_stall",
                                mapOf(
                                    "phase" to s.event.name.lowercase(),
                                    "windowMs" to s.windowMs,
                                    "expectedMs" to s.expectedMs,
                                    "advancedMs" to s.advancedMs,
                                    "positionMs" to c.currentPosition,
                                    "speed" to c.playbackParameters.speed
                                ) + stallEvidence(c)
                            )
                            // The renderer stalled while the intent to play is
                            // intact and nothing suppresses it: a seek to the
                            // current position restarts the render pipeline
                            // without moving the playhead. Fires once per stall
                            // episode (StallWatch emits STALLED once); if the
                            // sink recovered on its own this never runs, and if
                            // it plays on afterwards the following windows
                            // record RECOVERED.
                            if (
                                s.event == StallWatch.Event.STALLED &&
                                c.playWhenReady &&
                                c.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
                            ) {
                                c.seekTo(c.currentPosition)
                                Telemetry.event(
                                    "playback_stall_recover",
                                    mapOf("positionMs" to c.currentPosition) + stallEvidence(c)
                                )
                            }
                        }
                }
                delay(500)
            }
        }
        pushJob?.cancel()
        pushJob = scope.launch {
            while (true) {
                delay(5000)
                if (_controller.value?.isPlaying == true) {
                    saveCurrent(finished = false)
                    pushCurrent(finished = false)
                }
            }
        }
    }

    /** Renderer and focus state at the moment of a stall/suspension detection:
     *  the shared evidence payload — renderer state, suppression, focus flag,
     *  service-foreground state — none of which the silent 2026-12-30 stops
     *  carried. Names match PlaybackTelemetry's vocabulary. */
    private fun stallEvidence(c: MediaController?): Map<String, Any?> {
        val a = app.applicationContext as? App
        val suppression = c?.playbackSuppressionReason
        return mapOf(
            "state" to when (c?.playbackState) {
                Player.STATE_IDLE -> "IDLE"
                Player.STATE_BUFFERING -> "BUFFERING"
                Player.STATE_READY -> "READY"
                Player.STATE_ENDED -> "ENDED"
                null -> "NONE"
                else -> "UNKNOWN(${c.playbackState})"
            },
            "suppression" to when (suppression) {
                null, Player.PLAYBACK_SUPPRESSION_REASON_NONE -> "NONE"
                Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS ->
                    "TRANSIENT_AUDIO_FOCUS_LOSS"
                Player.PLAYBACK_SUPPRESSION_REASON_UNSUITABLE_AUDIO_OUTPUT ->
                    "UNSUITABLE_AUDIO_OUTPUT"
                Player.PLAYBACK_SUPPRESSION_REASON_UNSUITABLE_AUDIO_ROUTE ->
                    "UNSUITABLE_AUDIO_ROUTE"
                else -> "UNKNOWN($suppression)"
            },
            "playWhenReady" to (c?.playWhenReady == true),
            "isPlaying" to (c?.isPlaying == true),
            "serviceForeground" to PlaybackForeground.active.value,
            "focusPaused" to FocusPause.active.value,
            "foreground" to (a?.uiResumed == true),
            "screenInteractive" to (a?.screenInteractive() == true)
        )
    }

    private fun onEnded() {
        endedKey = currentKey
        saveCurrent(finished = true)
        pushCurrent(finished = true)
        // Queue-strict advance: the Up Next queue replaces the old
        // next-unfinished-episode-in-feed-order behavior. Empty queue = stop.
        if (!advanceToQueueHead()) {
            val c = _controller.value ?: return
            // Nothing queued: leave a single ended item (the pre-sentinel
            // shape). A play press then restarts the episode instead of
            // falling into the end sentinel's silence, and the card degrades
            // to the dim arrows this state always had. Already paused on the
            // END_OF_MEDIA_ITEM path; the pause covers the transition
            // fallback, where playWhenReady would still be set.
            commandPause("ended_queue_empty")
            lastEpisodeItem?.let { c.setMediaItem(it) }
        }
    }

    /** Skip-last: while playing, reaching the point skipLastSec before
     *  the true end counts as the end of the episode. Same finish path
     *  as a natural end (mark finished, push, queue-strict advance);
     *  with an empty queue playback pauses on the finished episode.
     *  Playing-only: a paused seek into the outro must not advance. */
    private fun checkSkipLast() {
        val c = _controller.value ?: return
        if (!c.isPlaying) return
        val key = currentKey ?: return
        if (skipLastFiredKey == key) return
        val a = app.applicationContext as App
        val sub = a.subs.bySlug(key.first) ?: return
        if (sub.skipLastSec <= 0) return
        val duration = c.duration
        if (!SkipPolicy.shouldFinishAt(
                c.currentPosition, sub.skipFirstSec, sub.skipLastSec, duration
            )
        ) return
        skipLastFiredKey = key
        Telemetry.event(
            "skip_last_fired",
            mapOf(
                "positionMs" to c.currentPosition,
                "durationMs" to duration,
                "skipLastSec" to sub.skipLastSec
            )
        )
        saveCurrent(finished = true)
        pushCurrent(finished = true)
        if (!advanceToQueueHead()) commandPause("skip_last_queue_empty")
    }

    private fun saveCurrent(finished: Boolean, mutate: (com.connor.podcasts.data.EpisodeState) -> com.connor.podcasts.data.EpisodeState = { it }) {
        val key = currentKey ?: return
        val c = _controller.value ?: return
        val a = app.applicationContext as App
        val onSentinel = c.currentMediaItem?.mediaId
            ?.startsWith(SENTINEL_MEDIA_ID_PREFIX) == true
        // While the player window is a sentinel (empty-queue natural end),
        // the controller's position/duration read belongs to the sentinel,
        // not the episode: skip the routine saves outright so neither the
        // position nor durationMs can be polluted by the 200 ms silence. The
        // one write that MUST pass is onEnded's finished mark (finished=true,
        // right at the auto transition, still on the sentinel window).
        if (onSentinel && !finished) return
        val livePos = if (c.currentMediaItem == null) null else c.currentPosition
        if (positionTracker.isGuarded(livePos) && !guardedSaveLogged) {
            guardedSaveLogged = true
            Telemetry.event(
                "position_save_guarded",
                mapOf(
                    "keptMs" to positionTracker.effectivePositionMs(livePos),
                    "controllerMs" to (livePos ?: 0L)
                )
            )
        }
        a.episodes.update(key.first, key.second) { base ->
            mutate(base).copy(
                positionMs = positionTracker.effectivePositionMs(livePos),
                durationMs = if (!onSentinel && c.duration > 0) c.duration else base.durationMs,
                // finished=true is written by onEnded() at STATE_ENDED. The
                // isPlaying=false that media3 fires right after the natural
                // end also lands here with finished=false — without the
                // ENDED guard it clobbered the mark milliseconds after
                // every completed episode (caught by 35-remember-last's
                // finished leg: positionMs 3006/3000 with finished=false).
                // Only the UI's explicit mark-unplayed may clear it. The
                // markPlayedKey clause extends the same protection to the
                // hold-to-mark-played button: its mark lands mid-episode,
                // and the pause it triggers (empty queue) must not wipe it.
                finished = finished || (base.finished &&
                    (c.playbackState == Player.STATE_ENDED || key == markPlayedKey ||
                        key == endedKey))
            )
        }.also { next ->
            // Same values into the mini-player card (tiny prefs write):
            // the next cold start's bar and seek label read this position.
            a.lastPlayed.saveProgress(key.first, key.second, next.positionMs, next.durationMs, next.finished)
        }
    }

    private fun pushCurrent(finished: Boolean) {
        val key = currentKey ?: return
        val a = app.applicationContext as App
        a.episodes.get(key.first, key.second)?.let { state ->
            scope.launch { sync.pushEp(state) }
        }
    }

    /** A silent, never-played window for the session timeline. The only
     *  requirements are that ExoPlayer can prepare it (it is a bundled
     *  250 ms silence wav) and that nothing about it ever reaches the
     *  UI, persistence, or the Wear card — it exists purely so the
     *  timeline HAS a previous and a next window (see loadEpisode).
     *  android.resource URIs resolve on the service side, same app. */
    private fun sentinelItem(which: String): MediaItem =
        MediaItem.Builder()
            .setMediaId(SENTINEL_MEDIA_ID_PREFIX + which)
            .setUri("android.resource://${app.packageName}/raw/podcasts_sentinel")
            .build()

    private fun publish() {
        val c = _controller.value
        val item = c?.currentMediaItem
        if (c == null || item == null) {
            // Empty player: the cold-start card (if any) stays on screen
            // until the restore resolves.
            _nowPlaying.value = card
            return
        }
        // A sentinel window is never "what's playing" from the UI's point of
        // view: it only exists so the Wear card's arrows enable. Keep the
        // last real state instead of publishing blank metadata for silence.
        if (item.mediaId.startsWith(SENTINEL_MEDIA_ID_PREFIX)) return
        val parts = item.mediaId.split('\t', limit = 2)
        if (parts.size != 2) {
            _nowPlaying.value = null
            return
        }
        currentKey = parts[0] to parts[1]
        // Live state supersedes the card from here on.
        card = null
        _nowPlaying.value = NowPlaying(
            slug = parts[0],
            guid = parts[1],
            title = item.mediaMetadata.title?.toString() ?: parts[1],
            podcast = item.mediaMetadata.artist?.toString() ?: parts[0],
            isPlaying = c.isPlaying,
            durationMs = c.duration.takeIf { it > 0 } ?: 0L,
            coverUrl = coverFor(parts[0], item)
        )
    }

    /** Cover for the published episode: memory cache, else the item's own
     *  artwork URI (restore / session resumption carry it), else whatever
     *  cover the same podcast's previous now-playing value had. Only a full
     *  miss asks the background loader for the feed (the version collector
     *  in the init block re-publishes when it lands) — never a disk read
     *  here on the main thread. */
    private fun coverFor(slug: String, item: MediaItem): String? {
        val feeds = (app.applicationContext as? App)?.feeds
        val cover = feeds?.peek(slug)?.coverUrl
            ?: item.mediaMetadata.artworkUri?.toString()
            ?: _nowPlaying.value?.takeIf { it.slug == slug }?.coverUrl
        if (cover == null) feeds?.loadAsync(slug)
        return cover
    }

    companion object {
        private const val TAG = "PlayerConnection"

        /** mediaId prefix of the silent sentinel windows around the playing
         *  episode (see loadEpisode). Must NOT collide with the
         *  "<slug>\t<guid>" episode mediaIds and must survive the
         *  session→app round trip unchanged (it does: mediaId is echoed
         *  verbatim by the media session). */
        const val SENTINEL_MEDIA_ID_PREFIX = "podcasts-sentinel:"

        /** Audiobooks' numbers, kept: a hung pull never blocks longer than
         *  this, and repeats are throttled to one per interval. */
        private const val REMOTE_PULL_TIMEOUT_MS = 2_000L
        private const val RECONCILE_MIN_INTERVAL_MS = 5_000L
        private const val SEEK_HISTORY_DEDUP_MS = 1_000L
    }
}
