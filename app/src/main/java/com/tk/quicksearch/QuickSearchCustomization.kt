package com.tk.quicksearch

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * v7.33: 上游 AliasParser / AliasValidator / AliasHandler / TriggerPreferences 的轻量本地移植。
 * 支持自定义前缀/后缀别名（定向引擎或分区）与结果触发词（输入即置顶直达），
 * SharedPreferences JSON 存储；纯本地、零 Compose / Coroutines / token。
 */
object QuickSearchCustomization {

    private const val PREF = "lumetro_qs_customization"
    private const val KEY_ALIASES = "aliases"
    private const val KEY_TRIGGERS = "triggers"
    private val writeLock = Any()

    data class Alias(val code: String, val target: String, val suffix: Boolean = false)
    data class Trigger(val action: String, val words: List<String>, val title: String = "")

    private val builtInSectionAliases = mapOf(
        "app" to "APP", "apps" to "APP", "应用" to "APP",
        "shortcut" to "SHORTCUT", "快捷" to "SHORTCUT",
        "setting" to "SETTING", "settings" to "SETTING", "设置" to "SETTING",
        "contact" to "CONTACT", "contacts" to "CONTACT", "联系人" to "CONTACT",
        "file" to "FILE", "files" to "FILE", "文件" to "FILE",
        "event" to "EVENT", "calendar" to "EVENT", "日历" to "EVENT",
        "note" to "NOTE", "notes" to "NOTE", "笔记" to "NOTE",
        "bookmark" to "BOOKMARK", "bookmarks" to "BOOKMARK", "书签" to "BOOKMARK",
        "remind" to "REMINDER", "reminder" to "REMINDER", "提醒" to "REMINDER",
        "notif" to "NOTIF", "notification" to "NOTIF", "通知" to "NOTIF",
        "tool" to "TOOL", "tools" to "TOOL", "工具" to "TOOL",
        "web" to "WEB", "网页" to "WEB",
    )

    @JvmStatic
    fun listAliases(context: Context): List<Alias> {
        val raw = runCatching {
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_ALIASES, "[]").orEmpty()
        }.getOrDefault("[]")
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<Alias>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(Alias(o.optString("code"), o.optString("target"), o.optBoolean("suffix")))
            }
            out
        }.getOrDefault(emptyList())
    }

    @JvmStatic
    fun addAlias(context: Context, rawCode: String, rawTarget: String, suffix: Boolean): Boolean {
        val code = rawCode.trim().lowercase(Locale.ROOT).replace(Regex("""\s+"""), "")
        val target = rawTarget.trim()
        if (code.isEmpty() || target.isEmpty() || !code.matches(Regex("[a-z0-9\\u4e00-\\u9fa5_-]{1,20}"))) return false
        synchronized(writeLock) {
            val items = listAliases(context).filterNot { it.code.equals(code, true) && it.suffix == suffix } +
                Alias(code, target, suffix)
            saveAliases(context, items)
        }
        return true
    }

    @JvmStatic
    fun removeAlias(context: Context, code: String, suffix: Boolean) {
        synchronized(writeLock) {
            saveAliases(context, listAliases(context).filterNot { it.code.equals(code, true) && it.suffix == suffix })
        }
    }

    private fun saveAliases(context: Context, items: List<Alias>) {
        val arr = JSONArray()
        for (a in items) {
            val o = JSONObject()
            o.put("code", a.code); o.put("target", a.target); o.put("suffix", a.suffix)
            arr.put(o)
        }
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY_ALIASES, arr.toString()).apply()
    }

    @JvmStatic
    fun listTriggers(context: Context): List<Trigger> {
        val raw = runCatching {
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_TRIGGERS, "[]").orEmpty()
        }.getOrDefault("[]")
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<Trigger>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val words = ArrayList<String>()
                val w = o.optJSONArray("words")
                if (w != null) for (j in 0 until w.length()) words.add(w.optString(j))
                out.add(Trigger(o.optString("action"), words, o.optString("title")))
            }
            out
        }.getOrDefault(emptyList())
    }

    @JvmStatic
    fun setTrigger(context: Context, action: String, title: String, rawWords: String) {
        val words = rawWords.split(',', '，', ';', '；')
            .map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.distinct().take(8)
        synchronized(writeLock) {
            val items = listTriggers(context).filterNot { it.action == action }.toMutableList()
            if (words.isNotEmpty()) items.add(Trigger(action, words, title))
            val arr = JSONArray()
            for (t in items) {
                val o = JSONObject()
                o.put("action", t.action); o.put("title", t.title)
                val w = JSONArray(); for (word in t.words) w.put(word)
                o.put("words", w)
                arr.put(o)
            }
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(KEY_TRIGGERS, arr.toString()).apply()
        }
    }

    /** v7.38: 命中触发词时返回完整配置，供「快捷直达」行展示绑定目标。 */
    @JvmStatic
    fun matchTriggerEntry(context: Context, q: String): Trigger? {
        val key = q.trim().lowercase(Locale.ROOT)
        if (key.isEmpty()) return null
        return listTriggers(context).firstOrNull { key in it.words }
    }

    @JvmStatic
    fun matchTrigger(context: Context, q: String): String? = matchTriggerEntry(context, q)?.action

    /**
     * 移植自上游 AliasParser.detectPrefixAlias / detectSuffixAlias：
     * 前缀别名需空格分隔，后缀别名需行尾（或尾随空格）。
     * 返回 Pair(去掉别名的查询, 定向目标 "SECTION:xxx" 或 "ENGINE:xxx")。
     */
    @JvmStatic
    fun resolveAlias(context: Context, raw: String): Pair<String, String?> {
        val q = raw.trim()
        if (q.isEmpty()) return q to null
        val custom = listAliases(context)
        // 后缀别名（含尾随空格）
        val trimmed = q.trimEnd()
        val lastSpace = trimmed.lastIndexOf(' ')
        if (lastSpace > 0) {
            val suffix = trimmed.substring(lastSpace + 1).lowercase(Locale.ROOT)
            val rest = trimmed.substring(0, lastSpace).trim()
            if (rest.isNotEmpty()) {
                val hit: String? = custom.firstOrNull { it.suffix && it.code == suffix }?.target
                    ?: QuickSearchSources.engineAliasTarget(suffix)
                if (hit != null) return rest to hit
            }
        }
        // 前缀别名
        val firstSpace = q.indexOf(' ')
        if (firstSpace > 0) {
            val prefix = q.substring(0, firstSpace).lowercase(Locale.ROOT)
            val rest = q.substring(firstSpace + 1).trim()
            val builtIn = builtInSectionAliases[prefix]
            if (builtIn != null) return rest to "SECTION:$builtIn"
            val customHit = custom.firstOrNull { !it.suffix && it.code == prefix }
            if (customHit != null) {
                val target = customHit.target
                val normalized = if (target.contains(":")) target
                    else if (target.startsWith("engine:")) "ENGINE:" + target.removePrefix("engine:")
                    else "SECTION:" + target.uppercase(Locale.ROOT)
                return rest to normalized
            }
            val engine = QuickSearchSources.engineAliasTarget(prefix)
            if (engine != null) return rest to engine
        }
        return q to null
    }
}
