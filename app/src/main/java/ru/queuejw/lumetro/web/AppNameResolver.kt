package ru.queuejw.lumetro.web

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import net.sourceforge.pinyin4j.PinyinHelper
import net.sourceforge.pinyin4j.format.HanyuPinyinCaseType
import net.sourceforge.pinyin4j.format.HanyuPinyinOutputFormat
import net.sourceforge.pinyin4j.format.HanyuPinyinToneType
import net.sourceforge.pinyin4j.format.HanyuPinyinVCharType

/**
 * v5.8: 本地应用名→包名辅助解析器。
 *
 * 目的：手机控制编排时 AI 只看得到用户原话 + 内置别名表，遇到「x浏览器」这类
 * 非内置别名就瞎编包名（如 com.x.browser）。本模块在发送前用本机真实已安装应用
 * 列表（含被冻结的应用）做一次本地匹配，把「名称 = 包名（已冻结?）」作为参考数据
 * 附在用户指令后面一起发给 AI，让 AI 用真实包名。
 *
 * 约束：零 token、不联网、不改后端/codexd.py、不动缓存前缀（仅追加到 user 指令尾）。
 * 只给参考、不拦截 AI 输出——AI 仍可用自己的判断，参考项仅供其选择。
 */
object AppNameResolver {

    data class Hit(val label: String, val pkg: String, val frozen: Boolean, val score: Int)

    private val fmt = HanyuPinyinOutputFormat().apply {
        caseType = HanyuPinyinCaseType.LOWERCASE
        toneType = HanyuPinyinToneType.WITHOUT_TONE
        vCharType = HanyuPinyinVCharType.WITH_V
    }

    /** 常用中文别名 → 包名片段，补足 label 与口语不一致的情况（x浏览器等交给 label 匹配）。 */
    private val ALIAS_PKG = mapOf(
        "微信" to "com.tencent.mm", "qq" to "com.tencent.mobileqq",
        "支付宝" to "com.eg.android.AlipayGphone", "淘宝" to "com.taobao.taobao",
        "抖音" to "com.ss.android.ugc.aweme", "快手" to "com.smile.gifmaker",
        "B站" to "tv.danmaku.bili", "哔哩哔哩" to "tv.danmaku.bili",
        "知乎" to "com.zhihu.android", "微博" to "com.sina.weibo",
        "百度" to "com.baidu.searchbox", "网易云音乐" to "com.netease.cloudmusic",
        "京东" to "com.jingdong.app.mall", "高德地图" to "com.autonavi.minimap",
        "百度地图" to "com.baidu.BaiduMap", "美团" to "com.sankuai.meituan",
        "拼多多" to "com.xunmeng.pinduoduo", "小红书" to "com.xingin.xhs",
        "QQ音乐" to "com.tencent.qqmusic", "哔哩哔哩漫画" to "com.bilibili.comic"
    )

    /**
     * v6.0.1: 口语意图词 → 本机应用 label 应包含的关键词（任一命中即可，大小写不敏感）。
     * 目的：修「打开闹钟」被 AI 凭空编成 com.android.deskclock 的问题——用户说"闹钟"，
     * 但 vivo 本机应用 label 是"时钟"，旧的 q.contains(label) 单向匹配落空。
     * 这里不硬编码任何包名（各机型不同），只做「意图词 → label 关键词」软映射，
     * 命中后动态取已安装列表里该 label 的真实包名给 AI。命中给 1500 分（高于别名 1200），
     * 确保排第一。
     */
    private val INTENT_LABEL_HINTS: List<Pair<Set<String>, List<String>>> = listOf(
        setOf("闹钟", "闹铃", "时钟", "计时器", "秒表", "世界时间", "倒计时") to
            listOf("时钟", "闹钟", "闹铃", "clock", "alarm"),
        setOf("相机", "拍照", "照相", "摄影", "摄像机") to
            listOf("相机", "照相", "拍摄", "camera"),
        setOf("短信", "信息", "发消息", "发短信") to
            listOf("信息", "短信", "messag"),
        setOf("电话", "拨号", "打电话", "通话") to
            listOf("电话", "拨号", "dialer", "phone"),
        setOf("设置", "系统设置") to listOf("设置", "setting"),
        setOf("日历", "日程") to listOf("日历", "calendar"),
        setOf("计算器", "算数", "计算") to listOf("计算器", "calculator"),
        setOf("便签", "备忘录", "笔记", "记事本") to
            listOf("便签", "笔记", "备忘", "记事", "memo", "note"),
        setOf("天气") to listOf("天气", "weather"),
        setOf("录音", "录音机") to listOf("录音", "record"),
        // v6.10.9: AI 语音助手口语意图（蓝心小V/小V/语音助手）。此前该类应用不在
        // 意图表，用户说"蓝心小V"时 appHint 只能靠 label 模糊匹配、甚至给不出候选，
        // AI 凭印象连猜 com.vivo.voiceassistant / com.vivo.ai.base.copilot 都打不开。
        // 命中后走"口语意图→本机真实包名"分支，按 hasLauncherEntry 标注可启动性，
        // AI 即可选到真正有桌面入口的包（本机如 com.vivo.ai.copilot）。纯本地、零 token。
        setOf("蓝心小v", "蓝心", "小v", "语音助手", "智能助手", "ai助手") to
            listOf("蓝心", "小v", "copilot", "assistant", "助手")
    )

    /**
     * v6.3.2: 对齐 monkey `-p <pkg> -c LAUNCHER` 的真实可启动性。
     * getLaunchIntentForPackage 会在没有 LAUNCHER 入口时回退到 CATEGORY_INFO / 纯 MAIN，
     * 返回非空，但 monkey 只认 ACTION_MAIN + CATEGORY_LAUNCHER，于是 exit=252
     * No activities found——这正是 com.vivo.dream.clock 被误标"有入口"的原因。
     * 这里严格查 MAIN+LAUNCHER 且 enabled，与执行器判定一致；查不到即视为"无桌面入口"。
     */
    private fun hasLauncherEntry(pm: PackageManager, pkg: String): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            intent.setPackage(pkg)
            val acts = pm.queryIntentActivities(intent, 0)
            acts.any { it.activityInfo != null && it.activityInfo.enabled }
        } catch (e: Throwable) {
            false
        }
    }

    @JvmStatic
    fun resolve(context: Context, query: String): String {
        if (query.isBlank()) return ""
        val q = query.lowercase().replace(" ", "").replace("\u3000", "")
        if (q.length < 2) return ""

        val pm = context.packageManager
        // getInstalledPackages 含被冻结(disabled/suspended)的应用；冻结只是组件状态，包仍在。
        val infos = try {
            pm.getInstalledPackages(0)
        } catch (e: Throwable) { return "" }

        val hits = ArrayList<Hit>()
        val self = context.packageName
        // v6.3.2: 先算出本轮指令命中了哪些意图组，避免逐应用重复判断。
        // "设置"动词消歧：汉语里"设置一个下午一点的闹钟"中的"设置"是动词，不是
        // "设置应用"。当同句还命中了其它意图组（闹钟/相机/WiFi…）时，剔除"设置"
        // 组，避免把 com.android.settings 塞进候选把 AI 带偏去开系统设置搜索
        // （v6.3.1 实测 20:23 那次就是这样打开 com.android.settings 的）。
        // 只有单独说"打开设置/系统设置"时"设置"才是应用意图，此时该组是唯一命中组，保留。
        val matchedGroups = INTENT_LABEL_HINTS.filter { (intents, _) ->
            intents.any { q.contains(it) }
        }
        val settingGroup = INTENT_LABEL_HINTS.find { (intents, _) -> "系统设置" in intents }
        val effectiveGroups = if (matchedGroups.size > 1 && settingGroup != null &&
                                  matchedGroups.contains(settingGroup)) {
            matchedGroups - settingGroup
        } else {
            matchedGroups
        }
        val matchedIntentLabels = effectiveGroups.flatMap { (_, labels) -> labels }
        for (pi in infos) {
            val pkg = pi.packageName ?: continue
            if (pkg == self) continue
            val label = try { pi.applicationInfo?.loadLabel(pm)?.toString() } catch (e: Throwable) { null }
                ?: pkg.substringAfterLast('.')
            if (label.isBlank()) continue

            var score = 0
            val lb = label.lowercase()
            // 1) 完整名称包含（"x浏览器" → 应用名含"x浏览器"）
            if (lb.length >= 2 && q.contains(lb)) score = maxOf(score, 1000 + lb.length)
            // 2) 中文名拼音首字母作为词出现在指令（"xllq" 或 "x浏览器"里含"x"）
            val fl = firstLetters(label)
            if (fl.length >= 2 && q.contains(fl)) score = maxOf(score, 800 + fl.length)
            // 3) 别名映射：指令含别名 → 该包名命中
            for ((alias, apkg) in ALIAS_PKG) {
                if (q.contains(alias.lowercase()) && (pkg == apkg || apkg.contains(pkg) || pkg.contains(apkg))) {
                    score = maxOf(score, 1200)
                }
            }
            // 4) 包名主体（最后一段）出现在指令（"chrome"→com.android.chrome）
            val lastSeg = pkg.substringAfterLast('.').lowercase()
            if (lastSeg.length >= 3 && q.contains(lastSeg)) score = maxOf(score, 600 + lastSeg.length)
            // 5) 复用 QuickMatcher 对整句打分（首字母/T9 兜底，取较高档）
            val qm = QuickMatcher.score(label, q, 0)
            if (qm > 0) score = maxOf(score, qm / 100)
            // 6) v6.0.1: 口语意图（"打开闹钟"）→ label 关键词（"时钟/闹钟/clock"）命中，
            //    动态取本机真实包名。给最高权重确保排第一，覆盖 AI 臆造的 com.android.deskclock。
            // v6.1.7: 不再靠这个高分"指定首选"——意图命中的候选改为平铺给 AI 自选（见下 resolve 输出），
            //    仍给 1500 保证它们进入 top8、不被其他应用挤掉。
            if (matchedIntentLabels.isNotEmpty() && matchedIntentLabels.any { lb.contains(it) }) {
                score = maxOf(score, 1500)
            }

            if (score > 0) {
                val frozen = try {
                    ru.queuejw.lumetro.components.freeze.FreezeManager.isActuallyFrozen(context, pkg)
                } catch (e: Throwable) { false }
                hits.add(Hit(label, pkg, frozen, score))
            }
        }

        if (hits.isEmpty()) return ""
        // 高分在前，最多 8 个；冻结项排在同分后面（优先推荐可直接启动的）
        hits.sortWith(compareByDescending<Hit> { it.score }.thenBy { it.frozen }.thenBy { it.label })
        val top = hits.take(8)
        val sb = StringBuilder()
        sb.append("【本机已安装应用参考 · 来自本机真实列表，请优先用这里的包名，勿凭空猜测】\n")
        for (h in top) {
            sb.append("  - ").append(h.label).append(" = ").append(h.pkg)
            if (h.frozen) sb.append("（当前已冻结，启动前系统会自动解冻）")
            sb.append('\n')
        }
        // v6.1.7: 口语意图候选。确定时（唯一候选）保留强引导；不确定时（多个候选）
        // 不再指定首选、不排序，平铺候选 + 附可启动性事实，让 AI 自己判断选哪个。
        // 依据：本机 label 含"时钟"的包未必有 LAUNCHER 入口（如 com.vivo.dream.clock
        // monkey -c LAUNCHER 会 exit=252 No activities found），硬指定首选反而害 AI 空转两轮。
        if (matchedIntentLabels.isNotEmpty()) {
            // v6.3.2: 从全部 hits 筛意图候选，不再受 top8 截断——可启动的 BBKClock
            // 若排在 8 名之外，旧代码 top.filter 会把它挡掉，只剩无入口的 dream.clock，
            // AI 无从选择。意图命中项本就少（2-3 个），给 12 上限仅作防御。
            val intentTop = hits.filter { h -> matchedIntentLabels.any { h.label.lowercase().contains(it) } }.take(12)
            if (intentTop.size == 1) {
                val h = intentTop[0]
                val launchable = hasLauncherEntry(pm, h.pkg)
                val hint = when {
                    h.frozen -> "当前已冻结，启动前会自动解冻"
                    launchable -> "有桌面启动入口"
                    else -> "无桌面启动入口，直接打开可能失败——若打不开请用 cxdevice shell pm list packages 自查"
                }
                sb.append("\n【口语意图→本机真实包名】\n")
                sb.append("  - 用户说「闹钟/时钟/相机/设置」等口语时，本机对应应用是 ")
                    .append(h.pkg).append("（本机真实应用名：").append(h.label).append("，").append(hint).append("）\n")
            } else if (intentTop.size > 1) {
                // 不确定：按应用名中性排序，不暗示谁是第一；给可启动性事实供 AI 自选。
                sb.append("\n【口语意图→本机候选应用（存在多个，未指定首选，请自行判断用哪个）】\n")
                for (h in intentTop.sortedBy { it.label }) {
                    val launchable = hasLauncherEntry(pm, h.pkg)
                    val hint = when {
                        h.frozen -> "当前已冻结，启动前会自动解冻"
                        launchable -> "有桌面启动入口，可直接打开"
                        else -> "无桌面启动入口，直接打开可能失败（可换另一个候选）"
                    }
                    sb.append("  - ").append(h.pkg).append("（应用名：").append(h.label).append("，")
                        .append(hint).append("）\n")
                }
                sb.append("以上候选均为本机真实应用，按应用名罗列、不代表推荐顺序；请结合启动入口情况自选，打不开就换下一个。\n")
            }
            sb.append("请勿凭印象用系统默认包名（如 com.android.deskclock）——本机未安装则打不开。\n")
        }
        sb.append("若用户指令中的应用名不在上表，可用 `cxdevice shell pm list packages -3` 查询后再启动。")
        return sb.toString()
    }

    private fun firstLetters(name: String): String {
        val sb = StringBuilder()
        for (ch in name) {
            if (ch.isAsciiLetterOrDigit()) {
                sb.append(ch.lowercaseChar())
            } else {
                val arr = try { PinyinHelper.toHanyuPinyinStringArray(ch, fmt) } catch (e: Exception) { null }
                if (arr != null && arr.isNotEmpty()) sb.append(arr[0].firstOrNull() ?: "") else sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun Char.isAsciiLetterOrDigit(): Boolean =
        (this in 'a'..'z') || (this in 'A'..'Z') || (this in '0'..'9')
}
