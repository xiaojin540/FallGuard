package com.xiaojin.fallguard

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

data class Contact(val name: String, val phone: String)

enum class Sensitivity(val key: String, val label: String) {
    LOW("low", "低（更少误报）"),
    MEDIUM("medium", "中（推荐）"),
    HIGH("high", "高（更灵敏）");

    companion object {
        fun fromKey(key: String?): Sensitivity = entries.firstOrNull { it.key == key } ?: MEDIUM
    }
}

/** 所有设置都用 SharedPreferences 保存，简单可靠。 */
object AppSettings {
    private const val PREF = "fall_guard_settings"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun isGuardEnabled(context: Context): Boolean =
        prefs(context).getBoolean("guard_enabled", false)

    fun setGuardEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("guard_enabled", enabled).apply()
    }

    fun sensitivity(context: Context): Sensitivity =
        Sensitivity.fromKey(prefs(context).getString("sensitivity", null))

    fun setSensitivity(context: Context, level: Sensitivity) {
        prefs(context).edit().putString("sensitivity", level.key).apply()
    }

    fun countdownSeconds(context: Context): Int =
        prefs(context).getInt("countdown_seconds", 15).coerceIn(5, 60)

    fun setCountdownSeconds(context: Context, seconds: Int) {
        prefs(context).edit().putInt("countdown_seconds", seconds).apply()
    }

    fun contacts(context: Context): List<Contact> {
        val raw = prefs(context).getString("contacts", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<Contact>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(Contact(obj.optString("name"), obj.optString("phone")))
            }
            list
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveContacts(context: Context, contacts: List<Contact>) {
        val arr = JSONArray()
        for (c in contacts) {
            arr.put(JSONObject().put("name", c.name).put("phone", c.phone))
        }
        prefs(context).edit().putString("contacts", arr.toString()).apply()
    }
}
