package com.connor.podcasts.download

import kotlinx.coroutines.delay
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** A download failure. [retryable] marks transient faults (network, 5xx,
 *  truncated body) where the persisted partial makes a later resume cheap. */
class DownloadException(message: String, val retryable: Boolean = true) : IOException(message)

/**
 * One enclosure transfer to `<target>.part`, promoted to [target] only when
 * the byte count is proven complete. No Android, no store: the caller owns
 * persistence and scheduling (DownloadWorker), the engine owns HTTP resume
 * correctness. Extracted from the pre-v310 DownloadManager, which ran the
 * same loop on a plain app-process coroutine: screen-off / Doze could kill
 * the process mid-transfer, the record stayed RUNNING forever, and nothing
 * re-queued it.
 *
 * Resume rules (each one is a corruption or data-loss case without it):
 *  - Resume sends `Range: bytes=<part length>-` plus `If-Range: <etag>`
 *    when an ETag is known, so a replaced file cannot be spliced onto a
 *    stale partial (a 200 reply to an If-Range mismatch restarts cleanly).
 *  - A 206 is trusted only when its Content-Range starts exactly at the
 *    requested offset. Any other start discards the partial and restarts
 *    from zero, once.
 *  - A 200 reply to a Range request means the server ignored the range:
 *    truncate and write the full body. Never append it.
 *  - A 416 with a star-form Content-Range where the total equals the partial
 *    length means the partial IS the whole file: promote it.
 *  - The body is promoted only when the written count equals the known
 *    total (Content-Range total, else Content-Length). A cleanly-ended
 *    but short body keeps the .part and fails, it is never renamed into a
 *    truncated "downloaded" file (the old loop renamed unconditionally).
 *  - The .part is fsynced before the rename, so a crash cannot promote a
 *    name whose bytes never reached disk.
 */
class DownloadEngine(private val client: OkHttpClient) {

    data class Result(val file: File, val bytes: Long, val etag: String?)

    /**
     * @param onProgress written/total after every chunk; total 0 = unknown.
     * @param etag ETag from an earlier attempt, if any.
     * @param isCancelled polled per chunk; true aborts with CancellationException.
     */
    suspend fun download(
        url: String,
        apiKey: String?,
        target: File,
        etag: String? = null,
        onProgress: (written: Long, total: Long, etag: String?) -> Unit = { _, _, _ -> },
        isCancelled: () -> Boolean = { false }
    ): Result {
        target.parentFile?.mkdirs()
        var currentTarget = target
        var knownEtag = etag
        var restartedAfterBadRange = false
        var restartedAfter416 = false
        var attempts = 0
        while (true) {
            attempts++
            val part = File(currentTarget.path + ".part")
            val resumeFrom = if (part.isFile) part.length() else 0L
            val builder = Request.Builder().url(url).get()
            apiKey?.let { builder.header("x-api-key", it) }
            if (resumeFrom > 0) {
                builder.header("Range", "bytes=$resumeFrom-")
                knownEtag?.let { builder.header("If-Range", it) }
            }
            client.newCall(builder.build()).execute().use { resp ->
                when {
                    resp.code == 202 -> {
                        // /feeds: server is still producing the file.
                        if (attempts >= 90) throw DownloadException("server never produced the file", retryable = false)
                        val wait = (resp.header("Retry-After")?.toIntOrNull() ?: 10).coerceIn(3, 30)
                        onProgress(resumeFrom, 0, knownEtag)
                        delay(wait * 1000L)
                    }
                    resp.code == 416 -> {
                        val total = parseContentRangeTotal(resp.header("Content-Range"))
                        if (resumeFrom > 0 && total != null && total == resumeFrom) {
                            promote(part, currentTarget)
                            onProgress(resumeFrom, resumeFrom, knownEtag)
                            return Result(currentTarget, resumeFrom, knownEtag)
                        }
                        part.delete()
                        if (restartedAfter416) throw DownloadException("HTTP 416 after restart", retryable = false)
                        restartedAfter416 = true
                    }
                    !resp.isSuccessful && resp.code != 206 -> throw DownloadException(
                        "HTTP ${resp.code}",
                        retryable = resp.code == 408 || resp.code == 429 || resp.code >= 500
                    )
                    else -> {
                        resp.header("ETag")?.let { knownEtag = it }
                        // Adopt the server's file name (Content-Disposition)
                        // when it only changes the extension of our name.
                        resp.header("Content-Disposition")
                            ?.let { CD_FILENAME.find(it)?.groupValues?.get(1) }
                            ?.let { name ->
                                val clean = name.substringAfterLast('/').substringAfterLast('\\')
                                if (clean.isNotBlank() && clean != currentTarget.name &&
                                    currentTarget.name.substringBeforeLast('.') == clean.substringBeforeLast('.')
                                ) {
                                    val promoted = currentTarget.parentFile!!.resolve(clean)
                                    if (!promoted.isFile && promoted != currentTarget) {
                                        val newPart = File(promoted.path + ".part")
                                        if (!newPart.exists() && part.isFile) part.renameTo(newPart)
                                        currentTarget = promoted
                                    }
                                }
                            }
                        val writePart = File(currentTarget.path + ".part")
                        val range = parseContentRange(resp.header("Content-Range"))
                        val appending: Boolean
                        val total: Long
                        when (resp.code) {
                            206 -> {
                                if (range == null || range.first != resumeFrom) {
                                    // Wrong offset: this body cannot be used
                                    // and neither can the partial.
                                    writePart.delete()
                                    if (restartedAfterBadRange) {
                                        throw DownloadException("206 with wrong Content-Range after restart", retryable = false)
                                    }
                                    restartedAfterBadRange = true
                                    return@use // retry from zero
                                }
                                appending = resumeFrom > 0
                                val cl = resp.body?.contentLength() ?: -1
                                total = range.third ?: (if (cl >= 0) resumeFrom + cl else 0)
                            }
                            else -> { // 200: full body, range ignored or none sent
                                appending = false
                                total = resp.body?.contentLength() ?: -1
                            }
                        }
                        val body = resp.body ?: throw DownloadException("empty body")
                        var written = if (appending) resumeFrom else 0L
                        RandomAccessFile(writePart, "rw").use { out ->
                            out.seek(written)
                            out.setLength(written)
                            val buf = ByteArray(64 * 1024)
                            val input = body.byteStream()
                            while (true) {
                                if (isCancelled()) throw kotlinx.coroutines.CancellationException("download deleted")
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                written += n
                                onProgress(written, if (total > 0) total else 0, knownEtag)
                            }
                            out.fd.sync()
                        }
                        if (total > 0 && written != total) {
                            throw DownloadException("truncated body: wrote $written of $total bytes")
                        }
                        promote(writePart, currentTarget)
                        onProgress(written, written, knownEtag)
                        return Result(currentTarget, written, knownEtag)
                    }
                }
            }
        }
    }

    private fun promote(part: File, target: File) {
        if (!part.renameTo(target)) throw DownloadException("rename failed")
    }

    companion object {
        private val CD_FILENAME = Regex("filename=\"([^\"]+)\"")
        private val CONTENT_RANGE = Regex("bytes (\\d+)-(\\d+)/(\\d+|\\*)")
        private val CONTENT_RANGE_TOTAL = Regex("bytes \\*/(\\d+)")

        /** Content-Range -> (start, end, totalOrNull). */
        fun parseContentRange(header: String?): Triple<Long, Long, Long?>? {
            header ?: return null
            val m = CONTENT_RANGE.find(header) ?: return null
            return Triple(
                m.groupValues[1].toLong(),
                m.groupValues[2].toLong(),
                m.groupValues[3].toLongOrNull()
            )
        }

        fun parseContentRangeTotal(header: String?): Long? =
            header?.let { CONTENT_RANGE_TOTAL.find(it)?.groupValues?.get(1)?.toLongOrNull() }
    }
}
