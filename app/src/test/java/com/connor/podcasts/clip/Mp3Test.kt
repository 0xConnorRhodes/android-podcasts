package com.connor.podcasts.clip

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** MP3 header parsing, ID3 handling and the frame-copy clip paths ([Mp3]). */
class Mp3Test {

    // MPEG-1 Layer III, 128 kbps, 44.1 kHz, mono, no padding: 417-byte frames.
    private val fd = 1152L * 1_000_000L / 44100L
    private val frameLen = 417

    // --- header parsing -----------------------------------------------------

    private fun headerBytes(bitrateIdx: Int, srIdx: Int, padding: Int, versionBits: Int, mono: Boolean) =
        byteArrayOf(
            0xFF.toByte(),
            // 11-bit sync covers b0 and b1's top 3 bits
            (0xE0 or (versionBits shl 3) or (1 shl 1) or 0x01).toByte(), // Layer III, no CRC
            ((bitrateIdx shl 4) or (srIdx shl 2) or (padding shl 1)).toByte(),
            ((if (mono) 3 else 0) shl 6).toByte()
        )

    @Test
    fun `parses MPEG1 Layer3 128k 44100 mono`() {
        val h = Mp3.parseHeader(headerBytes(9, 0, 0, 3, mono = true), 0)!!
        assertEquals(1, h.version)
        assertEquals(44100, h.sampleRate)
        assertEquals(1, h.channels)
        assertEquals(128_000, h.bitrateBps)
        assertEquals(417, h.frameLenBytes) // 144 * 128000 / 44100 = 417.9 -> 417
        assertEquals(1152, h.samplesPerFrame)
    }

    @Test
    fun `padding adds one byte`() {
        val h = Mp3.parseHeader(headerBytes(9, 0, 1, 3, mono = true), 0)!!
        assertEquals(418, h.frameLenBytes)
    }

    @Test
    fun `parses 320k stereo`() {
        val h = Mp3.parseHeader(headerBytes(14, 0, 0, 3, mono = false), 0)!!
        assertEquals(2, h.channels)
        assertEquals(320_000, h.bitrateBps)
        assertEquals(1044, h.frameLenBytes) // 144 * 320000 / 44100 = 1044.9 -> 1044
    }

    @Test
    fun `parses MPEG2 Layer3 64k 22050`() {
        val h = Mp3.parseHeader(headerBytes(8, 0, 0, 2, mono = true), 0)!!
        assertEquals(2, h.version)
        assertEquals(22050, h.sampleRate)
        assertEquals(576, h.samplesPerFrame)
        assertEquals(208, h.frameLenBytes) // 72 * 64000 / 22050 = 208.6 -> 208
        assertEquals(26_122L, h.frameDurationUs) // 576 samples / 22050 Hz
    }

    @Test
    fun `parses MPEG25 Layer3`() {
        val h = Mp3.parseHeader(headerBytes(1, 0, 0, 0, mono = true), 0)!! // 8 kbps, 11025 Hz
        assertEquals(25, h.version)
        assertEquals(11025, h.sampleRate)
        assertEquals(52, h.frameLenBytes) // 72 * 8000 / 11025 = 52.2 -> 52
    }

    @Test
    fun `rejects non-Layer3 and garbage`() {
        assertNull(Mp3.parseHeader(byteArrayOf(0, 0, 0, 0), 0))
        assertNull(Mp3.parseHeader(headerBytes(9, 0, 0, 3, mono = true).let {
            byteArrayOf(it[0], ((3 shl 3) or (2 shl 1) or 1).toByte(), it[2], it[3]) // Layer 2
        }, 0))
        assertNull(Mp3.parseHeader(headerBytes(0, 0, 0, 3, mono = true), 0)) // free bitrate
        assertNull(Mp3.parseHeader(headerBytes(15, 0, 0, 3, mono = true), 0)) // bad
        assertNull(Mp3.parseHeader(headerBytes(9, 3, 0, 3, mono = true), 0)) // reserved rate
        assertNull(Mp3.parseHeader(headerBytes(9, 0, 0, 1, mono = true), 0)) // reserved version
    }

    // --- ID3 ----------------------------------------------------------------

    private fun id3Tag(payloadSize: Int, footer: Boolean = false): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0, if (footer) 0x10 else 0))
        for (shift in intArrayOf(21, 14, 7, 0)) out.write(((payloadSize shr shift) and 0x7F))
        repeat(payloadSize) { out.write(0x42) }
        if (footer) out.write(byteArrayOf('3'.code.toByte(), 'D'.code.toByte(), 'I'.code.toByte(), 4, 0, 0))
        return out.toByteArray()
    }

    @Test
    fun `id3v2 tag length covers header payload and footer`() {
        val tag = id3Tag(200)
        assertEquals(210L, Mp3.id3v2TagLen(tag, tag.size))
        val footerTag = id3Tag(200, footer = true)
        assertEquals(220L, Mp3.id3v2TagLen(footerTag, footerTag.size))
        assertEquals(0L, Mp3.id3v2TagLen(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10), 10))
        assertEquals(0L, Mp3.id3v2TagLen(byteArrayOf('I'.code.toByte(), 'D'.code.toByte()), 2))
    }

    // --- probe ----------------------------------------------------------------

    @Test
    fun `probe finds the first frame after the tag`() {
        val frames = buildFrames(10)
        val tag = id3Tag(20)
        val stream = tag + frames
        assertEquals(417, Mp3.probe(stream, stream.size, tag.size.toLong())?.frameLenBytes)
        assertNull(Mp3.probe(stream, stream.size, 25)) // inside frame payload? no — junk offset
        assertNull(Mp3.probe(ByteArray(64) { 0x11 }, 64, 0))
    }

    // --- synthetic streams ------------------------------------------------------

    private fun buildFrames(count: Int, startIdx: Int = 0): ByteArray {
        val out = ByteArrayOutputStream()
        repeat(count) { i -> out.write(frameBytes(startIdx + i)) }
        return out.toByteArray()
    }

    /** One 417-byte frame whose payload's first 4 bytes carry the frame index. */
    private fun frameBytes(idx: Int): ByteArray {
        val f = ByteArray(frameLen)
        f[0] = 0xFF.toByte(); f[1] = 0xFB.toByte(); f[2] = 0x90.toByte(); f[3] = 0xC0.toByte()
        f[4] = (idx and 0xFF).toByte()
        f[5] = ((idx shr 8) and 0xFF).toByte()
        for (i in 6 until frameLen) f[i] = 0x11
        return f
    }

    /** Walk output frames, returning their encoded indices. */
    private fun outputFrameIndices(bytes: ByteArray, audioStart: Int): List<Int> {
        val idxs = mutableListOf<Int>()
        var pos = audioStart
        val head = ByteArray(4)
        while (pos + 4 <= bytes.size) {
            System.arraycopy(bytes, pos, head, 0, 4)
            val h = Mp3.parseHeader(head, 0) ?: break
            require(pos + h.frameLenBytes <= bytes.size) { "truncated frame in output" }
            idxs.add((bytes[pos + 4].toInt() and 0xFF) or ((bytes[pos + 5].toInt() and 0xFF) shl 8))
            pos += h.frameLenBytes
        }
        return idxs
    }

    private class MemSource(val data: ByteArray) : SeekableSource {
        private var pos = 0
        override val length: Long get() = data.size.toLong()
        override fun seek(p: Long) { pos = p.toInt() }
        override fun read(buf: ByteArray, off: Int, len: Int): Int {
            if (pos >= data.size) return -1
            val n = minOf(len, data.size - pos)
            System.arraycopy(data, pos, buf, off, n)
            pos += n
            return n
        }
        override fun close() {}
    }

    private val tail = run {
        val t = ByteArray(128)
        t[0] = 'T'.code.toByte(); t[1] = 'A'.code.toByte(); t[2] = 'G'.code.toByte()
        t
    }

    private fun makeStream(frameCount: Int, id3Size: Int = 0, withTail: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        if (id3Size > 0) out.write(id3Tag(id3Size))
        out.write(buildFrames(frameCount))
        if (withTail) out.write(tail)
        return out.toByteArray()
    }

    // --- clipExact --------------------------------------------------------------

    private fun clipExact(stream: ByteArray, cuts: ClipCuts): ByteArray {
        val out = ByteArrayOutputStream()
        MemSource(stream).use { src -> Mp3.clipExact(src, cuts, out) }
        return out.toByteArray()
    }

    @Test
    fun `exact clip copies tag frames and tail with nearest-boundary cuts`() {
        val stream = makeStream(100, id3Size = 20)
        val tagLen = 30L
        // Cut frames 5..20 (start a bit after frame 5's start, end before 21).
        val cuts = ClipCuts(5 * fd + 1000, 21 * fd - 1000)
        val out = clipExact(stream, cuts)
        // ID3v2 tag passes through first
        assertArrayEquals(stream.copyOf(tagLen.toInt()), out.copyOf(tagLen.toInt()))
        // ID3v1 tail passes through last
        assertArrayEquals(tail, out.copyOfRange(out.size - 128, out.size))
        // frame payloads match the expected selection exactly
        val expect = ClipCuts(5 * fd + 1000, 21 * fd - 1000)
            .select((0 until 100).map { it * fd })
            .size
        val idxs = outputFrameIndices(out, tagLen.toInt())
        assertEquals(expect, idxs.size)
        val first = idxs.first()
        assertEquals((0 until idxs.size).map { first + it }, idxs) // contiguous
        // nearest-boundary start: 1000us into frame 5 -> frame 5's start is nearer
        assertEquals(5, first)
    }

    @Test
    fun `exact clip start snaps back to the previous boundary when nearer`() {
        val stream = makeStream(100)
        // 100us after frame 5's start: frame 5's boundary is nearer than frame 6's
        val cuts = ClipCuts(5 * fd + 100, 20 * fd)
        val out = clipExact(stream, cuts)
        val idxs = outputFrameIndices(out, 0)
        assertEquals(5, idxs.first())
    }

    @Test
    fun `exact clip keeps a straddling end frame that is mostly inside`() {
        val stream = makeStream(100)
        val cuts = ClipCuts(0, 10 * fd + 3 * fd / 4)
        val out = clipExact(stream, cuts)
        val idxs = outputFrameIndices(out, 0)
        assertEquals((0..10).toList(), idxs)
    }

    @Test
    fun `exact clip drops a straddling end frame that is mostly outside`() {
        val stream = makeStream(100)
        val cuts = ClipCuts(0, 10 * fd + fd / 4)
        val out = clipExact(stream, cuts)
        assertEquals((0..9).toList(), outputFrameIndices(out, 0))
    }

    @Test
    fun `exact clip at an exact frame boundary ends there`() {
        val stream = makeStream(100)
        val out = clipExact(stream, ClipCuts(2 * fd, 10 * fd))
        assertEquals((2..9).toList(), outputFrameIndices(out, 0))
    }

    @Test
    fun `exact clip covering everything keeps every frame`() {
        val stream = makeStream(40)
        val out = clipExact(stream, ClipCuts(0, 1000 * fd))
        val idxs = outputFrameIndices(out, 0)
        assertEquals((0 until 40).toList(), idxs)
    }

    @Test
    fun `exact clip fully past the stream throws`() {
        val stream = makeStream(10)
        assertThrows(ClipFastPathUnsupported::class.java) {
            clipExact(stream, ClipCuts(1000 * fd, 2000 * fd))
        }
    }

    @Test
    fun `exact clip handles tags longer than the probe buffer`() {
        val stream = makeStream(20, id3Size = 70_000)
        val tagLen = 70_010L
        val out = clipExact(stream, ClipCuts(0, 10 * fd))
        assertArrayEquals(stream.copyOf(tagLen.toInt()), out.copyOf(tagLen.toInt()))
        assertEquals((0..9).toList(), outputFrameIndices(out, tagLen.toInt()))
        assertArrayEquals(tail, out.copyOfRange(out.size - 128, out.size))
    }

    // --- clipEstimated -----------------------------------------------------------

    @Test
    fun `estimated clip lands near the requested window on a CBR stream`() {
        val stream = makeStream(400)
        val out = ByteArrayOutputStream()
        MemSource(stream).use { src ->
            Mp3.clipEstimated(src, ClipCuts(100 * fd, 130 * fd), out)
        }
        val bytes = out.toByteArray()
        // ID3-less stream: audio starts at 0
        val idxs = outputFrameIndices(bytes, 0)
        assertTrue("got ${idxs.size} frames", idxs.size in 29..31) // ~30 frames requested
        assertTrue("start frame ${idxs.first()}", idxs.first() in 98..102) // jump + resync
        assertEquals((idxs.first() until idxs.first() + idxs.size).toList(), idxs) // contiguous
        // duration ~= requested
        val durUs = idxs.size * fd
        assertTrue("duration ${durUs / 1000}ms", Math.abs(durUs - 30 * fd) <= 2 * fd)
    }

    @Test
    fun `estimated clip copies head tag and tail`() {
        val stream = makeStream(400, id3Size = 500)
        val tagLen = 510
        val out = ByteArrayOutputStream()
        MemSource(stream).use { src ->
            Mp3.clipEstimated(src, ClipCuts(50 * fd, 60 * fd), out)
        }
        val bytes = out.toByteArray()
        assertArrayEquals(stream.copyOf(tagLen), bytes.copyOf(tagLen))
        assertArrayEquals(tail, bytes.copyOfRange(bytes.size - 128, bytes.size))
        assertTrue(outputFrameIndices(bytes, tagLen).isNotEmpty())
    }

    @Test
    fun `estimated clip throws on garbage input`() {
        val junk = ByteArray(4096) { 0x11 }
        val out = ByteArrayOutputStream()
        assertThrows(ClipFastPathUnsupported::class.java) {
            MemSource(junk).use { src -> Mp3.clipEstimated(src, ClipCuts(0, 10 * fd), out) }
        }
    }
}
