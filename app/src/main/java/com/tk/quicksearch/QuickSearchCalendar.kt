package com.tk.quicksearch

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import android.text.format.DateFormat
import com.tk.quicksearch.search.models.CalendarEventInfo
import com.tk.quicksearch.search.utils.FuzzyMatcher
import com.tk.quicksearch.search.utils.SearchTextNormalizer
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Date
import java.util.Locale

/**
 * v7.31: 轻量日历检索，复刻上游 CalendarRepository 的 Instances 查询窗口、
 * 全天 UTC 午夜归一、多日历去重与「未来优先」排序；零 Compose / Room。
 */
object QuickSearchCalendar {

    private const val MAX_CANDIDATES = 1500
    private const val DAY_MILLIS = 24L * 60L * 60L * 1000L
    private const val YEAR_MILLIS = 365L * DAY_MILLIS

    @JvmStatic
    fun hasPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    @JvmStatic
    fun query(context: Context, rawQuery: String, limit: Int = 12): List<CalendarEventInfo> {
        val q = rawQuery.trim()
        if (q.isEmpty() || !hasPermission(context) || limit <= 0) return emptyList()

        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val todayStart = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            .atStartOfDay(zone).toInstant().toEpochMilli()
        val windowStart = todayStart - DAY_MILLIS
        val windowEnd = now + YEAR_MILLIS
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .appendPath(windowStart.toString())
            .appendPath(windowEnd.toString())
            .build()
        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
        )

        val qNorm = SearchTextNormalizer.normalizeForSearch(q)
        val qLower = q.lowercase(Locale.ROOT)
        val hasCjk = q.any { it.code >= 0x4E00 }
        val locale = Locale.ROOT
        val utcMidnightCache = HashMap<Long, Long>()
        val seen = HashSet<String>()
        val matched = ArrayList<Pair<Int, CalendarEventInfo>>()

        runCatching {
            context.contentResolver.query(
                uri, projection, null, null,
                "${CalendarContract.Instances.BEGIN} ASC",
            )?.use { cur ->
                val iId = cur.getColumnIndex(CalendarContract.Instances.EVENT_ID)
                val iTitle = cur.getColumnIndex(CalendarContract.Instances.TITLE)
                val iBegin = cur.getColumnIndex(CalendarContract.Instances.BEGIN)
                val iEnd = cur.getColumnIndex(CalendarContract.Instances.END)
                val iAllDay = cur.getColumnIndex(CalendarContract.Instances.ALL_DAY)
                if (iId < 0 || iTitle < 0 || iBegin < 0 || iEnd < 0 || iAllDay < 0) return@use
                var scanned = 0
                while (cur.moveToNext() && scanned < MAX_CANDIDATES) {
                    scanned++
                    val rawTitle = cur.getString(iTitle)?.trim().orEmpty()
                    if (rawTitle.isEmpty()) continue
                    val allDay = cur.getInt(iAllDay) == 1
                    val begin = cur.getLong(iBegin)
                    val start = if (allDay) utcMidnightToLocal(begin, zone, utcMidnightCache) else begin
                    val key = rawTitle.lowercase(locale) + "@" + start
                    if (!seen.add(key)) continue
                    val score = if (hasCjk) {
                        if (rawTitle.contains(q, ignoreCase = true)) 100 else 0
                    } else {
                        FuzzyMatcher.score(
                            qNorm,
                            SearchTextNormalizer.normalizeForSearch(rawTitle),
                        ).takeIf { it > 0 } ?: if (rawTitle.lowercase(locale).contains(qLower)) 60 else 0
                    }
                    if (score == 0) continue
                    val endRaw = cur.getLong(iEnd)
                    val end = if (allDay) utcMidnightToLocal(endRaw, zone, utcMidnightCache) else endRaw
                    matched.add(score to CalendarEventInfo(
                        eventId = cur.getLong(iId),
                        title = rawTitle,
                        startMillis = start,
                        endMillis = end,
                        allDay = allDay,
                    ))
                }
            }
        }.onFailure { return emptyList() }

        // 未来事件优先（按开始时间升序），过去事件按开始时间降序；同侧内按匹配分降序。
        matched.sortWith(compareBy<Pair<Int, CalendarEventInfo>> {
            if (it.second.startMillis >= now) 0 else 1
        }.thenBy {
            if (it.second.startMillis >= now) it.second.startMillis else -it.second.startMillis
        }.thenByDescending { it.first })
        return matched.take(limit).map { it.second }
    }

    /** Android 全天事件以 UTC 午夜存储，归一到设备本地午夜，避免跨时区日期偏移一天。 */
    private fun utcMidnightToLocal(
        raw: Long,
        zone: ZoneId,
        cache: MutableMap<Long, Long>,
    ): Long = cache.getOrPut(raw) {
        Instant.ofEpochMilli(raw).atZone(ZoneOffset.UTC).toLocalDate()
            .atStartOfDay(zone).toInstant().toEpochMilli()
    }

    @JvmStatic
    fun formatSubtitle(context: Context, event: CalendarEventInfo): String {
        val dateText = SimpleDateFormat("M月d日 E", Locale.CHINESE).format(Date(event.startMillis))
        if (event.allDay) return "$dateText · 全天"
        val tf = DateFormat.getTimeFormat(context)
        val start = tf.format(Date(event.startMillis))
        val end = tf.format(Date(event.endMillis))
        val rel = when {
            event.startMillis <= System.currentTimeMillis() &&
                System.currentTimeMillis() <= event.endMillis -> " · 进行中"
            event.startMillis > System.currentTimeMillis() -> " · 即将开始"
            else -> ""
        }
        return "$dateText $start–$end$rel"
    }
}
