package com.tk.quicksearch

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CalendarContract
import android.provider.MediaStore
import android.provider.Settings
import com.tk.quicksearch.search.apps.AppSearchAlgorithm
import com.tk.quicksearch.search.apps.FuzzyAppSearchStrategy
import com.tk.quicksearch.search.files.FileSearchAlgorithm
import com.tk.quicksearch.search.fuzzy.FuzzySearchConfig
import com.tk.quicksearch.search.models.AppInfo
import com.tk.quicksearch.search.models.DeviceFile
import com.tk.quicksearch.search.models.FileType
import com.tk.quicksearch.search.models.SecondaryRankingSignal
import com.tk.quicksearch.tools.calculator.CalculatorUtils
import com.tk.quicksearch.tools.unitConverter.UnitConverterUtils
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Lumetro <-> Quick Search (MIT, Copyright (c) 2025 Teja Karlapudi) bridge.
 * Pure native-side unified search for the AI floating window "全局" / "文件" tabs.
 * Does not touch the CodexWeb backend or WebView assets.
 */
object QuickSearchBridge {

    data class Row(
        val kind: String,   // TOOL / APP / FILE / WEB / SETTING / CONTACT / SHORTCUT / PERM / EVENT / BOOKMARK / HISTORY / NOTE
        val title: String,
        val subtitle: String,
        val action: String, // payload for execute()
        val score: Int = 0,
    )

    private data class AppSnapshot(val apps: List<AppInfo>, val atMs: Long)

    @Volatile
    private var appCache: AppSnapshot? = null
    private val strategy = FuzzyAppSearchStrategy(FuzzySearchConfig.DEFAULT_APP_CONFIG)

    @Volatile
    private var lastError: String? = null

    /** v7.27: 最后一次 execute 失败原因，供 UI 精确提示（而非笼统"无法打开"）。 */
    @JvmStatic
    fun getLastError(): String? = lastError

    @JvmStatic
    fun setLastError(msg: String?) {
        lastError = msg
    }

    /** v7.28: 「全局」tab 统一检索（不含文件，文件已单独迁移到「文件」tab）。 */
    @JvmStatic
    fun query(context: Context, raw: String, limit: Int = 24): List<Row> {
        // v7.33: 自定义别名（前缀/后缀）与触发词优先解析；定向引擎直接返回该引擎
        val (q, aliasTarget) = QuickSearchCustomization.resolveAlias(context, raw)
        if (aliasTarget != null && aliasTarget.startsWith("ENGINE:")) {
            return QuickSearchSources.searchEngineByName(aliasTarget.substring(7), q)
        }
        if (q.isEmpty()) return emptyList()
        val out = ArrayList<Row>(limit + 8)

        // 1) 即时工具：中文习惯计算 / 单位换算
        val zhMath = zhMathToAscii(q)
        if (CalculatorUtils.isMathExpression(zhMath)) {
            CalculatorUtils.evaluateExpression(zhMath)?.let { res ->
                out.add(Row("TOOL", "计算结果：$res", "算式：$q", "copy:$res", 10000))
            }
        }
        val zhUnit = zhUnitQueryToEnglish(q)
        UnitConverterUtils.convertQuery(zhUnit)?.let { res ->
            val localized = localizeUnitResult(res)
            out.add(Row("TOOL", "≈ $localized", "换算：$q", "copy:$localized", 9990))
        }
        // v7.30: 中文日期/时间计算 + 系统闹钟/计时器（纯本地，零 token）
        runCatching { out.addAll(QuickSearchDateTimeTools.query(q)) }

        // 2) 已安装应用（Quick Search 模糊匹配：缩写/首字母/容错）
        runCatching {
            val apps = loadApps(context)
            val matches = AppSearchAlgorithm.findMatches(
                query = q,
                source = apps,
                limit = limit.coerceIn(1, 60),
                fuzzySearchStrategy = strategy,
                appNicknames = emptyMap(),
                secondaryRankingSignal = SecondaryRankingSignal.DEFAULT,
            )
            for (app in matches) {
                out.add(Row("APP", app.appName, app.packageName, "app:${app.packageName}", 100))
            }
        }

        // 3) 应用快捷方式（LauncherApps static/dynamic shortcuts）
        runCatching { out.addAll(QuickSearchSources.searchShortcuts(context, q, limit)) }

        // 4) 设备设置（Quick Search DeviceSettingsSearchAlgorithm）
        runCatching { out.addAll(QuickSearchSources.searchSettings(context, q, limit)) }

        // 5) 联系人（Quick Search FuzzyMatcher ranking）
        runCatching { out.addAll(QuickSearchSources.searchContacts(context, q, limit)) }

        // 6) 网页搜索引擎 alias（g / ddg / bing / bd / yt）
        runCatching { out.addAll(QuickSearchSources.searchEngines(q)) }

        // 7) v7.31: 日历事件（ContentResolver Instances，纯本地）
        runCatching {
            for (e in QuickSearchCalendar.query(context, q, 8)) {
                val sub = QuickSearchCalendar.formatSubtitle(context, e)
                out.add(Row("EVENT", e.title, sub, "calendar:${e.eventId}", 260))
            }
        }

        // 8) v7.31: 本地书签（SharedPreferences + 上游 URL/HTML 解析）
        runCatching {
            for (b in QuickSearchBookmarks.query(context, q, 8)) {
                val host = com.tk.quicksearch.search.data.bookmarks.BookmarkUrls.displayHost(b.url)
                out.add(Row("BOOKMARK", b.name, host, "bookmark:${b.url}", 250))
            }
        }

        // 8b) v7.32: 本地笔记（标题/正文匹配 + 命中行预览）
        runCatching {
            for ((note, snippet) in QuickSearchNotes.query(context, q, 8)) {
                out.add(Row("NOTE", note.title, snippet, "note:${note.id}", 240))
            }
        }

        // 9) v7.31: 搜索历史（查询词 + 最近打开结果）
        runCatching {
            for (h in QuickSearchHistory.matchQueries(context, q, 5)) {
                out.add(Row("HISTORY", h, "历史搜索 · 点按重新检索", "history:$h", 9800))
            }
            val ql = q.lowercase(Locale.ROOT)
            for (e in QuickSearchHistory.recentOpened(context, 30)) {
                if (!e.title.lowercase(Locale.ROOT).contains(ql) &&
                    !e.subtitle.lowercase(Locale.ROOT).contains(ql)) continue
                out.add(Row("HISTORY", e.title, "最近打开 · " + e.subtitle, e.action, 180))
            }
        }

        // 9c) v7.33: 自然语言提醒（本地 SP + AlarmManager）
        runCatching {
            for (r in QuickSearchReminders.query(context, q, 8)) {
                out.add(Row("REMINDER", r.title, QuickSearchReminders.formatSubtitle(r), "reminder:${r.id}", 265))
            }
        }
        // 9d) v7.33: 通知历史（本地有界日志）
        runCatching {
            for (e in QuickSearchNotificationHistory.query(context, q, 6)) {
                out.add(Row(
                    "NOTIF", e.title.ifBlank { e.text.take(40) },
                    QuickSearchNotificationHistory.formatSubtitle(e), "notif:${e.postTime}", 175,
                ))
            }
        }
        // 9e) v7.33: 汇率 / 天气 / 世界时钟 / 颜色可视化（公开 HTTP + 本地缓存，零 token）
        runCatching { out.addAll(QuickSearchToolsExtra.query(context, q)) }

        var result = out.sortedByDescending { it.score }
        if (aliasTarget != null && aliasTarget.startsWith("SECTION:")) {
            val section = aliasTarget.substring(8)
            result = result.filter { it.kind == section }
        }
        // v7.38: 取消无依据的「最佳匹配」重复卡；仅用户主动设的触发词才置顶为「快捷直达」
        val trigger = QuickSearchCustomization.matchTriggerEntry(context, q)
        val topRow = trigger?.let {
            val target = it.title.ifBlank { "已绑定结果" }
            Row("TOP", "快捷直达 · $target", "触发词「$q」· 点按直达", "trigger:${it.action}", 100000)
        }
        return if (topRow != null) listOf(topRow) + result else result
    }

    /** v7.31: 「全局」tab 空输入时的建议区：搜索历史 + 最近打开 + 常用书签。 */
    @JvmStatic
    fun querySuggestions(context: Context, limit: Int = 12): List<Row> {
        val out = ArrayList<Row>()
        runCatching {
            for (h in QuickSearchHistory.recentQueries(context, 5)) {
                out.add(Row("HISTORY", h, "历史搜索", "history:$h", 0))
            }
            for (e in QuickSearchHistory.recentOpened(context, 5)) {
                out.add(Row("HISTORY", e.title, "最近打开 · " + e.subtitle, e.action, 0))
            }
            for (b in QuickSearchBookmarks.list(context).take(limit.coerceIn(1, 30))) {
                val host = com.tk.quicksearch.search.data.bookmarks.BookmarkUrls.displayHost(b.url)
                out.add(Row("BOOKMARK", b.name, host, "bookmark:${b.url}", 0))
            }
            for (n in QuickSearchNotes.suggestions(context, 5)) {
                val snippet = n.content.replace(Regex("\\s+"), " ").trim().take(60)
                out.add(Row("NOTE", n.title, snippet.ifBlank { "笔记" }, "note:${n.id}", 0))
            }
            for (r in QuickSearchReminders.suggestions(context, 4)) {
                out.add(Row("REMINDER", r.title, QuickSearchReminders.formatSubtitle(r), "reminder:${r.id}", 0))
            }
            // v7.38: 空输入建议区直接展示最近捕获的通知，便于确认监听服务是否工作
            for (e in QuickSearchNotificationHistory.suggestions(context, 3)) {
                out.add(Row(
                    "NOTIF", e.title.ifBlank { e.text.take(40) },
                    QuickSearchNotificationHistory.formatSubtitle(e), "notif:${e.postTime}", 0,
                ))
            }
        }
        return out
    }

    /** v7.28: 「文件」tab 独立检索（MediaStore 候选 + Quick Search 文件排序）。 */
    @JvmStatic
    fun queryFiles(context: Context, raw: String, limit: Int = 40): List<Row> {
        val q = raw.trim()
        if (q.isEmpty()) return emptyList()
        val out = ArrayList<Row>()
        val extQuery = parseExtensionQuery(q)
        val candidates = loadFileCandidates(context, q, extQuery)
        if (candidates.isEmpty()) return out
        val fileQ = extQuery?.nameQuery?.takeIf { it.isNotEmpty() } ?: q
        val cap = limit.coerceIn(1, 80)
        val ranked = when {
            // ext:pdf 单独输入：候选已按扩展名过滤，直接按修改时间倒序
            fileQ.isEmpty() -> candidates.sortedByDescending { it.lastModified }.take(cap)
            // v7.29: Quick Search 原算法要求查询 >=2 字符，单字符（如 "1"）本地按名称包含直接排
            fileQ.length < 2 -> candidates.filter {
                it.displayName.contains(fileQ, ignoreCase = true)
            }.sortedByDescending { it.lastModified }.take(cap)
            else -> runCatching {
                FileSearchAlgorithm.search(
                    fullList = candidates,
                    query = fileQ,
                    enabledFileTypes = FileType.entries.toSet(),
                    excludedFileUris = emptySet<String>(),
                    excludedFileExtensions = emptySet<String>(),
                    folderWhitelistPatterns = emptySet<String>(),
                    folderBlacklistPatterns = emptySet<String>(),
                    showFolders = true,
                    showSystemFiles = false,
                    fileNicknames = emptyMap(),
                    resultLimit = cap,
                )
            }.getOrDefault(emptyList())
        }
        for (f in ranked) {
            val type = FileTypeUtilsLabel.label(FileTypeUtilsType.of(f))
            val path = f.relativePath?.trim()?.takeIf { it.isNotEmpty() }
            val sub = buildString {
                append(type)
                if (path != null) append(" · ").append(path)
            }
            out.add(Row("FILE", f.displayName, sub, "file:${f.uri}", 50))
        }
        return out
    }

    // ==================== 中文习惯适配 ====================

    private val zhPercentOfRegex = Regex("""^(\d+(?:\.\d+)?)\s*(?:的|乘)\s*(\d+(?:\.\d+)?)%\s*$""")
    private val zhDiscountRegex = Regex("""^(\d+(?:\.\d+)?)\s*打\s*([1-9](?:\.\d+)?)折$""")

    /** 把中文算式转为 ASCII 算式后交给 Quick Search CalculatorUtils。 */
    private fun zhMathToAscii(raw: String): String {
        var s = raw.trim()
            .replace("（", "(").replace("）", ")")
            .replace("＋", "+").replace("－", "-").replace("−", "-")
            .replace("×", "*").replace("÷", "/").replace("·", "*")
        zhPercentOfRegex.matchEntire(s)?.let { m ->
            return "${m.groupValues[2]}% of ${m.groupValues[1]}"
        }
        zhDiscountRegex.matchEntire(s)?.let { m ->
            val off = (10.0 - m.groupValues[2].toDouble()) * 10.0
            val offStr = if (off == off.toLong().toDouble()) off.toLong().toString()
            else off.toString()
            return "$offStr% off ${m.groupValues[1]}"
        }
        return s
            .replace("乘以", "*").replace("乘", "*")
            .replace("除以", "/").replace("除", "/")
            .replace("加", "+").replace("减", "-")
    }

    private val zhUnitAliases: List<Pair<Regex, String>> = buildList {
        fun addAlias(vararg args: String) {
            if (args.size < 2) return
            val en = args.last()
            for (z in args.dropLast(1)) add(Regex.escape(z).toRegex() to en)
        }
        addAlias("千米每小时", "km/h")
        addAlias("英里每小时", "mph")
        addAlias("米每秒", "m/s")
        addAlias("平方米", "m2")
        addAlias("平方千米", "km2")
        addAlias("平方厘米", "cm2")
        addAlias("公顷", "ha")
        addAlias("英亩", "acre")
        addAlias("千字节", "KB")
        addAlias("兆字节", "MB")
        addAlias("吉字节", "GB")
        addAlias("太字节", "TB")
        addAlias("字节", "byte")
        addAlias("比特", "bit")
        addAlias("摄氏度", "C")
        addAlias("摄氏", "C")
        addAlias("华氏度", "F")
        addAlias("华氏", "F")
        addAlias("开尔文", "K")
        addAlias("千米", "km")
        addAlias("公里", "km")
        addAlias("厘米", "cm")
        addAlias("毫米", "mm")
        addAlias("微米", "um")
        addAlias("纳米", "nm")
        addAlias("英里", "mi")
        addAlias("海里", "nmi")
        addAlias("英尺", "ft")
        addAlias("英寸", "in")
        addAlias("码", "yd")
        addAlias("千克", "kg")
        addAlias("公斤", "kg")
        addAlias("毫克", "mg")
        addAlias("盎司", "oz")
        addAlias("克", "g")
        addAlias("磅", "lb")
        addAlias("吨", "tonne")
        addAlias("毫升", "ml")
        addAlias("加仑", "gal")
        addAlias("夸脱", "qt")
        addAlias("品脱", "pt")
        addAlias("汤匙", "tbsp")
        addAlias("茶匙", "tsp")
        addAlias("升", "l")
        addAlias("毫秒", "ms")
        addAlias("微秒", "us")
        addAlias("纳秒", "ns")
        addAlias("小时", "h")
        addAlias("分钟", "min")
        addAlias("秒钟", "s")
        addAlias("秒", "s")
        addAlias("天", "day")
        addAlias("周", "week")
        addAlias("月", "month")
        addAlias("年", "year")
        addAlias("千焦", "kJ")
        addAlias("千卡", "kcal")
        addAlias("焦耳", "J")
        addAlias("卡路里", "cal")
        addAlias("卡", "cal")
        addAlias("千瓦", "kW")
        addAlias("千瓦时", "kWh")
        addAlias("瓦时", "Wh")
        addAlias("瓦", "W")
        addAlias("马力", "hp")
        addAlias("千帕", "kPa")
        addAlias("兆帕", "MPa")
        addAlias("帕", "Pa")
        addAlias("巴", "bar")
        addAlias("千赫", "kHz")
        addAlias("兆赫", "MHz")
        addAlias("吉赫", "GHz")
        addAlias("赫兹", "Hz")
        addAlias("度", "C")
        // 按中文长度降序，避免「公里」被「里」或「米」抢先替换
    }.sortedByDescending { it.first.pattern.length }

    private val zhSeparatorRegex =
        Regex("(?:换算成为|换算为|转换为|折算为|换算成|换成|转为|等于|换算|转换|折合|转|到|为)")

    /** 把「10 公里换算成英里」转为 Quick Search 可解析的「10 km to mi」。 */
    private fun zhUnitQueryToEnglish(raw: String): String {
        var s = raw.trim()
        if (s.none { it in '\u4e00'..'\u9fff' }) return s
        s = zhSeparatorRegex.replace(s, " to ")
        for ((zh, en) in zhUnitAliases) {
            s = zh.replace(s, en)
        }
        return s.replace(Regex("\\s+"), " ").trim()
    }

    /** 将英文单位显示名替换为中文习惯（保留括号中的国际符号）。 */
    private val zhUnitDisplayNames: List<Pair<String, String>> = listOf(
        "square kilometres" to "平方公里", "square centimetres" to "平方厘米",
        "square millimetres" to "平方毫米", "square metres" to "平方米",
        "square feet" to "平方英尺", "square inches" to "平方英寸",
        "square yards" to "平方码", "square miles" to "平方英里",
        "cubic metres" to "立方米", "cubic centimetres" to "立方厘米",
        "cubic millimetres" to "立方毫米", "cubic feet" to "立方英尺",
        "cubic inches" to "立方英寸",
        "kilometres per hour" to "公里/小时", "metres per second" to "米/秒",
        "miles per hour" to "英里/小时", "feet per second" to "英尺/秒",
        "inches per second" to "英寸/秒", "nautical miles" to "海里",
        "degrees Celsius" to "摄氏度", "degrees Fahrenheit" to "华氏度",
        "kilometres" to "公里", "centimetres" to "厘米", "millimetres" to "毫米",
        "micrometres" to "微米", "nanometres" to "纳米", "metres" to "米",
        "kilograms" to "千克", "milligrams" to "毫克", "micrograms" to "微克",
        "grams" to "克", "pounds" to "磅", "ounces" to "盎司", "stones" to "英石",
        "metric tonnes" to "吨", "US tons" to "美吨",
        "millilitres" to "毫升", "litres" to "升",
        "gallons" to "加仑", "quarts" to "夸脱", "pints" to "品脱", "cups" to "杯",
        "fluid ounces" to "液量盎司", "tablespoons" to "汤匙", "teaspoons" to "茶匙",
        "milliseconds" to "毫秒", "microseconds" to "微秒", "nanoseconds" to "纳秒",
        "seconds" to "秒", "minutes" to "分钟", "hours" to "小时",
        "days" to "天", "weeks" to "周", "months" to "月", "years" to "年",
        "kilobytes" to "千字节", "megabytes" to "兆字节", "gigabytes" to "吉字节",
        "terabytes" to "太字节", "kibibytes" to "KiB", "mebibytes" to "MiB",
        "gibibytes" to "GiB", "tebibytes" to "TiB", "bytes" to "字节", "bits" to "比特",
        "kilojoules" to "千焦", "kilocalories" to "千卡", "calories" to "卡",
        "joules" to "焦耳", "watt-hours" to "瓦时", "kilowatt-hours" to "千瓦时",
        "electronvolts" to "电子伏", "watts" to "瓦", "kilowatts" to "千瓦",
        "milliwatts" to "毫瓦", "horsepower" to "马力",
        "kilopascals" to "千帕", "megapascals" to "兆帕", "pascals" to "帕",
        "millibars" to "毫巴", "atmospheres" to "标准大气压",
        "millimetres of mercury" to "毫米汞柱", "radians" to "弧度",
        "degrees" to "度", "gradians" to "百分度", "revolutions per minute" to "转/分",
        "revolutions" to "转", "kilohertz" to "千赫", "megahertz" to "兆赫",
        "gigahertz" to "吉赫", "hertz" to "赫兹", "kelvin" to "开尔文",
        "miles" to "英里", "yards" to "码", "feet" to "英尺", "inches" to "英寸",
    ).sortedByDescending { it.first.length }

    private fun localizeUnitResult(raw: String): String {
        var s = raw
        for ((en, zh) in zhUnitDisplayNames) {
            s = s.replace(en, zh)
        }
        return s.replace(Regex("\\s+"), " ").trim()
    }

    // ==================== 数据候选 ====================

    private data class ExtQuery(val ext: String, val nameQuery: String)

    private val extPattern = Regex("^ext:([a-zA-Z0-9]{1,10})(?:\\s+(.*))?$", RegexOption.IGNORE_CASE)

    private fun parseExtensionQuery(q: String): ExtQuery? {
        extPattern.matchEntire(q)?.let { m ->
            return ExtQuery(m.groupValues[1].lowercase(Locale.ROOT), m.groupValues[2].trim())
        }
        return null
    }

    /** 转义 LIKE 通配符，避免用户输入 % / _ 变成通配符。 */
    private fun escapeLike(s: String): String = s.replace("\\", "\\\\")
        .replace("%", "\\%").replace("_", "\\_")

    private fun loadFileCandidates(context: Context, q: String, ext: ExtQuery?): List<DeviceFile> {
        val base = MediaStore.Files.getContentUri("external")
        // v7.29: sortOrder 不能带 LIMIT（ContentResolver 会抛 "Invalid token LIMIT"），
        // 上限改在游标读取循环里控制。
        val relPathCol = if (android.os.Build.VERSION.SDK_INT >= 29)
            MediaStore.Files.FileColumns.RELATIVE_PATH else null
        val proj = buildList {
            add(MediaStore.Files.FileColumns._ID)
            add(MediaStore.Files.FileColumns.DISPLAY_NAME)
            add(MediaStore.Files.FileColumns.MIME_TYPE)
            add(MediaStore.Files.FileColumns.DATE_MODIFIED)
            if (relPathCol != null) add(relPathCol)
        }.toTypedArray()
        val sel: String
        val args: Array<String>
        if (ext != null) {
            sel = "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE ? ESCAPE '\\'"
            args = arrayOf("%.${escapeLike(ext.ext)}")
        } else {
            val token = q.split(Regex("\\s+")).firstOrNull { it.length >= 2 } ?: q
            sel = "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE ? ESCAPE '\\'"
            args = arrayOf("%${escapeLike(token)}%")
        }
        val out = ArrayList<DeviceFile>(512)
        context.contentResolver.query(
            base, proj, sel, args, "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"
        )?.use { cur ->
            val iId = cur.getColumnIndex(MediaStore.Files.FileColumns._ID)
            val iName = cur.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
            val iMime = cur.getColumnIndex(MediaStore.Files.FileColumns.MIME_TYPE)
            val iDate = cur.getColumnIndex(MediaStore.Files.FileColumns.DATE_MODIFIED)
            val iRel = if (relPathCol != null) cur.getColumnIndex(relPathCol) else -1
            while (cur.moveToNext() && out.size < 2000) {
                val name = if (iName >= 0) cur.getString(iName) ?: "" else ""
                if (name.isEmpty()) continue
                val id = if (iId >= 0) cur.getLong(iId) else continue
                val mime = if (iMime >= 0) cur.getString(iMime) else null
                val date = if (iDate >= 0) cur.getLong(iDate) else 0L
                val rel = if (iRel >= 0) cur.getString(iRel) else null
                out.add(DeviceFile(
                    uri = ContentUris.withAppendedId(base, id),
                    displayName = name,
                    mimeType = mime,
                    lastModified = date,
                    isDirectory = mime == "vnd.android.document/directory",
                    relativePath = rel,
                ))
            }
        }
        return out
    }

    private fun loadApps(context: Context): List<AppInfo> {
        val now = System.currentTimeMillis()
        appCache?.takeIf { now - it.atMs < 300_000L }?.let { return it.apps }
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        val seen = ConcurrentHashMap.newKeySet<String>()
        val apps = ArrayList<AppInfo>(resolved.size)
        for (ri in resolved) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (!seen.add(pkg)) continue
            val ai: ApplicationInfo = ri.activityInfo.applicationInfo
            val label = runCatching { ri.loadLabel(pm)?.toString() ?: pkg }.getOrDefault(pkg)
            apps.add(AppInfo(
                appName = label,
                packageName = pkg,
                lastUsedTime = 0L,
                totalTimeInForeground = 0L,
                firstInstallTime = 0L,
                lastUpdateTime = 0L,
                isSystemApp = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
            ))
        }
        appCache = AppSnapshot(apps, now)
        return apps
    }

    @JvmStatic
    fun execute(context: Context, action: String): Boolean {
        lastError = null
        val idx = action.indexOf(':')
        // v7.35: notifperm / notifclear 为无冒号独立动作，不能在此被当成格式无效拦截
        val kind = if (idx > 0) action.substring(0, idx) else action
        val payload = if (idx > 0) action.substring(idx + 1) else ""
        return runCatching {
            when (kind) {
                "app" -> {
                    val intent = context.packageManager.getLaunchIntentForPackage(payload)
                    if (intent == null) {
                        lastError = "找不到启动入口"
                        return false
                    }
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    true
                }
                "file", "web", "contact" -> {
                    val uri = Uri.parse(payload)
                    val intent = Intent(Intent.ACTION_VIEW, uri)
                    if (kind == "file") {
                        // MediaStore content:// 由系统 ContentResolver 推断 MIME 更可靠
                        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } else if (kind == "contact") {
                        intent.action = Intent.ACTION_DIAL
                    }
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    true
                }
                "filechooser" -> {
                    val uri = Uri.parse(payload)
                    val view = Intent(Intent.ACTION_VIEW, uri).apply {
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (view.resolveActivity(context.packageManager) == null) {
                        lastError = "没有可打开此文件的应用"
                        return false
                    }
                    val chooser = Intent.createChooser(view, "选择打开方式").apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(chooser)
                    true
                }
                "setting" -> {
                    val intent = Intent.parseUri(payload, Intent.URI_INTENT_SCHEME)
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    true
                }
                "shortcut" -> QuickSearchSources.startShortcut(context, payload)
                "perm" -> {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:" + context.packageName)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    true
                }
                "alarm" -> {
                    val time = QuickSearchDateTimeTools.parseAlarmTime(payload)
                    if (time == null || !com.tk.quicksearch.tools.setAlarm.SetAlarmHandler.launchSetAlarm(context, time)) {
                        lastError = "无可用时钟应用"
                        return false
                    }
                    true
                }
                "timer" -> {
                    val seconds = payload.toIntOrNull()
                    if (seconds == null || seconds <= 0 ||
                        !com.tk.quicksearch.tools.setAlarm.StartTimerHandler.launchStartTimer(context, seconds)) {
                        lastError = "无可用时钟应用"
                        return false
                    }
                    true
                }
                "calendar" -> {
                    val eventId = payload.toLongOrNull()
                    if (eventId == null) {
                        lastError = "事件 ID 无效"
                        return false
                    }
                    val intent = Intent(Intent.ACTION_VIEW,
                        ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId)).apply {
                        type = "vnd.android.cursor.item/event"
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    true
                }
                "bookmark" -> {
                    if (!com.tk.quicksearch.search.data.bookmarks.BookmarkUrls.isWebUrl(payload)) {
                        lastError = "书签链接无效"
                        return false
                    }
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(payload)).apply {
                        addCategory(Intent.CATEGORY_BROWSABLE)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    true
                }
                "history", "note" -> {
                    // 由 SlotPanels 拦截回填输入框 / 打开笔记编辑弹窗；此处仅兜底。
                    true
                }
                "trigger" -> execute(context, payload)
                "notifperm" -> {
                    val ok = QuickSearchNotificationHistory.openSettings(context)
                    if (!ok) lastError = QuickSearchNotificationHistory.lastOpenError
                    ok
                }
                "notifclear" -> {
                    QuickSearchNotificationHistory.clearAll(context)
                    true
                }
                "notif" -> {
                    val entry = QuickSearchNotificationHistory.list(context)
                        .firstOrNull { it.postTime.toString() == payload }
                    val pkg = entry?.packageName
                    val launch = pkg?.let { context.packageManager.getLaunchIntentForPackage(it) }
                    if (launch == null) {
                        lastError = "找不到通知来源应用"
                        return false
                    }
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launch)
                    true
                }
                "reminder" -> {
                    when {
                        payload.startsWith("add:") -> {
                            val created = QuickSearchReminders.add(context, payload.substring(4))
                            if (created == null) lastError = "未识别提醒时间（如：明天下午3点 开会）"
                            created != null
                        }
                        payload.startsWith("done:") ->
                            QuickSearchReminders.toggleDone(context, payload.substring(5).toLongOrNull() ?: -1L)
                        payload.startsWith("delete:") -> {
                            QuickSearchReminders.remove(context, payload.substring(7).toLongOrNull() ?: -1L)
                            true
                        }
                        else -> QuickSearchReminders.toggleDone(
                            context, payload.toLongOrNull() ?: -1L,
                        )
                    }
                }
                "contactapp" -> {
                    val sep = payload.indexOf('|')
                    if (sep <= 0) {
                        lastError = "联系人动作无效"
                        return false
                    }
                    val kind = payload.substring(0, sep)
                    val num = payload.substring(sep + 1)
                    val clean = num.replace(Regex("[\\s\\-+()]"), "")
                    val intent: Intent = when (kind) {
                        "whatsapp_msg" -> Intent(Intent.ACTION_VIEW,
                            Uri.parse("https://wa.me/" + clean.removePrefix("+"))).setPackage("com.whatsapp")
                        "whatsapp_call" -> Intent(Intent.ACTION_VIEW,
                            Uri.parse("https://wa.me/" + clean.removePrefix("+") + "?call=true")).setPackage("com.whatsapp")
                        "telegram_msg" -> Intent(Intent.ACTION_VIEW,
                            Uri.parse("tg://resolve?phone=" + Uri.encode(clean))).setPackage("org.telegram.messenger")
                        "telegram_call" -> Intent(Intent.ACTION_VIEW,
                            Uri.parse("tg://resolve?phone=" + Uri.encode(clean) + "&call=1")).setPackage("org.telegram.messenger")
                        "signal_msg" -> Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + clean))
                            .setPackage("org.signal")
                        "meet_call" -> Intent("com.google.android.apps.tachyon.action.CALL")
                            .setData(Uri.parse("tel:" + clean)).setPackage("com.google.android.apps.tachyon")
                        else -> {
                            lastError = "不支持的联系人动作"
                            return false
                        }
                    }
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    true
                }
                else -> {
                    lastError = "未知动作类型"
                    false
                }
            }
        }.getOrElse { t ->
            lastError = when (t) {
                is android.content.ActivityNotFoundException -> "无匹配应用"
                is java.lang.SecurityException -> "无启动权限（需默认启动器）"
                else -> t.message?.take(60) ?: t.javaClass.simpleName
            }
            false
        }
    }
}

private object FileTypeUtilsType {
    fun of(f: DeviceFile): com.tk.quicksearch.search.models.FileType =
        com.tk.quicksearch.search.models.FileTypeUtils.getFileType(f)
}

private object FileTypeUtilsLabel {
    fun label(t: com.tk.quicksearch.search.models.FileType): String = t.name.lowercase(Locale.ROOT).replaceFirstChar {
        if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString()
    }
}
