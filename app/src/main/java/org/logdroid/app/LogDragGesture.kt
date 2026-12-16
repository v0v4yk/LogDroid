package org.logdroid.app

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

internal class LogDragViewport {
    var bounds: Rect = Rect.Zero
        private set

    fun update(coordinates: LayoutCoordinates) {
        bounds = coordinates.boundsInRoot()
    }
}

@Composable
internal fun Modifier.logDragGesture(
    viewport: LogDragViewport,
    list: LazyListState,
    page: EventPages?,
    enabled: Boolean,
    selected: SnapshotStateMap<Long, Event>,
    isCurrentPage: (EventPages) -> Boolean,
    eventAt: (EventPages, Int) -> Event?
): Modifier {
    val density = LocalDensity.current
    val currentPage by rememberUpdatedState(isCurrentPage)
    val loadEvent by rememberUpdatedState(eventAt)
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var position by remember(list, page) { mutableStateOf<Offset?>(null) }
    var range by remember(list, page) { mutableStateOf<DragSelection?>(null) }

    fun rowAt(point: Offset): Int? {
        val bounds = viewport.bounds
        val y = point.y.coerceIn(bounds.top, (bounds.bottom - 1f).coerceAtLeast(bounds.top)) - bounds.top
        return list.layoutInfo.visibleItemsInfo.firstOrNull { y >= it.offset && y < it.offset + it.size }?.index
    }

    fun extend(expected: EventPages, active: DragSelection, point: Offset): Boolean {
        val target = rowAt(point) ?: return false
        if (!currentPage(expected)) return false
        return Snapshot.withMutableSnapshot { active.extend(target) { loadEvent(expected, it) } }
    }

    LaunchedEffect(list, page, range, density) {
        val expected = page ?: return@LaunchedEffect
        val active = range ?: return@LaunchedEffect
        val edge = with(density) { 56.dp.toPx() }
        val maximum = with(density) { 20.dp.toPx() }
        while (true) {
            withFrameNanos { }
            if (!currentPage(expected)) break
            val finger = position ?: continue
            if (!extend(expected, active, finger)) continue
            val bounds = viewport.bounds
            val top = ((bounds.top + edge - finger.y) / edge).coerceIn(0f, 1f)
            val bottom = ((finger.y - bounds.bottom + edge) / edge).coerceIn(0f, 1f)
            val velocity = (bottom - top) * maximum
            if (velocity != 0f) list.scrollBy(velocity)
        }
    }

    return onGloballyPositioned { coordinates = it }.pointerInput(list, page, enabled) {
        if (!enabled || page == null) return@pointerInput
        awaitEachGesture {
            // The row consumes down in Main. Wait from Main so the detector sees only later events.
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
            val root = coordinates?.takeIf { it.isAttached } ?: return@awaitEachGesture
            if (!viewport.bounds.contains(root.localToRoot(down.position))) return@awaitEachGesture
            val held = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
            if (!currentPage(page) || !root.isAttached) return@awaitEachGesture
            val start = root.localToRoot(held.position)
            val anchor = rowAt(start) ?: return@awaitEachGesture
            val event = loadEvent(page, anchor) ?: return@awaitEachGesture
            val active = DragSelection(anchor, event, selected, selected.toMap())
            range = active
            held.consume()
            try {
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes
                        .firstOrNull { it.id == held.id } ?: break
                    if (!change.pressed) {
                        change.consume()
                        break
                    }
                    if (change.isConsumed || !root.isAttached || !currentPage(page)) break
                    val finger = root.localToRoot(change.position)
                    if (position != null || finger != start) {
                        position = finger
                        extend(page, active, finger)
                    }
                    change.consume()
                }
            } finally {
                position = null
                range = null
            }
        }
    }
}
