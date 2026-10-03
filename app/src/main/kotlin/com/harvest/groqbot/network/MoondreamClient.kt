package com.harvest.groqbot.network

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.io.IOException
import java.util.concurrent.TimeUnit

private val JSON = "application/json".toMediaType()

/** Default cloud endpoint. Point [MoondreamClient] at "http://127.0.0.1:3475" instead to use the
 *  on-device server in moondream-server/ (see its README) — same request/response shape, no key
 *  needed, no network round-trip. */
const val MOONDREAM_CLOUD_ENDPOINT = "https://api.moondream.ai/v1"

/**
 * Moondream's "point"/"caption"/"query" endpoints, cloud or local (see [MOONDREAM_CLOUD_ENDPOINT]).
 * point() locates a described object and returns its normalized (0..1) center coordinate —
 * purpose-built for GUI tap-targeting, unlike asking a general chat model to guess pixel
 * coordinates. caption()/query() describe or answer questions about the whole image.
 */
class MoondreamClient(
    private val apiKey: String,
    private val endpoint: String = MOONDREAM_CLOUD_ENDPOINT,
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun post(path: String, body: JSONObject): JSONObject {
        // Raw-byte body (not String.toRequestBody) — the String overload auto-appends
        // "; charset=utf-8" to the Content-Type when the MediaType carries none, and the
        // local moondream-server (moondream/server.py) does an exact-string check for
        // "application/json", so the charset suffix makes it 400 every request.
        val requestBuilder = Request.Builder()
            .url("$endpoint$path")
            .post(body.toString().toByteArray(StandardCharsets.UTF_8).toRequestBody(JSON))
        if (apiKey.isNotBlank()) requestBuilder.addHeader("X-Moondream-Auth", apiKey)
        http.newCall(requestBuilder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("Moondream ${response.code}: ${text.take(300)}")
            }
            return JSONObject(text)
        }
    }

    /** Returns the normalized (x, y) center of [objectDescription] in the image, or null if Moondream found nothing. */
    fun point(base64Png: String, objectDescription: String): Pair<Double, Double>? {
        val result = post(
            "/point",
            JSONObject().apply {
                put("model", "moondream3.1-9B-A2B")
                put("image_url", "data:image/png;base64,$base64Png")
                put("object", objectDescription)
            },
        )
        val points = result.optJSONArray("points") ?: return null
        if (points.length() == 0) return null
        val p = points.getJSONObject(0)
        return p.getDouble("x") to p.getDouble("y")
    }

    /** Describes the whole image in one short sentence-ish caption. */
    fun caption(base64Png: String): String {
        val result = post(
            "/caption",
            JSONObject().apply {
                put("image_url", "data:image/png;base64,$base64Png")
                put("length", "normal")
            },
        )
        return result.optString("caption", "")
    }

    /** Answers a free-form [question] about the image. */
    fun query(base64Png: String, question: String): String {
        val result = post(
            "/query",
            JSONObject().apply {
                put("image_url", "data:image/png;base64,$base64Png")
                put("question", question)
            },
        )
        return result.optString("answer", "")
    }

    /** Normalized (0..1) bounding box of the first match for [objectDescription], or null if none found. */
    fun detect(base64Png: String, objectDescription: String): DetectedBox? {
        val result = post(
            "/detect",
            JSONObject().apply {
                put("image_url", "data:image/png;base64,$base64Png")
                put("object", objectDescription)
            },
        )
        val objects = result.optJSONArray("objects") ?: return null
        if (objects.length() == 0) return null
        val o = objects.getJSONObject(0)
        return DetectedBox(o.getDouble("x_min"), o.getDouble("y_min"), o.getDouble("x_max"), o.getDouble("y_max"))
    }
}

/** Normalized (0..1) bounding box, left/top/right/bottom. */
data class DetectedBox(val xMin: Double, val yMin: Double, val xMax: Double, val yMax: Double)
