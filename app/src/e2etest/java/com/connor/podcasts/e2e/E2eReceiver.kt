package com.connor.podcasts.e2e

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.connor.podcasts.App
import com.connor.podcasts.clip.ClipSession
import com.connor.podcasts.data.QueueItem
import com.connor.podcasts.data.slugFromFeedUrl
import com.connor.podcasts.player.PlaybackCommands
import com.connor.podcasts.telemetry.Telemetry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Host-driven test commands for device e2e runs — e2etest build type only
 * (src/e2etest; in no released APK). `scripts/android-e2e/podcasts/
 * 89-transition-focus-stop.sh` drives it with
 *
 *     adb shell am broadcast -W -n <pkg>/com.connor.podcasts.e2e.E2eReceiver \
 *         -a com.connor.podcasts.e2e.COMMAND --es cmd <command> [--es|--ei|--el key value]
 *
 * Commands (all best-effort; every one ends by rewriting `files/e2e/state.json`,
 * which the scenario reads back with `run-as <pkg> cat files/e2e/state.json`):
 *
 *  state                           the state file only
 *  configure url= db= [user= password=]
 *                                  write the sync connection + enable local
 *                                  diagnostics (SettingsStore setters, the
 *                                  same path the Settings UI's Save uses)
 *  configure_feed url= [key=]      write the feed server base + api key
 *                                  (SettingsStore setters, the same path
 *                                  the Settings UI's Save uses)
 *  seed feedUrl= title= count=     add the fixture feed, wait for its cache,
 *                                  queue its first `count` episodes
 *  play index=                     play queue entry / feed episode `index`
 *                                  through the same PlayerConnection.play a
 *                                  UI tap uses
 *  pause_app                       a pause issued by the app's own controller
 *                                  (PlayerConnection.togglePlayPause — the
 *                                  calibration leg; origin=e2e_command)
 *  focus holdMs=                   an audio-focus probe in THIS process:
 *                                  request AUDIOFOCUS_GAIN_TRANSIENT like a
 *                                  second media app, abandon after holdMs
 *  focus_release                   abandon the probe's focus now
 *  pull                            SyncEngine.pull() (what a RefreshWorker
 *                                  run, a connectivity regain or a foreground
 *                                  visit triggers in production)
 *  clip_preview startDeltaMs= endDeltaMs=
 *                                  open a ClipSession on the loaded episode
 *                                  and start its preview (PlayerScreen's
 *                                  Preview button, minus the UI)
 *  seek positionMs=                seekTo (a paused or suppressed seek moves
 *                                  the playhead without isPlaying)
 *  speed speed=                    set the playback speed
 *  mark msg=                       a logcat + telemetry marker
 *
 * Everything that touches the player runs on the main thread (a
 * MediaController call from another thread throws).
 */
class E2eReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val cmd = intent.getStringExtra("cmd") ?: "state"
        val app = context.applicationContext as App
        val pending = goAsync()
        app.applicationScope.launch {
            val error = try {
                execute(context, app, cmd, intent)
                null
            } catch (e: Throwable) {
                Log.e(TAG, "command $cmd failed", e)
                "${e.javaClass.simpleName}: ${e.message}"
            }
            try {
                writeState(app, cmd, error)
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun execute(context: Context, app: App, cmd: String, intent: Intent): Unit =
        when (cmd) {
            "state" -> Unit

            // Configure sync + diagnostics the way the Settings UI would:
            // write the store directly (the same code path the Save button
            // uses). The scenario runs this before seeding, so sync pushes
            // and the diagnostics file are live from the first event.
            "configure" -> {
                val url = intent.getStringExtra("url") ?: error("url required")
                val db = intent.getStringExtra("db") ?: error("db required")
                val user = intent.getStringExtra("user") ?: "e2e"
                val password = intent.getStringExtra("password") ?: "e2e-password"
                app.settings.setCouchUrl(url)
                app.settings.setCouchDbName(db)
                app.settings.setCouchUser(user)
                app.settings.setCouchPassword(password)
                app.settings.setDiagnosticsEnabled(true)
            }

            // Configure the feed server the way the Settings UI's Save
            // button does (the same SettingsStore setters), so the
            // channel-registration path in the add dialog is live.
            "configure_feed" -> {
                val base = intent.getStringExtra("url") ?: error("url required")
                app.settings.setFeedServerBase(base)
                app.settings.setFeedServerKey(intent.getStringExtra("key") ?: "e2e-key")
            }

            "seed" -> {
                val url = intent.getStringExtra("feedUrl") ?: error("feedUrl required")
                val title = intent.getStringExtra("title") ?: "E2E Transition Fixture"
                val count = intent.getIntExtra("count", 0)
                val slug = slugFromFeedUrl(url)
                val existing = app.subs.bySlug(slug)
                if (existing == null) app.addSubscription(url, title, "e2e")
                // addSubscription fetches the feed off its own coroutine; the
                // queue needs the parsed cache (or the feed read it kicks).
                val deadline = System.currentTimeMillis() + 60_000
                while (System.currentTimeMillis() < deadline) {
                    val n = app.feeds.peek(slug)?.episodes?.size ?: 0
                    if (n >= maxOf(count, 1)) break
                    if (existing == null && app.feeds.peek(slug) == null) app.feeds.loadAsync(slug)
                    delay(500)
                }
                withContext(Dispatchers.Main) {
                    app.queue.replaceAll(emptyList())
                    val episodes = app.feeds.get(slug)?.episodes.orEmpty()
                    episodes.take(count).forEach { app.queue.addLast(QueueItem(slug, it.guid)) }
                }
            }

            "play" -> withContext(Dispatchers.Main) {
                val index = intent.getIntExtra("index", 0)
                val queue = app.queue.items.value
                val item = queue.getOrNull(index)
                val sub = item?.let { app.subs.bySlug(it.slug) } ?: app.subs.subs.value.firstOrNull { !it.deleted }
                    ?: error("no subscription; seed first")
                val episode = item?.let { app.feeds.get(it.slug)?.episodes?.firstOrNull { e -> e.guid == it.guid } }
                    ?: app.feeds.get(sub.slug)?.episodes?.getOrNull(index)
                    ?: error("no episode at index $index")
                PlaybackCommands.reset()
                app.player.play(sub, episode)
            }

            "pause_app" -> withContext(Dispatchers.Main) {
                PlaybackCommands.reset()
                app.player.togglePlayPause("e2e_command")
            }

            "focus" -> {
                val holdMs = intent.getLongExtra("holdMs", 10_000L)
                releaseFocus(context)
                val am = context.getSystemService(AudioManager::class.java)
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setOnAudioFocusChangeListener { /* the probe never reacts to a loss */ }
                    .build()
                val granted = am.requestAudioFocus(request)
                probe = Probe(request, Handler(Looper.getMainLooper()))
                probe?.handler?.postDelayed({ runCatching { am.abandonAudioFocusRequest(request) } }, holdMs)
                focusResult = if (granted == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) "granted" else "denied($granted)"
            }

            "focus_release" -> {
                releaseFocus(context)
            }

            "pull" -> {
                runBlocking { withTimeout(45_000) { app.sync.pull() } }
            }

            "clip_preview" -> withContext(Dispatchers.Main) {
                val startDelta = intent.getLongExtra("startDeltaMs", -10_000L)
                val endDelta = intent.getLongExtra("endDeltaMs", 30_000L)
                val clip = ClipSession(app)
                clip.open()
                clip.adjustStart(startDelta)
                clip.adjustEnd(endDelta)
                clip.preview()
                lastClip = clip
            }

            "seek" -> withContext(Dispatchers.Main) {
                app.player.seekTo(intent.getLongExtra("positionMs", 0L))
            }

            "speed" -> withContext(Dispatchers.Main) {
                app.player.setSpeed(intent.getFloatExtra("speed", 1f))
            }

            "mark" -> {
                val msg = intent.getStringExtra("msg") ?: ""
                Log.i("E2eMark", msg)
                Telemetry.event("e2e_mark", mapOf("msg" to msg))
            }

            else -> error("unknown command: $cmd")
        }

    /** The player/controller state the scenario asserts on, read on main. */
    private suspend fun writeState(app: App, cmd: String, error: String?) {
        val state = withContext(Dispatchers.Main) {
            // A device-side change (app-standby whitelist, Wi-Fi) does not
            // re-announce itself to an already-running process: re-read.
            app.network.refresh()
            val c = app.player.controller.value
            val np = app.player.nowPlaying.value
            JSONObject().apply {
                put("ts", java.time.Instant.now().toString())
                put("cmd", cmd)
                if (error != null) put("error", error)
                put("session", Telemetry.sessionId())
                put("online", app.network.online.value)
                put("uiResumed", app.uiResumed)
                put("screenInteractive", app.screenInteractive())
                put("subs", app.subs.live().size)
                put("queue", JSONArray().apply { app.queue.items.value.forEach { put(it.guid) } })
                put(
                    "nowPlaying",
                    np?.let {
                        JSONObject().put("slug", it.slug).put("guid", it.guid)
                            .put("title", it.title).put("isPlaying", it.isPlaying)
                    } ?: JSONObject.NULL
                )
                if (c != null) {
                    put("positionMs", c.currentPosition)
                    put("durationMs", c.duration)
                    put("playWhenReady", c.playWhenReady)
                    put("isPlaying", c.isPlaying)
                    put("playbackState", c.playbackState)
                    put("suppression", c.playbackSuppressionReason)
                    put("speed", c.playbackParameters.speed)
                }
                focusResult?.let { put("focus", it) }
            }
        }
        withContext(Dispatchers.IO) {
            val f = File(app.filesDir, "e2e/state.json")
            f.parentFile?.mkdirs()
            val tmp = File(f.path + ".tmp")
            tmp.writeText(state.toString())
            tmp.renameTo(f)
        }
    }

    private class Probe(val request: AudioFocusRequest, val handler: Handler)

    private companion object {
        const val TAG = "E2eReceiver"
        const val ACTION = "com.connor.podcasts.e2e.COMMAND"

        @Volatile
        private var probe: Probe? = null

        @Volatile
        private var focusResult: String? = null

        @Volatile
        private var lastClip: ClipSession? = null

        fun releaseFocus(context: Context) {
            val p = probe ?: return
            probe = null
            p.handler.removeCallbacksAndMessages(null)
            val am = context.getSystemService(AudioManager::class.java)
            runCatching { am.abandonAudioFocusRequest(p.request) }
        }
    }
}
