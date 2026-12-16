package org.logdroid.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal val severityLevels = listOf("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL")

internal fun levelsFrom(minimum: String) =
    if (minimum in severityLevels) severityLevels.dropWhile { it != minimum }.toSet() else emptySet()

internal class ViewerPreferences(context: Context) {
    private val values = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)

    fun get(key: String): String = values.getString(key, null) ?: when (key) {
        "theme" -> if (!values.contains("dark")) "system" else if (values.getBoolean("dark", true)) "dark" else "light"
        "scrollbar" -> "auto"
        "indicator" -> "bar"
        "autoUpdate" -> "on"
        else -> ""
    }

    fun set(key: String, value: String) {
        values.edit().putString(key, value).apply()
    }

    fun profiles(): Map<String, Filters> = try {
        val profiles = JSONObject(get("profiles").ifEmpty { "{}" })
        profiles.keys().asSequence().mapNotNull { name ->
            val filter = profiles.optJSONObject(name) ?: return@mapNotNull null
            val exclusions = filter.optJSONObject("messageExclusions") ?: JSONObject()
            name to Filters(filter.optString("contains"),
                exclusions.keys().asSequence().associateWith { exclusions.optBoolean(it) },
                filter.strings("levels"), filter.strings("included"),
                filter.strings("excluded"), filter.strings("excludedLevels"))
        }.toMap()
    } catch (_: JSONException) {
        emptyMap()
    }

    fun saveProfiles(profiles: Map<String, Filters>) {
        val json = JSONObject()
        profiles.forEach { (name, filters) ->
            json.put(name, JSONObject()
                .put("contains", filters.contains)
                .put("messageExclusions", JSONObject(filters.messageExclusions))
                .put("levels", JSONArray(filters.levels))
                .put("included", JSONArray(filters.included))
                .put("excluded", JSONArray(filters.excluded))
                .put("excludedLevels", JSONArray(filters.excludedLevels)))
        }
        set("profiles", json.toString())
    }

    private fun JSONObject.strings(key: String): Set<String> {
        val array = optJSONArray(key) ?: return emptySet()
        return (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotEmpty) }.toSet()
    }
}
