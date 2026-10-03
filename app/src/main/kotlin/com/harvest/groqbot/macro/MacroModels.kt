package com.harvest.groqbot.macro

import org.json.JSONArray
import org.json.JSONObject

/** One recorded action. [delayMs] is the pause to wait before firing this step, captured from the gap between real user events. */
data class Step(
    val type: String, // "tap" | "long_tap" | "text" | "swipe" | "global"
    val x: Int = 0,
    val y: Int = 0,
    val text: String = "",
    val delayMs: Long = 0,
    // "swipe" only: the finger's end point (x,y is the start point).
    val x2: Int = 0,
    val y2: Int = 0,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("type", type)
        put("x", x)
        put("y", y)
        put("text", text)
        put("delayMs", delayMs)
        put("x2", x2)
        put("y2", y2)
    }

    companion object {
        fun fromJson(o: JSONObject) = Step(
            type = o.getString("type"),
            x = o.optInt("x", 0),
            y = o.optInt("y", 0),
            text = o.optString("text", ""),
            delayMs = o.optLong("delayMs", 0),
            x2 = o.optInt("x2", 0),
            y2 = o.optInt("y2", 0),
        )
    }
}

data class Macro(
    val name: String,
    val steps: List<Step>,
    val createdAt: Long = System.currentTimeMillis(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("createdAt", createdAt)
        put("steps", JSONArray(steps.map { it.toJson() }))
    }

    companion object {
        fun fromJson(o: JSONObject): Macro {
            val stepsArr = o.getJSONArray("steps")
            val steps = (0 until stepsArr.length()).map { Step.fromJson(stepsArr.getJSONObject(it)) }
            return Macro(o.getString("name"), steps, o.optLong("createdAt", 0))
        }
    }
}
