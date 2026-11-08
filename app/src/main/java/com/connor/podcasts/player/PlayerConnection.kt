package com.connor.podcasts.player

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.connor.podcasts.App
import com.connor.podcasts.data.Episode
import com.connor.podcasts.data.LastPlayedStore
import com.connor.podcasts.data.RestoreDecision
import com.connor.podcasts.data.Subscription
import com.connor.podcasts.data.enclosureTransportUrl
import com.connor.podcasts.data.decideRestore
import com.connor.podcasts.data.effectiveGainDb
import com.connor.podcasts.sync.SyncEngine
import com.connor.podcasts.telemetry.Telemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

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
    val coverUrl: String? = null
)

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
    private var pendingPlay: Pair<Subscription, Episode>? = null
    private var ticker: Job? = null
    private var pushJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun connect() {
        if (_controller.value != null) return
        val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()
        future.addListener({
            try {
                val c = future.get()
                c.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        publish()
                        if (playbackState == Player.STATE_ENDED) onEnded()
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        publish()
                        saveCurrent(finished = false)
                        if (!isPlaying) pushCurrent(finished = false)
                        // Rollup timer runs only while listening; a final
                        // rollup flushes on pause.
                        Telemetry.setActive(isPlaying)
                    }

                    override fun onPlaybackParametersChanged(params: PlaybackParameters) {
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
     *  [startPositionMs] overrides the saved resume position (chapter taps). */
    fun play(sub: Subscription, episode: Episode, startPositionMs: Long? = null) {
        val a = app.applicationContext as App
        a.queue.remove(sub.slug, episode.guid)
        // The durable "what was I playing" pointer (survives process death,
        // app updates, days of inactivity). Written on every playback start,
        // including queue auto-advance (that goes through here too).
        a.lastPlayed.set(sub.slug, episode.guid)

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
        loadEpisode(c, sub, episode, startPositionMs ?: startMs, startPlayback = true)
    }

    /** Bring back the last-played episode after process death. Paused — the
     *  user taps play to continue (Connor's call: no surprise audio on
     *  open). Kept separate from [play]: a restore must NOT consume a queue
     *  entry and must NOT overwrite the pointer. */
    private fun tryRestoreLastPlayed(c: MediaController) {
        if (c.currentMediaItem != null) return // live playback, nothing to do
        val a = app.applicationContext as App
        val last = a.lastPlayed.get() ?: return
        val sub = a.subs.bySlug(last.slug)
        val episode = a.feeds.get(last.slug)?.episodes?.firstOrNull { it.guid == last.guid }
        val decision = decideRestore(sub, episode, a.episodes.get(last.slug, last.guid))
        Telemetry.event(
            "last_played_restore",
            mapOf(
                "result" to decision.name,
                "ageMs" to (System.currentTimeMillis() - last.savedAtMs)
            )
        )
        when (decision) {
            RestoreDecision.RESTORE_PAUSED -> loadEpisode(
                c, sub!!, episode!!,
                a.episodes.get(last.slug, last.guid)?.positionMs ?: 0L,
                startPlayback = false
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

    /** Shared load path for play + restore: build the MediaItem, seek to
     *  [startMs], prepare; play only when [startPlayback]. */
    private fun loadEpisode(
        c: MediaController,
        sub: Subscription,
        episode: Episode,
        startMs: Long,
        startPlayback: Boolean
    ) {
        val a = app.applicationContext as App
        val file = a.downloadManager.fileFor(sub, episode)
        val uri: Uri = file?.let { Uri.fromFile(it) }
            ?: Uri.parse(enclosureTransportUrl(episode.enclosureUrl))
        val state = a.episodes.get(sub.slug, episode.guid)
        currentKey = sub.slug to episode.guid

        val item = MediaItem.Builder()
            .setMediaId("${sub.slug}\t${episode.guid}")
            .setUri(uri)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(episode.title)
                    .setArtist(sub.title)
                    .build()
            )
            .build()

        c.setMediaItem(item, startMs)
        c.playbackParameters = PlaybackParameters(state?.speed ?: 1f)
        c.prepare()
        if (startPlayback) c.play()
        publish()

        // Apply this subscription's preamp (also for a paused restore —
        // resuming goes through controller.play(), which never re-sets it).
        Preamp.set(effectiveGainDb(sub, a.settings.defaultGainDb.value))
    }

    fun seekTo(ms: Long) {
        _controller.value?.seekTo(ms.coerceAtLeast(0))
        saveCurrent(finished = false)
    }

    fun skip(deltaSec: Int) {
        val c = _controller.value ?: return
        c.seekTo((c.currentPosition + deltaSec * 1000L).coerceAtLeast(0))
        saveCurrent(finished = false)
    }

    fun setSpeed(speed: Float) {
        _controller.value?.playbackParameters = PlaybackParameters(speed)
    }

    fun togglePlayPause() {
        val c = _controller.value ?: return
        if (c.isPlaying) c.pause() else c.play()
    }

    /** Direct play/pause, for the clip preview restore path. */
    fun play() {
        _controller.value?.play()
    }

    fun pause() {
        _controller.value?.pause()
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
            play(sub, episode)
            return true
        }
    }

    // --- persistence -----------------------------------------------------

    private fun startTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            while (true) {
                _positionMs.value = _controller.value?.currentPosition ?: 0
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

    private fun onEnded() {
        saveCurrent(finished = true)
        pushCurrent(finished = true)
        // Queue-strict advance: the Up Next queue replaces the old
        // next-unfinished-episode-in-feed-order behavior. Empty queue = stop.
        advanceToQueueHead()
    }

    private fun saveCurrent(finished: Boolean, mutate: (com.connor.podcasts.data.EpisodeState) -> com.connor.podcasts.data.EpisodeState = { it }) {
        val key = currentKey ?: return
        val c = _controller.value ?: return
        val a = app.applicationContext as App
        a.episodes.update(key.first, key.second) { base ->
            mutate(base).copy(
                positionMs = c.currentPosition.coerceAtLeast(0),
                durationMs = if (c.duration > 0) c.duration else base.durationMs,
                // finished=true is written by onEnded() at STATE_ENDED. The
                // isPlaying=false that media3 fires right after the natural
                // end also lands here with finished=false — without the
                // ENDED guard it clobbered the mark milliseconds after
                // every completed episode (caught by 35-remember-last's
                // finished leg: positionMs 3006/3000 with finished=false).
                // Only the UI's explicit mark-unplayed may clear it.
                finished = finished || (base.finished && c.playbackState == Player.STATE_ENDED)
            )
        }
    }

    private fun pushCurrent(finished: Boolean) {
        val key = currentKey ?: return
        val a = app.applicationContext as App
        a.episodes.get(key.first, key.second)?.let { state ->
            scope.launch { sync.pushEp(state) }
        }
    }

    private fun publish() {
        val c = _controller.value
        val item = c?.currentMediaItem
        if (c == null || item == null) {
            _nowPlaying.value = null
            return
        }
        val parts = item.mediaId.split('\t', limit = 2)
        if (parts.size != 2) {
            _nowPlaying.value = null
            return
        }
        currentKey = parts[0] to parts[1]
        _nowPlaying.value = NowPlaying(
            slug = parts[0],
            guid = parts[1],
            title = item.mediaMetadata.title?.toString() ?: parts[1],
            podcast = item.mediaMetadata.artist?.toString() ?: parts[0],
            isPlaying = c.isPlaying,
            durationMs = c.duration.takeIf { it > 0 } ?: 0L,
            coverUrl = (app.applicationContext as? App)?.feeds?.get(parts[0])?.coverUrl
        )
    }

    companion object {
        private const val TAG = "PlayerConnection"
    }
}
