package com.connor.podcasts2.download

import android.content.Context
import com.connor.podcasts2.data.DownloadRecord
import com.connor.podcasts2.data.DownloadState
import com.connor.podcasts2.data.DownloadStore
import com.connor.podcasts2.data.Episode
import com.connor.podcasts2.data.Subscription
import com.connor.podcasts2.net.FeedFetcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException

/**
 * Serial download queue for episode enclosures into the app-private
 * Podcasts dir (no permissions needed). Two transports, one code path:
 * public feeds stream straight from the host; /feeds enclosures may reply
 * 202 + Retry-While while the server yt-dlps the video, so the worker polls
 * until the file is ready. Partial downloads resume via Range on retry.
 */
class DownloadManager(
    context: Context,
    private val client: OkHttpClient,
    private val store: DownloadStore,
    private val fetcher: FeedFetcher
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(1) // one transfer at a time
    private val running = mutableMapOf<String, Job>()
    private val rootDir: File = context.applicationContext
        .getExternalFilesDir(null)?.resolve("Podcasts")
        ?: context.applicationContext.filesDir.resolve("Podcasts")

    fun root(): File = rootDir

    /** Local file for a downloaded episode, or null when not on disk. */
    fun fileFor(sub: Subscription, episode: Episode): File? {
        store.get(sub.slug, episode.guid)?.let { rec ->
            if (rec.state == DownloadState.DONE && rec.fileName.isNotBlank()) {
                val f = rootDir.resolve(rec.fileName)
                if (f.isFile) return f
            }
        }
        return null
    }

    fun enqueue(sub: Subscription, episode: Episode) {
        val existing = store.get(sub.slug, episode.guid)
        if (existing?.state == DownloadState.RUNNING || existing?.state == DownloadState.QUEUED) return
        if (fileFor(sub, episode) != null) return
        store.upsert(
            DownloadRecord(
                slug = sub.slug,
                guid = episode.guid,
                state = DownloadState.QUEUED,
                fileName = "${sub.slug}/${fileNameFor(episode)}"
            )
        )
        start(sub, episode)
    }

    fun retry(sub: Subscription, episode: Episode) {
        store.upsert(
            DownloadRecord(
                slug = sub.slug,
                guid = episode.guid,
                state = DownloadState.QUEUED,
                fileName = "${sub.slug}/${fileNameFor(episode)}"
            )
        )
        start(sub, episode)
    }

    fun delete(sub: Subscription, episode: Episode) {
        val key = sub.slug to episode.guid
        running[key.second]?.cancel()
        val rec = store.get(sub.slug, episode.guid) ?: return
        if (rec.fileName.isNotBlank()) {
            rootDir.resolve(rec.fileName).delete()
            rootDir.resolve(rec.fileName + ".part").delete()
        }
        store.remove(sub.slug, episode.guid)
    }

    /** Delete a whole podcast's folder + records (local unsubscribe). */
    fun removeFolder(slug: String) {
        store.records.value.values.filter { it.slug == slug }.forEach {
            store.remove(slug, it.guid)
        }
        rootDir.resolve(slug).deleteRecursively()
    }

    private fun start(sub: Subscription, episode: Episode) {
        val key = episode.guid
        synchronized(running) {
            if (running.containsKey(key)) return
            val job = scope.launch {
                gate.withPermit {
                    runDownload(sub, episode)
                }
                synchronized(running) { running.remove(key) }
            }
            running[key] = job
        }
    }

    private suspend fun runDownload(sub: Subscription, episode: Episode) {
        val url = com.connor.podcasts2.data.enclosureTransportUrl(episode.enclosureUrl)
        val apiKey = if (FeedFetcher.isApiUrl(url)) com.connor.podcasts2.BuildConfig.SERVER_API_KEY else null
        var target = rootDir.resolve("${sub.slug}/${fileNameFor(episode)}")
        val initialPart = File(target.path + ".part")
        target.parentFile?.mkdirs()

        var record = store.get(sub.slug, episode.guid)?.copy(state = DownloadState.RUNNING, error = null)
            ?: DownloadRecord(slug = sub.slug, guid = episode.guid, state = DownloadState.RUNNING, fileName = "${sub.slug}/${fileNameFor(episode)}")
        store.upsert(record)

        try {
            // 202-poll loop: the server may still be yt-dlp-ing the file.
            var attempts = 0
            while (true) {
                attempts++
                val resumeFrom = if (initialPart.isFile) initialPart.length() else 0
                val builder = Request.Builder().url(url).get()
                apiKey?.let { builder.header("x-api-key", it) }
                if (resumeFrom > 0) builder.header("Range", "bytes=$resumeFrom-")

                client.newCall(builder.build()).execute().use { resp ->
                    when {
                        resp.code == 202 -> {
                            if (attempts >= 90) throw IOException("server never produced the file")
                            val wait = (resp.header("Retry-After")?.toIntOrNull() ?: 10).coerceIn(3, 30)
                            store.upsert(record.copy(state = DownloadState.RUNNING, bytes = 0, totalBytes = 0))
                            delay(wait * 1000L)
                        }
                        !resp.isSuccessful && resp.code != 206 -> throw IOException("HTTP ${resp.code}")
                        else -> {
                            // The server names the file (Content-Disposition,
                            // e.g. feeds "<videoId>.m4a") — adopt its extension
                            // when the URL didn't already give us one.
                            resp.header("Content-Disposition")
                                ?.let { CD_FILENAME.find(it)?.groupValues?.get(1) }
                                ?.let { name ->
                                    val clean = name.substringAfterLast('/').substringAfterLast('\\')
                                    if (clean.isNotBlank() && clean != target.name &&
                                        target.name.substringBeforeLast('.') == clean.substringBeforeLast('.')) {
                                        val promoted = target.parentFile!!.resolve(clean)
                                        if (!promoted.isFile) {
                                            target = promoted
                                            record = record.copy(fileName = "${sub.slug}/${target.name}")
                                        }
                                    }
                                }
                            val part = File(target.path + ".part")
                            val appending = resumeFrom > 0 && resp.code == 206 && part.path == initialPart.path
                            val body = resp.body ?: throw IOException("empty body")
                            val total = if (appending) resumeFrom + (body.contentLength()) else body.contentLength()
                            val out = java.io.RandomAccessFile(part, "rw").apply {
                                seek(if (appending) resumeFrom else 0)
                                setLength(if (appending) resumeFrom else 0)
                            }
                            var written = if (appending) resumeFrom else 0
                            try {
                                val buf = ByteArray(64 * 1024)
                                val input = body.byteStream()
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    written += n
                                    store.upsert(
                                        record.copy(
                                            state = DownloadState.RUNNING,
                                            bytes = written,
                                            totalBytes = if (total > 0) total else 0,
                                            fileName = "${sub.slug}/${target.name}"
                                        )
                                    )
                                }
                            } finally {
                                out.close()
                            }
                            if (part.renameTo(target)) {
                                store.upsert(
                                    record.copy(
                                        state = DownloadState.DONE,
                                        bytes = target.length(),
                                        totalBytes = target.length(),
                                        fileName = "${sub.slug}/${target.name}"
                                    )
                                )
                                return
                            } else {
                                throw IOException("rename failed")
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            val cancelled = e is kotlinx.coroutines.CancellationException
            store.upsert(
                record.copy(
                    state = if (cancelled) DownloadState.PAUSED else DownloadState.FAILED,
                    error = if (cancelled) null else (e.message ?: e.javaClass.simpleName)
                )
            )
            if (cancelled) throw e
        }
    }

    companion object {
        private val CD_FILENAME = Regex("filename=\"([^\"]+)\"")

        /** File name for an episode: guid (sanitized) + extension from the
         *  enclosure URL or type; falls back to .mp3. */
        fun fileNameFor(episode: Episode): String {
            val safeGuid = episode.guid.replace(Regex("[^A-Za-z0-9._-]+"), "_").take(120)
            val extFromUrl = Regex("\\.([A-Za-z0-9]{2,4})(?:\\?|$)").find(episode.enclosureUrl)
                ?.groupValues?.get(1)?.lowercase()
            val extFromType = when (episode.enclosureType?.lowercase()) {
                "audio/mpeg", "audio/mp3" -> "mp3"
                "audio/mp4", "audio/x-m4a", "audio/aac" -> "m4a"
                "audio/ogg" -> "ogg"
                "audio/opus" -> "opus"
                "audio/flac" -> "flac"
                "audio/wav" -> "wav"
                else -> null
            }
            val ext = extFromUrl?.takeIf { it.length in 2..4 } ?: extFromType ?: "mp3"
            return "$safeGuid.$ext"
        }
    }
}
