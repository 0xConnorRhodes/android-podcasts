package com.connor.podcasts.clip

import java.io.Closeable
import java.io.IOException
import java.io.OutputStream

/**
 * Random-access byte source so the MP3 clipper runs on local files and
 * ranged HTTP alike (and on in-memory buffers in tests).
 */
interface SeekableSource : Closeable {
    /** Total length in bytes if known, null otherwise. */
    val length: Long?

    fun seek(pos: Long)

    /** Read up to [len] bytes into [buf] at [off]; returns the count read,
     *  or -1 at end of source. */
    fun read(buf: ByteArray, off: Int, len: Int): Int
}

/** Thrown by the fast-path copiers when a source cannot be stream-copied;
 *  the exporter falls back to the transcode path. */
class ClipFastPathUnsupported(reason: String) : IOException(reason)

/**
 * MP3 (MPEG-1/2/2.5 Layer III) parsing and no-transcode clip cutting. MP3
 * frames are self-contained, so copying the frames between the cut points
 * preserves codec, bitrate, sample rate and channels bit-for-bit; output is
 * a plain .mp3 with the source ID3v2 head tag and ID3v1 tail passed through
 * (cover art survives — the old transcode path dropped it).
 *
 * Cut points snap to the nearest frame boundary (see [ClipCuts]); frame
 * duration is 1152/samplerate s for MPEG-1 (26.1 ms at 44.1 kHz) and
 * 576/samplerate for MPEG-2/2.5.
 */
object Mp3 {

    private val MPEG1_L3_BITRATES_KBPS = intArrayOf(
        0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320
    )
    private val MPEG2_L3_BITRATES_KBPS = intArrayOf(
        0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160
    )
    private val MPEG1_SAMPLE_RATES = intArrayOf(44100, 48000, 32000)
    private val MPEG2_SAMPLE_RATES = intArrayOf(22050, 24000, 16000)
    private val MPEG25_SAMPLE_RATES = intArrayOf(11025, 12000, 8000)

    /** How far past a seek target to scan for a valid frame chain. */
    private const val RESYNC_LIMIT = 128 * 1024

    data class Header(
        val version: Int,        // 1 = MPEG 1, 2 = MPEG 2, 25 = MPEG 2.5
        val sampleRate: Int,
        val channels: Int,
        val bitrateBps: Int,
        val frameLenBytes: Int,
        val samplesPerFrame: Int
    ) {
        /** Data rate of a CBR stream made of these frames. */
        val bytesPerSecond: Long
            get() = frameLenBytes.toLong() * sampleRate / samplesPerFrame

        val frameDurationUs: Long
            get() = samplesPerFrame * 1_000_000L / sampleRate
    }

    /**
     * Parse the 4 bytes at [off] as an audio frame header; null when they
     * are not a Layer III frame (sync word, version, layer, bitrate index
     * and sample-rate index all validated).
     */
    fun parseHeader(b: ByteArray, off: Int): Header? {
        if (off + 4 > b.size) return null
        if (b[off] != 0xFF.toByte() || (b[off + 1].toInt() and 0xE0) != 0xE0) return null
        val versionBits = (b[off + 1].toInt() shr 3) and 0x03
        val layerBits = (b[off + 1].toInt() shr 1) and 0x03
        val bitrateIdx = (b[off + 2].toInt() shr 4) and 0x0F
        val srIdx = (b[off + 2].toInt() shr 2) and 0x03
        val padding = (b[off + 2].toInt() shr 1) and 0x01
        val channelBits = (b[off + 3].toInt() shr 6) and 0x03
        if (layerBits != 1) return null // only Layer III
        val version = when (versionBits) {
            3 -> 1
            2 -> 2
            0 -> 25
            else -> return null
        }
        val bitrates = if (version == 1) MPEG1_L3_BITRATES_KBPS else MPEG2_L3_BITRATES_KBPS
        if (bitrateIdx == 0 || bitrateIdx == 15) return null // free-form or bad
        val sampleRates = when (version) {
            1 -> MPEG1_SAMPLE_RATES
            2 -> MPEG2_SAMPLE_RATES
            else -> MPEG25_SAMPLE_RATES
        }
        if (srIdx == 3) return null
        val sampleRate = sampleRates[srIdx]
        val bitrateKbps = bitrates[bitrateIdx]
        // Layer III: 144 * bitrate / samplerate for MPEG-1, half that for
        // MPEG-2/2.5 (576-sample frames), plus the padding bit.
        val frameLen = (if (version == 1) 144 else 72) * bitrateKbps * 1000 / sampleRate + padding
        if (frameLen <= 4) return null
        return Header(
            version = version,
            sampleRate = sampleRate,
            channels = if (channelBits == 3) 1 else 2,
            bitrateBps = bitrateKbps * 1000,
            frameLenBytes = frameLen,
            samplesPerFrame = if (version == 1) 1152 else 576
        )
    }

    /**
     * Length of an ID3v2 tag at the head of a file whose first bytes are in
     * [head] ([headLen] of them valid); 0 when there is no tag. The value
     * includes header and footer, i.e. it is the offset of the first audio
     * byte.
     */
    fun id3v2TagLen(head: ByteArray, headLen: Int): Long {
        if (headLen < 10) return 0
        if (head[0] != 'I'.code.toByte() || head[1] != 'D'.code.toByte() ||
            head[2] != '3'.code.toByte()
        ) return 0
        var size = 0L
        for (i in 6..9) size = (size shl 7) or (head[i].toLong() and 0x7F) // syncsafe
        val footer = (head[5].toInt() and 0x10) != 0
        return 10 + size + (if (footer) 10 else 0)
    }

    /**
     * The frame at [audioStart] if [head] identifies a cuttable MP3 there
     * (valid Layer III header whose chain continues at the stated frame
     * length); null otherwise. Cheap sniff before choosing a fast path; the
     * clipper's resync tolerates a few junk bytes between tag and audio.
     */
    fun probe(head: ByteArray, headLen: Int, audioStart: Long): Header? {
        if (audioStart + 8 > headLen) return null
        val buf = ByteArray(4)
        System.arraycopy(head, audioStart.toInt(), buf, 0, 4)
        val h = parseHeader(buf, 0) ?: return null
        if (audioStart + h.frameLenBytes + 4 > headLen) return null
        System.arraycopy(head, (audioStart + h.frameLenBytes).toInt(), buf, 0, 4)
        return h.takeIf { parseHeader(buf, 0) != null }
    }

    /**
     * Exact clip of a seekable source: walk frames from the first audio
     * frame (header reads only), counting each frame's time precisely, and
     * copy the frames in the [cuts] window. Correct for VBR files too.
     * Same selection rules as [ClipCuts.select], one frame at a time: the
     * last in-window frame is held until the next frame (or EOF) resolves
     * the end snap.
     */
    fun clipExact(src: SeekableSource, cuts: ClipCuts, out: OutputStream) {
        val head = readFully(src, 0, 64 * 1024)
        val tagLen = id3v2TagLen(head, head.size)
        copyHeadTag(src, out, tagLen, head)
        val first = resync(src, tagLen) ?: throw ClipFastPathUnsupported(
            "no MP3 frames ${if (tagLen > 0) "after ID3v2 tag " else ""}found"
        )
        val nextHeader = ByteArray(4)
        var pos = first.pos
        var h = first.header
        var pts = 0L
        var base = -1L       // pts of the clip's first frame
        var written = 0
        var prevPts = -1L
        var prevPos = -1L
        var prevH: Header? = null
        // The last in-window frame, emitted once the next frame (or EOF)
        // resolves whether it survives the end snap.
        var heldPos = -1L
        var heldH: Header? = null
        var heldPts = -1L

        fun emitFrame(p: Long, header: Header?) {
            copyFrame(src, p, header!!, out)
            written++
        }

        while (true) {
            // Hold frames until one lands at/after the requested start.
            if (base < 0 && pts < cuts.startUs) {
                prevPts = pts; prevPos = pos; prevH = h
                val nextPos = pos + h.frameLenBytes
                src.seek(nextPos)
                if (!readN(src, nextHeader)) break // EOF before the clip starts
                val nh = parseHeader(nextHeader, 0) ?: break // junk: keep valid prefix
                pos = nextPos; h = nh
                pts += h.frameDurationUs
                continue
            }
            // Start decision: snap to the nearer boundary. If the previous
            // frame wins, emit it first (its rebased pts is 0).
            if (base < 0) {
                base = cuts.snapStart(prevH?.let { prevPts }, pts)
                if (base != pts) {
                    emitFrame(prevPos, prevH)
                }
            }
            if (pts >= cuts.endUs) {
                if (heldPts >= 0 && cuts.keepLastFrame(heldPts, pts)) {
                    emitFrame(heldPos, heldH)
                }
                heldPts = -1L
                break
            }
            if (heldPts >= 0) emitFrame(heldPos, heldH)
            heldPos = pos; heldH = h; heldPts = pts
            val nextPos = pos + h.frameLenBytes
            src.seek(nextPos)
            if (!readN(src, nextHeader)) break // truncated tail: keep what we have
            val nh = parseHeader(nextHeader, 0) ?: break
            pos = nextPos; h = nh
            pts += h.frameDurationUs
        }
        if (heldPts >= 0) emitFrame(heldPos, heldH) // end past EOF: keep the last frame
        copyId3v1Tail(src, out)
        if (written == 0) throw ClipFastPathUnsupported("clip window past end of stream")
    }

    /**
     * Estimated clip for sources without cheap full-file seeks (ranged HTTP):
     * jump straight to the byte position [cuts.startUs] implies for a CBR
     * stream, resync to the nearest frame chain, then copy
     * round((endUs - startUs) / frameDuration) frames from sequential
     * buffered reads (one range request per 64 KB, not per frame). Exact for
     * CBR files; for VBR the start drifts like the framework MP3 extractor's
     * estimated seeks, which the old transcode path relied on too.
     */
    fun clipEstimated(src: SeekableSource, cuts: ClipCuts, out: OutputStream) {
        val head = readFully(src, 0, 64 * 1024)
        val tagLen = id3v2TagLen(head, head.size)
        copyHeadTag(src, out, tagLen, head)
        val first = resync(src, tagLen) ?: throw ClipFastPathUnsupported("no MP3 frames found")
        val frameDurUs = first.header.frameDurationUs
        // floor() division can only land at or before the target, so the
        // forward resync scan is a few bytes at most.
        val jumpPos = tagLen + cuts.startUs * first.header.bytesPerSecond / 1_000_000
        val start = resync(src, jumpPos.coerceAtLeast(tagLen))
            ?: resync(src, tagLen)
            ?: throw ClipFastPathUnsupported("could not resync after seek")
        val frames = (((cuts.endUs - cuts.startUs) + frameDurUs / 2) / frameDurUs)
            .coerceAtLeast(1)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        // Sequential copy from the resync point: compact-and-refill buffer,
        // one source read per 64 KB.
        src.seek(start.pos)
        val buf = ByteArray(64 * 1024)
        var got = 0
        var i = 0
        var written = 0
        fun ensure(min: Int): Boolean {
            if (got - i >= min) return true
            if (i > 0) {
                System.arraycopy(buf, i, buf, 0, got - i)
                got -= i
                i = 0
            }
            while (got < min) {
                val n = src.read(buf, got, buf.size - got)
                if (n <= 0) break
                got += n
            }
            return got >= min
        }
        while (written < frames) {
            if (!ensure(4)) break
            val h = parseHeader(buf, i) ?: break
            if (!ensure(h.frameLenBytes)) break
            out.write(buf, i, h.frameLenBytes)
            i += h.frameLenBytes
            written++
        }
        copyId3v1Tail(src, out)
        if (written == 0) throw ClipFastPathUnsupported("nothing copied")
    }

    /** Find a valid chained Layer III frame at/after [from]: scan chunked
     *  reads in memory (one read per 16 KB, so a remote resync is a couple
     *  of ranged requests, not one per byte). */
    private fun resync(src: SeekableSource, from: Long): FramePos? {
        val buf = ByteArray(16 * 1024)
        var scan = from
        val limit = from + RESYNC_LIMIT
        while (scan < limit) {
            src.seek(scan)
            var got = 0
            while (got < buf.size) {
                val n = src.read(buf, got, buf.size - got)
                if (n < 0) break
                got += n
            }
            if (got < 8) return null
            var i = 0
            while (i + 8 <= got) {
                val h = parseHeader(buf, i)
                if (h != null && i + h.frameLenBytes + 4 <= got &&
                    parseHeader(buf, i + h.frameLenBytes) != null
                ) {
                    return FramePos(scan + i, h)
                }
                i++
            }
            if (got < buf.size) return null // EOF
            scan += got - 4 // 4-byte overlap: headers straddling the edge
        }
        return null
    }

    private data class FramePos(val pos: Long, val header: Header)

    private fun readN(src: SeekableSource, buf: ByteArray): Boolean {
        var got = 0
        while (got < buf.size) {
            val n = src.read(buf, got, buf.size - got)
            if (n < 0) return false
            got += n
        }
        return true
    }

    private fun copyFrame(src: SeekableSource, pos: Long, header: Header, out: OutputStream) {
        src.seek(pos)
        val buf = ByteArray(header.frameLenBytes)
        if (!readN(src, buf)) throw IOException("truncated MP3 frame at $pos")
        out.write(buf)
    }

    private fun readFully(src: SeekableSource, from: Long, max: Int): ByteArray {
        src.seek(from)
        val buf = ByteArray(max)
        var got = 0
        while (got < max) {
            val n = src.read(buf, got, max - got)
            if (n <= 0) break
            got += n
        }
        return if (got == max) buf else buf.copyOf(got)
    }

    /** Copy the ID3v2 tag bytes (streamed in chunks; the probe buffer only
     *  holds the first 64 KB and big cover-art tags run longer). */
    private fun copyHeadTag(src: SeekableSource, out: OutputStream, tagLen: Long, head: ByteArray) {
        if (tagLen <= 0) return
        val buf = ByteArray(64 * 1024)
        var offset = 0L
        while (offset < tagLen) {
            val chunk = minOf(tagLen - offset, buf.size.toLong()).toInt()
            if (offset + chunk <= head.size) {
                System.arraycopy(head, offset.toInt(), buf, 0, chunk)
            } else {
                src.seek(offset)
                var got = 0
                while (got < chunk) {
                    val n = src.read(buf, got, chunk - got)
                    if (n < 0) throw IOException("truncated ID3v2 tag")
                    got += n
                }
            }
            out.write(buf, 0, chunk)
            offset += chunk
        }
    }

    private fun copyId3v1Tail(src: SeekableSource, out: OutputStream) {
        val len = src.length ?: return
        if (len < 128) return
        val buf = ByteArray(128)
        src.seek(len - 128)
        var got = 0
        while (got < 128) {
            val n = src.read(buf, got, 128 - got)
            if (n <= 0) return
            got += n
        }
        if (buf[0] == 'T'.code.toByte() && buf[1] == 'A'.code.toByte() && buf[2] == 'G'.code.toByte()) {
            out.write(buf)
        }
    }
}
