package com.connor.podcasts.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.ViewList
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.connor.podcasts.App
import com.connor.podcasts.data.HomeItem
import com.connor.podcasts.data.PodcastFolder
import com.connor.podcasts.data.Subscription
import com.connor.podcasts.data.listViewItems
import com.connor.podcasts.data.orderedFolderSlugs
import com.connor.podcasts.data.orderedHomeItems
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private data class ExpandState(val folder: PodcastFolder, val source: Rect, val members: List<Subscription>)

/** Tile grid columns for a window width: 3 folded (phone width), 6 unfolded. Shared by DragGrid and ExpandOverlay so the expand animation targets the real grid. */
internal fun gridColumnsForWidth(widthDp: Float): Int = if (widthDp >= 600f) 6 else 3

/** Cell width of the tile grid: window width minus its 12dp horizontal padding on both sides and the 12dp gaps between columns. */
internal fun gridCellWidthPx(containerWidthPx: Float, columns: Int, paddingPx: Float, spacingPx: Float): Float = (containerWidthPx - 2 * paddingPx - (columns - 1) * spacingPx) / columns

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(onOpenPodcast: (String) -> Unit, onOpenSettings: () -> Unit, onOpenPlayer: () -> Unit, onOpenQueue: () -> Unit, onOpenNew: () -> Unit, onOpenArchive: () -> Unit) {
    val app = App.get()
    val subs by app.subs.subs.collectAsState()
    val rowInfo by app.homeRows.rows.collectAsState()
    val downloads by app.downloads.records.collectAsState()
    val gridView by app.settings.gridView.collectAsState()
    val gridShowTitles by app.settings.gridShowTitles.collectAsState()
    val fstate by app.folders.state.collectAsState()
    val refreshing = remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var showAdd by remember { mutableStateOf(false) }
    var showViewMenu by remember { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var showNewFolder by remember { mutableStateOf(false) }
    // rememberSaveable: fold/unfold recreates the activity (no configChanges in the manifest), and the open folder must survive it.
    var openFolderId by rememberSaveable { mutableStateOf<String?>(null) }
    var menuSlug by remember { mutableStateOf<String?>(null) }
    var expand by remember { mutableStateOf<ExpandState?>(null) }
    val live = subs.filter { !it.deleted && !it.archived }
    val liveSlugs = live.map { it.slug }
    val bySlug = live.associateBy { it.slug }
    val homeItems = orderedHomeItems(liveSlugs, fstate.folders, fstate.assignments, fstate.homeOrder)
    val membersOf: (String) -> List<Subscription> = { fid -> orderedFolderSlugs(fid, liveSlugs, fstate.assignments, fstate.folderOrders[fid] ?: emptyList()).mapNotNull { bySlug[it] } }
    val openFolder = fstate.folders.firstOrNull { it.id == openFolderId }
    BackHandler(enabled = openFolder != null) { openFolderId = null }
    if (openFolder != null) {
        FolderScreen(folder = openFolder, members = membersOf(openFolder.id), rowInfo = rowInfo, showTitle = gridShowTitles, onBack = { openFolderId = null }, onOpenPodcast = onOpenPodcast, onOpenPlayer = onOpenPlayer, onOpenQueue = onOpenQueue, onCommitOrder = { slugs -> app.folders.setFolderOrder(openFolder.id, slugs) }, onMenu = { menuSlug = it })
    } else {
    Box(Modifier.fillMaxSize()) {
    Scaffold(containerColor = MaterialTheme.colorScheme.background, topBar = {
        TopAppBar(title = { Text("Podcasts") }, actions = {
            IconButton(onClick = onOpenNew) { Icon(Icons.Filled.Inbox, contentDescription = "New episodes") }
            IconButton(onClick = { showViewMenu = true }) { Icon(if (gridView) Icons.Filled.Apps else Icons.Filled.ViewList, contentDescription = "Change view") }
            DropdownMenu(expanded = showViewMenu, onDismissRequest = { showViewMenu = false }) {
                DropdownMenuItem(text = { Text("List view") }, trailingIcon = { if (!gridView) Icon(Icons.Filled.Check, null) }, onClick = { app.settings.setGridView(false); showViewMenu = false })
                DropdownMenuItem(text = { Text("Grid view") }, trailingIcon = { if (gridView) Icon(Icons.Filled.Check, null) }, onClick = { app.settings.setGridView(true); showViewMenu = false })
                DropdownMenuItem(text = { Text("Show titles") }, enabled = gridView, trailingIcon = { if (gridView && gridShowTitles) Icon(Icons.Filled.Check, null) }, onClick = { app.settings.setGridShowTitles(!gridShowTitles) })
            }
            Box {
                IconButton(onClick = { showOverflowMenu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "More options") }
                DropdownMenu(expanded = showOverflowMenu, onDismissRequest = { showOverflowMenu = false }) {
                    DropdownMenuItem(text = { Text("Add podcast") }, onClick = { showOverflowMenu = false; showAdd = true })
                    DropdownMenuItem(text = { Text("New Folder") }, onClick = { showOverflowMenu = false; showNewFolder = true })
                    DropdownMenuItem(text = { Text("Settings") }, onClick = { showOverflowMenu = false; onOpenSettings() })
                    DropdownMenuItem(text = { Text("Archived podcasts") }, trailingIcon = { Icon(Icons.AutoMirrored.Filled.ArrowForward, null) }, onClick = { showOverflowMenu = false; onOpenArchive() })
                }
            }
        })
    }, bottomBar = { NowPlayingBar(onOpenPlayer, onOpenQueue) }) { padding ->
        PullToRefreshBox(isRefreshing = refreshing.value, onRefresh = { scope.launch { refreshing.value = true; app.refreshAll(); app.sync.pull(); refreshing.value = false } }, modifier = Modifier.fillMaxSize().padding(padding)) {
            if (live.isEmpty() && fstate.folders.isEmpty()) {
                Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("No subscriptions yet", style = MaterialTheme.typography.titleMedium)
                    Text("Open the ⋮ menu to add an RSS feed or a video channel", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else if (gridView) {
                DragGrid(items = homeItems, bySlug = bySlug, rowInfo = rowInfo, membersOf = membersOf, showTitle = gridShowTitles, onClickPodcast = onOpenPodcast, onClickFolder = { f, r -> expand = ExpandState(f, r, membersOf(f.id)) }, onCommitOrder = { keys -> app.folders.setHomeOrder(keys) }, onFile = { slug, fid -> app.folders.setAssignment(slug, fid) }, onMenu = { menuSlug = it })
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(listViewItems(liveSlugs, fstate.folders, fstate.assignments, fstate.homeOrder), key = { it.key }) { item ->
                        when (item) {
                            is HomeItem.FolderItem -> {
                                val members = membersOf(item.folder.id)
                                FolderRow(folder = item.folder, members = members, rowInfo = rowInfo) { openFolderId = item.folder.id }
                            }
                            is HomeItem.PodcastItem -> {
                                val sub = bySlug[item.slug] ?: return@items
                                val info = rowInfo[sub.slug]
                                SubscriptionRow(sub = sub, coverUrl = info?.coverUrl, episodeCount = info?.episodeCount, unplayed = info?.unplayed ?: 0, hasActiveDownload = downloads.values.any { it.slug == sub.slug && (it.state == com.connor.podcasts.data.DownloadState.QUEUED || it.state == com.connor.podcasts.data.DownloadState.RUNNING) }) { onOpenPodcast(sub.slug) }
                            }
                        }
                    }
                }
            }
        }
    }
    expand?.let { ex ->
        ExpandOverlay(state = ex, rowInfo = rowInfo, onDone = { openFolderId = ex.folder.id; expand = null })
    }
    } // Box
    } // else home
    if (showAdd) AddFeedDialog(onDismiss = { showAdd = false }, onAdded = { showAdd = false; onOpenPodcast(it) })
    if (showNewFolder) NewFolderDialog(onDismiss = { showNewFolder = false }, onCreate = { name -> app.folders.createFolder(name); showNewFolder = false })
    menuSlug?.let { slug ->
        val sub = bySlug[slug]
        if (sub != null) PodcastMenuDialog(sub = sub, folders = fstate.folders, assigned = fstate.assignments[slug], onMoveTo = { fid -> app.folders.setAssignment(slug, fid); menuSlug = null }, onRemove = { app.folders.setAssignment(slug, null); menuSlug = null }, onEarlier = { moveAdjacent(slug, -1, liveSlugs, fstate, app); menuSlug = null }, onLater = { moveAdjacent(slug, 1, liveSlugs, fstate, app); menuSlug = null }, onDismiss = { menuSlug = null })
        else menuSlug = null
    }
}

private fun moveAdjacent(slug: String, dir: Int, liveSlugs: List<String>, fstate: com.connor.podcasts.data.FolderStore.State, app: App) {
    val fid = fstate.assignments[slug]
    if (fid != null) {
        val order = orderedFolderSlugs(fid, liveSlugs, fstate.assignments, fstate.folderOrders[fid] ?: emptyList()).toMutableList()
        val i = order.indexOf(slug); val j = i + dir; if (i >= 0 && j in order.indices) { order.swap(i, j); app.folders.setFolderOrder(fid, order) }
    } else {
        val items = orderedHomeItems(liveSlugs, fstate.folders, fstate.assignments, fstate.homeOrder).toMutableList()
        val i = items.indexOfFirst { it.key == "p:$slug" }; val j = i + dir; if (i >= 0 && j in items.indices) { items.swap(i, j); app.folders.setHomeOrder(items.map { it.key }) }
    }
}
private fun <T> MutableList<T>.swap(a: Int, b: Int) { val t = this[a]; this[a] = this[b]; this[b] = t }

@Composable
private fun NewFolderDialog(onDismiss: () -> Unit, onCreate: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("New Folder") }, text = { OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Folder name") }, singleLine = true, modifier = Modifier.fillMaxWidth()) }, confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = { onCreate(name) }) { Text("Create") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

@Composable
private fun PodcastMenuDialog(sub: Subscription, folders: List<PodcastFolder>, assigned: String?, onMoveTo: (String) -> Unit, onRemove: () -> Unit, onEarlier: () -> Unit, onLater: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(sub.title) }, text = {
        Column {
            for (f in folders) if (f.id != assigned) TextButton(onClick = { onMoveTo(f.id) }) { Text("Move to folder: ${f.name}") }
            if (assigned != null) TextButton(onClick = onRemove) { Text("Remove from folder") }
            TextButton(onClick = onEarlier) { Text("Move earlier") }
            TextButton(onClick = onLater) { Text("Move later") }
        }
    }, confirmButton = {}, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

@Composable
private fun Collage(members: List<Subscription>, rowInfo: Map<String, com.connor.podcasts.data.HomeRowInfo>, modifier: Modifier) {
    Box(modifier.clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.fillMaxSize()) {
            for (r in 0..1) Row(Modifier.weight(1f).fillMaxWidth()) {
                for (c in 0..1) {
                    val m = members.getOrNull(r * 2 + c)
                    if (m == null) Box(Modifier.weight(1f).fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant))
                    else PodcastArtwork(coverUrl = rowInfo[m.slug]?.coverUrl, title = m.title, contentDescription = m.title, cornerRadius = 0.dp, modifier = Modifier.weight(1f).fillMaxSize())
                }
            }
        }
    }
}

@Composable
private fun FolderRow(folder: PodcastFolder, members: List<Subscription>, rowInfo: Map<String, com.connor.podcasts.data.HomeRowInfo>, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Collage(members, rowInfo, Modifier.size(56.dp))
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(folder.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${members.size} podcasts", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FolderScreen(folder: PodcastFolder, members: List<Subscription>, rowInfo: Map<String, com.connor.podcasts.data.HomeRowInfo>, showTitle: Boolean, onBack: () -> Unit, onOpenPodcast: (String) -> Unit, onOpenPlayer: () -> Unit, onOpenQueue: () -> Unit, onCommitOrder: (List<String>) -> Unit, onMenu: (String) -> Unit) {
    Scaffold(containerColor = MaterialTheme.colorScheme.background, topBar = { TopAppBar(title = { Text(folder.name) }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } }) }, bottomBar = { NowPlayingBar(onOpenPlayer, onOpenQueue) }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            if (members.isEmpty()) {
                Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) { Text("No podcasts yet", style = MaterialTheme.typography.titleMedium) }
            } else {
                DragGrid(items = members.map { HomeItem.PodcastItem(it.slug) }, bySlug = members.associateBy { it.slug }, rowInfo = rowInfo, membersOf = { emptyList() }, showTitle = showTitle, onClickPodcast = onOpenPodcast, onClickFolder = { _, _ -> }, onCommitOrder = { keys -> onCommitOrder(keys.map { it.removePrefix("p:") }) }, onFile = { _, _ -> }, onMenu = onMenu)
            }
        }
    }
}

/** Grid with hold-activated drag reorder. Press-and-move scrolls (the lazy grid consumes it before the long-press detector fires); hold in place ~platform long-press activates drag with a haptic tick and a lifted tile; hold+release in place opens the context menu via onMenu. */
@Composable
private fun DragGrid(items: List<HomeItem>, bySlug: Map<String, Subscription>, rowInfo: Map<String, com.connor.podcasts.data.HomeRowInfo>, membersOf: (String) -> List<Subscription>, showTitle: Boolean, onClickPodcast: (String) -> Unit, onClickFolder: (PodcastFolder, Rect) -> Unit, onCommitOrder: (List<String>) -> Unit, onFile: (String, String) -> Unit, onMenu: (String) -> Unit) {
    var display by remember { mutableStateOf(items) }
    var dragKey by remember { mutableStateOf<String?>(null) }
    var dragOff by remember { mutableStateOf(Offset.Zero) }
    var dragMoved by remember { mutableStateOf(false) }
    var fileTarget by remember { mutableStateOf<String?>(null) }
    val bounds = remember { mutableMapOf<String, Rect>() }
    val haptics = LocalHapticFeedback.current
    val gridState = rememberLazyGridState()
    LaunchedEffect(items) { if (dragKey == null) display = items }
    BoxWithConstraints(Modifier.fillMaxSize()) {
    val columns = gridColumnsForWidth(maxWidth.value)
    LazyVerticalGrid(columns = GridCells.Fixed(columns), state = gridState, horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp)) {
        gridItems(display, key = { it.key }) { item ->
            val isDrag = dragKey == item.key
            val isTarget = fileTarget == item.key
            Column(Modifier.fillMaxWidth()
                .onGloballyPositioned { bounds[item.key] = it.boundsInWindow() }
                .then(if (isTarget) Modifier.background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(10.dp)) else Modifier)
                .graphicsLayer { if (isDrag) { translationX = dragOff.x; translationY = dragOff.y; scaleX = 1.06f; scaleY = 1.06f; shadowElevation = 16f } }
                .zIndex(if (isDrag) 1f else 0f)
                .clickable { if (dragKey == null) when (item) { is HomeItem.PodcastItem -> onClickPodcast(item.slug); is HomeItem.FolderItem -> onClickFolder(item.folder, bounds[item.key] ?: Rect.Zero) } }
                .pointerInput(item.key) {
                    detectDragGesturesAfterLongPress(
                        onDragStart = { dragKey = item.key; dragOff = Offset.Zero; dragMoved = false; fileTarget = null; haptics.performHapticFeedback(HapticFeedbackType.LongPress) },
                        onDrag = { change, amount -> change.consume(); dragOff += amount; if (dragOff.getDistance() > 24f) dragMoved = true
                            val rect = bounds[item.key] ?: return@detectDragGesturesAfterLongPress
                            val center = rect.center + dragOff
                            val target = bounds.entries.firstOrNull { it.key != item.key && it.value.contains(center) }?.key
                            if (target == null) { fileTarget = null } else {
                                val dragItem = display.firstOrNull { it.key == item.key }; val targetItem = display.firstOrNull { it.key == target }
                                if (dragItem is HomeItem.PodcastItem && targetItem is HomeItem.FolderItem) { fileTarget = target } else {
                                    fileTarget = null
                                    val from = display.indexOfFirst { it.key == item.key }; val to = display.indexOfFirst { it.key == target }
                                    if (from >= 0 && to >= 0 && from != to) { val tc = bounds[target]!!.center; val dc = rect.center; val next = display.toMutableList(); val moved = next.removeAt(from); next.add(to, moved); display = next; dragOff -= (tc - dc); dragMoved = true }
                                }
                            }
                        },
                        onDragEnd = { val ft = fileTarget; val wasDrag = dragKey; val moved = dragMoved
                            if (ft != null && item is HomeItem.PodcastItem) { val fid = display.firstOrNull { it.key == ft }?.let { (it as? HomeItem.FolderItem)?.folder?.id }; if (fid != null) onFile(item.slug, fid) }
                            else if (!moved) { if (item is HomeItem.PodcastItem) onMenu(item.slug) }
                            else onCommitOrder(display.map { it.key })
                            dragKey = null; dragOff = Offset.Zero; fileTarget = null; dragMoved = false; wasDrag.let {} },
                        onDragCancel = { dragKey = null; dragOff = Offset.Zero; fileTarget = null; dragMoved = false }
                    )
                }) {
                when (item) {
                    is HomeItem.PodcastItem -> { val sub = bySlug[item.slug]; if (sub != null) GridTileArt(sub = sub, coverUrl = rowInfo[sub.slug]?.coverUrl, unplayed = rowInfo[sub.slug]?.unplayed ?: 0) }
                    is HomeItem.FolderItem -> { val members = membersOf(item.folder.id); Box { Collage(members, rowInfo, Modifier.fillMaxWidth().aspectRatio(1f)); val unplayed = members.sumOf { rowInfo[it.slug]?.unplayed ?: 0 }; if (unplayed > 0) UnplayedBadge(unplayed, Modifier.align(Alignment.TopEnd).padding(6.dp)) } }
                }
                if (showTitle) Text(when (item) { is HomeItem.PodcastItem -> bySlug[item.slug]?.title ?: ""; is HomeItem.FolderItem -> item.folder.name }, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
    }
}

@Composable
private fun UnplayedBadge(unplayed: Int, modifier: Modifier) {
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary, modifier = modifier) { Text(unplayed.toString(), style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)) }
}

@Composable
private fun GridTileArt(sub: Subscription, coverUrl: String?, unplayed: Int) {
    Box { PodcastArtwork(coverUrl = coverUrl, title = sub.title, contentDescription = sub.title, cornerRadius = 10.dp, modifier = Modifier.fillMaxWidth().aspectRatio(1f)); if (unplayed > 0) UnplayedBadge(unplayed, Modifier.align(Alignment.TopEnd).padding(6.dp)) }
}

@Composable
private fun SubscriptionRow(sub: Subscription, coverUrl: String?, episodeCount: Int?, unplayed: Int, hasActiveDownload: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        PodcastArtwork(coverUrl = coverUrl, title = sub.title, contentDescription = null, cornerRadius = 8.dp, modifier = Modifier.size(56.dp))
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(sub.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (episodeCount == null) Text(" ", style = MaterialTheme.typography.bodySmall) else {
                val summary = buildString { append(episodeCount).append(" episodes"); if (unplayed > 0) append(" · $unplayed unplayed"); if (sub.source == "channel") append(" · Video channel") }
                Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (hasActiveDownload) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
    }
}

/** Proportional expand, 260ms: each collage quadrant morphs from its exact rect in the tapped folder tile to the exact rect that podcast occupies in the opened folder grid; header and titles fade in with progress. */
@Composable
private fun ExpandOverlay(state: ExpandState, rowInfo: Map<String, com.connor.podcasts.data.HomeRowInfo>, onDone: () -> Unit) {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(state.folder.id) { progress.animateTo(1f, tween(260)); onDone() }
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        val wPx = with(density) { maxWidth.toPx() }; val p = progress.value
        val cols = gridColumnsForWidth(maxWidth.value)
        val cellW = gridCellWidthPx(wPx, cols, with(density) { 12.dp.toPx() }, with(density) { 12.dp.toPx() })
        val top0 = with(density) { 72.dp.toPx() }
        val titleH = with(density) { 28.dp.toPx() }
        Text(state.folder.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.offset { IntOffset(with(density) { 16.dp.toPx() }.roundToInt(), with(density) { 20.dp.toPx() }.roundToInt()) }.graphicsLayer { alpha = p })
        for (i in 0 until 4) {
            val m = state.members.getOrNull(i) ?: continue
            val sw = state.source.width / 2f; val sh = state.source.width / 2f
            val sx = state.source.left + (i % 2) * sw; val sy = state.source.top + (i / 2) * sh
            val tx = with(density) { 12.dp.toPx() } + (i % cols) * (cellW + with(density) { 12.dp.toPx() })
            val ty = top0 + (i / cols) * (cellW + titleH + with(density) { 12.dp.toPx() })
            val left = sx + (tx - sx) * p; val top = sy + (ty - sy) * p; val size = sw + (cellW - sw) * p
            PodcastArtwork(coverUrl = rowInfo[m.slug]?.coverUrl, title = m.title, contentDescription = m.title, cornerRadius = 10.dp, modifier = Modifier.offset { IntOffset(left.roundToInt(), top.roundToInt()) }.size(with(density) { size.toDp() }))
            Text(m.title, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.offset { IntOffset(tx.roundToInt(), (top + size + with(density) { 4.dp.toPx() }).roundToInt()) }.size(with(density) { cellW.toDp() }).graphicsLayer { alpha = p })
        }
    }
}
