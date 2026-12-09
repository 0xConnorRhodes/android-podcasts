package com.connor.podcasts.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlin.math.roundToInt

/**
 * Shared long-press context menu anchored at the touch point.
 *
 * One mechanism for every item menu in the app: a row uses
 * [Modifier.longPressMenu] to capture the press offset within the row and
 * open its [LongPressMenuState], and renders its menu with
 * [TouchDropdownMenu], which places the menu's top-left corner at that
 * offset. The only deviation is clamping: if the menu would run off the
 * right or bottom edge it shifts by the minimum needed to be fully on
 * screen (see [clampMenuPosition]).
 *
 * Mirrored verbatim from Movie Player's ui/TouchMenu.kt (the same
 * mechanism Connor asked the episode menus to follow), so the two apps'
 * long-press menus stay identical in placement, styling and dismissal.
 */
class LongPressMenuState {
    var expanded by mutableStateOf(false)
        private set

    /** Press position within the item, in pixels. Set on pointer down. */
    var pressOffset by mutableStateOf(Offset.Zero)

    fun open() {
        expanded = true
    }

    fun dismiss() {
        expanded = false
    }
}

@Composable
fun rememberLongPressMenuState(): LongPressMenuState = remember { LongPressMenuState() }

/**
 * Click + long-press for a row with a [LongPressMenuState] menu. Records
 * the down position (in the row's local coordinates) on the initial pass,
 * before [combinedClickable] consumes it, so a long press opens the menu
 * exactly where the finger landed. A normal tap still runs [onClick].
 */
@OptIn(ExperimentalFoundationApi::class)
fun Modifier.longPressMenu(
    state: LongPressMenuState,
    onClick: () -> Unit,
): Modifier = this
    .pointerInput(state) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull() ?: continue
                if (change.changedToDown()) {
                    state.pressOffset = change.position
                }
            }
        }
    }
    .combinedClickable(onClick = onClick, onLongClick = { state.open() })

/** Top-left of the menu: at the press point, shifted only enough to fit. */
fun clampMenuPosition(desired: IntOffset, windowSize: IntSize, menuSize: IntSize): IntOffset =
    IntOffset(
        x = desired.x.coerceIn(0, maxOf(0, windowSize.width - menuSize.width)),
        y = desired.y.coerceIn(0, maxOf(0, windowSize.height - menuSize.height)),
    )

private class PressPointPositionProvider(
    private val pressOffset: Offset,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset = clampMenuPosition(
        desired = IntOffset(
            anchorBounds.left + pressOffset.x.roundToInt(),
            anchorBounds.top + pressOffset.y.roundToInt(),
        ),
        windowSize = windowSize,
        menuSize = popupContentSize,
    )
}

/**
 * A dropdown menu whose top-left corner sits at [pressOffset] within its
 * anchor (the parent layout, normally the row's wrapping Box), clamped to
 * stay fully on screen. Content and dismissal match a plain DropdownMenu.
 */
@Composable
fun TouchDropdownMenu(
    expanded: Boolean,
    pressOffset: Offset,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (!expanded) return
    val provider = remember(pressOffset) { PressPointPositionProvider(pressOffset) }
    Popup(
        popupPositionProvider = provider,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        Surface(
            modifier = modifier,
            shape = MaterialTheme.shapes.extraSmall,
            color = MaterialTheme.colorScheme.surfaceContainer,
            tonalElevation = 8.dp,
            shadowElevation = 8.dp,
        ) {
            Column(
                modifier = Modifier.padding(vertical = 8.dp),
                content = content,
            )
        }
    }
}
