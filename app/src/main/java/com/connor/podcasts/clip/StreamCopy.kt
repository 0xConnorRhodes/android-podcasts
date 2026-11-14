package com.connor.podcasts.clip

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream

/** What the fast path produced, for snackbars/telemetry. */
data class StreamCopyResult(
    val kind: String,      // "stream-copy-mp3" | "stream-copy-aac"
    val mime: String,      // "audio/mpeg" | "audio/mp4"
    val outputBytes: Long
)

/**
 * No-transcode clip export: copy the already-encoded audio between the cut
 * points instead of decoding to PCM and re-encoding (which is why an
 * 8-minute clip used to take a minute to save).
 *
 * Two fast paths, chosen by sniffing the source:
 *  - MP3 sources (the common podcast enclosure): direct frame copy via
 *    [Mp3] into a .mp3. Local files take the exact path ([Mp3.clipExact]);
 *    remote sources jump by byte range and resync ([Mp3.clipEstimated]:
 *    CBR-exact, VBR about as exact as the framework extractor seeks the old
 *    transcode path used).
 *  - AAC sources in an mp4-family container (or ADTS .aac): sample copy
 *    with MediaExtractor into a MediaMuxer MP4 — the same .m4a the
 *    transcode path produced. Codec, bitrate, sample rate and channels pass
 *    through untouched.
 * Anything else (OGG/Opus, FLAC, WAV, ...) throws [ClipFastPathUnsupported]
 * and the exporter falls back to the old Transformer transcode.
 */
object StreamCopy {

    /** Suffix + MIME of the file the fast path writes for [sourceUri]. */
    fun outputFormatFor(context: Context, sourceUri: Uri, client: OkHttpClient): OutputFormat {
        val isMp3 = sniffMp3(context, sourceUri, client)
        return if (isMp3) OutputFormat(".mp3", "audio/mpeg") else OutputFormat(".m4a", "audio/mp4")
    }

    data class OutputFormat(val suffix: String, val mime: String)

    /**
     * Stream-copy the clip into [outFile]. Throws [ClipFastPathUnsupported]
     * when the source format cannot be stream-copied (caller falls back to
     * the transcode path) and plain IOExceptions on transient read failures.
     */
    fun export(
        context: Context,
        sourceUri: Uri,
        client: OkHttpClient,
        startMs: Long,
        endMs: Long,
        outFile: File
    ): StreamCopyResult {
        val cuts = ClipCuts(startMs * 1_000, endMs * 1_000)
        outFile.outputStream().use { out ->
            if (sniffMp3(context, sourceUri, client)) {
                openSource(sourceUri, client, context).use { src ->
                    if (sourceUri.scheme == "file") {
                        Mp3.clipExact(src, cuts, out)
                    } else {
                        Mp3.clipEstimated(src, cuts, out)
                    }
                }
                return StreamCopyResult("stream-copy-mp3", "audio/mpeg", outFile.length())
            }
            copyAacSamples(context, sourceUri, cuts, outFile)
            return StreamCopyResult("stream-copy-aac", "audio/mp4", outFile.length())
        }
    }

    // --- MP3 sniff ---------------------------------------------------------

    private fun sniffMp3(context: Context, sourceUri: Uri, client: OkHttpClient): Boolean = try {
        openSource(sourceUri, client, context).use { src ->
            var head = readHead(src)
            var tagLen = Mp3.id3v2TagLen(head, head.size)
            if (Mp3.probe(head, head.size, tagLen) != null) {
                true
            } else if (tagLen > 0 && tagLen + 8 > head.size) {
                // Tag longer than the probe buffer (big cover art): re-probe
                // with a buffer that reaches past the tag.
                head = readHead(src, (tagLen + 4 * 1024).toInt())
                Mp3.probe(head, head.size, tagLen) != null
            } else {
                false
            }
        }
    } catch (e: IOException) {
        false // unreadable head: let the extractor path decide
    }

    private fun readHead(src: SeekableSource, max: Int = 64 * 1024): ByteArray {
        src.seek(0)
        val buf = ByteArray(max)
        var got = 0
        while (got < buf.size) {
            val n = src.read(buf, got, buf.size - got)
            if (n <= 0) break
            got += n
        }
        return if (got == buf.size) buf else buf.copyOf(got)
    }

    // --- AAC sample copy ----------------------------------------------------

    /** One sample held in [buf] (heap-backed), read at position 0..size. */
    private class Sample(val pts: Long, val size: Int, val bytes: ByteArray) {
        companion object {
            fun from(buf: java.nio.ByteBuffer, pts: Long, size: Int): Sample {
                val arr = ByteArray(size)
                System.arraycopy(buf.array(), 0, arr, 0, size)
                return Sample(pts, size, arr)
            }
        }
    }

    /**
     * Copy the AAC frames between the cut points from [sourceUri] into an
     * MP4 at [outFile] via MediaExtractor + MediaMuxer. Frames keep their
     * codec config (csd-0), bitrate and sample rate; timestamps are rebased
     * so the clip starts at 0; cuts snap to the nearest frame start (see
     * [ClipCuts] — same rules as the MP3 path).
     */
    private fun copyAacSamples(context: Context, sourceUri: Uri, cuts: ClipCuts, outFile: File) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, sourceUri, null)
            var trackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                    trackIdx = i; format = f; break
                }
                if (trackIdx < 0 && mime.startsWith("audio/")) {
                    trackIdx = i; format = f // remember first audio track as fallback
                }
            }
            if (trackIdx < 0 || format == null) {
                throw ClipFastPathUnsupported("source has no audio track")
            }
            val mime = format.getString(MediaFormat.KEY_MIME)
            if (mime != MediaFormat.MIMETYPE_AUDIO_AAC) {
                throw ClipFastPathUnsupported("audio codec $mime is not stream-copyable to mp4")
            }
            extractor.selectTrack(trackIdx)
            val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val muxTrack = muxer.addTrack(format)
                muxer.start()
                // Seek just before the requested start so the previous frame
                // (the start snap's nearer-boundary candidate) is visible.
                extractor.seekTo(
                    (cuts.startUs - 2_000_000L).coerceAtLeast(0),
                    MediaExtractor.SEEK_TO_PREVIOUS_SYNC
                )
                val capacity = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    maxOf(format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE), 64 * 1024)
                } else 256 * 1024
                val buf = java.nio.ByteBuffer.allocate(capacity)
                val info = MediaCodec.BufferInfo()
                var base = -1L
                var lastKept = -1L
                var written = 0

                fun loadNext(): Sample? {
                    val size = extractor.readSampleData(buf, 0)
                    if (size < 0) return null
                    val s = Sample.from(buf, extractor.sampleTime, size)
                    extractor.advance()
                    return s
                }

                fun restore(s: Sample) {
                    buf.clear()
                    buf.put(s.bytes)
                }

                fun write(s: Sample) {
                    if (base < 0) base = s.pts
                    info.size = s.size
                    info.offset = 0
                    info.presentationTimeUs = s.pts - base
                    info.flags = MediaCodec.BUFFER_FLAG_KEY_FRAME
                    muxer.writeSampleData(muxTrack, buf, info)
                    written++
                    lastKept = s.pts
                }

                var beforeStart: Sample? = null // last sample before startUs (start-snap candidate)
                var held: Sample? = null // last in-window sample, emitted once the next resolves the end snap
                var current: Sample? = loadNext()

                while (current != null) {
                    val pts = current.pts
                    // Hold samples until one lands at/after the requested start.
                    if (base < 0 && pts < cuts.startUs) {
                        beforeStart = current
                        current = loadNext()
                        continue
                    }
                    // Start decision: if the previous sample wins the snap,
                    // it is written first with rebased pts 0. Bytes are
                    // held by the Sample objects, so the buffer hand-off is
                    // restores only.
                    val p = beforeStart
                    if (base < 0 && p != null && cuts.snapStart(p.pts, pts) == p.pts) {
                        restore(p)
                        write(p)
                    }
                    if (pts >= cuts.endUs) {
                        val h = held
                        if (h != null && cuts.keepLastFrame(h.pts, pts)) {
                            restore(h)
                            write(h)
                        }
                        held = null
                        break
                    }
                    held?.let {
                        restore(it)
                        write(it)
                    }
                    held = current
                    current = loadNext()
                }
                held?.let {
                    restore(it)
                    write(it)
                }
                if (written == 0) throw ClipFastPathUnsupported("clip window past end of stream")
            } finally {
                muxer.stop()
                muxer.release()
            }
        } finally {
            extractor.release()
        }
    }

    // --- seekable sources ----------------------------------------------------

    fun openSource(uri: Uri, client: OkHttpClient, context: Context): SeekableSource =
        when (uri.scheme) {
            "file" -> FileSource(File(uri.path!!))
            else -> HttpSource(client, uri)
        }
}

/** Local file source. */
class FileSource(private val file: File) : SeekableSource {
    private val raf = java.io.RandomAccessFile(file, "r")
    override val length: Long get() = raf.length()
    override fun seek(pos: Long) = raf.seek(pos)
    override fun read(buf: ByteArray, off: Int, len: Int): Int = raf.read(buf, off, len)
    override fun close() = raf.close()
}

/**
 * Ranged HTTP source for remote enclosures: each [seek] opens a Range
 * request from that byte. Redirect-following and timeouts come from the
 * app's shared client config. Servers without Range support surface as a
 * plain IOException from the first mid-file seek, which falls back to the
 * transcode path (the old behaviour).
 */
class HttpSource(private val client: OkHttpClient, private val uri: Uri) : SeekableSource {
    private var stream: InputStream? = null
    private var response: okhttp3.Response? = null
    private var knownLength: Long = -1L

    override val length: Long?
        get() {
            if (knownLength >= 0) return knownLength
            // Try a 1-byte ranged GET: Content-Range carries the total even
            // when HEAD is unsupported.
            val req = Request.Builder().url(uri.toString())
                .header("Range", "bytes=0-0").build()
            try {
                client.newCall(req).execute().use { resp ->
                    val cr = resp.header("Content-Range")
                    knownLength = cr?.substringAfter('/')?.toLongOrNull() ?: -1L
                    if (knownLength < 0) knownLength = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                }
            } catch (e: IOException) {
                return null
            }
            return if (knownLength >= 0) knownLength else null
        }

    override fun seek(pos: Long) {
        stream?.close()
        response?.close()
        stream = null
        response = null
        val req = Request.Builder().url(uri.toString())
            .header("Range", "bytes=$pos-").build()
        val resp = client.newCall(req).execute()
        if (!resp.isSuccessful) {
            resp.close()
            throw IOException("HTTP ${resp.code} seeking to $pos")
        }
        // A 200 (instead of 206) means the server ignored Range: skipping to
        // pos would mean downloading everything before it — treat as failure.
        if (pos > 0 && resp.code != 206) {
            resp.close()
            throw IOException("server does not support byte ranges")
        }
        val body = resp.body ?: throw IOException("empty response body")
        response = resp
        stream = body.byteStream()
        posInStream = pos
    }

    private var posInStream = 0L

    override fun read(buf: ByteArray, off: Int, len: Int): Int {
        val s = stream ?: throw IOException("read before seek")
        val n = s.read(buf, off, len)
        if (n > 0) posInStream += n
        return n
    }

    override fun close() {
        stream?.close()
        response?.close()
        stream = null
        response = null
    }
}
