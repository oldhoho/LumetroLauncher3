package ru.queuejw.lumetro.web

import net.sourceforge.pinyin4j.PinyinHelper
import net.sourceforge.pinyin4j.format.HanyuPinyinCaseType
import net.sourceforge.pinyin4j.format.HanyuPinyinOutputFormat
import net.sourceforge.pinyin4j.format.HanyuPinyinToneType
import net.sourceforge.pinyin4j.format.HanyuPinyinVCharType

/**
 * v5.1: 快捷界面实时匹配打分器——与工作台 AppListPanel 的
 * 「完全命中 / 首字母 / T9 兜底 + 积分」同构，但做成无状态纯函数，
 * 供原生 SearchPanel 对「收藏任务 + 快捷」混合列表实时排序。
 * 零 token、不联网、不碰后端红线。
 */
object QuickMatcher {

    private val fmt = HanyuPinyinOutputFormat().apply {
        caseType = HanyuPinyinCaseType.LOWERCASE
        toneType = HanyuPinyinToneType.WITHOUT_TONE
        vCharType = HanyuPinyinVCharType.WITH_V
    }

    private val t9 = mapOf(
        'a' to '2','b' to '2','c' to '2','d' to '3','e' to '3','f' to '3',
        'g' to '4','h' to '4','i' to '4','j' to '5','k' to '5','l' to '5',
        'm' to '6','n' to '6','o' to '6','p' to '7','q' to '7','r' to '7','s' to '7',
        't' to '8','u' to '8','v' to '8','w' to '9','x' to '9','y' to '9','z' to '9'
    )

    /** 名称 → 拼音首字母串（英文/数字保留），如 微信→wx, bilibili→bilibili。 */
    private fun firstLetters(name: String): String {
        val sb = StringBuilder()
        for (ch in name) {
            if (ch.isASCIIletterOrDigit()) {
                sb.append(ch.lowercaseChar())
            } else {
                val arr = try { PinyinHelper.toHanyuPinyinStringArray(ch, fmt) } catch (e: Exception) { null }
                if (arr != null && arr.isNotEmpty()) sb.append(arr[0].firstOrNull() ?: "") else sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun Char.isASCIIletterOrDigit(): Boolean =
        (this in 'a'..'z') || (this in 'A'..'Z') || (this in '0'..'9')

    private fun encodeT9(s: String): String = s.map { t9[it.lowercaseChar()] ?: it }.joinToString("")

    private fun englishParts(name: String): List<String> {
        val parts = mutableListOf<String>(); val cur = StringBuilder()
        for (ch in name) {
            if (ch.isASCIIletter()) cur.append(ch.lowercaseChar())
            else if (cur.isNotEmpty()) { parts.add(cur.toString()); cur.clear() }
        }
        if (cur.isNotEmpty()) parts.add(cur.toString())
        return parts
    }
    private fun Char.isASCIIletter(): Boolean = (this in 'a'..'z') || (this in 'A'..'Z')

    /** v7.56: 纯数字输入（如 "123"）与名称中的数字段（如 "交管12123"）匹配。 */
    private fun digitMatchBase(nameLow: String, q: String): Int {
        if (q.isEmpty() || !q.all { it in '0'..'9' }) return 0
        var best = 0
        var i = 0
        while (i < nameLow.length) {
            if (nameLow[i] in '0'..'9') {
                val start = i
                while (i < nameLow.length && nameLow[i] in '0'..'9') i++
                val seg = nameLow.substring(start, i)
                val s = when {
                    seg == q -> 50000
                    seg.startsWith(q) -> 30000
                    seg.contains(q) -> 20000
                    else -> 0
                }
                if (s > best) best = s
            } else i++
        }
        if (best == 0 && nameLow.contains(q)) best = 15000
        return best
    }

    /**
     * 打分：0=不匹配；越高越靠前。
     * @param name 项显示名
     * @param query 输入 token（已去空白/小写）
     * @param hits 点击积分（叠加到匹配分上）
     */
    @JvmStatic
    fun score(name: String, query: String, hits: Int): Int {
        val q = query.trim().lowercase().replace("ü", "v")
            .filter { !it.isWhitespace() && it != '\u3000' && it != '\u00a0' }
        if (q.isEmpty()) return 0
        val bonus = when {
            hits >= 20 -> 1500; hits >= 10 -> 1000; hits >= 5 -> 500
            hits >= 3 -> 300; hits >= 1 -> 100; else -> 0
        }
        val nameLow = name.lowercase()
        // 层1 完全命中（英文名/中文名/数字名）
        if (nameLow == q || englishParts(name).any { it == q }) return 100000 + bonus
        val fl = firstLetters(name)
        val fe = encodeT9(fl)
        val qt = encodeT9(q)
        // 层2 首字母 + T9 兜底
        val firstBase = when {
            fl == q -> 900
            fl.startsWith(q) -> 700 + q.length * 10
            else -> 0
        }
        val t9Base = when {
            fe == qt -> 600
            fe.startsWith(qt) -> 450
            else -> 0
        }
        val digitBase = digitMatchBase(nameLow, q) // v7.56: 纯数字 → 名称数字段
        val base = maxOf(firstBase, t9Base, digitBase)
        return if (base > 0) 10000 + base + bonus else 0
    }
}
