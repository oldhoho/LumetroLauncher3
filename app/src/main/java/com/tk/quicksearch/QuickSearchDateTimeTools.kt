package com.tk.quicksearch

import com.tk.quicksearch.tools.dateCalculator.DateCalculatorUtils
import com.tk.quicksearch.tools.setAlarm.SetAlarmHandler
import com.tk.quicksearch.tools.setAlarm.StartTimerHandler
import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale

/**
 * 中文习惯日期/时间即时工具 + 系统闹钟/计时器入口。
 * 复用 Quick Search 原项目 DateCalculatorUtils / SetAlarmHandler / StartTimerHandler（MIT），
 * 仅做中文表达转换与结果本地化；纯本地逻辑，不发模型、零 token。
 */
object QuickSearchDateTimeTools {

    private val enMonths = arrayOf(
        "", "January", "February", "March", "April", "May", "June",
        "July", "August", "September", "October", "November", "December"
    )
    private val zhWeekdays = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")

    private val zhDateRegex = Regex("""(\d{4})\s*年\s*(\d{1,2})\s*月\s*(\d{1,2})\s*[日号]?""")
    private val zhDateDiffRegex = Regex(
        """(\d{4})\s*年\s*(\d{1,2})\s*月\s*(\d{1,2})\s*[日号]?\s*(?:到|至|~|-)\s*(\d{4})\s*年\s*(\d{1,2})\s*月\s*(\d{1,2})\s*[日号]?"""
    )
    private val zhClockRegex = Regex(
        """^(上午|早上|凌晨|中午|下午|晚上|傍晚)?\s*(\d{1,2})\s*(?:[:：]|点|时)\s*(半|(\d{1,2})\s*分?)?\s*([ap]m)?$""",
        RegexOption.IGNORE_CASE
    )
    private val zhClockDiffRegex = Regex(
        """^(.+?)\s*(?:到|至|~|-)\s*(.+)$"""
    )
    private val zhRelativeDateRegex = Regex(
        """(\d+)\s*(年|个月|月|星期|周|天|日)\s*(前|之前|以后|后)?"""
    )
    private val zhRelativeTimeComboRegex = Regex(
        """(\d+)\s*(小时|钟头)\s*(\d+)\s*(分钟|分)\s*(前|之前|以后|后)?"""
    )
    private val zhRelativeTimeRegex = Regex(
        """(\d+)\s*(小时|钟头|分钟|分|秒)\s*(前|之前|以后|后)?"""
    )

    fun query(raw: String, limit: Int = 4): List<QuickSearchBridge.Row> {
        val q = raw.trim()
        if (q.isEmpty()) return emptyList()
        val out = ArrayList<QuickSearchBridge.Row>(limit)

        // 1) 独立时间点 → 设闹钟 / 距该时刻倒计时
        val clock = zhClockTo24h(q)
        if (clock != null) {
            val label = "%02d:%02d".format(clock.hour, clock.minute)
            out.add(QuickSearchBridge.Row(
                "TOOL", "设置闹钟 $label", "点按打开系统时钟确认", "alarm:$label", 9985
            ))
            DateCalculatorUtils.parseAbsoluteTimeQuery(label)?.let { (next, last) ->
                val ctx = next.contextLabel ?: ""
                val day = if (ctx.contains("tomorrow")) "明天" else if (ctx.contains("today")) "今天" else ""
                val sub = buildString {
                    if (day.isNotEmpty()) append(day).append(" · ")
                    if (last.label.isNotEmpty()) append(localizeCountdown(last.label))
                }
                out.add(QuickSearchBridge.Row(
                    "TOOL", "距 $label 还有 ${localizeDuration(next.label)}", sub,
                    "copy:距 $label 还有 ${localizeDuration(next.label)}", 9960
                ))
            }
        }

        // 2) 纯时长（25分钟 / 1小时）→ 启动系统计时器
        StartTimerHandler.detectTimerSeconds(q)?.let { sec ->
            val label = formatZhDuration(sec)
            if (label != null) {
                out.add(QuickSearchBridge.Row(
                    "TOOL", "启动计时器 $label", "点按启动系统计时器", "timer:$sec", 9978
                ))
            }
        }

        // 3) 日期差：2025年3月2日 到 2026年1月1日
        zhDateDiffRegex.matchEntire(q)?.let { m ->
            val d1 = enDate(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
            val d2 = enDate(m.groupValues[4].toInt(), m.groupValues[5].toInt(), m.groupValues[6].toInt())
            if (d1 != null && d2 != null) {
                DateCalculatorUtils.parseDateDiffQuery("$d1 to $d2")?.let { (a, b) ->
                    val diff = localizeDuration(DateCalculatorUtils.diffLabel(a, b))
                    out.add(QuickSearchBridge.Row(
                        "TOOL", "相距：$diff", "${formatZhDate(a)} → ${formatZhDate(b)}",
                        "copy:$diff", 9945
                    ))
                }
            }
        }

        // 4) 时间差：9点到17点30分
        zhClockDiffRegex.matchEntire(q)?.let { m ->
            val t1 = zhClockTo24h(m.groupValues[1].trim())
            val t2 = zhClockTo24h(m.groupValues[2].trim())
            if (t1 != null && t2 != null) {
                val en = "%02d:%02d".format(t1.hour, t1.minute) + " to " +
                    "%02d:%02d".format(t2.hour, t2.minute)
                DateCalculatorUtils.parseTimeDiffQuery(en)?.let { res ->
                    val dur = localizeDuration(res.label)
                    out.add(QuickSearchBridge.Row(
                        "TOOL", "时长：$dur",
                        "%02d:%02d → %02d:%02d".format(t1.hour, t1.minute, t2.hour, t2.minute),
                        "copy:$dur", 9940
                    ))
                }
            }
        }

        // 5) 相对日期 / 相对时间（中文 → 英文 → 原算法 → 中文化）
        val en = zhDateTimeToEnglish(q)
        if (en != q) {
            DateCalculatorUtils.parseRelativeDateQuery(en)?.let { d ->
                val text = formatZhDate(d)
                out.add(QuickSearchBridge.Row("TOOL", "日期：$text", "相对今天 · $q", "copy:$text", 9935))
            }
            DateCalculatorUtils.parseOffsetFromDateQuery(en)?.let { d ->
                val text = formatZhDate(d)
                out.add(QuickSearchBridge.Row("TOOL", "日期：$text", "日期推算 · $q", "copy:$text", 9934))
            }
            DateCalculatorUtils.parseTimeArithmeticQuery(en)?.let { res ->
                val text = normalizeClock24h(res.label)
                val suffix = res.contextLabel?.let { "（${if (it == "tomorrow") "明天" else "昨天"}）" } ?: ""
                out.add(QuickSearchBridge.Row(
                    "TOOL", "此时：$text$suffix", "时间推算 · $q", "copy:$text", 9933
                ))
            }
            DateCalculatorUtils.parseTimeOffsetQuery(en)?.let { res ->
                val text = normalizeClock24h(res.label)
                out.add(QuickSearchBridge.Row(
                    "TOOL", "时间：$text", "时间推算 · $q", "copy:$text", 9932
                ))
            }
        }

        // 6) 绝对日期（2025年3月2日）→ 星期几
        if (out.isEmpty()) {
            zhDateRegex.matchEntire(q)?.let { m ->
                val d = enDate(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
                    ?.let { DateCalculatorUtils.parseDateQuery(it) }
                if (d != null) {
                    val text = formatZhDate(d)
                    out.add(QuickSearchBridge.Row("TOOL", "日期：$text", "点按复制日期", "copy:$text", 9930))
                }
            }
        }

        return out.distinctBy { it.title }.take(limit)
    }

    // ==================== 中文 → 英文（复用上游算法） ====================

    private fun zhDateTimeToEnglish(q: String): String {
        var s = q.trim()
        val clockDiff = zhClockDiffRegex.matchEntire(s)
        if (clockDiff != null) {
            val t1 = zhClockTo24h(clockDiff.groupValues[1].trim())
            val t2 = zhClockTo24h(clockDiff.groupValues[2].trim())
            if (t1 != null && t2 != null) {
                return "%02d:%02d to %02d:%02d".format(t1.hour, t1.minute, t2.hour, t2.minute)
            }
        }
        val dateDiff = zhDateDiffRegex.matchEntire(s)
        if (dateDiff != null) {
            val d1 = enDate(dateDiff.groupValues[1].toInt(), dateDiff.groupValues[2].toInt(), dateDiff.groupValues[3].toInt())
            val d2 = enDate(dateDiff.groupValues[4].toInt(), dateDiff.groupValues[5].toInt(), dateDiff.groupValues[6].toInt())
            if (d1 != null && d2 != null) return "$d1 to $d2"
        }
        s = zhRelativeTimeComboRegex.replace(s) { m ->
            val past = m.groupValues[5] == "前" || m.groupValues[5] == "之前"
            val body = "${m.groupValues[1]} hours ${m.groupValues[3]} minutes"
            if (past) "$body ago" else "in $body"
        }
        s = zhRelativeDateRegex.replace(s) { m ->
            val n = m.groupValues[1]
            val unit = when (m.groupValues[2]) {
                "年" -> "years"; "个月", "月" -> "months"
                "星期", "周" -> "weeks"; else -> "days"
            }
            val past = m.groupValues[3] == "前" || m.groupValues[3] == "之前"
            if (past) "$n $unit ago" else "in $n $unit"
        }
        s = zhRelativeTimeRegex.replace(s) { m ->
            val n = m.groupValues[1]
            val unit = when (m.groupValues[2]) {
                "小时", "钟头" -> "hours"; "分钟", "分" -> "minutes"; else -> "seconds"
            }
            val suffix = m.groupValues[3]
            if (suffix.isEmpty()) return@replace m.value // 纯时长交给计时器，不生成"此时"行
            val past = suffix == "前" || suffix == "之前"
            if (past) "$n $unit ago" else "in $n $unit"
        }
        return s.replace(Regex("\\s+"), " ").trim()
    }

    private fun zhClockTo24h(s: String): LocalTime? {
        val m = zhClockRegex.matchEntire(s) ?: return null
        val period = m.groupValues[1]
        var hour = m.groupValues[2].toIntOrNull() ?: return null
        val minute = when {
            m.groupValues[3] == "半" -> 30
            m.groupValues[4].isNotEmpty() -> m.groupValues[4].toIntOrNull() ?: return null
            else -> 0
        }
        if (minute !in 0..59) return null
        val ampm = m.groupValues[5].lowercase(Locale.ROOT)
        if (ampm == "pm" && hour < 12) hour += 12
        else if (ampm == "am" && hour == 12) hour = 0
        else if (period in setOf("下午", "晚上", "傍晚") && hour < 12) hour += 12
        else if (period in setOf("凌晨", "上午", "早上") && hour == 12) hour = 0
        return runCatching { LocalTime.of(hour, minute) }.getOrNull()
    }

    private fun enDate(y: Int, m: Int, d: Int): String? {
        if (m !in 1..12 || d !in 1..31) return null
        return runCatching {
            LocalDate.of(y, m, d)
            "${enMonths[m]} $d $y"
        }.getOrNull()
    }

    private fun formatZhDate(d: LocalDate): String =
        "${d.year}年${d.monthValue}月${d.dayOfMonth}日 ${zhWeekdays[d.dayOfWeek.value - 1]}"

    private fun formatZhDuration(seconds: Int): String? {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        return when {
            h > 0 && m > 0 -> "${h}小时${m}分钟"
            h > 0 -> "${h}小时"
            m > 0 -> "${m}分钟"
            else -> null
        }
    }

    private fun localizeDuration(s: String): String {
        val dollar = '\u0024'
        var t = s
        t = t.replace(Regex("""\s*years?"""), "年")
            .replace(Regex("""\s*months?"""), "个月")
            .replace(Regex("""\s*weeks?"""), "周")
            .replace(Regex("""\s*days?"""), "天")
            .replace(Regex("""\s*hours?"""), "小时")
            .replace(Regex("""\s*minutes?"""), "分钟")
            .replace(Regex("""\s*seconds?"""), "秒")
            .replace(Regex("""(\d+)\s*h\b"""), "${dollar}1小时")
            .replace(Regex("""(\d+)\s*(?:min|m)\b"""), "${dollar}1分钟")
        val past = t.endsWith(" ago")
        val future = t.startsWith("in ")
        t = t.removePrefix("in ").removeSuffix(" ago")
            .replace(Regex("""(\d)\s+([年个月周天小时分秒])"""), "${dollar}1${dollar}2")
            .replace(Regex("""([年个月周天小时分秒])\s+(\d)"""), "${dollar}1${dollar}2")
            .trim()
        return when {
            past -> "${t}前"
            future -> "${t}后"
            else -> t
        }
    }

    private fun localizeCountdown(s: String): String =
        localizeDuration(s).replace("Last was ", "上次 ").replace("前 ", "前")

    /** 上游返回 12 小时制（7:08 PM），中文习惯统一转 24 小时制。 */
    private fun normalizeClock24h(s: String): String {
        val m = Regex("""^(\d{1,2}):(\d{2})\s*(AM|PM)$""").matchEntire(s) ?: return s
        var h = m.groupValues[1].toInt()
        val min = m.groupValues[2]
        if (m.groupValues[3] == "PM" && h < 12) h += 12
        else if (m.groupValues[3] == "AM" && h == 12) h = 0
        return "%02d:%02d".format(h, min.toInt())
    }

    /** 供 execute() 校验闹钟时间是否合法。 */
    fun parseAlarmTime(payload: String): LocalTime? =
        runCatching { LocalTime.parse(payload) }.getOrNull()
}
