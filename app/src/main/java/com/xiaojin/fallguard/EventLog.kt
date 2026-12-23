package com.xiaojin.fallguard

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** 最近的跌倒 / 报警记录，最多保留 30 条。 */
object EventLog {
    private const val PREF = "fall_guard_events"
    private const val MAX = 30
    private const val KEY = "events"

    data class Event(val time: Long, val title: String, val detail: String)

    fun add(context: Context, title: String, detail: String) {
        val prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val list = load(prefs).toMutableList()
        list.add(0, Event(System.currentTimeMillis(), title, detail))
        while (list.size > MAX) list.removeAt(list.size - 1)
        val arr = JSONArray()
        for (e in list) {
            arr.put(JSONObject().put("time", e.time).put("title", e.title).put("detail", e.detail))
        }
        prefs.edit().putString(KEY, arr.toString()).apply()
    }

    fun recent(context: Context, limit: Int = 6): List<Event> {
        val prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        return load(prefs).take(limit)
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().remove(KEY).apply()
    }

    private fun load(prefs: android.content.SharedPreferences): List<Event> {
        val raw = prefs.getString(KEY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<Event>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    Event(
                        obj.optLong("time"),
                        obj.optString("title"),
                        obj.optString("detail")
                    )
                )
            }
            list
        } catch (e: Exception) {
            emptyList()
        }
    }
}
