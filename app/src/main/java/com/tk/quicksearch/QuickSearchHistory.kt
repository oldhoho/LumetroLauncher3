package com.tk.quicksearch

import android.content.Context
import org.json.JSONObject
import java.util.Locale

/**
 * v7.31: 本地搜索历史（查询词 + 最近打开结果），复刻上游 SearchHistoryPreferences
 * 的「最多 15 条、去重前置、可单删/清空」语义；纯本地，零 Compose / Room / token。
 */
object QuickSearchHistory {

    private const val PREF = "lumetro_qs_history"
    private const val KEY_QUERIES = "queries"
    private const val KEY_OPENED = "opened"
    private const val MAX_QUERIES = 15
    private const val MAX_OPENED = 30
    private val writeLock = Any()
    // v7.37: 授权类无冒号动作不再写入/回显「最近打开」，避免旧授权条目复活误导用户
    private val excludedActions = setOf("notifperm", "notifclear")

    data class OpenedEntry(
        val title: String,
        val subtitle: String,
        val action: String,
        val kind: String,
    )

    @JvmStatic
    fun recentQueries(context: Context, limit: Int = MAX_QUERIES): List<String> {
        val raw = runCatching {
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_QUERIES, "[]").orEmpty()
        }.getOrDefault("[]")
        return runCatching {
            val arr = org.json.JSONArray(raw)
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val s = arr.optString(i).trim()
                if (s.isNotEmpty()) out.add(s)
            }
            out.take(limit.coerceIn(1, MAX_QUERIES))
        }.getOrDefault(emptyList())
    }

    @JvmStatic
    fun recordQuery(context: Context, raw: String) {
        val q = raw.trim()
        if (q.isEmpty()) return
        synchronized(writeLock) {
            val items = recentQueries(context).toMutableList()
            items.removeAll { it.equals(q, ignoreCase = true) }
            items.add(0, q)
            saveStrings(context, KEY_QUERIES, items.take(MAX_QUERIES))
        }
    }

    @JvmStatic
    fun deleteQuery(context: Context, q: String) {
        synchronized(writeLock) {
            saveStrings(context, KEY_QUERIES,
                recentQueries(context).filterNot { it.equals(q, ignoreCase = true) })
        }
    }

    @JvmStatic
    fun clearQueries(context: Context) {
        synchronized(writeLock) { saveStrings(context, KEY_QUERIES, emptyList()) }
    }

    @JvmStatic
    fun recentOpened(context: Context, limit: Int = MAX_OPENED): List<OpenedEntry> {
        val raw = runCatching {
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_OPENED, "[]").orEmpty()
        }.getOrDefault("[]")
        return runCatching {
            val arr = org.json.JSONArray(raw)
            val out = ArrayList<OpenedEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val action = o.optString("action").orEmpty()
                if (action.isEmpty() || action in excludedActions) continue
                out.add(OpenedEntry(
                    title = o.optString("title").orEmpty(),
                    subtitle = o.optString("subtitle").orEmpty(),
                    action = action,
                    kind = o.optString("kind").orEmpty(),
                ))
            }
            out.take(limit.coerceIn(1, MAX_OPENED))
        }.getOrDefault(emptyList())
    }

    @JvmStatic
    fun recordOpened(context: Context, title: String, subtitle: String, action: String, kind: String) {
        if (action.isEmpty() || action in excludedActions ||
            action.startsWith("copy:") || action.startsWith("history:")) return
        synchronized(writeLock) {
            val items = recentOpened(context).toMutableList()
            items.removeAll { it.action == action }
            items.add(0, OpenedEntry(title, subtitle, action, kind))
            val arr = org.json.JSONArray()
            for (e in items.take(MAX_OPENED)) {
                arr.put(JSONObject()
                    .put("title", e.title)
                    .put("subtitle", e.subtitle)
                    .put("action", e.action)
                    .put("kind", e.kind))
            }
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(KEY_OPENED, arr.toString()).apply()
        }
    }

    @JvmStatic
    fun deleteOpened(context: Context, action: String) {
        synchronized(writeLock) {
            val arr = org.json.JSONArray()
            for (e in recentOpened(context).filterNot { it.action == action }) {
                arr.put(JSONObject()
                    .put("title", e.title)
                    .put("subtitle", e.subtitle)
                    .put("action", e.action)
                    .put("kind", e.kind))
            }
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(KEY_OPENED, arr.toString()).apply()
        }
    }

    @JvmStatic
    fun clearOpened(context: Context) {
        synchronized(writeLock) {
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(KEY_OPENED, "[]").apply()
        }
    }

    @JvmStatic
    fun clearAll(context: Context) {
        synchronized(writeLock) {
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(KEY_QUERIES, "[]")
                .putString(KEY_OPENED, "[]").apply()
        }
    }

    /** 有输入时：历史查询词参与匹配（权重高于普通数据源）。 */
    @JvmStatic
    fun matchQueries(context: Context, raw: String, limit: Int = 8): List<String> {
        val q = raw.trim()
        if (q.isEmpty()) return emptyList()
        val lower = q.lowercase(Locale.ROOT)
        return recentQueries(context).filter { it.lowercase(Locale.ROOT).contains(lower) }.take(limit)
    }

    private fun saveStrings(context: Context, key: String, items: List<String>) {
        val arr = org.json.JSONArray()
        for (s in items) arr.put(s)
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(key, arr.toString()).apply()
    }
}
