package com.tk.quicksearch

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.tk.quicksearch.reminders.ReminderNaturalLanguageParser
import com.tk.quicksearch.search.models.ReminderInfo
import com.tk.quicksearch.search.utils.FuzzyMatcher
import com.tk.quicksearch.shared.time.ScheduleRepeat
import com.tk.quicksearch.shared.time.ScheduleRepeatUnit
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * v7.33: 上游 ReminderNaturalLanguageParser / NaturalLanguageScheduleParser / ReminderRepository /
 * ReminderScheduler 的轻量本地移植。用 SharedPreferences JSON 替代 Room / Flow / Glance，
 * 中文时间表达转换 + AlarmManager 本地通知；纯本地、零 Compose / Room / token。
 */
object QuickSearchReminders {

    private const val PREF = "lumetro_qs_reminders"
    private const val KEY_ITEMS = "items"
    private const val MAX_REMINDERS = 200
    private const val CHANNEL_ID = "lumetro_qs_reminders"
    private const val NOTIFY_ID_BASE = 8_400_000
    private const val REQ_BASE = 940_000
    private val writeLock = Any()
    private val ISO_DATE = DateTimeFormatter.ISO_LOCAL_DATE

    data class Reminder(
        val id: Long,
        val title: String,
        val date: String,
        val timeMinutes: Int?,
        val done: Boolean = false,
        val repeatInterval: Int = 1,
        val repeatUnit: String? = null,
    ) {
        val info: ReminderInfo
            get() = ReminderInfo(
                reminderId = id,
                title = title,
                date = runCatching { LocalDate.parse(date, ISO_DATE) }.getOrDefault(LocalDate.now()),
                timeMinutes = timeMinutes,
                isDone = done,
                repeat = repeatInterval(repeatInterval, repeatUnit),
            )
    }

    private data class Segment(val start: Int, val end: Int, val en: String)

    private val weekdayMap = mapOf(
        "一" to "Monday", "二" to "Tuesday", "三" to "Wednesday", "四" to "Thursday",
        "五" to "Friday", "六" to "Saturday", "日" to "Sunday", "天" to "Sunday",
    )
    private val monthMap = mapOf(
        1 to "January", 2 to "February", 3 to "March", 4 to "April", 5 to "May", 6 to "June",
        7 to "July", 8 to "August", 9 to "September", 10 to "October", 11 to "November", 12 to "December",
    )

    /** v7.38: 中文数字（含阿拉伯数字），仅在时间上下文中替换，不误伤「下周三」等。 */
    private const val NUM = """[零〇一二两三四五六七八九十百千\d]+"""

    private fun parseNumber(s: String): Int? {
        val t = s.trim()
        if (t.isEmpty()) return null
        if (t.all { it.isDigit() }) return t.toIntOrNull()
        var total = 0
        var section = 0
        var cur = 0
        for (ch in t) {
            val d = when (ch) {
                '零', '〇' -> 0
                '一' -> 1
                '二', '两' -> 2
                '三' -> 3
                '四' -> 4
                '五' -> 5
                '六' -> 6
                '七' -> 7
                '八' -> 8
                '九' -> 9
                else -> -1
            }
            if (d >= 0) { cur = d; continue }
            when (ch) {
                '十' -> { section += (if (cur == 0) 1 else cur) * 10; cur = 0 }
                '百' -> { section += (if (cur == 0) 1 else cur) * 100; cur = 0 }
                '千' -> { total += section + (if (cur == 0) 1 else cur) * 1000; section = 0; cur = 0 }
                else -> return null
            }
        }
        val n = total + section + cur
        return if (n > 0 && n <= 10000) n else null
    }

    private val cnRules: List<Pair<Regex, (MatchResult) -> String>> = listOf(
        Regex("""每天|每日""") to { "daily" },
        Regex("""每(?:周|星期)([一二三四五六日天])""") to { "every " + (weekdayMap[it.groupValues[1]] ?: "Monday") },
        Regex("""每($NUM)\s*(天|日|周|星期|个月|月|年)""") to { m ->
            val n = parseNumber(m.groupValues[1])?.coerceAtLeast(1) ?: 1
            "every $n " + when (m.groupValues[2]) {
                "天", "日" -> "days"
                "周", "星期" -> "weeks"
                "个月", "月" -> "months"
                else -> "years"
            }
        },
        Regex("""每周|每星期""") to { "weekly" },
        Regex("""每月""") to { "monthly" },
        Regex("""每年""") to { "yearly" },
        Regex("""大后天""") to { "in 3 days" },
        Regex("""后天""") to { "in 2 days" },
        Regex("""明天""") to { "tomorrow" },
        Regex("""今天""") to { "today" },
        Regex("""昨天""") to { "yesterday" },
        Regex("""($NUM)\s*月\s*($NUM)\s*[日号]""") to { m ->
            val mo = parseNumber(m.groupValues[1]) ?: 1
            val day = parseNumber(m.groupValues[2]) ?: 1
            "${monthMap[mo] ?: "January"} $day"
        },
        Regex("""下?(?:周|星期)([一二三四五六日天])""") to { m ->
            val wd = weekdayMap[m.groupValues[1]] ?: "Monday"
            if (m.value.startsWith("下")) "next $wd" else wd
        },
        // 上午/下午/晚上 3点(半|15分) / 3:30，支持中文数字
        Regex("""(凌晨|上午|中午|下午|晚上|傍晚)?\s*($NUM)\s*[:：]\s*($NUM)""") to { m ->
            val period = m.groupValues[1]
            var h = parseNumber(m.groupValues[2]) ?: 0
            val min = parseNumber(m.groupValues[3]) ?: 0
            if ((period == "下午" || period == "傍晚") && h < 12) h += 12
            "at ${h.coerceIn(0, 23)}:${min.coerceIn(0, 59).toString().padStart(2, '0')}"
        },
        Regex("""(凌晨|上午|中午|下午|晚上|傍晚)?\s*($NUM)\s*点(半|($NUM)\s*分?)?""") to { m ->
            val period = m.groupValues[1]
            var h = parseNumber(m.groupValues[2]) ?: 0
            val min = when {
                m.groupValues[3] == "半" -> 30
                m.groupValues[4].isNotEmpty() -> parseNumber(m.groupValues[4]) ?: 0
                else -> 0
            }
            if ((period == "下午" || period == "傍晚") && h < 12) h += 12
            "at ${h.coerceIn(0, 23)}:${min.coerceIn(0, 59).toString().padStart(2, '0')}"
        },
        Regex("""半小时(?:后|之后)?""") to { "in 30 minutes" },
        Regex("""一刻钟?(?:后|之后)?""") to { "in 15 minutes" },
        Regex("""($NUM)\s*(?:个)?(分钟|小时|天|周|星期|个月|月|年)(?:后|之后|以内|内)?""") to { m ->
            val n = parseNumber(m.groupValues[1]) ?: 1
            "in $n " + when (m.groupValues[2]) {
                "分钟" -> "minutes"
                "小时" -> "hours"
                "天" -> "days"
                "周", "星期" -> "weeks"
                "个月", "月" -> "months"
                else -> "years"
            }
        },
    )

    /** 中文时间表达 → 英文调度串，同时从中文原文移除时间片段得到干净标题。 */
    private fun translate(raw: String): Pair<String, String>? {
        val segments = ArrayList<Segment>()
        for ((regex, replacer) in cnRules) {
            for (m in regex.findAll(raw)) {
                val s = m.range.first
                val e = m.range.last + 1
                if (segments.any { s < it.end && it.start < e }) continue
                segments.add(Segment(s, e, replacer(m)))
            }
        }
        if (segments.isEmpty()) {
            val direct = runCatching { ReminderNaturalLanguageParser.parse(raw) }.getOrNull()
            return if (direct == null) null else raw.trim() to raw.trim()
        }
        segments.sortBy { it.start }
        val en = StringBuilder()
        val titleCn = StringBuilder()
        var pos = 0
        for (seg in segments) {
            en.append(raw.substring(pos, seg.start)).append(' ').append(seg.en).append(' ')
            titleCn.append(raw.substring(pos, seg.start))
            pos = seg.end
        }
        en.append(raw.substring(pos))
        titleCn.append(raw.substring(pos))
        return en.toString().trim() to cleanTitle(titleCn.toString())
    }

    /** 去掉「提醒我 / 记得 / 帮我」等口语壳，避免把动词当提醒标题。 */
    private fun cleanTitle(s: String): String {
        var t = s.replace(Regex("""\s+"""), " ").trim()
        t = t.replace(Regex("""^(?:请|帮我|麻烦)?\s*(?:记得|别忘了|不要忘了)?\s*"""), "")
        t = t.replace(Regex("""(?:提醒我一下|提醒我|提醒一下|提醒|一下)$"""), "")
        t = t.replace(Regex("""^(?:提醒我|提醒|记得|别忘了)\s*"""), "")
        return t.trim(' ', '，', ',', '。', '：', ':')
    }

    @JvmStatic
    fun parse(raw: String, now: Instant = Instant.now(), zoneId: ZoneId = ZoneId.systemDefault()): Reminder? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val (en, cnTitle) = translate(text) ?: return null
        val enClean = en.replace(Regex("""[\u4e00-\u9fa5]+"""), " ")
            .replace(Regex("""\s+"""), " ").trim()
        val schedule = runCatching {
            ReminderNaturalLanguageParser.parse(enClean.ifEmpty { en }, now, zoneId)
        }.getOrNull() ?: return null
        val due = schedule.date.atStartOfDay(zoneId)
        val timeMinutes = schedule.time?.let { it.hour * 60 + it.minute }
        val title = cnTitle.ifBlank { schedule.title.ifBlank { "提醒" } }
        val rep = schedule.repeat
        return Reminder(
            id = System.currentTimeMillis(),
            title = title,
            date = due.toLocalDate().format(ISO_DATE),
            timeMinutes = timeMinutes,
            repeatInterval = rep?.interval ?: 1,
            repeatUnit = rep?.unit?.name?.lowercase(Locale.ROOT),
        )
    }

    private fun repeatInterval(interval: Int, unitName: String?): ScheduleRepeat? {
        val unit = runCatching { ScheduleRepeatUnit.valueOf(unitName?.uppercase(Locale.ROOT) ?: "") }.getOrNull()
            ?: return null
        return ScheduleRepeat(interval.coerceAtLeast(1), unit)
    }

    @JvmStatic
    fun list(context: Context): List<Reminder> {
        val raw = runCatching {
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_ITEMS, "[]").orEmpty()
        }.getOrDefault("[]")
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<Reminder>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val tm = if (o.isNull("timeMinutes")) null else o.optInt("timeMinutes")
                out.add(Reminder(
                    id = o.optLong("id"),
                    title = o.optString("title").orEmpty(),
                    date = o.optString("date").orEmpty(),
                    timeMinutes = tm,
                    done = o.optBoolean("done", false),
                    repeatInterval = o.optInt("repeatInterval", 1),
                    repeatUnit = if (o.isNull("repeatUnit")) null else o.optString("repeatUnit"),
                ))
            }
            out.sortedWith(compareBy<Reminder> { it.done }.thenBy { it.date }.thenBy { it.timeMinutes ?: 540 })
        }.getOrDefault(emptyList())
    }

    private fun save(context: Context, items: List<Reminder>) {
        val arr = JSONArray()
        for (r in items) {
            val o = JSONObject()
            o.put("id", r.id)
            o.put("title", r.title)
            o.put("date", r.date)
            if (r.timeMinutes == null) o.put("timeMinutes", JSONObject.NULL) else o.put("timeMinutes", r.timeMinutes)
            o.put("done", r.done)
            o.put("repeatInterval", r.repeatInterval)
            if (r.repeatUnit == null) o.put("repeatUnit", JSONObject.NULL) else o.put("repeatUnit", r.repeatUnit)
            arr.put(o)
        }
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY_ITEMS, arr.toString()).apply()
    }

    @JvmStatic
    fun add(context: Context, rawText: String): Reminder? {
        val parsed = parse(rawText) ?: return null
        synchronized(writeLock) {
            save(context, (list(context) + parsed).take(MAX_REMINDERS))
        }
        schedule(context, parsed)
        return parsed
    }

    @JvmStatic
    fun toggleDone(context: Context, id: Long): Boolean {
        var updated: Reminder? = null
        synchronized(writeLock) {
            val items = list(context).map {
                if (it.id != id) it else {
                    val next = it.copy(done = !it.done)
                    updated = next
                    next
                }
            }
            save(context, items)
        }
        val r = updated
        if (r != null) {
            if (r.done) cancel(context, r.id) else schedule(context, r)
        }
        return r != null
    }

    @JvmStatic
    fun remove(context: Context, id: Long) {
        synchronized(writeLock) { save(context, list(context).filterNot { it.id == id }) }
        cancel(context, id)
    }

    @JvmStatic
    fun get(context: Context, id: Long): Reminder? = list(context).firstOrNull { it.id == id }

    @JvmStatic
    fun suggestions(context: Context, limit: Int = 5): List<Reminder> =
        list(context).filterNot { it.done }.take(limit.coerceIn(1, 30))

    @JvmStatic
    fun query(context: Context, q: String, limit: Int = 8): List<Reminder> {
        val query = q.trim()
        if (query.isEmpty()) return emptyList()
        val ql = query.lowercase(Locale.ROOT)
        return list(context).filter { r ->
            r.title.lowercase(Locale.ROOT).contains(ql) ||
                FuzzyMatcher.score(r.title.lowercase(Locale.ROOT), ql) >= 70
        }.take(limit.coerceIn(1, 30))
    }

    @JvmStatic
    fun formatSubtitle(r: Reminder): String {
        val date = runCatching { LocalDate.parse(r.date, ISO_DATE) }.getOrNull() ?: return r.date
        val today = LocalDate.now()
        val day = when (date) {
            today -> "今天"
            today.plusDays(1) -> "明天"
            today.plusDays(2) -> "后天"
            today.minusDays(1) -> "昨天"
            else -> "${date.monthValue}月${date.dayOfMonth}日"
        }
        val time = r.timeMinutes?.let { "${it / 60}:${(it % 60).toString().padStart(2, '0')}" } ?: "全天"
        val rep = r.repeatUnit?.let { " · 重复" } ?: ""
        return (if (r.done) "已完成 · " else "") + day + " " + time + rep
    }

    /** AlarmManager 定时 + 本地通知，走系统时钟，不发任何模型请求。 */
    @JvmStatic
    fun schedule(context: Context, r: Reminder) {
        if (r.done) return
        val info = r.info
        val due = info.dueMillis
        val now = System.currentTimeMillis()
        if (due <= now) return
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            context, (REQ_BASE + (r.id % 100000)).toInt(),
            Intent(context, QuickSearchReminderReceiver::class.java).apply {
                putExtra(QuickSearchReminderReceiver.EXTRA_ID, r.id)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        runCatching {
            if (Build.VERSION.SDK_INT >= 31 && context.checkSelfPermission(android.Manifest.permission.SCHEDULE_EXACT_ALARM) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, due, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, due, pi)
        }.onFailure { runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, due, pi) } }
    }

    @JvmStatic
    fun cancel(context: Context, id: Long) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            context, (REQ_BASE + (id % 100000)).toInt(),
            Intent(context, QuickSearchReminderReceiver::class.java),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        if (pi != null) {
            runCatching { am.cancel(pi) }
            pi.cancel()
        }
    }

    @JvmStatic
    fun postNotification(context: Context, r: Reminder) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CHANNEL_ID, "Quick Search 提醒", NotificationManager.IMPORTANCE_HIGH)
            ch.description = "本地自然语言提醒"
            nm.createNotificationChannel(ch)
        }
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val pi = PendingIntent.getActivity(
            context, (NOTIFY_ID_BASE + (r.id % 100000)).toInt(), launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("提醒：" + r.title)
            .setContentText(formatSubtitle(r))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        runCatching { nm.notify((NOTIFY_ID_BASE + (r.id % 100000)).toInt(), n) }
    }
}

/** 系统时钟到点回调，仅发本地通知，不唤醒任何 AI 后端。 */
class QuickSearchReminderReceiver : BroadcastReceiver() {
    companion object {
        const val EXTRA_ID = "lumetro_qs_reminder_id"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra(EXTRA_ID, -1L)
        if (id <= 0) return
        val r = QuickSearchReminders.get(context, id) ?: return
        if (r.done) return
        QuickSearchReminders.postNotification(context, r)
    }
}
