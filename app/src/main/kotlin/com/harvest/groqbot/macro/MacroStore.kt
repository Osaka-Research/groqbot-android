package com.harvest.groqbot.macro

import android.content.Context
import org.json.JSONArray
import java.io.File

/** Flat JSON-array file in app-private storage — no DB needed for a handful of macros. */
class MacroStore(context: Context) {
    private val file = File(context.filesDir, "macros.json")

    @Synchronized
    fun all(): List<Macro> {
        if (!file.exists()) return emptyList()
        val arr = JSONArray(file.readText())
        return (0 until arr.length()).map { Macro.fromJson(arr.getJSONObject(it)) }
    }

    fun find(name: String): Macro? =
        all().firstOrNull { it.name.equals(name, ignoreCase = true) }

    @Synchronized
    fun save(macro: Macro) {
        val existing = all().filterNot { it.name.equals(macro.name, ignoreCase = true) }
        val updated = existing + macro
        file.writeText(JSONArray(updated.map { it.toJson() }).toString())
    }

    /** Ships a few global-action macros out of the box — no recording needed, they work on any screen size. */
    @Synchronized
    fun seedDefaultsIfEmpty() {
        if (file.exists()) return
        val defaults = listOf(
            Macro("go home", listOf(Step("global", text = "home"))),
            Macro("go back", listOf(Step("global", text = "back"))),
            Macro("recent apps", listOf(Step("global", text = "recents"))),
            Macro("show notifications", listOf(Step("global", text = "notifications"))),
        )
        file.writeText(JSONArray(defaults.map { it.toJson() }).toString())
    }

    @Synchronized
    fun delete(name: String): Boolean {
        val existing = all()
        val updated = existing.filterNot { it.name.equals(name, ignoreCase = true) }
        if (updated.size == existing.size) return false
        file.writeText(JSONArray(updated.map { it.toJson() }).toString())
        return true
    }
}
