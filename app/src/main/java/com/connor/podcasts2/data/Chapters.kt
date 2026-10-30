package com.connor.podcasts2.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * Chapter support. Two sources exist in the wild and both are covered:
 *
 *  1. Podcasting 2.0 sidecar: the RSS item carries <podcast:chapters
 *     url="..."> pointing at a JSON file ({version, chapters:[{startTime,
 *     endTime?, title, ...}]}, times in seconds) — parsed by
 *     [parseChaptersJson].
 *  2. ID3v2 CHAP frames embedded in the mp3 itself (each with a TIT2 title
 *     sub-frame) — parsed by [Id3Chapters.parse] from the first bytes of the
 *     media file.
 *
 * [findChapterIndex] and the skip-target helpers are pure functions so the
 * player screen can compute jumps without touching playback state.
 */

/** Parse a Podcasting 2.0 chapters JSON document. Permissive: accepts
 *  v1.0-1.2 (float seconds, optional endTime/title), sorts by start time,
 *  drops non-positive entries, and fills missing endTime from the next
 *  chapter. Returns an empty list on anything unparseable. */
fun parseChaptersJson(text: String): List<Chapter> {
    val arr = try {
        (JSONObject(text).optJSONArray("chapters") ?: return emptyList())
    } catch (_: Exception) {
        return emptyList()
    }
    data class Raw(val startMs: Long, val endMs: Long?, val title: String?)

    val raws = ArrayList<Raw>(arr.length())
    for (i in 0 until arr.length()) {
        val o: JSONObject = try { arr.getJSONObject(i) } catch (_: Exception) { continue }
        // Times are seconds, often fractional (e.g. 61.5). Round, don't floor,
        // so 59.999 doesn't become 59.
        val startSec = o.optDouble("startTime", Double.NaN)
        if (startSec.isNaN() || startSec < 0) continue
        val endSec = if (o.has("endTime") && !o.isNull("endTime")) o.optDouble("endTime", Double.NaN) else Double.NaN
        raws += Raw(
            startMs = Math.round(startSec * 1000.0),
            endMs = if (endSec.isNaN() || endSec < 0) null else Math.round(endSec * 1000.0),
            title = o.optString("title", "").trim().ifBlank { null }
        )
    }
    if (raws.isEmpty()) return emptyList()
    // Keep the author's order unless it contradicts the timeline, then trust
    // the timeline (start times are what jumps seek to).
    val sorted = if (raws.zipWithNext().all { (a, b) -> a.startMs <= b.startMs }) raws
    else raws.sortedBy { it.startMs }
    return sorted.mapIndexed { i, r ->
        Chapter(
            title = r.title ?: "Chapter ${i + 1}",
            startMs = r.startMs,
            endMs = r.endMs ?: sorted.getOrNull(i + 1)?.startMs
        )
    }
}

/** Index of the chapter playing at [positionMs]: the last one that started.
 *  -1 when there are no chapters or the position is before the first. */
fun findChapterIndex(chapters: List<Chapter>, positionMs: Long): Int {
    if (chapters.isEmpty()) return -1
    var idx = -1
    for (i in chapters.indices) {
        if (chapters[i].startMs <= positionMs) idx = i else break
    }
    return idx
}

/** Skip-back target: the current chapter's start when we're more than
 *  [restartThresholdMs] into it, else the previous chapter's start (0 when
 *  already in the first). Null when there are no chapters. */
fun chapterBackTarget(chapters: List<Chapter>, positionMs: Long, restartThresholdMs: Long = 3_000): Long? {
    val idx = findChapterIndex(chapters, positionMs)
    if (idx < 0) return chapters.firstOrNull()?.startMs
    val cur = chapters[idx]
    return if (positionMs - cur.startMs > restartThresholdMs) cur.startMs
    else chapters.getOrNull(idx - 1)?.startMs ?: 0L
}

/** Skip-forward target: the next chapter's start, or null when in the last
 *  chapter (or there are no chapters). */
fun chapterForwardTarget(chapters: List<Chapter>, positionMs: Long): Long? {
    val idx = findChapterIndex(chapters, positionMs)
    return chapters.getOrNull(idx + 1)?.startMs
}

/**
 * ID3v2 CHAP/CTOC chapter extraction from the leading bytes of an mp3.
 * Handles ID3v2.3 (plain 32-bit frame sizes) and v2.4 (syncsafe sizes).
 * CHAP body: chapter id (NUL-terminated), 4x uint32 BE (start ms, end ms,
 * start offset, end offset), then sub-frames; the TIT2 text frame carries
 * the title. Returns chapters in file order with start/end in ms.
 */
object Id3Chapters {

    /** Parse chapters out of the first bytes of a media file. Returns an
     *  empty list when the bytes don't start with an ID3v2 tag holding CHAP
     *  frames, or when the tag is truncated (caller should fetch more). */
    fun parse(bytes: ByteArray): List<Chapter> {
        if (bytes.size < 10 || bytes[0] != 'I'.code.toByte() ||
            bytes[1] != 'D'.code.toByte() || bytes[2] != '3'.code.toByte()
        ) return emptyList()
        val major = bytes[3].toInt() and 0xff
        if (major < 3 || major > 4) return emptyList()
        val tagSize = syncsafe(bytes, 6)
        if (tagSize <= 0) return emptyList()

        var pos = 10
        // An extended header may sit between the tag header and frames (v2.3/2.4).
        val flags = (bytes[5].toInt() and 0xff)
        if (flags and 0x40 != 0 && pos + 4 <= bytes.size) {
            val extSize = if (major == 4) syncsafe(bytes, pos) else {
                // v2.3 stores the extended header size excluding its own 4 size bytes.
                u32(bytes, pos).toInt() + 4
            }
            pos += extSize
        }
        val tagEnd = minOf(bytes.size, 10 + tagSize)

        val chapters = ArrayList<Chapter>()
        while (pos + 10 <= tagEnd) {
            val id = frameId(bytes, pos)
            if (!id.all { it in 'A'..'Z' || it in '0'..'9' }) break // padding/garbage
            val size = if (major == 4) syncsafe(bytes, pos + 4) else u32(bytes, pos + 4).toInt()
            if (size <= 0 || pos + 10 + size > bytes.size) break
            val body = bytes.copyOfRange(pos + 10, pos + 10 + size)
            if (id == "CHAP") chapFrame(body)?.let { chapters.add(it) }
            pos += 10 + size
        }
        // File order is the play order in practice; keep it, but repair any
        // out-of-order outliers by sorting on start time.
        return if (chapters.zipWithNext().all { (a, b) -> a.startMs <= b.startMs }) chapters
        else chapters.sortedBy { it.startMs }
    }

    /** Extract (startMs, endMs, title?) from a CHAP frame body. */
    private fun chapFrame(body: ByteArray): Chapter? {
        if (body.size < 20) return null
        // chapter id: NUL-terminated (v2.3 uses ISO-8859-1; byte-wise scan is fine)
        var p = 0
        while (p < body.size && body[p] != 0.toByte()) p++
        if (p + 17 > body.size) return null // id + NUL + 4x uint32
        p++ // skip NUL
        val startMs = u32(body, p)
        val endMsRaw = u32(body, p + 4)
        p += 16 // start, end, startOffset, endOffset
        var title: String? = null
        while (p + 10 <= body.size) {
            val subId = frameId(body, p)
            if (!subId.all { it in 'A'..'Z' || it in '0'..'9' }) break
            val subSize = u32(body, p + 4).toInt()
            if (subSize <= 0 || p + 10 + subSize > body.size) break
            if (subId == "TIT2" && title == null) {
                title = decodeText(body, p + 10, subSize)
            }
            p += 10 + subSize
        }
        if (startMs < 0) return null
        // endMs 0xFFFFFFFF (or 0) means "until next chapter"
        val endMs = if (endMsRaw <= 0 || endMsRaw >= 4_294_967_294L) null else endMsRaw
        return Chapter(title = title?.trim().orEmpty().ifBlank { "Chapter" }, startMs = startMs, endMs = endMs)
    }

    /** Decode an ID3 text frame body: first byte is the encoding, rest is
     *  text (NUL-terminated). */
    private fun decodeText(body: ByteArray, off: Int, size: Int): String {
        if (size <= 1) return ""
        val enc = body[off].toInt() and 0xff
        val textBytes = body.copyOfRange(off + 1, off + size)
        val raw = when (enc) {
            0 -> String(textBytes, charset("ISO-8859-1"))
            3 -> String(textBytes, Charsets.UTF_8)
            1, 2 -> { // UTF-16 with BOM (1) / big-endian without BOM (2)
                val cs = if (enc == 2) Charsets.UTF_16BE else Charsets.UTF_16
                runCatching { String(textBytes, cs) }.getOrElse { String(textBytes, Charsets.UTF_16LE) }
            }
            else -> return ""
        }
        return raw.substringBefore('\u0000')
    }

    private fun frameId(b: ByteArray, off: Int): String =
        String(b, off, 4, Charsets.ISO_8859_1)

    /** Big-endian uint32 as Long (unsigned up to 2^32-1). */
    private fun u32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xff) shl 24) or ((b[off + 1].toLong() and 0xff) shl 16) or
            ((b[off + 2].toLong() and 0xff) shl 8) or (b[off + 3].toLong() and 0xff)

    /** Synchsafe integer: 4x7-bit groups, top bit of each byte must be 0. */
    private fun syncsafe(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0x7f) shl 21) or ((b[off + 1].toInt() and 0x7f) shl 14) or
            ((b[off + 2].toInt() and 0x7f) shl 7) or (b[off + 3].toInt() and 0x7f)
}
