package org.example.fireflyvpn.ui.components

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import org.example.fireflyvpn.data.model.Node

/** Only the moved range changes during dragging; the full ID order is built once on drop. */
@Stable
internal class NodeListDragState(reverseSlop: Float) {
    val nodes = mutableStateListOf<Node>()
    var node by mutableStateOf<Node?>(null)
        private set
    var index by mutableIntStateOf(-1)
        private set
    var height by mutableFloatStateOf(0f)
        private set
    var top by mutableFloatStateOf(0f)
        private set
    var autoScrollVelocity by mutableFloatStateOf(0f)
    private val direction = NodeDragDirectionTracker(reverseSlop)

    fun start(items: List<Node>, index: Int, top: Float, height: Float) {
        Snapshot.withMutableSnapshot {
            nodes.clear()
            nodes.addAll(items)
            node = items[index]
            this.index = index
            this.top = top
            this.height = height
            autoScrollVelocity = 0f
        }
        direction.reset()
    }

    fun movePointer(delta: Float): Int {
        top += delta
        return direction.update(delta)
    }

    fun moveTo(target: Int) {
        if (target == index || target !in nodes.indices) return
        Snapshot.withMutableSnapshot {
            nodes.add(target, nodes.removeAt(index))
            index = target
        }
    }

    fun reset() {
        Snapshot.withMutableSnapshot {
            node = null
            index = -1
            height = 0f
            top = 0f
            autoScrollVelocity = 0f
            nodes.clear()
        }
        direction.reset()
    }
}
