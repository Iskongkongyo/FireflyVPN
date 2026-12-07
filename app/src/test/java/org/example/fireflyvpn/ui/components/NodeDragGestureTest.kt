package org.example.fireflyvpn.ui.components

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine

/** Exercise the production detector with actual Compose pointer events and event passes. */
class NodeDragGestureTest {
    @Test
    fun `original foundation detector cancels before up when another detector consumes an edge move`() = runBlocking {
        val consumed = event(790f, 200f).also { it.changes.single().consume() }
        val input: PointerInputScope = ScriptedScope(listOf(
            PointerEventPass.Main to event(200f, 200f, true, false),
            PointerEventPass.Main to consumed,
            PointerEventPass.Final to event(790f, 790f, false)
        ))
        var cancellations = 0
        var moves = 0
        try {
            input.detectDragGesturesAfterLongPress(onDragCancel = { cancellations++ }, onDrag = { _, _ -> moves++ })
        } catch (_: ScriptFinished) { }
        assertEquals(1, cancellations)
        assertEquals(0, moves)
    }

    @Test
    fun `drag owns consumed moves outside both edges until pointer up`() {
        val down = event(200f, 200f, true, false)
        val bottom = event(920f, 200f).also { it.changes.single().consume() }
        val top = event(-80f, 920f)
        val up = event(-80f, -80f, false)
        val scope = ScriptedScope(listOf(
            PointerEventPass.Main to down,
            PointerEventPass.Initial to bottom,
            PointerEventPass.Initial to top,
            PointerEventPass.Initial to up
        ))
        val moves = mutableListOf<Float>()
        var finishes = 0
        run(scope, onDrag = { moves += it }, onEnd = { finishes++ })
        assertEquals(listOf(720f, -1000f), moves)
        assertEquals(1, finishes)
        assertTrue(top.changes.single().isConsumed)
        assertTrue(up.changes.single().isConsumed)
    }

    @Test
    fun `system cancellation finishes exactly once and stops the active drag`() {
        val scope = ScriptedScope(listOf(
            PointerEventPass.Main to event(200f, 200f, true, false),
            PointerEventPass.Initial to event(790f, 200f)
        ))
        var finishes = 0
        run(scope, onEnd = { finishes++ })
        assertEquals(1, finishes)
    }

    @Test
    fun `tap before the long press timeout leaves click events unconsumed`() {
        val up = event(200f, 200f, false)
        val scope = ScriptedScope(listOf(
            PointerEventPass.Main to event(200f, 200f, true, false),
            PointerEventPass.Main to up,
            PointerEventPass.Final to up
        ), longPress = false)
        var starts = 0
        var finishes = 0
        run(scope, onStart = { starts++; true }, onEnd = { finishes++ })
        assertEquals(0, starts)
        assertEquals(0, finishes)
        assertFalse(up.changes.single().isConsumed)
    }

    private fun run(scope: ScriptedScope, onStart: (Offset) -> Boolean = { true },
        onDrag: (Float) -> Unit = {}, onEnd: () -> Unit = {}) = runBlocking {
        val input: PointerInputScope = scope
        try { input.detectNodeReorderAfterLongPress(onStart, onDrag, onEnd) }
        catch (_: ScriptFinished) { }
    }

    private fun event(y: Float, previousY: Float, pressed: Boolean = true, previouslyPressed: Boolean = true) =
        PointerEvent(listOf(PointerInputChange(PointerId(1L), 100L, Offset(150f, y), pressed,
            80L, Offset(150f, previousY), previouslyPressed, false)))

    private class ScriptFinished : RuntimeException("End of pointer event script")

    private class ScriptedScope(events: List<Pair<PointerEventPass, PointerEvent>>, private val longPress: Boolean = true) :
        PointerInputScope, AwaitPointerEventScope {
        private val events = events.iterator()
        private var cancellationSent = false
        override val density = 1f
        override val fontScale = 1f
        override val size = IntSize(400, 800)
        override val extendedTouchPadding = Size.Zero
        override var currentEvent = PointerEvent(emptyList())
        override val viewConfiguration = object : ViewConfiguration {
            override val longPressTimeoutMillis = 500L
            override val doubleTapTimeoutMillis = 300L
            override val doubleTapMinTimeMillis = 40L
            override val touchSlop = 8f
        }

        override suspend fun awaitPointerEvent(pass: PointerEventPass): PointerEvent {
            if (!events.hasNext()) {
                if (!cancellationSent && currentEvent.changes.any { it.pressed }) {
                    cancellationSent = true
                    throw CancellationException("System cancelled the pointer stream")
                }
                throw ScriptFinished()
            }
            val (expectedPass, event) = events.next()
            assertEquals(expectedPass, pass)
            currentEvent = event
            return event
        }

        override suspend fun <R> awaitPointerEventScope(block: suspend AwaitPointerEventScope.() -> R): R =
            suspendCoroutine { continuation ->
                block.startCoroutine(this, object : Continuation<R> {
                    override val context = EmptyCoroutineContext
                    override fun resumeWith(result: Result<R>) { continuation.resumeWith(result) }
                })
            }

        override suspend fun <T> withTimeout(timeMillis: Long, block: suspend AwaitPointerEventScope.() -> T): T {
            if (longPress) throw PointerEventTimeoutCancellationException(timeMillis)
            return block(this)
        }
    }
}
