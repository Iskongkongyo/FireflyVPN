package org.example.fireflyvpn.ui.components

// Only the invisible drag placeholder uses its position. A stable identity here would make
// LazyColumn follow that placeholder when it is the first visible item and moves downward.
internal fun nodeListItemKey(nodeId: String, index: Int, draggingNodeId: String?): Any =
    if (nodeId == draggingNodeId) index else nodeId

internal data class NodeDragVisibleItem(val index: Int, val offset: Int, val size: Int)

internal fun nodeDragTargetIndex(
    from: Int,
    centerY: Float,
    direction: Int,
    visibleItems: List<NodeDragVisibleItem>
): Int? {
    var target: Int? = null
    visibleItems.forEach { item ->
        val itemCenter = item.offset + item.size / 2f
        if (direction > 0 && item.index > from && centerY >= itemCenter) {
            target = maxOf(target ?: item.index, item.index)
        } else if (direction < 0 && item.index < from && centerY <= itemCenter) {
            target = minOf(target ?: item.index, item.index)
        }
    }
    return target
}

internal fun nodeDragAutoScrollVelocity(
    top: Float,
    height: Float,
    viewportStart: Int,
    viewportEnd: Int,
    edgeSize: Float,
    minimumSpeed: Float,
    maximumSpeed: Float,
    direction: Int
): Float {
    if (height <= 0f || edgeSize <= 0f || viewportEnd <= viewportStart || direction == 0) return 0f
    val accelerationDistance = (edgeSize + height / 2f).coerceAtLeast(1f)
    val towardTop = direction < 0
    val overflow = when {
        towardTop && top <= viewportStart + edgeSize -> viewportStart + edgeSize - top
        direction > 0 && top + height >= viewportEnd - edgeSize -> top + height - (viewportEnd - edgeSize)
        else -> return 0f
    }
    val ratio = (overflow / accelerationDistance).coerceIn(0f, 1f)
    val speed = minimumSpeed + (maximumSpeed - minimumSpeed) * ratio
    return if (towardTop) -speed else speed
}

internal fun nodeDragScrollDistance(velocity: Float, elapsedNanos: Long): Float =
    velocity * elapsedNanos.coerceIn(0L, 50_000_000L) / 1_000_000_000f

internal fun nodeDragVisualTop(top: Float, height: Float, viewportStart: Int, viewportEnd: Int): Float =
    top.coerceIn(viewportStart.toFloat(), maxOf(viewportStart.toFloat(), viewportEnd - height))

/** Ignore tiny reverse movements at an edge, but allow deliberate reversal in the same gesture. */
internal class NodeDragDirectionTracker(private val reverseSlop: Float) {
    private var direction = 0
    private var reverseDistance = 0f

    fun update(delta: Float): Int {
        if (delta == 0f) return direction
        val next = if (delta > 0f) 1 else -1
        if (direction == 0 || next == direction) {
            direction = next
            reverseDistance = 0f
        } else {
            reverseDistance += kotlin.math.abs(delta)
            if (reverseDistance >= reverseSlop) {
                direction = next
                reverseDistance = 0f
            }
        }
        return direction
    }

    fun reset() {
        direction = 0
        reverseDistance = 0f
    }
}
