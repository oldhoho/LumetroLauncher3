package com.tk.quicksearch

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.service.notification.StatusBarNotification
import com.tk.quicksearch.search.utils.FuzzyMatcher
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v7.33: 上游 NotificationHistoryStore / NotificationHistoryEntry / NotificationHistoryAccess
 * 的轻量本地移植。用 SharedPreferences 有界日志替代 Room / Flow，由共享通知监听服务写入；
 * 纯本地、零 Compose / Room / token。
 */
object QuickSearchNotificationHistory {

    private const val PREF = "lumetro_qs_notif_history"
    private const val KEY_ITEMS = "items"
    private const val MAX_ENTRIES = 300
    private val writeLock = Any()

    data class Entry(
        val key: String,
        val packageName: String,
        val appName: String,
        val title: String,
        val text: String,
        val postTime: Long,
    )

    /** v7.35: Secure/Global 双读取 + ComponentName 精确解析，避免手工拼串漏判。 */
    @JvmStatic
    fun isEnabled(context: Context): Boolean {
        val suffix = QuickSearchNotifListener::class.java.simpleName
        val raws = listOfNotNull(
            runCatching { Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners") }.getOrNull(),
            runCatching { Settings.Global.getString(context.contentResolver, "enabled_notification_listeners") }.getOrNull(),
        )
        return raws.any { raw ->
            raw.replace(":", ";").split(";").any { token ->
                val cn = runCatching { android.content.ComponentName.unflattenFromString(token.trim()) }.getOrNull()
                cn != null && cn.packageName == context.packageName && cn.className.endsWith(suffix)
            }
        }
    }

    @JvmStatic
    var lastOpenError: String? = null

    @JvmStatic
    var lastOpenHint: String? = null

    @JvmStatic
    var lastRecordError: String? = null

    @JvmStatic
    fun count(context: Context): Int = list(context).size

    @JvmStatic
    fun suggestions(context: Context, limit: Int = 3): List<Entry> = list(context).take(limit.coerceIn(1, 10))

    /**
     * v7.34: 部分机型/ROM 不支持 ACTION_NOTIFICATION_LISTENER_SETTINGS，
     * 逐级回退到应用通知设置 / 应用详情，并给出明确引导，不再静默失败。
     */
    @JvmStatic
    fun openSettings(context: Context): Boolean {
        lastOpenError = null
        lastOpenHint = null
        val steps = listOf(
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS) to "请在「通知使用权」中开启 Lumetro",
            Intent("android.settings.NOTIFICATION_LISTENER_SETTINGS") to "请在「通知使用权」中开启 Lumetro",
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName) to
                "请在「通知 → 通知使用权」中开启 Lumetro",
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.parse("package:" + context.packageName)) to
                "请在「通知 → 通知使用权」中开启 Lumetro",
        )
        var firstErr: String? = null
        for ((intent, hint) in steps) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                lastOpenHint = hint
                return true
            } catch (t: Throwable) {
                if (firstErr == null) firstErr = t.javaClass.simpleName + ": " + (t.message?.take(60).orEmpty())
            }
        }
        lastOpenError = "系统未找到通知授权页（$firstErr），请在设置 → 应用 → Lumetro → 通知使用权中开启"
        return false
    }

    @JvmStatic
    fun list(context: Context): List<Entry> {
        val raw = runCatching {
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_ITEMS, "[]").orEmpty()
        }.getOrDefault("[]")
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<Entry>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(Entry(
                    key = o.optString("key"),
                    packageName = o.optString("pkg"),
                    appName = o.optString("app"),
                    title = o.optString("title"),
                    text = o.optString("text"),
                    postTime = o.optLong("time"),
                ))
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun save(context: Context, items: List<Entry>) {
        val arr = JSONArray()
        for (e in items.take(MAX_ENTRIES)) {
            val o = JSONObject()
            o.put("key", e.key)
            o.put("pkg", e.packageName)
            o.put("app", e.appName)
            o.put("title", e.title)
            o.put("text", e.text)
            o.put("time", e.postTime)
            arr.put(o)
        }
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY_ITEMS, arr.toString()).apply()
    }

    @JvmStatic
    fun record(context: Context, sbn: StatusBarNotification) {
        val pkg = sbn.packageName ?: return
        if (pkg == context.packageName) return
        val extras = sbn.notification?.extras ?: return
        val title = (extras.getCharSequence(android.app.Notification.EXTRA_TITLE)
            ?: extras.getCharSequence(android.app.Notification.EXTRA_CONVERSATION_TITLE)
            ?: extras.getCharSequence("android.title.big"))?.toString().orEmpty()
        val text = (extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(android.app.Notification.EXTRA_TEXT)
            ?: extras.getCharSequence(android.app.Notification.EXTRA_SUMMARY_TEXT))?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        val appName = runCatching {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
        val entry = Entry(
            key = sbn.key.orEmpty(),
            packageName = pkg,
            appName = appName,
            title = title.trim().take(160),
            text = text.trim().take(400),
            postTime = if (sbn.postTime > 0) sbn.postTime else System.currentTimeMillis(),
        )
        synchronized(writeLock) {
            val prev = list(context).filterNot { it.key == entry.key && it.postTime == entry.postTime }
            save(context, listOf(entry) + prev)
        }
    }

    @JvmStatic
    fun query(context: Context, q: String, limit: Int = 8): List<Entry> {
        val query = q.trim()
        if (query.isEmpty()) return emptyList()
        val ql = query.lowercase(Locale.ROOT)
        return list(context).filter { e ->
            e.title.lowercase(Locale.ROOT).contains(ql) ||
                e.text.lowercase(Locale.ROOT).contains(ql) ||
                e.appName.lowercase(Locale.ROOT).contains(ql) ||
                FuzzyMatcher.score(e.title.lowercase(Locale.ROOT), ql) >= 75
        }.take(limit.coerceIn(1, 30))
    }

    @JvmStatic
    fun formatSubtitle(e: Entry): String {
        val fmt = SimpleDateFormat("M月d日 HH:mm", Locale.CHINA)
        val whenStr = runCatching { fmt.format(Date(e.postTime)) }.getOrDefault("")
        val body = e.text.replace(Regex("""\s+"""), " ").trim().take(80)
        return listOfNotNull(e.appName.ifBlank { null }, whenStr.ifBlank { null }, body.ifBlank { null })
            .joinToString(" · ")
    }

    @JvmStatic
    fun clearAll(context: Context) {
        synchronized(writeLock) {
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().remove(KEY_ITEMS).apply()
        }
    }
}

/** 共享通知监听服务：捕获通知正文供「全局」tab 检索，只写本地 SP，不上传、不发模型。 */
class QuickSearchNotifListener : android.service.notification.NotificationListenerService() {
    companion object {
        /** v7.38: 服务实际绑定标记（区别于系统设置里的开关读数）。 */
        @Volatile
        @JvmStatic
        var bound: Boolean = false
    }

    override fun onListenerConnected() {
        bound = true
        // 绑定成功时补录状态栏当前活跃通知，避免授权前的通知完全空白
        runCatching {
            for (sbn in activeNotifications) {
                QuickSearchNotificationHistory.record(applicationContext, sbn)
            }
        }
    }

    override fun onListenerDisconnected() {
        bound = false
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        bound = true
        runCatching { QuickSearchNotificationHistory.record(applicationContext, sbn) }
            .onFailure { QuickSearchNotificationHistory.lastRecordError = it.message?.take(80) }
    }
}
