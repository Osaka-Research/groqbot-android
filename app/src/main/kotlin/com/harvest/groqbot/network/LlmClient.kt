package com.harvest.groqbot.network

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

private val JSON = "application/json".toMediaType()

/**
 * Thin client for any OpenAI-style chat/tool-calling endpoint (Groq, MiniMax's
 * chatcompletion_v2, etc. all speak this shape). Callers own the running [messages]
 * transcript (including any "tool" role results) — this class only makes one request/response
 * round trip. Run [chat] off the main thread; it blocks on the network call.
 */
class LlmClient(private val baseUrl: String, private val apiKey: String, private val model: String) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()

    /** Returns the assistant "message" object from choices[0], which may carry tool_calls. Pass an empty [tools] array for a plain (non-tool-calling) request, e.g. a vision call. */
    fun chat(messages: JSONArray, tools: JSONArray): JSONObject {
        val body = JSONObject().apply {
            put("model", model)
            put("messages", messages)
            if (tools.length() > 0) {
                put("tools", tools)
                put("tool_choice", "auto")
            }
            put("temperature", 0.2)
        }

        val request = Request.Builder()
            .url(baseUrl)
            .addHeader("Authorization", "Bearer $apiKey")
            .post(body.toString().toRequestBody(JSON))
            .build()

        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("API ${response.code}: ${text.take(300)}")
            }
            val root = JSONObject(text)
            // MiniMax returns HTTP 200 even on failure — the real error lives in base_resp,
            // e.g. a bad model id or an unsupported image, and "choices" is simply absent then.
            val baseResp = root.optJSONObject("base_resp")
            if (baseResp != null && baseResp.optInt("status_code", 0) != 0) {
                throw IOException("MiniMax error ${baseResp.optInt("status_code")}: ${baseResp.optString("status_msg")}")
            }
            val choices = root.optJSONArray("choices")
                ?: throw IOException("Unexpected response (no choices): ${text.take(300)}")
            return choices.getJSONObject(0).getJSONObject("message")
        }
    }
}
