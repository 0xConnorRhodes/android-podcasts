package com.connor.podcasts2.player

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
import com.connor.podcasts2.App
import com.connor.podcasts2.data.Episode
import com.connor.podcasts2.data.Subscription
import com.connor.podcasts2.sync.SyncEngine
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
                pendingPlay?.let { pair: Pair<Subscription, Episode> ->
                    pendingPlay = null
                    play(pair.first, pair.second)
                }
            } catch (e: Exception) {
                Log.w(TAG, "controller connect failed", e)
            }
        }, ContextCompat.getMainExecutor(app))
    }

    /** Play an episode: local file if downloaded, else stream the enclosure. */
    fun play(sub: Subscription, episode: Episode) {
        val a = app.applicationContext as App
        val file = a.downloadManager.fileFor(sub, episode)
        val uri: Uri = file?.let { Uri.fromFile(it) }
            ?: Uri.parse(com.connor.podcasts2.data.enclosureTransportUrl(episode.enclosureUrl))
        val state = a.episodes.get(sub.slug, episode.guid)
        val startMs = when {
            state == null || state.finished -> 0L
            else -> state.positionMs
        }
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

        val c = _controller.value ?: run {
            pendingPlay = sub to episode
            connect()
            return
        }
        c.setMediaItem(item, startMs)
        c.playbackParameters = PlaybackParameters(state?.speed ?: 1f)
        c.prepare()
        c.play()
        publish()

        // Apply this subscription's preamp.
        Preamp.set(com.connor.podcasts2.data.effectiveGainDb(sub, a.settings.defaultGainDb.value))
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

    /** Jump to the next unfinished episode of the current podcast (the same
     *  auto-advance onEnded uses, minus the finished mark). */
    fun skipToNext() {
        val a = app.applicationContext as App
        val key = currentKey ?: return
        val sub = a.subs.bySlug(key.first) ?: return
        val snapshot = a.feeds.get(key.first) ?: return
        val idx = snapshot.episodes.indexOfFirst { it.guid == key.second }
        if (idx < 0) return
        for (next in snapshot.episodes.subList(idx + 1, snapshot.episodes.size)) {
            val st = a.episodes.get(key.first, next.guid)
            if (st?.finished == true) continue
            saveCurrent(finished = false)
            if (a.downloadManager.fileFor(sub, next) == null) {
                a.downloadManager.enqueue(sub, next)
            }
            play(sub, next)
            return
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
        val a = app.applicationContext as App
        val key = currentKey ?: return
        val sub = a.subs.bySlug(key.first) ?: return
        val snapshot = a.feeds.get(key.first) ?: return
        val idx = snapshot.episodes.indexOfFirst { it.guid == key.second }
        if (idx < 0) return
        // auto-advance to the next unfinished episode in feed order
        for (next in snapshot.episodes.subList(idx + 1, snapshot.episodes.size)) {
            val st = a.episodes.get(key.first, next.guid)
            if (st?.finished == true) continue
            if (a.downloadManager.fileFor(sub, next) == null) {
                a.downloadManager.enqueue(sub, next)
            }
            play(sub, next)
            return
        }
    }

    private fun saveCurrent(finished: Boolean, mutate: (com.connor.podcasts2.data.EpisodeState) -> com.connor.podcasts2.data.EpisodeState = { it }) {
        val key = currentKey ?: return
        val c = _controller.value ?: return
        val a = app.applicationContext as App
        a.episodes.update(key.first, key.second) { base ->
            mutate(base).copy(
                positionMs = c.currentPosition.coerceAtLeast(0),
                durationMs = if (c.duration > 0) c.duration else base.durationMs,
                finished = finished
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
