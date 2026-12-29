package com.connor.podcasts.clip

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.transformer.ExportException
import com.connor.podcasts.App
import com.connor.podcasts.data.enclosureTransportUrl
import com.connor.podcasts.telemetry.Telemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.IOException

/** One-shot result of a clip save, for snackbars on the player screen. */
sealed interface ClipViewEffect {
    data object Saved : ClipViewEffect

    /** [reason] is a short technical cause (e.g. "I/O error 2005") or null when unknown. */
    data class SaveFailed(val reason: String? = null) : ClipViewEffect
}

private const val DEFAULT_PREVIEW_SPEED = 2f

/**
 * Why an armed preview stops at this tick: "episode" (the player moved to
 * another episode), "end" (the playhead reached the clip end), "paused"
 * (the listener paused — playWhenReady went false), or null (keep going).
 *
 * The old rule also stopped on `isPlaying != true`. isPlaying drops for a
 * transient audio-focus loss and for a buffering stall while playWhenReady
 * stays set — playback the listener expects to come back on its own. A
 * preview tick landing in that window (the seek to the clip start on a
 * streaming episode goes through BUFFERING; a skip from the notification
 * during a call moves the playhead) ended the preview with an unconditional
 * pause(): a programmatic `setPlayWhenReady(false)`, reported as
 * USER_REQUEST, that turned the auto-resuming interruption into a permanent
 * stop. playWhenReady is the listener's intent; only its fall ends the
 * preview. Unit-tested in ClipPreviewStopTest.
 *
 * With the focus policy back (PlaybackFocusController), a focus claim
 * pauses via playWhenReady too — so the tick also reads FocusPause: a
 * focus pause the controller intends to resume is not the listener's
 * intent and must not end the preview (the same role media3's
 * suppression reason played when this rule was written).
 */
/** Whether a stopped preview's pre-preview position may be seeked back to:
 *  only while the player still holds the previewed episode. (The stop that
 *  ends a preview at the episode's own end runs inside the queue advance,
 *  one main turn before nowPlaying names the next episode.) */
internal fun previewRestoreApplies(
    previewKey: Pair<String, String>,
    nowPlayingKey: Pair<String, String>?
): Boolean = nowPlayingKey == previewKey

internal fun clipPreviewStopReason(
    switchedEpisode: Boolean,
    playWhenReady: Boolean,
    endReached: Boolean,
    focusPaused: Boolean
): String? = when {
    switchedEpisode -> "episode"
    endReached -> "end"
    focusPaused -> null
    !playWhenReady -> "paused"
    else -> null
}

/**
 * Selection state for the clip being cut from the current episode. Null
 * values mean "not set yet"; [startMs]/[endMs] are always within the episode.
 */
data class ClipViewState(
    val slug: String,
    val guid: String,
    val durationMs: Long,
    val startMs: Long,
    val endMs: Long?,
    val nowMs: Long?,
    val previewing: Boolean,
    val previewSpeed: Float,
    val saving: Boolean
) {
    val lengthMs: Long?
        get() = endMs?.let { it - startMs }?.takeIf { it > 0 }

    val canSave: Boolean
        get() = lengthMs != null && !saving

    val canPreview: Boolean
        get() = lengthMs != null && !previewing && !saving

    val canSetEndFromCurrent: Boolean
        get() = nowMs == null || nowMs > startMs
}

/**
 * State holder behind the player screen's clip panel. While the panel is
 * open the surrounding playback controls stay usable, so the selection can
 * be moved with the regular seek and play controls; this class follows the
 * position flow for "use current position" and auto-stops the preview when
 * it reaches the clip end.
 *
 * Mirrors the audiobook player's ClipViewModel, minus bookmarks (the
 * podcast app has none) and chapter scoping (episodes are single files).
 */
class ClipSession(
    private val app: App,
    private val exporter: ClipExporter = ClipExporter(app)
) {
    /** Clip selection, null while clip mode is closed. */
    val clipState: StateFlow<ClipViewState?> get() = _clipState
    private val _clipState = MutableStateFlow<ClipViewState?>(null)

    val viewEffects: Flow<ClipViewEffect> get() = _viewEffects
    private val _viewEffects = MutableSharedFlow<ClipViewEffect>(extraBufferCapacity = 1)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var prePreviewPosition: Long? = null
    private var prePreviewSpeed: Float? = null
    private var prePreviewKey: Pair<String, String>? = null
    private var previewArmed = false

    init {
        // Follow the player's position while clip mode is open: refreshes the
        // "now" marker used for end-point validation and auto-stops previews.
        scope.launch {
            app.player.positionMs.collect { pos ->
                val state = _clipState.value ?: return@collect
                if (state.previewing) {
                    handlePreviewTick(state, pos)
                } else {
                    _clipState.value = state.copy(nowMs = pos)
                }
            }
        }
    }

    /** Open clip mode with the start point at the current position. */
    fun open() {
        if (_clipState.value != null) return
        val now = app.player.nowPlaying.value ?: return
        val position = app.player.positionMs.value.coerceAtLeast(0)
        val duration = episodeDurationMs(now.durationMs)
        _clipState.value = ClipViewState(
            slug = now.slug,
            guid = now.guid,
            durationMs = duration,
            startMs = position.coerceIn(0, duration),
            endMs = null,
            nowMs = position,
            previewing = false,
            previewSpeed = DEFAULT_PREVIEW_SPEED,
            saving = false
        )
    }

    fun close() {
        stopPreview(restore = true, reason = "close")
        _clipState.value = null
    }

    /** Called when the player screen leaves composition: stops the preview
     * so no background work outlives the screen. */
    fun dispose() {
        if (_clipState.value != null) close()
        scope.cancel()
    }

    fun setStartFromCurrentPosition() {
        val state = _clipState.value ?: return
        val pos = app.player.positionMs.value
        _clipState.value = state.copy(
            startMs = pos.coerceIn(0, state.durationMs),
            // A new start invalidates the old end.
            endMs = state.endMs?.takeIf { it > pos },
            nowMs = pos
        )
    }

    fun setEndFromCurrentPosition() {
        val state = _clipState.value ?: return
        val pos = app.player.positionMs.value
        val endMs = pos.coerceIn(state.startMs + 1, state.durationMs)
        _clipState.value = state.copy(endMs = endMs, nowMs = pos)
    }

    fun adjustStart(deltaMs: Long) {
        val state = _clipState.value ?: return
        val maxStart = ((state.endMs ?: state.durationMs) - 1).coerceAtLeast(0)
        val newStart = (state.startMs + deltaMs).coerceIn(0, maxStart)
        _clipState.value = state.copy(startMs = newStart)
    }

    fun adjustEnd(deltaMs: Long) {
        val state = _clipState.value ?: return
        val baseEnd = state.endMs ?: state.startMs
        val newEnd = (baseEnd + deltaMs).coerceIn(state.startMs + 1, state.durationMs)
        _clipState.value = state.copy(endMs = newEnd)
    }

    fun setPreviewSpeed(speed: Float) {
        val state = _clipState.value ?: return
        if (!state.previewing) {
            _clipState.value = state.copy(previewSpeed = speed)
        }
    }

    /** Jump to the clip start and play at the preview speed, remembering
     * position and speed to restore on stop. */
    fun preview() {
        val state = _clipState.value ?: return
        val endMs = state.endMs ?: return
        if (state.previewing || state.saving || endMs <= state.startMs) return
        val now = app.player.nowPlaying.value ?: return
        prePreviewPosition = app.player.positionMs.value
        prePreviewSpeed = app.player.controller.value?.playbackParameters?.speed ?: 1f
        prePreviewKey = now.slug to now.guid
        previewArmed = false
        _clipState.value = _clipState.value?.copy(previewing = true, nowMs = state.startMs)
        // recordHistory=false: preview seeks are temporary (stopPreview seeks
        // back) and must not pollute the previous-positions list.
        app.player.seekTo(state.startMs, recordHistory = false)
        app.player.setSpeed(state.previewSpeed)
        Telemetry.event(
            "clip_preview_start",
            mapOf(
                "slug" to now.slug,
                "guid" to now.guid,
                "startMs" to state.startMs,
                "endMs" to endMs,
                "fromMs" to prePreviewPosition
            )
        )
        app.player.play()
    }

    fun stopPreview() = stopPreview(restore = true, reason = "user")

    private fun stopPreview(restore: Boolean, reason: String) {
        val state = _clipState.value ?: return
        if (!state.previewing) return
        _clipState.value = state.copy(previewing = false)
        Telemetry.event(
            "clip_preview_stop",
            mapOf(
                "slug" to state.slug,
                "guid" to state.guid,
                "reason" to reason,
                // playWhenReady is the intent to play. False here means
                // something already paused (the user, focus, the episode's
                // end); the old unconditional pause() then logged a second
                // "USER_REQUEST" stop for an already-stopped player.
                "wasPlaying" to (app.player.controller.value?.playWhenReady == true),
                "positionMs" to app.player.positionMs.value
            )
        )
        if (app.player.controller.value?.playWhenReady == true) app.player.pause()
        if (restore) {
            // The speed is a global setting, not the episode's: restore it
            // now, before the next load reads it.
            prePreviewSpeed?.let { app.player.setSpeed(it) }
            // The position is the episode's, and this stop can run inside
            // the queue advance: a preview whose clip end is the episode's
            // end meets the END_OF_MEDIA_ITEM pause, PlayerConnection's
            // onEnded -> loadEpisode sets the position flow BEFORE publish()
            // has switched nowPlaying to the next episode, and the tick
            // lands here. A seek issued now goes to the NEW item: on the
            // phone the next episode's first saved position was the
            // previous episode's pre-preview position (89-transition-focus-
            // stop, leg 7b). Defer one main turn and seek only while the
            // player still holds the previewed episode. Posted, not run on
            // this class's scope: dispose() cancels that right after
            // close(), and leaving the player screen mid-preview must still
            // restore the position.
            val key = state.slug to state.guid
            val target = prePreviewPosition
            if (target != null) {
                Handler(Looper.getMainLooper()).post {
                    val now = app.player.nowPlaying.value
                    if (previewRestoreApplies(key, now?.let { it.slug to it.guid })) {
                        app.player.seekTo(target, recordHistory = false)
                    }
                }
            }
        }
        prePreviewPosition = null
        prePreviewSpeed = null
        prePreviewKey = null
    }

    private fun handlePreviewTick(state: ClipViewState, pos: Long) {
        val endMs = state.endMs
        if (!previewArmed) {
            // Ignore stale reads from before the seek to the clip start took
            // effect.
            if (app.player.nowPlaying.value?.isPlaying == true && pos < (endMs ?: Long.MAX_VALUE)) {
                previewArmed = true
            }
            return
        }
        val switchedEpisode = app.player.nowPlaying.value?.let {
            (it.slug to it.guid) != prePreviewKey
        } ?: true
        val endReached = endMs != null && pos >= endMs
        val playWhenReady = app.player.controller.value?.playWhenReady == true
        val stopFor = clipPreviewStopReason(
            switchedEpisode,
            playWhenReady,
            endReached,
            focusPaused = com.connor.podcasts.player.FocusPause.active.value
        )
        if (stopFor != null) {
            // Restoring the old position after the user moved to another
            // episode mid-preview would yank playback back; just stop.
            stopPreview(restore = !switchedEpisode, reason = stopFor)
        }
    }

    /** Export the selection as .m4a into [folderUri]. Local file if
     * downloaded, else the episode's enclosure URL (Transformer streams it). */
    fun saveClip(folderUri: Uri, fileName: String) {
        val state = _clipState.value ?: return
        val endMs = state.endMs ?: return
        val startMs = state.startMs
        val sub = app.subs.bySlug(state.slug)
        val episode = app.feeds.get(state.slug)?.episodes?.firstOrNull { it.guid == state.guid }
        if (sub == null || episode == null) {
            scope.launch { _viewEffects.tryEmit(ClipViewEffect.SaveFailed(null)) }
            return
        }
        val sourceUri = app.downloadManager.fileFor(sub, episode)?.let { Uri.fromFile(it) }
            ?: Uri.parse(enclosureTransportUrl(episode.enclosureUrl))
        Telemetry.event(
            "clip_export_started",
            mapOf(
                "slug" to state.slug,
                "guid" to state.guid,
                "startMs" to startMs,
                "endMs" to endMs,
                "source" to (sourceUri.scheme ?: "unknown")
            )
        )
        scope.launch {
            _clipState.value = _clipState.value?.copy(saving = true)
            val effect = try {
                val result = exporter.export(
                    sourceUri = sourceUri,
                    startMs = startMs,
                    endMs = endMs,
                    folderUri = folderUri,
                    fileName = fileName.trim()
                )
                Telemetry.event(
                    "clip_export_saved",
                    mapOf(
                        "slug" to state.slug,
                        "path" to result.path,
                        "mime" to result.mime,
                        "durationMs" to result.durationMs,
                        "bytes" to result.outputBytes
                    )
                )
                ClipViewEffect.Saved
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Telemetry.event(
                    "clip_export_failed",
                    mapOf(
                        "slug" to state.slug,
                        "guid" to state.guid,
                        "startMs" to startMs,
                        "endMs" to endMs,
                        "errorCode" to (e as? ExportException)?.errorCode,
                        "errorType" to exportErrorReason(e),
                        "message" to e.message
                    )
                )
                ClipViewEffect.SaveFailed(exportErrorReason(e))
            }
            _clipState.value = _clipState.value?.copy(saving = false)
            _viewEffects.tryEmit(effect)
        }
    }

    private fun episodeDurationMs(fallback: Long): Long {
        app.player.controller.value?.duration?.takeIf { it > 0 }?.let { return it }
        return fallback
    }
}
