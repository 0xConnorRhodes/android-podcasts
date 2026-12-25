package com.connor.podcasts.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationEndReason
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.graphics.ExperimentalAnimationGraphicsApi
import androidx.compose.animation.graphics.res.animatedVectorResource
import androidx.compose.animation.graphics.res.rememberAnimatedVectorPainter
import androidx.compose.animation.graphics.vector.AnimatedImageVector
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import com.connor.podcasts.ui.theme.DialogBarContrast
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardDoubleArrowLeft
import androidx.compose.material.icons.filled.KeyboardDoubleArrowRight
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay30
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Velocity
import com.connor.podcasts.App
import com.connor.podcasts.R
import com.connor.podcasts.clip.ClipSession
import com.connor.podcasts.clip.ClipViewEffect
import com.connor.podcasts.clip.defaultClipFileName
import com.connor.podcasts.data.Chapter
import com.connor.podcasts.data.chapterBackTarget
import com.connor.podcasts.data.chapterForwardTarget
import com.connor.podcasts.data.effectiveGainDb
import com.connor.podcasts.data.findChapterIndex
import com.connor.podcasts.data.nowIso
import com.connor.podcasts.data.parseDateMs
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Speed slider range and step, matching the audiobook player's fine control. */
private const val MIN_SPEED = 0.5f
private const val MAX_SPEED = 2.5f
private const val SPEED_STEP = 0.05f

/**
 * The player's in-place panels. Exactly one can be open: [PlayerScreen]
 * holds a single nullable [PlayerOverlay] as the only source of truth, so
 * opening one closes whichever was open and a future panel inherits the
 * rule by becoming a value here. Modal surfaces (chapter sheet, dialogs,
 * the seek-history dropdown) and the show-notes pane swap are not panels
 * of this kind and keep their own state.
 */
internal enum class PlayerOverlay { Speed, Preamp, Clip }

/** The buttons in the player's pill toolbar row. */
internal enum class ToolbarButton { Shownotes, Speed, Preamp }

/**
 * Exclusive takeover in the pill toolbar, mirroring the audiobook
 * player's ToolRow: while the Speed or Preamp overlay is expanded, only
 * that overlay's own button stays in the row (the expanded overlay alone
 * occupies the toolbar area) and the other buttons fold away. Dismissing
 * the overlay (openOverlay back to null) restores every button. The Clip
 * panel is not a toolbar overlay: it sits below the playback controls,
 * so it leaves the pill row alone, exactly as the audiobook player's
 * clip sheet leaves its SpeedRow alone.
 */
internal fun toolbarButtonVisible(button: ToolbarButton, openOverlay: PlayerOverlay?): Boolean =
    when (openOverlay) {
        PlayerOverlay.Speed -> button == ToolbarButton.Speed
        PlayerOverlay.Preamp -> button == ToolbarButton.Preamp
        null, PlayerOverlay.Clip -> true
    }

private const val TOOL_ANIMATION_MILLIS = 220

/** Longest press that still counts as a two-finger tap (not a hold). */
private const val TWO_FINGER_TAP_MAX_MS = 500L

/**
 * A two-finger tap on the cover-art band toggles play/pause: at least two
 * pointers went down together, none travelled past touch slop (a swipe or
 * drag is not a tap), the press was short, and every finger landed inside
 * the art's horizontal band. Pure so the rule is unit-testable.
 */
internal fun isTwoFingerTap(
    maxPointers: Int,
    movedBeyondSlop: Boolean,
    durationMs: Long,
    allInBand: Boolean
): Boolean =
    maxPointers >= 2 && !movedBeyondSlop &&
        durationMs in 0..TWO_FINGER_TAP_MAX_MS && allInBand

/** Below this pane height the cover art hides instead of painting a sliver
 *  (or worse, overflowing the zero-height pane — see $home_repo/apps/android/learnings/). */
private val ART_PANE_MIN = 96.dp

/**
 * AntennaPod-style now playing screen: collapse chevron up top, big rounded
 * cover art (swappable for a shownotes pane), episode metadata, a pill row of
 * Shownotes / speed / dB (an expanded overlay's slider renders above the
 * row and takes the row over exclusively: chevrons + its own pill only),
 * the seek bar,
 * and the controls row of prev-chapter / rewind / big play-pause / forward /
 * next-chapter centered with next episode at the right edge.
 *
 * The Up Next queue is a bottom sheet over the pane: swipe up anywhere on
 * the player — or tap the cover-corner queue button — slides it up over
 * the player; swipe down on it (handle, header, or a list at its top) or
 * back slides it away. Swipe down on the player itself (sheet closed)
 * collapses to the screen beneath.
 *
 * Episodes with chapters (Podcasting 2.0 JSON sidecar or ID3 CHAP frames, see
 * ChaptersStore) additionally show a circled chapter chip right of the episode
 * title that opens a bottom sheet chapter picker.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(onBack: () -> Unit, initialPage: Int = 0) {
    val app = App.get()
    val np by app.player.nowPlaying.collectAsState()
    val position by app.player.positionMs.collectAsState()
    val queueCount by app.queue.items.collectAsState()
    val subs by app.subs.subs.collectAsState()
    val defaultGain by app.settings.defaultGainDb.collectAsState()
    val skipSilence by app.settings.skipSilence.collectAsState()
    val dismissSwipeDp by app.settings.dismissSwipeDp.collectAsState()
    var showNotes by rememberSaveable { mutableStateOf(false) }
    var showChapters by rememberSaveable { mutableStateOf(false) }
    // Single source of truth for which in-place panel is open (null = none).
    // Stored as the enum name so rememberSaveable can persist it.
    var openOverlayName by rememberSaveable { mutableStateOf<String?>(null) }
    val openOverlay = openOverlayName?.let { PlayerOverlay.valueOf(it) }
    val setOpenOverlay: (PlayerOverlay?) -> Unit = { openOverlayName = it?.name }
    val toggleOverlay: (PlayerOverlay) -> Unit =
        { setOpenOverlay(if (openOverlay == it) null else it) }
    // The overlay the pill row and the slider slot above it show, if any.
    // Clip is not a toolbar overlay (its panel sits below the controls),
    // so while it is open the toolbar looks exactly as it does closed.
    val toolbarOverlay = when (openOverlay) {
        PlayerOverlay.Speed, PlayerOverlay.Preamp -> openOverlay
        null, PlayerOverlay.Clip -> null
    }
    val panelOpen = openOverlay != null
    val onDismissPanel: () -> Unit = { setOpenOverlay(null) }
    // Previous-positions dropdown contents; null = closed (audiobook's
    // seekHistoryMenu pattern). Screen-local so leaving the player always
    // closes it — an app-scoped flow would re-open the popup on return.
    var seekHistory by remember { mutableStateOf<List<com.connor.podcasts.data.SeekHistoryEntry>?>(null) }
    val chapters by app.chapters.chapters.collectAsState()
    // Mirror of the controller speed: chevron taps and slider drags update it
    // directly so the label tracks even while paused (no playback state change
    // would otherwise trigger recomposition). Re-read per episode.
    var speed by remember(np?.guid) { mutableFloatStateOf(speedNow(app)) }
    val onSpeedChange: (Float) -> Unit = {
        speed = it
        app.player.setSpeed(it)
    }

    // Clip cutting. The session owns selection, preview and export state and
    // outlives recomposition; leaving the screen disposes it, which stops and
    // restores any in-flight preview.
    val clip = remember { ClipSession(app) }
    val clipState by clip.clipState.collectAsState()
    val clipSnackbar = remember { SnackbarHostState() }
    var showSaveClip by rememberSaveable { mutableStateOf(false) }
    var showMarkPlayedDialog by rememberSaveable { mutableStateOf(false) }
    val clipFolderUri by app.settings.clipFolderUri.collectAsState()
    LaunchedEffect(clip) {
        clip.viewEffects.collect { effect ->
            when (effect) {
                is ClipViewEffect.Saved -> clipSnackbar.showSnackbar("Clip saved")
                is ClipViewEffect.SaveFailed -> clipSnackbar.showSnackbar(
                    effect.reason?.let { "Could not save clip ($it)" } ?: "Could not save clip"
                )
            }
        }
    }
    DisposableEffect(clip) {
        onDispose { clip.dispose() }
    }
    // Clip is one value of the single overlay state: selecting it opens the
    // session, and any overlay change away from Clip (another panel opening,
    // a void tap dismiss, the panel's own close) closes the session. If the
    // session ends on its own, the overlay follows it closed.
    LaunchedEffect(openOverlay) {
        if (openOverlay == PlayerOverlay.Clip) clip.open()
        else if (clipState != null) clip.close()
    }
    LaunchedEffect(clipState) {
        if (clipState == null && openOverlay == PlayerOverlay.Clip) setOpenOverlay(null)
    }

    val now = np
    val sub = now?.let { n -> subs.firstOrNull { it.slug == n.slug && !it.deleted } }
    // Cache-first, like PodcastScreen: the memory cache only. A tap on the
    // cold-start mini player can open this screen while the feed loader is
    // still parsing the episode's feed — the synchronous get() that was
    // here read + parsed a multi-MB file on the main thread between the tap
    // and a drawn player. Show notes/date/chapter data fill in on the next
    // FeedCache version bump.
    val feedsVersion by app.feeds.version.collectAsState()
    val episode = remember(now?.slug, now?.guid, feedsVersion) {
        now?.let { n -> app.feeds.peek(n.slug)?.episodes?.firstOrNull { it.guid == n.guid } }
    }
    LaunchedEffect(now?.slug) { now?.let { app.feeds.loadAsync(it.slug) } }
    // Startup bench marker (cold-start interaction bench reads it next to
    // its tap timestamp): the first composition of the expanded player.
    var loggedCompose by remember { mutableStateOf(false) }
    if (!loggedCompose) {
        loggedCompose = true
        android.util.Log.d("StartupTrace", "player composed at=${System.currentTimeMillis()}")
    }
    val duration = now?.durationMs ?: 0L

    // Swipe-down-to-collapse, the chevron's gesture twin: the whole player
    // follows the finger; past 150dp the drag hands off to a slide that
    // carries the pane fully off the bottom of the screen, revealing the
    // live screen beneath (the player is an overlay above it, see AppNav)
    // with the mini player bar, then onBack() closes the overlay. Under the
    // threshold it springs back up. Drags that start on the scrollable
    // show-notes pane are consumed by the scroll first, so swiping still
    // scrolls notes.
    val back = rememberUpdatedState(onBack)
    // Birth from the mini bar's swipe-up expand: the bar owns the opening
    // drag and writes its offset as a fraction of screen height into
    // PlayerOpenDrag. The player must be born AT that offset — the entry
    // slide-in is skipped for a drag birth (MainActivity) and the offset
    // starts at the fraction — then mirrors the bar frame by frame until
    // the bar's settle hands ownership back (PlayerOpenDragMirror).
    val bornFromDrag = remember { PlayerOpenDrag.fraction.value != null }
    val configScreenH = with(LocalDensity.current) {
        LocalConfiguration.current.screenHeightDp.dp.toPx()
    }
    val dragY = remember {
        Animatable(
            (if (bornFromDrag) PlayerOpenDrag.fraction.value ?: 1f else 0f) * configScreenH
        )
    }
    if (bornFromDrag) {
        PlayerOpenDragMirror(dragY, onAborted = { back.value() })
    }
    val scope = rememberCoroutineScope()
    var screenH by remember { mutableIntStateOf(0) }
    var dismissing by remember { mutableStateOf(false) }
    val collapse = {
        if (!dismissing) {
            dismissing = true
            scope.launch {
                dragY.animateTo(
                    screenH.toFloat(),
                    tween(300, easing = FastOutSlowInEasing)
                )
                back.value()
            }
        }
    }
    // The Up Next queue is a bottom-sheet overlay: swiping UP anywhere on
    // the player slides it up over the player (the sheet follows the
    // finger), and swiping DOWN on it — or back — slides it back down.
    // The cover-corner queue button runs the same slide. sheetY tracks
    // the offset as a FRACTION of screen height (0 = open, 1 = parked
    // below the screen) so a mid-session resize (fold/unfold) can't
    // strand it at a stale pixel position.
    var coverPulseKey by remember { mutableIntStateOf(0) }
    var queueOpen by rememberSaveable { mutableStateOf(initialPage == 1) }
    val sheetY = remember { Animatable(if (queueOpen) 0f else 1f) }
    // Whether the sheet is on screen (or in flight). While parked below the
    // screen its nodes stay composed but must leave the accessibility tree:
    // TalkBack would otherwise focus an invisible queue, and uiautomator
    // dumps would report the sheet's markers as "on screen" at its parked
    // coordinates. Flipped at animation boundaries only — never per frame.
    var sheetOnScreen by remember { mutableStateOf(initialPage == 1) }
    val openSheet: () -> Unit = {
        queueOpen = true
        sheetOnScreen = true
        scope.launch { sheetY.animateTo(0f, tween(300, easing = FastOutSlowInEasing)) }
    }
    val closeSheet: () -> Unit = {
        queueOpen = false
        scope.launch {
            sheetY.animateTo(1f, tween(300, easing = FastOutSlowInEasing))
            sheetOnScreen = false
        }
    }
    val sheetCommitPx = with(LocalDensity.current) { 56.dp.toPx() }
    // Settle a finger-following sheet drag. The commit rule is relative to
    // where the drag STARTED (queueOpen is still the pre-drag state —
    // openSheet/closeSheet only run here): dismiss-dragging an open sheet
    // down commits the dismissal, swiping a closed sheet up commits the
    // open, and anything less springs back to where it was. (Measuring
    // absolute shown height instead would re-open a sheet the user just
    // dragged most of the way down — the screen is always taller than the
    // threshold.) 56dp matches M3's sheet positional default; 150dp (the
    // player-collapse rule) needed a deliberate, uncomfortable swipe.
    val settleSheet: () -> Unit = {
        if (queueOpen) {
            if (sheetY.value * screenH >= sheetCommitPx) closeSheet() else openSheet()
        } else {
            if ((1f - sheetY.value) * screenH >= sheetCommitPx) openSheet() else closeSheet()
        }
    }
    // Drags that start on the queue LIST dismiss the sheet too (standard
    // bottom-sheet feel): once the list is at its top, leftover downward
    // drag pulls the sheet; once displaced, the sheet owns the rest of
    // the drag; lifting settles it with the same commit rule.
    val sheetScroll = remember {
        object : NestedScrollConnection {
            fun pull(y: Float) {
                scope.launch {
                    sheetY.snapTo((sheetY.value + y / screenH).coerceIn(0f, 1f))
                }
            }

            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
                if (available.y > 0f && sheetY.value > 0f) {
                    pull(available.y)
                    Offset(0f, available.y)
                } else Offset.Zero

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource
            ): Offset =
                if (available.y > 0f) {
                    pull(available.y)
                    Offset(0f, available.y)
                } else Offset.Zero

            override suspend fun onPreFling(available: Velocity): Velocity =
                if (sheetY.value > 0f) {
                    settleSheet()
                    available // consumed: settle the sheet, don't fling the list
                } else Velocity.Zero
        }
    }
    BackHandler {
        if (queueOpen) closeSheet() else collapse()
    }

    Scaffold(
        modifier = Modifier
            .onSizeChanged { screenH = it.height }
            .offset { IntOffset(0, dragY.value.roundToInt()) }
            .pointerInput(dismissSwipeDp) {
                // detectVerticalDragGestures only claims a gesture after
                // vertical touch slop, so horizontal swipes (the seek
                // slider's drag, queue-row swipe-to-dismiss, any future
                // seek/brightness gestures) keep their axis untouched: a
                // horizontal-dominant drag never reaches this detector.
                // Keyed on the configured commit distance: changing it in
                // Settings re-arms this detector with the new value.
                val dismissPx = dismissSwipeDp.dp.toPx()
                // The first decisive move latches the gesture's target for
                // its whole life: upward (or any move while the queue sheet
                // is open) drags the sheet; downward on the closed player
                // drags the collapse. The latch must be STICKY — decided
                // once, from the first non-zero move, and never revisited.
                // The old code re-checked `dragAmount < 0` on every move
                // while the latch was unset, so a collapse drag that
                // REVERSED upward mid-touch (finger slides down, then back
                // up, never lifting) flipped to a sheet drag partway
                // through: dragY was stranded at its partial offset
                // (onDragEnd settled only the sheet, nothing ever zeroed
                // dragY) while sheetY rose from parked and settled into
                // its own end state — the player stayed stuck partway
                // down the screen with the sheet partway over it, and
                // dismissing the sheet left the player still stuck
                // (Connor, 2026-11-11; regression scenario
                // scripts/android-e2e/podcasts/12-drag-reversal.sh).
                // With a sticky latch a reversal just retraces the SAME
                // target's offset back toward (and clamped at) its start,
                // and release settles that one target — a consistent end
                // state by construction.
                var sheetDrag: Boolean? = null
                detectVerticalDragGestures(
                    onDragStart = { sheetDrag = null },
                    onVerticalDrag = { change, dragAmount ->
                        change.consume()
                        if (sheetDrag == null && dragAmount != 0f) {
                            sheetDrag = queueOpen || dragAmount < 0
                        }
                        when (sheetDrag) {
                            true -> scope.launch {
                                sheetY.snapTo(
                                    (sheetY.value + dragAmount / screenH).coerceIn(0f, 1f)
                                )
                            }
                            false -> scope.launch {
                                dragY.snapTo((dragY.value + dragAmount).coerceAtLeast(0f))
                            }
                            null -> Unit
                        }
                    },
                    onDragEnd = {
                        when (sheetDrag) {
                            true -> settleSheet()
                            false -> if (dragY.value >= dismissPx) collapse()
                            else scope.launch {
                                dragY.animateTo(
                                    0f,
                                    spring(stiffness = Spring.StiffnessMediumLow)
                                )
                            }
                            null -> Unit
                        }
                    },
                    onDragCancel = {
                        when (sheetDrag) {
                            true -> settleSheet()
                            false -> scope.launch {
                                dragY.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow))
                            }
                            null -> Unit
                        }
                    }
                )
            },
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(clipSnackbar) }
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                // Side-by-side on wide/short windows (landscape, split
                // panes, unfolded foldables): cover left, controls right.
                // The stacked portrait layout starves the weighted cover
                // pane there and still overflows the screen bottom.
                //
                // The split only earns its artwork pane when the controls
                // column keeps a phone width worth of room (55% of 600dp
                // is ~330dp). In narrower short windows — the bottom pane
                // of split screen — that column crushed the titles and
                // controls (Connor, 2026-12-23): there the artwork drops
                // out and the controls take the full pane width. Both
                // branches re-derive from the incoming constraints on
                // every resize, so fold, rotate, and split-screen
                // enter/exit reflow live, not just at launch.
                val shortWindow = maxHeight <= 760.dp
                val sideBySide = shortWindow && maxWidth >= 600.dp
                val controlsOnly = shortWindow && maxWidth < 600.dp

                // Cover art or show notes occupy the pane, AntennaPod-style.
                val paneContent: @Composable () -> Unit = {
                    if (now == null) {
                        Text(
                            "Nothing playing",
                            style = MaterialTheme.typography.headlineSmall,
                            textAlign = TextAlign.Center
                        )
                    } else if (showNotes) {
                        Column(
                            Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                        ) {
                            ShowNotesText(
                                episode?.description,
                                onTimestamp = remember { { ms: Long -> app.player.seekTo(ms) } }
                            )
                        }
                    } else {
                        // aspectRatio alone: within the pane the square fits
                        // the SMALLER dimension, so near-square windows can't
                        // balloon it to the full window width. Box centers it.
                        // The queue button is pinned to the art's bottom-right
                        // corner (one-hand reach) and floats 10dp PAST it, so
                        // the wrapper reserves that overhang inside the pane:
                        // width-constrained squares (the folded cover display)
                        // fill the pane exactly and the button used to fall
                        // past the pane clip — sliced off at the screen's
                        // right edge on the foldable phone outer display.
                        Box(
                            Modifier
                                .fillMaxSize()
                                // Two-finger tap anywhere in the art's
                                // horizontal band toggles play/pause. The
                                // detector sits on the full pane box (not
                                // the padded inner box) so taps BESIDE the
                                // art, in the pane's padding strip, still
                                // land on it. The band spans the pane's full
                                // width; its vertical range is the centered
                                // square's: side = min(w, h) of the inner
                                // padded area, centered in this box.
                                // Only a qualifying tap acts: single-finger
                                // gestures are never consumed (the cover's
                                // double-tap, the queue button, and the
                                // Scaffold's vertical drags keep working),
                                // and a moved or held press is not a tap.
                                // Once a second finger is down the changes
                                // are consumed so the tap cannot also fire
                                // those other gestures.
                                .pointerInput(Unit) {
                                    awaitEachGesture {
                                        var event = awaitPointerEvent()
                                        while (event.changes.none { it.changedToDown() }) {
                                            event = awaitPointerEvent()
                                        }
                                        val slop = viewConfiguration.touchSlop
                                        val origins = mutableMapOf<PointerId, Offset>()
                                        var maxPointers = 0
                                        var moved = false
                                        var startMs = Long.MAX_VALUE
                                        var endMs = 0L
                                        fun consider(e: androidx.compose.ui.input.pointer.PointerEvent) {
                                            maxPointers = maxOf(
                                                maxPointers,
                                                e.changes.count { it.pressed }
                                            )
                                            for (c in e.changes) {
                                                startMs = minOf(startMs, c.uptimeMillis)
                                                endMs = maxOf(endMs, c.uptimeMillis)
                                                val origin = origins.getOrPut(c.id) { c.position }
                                                if ((c.position - origin).getDistance() > slop) {
                                                    moved = true
                                                }
                                                if (maxPointers >= 2) c.consume()
                                            }
                                        }
                                        consider(event)
                                        while (event.changes.any { it.pressed }) {
                                            event = awaitPointerEvent()
                                            consider(event)
                                        }
                                        val pad = 12.dp.toPx()
                                        val side = minOf(
                                            size.width - 2 * pad, size.height - 2 * pad
                                        )
                                        val bandTop = (size.height - side) / 2f - slop
                                        val bandBottom = (size.height + side) / 2f + slop
                                        val allInBand = origins.values.all {
                                            it.y in bandTop..bandBottom
                                        }
                                        if (isTwoFingerTap(
                                                maxPointers, moved, endMs - startMs, allInBand
                                            )
                                        ) {
                                            coverPulseKey += 1
                                            app.player.togglePlayPause("two_finger_tap")
                                        }
                                    }
                                }
                        ) {
                        Box(
                            Modifier.fillMaxSize().padding(12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                        Box(Modifier.aspectRatio(1f)) {
                            CoverWithPlayPauseBurst(
                                coverUrl = now.coverUrl,
                                title = now.podcast,
                                playing = now.isPlaying,
                                onPlayPause = { app.player.togglePlayPause("cover_double_tap") },
                                coverPulseKey = coverPulseKey,
                                modifier = Modifier.aspectRatio(1f)
                            )
                            if (panelOpen) {
                                // Artwork layer: sits above the cover (whose
                                // double-tap toggles play/pause) and below the
                                // queue button, so a tap on the art only
                                // dismisses the open panel and has no other
                                // effect, while the queue button still acts.
                                Box(Modifier.fillMaxSize().voidTapDismiss(enabled = true, onDismissPanel))
                            }
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .offset(x = 10.dp, y = 10.dp)
                                    .size(52.dp)
                            ) {
                                // Badge is a sibling of the IconButton, not its child:
                                // IconButton clips content to a circle, which cut the
                                // badge's corner off.
                                Box {
                                    IconButton(
                                        onClick = openSheet,
                                        modifier = Modifier
                                        .fillMaxSize()
                                        .background(
                                            MaterialTheme.colorScheme.surfaceContainerHigh,
                                            CircleShape
                                        )
                                    ) {
                                        Icon(
                                            Icons.AutoMirrored.Filled.PlaylistPlay,
                                            contentDescription = "Up Next queue"
                                        )
                                    }
                                    if (queueCount.isNotEmpty()) {
                                        QueueCountBadge(
                                            queueCount.size,
                                            Modifier.align(Alignment.TopEnd)
                                        )
                                    }
                                }
                            }
                        }
                        }
                        }
                    }
                }

                val controls: @Composable ColumnScope.() -> Unit = {
        if (now != null) {
            Text(
                now.podcast +
                    episode?.pubDate?.let { parseDateMs(it) }?.let { "  •  ${formatDateMs(it)}" }.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            // Episode title with the current-chapter chip to its right;
            // the chip IS the chapters button (tap = picker sheet).
            // Centered as one block. Both caps are fractions of the row's
            // ACTUAL width, not a fixed dp value: the old fixed 190.dp title
            // cap (sized for a narrow folded phone) left the title squeezed
            // into a narrow column crowding the chip on the wide unfolded
            // window, even though most of the row was empty. Title gets up
            // to 58% and the chip up to 38% (plus the 10.dp gap), so the
            // pair can never collide in either posture and the title
            // expands to one line when the window is wide.
            val chapterIdx = findChapterIndex(chapters, position)
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val hasChip = chapterIdx >= 0
                // Captured here: inside the Row lambda the
                // BoxWithConstraintsScope receiver is no longer implicit.
                val titleMax = if (hasChip) maxWidth * 0.58f else maxWidth
                val chipMax = maxWidth * 0.38f
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        now.title,
                        style = MaterialTheme.typography.titleLarge,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = titleMax)
                    )
                    if (hasChip) {
                        Spacer(Modifier.width(10.dp))
                        ChapterChip(
                            chapter = chapters[chapterIdx],
                            onClick = { showChapters = true },
                            modifier = Modifier.widthIn(max = chipMax)
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))

            // Sliders render ABOVE the pill toolbar row, mirroring the
            // audiobook player (its SpeedSlider sits above its SpeedRow):
            // the speed slider and the preamp slider each open in the
            // slot over the row that toggles them. Expanding takes height
            // from the weighted cover pane above, so the controls below
            // never move.
            //
            // Show and hide are one motion on the toolbar's one clock:
            // this slot grows and shrinks toward the row on the
            // same 220 ms tween as the row's swap below, and its
            // content crossfades on that clock too. Before, the speed
            // slider ran AnimatedVisibility's default spring, the preamp
            // panel popped in with no animation at all, and every pill
            // animated by itself.
            AnimatedVisibility(
                visible = toolbarOverlay != null,
                enter = fadeIn(tween(TOOL_ANIMATION_MILLIS)) +
                    expandVertically(tween(TOOL_ANIMATION_MILLIS), expandFrom = Alignment.Bottom),
                exit = shrinkVertically(tween(TOOL_ANIMATION_MILLIS), shrinkTowards = Alignment.Bottom) +
                    fadeOut(tween(TOOL_ANIMATION_MILLIS))
            ) {
                PanelSurface(panelOpen) {
                    Crossfade(
                        targetState = toolbarOverlay,
                        animationSpec = tween(TOOL_ANIMATION_MILLIS),
                        label = "toolbarPanel"
                    ) { overlay ->
                        when (overlay) {
                            PlayerOverlay.Speed -> SpeedSlider(
                                speed = speed,
                                onSpeedChange = onSpeedChange
                            )
                            PlayerOverlay.Preamp -> if (sub != null) {
                                var value by remember(sub.slug, sub.gainDb) {
                                    mutableFloatStateOf(sub.gainDb ?: defaultGain)
                                }
                                Column {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            if (sub.gainDb != null)
                                                "Preamp ${"%.0f".format(sub.gainDb)} dB"
                                            else "Preamp ${"%.0f".format(value)} dB (default)",
                                            style = MaterialTheme.typography.labelLarge
                                        )
                                        Spacer(Modifier.weight(1f))
                                        if (sub.gainDb != null) {
                                            TextButton(onClick = {
                                                app.updateSubscription(sub.copy(gainDb = null, updatedAt = nowIso()))
                                            }) { Text("Use default") }
                                        }
                                    }
                                    Slider(
                                        value = value,
                                        onValueChange = { value = it },
                                        onValueChangeFinished = {
                                            // Preamp itself is pushed by updateSubscription.
                                            // Same path Use default takes, so both write
                                            // shapes land the identical session gain.
                                            app.updateSubscription(sub.copy(gainDb = value, updatedAt = nowIso()))
                                        },
                                        valueRange = -25f..25f
                                    )
                                }
                            }
                            // Closed, or the clip panel: no toolbar slider.
                            null, PlayerOverlay.Clip -> Unit
                        }
                    }
                }
            }

            // AntennaPod's pill row: Shownotes / speed / dB (preamp, the
            // app's per-podcast volume control). Exclusive takeover
            // (toolbarButtonVisible, mirroring the audiobook player's
            // ToolRow): while speed is expanded the pill centers itself
            // flanked by ± chevrons for fine stepping and Shownotes and
            // dB fold away; while preamp is expanded only the dB pill
            // stays. Switching tools goes through dismissing the open
            // overlay first (its own pill, or a void/artwork tap), which
            // restores the full row.
            //
            // One swap between the row's layouts, on the same clock as the
            // slider slot. Until this change each pill had its own
            // AnimatedVisibility with scale-only enter/exit: scale never
            // changes layout, so a folding pill kept its slot until its
            // fade ended and the row then snapped into place, and on
            // hide the returning pills plus the still-fading chevrons
            // made the row wider than the screen for those 220 ms, which
            // squeezed the last pill (dB) into an empty outline.
            AnimatedContent(
                targetState = toolbarOverlay,
                // The outgoing row clears in half the time the incoming
                // one takes to appear (AnimatedContent's own default
                // ratio). The speed pill sits at a different x in the
                // two layouts; with equal fades its two "1.00x" labels
                // linger side by side for most of the swap.
                transitionSpec = {
                    fadeIn(tween(TOOL_ANIMATION_MILLIS)) togetherWith
                        fadeOut(tween(TOOL_ANIMATION_MILLIS / 2))
                },
                contentAlignment = Alignment.Center,
                label = "toolbar"
            ) { overlay ->
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Spacer(Modifier.weight(1f))
                    // The shownotes pill swaps the pane between artwork
                    // and notes; without a pane (compact layout) it has
                    // nothing to swap, so it hides.
                    if (toolbarButtonVisible(ToolbarButton.Shownotes, overlay) &&
                        !controlsOnly
                    ) {
                        OutlinedButton(onClick = {
                            if (episode?.description != null) showNotes = !showNotes
                        }) {
                            Icon(Icons.Filled.Info, contentDescription = null,
                                modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Shownotes")
                        }
                    }
                    if (overlay == PlayerOverlay.Speed) {
                        OutlinedIconButton(onClick = {
                            onSpeedChange((speed - SPEED_STEP).coerceAtLeast(MIN_SPEED))
                        }) {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                                contentDescription = "Decrease speed")
                        }
                    }
                    if (toolbarButtonVisible(ToolbarButton.Speed, overlay)) {
                        OutlinedButton(onClick = { toggleOverlay(PlayerOverlay.Speed) }) {
                            Text("${"%.2f".format(speed)}x")
                        }
                    }
                    if (overlay == PlayerOverlay.Speed) {
                        OutlinedIconButton(onClick = {
                            onSpeedChange((speed + SPEED_STEP).coerceAtMost(MAX_SPEED))
                        }) {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = "Increase speed")
                        }
                    }
                    if (toolbarButtonVisible(ToolbarButton.Preamp, overlay)) {
                        OutlinedButton(onClick = { toggleOverlay(PlayerOverlay.Preamp) }) {
                            Text("dB")
                        }
                    }
                    Spacer(Modifier.weight(1f))
                }
            }
            Spacer(Modifier.height(8.dp))

            // Seek
            var scrub by remember(now?.guid) { mutableFloatStateOf(Float.MIN_VALUE) }
            val shown = if (scrub > Float.MIN_VALUE) (scrub * duration).toLong() else position
            Slider(
                value = if (duration > 0) shown.toFloat() / duration else 0f,
                onValueChange = { scrub = it },
                onValueChangeFinished = {
                    if (duration > 0 && scrub > Float.MIN_VALUE) {
                        app.player.seekTo((scrub * duration).toLong())
                    }
                    scrub = Float.MIN_VALUE
                },
                valueRange = 0f..1f,
                colors = SliderDefaults.colors(
                    activeTrackColor = MaterialTheme.colorScheme.primary,
                    inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    thumbColor = MaterialTheme.colorScheme.primary
                ),
                modifier = Modifier.fillMaxWidth()
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(formatMs(shown), style = MaterialTheme.typography.labelMedium)
                Text(if (duration > 0) formatMs(duration) else "--:--",
                    style = MaterialTheme.typography.labelMedium)
            }

            Spacer(Modifier.height(20.dp))

            // Rewind / play / forward centered on screen, play exactly
            // mid-screen; next episode pins to the right edge. Speed
            // lives in the pill row above, where its slider opens.
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                // Skip buttons are 72.8.dp (the old doubled 104.dp less
                // 30 percent; icons scale in proportion), the gaps beside
                // play/pause are 8.dp and the chapter gaps 6.dp. The row
                // is sized against the width left after reserving the
                // pinned next-episode button on both sides (the left
                // reserve is what keeps play exactly mid-screen), so the
                // row can never slide under that button: at full size it
                // is 237.6.dp wide without chapters, 353.6.dp with.
                // Where the full row does not fit the reserved width (a
                // folded phone, the unfolded controls column), it
                // tightens instead: chapter buttons 40.dp (24.dp icons),
                // play/pause 68.dp, the pinned button 44.dp, and the
                // skip buttons take the width that remains; on the
                // narrowest screens the chapter buttons shrink once
                // more, to 32.dp (20.dp icons, 4.dp gaps). Every control
                // stays fully visible and nothing overlaps. Scenario 87
                // asserts this geometry.
                val hasChapters = chapters.isNotEmpty()
                val playGap = 8.dp
                var nextButton = 52.dp
                var nextIcon = 32.dp
                var playButton = 76.dp
                var playIcon = 44.dp
                var chapterButton = 52.dp
                var chapterIcon = 30.dp
                var chapterGap = 6.dp
                fun rowFixed() = playButton + playGap * 2 +
                    (if (hasChapters) chapterButton * 2 + chapterGap * 2 else 0.dp)
                var skipButton = 72.8.dp
                if (rowFixed() + skipButton * 2 > maxWidth - nextButton * 2) {
                    nextButton = 44.dp
                    nextIcon = 28.dp
                    playButton = 68.dp
                    playIcon = 40.dp
                    chapterButton = 40.dp
                    chapterIcon = 24.dp
                    skipButton = ((maxWidth - nextButton * 2 - rowFixed()) / 2)
                        .coerceIn(40.dp, 72.8.dp)
                    if (hasChapters && skipButton == 40.dp) {
                        chapterButton = 32.dp
                        chapterIcon = 20.dp
                        chapterGap = 4.dp
                        skipButton = ((maxWidth - nextButton * 2 - rowFixed()) / 2)
                            .coerceIn(32.dp, 72.8.dp)
                    }
                }
                val skipIcon = (skipButton.value * 64f / 104f).dp
                Row(
                    modifier = Modifier.align(Alignment.Center),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Chapter skips, only when the episode has chapters.
                    // Back: restart the chapter, or the previous one when
                    // already near its start (chapterBackTarget).
                    // Gaps: playGap next to play/pause, chapterGap next
                    // to the chapter buttons, symmetric so play stays
                    // exactly mid-screen.
                    if (chapters.isNotEmpty()) {
                        ControlsButton(onClick = {
                            chapterBackTarget(chapters, position)?.let { app.player.seekTo(it) }
                        }, buttonSize = chapterButton) {
                            Icon(Icons.Filled.KeyboardDoubleArrowLeft,
                                contentDescription = "Previous chapter",
                                modifier = Modifier.size(chapterIcon))
                        }
                        Spacer(Modifier.width(chapterGap))
                    }
                    ControlsButton(onClick = { app.player.skip(-30) },
                        buttonSize = skipButton) {
                        Icon(Icons.Filled.Replay30, contentDescription = "Back 30s",
                            modifier = Modifier.size(skipIcon))
                    }
                    Spacer(Modifier.width(playGap))
                    FilledIconButton(
                        onClick = { app.player.togglePlayPause("player_button") },
                        modifier = Modifier.size(playButton),
                        shape = CircleShape,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        )
                    ) {
                        Icon(
                            if (now.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = if (now.isPlaying) "Pause" else "Play",
                            modifier = Modifier.size(playIcon)
                        )
                    }
                    Spacer(Modifier.width(playGap))
                    ControlsButton(onClick = { app.player.skip(30) },
                        buttonSize = skipButton) {
                        Icon(Icons.Filled.Forward30, contentDescription = "Forward 30s",
                            modifier = Modifier.size(skipIcon))
                    }
                    if (chapters.isNotEmpty()) {
                        Spacer(Modifier.width(chapterGap))
                        ControlsButton(onClick = {
                            chapterForwardTarget(chapters, position)?.let { app.player.seekTo(it) }
                        }, buttonSize = chapterButton) {
                            Icon(Icons.Filled.KeyboardDoubleArrowRight,
                                contentDescription = "Next chapter",
                                modifier = Modifier.size(chapterIcon))
                        }
                    }
                }
                ControlsButton(
                    onClick = { app.player.skipToNext() },
                    modifier = Modifier.align(Alignment.CenterEnd),
                    buttonSize = nextButton
                ) {
                    Icon(Icons.Filled.SkipNext, contentDescription = "Next episode",
                        modifier = Modifier.size(nextIcon))
                }
            }
            Spacer(Modifier.height(12.dp))

            // Skip silence, the app's one extra playback toggle.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text("Skip silence", style = MaterialTheme.typography.labelLarge)
                Switch(
                    checked = skipSilence,
                    onCheckedChange = { app.settings.setSkipSilence(it) }
                )
            }
            Spacer(Modifier.height(8.dp))

            // Clip panel: an in-column card like the audiobook player's
            // clip sheet, taking height from the weighted cover pane so
            // the controls below never move. Playback controls above stay
            // usable — the selection follows the playhead via the
            // session's position subscription.
            if (openOverlay == PlayerOverlay.Clip) {
                clipState?.let { state ->
                    PanelSurface(panelOpen) {
                        ClipSheet(
                            viewState = state,
                            onSetStartFromCurrent = clip::setStartFromCurrentPosition,
                            onSetEndFromCurrent = clip::setEndFromCurrentPosition,
                            onAdjustStart = clip::adjustStart,
                            onAdjustEnd = clip::adjustEnd,
                            onPreview = clip::preview,
                            onStopPreview = clip::stopPreview,
                            onPreviewSpeedSelected = clip::setPreviewSpeed,
                            onSave = { showSaveClip = true },
                            onClose = { setOpenOverlay(null) }
                        )
                    }
                }
            }
                    }   // now != null
                }

                // The header row sits IN FLOW above the pane/controls layout
                // (this Column), never as a floating sibling in the enclosing
                // Box: floated, it reserved no space, so the show-notes text
                // started at the pane top and ran underneath the chevron and
                // the clip / history icons (Connor's 2026-11-11 screenshot).
                Column(Modifier.fillMaxSize().voidTapDismiss(panelOpen, onDismissPanel)) {
                // AntennaPod collapses the player with a downward chevron;
                // the collapse slides the pane down like the swipe gesture.
                // Top right: clip scissors, then the previous-positions clock
                // at the absolute edge (Connor, 2026-11-09).
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = collapse) {
                        Icon(Icons.Filled.KeyboardArrowDown,
                            contentDescription = "Collapse", modifier = Modifier.size(32.dp))
                    }
                    Spacer(Modifier.weight(1f))
                    // Clip button; hidden while the clip panel is open
                    // (the panel's \u00d7 closes it).
                    if (now != null && openOverlay != PlayerOverlay.Clip) {
                        IconButton(onClick = { setOpenOverlay(PlayerOverlay.Clip) }) {
                            Icon(Icons.Filled.ContentCut,
                                contentDescription = "Clip")
                        }
                    }
                    // Mark-played (v204): a tap opens a confirm dialog —
                    // Yes marks the loaded episode played and advances to
                    // the queue head (PlayerConnection.markPlayedAndAdvance,
                    // the same finish path as natural end and skip-last);
                    // No dismisses with no change. The v202/v203 hold-and-
                    // ring gesture is gone.
                    if (now != null) {
                        IconButton(onClick = { showMarkPlayedDialog = true }) {
                            Icon(
                                Icons.Filled.Check,
                                contentDescription = "Mark played"
                            )
                        }
                    }
                    // Previous-positions list (the audiobook player's seek
                    // history): history icon opens a dropdown of positions
                    // snapshotted before each seek; tapping one jumps back so
                    // an accidental skip can be undone. Empty episodes show a
                    // placeholder row, same as the audiobook menu.
                    if (now != null) {
                        Box {
                            IconButton(onClick = {
                                seekHistory = app.player.seekHistoryEntries()
                            }) {
                                Icon(
                                    Icons.Filled.History,
                                    contentDescription = "Previous positions"
                                )
                            }
                            DropdownMenu(
                                expanded = seekHistory != null,
                                onDismissRequest = { seekHistory = null }
                            ) {
                                val items = seekHistory.orEmpty()
                                if (items.isEmpty()) {
                                    Text(
                                        modifier = Modifier.padding(16.dp),
                                        text = "No previous positions"
                                    )
                                } else {
                                    items.forEach { entry ->
                                        DropdownMenuItem(
                                            // A position the player reached via
                                            // a remote adopt/jump carries its
                                            // source (the writing device) as a
                                            // second line; local snapshots are
                                            // just the time.
                                            text = {
                                                Column {
                                                    Text(formatMs(entry.positionMs))
                                                    if (entry.source != null) {
                                                        Text(
                                                            "from ${entry.source}",
                                                            style = MaterialTheme.typography.bodySmall
                                                        )
                                                    }
                                                }
                                            },
                                            onClick = {
                                                seekHistory = null
                                                app.player.jumpToHistoryEntry(entry)
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (controlsOnly) {
                    // Compact pane (split screen): no artwork; the
                    // controls span the full pane width. The fill=false
                    // weight spacers center the block in whatever slack
                    // the pane leaves and collapse to zero when the
                    // content outgrows it (an expanded speed/preamp/clip
                    // panel), so the column then scrolls from the top
                    // instead of clipping a centered block's upper half.
                    Column(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Spacer(Modifier.weight(1f, fill = false))
                        if (now == null) {
                            Text(
                                "Nothing playing",
                                style = MaterialTheme.typography.headlineSmall,
                                textAlign = TextAlign.Center
                            )
                        } else {
                            controls()
                        }
                        Spacer(Modifier.weight(1f, fill = false))
                    }
                } else if (sideBySide) {
                    Row(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp)) {
                        CoverPane(
                            Modifier
                                .weight(0.45f)
                                .fillMaxHeight()
                                .padding(vertical = 8.dp),
                            content = paneContent
                        )
                        Column(
                            Modifier
                                .weight(0.55f)
                                .fillMaxHeight()
                                .verticalScroll(rememberScrollState())
                                .padding(start = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            controls()
                        }
                    }
                } else {
                    Column(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        CoverPane(
                            Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .padding(vertical = 8.dp),
                            content = paneContent
                        )
                        controls()
                    }
                }
                }           // header + layout Column
                }           // player pane

            // Up Next queue sheet. Always composed and parked one screen
            // height below via graphicsLayer: the first swipe-up gesture
            // never pays a mid-motion composition cost (the audiobook
            // player's swipe-down rewrite lesson), and the layer block
            // writes translation per frame without recomposing anything.
            val sheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
            Box(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        translationY = sheetY.value * screenH
                        shadowElevation = 12.dp.toPx()
                        shape = sheetShape
                        // this. — PlayerScreen's local ClipSession `clip`
                        // shadows the GraphicsLayerScope property otherwise.
                        this.clip = true
                    }
                    .nestedScroll(sheetScroll)
                    .background(MaterialTheme.colorScheme.background, sheetShape)
                    .then(if (sheetOnScreen) Modifier else Modifier.semantics { invisibleToUser() })
            ) {
                Column(Modifier.fillMaxSize()) {
                    // Sheet drag handle; drags here (or anywhere off the
                    // list) fall through to the Scaffold's detector.
                    Box(
                        Modifier
                            .padding(top = 10.dp)
                            .size(width = 36.dp, height = 4.dp)
                            .background(
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                                CircleShape
                            )
                            .align(Alignment.CenterHorizontally)
                    )
                    // A queue row that claims its touch for a horizontal
                    // swipe mid-arbitration puts the sheet back where that
                    // drag started: open, like any sheet drag released
                    // short of the commit distance.
                    QueuePage(onRowSwipeClaimed = openSheet)
                }
            }
        }                   // padded content box
    }                   // Scaffold content lambda

    // Chapter picker sheet (design 1: bottom sheet list). Only reachable
    // through the chapter chip, so only episodes with chapters open it.
    if (showChapters && chapters.isNotEmpty() && now != null) {
        ChapterSheet(
            chapters = chapters,
            positionMs = position,
            durationMs = now.durationMs,
            onDismiss = { showChapters = false },
            onJump = {
                app.player.seekTo(it)
                showChapters = false
            }
        )
    }

    // Mark-played confirm (v204): tap on the header check opens this; Yes
    // marks the loaded episode played and advances to the queue head (the
    // same finish path as natural end and skip-last), No/dismiss changes
    // nothing. App-standard M3 AlertDialog (SaveClipDialog/AddFeedDialog
    // pattern).
    if (showMarkPlayedDialog && now != null) {
        AlertDialog(
            onDismissRequest = { showMarkPlayedDialog = false },
            title = { Text("Mark played") },
            text = { Text("Do you want to mark this episode played?") },
            confirmButton = {
                TextButton(onClick = {
                    showMarkPlayedDialog = false
                    app.player.markPlayedAndAdvance()
                }) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { showMarkPlayedDialog = false }) {
                    Text("No") }
            }
        )
    }

    // Save-clip dialog: file name + output folder (last-used preselected).
    if (showSaveClip && now != null) {
        clipState?.let { state ->
            SaveClipDialog(
                defaultFileName = defaultClipFileName(now.title, state.startMs, state.endMs),
                lastFolder = clipFolderUri?.let { runCatching { android.net.Uri.parse(it) }.getOrNull() },
                onSave = { folderUri, fileName ->
                    showSaveClip = false
                    clip.saveClip(folderUri, fileName)
                },
                onPickFolder = { uri ->
                    runCatching {
                        app.contentResolver.takePersistableUriPermission(
                            uri,
                            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        )
                        app.settings.setClipFolderUri(uri.toString())
                    }
                },
                onDismiss = { showSaveClip = false }
            )
        }
    }
}

/**
 * Cover art with the audiobook player's play/pause burst: double-tap toggles
 * playback and a dark circle pops from the center while a pause/play glyph
 * morphs inside it (the shared avd_pause_to_play animated vector).
 */
@OptIn(ExperimentalAnimationGraphicsApi::class)
@Composable
private fun CoverWithPlayPauseBurst(
    coverUrl: String?,
    title: String,
    playing: Boolean,
    onPlayPause: () -> Unit,
    coverPulseKey: Int = 0,
    modifier: Modifier = Modifier
) {
    var burstKey by remember { mutableIntStateOf(0) }
    var burstShowsPause by remember { mutableStateOf(false) }
    val overlayAlpha = remember { Animatable(0f) }
    val overlayScale = remember { Animatable(0.75f) }
    val coverScale = remember { Animatable(1f) }
    val pulseKeyState = rememberUpdatedState(coverPulseKey)

    // Test hook: log the cover scale while a pulse runs so e2e can assert
    // it dips below 1f and returns to 1f (scenario 98-two-finger-tap).
    LaunchedEffect(Unit) {
        snapshotFlow { coverScale.value }.collect { v ->
            if (pulseKeyState.value > 0) {
                android.util.Log.d("CoverPulse", "scale=$v")
            }
        }
    }

    LaunchedEffect(coverPulseKey) {
        if (coverPulseKey == 0) return@LaunchedEffect
        coverScale.snapTo(1f)
        val pressed = coverScale.animateTo(
            targetValue = 0.92f,
            animationSpec = tween(durationMillis = 80, easing = FastOutSlowInEasing)
        )
        if (pressed.endReason != AnimationEndReason.Finished) {
            coverScale.snapTo(1f)
            return@LaunchedEffect
        }
        val released = coverScale.animateTo(
            targetValue = 1f,
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioMediumBouncy,
                stiffness = Spring.StiffnessMedium
            )
        )
        if (released.endReason != AnimationEndReason.Finished) {
            coverScale.snapTo(1f)
        }
    }

    LaunchedEffect(burstKey) {
        if (burstKey == 0) return@LaunchedEffect
        overlayAlpha.snapTo(0.95f)
        overlayScale.snapTo(0.72f)
        coroutineScope {
            val scaleAnim = launch {
                overlayScale.animateTo(
                    targetValue = 1.18f,
                    animationSpec = tween(durationMillis = 450, easing = FastOutSlowInEasing)
                )
            }
            val fadeAnim = launch {
                overlayAlpha.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(
                        durationMillis = 400,
                        delayMillis = 140,
                        easing = FastOutLinearInEasing
                    )
                )
            }
            scaleAnim.join()
            fadeAnim.join()
        }
    }

    Box(
        modifier
            .graphicsLayer {
                scaleX = coverScale.value
                scaleY = coverScale.value
            }
            .pointerInput(playing) {
            detectTapGestures(
                onDoubleTap = {
                    burstShowsPause = playing
                    burstKey += 1
                    onPlayPause()
                }
            )
        }
    ) {
        PodcastArtwork(
            coverUrl = coverUrl,
            title = title,
            contentDescription = "Cover art",
            cornerRadius = 16.dp,
            modifier = Modifier.fillMaxSize()
        )
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .size(88.dp)
                .graphicsLayer {
                    alpha = overlayAlpha.value
                    scaleX = overlayScale.value
                    scaleY = overlayScale.value
                }
                .background(Color(0x99000000), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                modifier = Modifier.size(44.dp),
                painter = rememberAnimatedVectorPainter(
                    animatedImageVector = AnimatedImageVector.animatedVectorResource(
                        id = R.drawable.avd_pause_to_play
                    ),
                    atEnd = !burstShowsPause
                ),
                contentDescription = null,
                tint = Color.White
            )
        }
    }
}

/** The circled current-chapter name shown right of the episode title.
 *  Same text size as the episode title (titleLarge). */
@Composable
private fun ChapterChip(chapter: Chapter, onClick: () -> Unit, modifier: Modifier = Modifier) {
    OutlinedButton(
        onClick = onClick,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 5.dp),
        modifier = modifier.heightIn(min = 40.dp)
    ) {
        Text(
            chapter.title,
            style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp),
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Chapters bottom sheet: numbered list with start times, the playing chapter
 * highlighted with elapsed time and an in-chapter progress bar; tap a row to
 * jump. Design 1 from the June 2026 mockup round.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChapterSheet(
    chapters: List<Chapter>,
    positionMs: Long,
    durationMs: Long,
    onDismiss: () -> Unit,
    onJump: (Long) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val idx = findChapterIndex(chapters, positionMs)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        DialogBarContrast(isSystemInDarkTheme())
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Chapters", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.weight(1f))
            if (idx >= 0) {
                Text(
                    "Chapter ${idx + 1} of ${chapters.size} · tap to jump",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        HorizontalDivider()
        LazyColumn(Modifier.fillMaxWidth()) {
            itemsIndexed(chapters) { i, ch ->
                val active = i == idx
                Column(
                    Modifier
                        .fillMaxWidth()
                        .then(
                            if (active) Modifier.background(MaterialTheme.colorScheme.secondaryContainer)
                            else Modifier
                        )
                        .clickable { onJump(ch.startMs) }
                        .padding(horizontal = 24.dp, vertical = 12.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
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
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            formatMs(ch.startMs),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (active) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (active) {
                        val end = ch.endMs ?: durationMs
                        val elapsed = (positionMs - ch.startMs).coerceIn(0L, (end - ch.startMs).coerceAtLeast(0L))
                        Text(
                            "${formatMs(elapsed)} elapsed",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 28.dp, top = 2.dp)
                        )
                        LinearProgressIndicator(
                            progress = {
                                if (end > ch.startMs) elapsed.toFloat() / (end - ch.startMs) else 0f
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 28.dp, top = 6.dp)
                        )
                    }
                }
                if (i < chapters.lastIndex) HorizontalDivider()
            }
        }
    }
}

/** Small icon-style button used for the secondary controls. */
@Composable
private fun ControlsButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    buttonSize: Dp = 52.dp,
    content: @Composable () -> Unit
) {
    IconButton(onClick = onClick, modifier = modifier.size(buttonSize), content = content)
}

/**
 * The weighted cover pane. Centers the art square and CLIPS: a pane starved
 * toward zero height (clip sheet open, short-wide windows) would otherwise
 * let aspectRatio measure the square from the pane width and paint it far
 * past the slot, over the chevron row and under the text. Below
 * [ART_PANE_MIN] the art hides entirely, like the audiobook player's sliver
 * handling. See $home_repo/apps/android/learnings/clip-sheet-squeezes-cover-pane.md.
 */
@Composable
private fun CoverPane(
    modifier: Modifier,
    content: @Composable () -> Unit
) {
    BoxWithConstraints(
        modifier.clipToBounds(),
        contentAlignment = Alignment.Center
    ) {
        if (maxHeight >= ART_PANE_MIN) {
            content()
        }
    }
}

/**
 * Shared void-tap dismiss for every in-place player panel (speed, preamp,
 * clip), ported from the audiobook player's BookPlayContent. Applied only
 * to the background/artwork layer and to void space: controls are children
 * composed on top of it and consume their own taps first, so play/pause,
 * skip, seek and every other control keep their normal action and never
 * dismiss, slider drags are consumed by the slider, and the dismiss tap
 * itself has no other effect. When no panel is open this is a no-op
 * modifier and taps keep their previous behavior.
 */
@Composable
private fun Modifier.voidTapDismiss(enabled: Boolean, onDismiss: () -> Unit): Modifier =
    if (enabled) {
        clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = onDismiss,
        )
    } else {
        this
    }

/** Consumes taps that land on an open panel's own surface without dismissing it. */
@Composable
private fun PanelSurface(panelOpen: Boolean, content: @Composable () -> Unit) {
    Box(Modifier.voidTapDismiss(panelOpen) {}) {
        content()
    }
}

private fun speedNow(app: App): Float =
    app.player.controller.value?.playbackParameters?.speed
        ?: app.settings.playbackSpeed.value

/**
 * Variable playback speed slider, ported from the audiobook player's
 * SpeedSlider: local value while dragging so the thumb tracks the finger,
 * applied speed otherwise. It does not animate itself: its show/hide is the
 * toolbar slider slot's AnimatedVisibility in PlayerScreen.
 */
@Composable
private fun SpeedSlider(
    speed: Float,
    onSpeedChange: (Float) -> Unit
) {
    var localValue by remember { mutableFloatStateOf(speed) }
    val interactionSource = remember { MutableInteractionSource() }
    val dragging by interactionSource.collectIsDraggedAsState()
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
    ) {
        Slider(
            modifier = Modifier.fillMaxWidth(),
            interactionSource = interactionSource,
            steps = ((MAX_SPEED - MIN_SPEED) / SPEED_STEP).toInt() - 1,
            valueRange = MIN_SPEED..MAX_SPEED,
            value = if (dragging) localValue else speed.coerceIn(MIN_SPEED, MAX_SPEED),
            onValueChange = {
                localValue = it
                onSpeedChange(it)
            }
        )
    }
}

/** Show notes: RSS bodies are HTML, so flatten the markup but keep <a href>
 *  links highlighted and tappable (LinkAnnotation.Url opens the browser) and
 *  media timestamps tappable (seeks via [onTimestamp]), like AntennaPod's
 *  shownotes view. */
@Composable
private fun ShowNotesText(description: String?, onTimestamp: ((Long) -> Unit)? = null) {
    if (description.isNullOrBlank()) {
        Text(
            "No show notes for this episode.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        return
    }
    val linkColor = MaterialTheme.colorScheme.primary
    val text = remember(description, linkColor, onTimestamp) {
        ShowNotes.annotated(description, linkColor, onTimestamp)
    }
    Text(text, style = MaterialTheme.typography.bodyMedium)
}
