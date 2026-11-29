package com.keyz.andromeda

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * My themes: named snapshots of how the home screen looks (wallpaper, colours, apps row, icons, top bar, clock),
 * kept in one preference as JSON. Using one writes those settings back; a setting the snapshot didn't have (it was
 * at its default then) goes back to its default.
 */
internal object Themes {
    private const val KEY = "saved_themes"

    /** The look settings a theme holds. Not apps, layout of the row, or anything about the TV itself. */
    val LOOK = listOf(
        "theme", "glass", "glass_style", "glass_hue", "app_anim", "top_align", "top_bar",
        "wp_dark", "wp_light", "wp_every", "video_stream",
        "icon_style", "colour_icons", "icon_pack", "icon_lookalike", "icon_borrow", "tile_back", "row_fade", "row_size", "row_gap", "row_align", "row_height", "names",
        "clock_style", "clock_size",
    )

    fun names(prefs: SharedPreferences): List<String> = all(prefs).map { it.optString("name") }

    fun save(prefs: SharedPreferences, name: String) {
        val values = JSONObject()
        val now = prefs.all
        for (k in LOOK) {
            when (val v = now[k]) {
                is String -> values.put(k, JSONObject().put("s", v))
                is Boolean -> values.put(k, JSONObject().put("b", v))
                is Int -> values.put(k, JSONObject().put("i", v))
                is Long -> values.put(k, JSONObject().put("l", v))
                is Float -> values.put(k, JSONObject().put("f", v.toDouble()))
                is Set<*> -> values.put(k, JSONObject().put("t", JSONArray(v.filterIsInstance<String>())))
            }
        }
        val list = all(prefs).filter { it.optString("name") != name } + JSONObject().put("name", name).put("values", values)
        prefs.edit().putString(KEY, JSONArray(list).toString()).apply()
    }

    /** Writes [name]'s settings back. False when there is no such theme. */
    fun use(prefs: SharedPreferences, name: String): Boolean {
        val values = all(prefs).firstOrNull { it.optString("name") == name }?.optJSONObject("values") ?: return false
        val edit = prefs.edit()
        for (k in LOOK) {
            val v = values.optJSONObject(k)
            when {
                v == null -> edit.remove(k)
                v.has("s") -> edit.putString(k, v.getString("s"))
                v.has("b") -> edit.putBoolean(k, v.getBoolean("b"))
                v.has("i") -> edit.putInt(k, v.getInt("i"))
                v.has("l") -> edit.putLong(k, v.getLong("l"))
                v.has("f") -> edit.putFloat(k, v.getDouble("f").toFloat())
                v.has("t") -> v.getJSONArray("t").let { a -> edit.putStringSet(k, (0 until a.length()).map { a.getString(it) }.toSet()) }
            }
        }
        edit.apply()
        return true
    }

    fun delete(prefs: SharedPreferences, name: String) {
        prefs.edit().putString(KEY, JSONArray(all(prefs).filter { it.optString("name") != name }).toString()).apply()
    }

    private fun all(prefs: SharedPreferences): List<JSONObject> = try {
        val a = JSONArray(prefs.getString(KEY, null) ?: "[]")
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }.filter { it.optString("name").isNotBlank() }
    } catch (_: Exception) { emptyList() }
}
