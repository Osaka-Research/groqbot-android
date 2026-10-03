package com.harvest.groqbot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.harvest.groqbot.macro.Step
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

/**
 * One service does two jobs, both requiring the same accessibility permission:
 *  - RECORD: while [isRecording], turns real click/long-click/text-change events anywhere on
 *    screen into [Step]s, so the user can teach a macro by just performing it once.
 *  - REPLAY: turns a saved [Step] list back into synthetic gestures via dispatchGesture, so a
 *    macro can be re-run in any app later, triggered by the Groq chat bot.
 */
class GroqAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "GroqBot"
        private const val SCROLL_DEBOUNCE_MS = 400L
        var instance: GroqAccessibilityService? = null
            private set
    }

    private val scope = CoroutineScope(Dispatchers.Default)

    var isRecording: Boolean = false
        private set
    private val recordedSteps = mutableListOf<Step>()
    private var lastEventAt = 0L
    private var lastScrollAt = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.d(TAG, "service connected")
    }

    override fun onDestroy() {
        Log.d(TAG, "service destroyed")
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onInterrupt() {}

    // ---- recording ----------------------------------------------------

    fun startRecording() {
        recordedSteps.clear()
        lastEventAt = System.currentTimeMillis()
        lastScrollAt = 0L
        isRecording = true
    }

    /** Stops recording and returns the captured steps (may be empty). */
    fun stopRecording(): List<Step> {
        isRecording = false
        return recordedSteps.toList()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!isRecording || event == null) return
        // Ignore our own app so "stop" typed into GroqBot doesn't get recorded as a step.
        if (event.packageName == packageName) return

        val now = System.currentTimeMillis()
        val gap = (now - lastEventAt).coerceIn(0, 4000)

        val node = event.source
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                center(node)?.let { (x, y) ->
                    recordedSteps.add(Step("tap", x, y, delayMs = gap))
                    lastEventAt = now
                }
            }
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> {
                center(node)?.let { (x, y) ->
                    recordedSteps.add(Step("long_tap", x, y, delayMs = gap))
                    lastEventAt = now
                }
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                val text = event.text?.joinToString(separator = "") ?: ""
                center(node)?.let { (x, y) ->
                    recordedSteps.add(Step("text", x, y, text = text, delayMs = gap))
                    lastEventAt = now
                }
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                // A single fling fires many of these in a row — keep only one swipe step per fling.
                // (Must still fall through to node?.recycle() below, not return early, or the
                // skipped nodes leak and can eventually crash this service.)
                if (now - lastScrollAt >= SCROLL_DEBOUNCE_MS && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    val dx = event.scrollDeltaX
                    val dy = event.scrollDeltaY
                    if (dx != 0 || dy != 0) {
                        swipeEndpointsForScroll(node, dx, dy)?.let { (start, end) ->
                            recordedSteps.add(
                                Step("swipe", start.first, start.second, x2 = end.first, y2 = end.second, delayMs = gap)
                            )
                            lastEventAt = now
                        }
                    }
                }
                lastScrollAt = now
            }
        }
        node?.recycle()
    }

    private fun center(node: AccessibilityNodeInfo?): Pair<Int, Int>? {
        if (node == null) return null
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() == 0 && rect.height() == 0) return null
        return rect.centerX() to rect.centerY()
    }

    /** Turns a scroll delta into finger start/end points: the finger travels opposite to the content's scroll direction. */
    private fun swipeEndpointsForScroll(node: AccessibilityNodeInfo?, dx: Int, dy: Int): Pair<Pair<Int, Int>, Pair<Int, Int>>? {
        if (node == null) return null
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() == 0 && rect.height() == 0) return null
        val cx = rect.centerX()
        val cy = rect.centerY()
        val distX = (rect.width() / 3).coerceIn(1, 400)
        val distY = (rect.height() / 3).coerceIn(1, 400)
        val signX = dx.compareTo(0)
        val signY = dy.compareTo(0)
        val start = (cx + signX * distX / 2) to (cy + signY * distY / 2)
        val end = (cx - signX * distX / 2) to (cy - signY * distY / 2)
        return start to end
    }

    // ---- replay ---------------------------------------------------------

    /** One-off tap at an arbitrary point, e.g. an AI-estimated coordinate from find_and_tap — not part of a saved macro. */
    suspend fun tapAtPoint(x: Int, y: Int): Boolean = tapAt(x, y)

    /** Full-screen swipe in [direction] (left/right/up/down) for the swipe_screen tool — paging home screens, opening a drawer, etc. */
    suspend fun swipeDirection(direction: String): Boolean {
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels
        val h = metrics.heightPixels
        val cx = w / 2
        val cy = h / 2
        val marginX = (w * 0.2).toInt()
        val marginY = (h * 0.2).toInt()
        val coords = when (direction) {
            "left" -> intArrayOf(w - marginX, cy, marginX, cy)
            "right" -> intArrayOf(marginX, cy, w - marginX, cy)
            "up" -> intArrayOf(cx, h - marginY, cx, marginY)
            "down" -> intArrayOf(cx, marginY, cx, h - marginY)
            else -> return false
        }
        return dispatchSwipe(coords[0], coords[1], coords[2], coords[3], durationMs = 300)
    }

    /** Replays [steps] in order on a background dispatcher; suspends until the whole macro is done. */
    suspend fun playSteps(steps: List<Step>) {
        Log.d(TAG, "playSteps: ${steps.size} steps")
        for ((i, step) in steps.withIndex()) {
            delay(step.delayMs.coerceIn(250, 3000))
            val ok: Boolean = when (step.type) {
                "tap" -> tapAt(step.x, step.y)
                "long_tap" -> longTapAt(step.x, step.y)
                "text" -> {
                    val tapped = tapAt(step.x, step.y)
                    delay(400)
                    setTextOnFocusedNode(step.text)
                    tapped
                }
                "swipe" -> dispatchSwipe(step.x, step.y, step.x2, step.y2, durationMs = 250)
                "global" -> globalActionByName(step.text)
                else -> false
            }
            Log.d(TAG, "step $i ${step.type} ok=$ok")
        }
    }

    fun playMacroAsync(steps: List<Step>, onDone: () -> Unit) {
        Log.d(TAG, "playMacroAsync called, ${steps.size} steps queued")
        scope.launch {
            try {
                playSteps(steps)
            } catch (e: Exception) {
                Log.e(TAG, "playSteps crashed", e)
            }
            onDone()
        }
    }

    private suspend fun tapAt(x: Int, y: Int): Boolean = dispatchTap(x, y, durationMs = 60)

    private suspend fun longTapAt(x: Int, y: Int): Boolean = dispatchTap(x, y, durationMs = 600)

    private suspend fun dispatchSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean =
        suspendCancellableCoroutine { cont ->
            val path = Path().apply {
                moveTo(x1.toFloat(), y1.toFloat())
                lineTo(x2.toFloat(), y2.toFloat())
            }
            val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val ok = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            }, null)
            if (!ok && cont.isActive) cont.resume(false)
        }

    private suspend fun dispatchTap(x: Int, y: Int, durationMs: Long): Boolean =
        suspendCancellableCoroutine { cont ->
            val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val ok = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            }, null)
            if (!ok && cont.isActive) cont.resume(false)
        }

    /** Deterministic, screen-size-independent step used by the built-in seed macros and the global_action tool. */
    fun globalActionByName(name: String): Boolean {
        val action = when (name) {
            "home" -> GLOBAL_ACTION_HOME
            "back" -> GLOBAL_ACTION_BACK
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> {
                Log.e(TAG, "globalActionByName: unknown action name '$name'")
                return false
            }
        }
        val ok = performGlobalAction(action)
        Log.d(TAG, "performGlobalAction($name) -> $ok")
        return ok
    }

    // ---- screenshot (for the vision read_screen tool) --------------------

    /** Null on API < 30, on capture failure, or if the OS refuses (e.g. a secure/DRM-protected screen). */
    suspend fun captureScreenshotBase64(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return suspendCancellableCoroutine { cont ->
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val png = try {
                        val hardwareBitmap = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                        result.hardwareBuffer.close()
                        val bitmap = hardwareBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                        hardwareBitmap?.recycle()
                        if (bitmap == null) null else {
                            val out = ByteArrayOutputStream()
                            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                            bitmap.recycle()
                            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "screenshot processing failed", e)
                        null
                    }
                    if (cont.isActive) cont.resume(png)
                }

                override fun onFailure(errorCode: Int) {
                    Log.e(TAG, "takeScreenshot failed: $errorCode")
                    if (cont.isActive) cont.resume(null)
                }
            })
        }
    }

    private fun setTextOnFocusedNode(text: String) {
        val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        focused.recycle()
    }
}
