package com.harvest.groqbot.settings

import android.content.Context

enum class Provider(
    val id: String,
    val label: String,
    val baseUrl: String,
    val defaultModel: String,
    /** Separate vision-capable model, used only for the one-off read_screen tool call. */
    val visionModel: String,
    val bakedInKey: String = "",
) {
    GROQ("groq", "Groq", "https://api.groq.com/openai/v1/chat/completions", "llama-3.3-70b-versatile", visionModel = "qwen/qwen3.6-27b"),
    // MiniMax-Text-01/MiniMax-VL-01 are both superseded — MiniMax-M3 does text, tool-calling, and vision in one model.
    MINIMAX(
        "minimax", "MiniMax", "https://api.minimax.io/v1/text/chatcompletion_v2", "MiniMax-M3",
        visionModel = "MiniMax-M3",
        bakedInKey = "sk-cp-PJ72FX7wkULORU93TU05OASZnmWJ-Hk0q6-i3VVwmeXpkeCblaLwQ_-dqHTrOVQIeAxJyrAt9RuvLSVzPoCKNNt0DqGI6aOD12GDcTVWDBo8gl_C0gSHE1s",
    ),
}

/** Both providers speak the same OpenAI-style chat/tool-calling shape, so only base URL + model differ. */
class AppPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("groqbot_prefs", Context.MODE_PRIVATE)

    var provider: Provider
        get() = Provider.entries.firstOrNull { it.id == prefs.getString("provider", Provider.MINIMAX.id) } ?: Provider.MINIMAX
        set(value) = prefs.edit().putString("provider", value.id).apply()

    /** Falls back to [Provider.bakedInKey] (baked into this build) when nothing's been saved yet. */
    fun apiKey(provider: Provider = this.provider): String =
        prefs.getString("api_key_${provider.id}", null) ?: provider.bakedInKey

    fun setApiKey(provider: Provider, key: String) {
        prefs.edit().putString("api_key_${provider.id}", key).apply()
    }

    fun model(provider: Provider = this.provider): String =
        prefs.getString("model_${provider.id}", provider.defaultModel) ?: provider.defaultModel

    /** Separate from the chat providers above — used by find_and_tap/read_screen's Moondream calls. */
    fun moondreamApiKey(): String = prefs.getString("moondream_api_key", "") ?: ""

    fun setMoondreamApiKey(key: String) {
        prefs.edit().putString("moondream_api_key", key).apply()
    }

    /** Cloud by default; point at "http://127.0.0.1:3475" to use the on-device server instead
     *  (see moondream-server/ in the repo) — no key needed, no network round-trip. */
    fun moondreamEndpoint(): String =
        prefs.getString("moondream_endpoint", com.harvest.groqbot.network.MOONDREAM_CLOUD_ENDPOINT)
            ?: com.harvest.groqbot.network.MOONDREAM_CLOUD_ENDPOINT

    fun setMoondreamEndpoint(endpoint: String) {
        prefs.edit().putString("moondream_endpoint", endpoint).apply()
    }

    fun moondreamIsLocal(): Boolean = !moondreamEndpoint().contains("moondream.ai")
}
