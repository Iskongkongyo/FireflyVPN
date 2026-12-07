package org.example.fireflyvpn.ui.components

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope

/** Keep ownership until up/cancel, including outside the list and after its touched row is recycled. */
internal suspend fun PointerInputScope.detectNodeReorderAfterLongPress(
    onStart: (Offset) -> Boolean,
    onDrag: (Float) -> Unit,
    onEnd: () -> Unit
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val longPress = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
        if (!onStart(longPress.position)) return@awaitEachGesture
        var pointer = longPress.id
        try {
            while (true) {
                // Once long-press has won, consume before the card, list and pager detectors.
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == pointer } ?: break
                event.changes.forEach { it.consume() }
                if (!change.pressed) {
                    val next = event.changes.firstOrNull { it.pressed } ?: break
                    pointer = next.id
                    continue
                }
                onDrag(change.position.y - change.previousPosition.y)
            }
        } finally {
            onEnd()
        }
    }
}
