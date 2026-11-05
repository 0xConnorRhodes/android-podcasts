package com.connor.podcasts2.ui

import android.graphics.Typeface
import android.text.Html
import android.text.SpannedString
import android.text.style.CharacterStyle
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.URLSpan
import android.text.style.UnderlineSpan
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.connor.podcasts2.App
import com.connor.podcasts2.data.Chapter
import com.connor.podcasts2.data.DownloadRecord
import com.connor.podcasts2.data.DownloadState
import com.connor.podcasts2.data.Episode
import com.connor.podcasts2.data.FeedSnapshot
import com.connor.podcasts2.data.Subscription
import com.connor.podcasts2.data.findChapterIndex
import com.connor.podcasts2.data.parseDateMs
import com.connor.podcasts2.ui.theme.DialogBarContrast
import kotlinx.coroutines.launch

/**
 * Episode detail overlay (design 2 from the Nov 2026 mockup round): header
 * with Play / Up next / Download / mark-played actions, then a Show notes |
 * Chapters segmented pill control and a swipeable pager — tap a pill or swipe
 * horizontally to flip between the two views. Opened by tapping an episode
 * row on the New, Podcast, and Queue pages; playing happens through the Play
 * button or a chapter tap, never by opening the sheet itself.
 *
 * Chapters load for ANY episode (not just the playing one) via
 * ChaptersStore.load; tapping a chapter of the current episode seeks there,
 * tapping a chapter of any other episode starts it from that point.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EpisodeSheet(
    sub: Subscription,
    snapshot: FeedSnapshot?,
    episode: Episode,
    onDismiss: () -> Unit,
    /** Play from [Long] chapter-start ms, or null = resume/play from the top. */
    onPlay: (Long?) -> Unit,
    /** Add to Up Next (with the page's snackbar handling). Null hides the
     *  button — the Queue page's entries are already queued. */
    onQueue: (() -> Unit)?,
    onTogglePlayed: () -> Unit
) {
    val app = App.get()
    val states by app.episodes.states.collectAsState()
    val state = states["${sub.slug}\t${episode.guid}"]
    val np by app.player.nowPlaying.collectAsState()
    val position by app.player.positionMs.collectAsState()
    val isCurrent = np?.slug == sub.slug && np?.guid == episode.guid
    val darkTheme = isSystemInDarkTheme()
    val downloadRecords by app.downloads.records.collectAsState()
    val downloadRecord = downloadRecords["${sub.slug}\t${episode.guid}"]

    // Chapters for any episode; cached in ChaptersStore, empty = no chapters.
    var chapters by remember(sub.slug, episode.guid) {
        mutableStateOf<List<Chapter>?>(null)
    }
    LaunchedEffect(sub.slug, episode.guid) {
        chapters = runCatching { app.chapters.load(sub.slug, episode.guid) }
            .getOrDefault(emptyList())
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        // The sheet is its own dialog window whose status-bar contrast is set
        // once at creation and never refreshed (see podcast_player learnings:
        // modal-bottom-sheet-freezes-status-bar-contrast).
        DialogBarContrast(darkTheme)
        // fillMaxSize (not wrap) keeps the sheet pinned to the top of the
        // screen regardless of pane content: with wrap, a short chapters pane
        // shrank the sheet mid-swipe and the finger ended up off the pager.
        Column(Modifier.fillMaxSize()) {
            // Header: cover art, title, podcast · date · duration
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 12.dp)
            ) {
                PodcastArtwork(
                    coverUrl = snapshot?.coverUrl,
                    title = sub.title,
                    contentDescription = null,
                    cornerRadius = 8.dp,
                    modifier = Modifier.size(64.dp)
                )
                Column(Modifier.weight(1f).padding(start = 14.dp)) {
                    Text(
                        episode.title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                    val meta = listOfNotNull(
                        sub.title,
                        formatDateMs(parseDateMs(episode.pubDate)),
                        formatSec(episode.durationSec)
                    ).joinToString(" · ")
                    Text(
                        meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }

            // Actions: Play pill, Up next, mark played
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp)
            ) {
                val resume = state != null && !state.finished && state.positionMs > 30_000
                Button(
                    onClick = { onDismiss(); onPlay(null) },
                    shape = CircleShape,
                    contentPadding = ButtonDefaults.ButtonWithIconContentPadding
                ) {
                    Icon(
                        Icons.Filled.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(if (resume) "Resume" else "Play")
                }
                if (onQueue != null && !isCurrent) {
                    Spacer(Modifier.width(10.dp))
                    OutlinedButton(
                        onClick = { onDismiss(); onQueue() },
                        shape = CircleShape,
                        contentPadding = ButtonDefaults.ButtonWithIconContentPadding
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.PlaylistAdd,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(7.dp))
                        Text("Up next")
                    }
                }
                // Download pill (Nov 2026 mockup round, variant B): same
                // states as the episode-list rows — download / progress+%
                // / downloaded (tap deletes) / failed (tap retries).
                DownloadPill(
                    record = downloadRecord,
                    onDownload = { app.downloadManager.enqueue(sub, episode) },
                    onDelete = { app.downloadManager.delete(sub, episode) }
                )
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onTogglePlayed) {
                    if (state?.finished == true) {
                        Icon(
                            Icons.AutoMirrored.Filled.Undo,
                            contentDescription = "Mark unplayed",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Icon(
                            Icons.Filled.Check,
                            contentDescription = "Mark played",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            // Notes | Chapters: segmented pill control synced with a
            // swipeable pager (tap a pill or swipe horizontally). Episodes
            // without chapters skip the control and show notes alone.
            val hasChapters = !chapters.isNullOrEmpty()
            val scope = rememberCoroutineScope()
            val pagerState = rememberPagerState(pageCount = { if (hasChapters) 2 else 1 })
            if (hasChapters) {
                SegmentedTabs(
                    chapterCount = chapters!!.size,
                    selected = pagerState.currentPage,
                    onSelect = { page -> scope.launch { pagerState.animateScrollToPage(page) } }
                )
            }
            HorizontalPager(
                state = pagerState,
                verticalAlignment = Alignment.Top,
                modifier = Modifier.fillMaxWidth().weight(1f)
            ) { page ->
                if (page == 0) {
                    // Notes pane
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                    ) {
                        val notes = episode.description?.takeIf { it.isNotBlank() }
                        if (notes != null) {
                            val linkColor = MaterialTheme.colorScheme.primary
                            Text(
                                // Timestamp taps: seek when it's the playing
                                // episode; any other episode starts playing
                                // from that point (same as the Chapters pane).
                                remember(notes, linkColor, isCurrent) {
                                    ShowNotes.annotated(notes, linkColor) { ms ->
                                        if (isCurrent) app.player.seekTo(ms) else onPlay(ms)
                                    }
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)
                            )
                        } else {
                            Text(
                                "No show notes for this episode.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                    }
                } else {
                    // Chapters pane
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                    ) {
                        val loaded = chapters.orEmpty()
                        val activeIdx = if (isCurrent) findChapterIndex(loaded, position) else -1
                        loaded.forEachIndexed { i, ch ->
                            val active = i == activeIdx
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (isCurrent) app.player.seekTo(ch.startMs) else onPlay(ch.startMs)
                                    }
                                    .padding(horizontal = 20.dp, vertical = 12.dp)
                            ) {
                                Text(
                                    "${i + 1}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (active) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.width(28.dp)
                                )
                                Text(
                                    ch.title,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = if (active) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurface,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f).padding(end = 12.dp)
                                )
                                Text(
                                    formatMs(ch.startMs),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (active) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (i < loaded.lastIndex) {
                                HorizontalDivider(Modifier.padding(start = 48.dp))
                            }
                        }
                        Spacer(Modifier.height(24.dp))
                    }
                }
            }
        }
    }
}

/** Segmented pill control: [Show notes | Chapters] in a rounded track, the
 *  selected pill washed in the app's primary tint (same selection language as
 *  the New-page filter chips); Chapters carries a count badge. */
@Composable
internal fun SegmentedTabs(
    chapterCount: Int,
    selected: Int,
    onSelect: (Int) -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        TabPill("Show notes", badge = null, selected = selected == 0, onClick = { onSelect(0) },
            modifier = Modifier.weight(1f))
        TabPill("Chapters", badge = chapterCount, selected = selected == 1, onClick = { onSelect(1) },
            modifier = Modifier.weight(1f))
    }
}

@Composable
internal fun TabPill(
    label: String,
    badge: Int?,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .height(34.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                else Color.Transparent
            )
            .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (badge != null) {
            Spacer(Modifier.width(7.dp))
            Text(
                "$badge",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier
                    .background(MaterialTheme.colorScheme.primary, CircleShape)
                    .padding(horizontal = 7.dp, vertical = 1.dp)
            )
        }
    }
}

/** HTML (or plain-text) show notes as [AnnotatedString]: bold/italic,
 *  underline, strikethrough, tappable links (LinkAnnotation.Url opens the
 *  browser), and tappable media timestamps — h:mm:ss / mm:ss runs become
 *  clickable links that call [onTimestamp] with the parsed position, so a tap
 *  on "00:03:40" seeks the playing episode there. Unknown tags are stripped
 *  by Html.fromHtml. Single renderer for the episode sheet and the player
 *  screen's notes.
 *
 *  Newlines: notes without any '<' are plain text (feeds HTML-strip
 *  itunes:summary, and this feed has no content:encoded). Html.fromHtml
 *  collapses every source newline into a space (its SAX characters() handler
 *  treats newlines as spaces), which flattened the timecode list into one
 *  unreadable paragraph. Converting the newlines to <br> before the parse
 *  preserves them; blank-line runs of 3+ collapse to one blank line. */
object ShowNotes {
    /** h:mm:ss or mm:ss (also m:ss). Lookarounds keep partial matches from
     *  biting into longer digit/colon runs: "11:00:30" never yields "11:00". */
    private val TIMESTAMP = Regex("""(?<![\d:])(\d{1,2}):([0-5]\d)(?::([0-5]\d))?(?![\d:])""")

    fun annotated(
        html: String,
        linkColor: Color,
        onTimestamp: ((Long) -> Unit)? = null
    ): AnnotatedString {
        val forParser = if (html.contains('<')) html else plainToBr(html)
        val spanned = runCatching { Html.fromHtml(forParser, Html.FROM_HTML_MODE_LEGACY) }
            .getOrDefault(SpannedString(html))
        val plain: String = spanned.toString()
        // Anchor-text ranges that are already hyperlinks; timestamps inside
        // them stay part of the web link instead of getting a second link.
        val urlRanges = spanned.getSpans(0, plain.length, URLSpan::class.java)
            .map { spanned.getSpanStart(it) to spanned.getSpanEnd(it) }
        return buildAnnotatedString {
            append(plain)
            for (span in spanned.getSpans(0, plain.length, CharacterStyle::class.java)) {
                val s = spanned.getSpanStart(span)
                val e = spanned.getSpanEnd(span)
                if (s >= e || s < 0 || e > plain.length) continue
                when (span) {
                    is URLSpan -> if (span.url.isNotBlank()) addLink(
                        LinkAnnotation.Url(
                            span.url,
                            TextLinkStyles(
                                style = SpanStyle(
                                    color = linkColor,
                                    textDecoration = TextDecoration.Underline
                                )
                            )
                        ),
                        s, e
                    )
                    is StyleSpan -> {
                        val bold = span.style == Typeface.BOLD || span.style == Typeface.BOLD_ITALIC
                        val italic = span.style == Typeface.ITALIC || span.style == Typeface.BOLD_ITALIC
                        if (bold) addStyle(SpanStyle(fontWeight = FontWeight.Bold), s, e)
                        if (italic) addStyle(SpanStyle(fontStyle = FontStyle.Italic), s, e)
                    }
                    is UnderlineSpan -> addStyle(SpanStyle(textDecoration = TextDecoration.Underline), s, e)
                    is StrikethroughSpan -> addStyle(SpanStyle(textDecoration = TextDecoration.LineThrough), s, e)
                }
            }
            if (onTimestamp != null) {
                for (m in TIMESTAMP.findAll(plain)) {
                    val start = m.range.first
                    val end = m.range.last + 1
                    if (urlRanges.any { start < it.second && it.first < end }) continue
                    val ms = timestampToMs(m) ?: continue
                    addLink(
                        LinkAnnotation.Clickable(
                            tag = "seek:$ms",
                            styles = TextLinkStyles(
                                style = SpanStyle(
                                    color = linkColor,
                                    textDecoration = TextDecoration.Underline
                                )
                            ),
                            linkInteractionListener = { onTimestamp(ms) }
                        ),
                        start, end
                    )
                }
            }
        }
    }

    /** "mm:ss" -> ms; "h:mm:ss" -> ms. Group 3 present = hours form. */
    private fun timestampToMs(m: MatchResult): Long? {
        val a = m.groupValues[1].toLongOrNull() ?: return null
        val b = m.groupValues[2].toLongOrNull() ?: return null
        val c = m.groupValues[3]
        return if (c.isEmpty()) (a * 60 + b) * 60_000
        else (a * 3600 + b * 60 + c.toLong()) * 1000
    }

    private fun plainToBr(text: String): String =
        text
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace(Regex("\n{3,}"), "\n\n")
            .replace("\n", "<br>")
}

/**
 * Episode sheet's Download pill (design variant B from the Nov 2026 mockup
 * round): the same states as the episode-list rows, as a labeled outlined
 * pill — Download → spinner+percent → Downloaded (tap deletes, like the
 * list row) → Retry (red, tap re-enqueues). PAUSED lands on the plain
 * Download branch and re-enqueues, which is what the user wants there.
 */
@Composable
internal fun DownloadPill(
    record: DownloadRecord?,
    onDownload: () -> Unit,
    onDelete: () -> Unit
) {
    when (record?.state) {
        DownloadState.DONE -> OutlinedButton(
            onClick = onDelete,
            shape = CircleShape,
            contentPadding = ButtonDefaults.ButtonWithIconContentPadding
        ) {
            Icon(
                Icons.Filled.DownloadDone,
                contentDescription = "Delete download",
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(7.dp))
            Text("Downloaded")
        }
        DownloadState.FAILED -> OutlinedButton(
            onClick = onDownload,
            shape = CircleShape,
            contentPadding = ButtonDefaults.ButtonWithIconContentPadding
        ) {
            Icon(
                Icons.Filled.ErrorOutline,
                contentDescription = "Download failed, tap to retry",
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.error
            )
            Spacer(Modifier.width(7.dp))
            Text("Retry")
        }
        DownloadState.RUNNING, DownloadState.QUEUED -> OutlinedButton(
            // In progress: no-op tap target that keeps the pill visible
            // (and the actions row layout stable) until the download lands.
            onClick = {},
            enabled = false,
            shape = CircleShape,
            contentPadding = ButtonDefaults.ButtonWithIconContentPadding
        ) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(7.dp))
            Text(
                if (record != null && record.totalBytes > 0)
                    "${record.bytes * 100 / record.totalBytes}%" else "…",
                color = MaterialTheme.colorScheme.primary
            )
        }
        else -> OutlinedButton(
            onClick = onDownload,
            shape = CircleShape,
            contentPadding = ButtonDefaults.ButtonWithIconContentPadding
        ) {
            Icon(
                Icons.Filled.Download,
                contentDescription = "Download",
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(7.dp))
            Text("Download")
        }
    }
}
