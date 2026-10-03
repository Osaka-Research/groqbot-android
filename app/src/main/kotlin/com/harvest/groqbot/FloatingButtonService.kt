package com.harvest.groqbot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.harvest.groqbot.network.LlmClient
import com.harvest.groqbot.network.MoondreamClient
import com.harvest.groqbot.settings.AppPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * A small floating button, drawn over every app (TYPE_APPLICATION_OVERLAY), that reads the
 * screen on tap: screenshots it, asks the provider's vision model to describe it, then shows the
 * answer in a floating text panel next to the button (tap the panel to dismiss it) and posts it
 * as a notification too. Long-press the button stops the overlay. Runs as a foreground service so
 * Android doesn't kill it in the background.
 */
class FloatingButtonService : Service() {

    companion object {
        private const val TAG = "GroqBotOverlay"
        private const val CHANNEL_ID = "groqbot_overlay"
        private const val RESULT_CHANNEL_ID = "groqbot_screen_reads"
        private const val FOREGROUND_NOTIF_ID = 1001
        private const val RESULT_NOTIF_ID = 1002
        const val ACTION_STOP = "com.harvest.groqbot.STOP_OVERLAY"
        var isRunning: Boolean = false
            private set
    }

    private val job = Job()
    private val scope = CoroutineScope(Dispatchers.Default + job)

    private lateinit var windowManager: WindowManager
    private lateinit var bubble: TextView
    private var resultView: ScrollView? = null
    private var resultText: TextView? = null
    private var params: WindowManager.LayoutParams? = null

    // ---- live "Track" (bounding-box overlay) state ---------------------------
    private var trackPanel: View? = null
    private lateinit var trackInput: EditText
    private lateinit var trackButton: Button
    private var boxView: BoxOverlayView? = null
    private var liveJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
        startForeground(FOREGROUND_NOTIF_ID, foregroundNotification())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !android.provider.Settings.canDrawOverlays(this)) {
            Log.e(TAG, "overlay permission not granted — stopping instead of crashing")
            stopSelf()
            return
        }
        try {
            addBubble()
            addResultPanel()
            addTrackPanel()
            isRunning = true
        } catch (e: Exception) {
            // Any surprise here (OEM overlay quirks, etc.) must not turn into a crash loop —
            // this service is START_NOT_STICKY, but better safe: never let onCreate throw.
            Log.e(TAG, "failed to start overlay", e)
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
        }
        // Not START_STICKY: if this crashes or gets killed, respawning it headless (no bubble,
        // since isRunning/addBubble state doesn't survive) would just crash-loop instead of
        // recovering — the user can just tap the button again.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        stopTracking()
        removeBubble()
        removeResultPanel()
        removeTrackPanel()
        job.cancel()
        super.onDestroy()
    }

    // ---- overlay bubble -----------------------------------------------------

    private fun addBubble() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        bubble = TextView(this).apply {
            text = "👁"
            textSize = 20f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#CC1E88E5"))
            gravity = Gravity.CENTER
        }
        val size = (56 * resources.displayMetrics.density).toInt()
        val lp = WindowManager.LayoutParams(
            size, size, bubbleOverlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = resources.displayMetrics.widthPixels - size
            y = resources.displayMetrics.heightPixels / 2
        }
        params = lp

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var downAt = 0L
        var dragged = false

        bubble.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    downAt = System.currentTimeMillis()
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) dragged = true
                    lp.x = startX + dx
                    lp.y = startY + dy
                    windowManager.updateViewLayout(bubble, lp)
                    if (resultView?.visibility == View.VISIBLE) positionResultPanel()
                    positionTrackPanel()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) {
                        if (System.currentTimeMillis() - downAt > 500) onLongPress() else onTap()
                    }
                    true
                }
                else -> false
            }
        }
        windowManager.addView(bubble, lp)
    }

    private fun removeBubble() {
        if (::windowManager.isInitialized && ::bubble.isInitialized) {
            runCatching { windowManager.removeView(bubble) }
        }
    }

    /** A dismissable text panel anchored under the bubble, shown once a read_screen result is in. */
    private fun addResultPanel() {
        val density = resources.displayMetrics.density
        val text = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#EE202020"))
            addView(text)
            visibility = View.GONE
            setOnClickListener { hideResult() }
        }
        val lp = WindowManager.LayoutParams(
            (280 * density).toInt(), (320 * density).toInt(),
            bubbleOverlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.START }
        windowManager.addView(scroll, lp)
        resultView = scroll
        resultText = text
    }

    private fun removeResultPanel() {
        resultView?.let { if (::windowManager.isInitialized) runCatching { windowManager.removeView(it) } }
    }

    private fun showResult(text: String) {
        val panel = resultView ?: return
        resultText?.text = text
        positionResultPanel()
        panel.visibility = View.VISIBLE
    }

    /** Keeps the result panel glued to the bubble's current position — called on show and on every drag step. */
    private fun positionResultPanel() {
        val panel = resultView ?: return
        val bubbleLp = params ?: return
        val lp = panel.layoutParams as WindowManager.LayoutParams
        // Open on whichever side of the bubble has room, so it doesn't run off-screen.
        val panelFitsLeft = bubbleLp.x >= lp.width
        lp.x = if (panelFitsLeft) bubbleLp.x - lp.width else bubbleLp.x + (56 * resources.displayMetrics.density).toInt()
        lp.y = bubbleLp.y
        windowManager.updateViewLayout(panel, lp)
    }

    private fun hideResult() {
        resultView?.visibility = View.GONE
    }

    // ---- live "Track" panel (input box + toggle, always visible — no need to open the app) ----

    private fun addTrackPanel() {
        val density = resources.displayMetrics.density
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#EE202020"))
            setPadding((8 * density).toInt(), (8 * density).toInt(), (8 * density).toInt(), (8 * density).toInt())
        }
        trackInput = EditText(this).apply {
            hint = "Track what? e.g. send button"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#AAAAAA"))
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_DONE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    toggleTracking()
                    true
                } else {
                    false
                }
            }
            // The window starts non-focusable (so it never steals input from whatever app is
            // underneath); flip it focusable only while this field is actually being edited, so
            // the soft keyboard can appear — same trick chat-head-style overlays use.
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_DOWN) setPanelFocusable(true)
                false
            }
            setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) setPanelFocusable(false) }
        }
        trackButton = Button(this).apply {
            text = "▭ Track"
            setOnClickListener { toggleTracking() }
        }
        container.addView(trackInput)
        container.addView(trackButton)

        val lp = WindowManager.LayoutParams(
            (260 * density).toInt(), WindowManager.LayoutParams.WRAP_CONTENT,
            bubbleOverlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.START }
        windowManager.addView(container, lp)
        trackPanel = container
        positionTrackPanel()
    }

    private fun removeTrackPanel() {
        trackPanel?.let { if (::windowManager.isInitialized) runCatching { windowManager.removeView(it) } }
        trackPanel = null
    }

    private fun setPanelFocusable(focusable: Boolean) {
        val panel = trackPanel ?: return
        val lp = panel.layoutParams as WindowManager.LayoutParams
        lp.flags = if (focusable) {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        runCatching { windowManager.updateViewLayout(panel, lp) }
    }

    /** Keeps the track panel glued under the bubble, same idea as [positionResultPanel]. */
    private fun positionTrackPanel() {
        val panel = trackPanel ?: return
        val bubbleLp = params ?: return
        val lp = panel.layoutParams as WindowManager.LayoutParams
        val panelFitsLeft = bubbleLp.x >= lp.width
        lp.x = if (panelFitsLeft) bubbleLp.x - lp.width else bubbleLp.x + (56 * resources.displayMetrics.density).toInt()
        lp.y = bubbleLp.y + (60 * resources.displayMetrics.density).toInt()
        runCatching { windowManager.updateViewLayout(panel, lp) }
    }

    private fun toggleTracking() {
        if (liveJob != null) {
            stopTracking()
            return
        }
        val description = trackInput.text.toString().trim()
        if (description.isBlank()) {
            Toast.makeText(this, "Type what to track first", Toast.LENGTH_SHORT).show()
            return
        }
        startTracking(description)
    }

    /** Repeatedly screenshots the screen and draws a live-updating box around [description] via
     *  Moondream detect(). Not real-time — each cycle needs a fresh image encode, ~15-20s on this
     *  hardware for the local 0.5B model, faster against the cloud API. */
    private fun startTracking(description: String) {
        addBoxOverlay()
        trackButton.text = "■ Stop"
        liveJob = scope.launch {
            val prefs = AppPrefs(this@FloatingButtonService)
            val client = MoondreamClient(prefs.moondreamApiKey(), prefs.moondreamEndpoint())
            while (isActive) {
                val service = GroqAccessibilityService.instance
                if (service == null) {
                    withContext(Dispatchers.Main) { boxView?.setStatus("Enable accessibility first") }
                    delay(2000)
                    continue
                }
                val base64Png = service.captureScreenshotBase64()
                if (base64Png == null) {
                    withContext(Dispatchers.Main) { boxView?.setStatus("screenshot failed, retrying…") }
                    delay(1000)
                    continue
                }
                withContext(Dispatchers.Main) { boxView?.setStatus("detecting \"$description\"…") }
                try {
                    val box = withContext(Dispatchers.IO) { client.detect(base64Png, description) }
                    withContext(Dispatchers.Main) {
                        if (box == null) boxView?.setBox(null, "\"$description\" not found")
                        else boxView?.setBox(box, description)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "live detect failed", e)
                    withContext(Dispatchers.Main) { boxView?.setBox(null, "error: ${e.message}") }
                }
            }
        }
    }

    private fun stopTracking() {
        liveJob?.cancel()
        liveJob = null
        if (::trackButton.isInitialized) trackButton.text = "▭ Track"
        removeBoxOverlay()
    }

    private fun addBoxOverlay() {
        if (boxView != null) return
        val view = BoxOverlayView(this)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            bubbleOverlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.START }
        windowManager.addView(view, lp)
        boxView = view
    }

    private fun removeBoxOverlay() {
        boxView?.let { if (::windowManager.isInitialized) runCatching { windowManager.removeView(it) } }
        boxView = null
    }

    private fun bubbleOverlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun onLongPress() {
        stopSelf()
    }

    private fun onTap() {
        hideResult()
        bubble.text = "…"
        scope.launch {
            // Never let a network hiccup or unexpected null crash the whole overlay process —
            // that showed up as a "GroqBot keeps stopping" loop before this was caught here.
            val result = try {
                readScreen()
            } catch (e: Exception) {
                Log.e(TAG, "read_screen failed", e)
                "Something went wrong reading the screen: ${e.message}"
            }
            withContext(Dispatchers.Main) {
                bubble.text = "👁"
                showResult(result)
            }
            postResultNotification(result)
        }
    }

    // ---- vision call ----------------------------------------------------------

    private suspend fun readScreen(): String {
        val service = GroqAccessibilityService.instance
            ?: return "Accessibility service isn't enabled — open GroqBot and tap \"Enable accessibility\"."
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return "Reading the screen needs Android 11 or newer."
        }
        val base64Png = service.captureScreenshotBase64()
            ?: return "Couldn't capture the screen just now."
        val prefs = AppPrefs(this)
        val provider = prefs.provider
        val apiKey = prefs.apiKey(provider)
        if (apiKey.isBlank()) return "Set your ${provider.label} API key in GroqBot first."
        val client = LlmClient(provider.baseUrl, apiKey, provider.visionModel)
        val messages = JSONArray().put(
            JSONObject().put("role", "user").put(
                "content",
                JSONArray()
                    .put(JSONObject().put("type", "text").put("text", "Briefly describe what's currently on screen: the app, key UI elements/buttons, and any readable text."))
                    .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:image/png;base64,$base64Png"))),
            )
        )
        return try {
            val response = client.chat(messages, JSONArray())
            response.optString("content", "").ifBlank { "(vision model returned nothing)" }
        } catch (e: Exception) {
            Log.e(TAG, "vision call failed", e)
            "Couldn't reach ${provider.label}: ${e.message}"
        }
    }

    private fun postResultNotification(text: String) {
        val notification = NotificationCompat.Builder(this, RESULT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("What's on screen")
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .build()
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(RESULT_NOTIF_ID, notification)
    }

    // ---- notifications ----------------------------------------------------------

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "GroqBot overlay", NotificationManager.IMPORTANCE_MIN)
        )
        nm.createNotificationChannel(
            NotificationChannel(RESULT_CHANNEL_ID, "Screen reads", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun foregroundNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, FloatingButtonService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("GroqBot screen-reader overlay")
            .setContentText("Tap the floating eye to describe the screen. Long-press it (or tap Stop) to remove.")
            .addAction(0, "Stop", stopIntent)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .build()
    }
}
