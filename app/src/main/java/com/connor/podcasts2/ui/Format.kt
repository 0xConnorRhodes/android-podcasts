package com.connor.podcasts2.ui

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

fun formatMs(ms: Long): String {
    val totalSec = ms / 1000
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

fun formatSec(sec: Long?): String? = sec?.let { formatMs(it * 1000) }

private val SHORT_DATE = DateTimeFormatter.ofPattern("MMM d, yyyy")

fun formatDateMs(ms: Long?): String? {
    ms ?: return null
    return runCatching {
        SHORT_DATE.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))
    }.getOrNull()
}

fun formatBytes(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> "%.1f GB".format(bytes / 1e9)
    bytes >= 1_000_000 -> "%.1f MB".format(bytes / 1e6)
    bytes >= 1_000 -> "%.0f KB".format(bytes / 1e3)
    else -> "$bytes B"
}
