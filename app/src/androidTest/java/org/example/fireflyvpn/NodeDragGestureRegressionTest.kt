package org.example.fireflyvpn

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.View
import android.view.ViewGroup
import android.view.FrameMetrics
import android.os.Handler
import android.os.HandlerThread
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.example.fireflyvpn.data.model.Node
import org.example.fireflyvpn.data.model.NodeGroup
import org.example.fireflyvpn.data.model.NodeType
import org.example.fireflyvpn.data.model.orderNodesByIds
import org.example.fireflyvpn.ui.components.NodeListScreen
import org.example.fireflyvpn.ui.theme.FireflyVPNTheme
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Real touch input against the production list. Fixture state stays in memory. */
class NodeDragGestureRegressionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val evidence by lazy { File(context.cacheDir, "device-regression").apply { mkdirs() } }
    private val results = JSONArray()
    private val initialNodes = (0 until 600).map { index ->
        Node("drag-node-$index", String.format(Locale.ROOT, "Drag node %04d", index),
            NodeType.HTTP, "127.0.0.1", 9, "http://127.0.0.1:9#$index",
            sortOrder = index, subscriptionGroupId = "drag-regression")
    }
    private val nodes = mutableStateOf(initialNodes)
    private val epoch = mutableIntStateOf(0)
    private val savedOrder = AtomicReference<List<String>?>(null)
    private val clicked = AtomicInteger(0)
    private val groupChanges = AtomicInteger(0)
    private val frames = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
    @Volatile private var framePhase = "idle"
    private lateinit var host: ComponentActivity
    private data class Label(val ordinal: Int, val bounds: Rect)

    @Test
    fun longPressReorderingDoesNotRunAway() {
        assumeTrue("External data backup is required", InstrumentationRegistry.getArguments().getString("fireflyDeviceRegression") == "true")
        shell("am start -W -n ${context.packageName}/androidx.activity.ComponentActivity")
        lateinit var activity: ComponentActivity
        waitUntil("test activity resumed") {
            var resumed: ComponentActivity? = null
            onMain { resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<ComponentActivity>().firstOrNull() }
            resumed?.let { activity = it }
            resumed != null
        }
        onMain {
            host = activity
            activity.setContent {
                key(epoch.intValue) {
                    FireflyVPNTheme {
                        NodeListScreen(mapOf("drag-regression" to nodes.value), listOf(NodeGroup("drag-regression", "拖动回归", 0),
                            NodeGroup("other-group", "另一分组", 1)),
                            null, "drag-regression", emptySet(), true, false,
                            onNodeSelected = { clicked.incrementAndGet() }, onGroupChange = { groupChanges.incrementAndGet() }, onToggleFavorite = {},
                            onReorderNodes = { _, ids ->
                                savedOrder.set(ids)
                                nodes.value = orderNodesByIds(nodes.value, ids).mapIndexed { index, node -> node.copy(sortOrder = index) }
                            }, onSkipFavoriteRemovalConfirmationForSession = {}, onImportFromText = {}, onScanQrCode = {}, onRefresh = {}, onBack = {})
                    }
                }
            }
        }
        val frameThread = HandlerThread("NodeListFrameMetrics").apply { start() }
        val frameListener = android.view.Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
            if (framePhase != "idle") frames.add(JSONObject()
                .put("phase", framePhase)
                .put("totalNs", metrics.getMetric(FrameMetrics.TOTAL_DURATION))
                .put("layoutNs", metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION))
                .put("drawNs", metrics.getMetric(FrameMetrics.DRAW_DURATION))
                .put("deadlineNs", if (Build.VERSION.SDK_INT >= 31) metrics.getMetric(FrameMetrics.DEADLINE) else 16_666_667L)
                .put("droppedReports", dropped))
        }
        onMain { host.window.addOnFrameMetricsAvailableListener(frameListener, Handler(frameThread.looper)) }
        try {
            step("普通列表连续上下滑动的帧耗时采样") {
                reset()
                val before = labels()
                val x = before.first().bounds.exactCenterX()
                val start = before[4].bounds.exactCenterY()
                val end = before[1].bounds.exactCenterY()
                framePhase = "normal-scroll"
                repeat(6) { touchPath(x, if (it % 2 == 0) start else end,
                    if (it % 2 == 0) end else start, false, 150) {} }
                framePhase = "idle"
                assertEquals(0, clicked.get())
            }
            step("从列表顶部长按下拖约三张卡片，停住后视口不追随到末尾") {
                reset()
                val before = labels()
                val pitch = pitch(before)
                val dragged = before.first()
                screenshot("drag-top-before.png")
                drag(dragged, dragged.bounds.centerY() + 2.6f * pitch, 600) {
                    assertNull("Drag ended before pointer up", savedOrder.get())
                    assertTrue("The following card should remain visible", labels().any { it.ordinal == dragged.ordinal + 1 })
                    screenshot("drag-top-held.png")
                }
                waitUntil("top drag saved") { savedOrder.get() != null }
                assertTrue(savedOrder.get()!!.indexOf("drag-node-${dragged.ordinal}") in 2..4)
                assertEquals(0, clicked.get())
            }
            step("滚到长列表中部后拖动首张可见卡片，连续换位不触发快速上移") {
                reset()
                scrollTo(30)
                val before = labels()
                val dragged = before.first()
                assertTrue(dragged.ordinal > 0)
                drag(dragged, dragged.bounds.centerY() + 2.6f * pitch(before), 600) {
                    assertNull("Drag ended before pointer up", savedOrder.get())
                    assertTrue("The viewport followed the dragged key", labels().any { it.ordinal == dragged.ordinal + 1 })
                    screenshot("drag-middle-held.png")
                }
                waitUntil("middle drag saved") { savedOrder.get() != null }
                val savedIndex = savedOrder.get()!!.indexOf("drag-node-${dragged.ordinal}")
                assertTrue("Dragged ${dragged.ordinal}, saved at $savedIndex", savedIndex in (dragged.ordinal + 2)..(dragged.ordinal + 4))
            }
            step("长按向上拖动仍正确换位且不跳动视口") {
                reset()
                scrollTo(30)
                val before = labels()
                val first = before.first()
                val dragged = before[4]
                drag(dragged, dragged.bounds.centerY() - 2f * pitch(before), 400) {
                    assertTrue("Upward drag moved the first visible card ${first.ordinal}", labels().any { it.ordinal == first.ordinal })
                    screenshot("drag-up-held.png")
                }
                waitUntil("up drag saved") { savedOrder.get() != null }
                assertTrue(savedOrder.get()!!.indexOf("drag-node-${dragged.ordinal}") < dragged.ordinal)
            }
            step("拖到下边缘时按受控速度滚动，松手后立即停止") {
                reset()
                val dragged = labels().first()
                val window = Rect().also { instrumentation.uiAutomation.rootInActiveWindow.getBoundsInScreen(it) }
                val targetY = window.bottom - 48 * context.resources.displayMetrics.density
                drag(dragged, targetY, 1200) {
                    assertNull("Drag ended before pointer up", savedOrder.get())
                    val firstOther = labels().filter { it.ordinal != dragged.ordinal }.minByOrNull { it.bounds.top }!!
                    assertTrue("Unexpected jump to a distant part of the list", firstOther.ordinal < 30)
                    screenshot("drag-edge-held.png")
                }
                waitUntil("edge drag saved") { savedOrder.get() != null }
                val position = verticalPosition()
                Thread.sleep(700)
                assertEquals("Auto scroll continued after releasing the pointer", position, verticalPosition(), 0.00001f)
                assertEquals(600, savedOrder.get()!!.toSet().size)
            }
            step("同一手势在上下边缘抖动并越过上边缘，触摸持续到松手") {
                reset()
                scrollTo(100)
                val viewport = listBounds()
                val dragged = labels()[2]
                val density = context.resources.displayMetrics.density
                val bottom = viewport.bottom - 4f * density
                val top = viewport.top - 24f * density
                val startX = dragged.bounds.left + dragged.bounds.width() * 0.35f
                framePhase = "edge-drag"
                touchPath(startX, dragged.bounds.exactCenterY(), bottom, true, 0,
                    whileHeld = { move ->
                        val beforeBottom = firstOther(dragged.ordinal)
                        repeat(30) { tick ->
                            move(startX + (if (tick % 2 == 0) 3f else -3f) * density,
                                bottom + (if (tick % 2 == 0) 0.5f else -0.5f) * density)
                            Thread.sleep(40)
                            assertNull("Bottom-edge drag lost ownership", savedOrder.get())
                        }
                        val afterBottom = firstOther(dragged.ordinal)
                        assertTrue("Bottom edge did not keep scrolling: $beforeBottom -> $afterBottom", afterBottom > beforeBottom + 4)
                        repeat(40) { tick ->
                            move(startX, bottom + (top - bottom) * (tick + 1) / 40f)
                            Thread.sleep(18)
                        }
                        val beforeTop = firstOther(dragged.ordinal)
                        repeat(30) { tick ->
                            move(startX, top + (if (tick % 2 == 0) 0.5f else -0.5f) * density)
                            Thread.sleep(40)
                            assertNull("Upper-edge drag lost ownership", savedOrder.get())
                        }
                        assertTrue("Upper edge did not keep scrolling", firstOther(dragged.ordinal) < beforeTop - 4)
                        assertEquals("Pager intercepted a reorder", 0, groupChanges.get())
                        screenshot("drag-both-edges-held.png")
                    }, held = {})
                framePhase = "idle"
                waitUntil("continuous drag saved") { savedOrder.get() != null }
                assertEquals(600, savedOrder.get()!!.size)
                assertEquals(600, savedOrder.get()!!.toSet().size)
                val afterRelease = firstOther(dragged.ordinal)
                Thread.sleep(700)
                assertEquals(afterRelease, firstOther(dragged.ordinal))
            }
            assertFalse((0 until results.length()).any { results.getJSONObject(it).getString("status") == "FAIL" })
        } finally {
            framePhase = "idle"
            onMain { host.window.removeOnFrameMetricsAvailableListener(frameListener); activity.finish() }
            frameThread.quitSafely()
            frameThread.join(2000)
            File(evidence, "frames.json").writeText(JSONArray(frames).toString(2))
            File(evidence, "results.json").writeText(results.toString(2))
        }
    }

    private fun reset() {
        onMain { nodes.value = initialNodes; epoch.intValue++; savedOrder.set(null); clicked.set(0); groupChanges.set(0) }
        waitUntil("fresh list") {
            val visible = labels()
            visible.size >= 5 && visible.first().ordinal == 0
        }
        Thread.sleep(300)
    }
    private fun verticalList(): SemanticsNode {
        fun owner(view: View): SemanticsOwner? {
            if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView") {
                return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
            }
            if (view is ViewGroup) repeat(view.childCount) { child -> owner(view.getChildAt(child))?.let { return it } }
            return null
        }
        fun find(node: SemanticsNode): SemanticsNode? {
            node.children.forEach { child -> find(child)?.let { return it } }
            return node.takeIf { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) && it.config.contains(SemanticsActions.ScrollToIndex) }
        }
        val root = owner(host.window.decorView)?.rootSemanticsNode ?: error("Missing Compose semantics owner")
        return find(root) ?: error("Missing vertical list scroll action")
    }
    private fun listBounds(): Rect {
        lateinit var result: Rect
        onMain {
            val bounds = verticalList().boundsInWindow
            result = Rect(bounds.left.toInt(), bounds.top.toInt(), bounds.right.toInt(), bounds.bottom.toInt())
        }
        return result
    }

    private fun verticalPosition(): Float {
        var position = 0f
        onMain { position = verticalList().config[SemanticsProperties.VerticalScrollAxisRange].value() }
        return position
    }
    private fun firstOther(dragged: Int): Int = labels().first { it.ordinal != dragged }.ordinal
    private fun scrollTo(index: Int) {
        var accepted = false
        onMain {
            val target = verticalList()
            accepted = target.config[SemanticsActions.ScrollToIndex].action?.invoke(index) == true
        }
        assertTrue(accepted)
        waitUntil("scroll to row $index") { labels().firstOrNull()?.ordinal == index }
        Thread.sleep(400)
        savedOrder.set(null)
    }
    private fun drag(label: Label, targetY: Float, holdMillis: Long, held: () -> Unit) {
        touchPath(label.bounds.left + label.bounds.width() * 0.35f, label.bounds.exactCenterY(), targetY,
            longPress = true, holdMillis = holdMillis, held = held)
        Thread.sleep(350)
    }
    private fun touchPath(x: Float, startY: Float, endY: Float, longPress: Boolean, holdMillis: Long,
        whileHeld: (((Float, Float) -> Unit) -> Unit)? = null, held: () -> Unit) {
        val downTime = SystemClock.uptimeMillis()
        var lastX = x
        var lastY = startY
        fun send(action: Int, y: Float, currentX: Float = x) {
            lastX = currentX; lastY = y
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, currentX, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, startY)
        try {
            if (longPress) Thread.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 160)
            repeat(30) { step ->
                send(MotionEvent.ACTION_MOVE, startY + (endY - startY) * (step + 1) / 30f)
                Thread.sleep(20)
            }
            Thread.sleep(holdMillis)
            whileHeld?.invoke { moveX, moveY -> send(MotionEvent.ACTION_MOVE, moveY, moveX) }
            held()
        } finally { send(MotionEvent.ACTION_UP, lastY, lastX) }
    }
    private fun pitch(visible: List<Label>): Float = visible.zipWithNext().map { (first, next) -> next.bounds.top - first.bounds.top }
        .filter { it > 0 }.sorted().let { it[it.size / 2].toFloat() }
    private fun labels(): List<Label> {
        val labels = mutableListOf<Label>()
        val expression = Regex("Drag node (\\d{4})")
        fun visit(node: AccessibilityNodeInfo) {
            val match = expression.find(node.text?.toString().orEmpty())
            if (match != null && node.isVisibleToUser) {
                val bounds = Rect().also(node::getBoundsInScreen)
                if (bounds.height() in 1..(context.resources.displayMetrics.heightPixels / 3)) {
                    labels += Label(match.groupValues[1].toInt(), bounds)
                }
            }
            repeat(node.childCount) { index -> node.getChild(index)?.let(::visit) }
        }
        instrumentation.uiAutomation.rootInActiveWindow?.let(::visit)
        return labels.groupBy { it.ordinal }.values.map { versions -> versions.maxBy { it.bounds.height() } }.sortedBy { it.bounds.top }
    }
    private fun screenshot(name: String) {
        instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
            File(evidence, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }
    private fun step(name: String, action: () -> Unit) {
        android.util.Log.i(TAG, "START $name")
        try { action(); record(name, "PASS", "") }
        catch (error: Throwable) { record(name, "FAIL", error.stackTraceToString().take(2000)) }
    }
    private fun record(name: String, status: String, detail: String) {
        results.put(JSONObject().put("name", name).put("status", status).put("details", detail))
        File(evidence, "results.json").writeText(results.toString(2))
        android.util.Log.i(TAG, "$status $name $detail")
    }
    private fun onMain(action: () -> Unit) = instrumentation.runOnMainSync(action)
    private fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command).use {
        ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText()
    }
    private fun waitUntil(label: String, check: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) { if (check()) return; Thread.sleep(100) }
        throw AssertionError("Timed out: $label")
    }
    companion object { private const val TAG = "FireflyDragRegression" }
}
