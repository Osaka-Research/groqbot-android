package com.harvest.groqbot

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.harvest.groqbot.macro.Macro
import com.harvest.groqbot.macro.MacroStore
import com.harvest.groqbot.network.LlmClient
import com.harvest.groqbot.network.MoondreamClient
import com.harvest.groqbot.settings.AppPrefs
import com.harvest.groqbot.settings.Provider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "GroqBotMain"

private const val SYSTEM_PROMPT = """
You are GroqBot, an on-device Android assistant. You cannot see the screen or type by yourself —
your only power is calling tools that control a saved library of "macros": short recorded
sequences of taps/long-presses/text-entry that a human taught you by demonstrating them once.

Teaching flow: when the user wants to teach a new automation, call start_recording with a short
name. Tell them plainly to go perform the steps in whatever app they mean, then come back and say
"stop" (or similar) when done, which you handle by calling stop_recording. Never invent steps
yourself — you only ever replay what was actually recorded.

Running flow: when the user asks to do something that matches a saved macro (by name or a close
paraphrase), call run_macro. Use list_macros if you're unsure whether one exists, and ask the user
to teach it first if nothing matches — never claim you performed an action you didn't call a tool
for. Keep replies short and conversational.

App-opening flow: when the user asks to open/launch/switch to an app (e.g. "open termux"), call
open_app first — it's exact and instant when the app is a normal installed app. Only if open_app
fails to find it (e.g. it's a home-screen shortcut/widget or an icon buried in a folder), fall
back to orchestrating it yourself: call global_action("home"), then read_screen to see what's
actually on screen, swipe_screen (left/right to page between home screens, up for the app drawer)
if the target isn't visible yet, and once you can actually see it, call find_and_tap to tap it.
Loop read_screen/swipe_screen as needed — always look at the current screen before each tap or
swipe, never chain blind guesses.

Screen-reading flow: when the user asks what's on screen, to describe/read something visible, or
asks a question about the current screen, call read_screen (optionally with a specific question).
It screenshots the live screen and asks a vision model, so it always reflects what's actually
showing right now — never guess at screen content without calling it.

Tapping-by-description flow: when the user wants a specific on-screen element tapped without
having taught it as a macro (e.g. "tap the search icon"), call find_and_tap with a plain-language
description. Its coordinates come from a best-effort AI guess and can be wrong, so only use it for
low-stakes navigation — never for sending, paying, deleting, or anything else hard to undo. Tell
the user it's an estimate.
"""

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: AppPrefs
    private lateinit var macroStore: MacroStore
    private lateinit var chatLog: TextView
    private lateinit var chatScroll: ScrollView
    private lateinit var chatInput: EditText
    private lateinit var apiKeyInput: EditText
    private lateinit var moondreamKeyInput: EditText
    private lateinit var moondreamEndpointInput: EditText
    private lateinit var recordingBanner: TextView
    private lateinit var providerGroqButton: Button
    private lateinit var providerMiniMaxButton: Button
    private lateinit var quickRecordButton: Button
    private lateinit var overlayButton: Button

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val messages = JSONArray()
    private var pendingRecordingName: String? = null
    private var pendingQuickRecordingName: String? = null
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = AppPrefs(this)
        macroStore = MacroStore(this)
        macroStore.seedDefaultsIfEmpty()

        chatLog = findViewById(R.id.chatLog)
        chatScroll = findViewById(R.id.chatScroll)
        chatInput = findViewById(R.id.chatInput)
        apiKeyInput = findViewById(R.id.apiKeyInput)
        moondreamKeyInput = findViewById(R.id.moondreamKeyInput)
        moondreamEndpointInput = findViewById(R.id.moondreamEndpointInput)
        recordingBanner = findViewById(R.id.recordingBanner)
        providerGroqButton = findViewById(R.id.providerGroqButton)
        providerMiniMaxButton = findViewById(R.id.providerMiniMaxButton)
        quickRecordButton = findViewById(R.id.quickRecordButton)
        overlayButton = findViewById(R.id.overlayButton)

        apiKeyInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        moondreamKeyInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        moondreamKeyInput.setText(prefs.moondreamApiKey())
        moondreamEndpointInput.setText(prefs.moondreamEndpoint())

        providerGroqButton.setOnClickListener { selectProvider(Provider.GROQ) }
        providerMiniMaxButton.setOnClickListener { selectProvider(Provider.MINIMAX) }
        selectProvider(prefs.provider)

        findViewById<Button>(R.id.saveKeyButton).setOnClickListener {
            prefs.setApiKey(prefs.provider, apiKeyInput.text.toString().trim())
            Toast.makeText(this, "Saved for ${prefs.provider.label}", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.saveMoondreamKeyButton).setOnClickListener {
            prefs.setMoondreamApiKey(moondreamKeyInput.text.toString().trim())
            Toast.makeText(this, "Saved Moondream key", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.saveMoondreamEndpointButton).setOnClickListener {
            val endpoint = moondreamEndpointInput.text.toString().trim()
                .ifBlank { com.harvest.groqbot.network.MOONDREAM_CLOUD_ENDPOINT }
                .trimEnd('/')
            prefs.setMoondreamEndpoint(endpoint)
            moondreamEndpointInput.setText(endpoint)
            Toast.makeText(this, "Saved Moondream endpoint", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.accessibilityButton).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.macrosButton).setOnClickListener { showMacrosDialog() }

        findViewById<Button>(R.id.sendButton).setOnClickListener { onSend() }

        quickRecordButton.setOnClickListener { onQuickRecordClicked() }
        updateQuickButtonLabel()

        overlayButton.setOnClickListener { onOverlayButtonClicked() }
        updateOverlayButtonLabel()

        messages.put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT.trim()))
        appendChat("GroqBot", "Hi! Enable accessibility above. I already know go home / go back / recent apps / show notifications — try one, or teach me a new one: \"teach me a macro called open camera\".")
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.coroutineContext.cancelChildren()
    }

    override fun onResume() {
        super.onResume()
        updateOverlayButtonLabel()
    }

    // ---- screen-read overlay --------------------------------------------------
    // A floating button (drawn over every app) that screenshots the screen on tap and speaks/
    // notifies what a vision model sees. Lives in FloatingButtonService, independent of this
    // activity, so it works while GroqBot itself is backgrounded.

    private fun onOverlayButtonClicked() {
        if (FloatingButtonService.isRunning) {
            stopService(Intent(this, FloatingButtonService::class.java))
            updateOverlayButtonLabel()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Allow \"display over other apps\" for GroqBot, then tap again", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:$packageName")))
            return
        }
        startForegroundService(Intent(this, FloatingButtonService::class.java))
        updateOverlayButtonLabel()
    }

    private fun updateOverlayButtonLabel() {
        overlayButton.text = if (FloatingButtonService.isRunning) "👁 Stop overlay" else "👁 Screen-read overlay"
    }

    // ---- quick record -------------------------------------------------------
    // Tap prompts for a name and starts recording taps/long-presses/text anywhere on screen;
    // tap again stops and saves it under that name. Saved macros pile up in the "Macros" list,
    // where tapping one plays it.

    private fun onQuickRecordClicked() {
        val name = pendingQuickRecordingName
        if (name != null) stopQuickRecording(name) else promptNameThenRecord()
    }

    private fun promptNameThenRecord() {
        if (GroqAccessibilityService.instance == null) {
            Toast.makeText(this, "Enable accessibility first", Toast.LENGTH_SHORT).show()
            return
        }
        val suggested = "macro ${macroStore.all().size + 1}"
        val input = EditText(this).apply {
            setText(suggested)
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("Name this macro")
            .setView(input)
            .setPositiveButton("Start recording") { _, _ ->
                startQuickRecording(input.text.toString().trim().ifBlank { suggested })
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startQuickRecording(name: String) {
        val service = GroqAccessibilityService.instance ?: return
        service.startRecording()
        pendingQuickRecordingName = name
        recordingBanner.text = "Recording \"$name\"… perform the steps, then tap the button again"
        recordingBanner.visibility = android.view.View.VISIBLE
        updateQuickButtonLabel()
    }

    private fun stopQuickRecording(name: String) {
        val service = GroqAccessibilityService.instance
        pendingQuickRecordingName = null
        recordingBanner.visibility = android.view.View.GONE
        if (service == null) {
            Toast.makeText(this, "Accessibility service disconnected — nothing saved", Toast.LENGTH_SHORT).show()
            updateQuickButtonLabel()
            return
        }
        val steps = service.stopRecording()
        if (steps.isEmpty()) {
            Toast.makeText(this, "No actions captured", Toast.LENGTH_SHORT).show()
        } else {
            macroStore.save(Macro(name, steps))
            Toast.makeText(this, "Saved \"$name\" (${steps.size} steps)", Toast.LENGTH_SHORT).show()
        }
        updateQuickButtonLabel()
    }

    private fun updateQuickButtonLabel() {
        quickRecordButton.text = pendingQuickRecordingName?.let { "■ Stop recording \"$it\"" } ?: "● Record macro"
    }

    /**
     * Replay dispatches gestures onto whatever window is topmost — if GroqBot itself stays in
     * front, taps land on its own chat UI instead of the target app. So this backgrounds GroqBot
     * first (revealing whatever app was open before it), waits for that switch to settle, plays
     * the macro there, then brings GroqBot back to front.
     */
    private fun playMacro(macro: Macro, onDone: () -> Unit): Boolean {
        val service = GroqAccessibilityService.instance ?: return false
        scope.launch {
            withContext(Dispatchers.Main) { moveTaskToBack(true) }
            delay(700)
            service.playMacroAsync(macro.steps) {
                runOnUiThread {
                    startActivity(
                        Intent(this@MainActivity, MainActivity::class.java)
                            .setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    )
                    onDone()
                }
            }
        }
        return true
    }

    // ---- chat -------------------------------------------------------------

    private fun selectProvider(provider: Provider) {
        prefs.provider = provider
        apiKeyInput.setText(prefs.apiKey(provider))
        providerGroqButton.alpha = if (provider == Provider.GROQ) 1f else 0.5f
        providerMiniMaxButton.alpha = if (provider == Provider.MINIMAX) 1f else 0.5f
    }

    private fun onSend() {
        val text = chatInput.text.toString().trim()
        if (text.isEmpty() || busy) return
        if (prefs.apiKey().isBlank()) {
            Toast.makeText(this, "Enter your ${prefs.provider.label} API key first", Toast.LENGTH_SHORT).show()
            return
        }
        chatInput.setText("")
        appendChat("You", text)
        busy = true
        scope.launch {
            try {
                runTurn(text)
            } catch (e: Exception) {
                Log.e(TAG, "turn failed", e)
                withContext(Dispatchers.Main) { appendChat("GroqBot", "Error: ${e.message}") }
            } finally {
                busy = false
            }
        }
    }

    private suspend fun runTurn(userText: String) {
        messages.put(JSONObject().put("role", "user").put("content", userText))
        val provider = prefs.provider
        val client = LlmClient(provider.baseUrl, prefs.apiKey(provider), prefs.model(provider))

        // Enough rounds for an orchestrated hunt: home -> read_screen -> swipe -> read_screen -> find_and_tap, etc.
        repeat(12) {
            val response = client.chat(messages, toolDefinitions())
            messages.put(response)

            val toolCalls = response.optJSONArray("tool_calls")
            if (toolCalls == null || toolCalls.length() == 0) {
                val content = response.optString("content", "").ifBlank { "(no response)" }
                withContext(Dispatchers.Main) { appendChat("GroqBot", content) }
                return
            }

            for (i in 0 until toolCalls.length()) {
                val call = toolCalls.getJSONObject(i)
                val id = call.getString("id")
                val fn = call.getJSONObject("function")
                val name = fn.getString("name")
                val args = try { JSONObject(fn.optString("arguments", "{}")) } catch (e: Exception) { JSONObject() }
                val result = executeTool(name, args)
                messages.put(
                    JSONObject()
                        .put("role", "tool")
                        .put("tool_call_id", id)
                        .put("name", name)
                        .put("content", result)
                )
            }
        }
    }

    private suspend fun executeTool(name: String, args: JSONObject): String {
        Log.d(TAG, "executeTool: $name($args) accessibilityInstance=${GroqAccessibilityService.instance}")
        val result = executeToolInner(name, args)
        Log.d(TAG, "executeTool: $name -> $result")
        return result
    }

    private suspend fun executeToolInner(name: String, args: JSONObject): String = when (name) {
        "list_macros" -> {
            val names = macroStore.all().map { it.name }
            if (names.isEmpty()) "No macros saved yet." else "Saved macros: ${names.joinToString(", ")}"
        }
        "start_recording" -> {
            val macroName = args.optString("name").trim()
            val service = GroqAccessibilityService.instance
            when {
                macroName.isBlank() -> "Need a macro name to start recording."
                service == null -> "Accessibility service isn't enabled yet — tap \"Enable accessibility\" first."
                else -> withContext(Dispatchers.Main) {
                    service.startRecording()
                    pendingRecordingName = macroName
                    recordingBanner.text = "Recording \"$macroName\"… perform the steps, then tell me to stop."
                    recordingBanner.visibility = android.view.View.VISIBLE
                    "Recording started for \"$macroName\". Go perform the steps now, then say stop."
                }
            }
        }
        "stop_recording" -> {
            val service = GroqAccessibilityService.instance
            val name = pendingRecordingName
            when {
                name == null -> "Not currently recording anything."
                service == null -> "Accessibility service disconnected mid-recording — nothing saved."
                else -> {
                    val steps = service.stopRecording()
                    withContext(Dispatchers.Main) {
                        recordingBanner.visibility = android.view.View.GONE
                    }
                    pendingRecordingName = null
                    if (steps.isEmpty()) {
                        "No taps were captured, so I didn't save \"$name\"."
                    } else {
                        macroStore.save(Macro(name, steps))
                        "Saved \"$name\" with ${steps.size} steps."
                    }
                }
            }
        }
        "run_macro" -> {
            val macroName = args.optString("name").trim()
            val macro = macroStore.find(macroName)
            when {
                GroqAccessibilityService.instance == null -> "Accessibility service isn't enabled yet — tap \"Enable accessibility\" first."
                macro == null -> "No macro named \"$macroName\"."
                else -> {
                    withContext(Dispatchers.Main) {
                        playMacro(macro) { appendChat("GroqBot", "Finished running \"$macroName\".") }
                    }
                    "Running \"$macroName\" now (${macro.steps.size} steps) — switching to the app it was recorded in."
                }
            }
        }
        "delete_macro" -> {
            val macroName = args.optString("name").trim()
            if (macroStore.delete(macroName)) "Deleted \"$macroName\"." else "No macro named \"$macroName\"."
        }
        "open_app" -> openApp(args.optString("name"))
        "read_screen" -> readScreen(args.optString("question").trim())
        "find_and_tap" -> findAndTap(args.optString("description").trim())
        "global_action" -> {
            val service = GroqAccessibilityService.instance
            val actionName = args.optString("action").trim()
            when {
                service == null -> "Accessibility service isn't enabled yet — tap \"Enable accessibility\" first."
                actionName.isBlank() -> "Need an action: home, back, recents, notifications, or quick_settings."
                else -> if (service.globalActionByName(actionName)) "Did \"$actionName\"." else "Unknown or failed action \"$actionName\"."
            }
        }
        "swipe_screen" -> {
            val service = GroqAccessibilityService.instance
            val direction = args.optString("direction").trim().lowercase()
            when {
                service == null -> "Accessibility service isn't enabled yet — tap \"Enable accessibility\" first."
                direction !in setOf("left", "right", "up", "down") -> "Direction must be left, right, up, or down."
                else -> if (service.swipeDirection(direction)) "Swiped $direction." else "Swipe gesture failed."
            }
        }
        else -> "Unknown tool: $name"
    }

    /** Uses Moondream's vision-pointing API to locate a described element on screen, then taps its estimated center. */
    private suspend fun findAndTap(description: String): String {
        if (description.isBlank()) return "Need a description of what to tap."
        val service = GroqAccessibilityService.instance
            ?: return "Accessibility service isn't enabled yet — tap \"Enable accessibility\" first."
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
            return "This needs Android 11 or newer."
        }
        val apiKey = prefs.moondreamApiKey()
        val endpoint = prefs.moondreamEndpoint()
        if (apiKey.isBlank() && !prefs.moondreamIsLocal()) {
            return "Set a Moondream API key in GroqBot first (get a free one at moondream.ai), or point the Moondream endpoint at a local server."
        }
        val base64Png = service.captureScreenshotBase64() ?: return "Couldn't capture the screen just now."
        return try {
            val point = withContext(Dispatchers.IO) { MoondreamClient(apiKey, endpoint).point(base64Png, description) }
                ?: return "Moondream couldn't find \"$description\" on screen."
            val dm = resources.displayMetrics
            val x = (point.first * dm.widthPixels).toInt()
            val y = (point.second * dm.heightPixels).toInt()
            val ok = service.tapAtPoint(x, y)
            if (ok) "Tapped \"$description\" at ($x, $y) — this is an AI-estimated coordinate, so double-check it did the right thing."
            else "Found \"$description\" at ($x, $y) but the tap gesture itself failed."
        } catch (e: Exception) {
            "Moondream request failed: ${e.message}"
        }
    }

    /** Screenshots the current screen (accessibility service) and asks the provider's vision model to describe it or answer [question]. */
    private suspend fun readScreen(question: String): String {
        val service = GroqAccessibilityService.instance
            ?: return "Accessibility service isn't enabled yet — tap \"Enable accessibility\" first."
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
            return "Reading the screen needs Android 11 or newer — this device is older."
        }
        val base64Png = service.captureScreenshotBase64()
            ?: return "Couldn't capture the screen just now — try again."

        // A local Moondream server is on-device and free — prefer it over a cloud vision call
        // whenever one's configured (see moondream-server/ in the repo).
        if (prefs.moondreamIsLocal()) {
            return try {
                val moondream = MoondreamClient(prefs.moondreamApiKey(), prefs.moondreamEndpoint())
                withContext(Dispatchers.IO) {
                    if (question.isBlank()) moondream.caption(base64Png) else moondream.query(base64Png, question)
                }.ifBlank { "(local Moondream returned nothing)" }
            } catch (e: Exception) {
                "Local Moondream request failed: ${e.message}"
            }
        }

        val provider = prefs.provider
        val client = LlmClient(provider.baseUrl, prefs.apiKey(provider), provider.visionModel)
        val prompt = question.ifBlank { "Describe what's currently on screen: the app, key UI elements/buttons, and any readable text." }
        val visionMessages = JSONArray().put(
            JSONObject().put("role", "user").put(
                "content",
                JSONArray()
                    .put(JSONObject().put("type", "text").put("text", prompt))
                    .put(
                        JSONObject().put("type", "image_url").put(
                            "image_url",
                            JSONObject().put("url", "data:image/png;base64,$base64Png")
                        )
                    )
            )
        )
        val response = client.chat(visionMessages, JSONArray())
        return response.optString("content", "").ifBlank { "(vision model returned nothing)" }
    }

    /** Best-effort fuzzy match on installed launcher-app labels; opens the closest hit. */
    private fun openApp(query: String): String {
        val q = query.trim()
        if (q.isBlank()) return "Need an app name to open."
        val pm = packageManager
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
        val match = apps.firstOrNull { it.first.equals(q, ignoreCase = true) }
            ?: apps.firstOrNull { it.first.contains(q, ignoreCase = true) }
            ?: apps.firstOrNull { it.second.contains(q, ignoreCase = true) }
            ?: return "No installed app matches \"$q\"."
        val launchIntent = pm.getLaunchIntentForPackage(match.second)
            ?: return "Found \"${match.first}\" but it has no launchable activity."
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launchIntent)
        return "Opening \"${match.first}\"."
    }

    private fun toolDefinitions(): JSONArray {
        fun tool(name: String, description: String, params: JSONObject, required: List<String>) = JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", name)
                put("description", description)
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", params)
                    put("required", JSONArray(required))
                })
            })
        }

        val nameParam = JSONObject().put("name", JSONObject().apply {
            put("type", "string")
            put("description", "The macro's name, exactly as the user refers to it.")
        })

        return JSONArray().apply {
            put(tool("list_macros", "Lists every macro name currently saved on this device.", JSONObject(), emptyList()))
            put(tool("start_recording", "Begins recording a new macro under the given name. The user performs the steps by hand after this is called.", nameParam, listOf("name")))
            put(tool("stop_recording", "Stops the in-progress recording and saves it under the name given to start_recording.", JSONObject(), emptyList()))
            put(tool("run_macro", "Replays a previously saved macro by name.", nameParam, listOf("name")))
            put(tool("delete_macro", "Permanently deletes a saved macro by name.", nameParam, listOf("name")))
            put(tool("open_app", "Opens/launches an installed app by name (fuzzy-matched against its label), bringing it to the foreground. Not a macro — just an app switch.", nameParam, listOf("name")))
            put(
                tool(
                    "read_screen",
                    "Takes a screenshot of whatever is currently on screen and uses a vision model to describe it or answer a specific question about it. Use this whenever you need to know what's actually visible right now.",
                    JSONObject().put(
                        "question",
                        JSONObject().apply {
                            put("type", "string")
                            put("description", "Optional specific question about what's on screen. If omitted, gives a general description.")
                        },
                    ),
                    emptyList(),
                )
            )
            put(
                tool(
                    "find_and_tap",
                    "Finds a described UI element on the current screen (via Moondream's vision-pointing model) and taps its estimated center. Coordinates are AI-estimated and can be wrong — only use for low-stakes taps (navigation, opening things), never for anything destructive or irreversible like sending, paying, or deleting.",
                    JSONObject().put(
                        "description",
                        JSONObject().apply {
                            put("type", "string")
                            put("description", "Plain-language description of what to tap, e.g. \"the blue Send button\" or \"the search icon\".")
                        },
                    ),
                    listOf("description"),
                )
            )
            put(
                tool(
                    "global_action",
                    "Performs a system-wide navigation action. Use \"home\" to get to the home screen before hunting for an app icon.",
                    JSONObject().put(
                        "action",
                        JSONObject().apply {
                            put("type", "string")
                            put("description", "One of: home, back, recents, notifications, quick_settings.")
                        },
                    ),
                    listOf("action"),
                )
            )
            put(
                tool(
                    "swipe_screen",
                    "Swipes the whole screen in a direction — left/right to page between home screens, up to open the app drawer on most launchers, down for notifications. Pair with read_screen to see what each screen actually shows before deciding to tap or swipe again.",
                    JSONObject().put(
                        "direction",
                        JSONObject().apply {
                            put("type", "string")
                            put("description", "One of: left, right, up, down.")
                        },
                    ),
                    listOf("direction"),
                )
            )
        }
    }

    // ---- UI helpers ---------------------------------------------------------

    private fun appendChat(speaker: String, text: String) {
        chatLog.append("\n$speaker: $text\n")
        chatScroll.post { chatScroll.fullScroll(android.view.View.FOCUS_DOWN) }
    }

    private fun showMacrosDialog() {
        val macros = macroStore.all()
        if (macros.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Saved macros")
                .setMessage("No macros saved yet — tap \"Record macro\" to make one.")
                .setPositiveButton("Close", null)
                .show()
            return
        }
        val labels = macros.map { "${it.name} (${it.steps.size} steps)" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Tap a macro to play it")
            .setItems(labels) { _, which ->
                val macro = macros[which]
                if (playMacro(macro) { appendChat("GroqBot", "Finished playing \"${macro.name}\".") }) {
                    Toast.makeText(this, "Switching apps to play \"${macro.name}\"…", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Enable accessibility first", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("Delete a macro") { _, _ -> showDeleteMacroDialog() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showDeleteMacroDialog() {
        val macros = macroStore.all()
        val labels = macros.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Tap a macro to delete it")
            .setItems(labels) { _, which ->
                macroStore.delete(macros[which].name)
                Toast.makeText(this, "Deleted \"${macros[which].name}\"", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
