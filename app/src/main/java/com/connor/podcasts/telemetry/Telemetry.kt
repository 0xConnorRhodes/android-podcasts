package com.connor.podcasts.telemetry

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.connor.podcasts.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local diagnostics: app events and crash records appended to a file in
 * the app's own storage. Nothing ever leaves the device — there is no
 * network client here at all. Recording is off by default (Settings >
 * Diagnostics); the flag is re-read for every event, so turning it on
 * takes effect without a restart.
 *
 * Performance contract — diagnostics must never cost frame time:
 *  - [event] only snapshots a small map onto a concurrent queue and returns.
 *    No JSON, no locks on the caller.
 *  - A dedicated `telemetry` thread (NOT Dispatchers.IO — sync and downloads
 *    share that) coalesces ~75 ms of events and appends them as one file
 *    write, so bursts are one write, not N.
 *  - Sync-push timing is folded into in-memory counters ([recordSyncPush]);
 *    one `sync_push_rollup` per minute of playback instead of per-push noise.
 *  - [installAnrWatcher] watches for ≥4 s main-thread stalls (the "input lag"
 *    class of bug) and emits one `anr` event with blockedMs + the sampled
 *    main stack after recovery.
 *
 * File shape: files/telemetry/events.jsonl, one JSON doc per line, same
 * doc shape the old server telemetry used (type, device, session, ts,
 * source_hash, payload) — so existing analysis of an e2e run's evidence
 * stream reads the file unchanged. Crash and ANR snapshots persist to
 * last_crash.json / last_anr.json first, so a crash killed before the
 * next flush still lands in the file on the next launch.
 */
object Telemetry {
    private const val TAG = "Telemetry"
    const val EVENTS_FILE = "telemetry/events.jsonl"
    private const val CRASH_FILE = "last_crash.json"
    private const val ANR_FILE = "last_anr.json"
    private const val COALESCE_MS = 75L
    private const val MAX_BATCH = 64
    private const val ROLLUP_INTERVAL_MS = 60_000L
    private const val ANR_POLL_INTERVAL_MS = 2_000L
    private const val ANR_REPORT_THRESHOLD_MS = 4_000L

    private val dispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "telemetry").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val rng = SecureRandom()
    private val queue = ConcurrentLinkedQueue<PendingEvent>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val workerStarted = AtomicBoolean(false)
    private val anrWatcherStarted = AtomicBoolean(false)

    private var device: String = "unknown"
    private var sourceHash: String = BuildConfig.SOURCE_HASH
    private var session: String = newId()
    private var filesDir: File? = null

    /** Read per event: Settings re-reads a prefs-backed StateFlow, which is
     *  an in-memory map read — cheap on any caller thread. Wired by App to
     *  the diagnostics toggle. */
    @Volatile
    private var enabled: () -> Boolean = { false }

    // Aggregated sync-push metrics, flushed + reset by the rollup timer.
    private val metricsLock = Any()
    private var pushCount = 0L
    private var pushOk = 0L
    private var pushFail = 0L
    private var pushDurationSumMs = 0L
    private var pushDurationMinMs = Long.MAX_VALUE
    private var pushDurationMaxMs = 0L
    private var rollupJob: kotlinx.coroutines.Job? = null

    fun init(context: Context, diagnosticsEnabled: () -> Boolean = { false }) {
        filesDir = context.filesDir
        device = "${Build.MANUFACTURER}-${Build.MODEL}"
        enabled = diagnosticsEnabled
        startWorker()
    }

    /** This process's diagnostics session id (every doc's `session` field).
     *  For tests and e2e scenarios that need to pull their own events. */
    fun sessionId(): String = session

    /** The local diagnostics events file to share, or null when nothing
     *  was recorded yet. Never fabricates an empty file. */
    fun eventsFile(): File? {
        val dir = filesDir ?: return null
        return shareableEventsFile(dir)
    }

    /** Fire-and-forget. Cheap enough to call from a Compose pointer handler:
     *  one queue add + one trySend. Dropped when recording is off. */
    fun event(type: String, payload: Map<String, Any?> = emptyMap()) {
        if (!enabled()) return
        queue.add(
            PendingEvent(
                type = type,
                payload = if (payload.isEmpty()) emptyMap() else HashMap(payload),
                ts = Instant.now().toString()
            )
        )
        wake.trySend(Unit)
    }

    /** Fold one sync-push result into the rolling counters. One
     *  synchronized block, no I/O; flushed as a rollup by [setActive]. */
    fun recordSyncPush(durationMs: Long, success: Boolean) {
        synchronized(metricsLock) {
            pushCount++
            if (success) pushOk++ else pushFail++
            pushDurationSumMs += durationMs
            if (durationMs < pushDurationMinMs) pushDurationMinMs = durationMs
            if (durationMs > pushDurationMaxMs) pushDurationMaxMs = durationMs
        }
    }

    /**
     * Start (active = true) or stop (active = false) the periodic sync rollup.
     * Tie this to play/pause so rollups only accrue while listening; a final
     * rollup flushes on stop.
     */
    fun setActive(active: Boolean) {
        if (active) {
            if (rollupJob?.isActive == true) return
            rollupJob = scope.launch {
                while (true) {
                    delay(ROLLUP_INTERVAL_MS)
                    emitRollup()
                }
            }
        } else {
            rollupJob?.cancel()
            rollupJob = null
            scope.launch { emitRollup() }
        }
    }

    fun reportCrash(thread: Thread, throwable: Throwable) {
        val payload = JSONObject().apply {
            put("thread", thread.name)
            put("exception", throwable.javaClass.name)
            put("message", throwable.message ?: "")
            put("stack", throwable.stackTraceToString())
        }
        val doc = baseDoc("crash", Instant.now().toString(), payload).apply {
            put("_id", "crash-${System.currentTimeMillis()}-${newId()}")
        }
        runCatching {
            val f = File(filesDir, CRASH_FILE)
            f.parentFile?.mkdirs()
            f.writeText(doc.toString())
        }
        appendEvent(doc)
        Log.e(TAG, "crash on ${thread.name}: $throwable")
    }

    /** Move a crash persisted by a process that died mid-write into the
     *  events file (then remove the pending copy). */
    fun flushPendingCrash() {
        flushPersisted(CRASH_FILE)
    }

    /** Same for an ANR snapshot persisted mid-stall. */
    fun flushPendingAnr() {
        flushPersisted(ANR_FILE)
    }

    private fun flushPersisted(file: String) {
        val dir = filesDir ?: return
        scope.launch {
            val f = File(dir, file)
            if (!f.exists()) return@launch
            runCatching {
                appendEvent(JSONObject(f.readText()))
            }
            runCatching { f.delete() }
        }
    }

    /**
     * Main-thread stall detection: a daemon thread posts a latch to the main
     * looper every [ANR_POLL_INTERVAL_MS]. If the main thread doesn't answer
     * within the interval, sample its stack; a stall that is NOT idle parking
     * in `MessageQueue.next` and lasts ≥ [ANR_REPORT_THRESHOLD_MS] emits one
     * `anr` event after recovery with blockedMs + the sampled stack. A
     * snapshot is persisted while still stuck, so a stall ended by process
     * death (ANR dialog → user closes app) still leaves a trace.
     */
    fun installAnrWatcher() {
        if (!anrWatcherStarted.compareAndSet(false, true)) return
        val mainHandler = Handler(Looper.getMainLooper())
        Thread({
            var stuckSinceMs = 0L
            var stuckStack: String? = null
            var snapshotSent = false
            while (true) {
                val latch = CountDownLatch(1)
                mainHandler.post { latch.countDown() }
                val responsive = latch.await(ANR_POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)
                // Monotonic: a wall-clock jump mid-stall would corrupt blockedMs.
                val now = SystemClock.elapsedRealtime()
                if (responsive) {
                    val blockedMs = now - stuckSinceMs
                    if (stuckSinceMs != 0L && blockedMs >= ANR_REPORT_THRESHOLD_MS) {
                        event(
                            "anr",
                            mapOf(
                                "phase" to "recovered",
                                "blockedMs" to blockedMs,
                                "stack" to stuckStack,
                                "threads" to threadSnapshot()
                            )
                        )
                        runCatching { File(filesDir, ANR_FILE).delete() }
                    }
                    stuckSinceMs = 0L
                    stuckStack = null
                    snapshotSent = false
                } else {
                    if (stuckSinceMs == 0L) {
                        val main = mainStackEntry()
                        // Idle only when the TOP frame is MessageQueue.next
                        // (epoll wait); the class also appears mid-stack on
                        // real stalls, which must not read as idle.
                        val parkedIdle = main != null &&
                            main.value.firstOrNull()?.className == "android.os.MessageQueue"
                        if (!parkedIdle) {
                            stuckSinceMs = now
                            stuckStack = main?.value?.joinToString("\n") { "  at $it" }
                                ?: "main thread not found"
                        }
                    } else if (!snapshotSent && now - stuckSinceMs >= ANR_REPORT_THRESHOLD_MS) {
                        snapshotSent = true
                        val blockedSoFarMs = now - stuckSinceMs
                        persistAnr(blockedSoFarMs, stuckStack)
                        event(
                            "anr",
                            mapOf(
                                "phase" to "snapshot",
                                "blockedMs" to blockedSoFarMs,
                                "stack" to stuckStack,
                                "threads" to threadSnapshot()
                            )
                        )
                    }
                }
            }
        }, "anr-watcher").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
            start()
        }
    }

    /** The events file under an app files dir that is safe to share, or
     *  null when nothing was recorded yet. The missing-file case stays a
     *  null and is never turned into an empty file. */
    fun shareableEventsFile(filesDir: File): File? {
        return File(filesDir, EVENTS_FILE).takeIf { it.exists() }
    }

    private fun mainStackEntry(): Map.Entry<Thread, Array<StackTraceElement>>? =
        Thread.getAllStackTraces().entries.firstOrNull { it.key.name == "main" }

    /** Write the stall snapshot to disk (picked up by [flushPendingAnr] on
     *  the next launch) and into the live events file. */
    private fun persistAnr(blockedMs: Long, stack: String?) {
        val payload = JSONObject().apply {
            put("phase", "snapshot")
            put("blockedMs", blockedMs)
            put("stack", stack ?: "")
            put("threads", threadSnapshot())
        }
        val doc = baseDoc("anr", Instant.now().toString(), payload).apply {
            put("_id", "anr-${System.currentTimeMillis()}-${newId()}")
        }
        runCatching {
            val f = File(filesDir, ANR_FILE)
            f.parentFile?.mkdirs()
            f.writeText(doc.toString())
        }
        appendEvent(doc)
    }

    /** One `name: state` line per thread; BLOCKED threads also get a short stack. */
    private fun threadSnapshot(): String =
        Thread.getAllStackTraces().entries.joinToString("\n") { (thread, frames) ->
            buildString {
                append(thread.name)
                append(": ")
                append(thread.state)
                if (thread.state == Thread.State.BLOCKED) {
                    frames.take(5).forEach {
                        append("\n  at ")
                        append(it)
                    }
                }
            }
        }

    private fun startWorker() {
        if (!workerStarted.compareAndSet(false, true)) return
        scope.launch {
            for (signal in wake) {
                delay(COALESCE_MS)
                flushQueue()
            }
        }
    }

    private fun flushQueue() {
        while (true) {
            val batch = ArrayList<PendingEvent>(MAX_BATCH)
            while (batch.size < MAX_BATCH) {
                val next = queue.poll() ?: break
                batch.add(next)
            }
            if (batch.isEmpty()) return
            appendEvents(batch.map { docFrom(it) })
        }
    }

    private fun emitRollup() {
        val count: Long
        val ok: Long
        val fail: Long
        val sumMs: Long
        var minMs: Long
        val maxMs: Long
        synchronized(metricsLock) {
            count = pushCount
            ok = pushOk
            fail = pushFail
            sumMs = pushDurationSumMs
            minMs = pushDurationMinMs
            maxMs = pushDurationMaxMs
            pushCount = 0L
            pushOk = 0L
            pushFail = 0L
            pushDurationSumMs = 0L
            pushDurationMinMs = Long.MAX_VALUE
            pushDurationMaxMs = 0L
        }
        if (count == 0L) return
        if (minMs == Long.MAX_VALUE) minMs = 0L
        event(
            "sync_push_rollup",
            mapOf(
                "count" to count,
                "ok" to ok,
                "fail" to fail,
                "avgMs" to (sumMs / count),
                "minMs" to minMs,
                "maxMs" to maxMs,
                "windowMs" to ROLLUP_INTERVAL_MS
            )
        )
    }

    /** Append one doc to events.jsonl on the telemetry thread. */
    private fun appendEvent(doc: JSONObject) {
        scope.launch { appendEvents(listOf(doc)) }
    }

    private fun appendEvents(docs: List<JSONObject>) {
        val dir = filesDir ?: return
        runCatching {
            val f = File(dir, EVENTS_FILE)
            f.parentFile?.mkdirs()
            synchronized(this@Telemetry) {
                f.appendText(docs.joinToString("") { it.toString() + "\n" })
            }
        }
    }

    private fun docFrom(event: PendingEvent): JSONObject =
        baseDoc(event.type, event.ts, toJson(event.payload).takeIf { event.payload.isNotEmpty() })

    private fun baseDoc(type: String, ts: String, payloadJson: JSONObject?): JSONObject {
        val doc = JSONObject()
        if (payloadJson != null) doc.put("payload", payloadJson)
        doc.put("type", type)
        doc.put("device", device)
        doc.put("session", session)
        doc.put("ts", ts)
        doc.put("source_hash", sourceHash)
        return doc
    }

    private fun toJson(map: Map<String, Any?>): JSONObject {
        val o = JSONObject()
        for ((k, v) in map) {
            when (v) {
                null -> {}
                is Map<*, *> -> @Suppress("UNCHECKED_CAST") o.put(k, toJson(v as Map<String, Any?>))
                is List<*> -> o.put(k, JSONArray(v))
                is Number, is Boolean, is String -> o.put(k, v)
                else -> o.put(k, v.toString())
            }
        }
        return o
    }

    private fun newId(): String {
        val bytes = ByteArray(8)
        rng.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private data class PendingEvent(
        val type: String,
        val payload: Map<String, Any?>,
        val ts: String
    )
}
