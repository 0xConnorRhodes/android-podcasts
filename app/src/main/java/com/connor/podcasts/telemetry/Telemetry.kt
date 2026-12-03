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
import okhttp3.Credentials
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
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
 * Best-effort telemetry + crash reporting into `podcasts-telemetry`
 * (same shape as the other apps: see
 * $home_repo/apps/android/learnings/telemetry-batch-and-ui-thread.md).
 *
 * Performance contract — telemetry must never cost frame time:
 *  - [event] only snapshots a small map onto a concurrent queue and returns.
 *    No JSON, no network, no locks on the caller.
 *  - A dedicated `telemetry` thread (NOT Dispatchers.IO — sync and downloads
 *    share that) coalesces ~75 ms of events and POSTs `_bulk_docs`, so bursts
 *    are one request, not N.
 *  - The HTTP client is separate from the sync client with tight timeouts and
 *    max 2 in-flight requests; a slow db.example.com can never queue
 *    behind or starve playback sync.
 *  - Sync-push timing is folded into in-memory counters ([recordSyncPush]);
 *    one `sync_push_rollup` per minute of playback instead of per-push noise.
 *  - [installAnrWatcher] watches for ≥4 s main-thread stalls (the "input lag"
 *    class of bug) and emits one `anr` event with blockedMs + the sampled
 *    main stack after recovery.
 */
object Telemetry {
    private const val TAG = "Telemetry"
    // Build-variant dependent: the e2etest build type writes the test-named
    // database (app/build.gradle.kts), never this one.
    private val DB_NAME: String = BuildConfig.TELEMETRY_DB_NAME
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

    private var endpoint: String? = null
    private var authHeader: String = ""
    private var device: String = "unknown"
    private var sourceHash: String = BuildConfig.SOURCE_HASH
    private var session: String = newId()
    private var filesDir: File? = null

    // Aggregated sync-push metrics, flushed + reset by the rollup timer.
    private val metricsLock = Any()
    private var pushCount = 0L
    private var pushOk = 0L
    private var pushFail = 0L
    private var pushDurationSumMs = 0L
    private var pushDurationMinMs = Long.MAX_VALUE
    private var pushDurationMaxMs = 0L
    private var rollupJob: kotlinx.coroutines.Job? = null

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .dispatcher(
                Dispatcher().apply {
                    maxRequests = 2
                    maxRequestsPerHost = 2
                }
            )
            .build()
    }

    fun init(context: Context) {
        filesDir = context.filesDir
        endpoint = "${BuildConfig.COUCH_URL.trimEnd('/')}/$DB_NAME"
        authHeader = Credentials.basic(BuildConfig.COUCH_USER, BuildConfig.COUCH_PASSWORD)
        device = "${Build.MANUFACTURER}-${Build.MODEL}"
        startWorker()
    }

    /** This process's telemetry session id (every doc's `session` field).
     *  For tests and e2e scenarios that need to pull their own events. */
    fun sessionId(): String = session

    fun ensureDb() {
        scope.launch { ensureDbBlocking() }
    }

    /** Fire-and-forget. Cheap enough to call from a Compose pointer handler:
     *  one queue add + one trySend. */
    fun event(type: String, payload: Map<String, Any?> = emptyMap()) {
        if (endpoint == null) return
        queue.add(
            PendingEvent(
                type = type,
                payload = if (payload.isEmpty()) emptyMap() else HashMap(payload),
                ts = Instant.now().toString()
            )
        )
        wake.trySend(Unit)
    }

    /** Fold one CouchDB push result into the rolling counters. One
     *  synchronized block, no network; flushed as a rollup by [setActive]. */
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
        val ep = endpoint
        if (ep != null) putDoc("$ep/${enc(doc.optString("_id"))}", doc)
        Log.e(TAG, "crash on ${thread.name}: $throwable")
    }

    fun flushPendingCrash() {
        flushPersisted(CRASH_FILE, "crash")
    }

    /** Re-send an ANR snapshot persisted by a process that died mid-stall. */
    fun flushPendingAnr() {
        flushPersisted(ANR_FILE, "anr")
    }

    private fun flushPersisted(file: String, prefix: String) {
        val ep = endpoint ?: return
        val dir = filesDir ?: return
        scope.launch {
            val f = File(dir, file)
            if (!f.exists()) return@launch
            runCatching {
                val doc = JSONObject(f.readText())
                val id = doc.optString("_id", "$prefix-${newId()}")
                putDoc("$ep/${enc(id)}", doc)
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
     * snapshot is persisted + sent while still stuck, so a stall ended by
     * process death (ANR dialog → user closes app) still leaves a trace.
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

    private fun mainStackEntry(): Map.Entry<Thread, Array<StackTraceElement>>? =
        Thread.getAllStackTraces().entries.firstOrNull { it.key.name == "main" }

    /** Write the stall snapshot to disk and try to send it immediately. */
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
        endpoint?.let { putDoc("$it/${enc(doc.optString("_id"))}", doc) }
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
        val ep = endpoint ?: return
        while (true) {
            val batch = ArrayList<PendingEvent>(MAX_BATCH)
            while (batch.size < MAX_BATCH) {
                val next = queue.poll() ?: break
                batch.add(next)
            }
            if (batch.isEmpty()) return
            if (!postBulk(ep, batch)) {
                for (e in batch) post(ep, docFrom(e))
            }
        }
    }

    private fun emitRollup() {
        val count: Long
        val ok: Long
        val fail: Long
        val sumMs: Long
        var minMs: Long
        var maxMs: Long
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

    private fun ensureDbBlocking() {
        val ep = endpoint ?: return
        runCatching {
            val req = Request.Builder().url(ep)
                .header("Authorization", authHeader)
                .put(EMPTY_BODY.toRequestBody(JSON))
                .build()
            client.newCall(req).execute().close()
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

    private fun postBulk(urlBase: String, batch: List<PendingEvent>): Boolean {
        val docs = JSONArray()
        for (e in batch) docs.put(docFrom(e))
        val body = JSONObject().put("docs", docs)
        var code = httpPost("$urlBase/_bulk_docs", body) ?: return false
        if (code == 404) {
            ensureDbBlocking()
            code = httpPost("$urlBase/_bulk_docs", body) ?: return false
        }
        return code in 200..299
    }

    private fun post(url: String, doc: JSONObject) {
        var code = httpPost(url, doc) ?: return
        if (code == 404) {
            ensureDbBlocking()
            httpPost(url, doc)
        }
    }

    private fun httpPost(url: String, doc: JSONObject): Int? = runCatching {
        val req = Request.Builder().url(url)
            .header("Authorization", authHeader)
            .header("Content-Type", "application/json; charset=utf-8")
            .post(doc.toString().toRequestBody(JSON))
            .build()
        client.newCall(req).execute().use { it.code }
    }.getOrNull()

    private fun putDoc(url: String, doc: JSONObject) {
        runCatching {
            val req = Request.Builder().url(url)
                .header("Authorization", authHeader)
                .header("Content-Type", "application/json; charset=utf-8")
                .put(doc.toString().toRequestBody(JSON))
                .build()
            client.newCall(req).execute().close()
        }
    }

    private fun newId(): String {
        val bytes = ByteArray(8)
        rng.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")

    private data class PendingEvent(
        val type: String,
        val payload: Map<String, Any?>,
        val ts: String
    )

    private val JSON = "application/json; charset=utf-8".toMediaType()
    private const val EMPTY_BODY = ""
}
