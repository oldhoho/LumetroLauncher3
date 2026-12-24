package com.tk.quicksearch

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * v7.40: 移植 DailyHot（https://github.com/HY-hyden/DailyHot.git）数据层到「新闻」页。
 * 六大公开热榜源（微博/百度/抖音/今日头条/B站/澎湃新闻），纯原生 HttpURLConnection +
 * org.json + SharedPreferences，零 Compose/Room/Hilt/OkHttp 新依赖、零模型 token。
 * 保留上游抓取解析、去重/热度排序、娱乐与主题分类、关注关键词、每日快照、历史搜索、
 * 收藏与感想笔记、跨平台热点聚合；失败源保留旧缓存，断网回退缓存。
 */
object QuickSearchDailyHot {

    const val MAX_PER_SOURCE = 15
    const val CACHE_TTL_MS = 10 * 60 * 1000L
    private const val MAX_SNAPSHOT_DAYS = 14
    private const val HTTP_TIMEOUT_MS = 7000
    private const val FETCH_WAIT_MS = 12000L

    @JvmField
    val SOURCE_KEYS = arrayOf("weibo", "baidu", "douyin", "toutiao", "bilibili", "thepaper")

    @JvmField
    val SOURCE_NAMES = arrayOf("微博", "百度", "抖音", "今日头条", "B站", "澎湃新闻")

    @JvmField
    val SOURCE_COLORS = intArrayOf(
        0xFFE6162D.toInt(), 0xFF2D3FE1.toInt(), 0xFF1A1C24.toInt(),
        0xFFE8622A.toInt(), 0xFF00A1D6.toInt(), 0xFFD8433C.toInt(),
    )

    data class HotItem(
        val source: String,     // SOURCE_KEYS 之一
        val rank: Int,
        val title: String,
        val heat: Long,
        val url: String,
        val date: String,
        val fetchedAt: Long,
        val entertainment: Boolean,
        val tags: String,       // '|' 分隔，与上游 relevanceTags 一致
    ) {
        val key: String get() = normalizeTitle(title)
        val sourceName: String get() = sourceDisplayName(source)
    }

    data class SourceStatus(
        val source: String,
        val ok: Boolean,
        val message: String?,
        val count: Int,
    )

    data class Outcome(
        val items: List<HotItem>,
        val statuses: List<SourceStatus>,
        val fetchedAt: Long,
        val fromCache: Boolean,
    )

    data class Cluster(
        val title: String,
        val sourceNames: List<String>,
        val score: Int,
        val items: List<HotItem>,
    )

    // ==================== 上游模型 / 分类 ====================

    private val ENTERTAINMENT_KEYWORDS = listOf(
        "明星", "艺人", "演员", "歌手", "偶像", "爱豆", "粉丝", "综艺", "电视剧",
        "电影", "红毯", "演唱会", "剧组", "票房", "导演", "恋情", "分手", "离婚",
        "结婚", "官宣", "造型", "首映", "选秀", "出道", "塌房", "短剧", "八卦",
    )

    private val RELEVANCE_GROUPS = listOf(
        "考公/时政" to listOf("总书记", "国务院", "外交部", "政策", "政府", "中央", "纪委", "监委", "就业", "民生", "经济", "金融", "市场", "消费", "军方"),
        "考研/教育" to listOf("教育", "教师", "考试", "考研", "高考", "学校", "大学", "学习", "轮岗"),
        "AI/科技" to listOf("AI", "人工智能", "芯片", "机器人", "大模型", "DeepSeek", "OpenAI", "ChatGPT", "英伟达", "科技"),
        "学习/知识管理" to listOf("学习", "知识", "笔记", "阅读", "读书", "Obsidian", "方法", "思维"),
        "游戏" to listOf("游戏", "手游", "端游", "主机", "Steam", "PS5", "Switch", "Xbox", "电竞", "版本更新", "新皮肤", "攻略", "抽卡"),
        "效率/工具" to listOf("工具", "效率", "软件", "App", "手机", "电脑", "办公"),
    )

    @JvmStatic
    fun normalizeTitle(value: String): String {
        val sb = StringBuilder()
        for (ch in value) if (ch.isLetterOrDigit()) sb.append(ch.lowercaseChar())
        return sb.toString()
    }

    @JvmStatic
    fun sourceDisplayName(source: String): String {
        val i = SOURCE_KEYS.indexOf(source)
        return if (i >= 0) SOURCE_NAMES[i] else source
    }

    @JvmStatic
    fun sourceColor(source: String): Int {
        val i = SOURCE_KEYS.indexOf(source)
        return if (i >= 0) SOURCE_COLORS[i] else 0xFF6E86C9.toInt()
    }

    @JvmStatic
    fun todayInChina(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date(System.currentTimeMillis() + 8 * 3600 * 1000L))

    @JvmStatic
    fun formatHeat(heat: Long): String = when {
        heat >= 100_000_000L -> String.format(Locale.ROOT, "%.1f亿", heat / 100_000_000.0)
        heat >= 10_000L -> String.format(Locale.ROOT, "%.1f万", heat / 10_000.0)
        heat > 0L -> heat.toString()
        else -> ""
    }

    private fun classify(title: String): Pair<Boolean, String> {
        val lower = title.lowercase(Locale.ROOT)
        val ent = ENTERTAINMENT_KEYWORDS.any { lower.contains(it.lowercase(Locale.ROOT)) }
        val tags = RELEVANCE_GROUPS.mapNotNull { (label, kws) ->
            label.takeIf { kws.any { k -> lower.contains(k.lowercase(Locale.ROOT)) } }
        }.joinToString("|")
        return ent to tags
    }

    // ==================== 网络与六源解析（1:1 移植 DailyHot adapters） ====================

    private fun fetchJson(url: String, referer: String): JSONObject {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = HTTP_TIMEOUT_MS
            readTimeout = HTTP_TIMEOUT_MS
            requestMethod = "GET"
            setRequestProperty("Referer", referer)
            setRequestProperty("Accept", "application/json,text/plain,*/*")
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36",
            )
            instanceFollowRedirects = true
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val reader = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
            val body = reader.use { it.readText() }
            if (body.isBlank()) throw IllegalStateException("响应体为空")
            return JSONObject(body)
        } finally {
            conn.disconnect()
        }
    }

    private fun JSONObject.obj(key: String): JSONObject? = optJSONObject(key)

    private fun JSONObject.arr(key: String): JSONArray? = optJSONArray(key)

    private fun JSONObject.str(key: String): String? =
        opt(key)?.toString()?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

    private fun JSONObject.lng(key: String): Long {
        val v = opt(key) ?: return 0L
        return when (v) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull() ?: v.toDoubleOrNull()?.toLong() ?: 0L
            else -> 0L
        }
    }

    private fun JSONObject.intVal(key: String): Int = lng(key).toInt()

    private fun JSONObject.bool(key: String): Boolean =
        opt(key)?.toString()?.equals("true", ignoreCase = true) == true

    private fun encode(s: String): String =
        URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun makeItem(
        source: String,
        date: String,
        rank: Int,
        title: String,
        heat: Long,
        url: String,
        now: Long,
    ): HotItem {
        val (ent, tags) = classify(title)
        return HotItem(source, rank, title, heat, url, date, now, ent, tags)
    }

    private fun normalizeItems(items: List<HotItem>): List<HotItem> {
        val seen = HashSet<String>()
        val out = ArrayList<HotItem>(MAX_PER_SOURCE)
        for (item in items) {
            val k = item.key
            if (k.isEmpty() || !seen.add(k)) continue
            out.add(item)
            if (out.size >= MAX_PER_SOURCE) break
        }
        return out.mapIndexed { i, it -> it.copy(rank = i + 1) }
    }

    private fun fetchWeibo(date: String, now: Long): List<HotItem> {
        val root = fetchJson("https://weibo.com/ajax/side/hotSearch", "https://weibo.com/")
        val entries = root.obj("data")?.arr("realtime") ?: throw IllegalStateException("微博缺少 realtime 数据")
        val out = ArrayList<HotItem>()
        for (i in 0 until entries.length()) {
            val e = entries.optJSONObject(i) ?: continue
            if (e.bool("is_ad")) continue
            val title = e.str("note") ?: e.str("word") ?: continue
            val rank = e.intVal("realpos").takeIf { it > 0 } ?: e.intVal("rank").takeIf { it > 0 } ?: continue
            val word = e.str("word") ?: title
            val heat = e.lng("num").takeIf { it > 0 } ?: e.lng("raw_hot")
            out.add(makeItem("weibo", date, rank, title, heat,
                "https://s.weibo.com/weibo?q=%23${encode(word)}%23", now))
        }
        return normalizeItems(out)
    }

    private fun fetchBaidu(date: String, now: Long): List<HotItem> {
        val root = fetchJson("https://top.baidu.com/api/board?platform=wise&tab=realtime", "https://top.baidu.com/")
        val cards = root.obj("data")?.arr("cards") ?: throw IllegalStateException("百度缺少 cards 数据")
        val flat = ArrayList<JSONObject>()
        for (i in 0 until cards.length()) {
            val blocks = cards.optJSONObject(i)?.arr("content") ?: continue
            for (j in 0 until blocks.length()) {
                val inner = blocks.optJSONObject(j)?.arr("content") ?: continue
                for (k in 0 until inner.length()) {
                    val o = inner.optJSONObject(k) ?: continue
                    flat.add(o)
                }
            }
        }
        val out = ArrayList<HotItem>()
        flat.forEachIndexed { index, e ->
            if (e.bool("isAd") || e.bool("is_ad")) return@forEachIndexed
            val title = e.str("word") ?: e.str("query") ?: return@forEachIndexed
            val rank = e.intVal("index").takeIf { it > 0 } ?: (index + 1)
            val url = e.str("url") ?: "https://www.baidu.com/s?wd=${encode(title)}"
            out.add(makeItem("baidu", date, if (e.bool("isTop")) 1 else rank,
                title, e.lng("hotScore"), url, now))
        }
        return normalizeItems(out)
    }

    private fun fetchDouyin(date: String, now: Long): List<HotItem> {
        val root = fetchJson("https://www.douyin.com/aweme/v1/web/hot/search/list/", "https://www.douyin.com/")
        val entries = root.obj("data")?.arr("word_list") ?: throw IllegalStateException("抖音缺少 word_list 数据")
        val out = ArrayList<HotItem>()
        for (i in 0 until entries.length()) {
            val e = entries.optJSONObject(i) ?: continue
            val title = e.str("word") ?: continue
            val rank = e.intVal("position").takeIf { it > 0 } ?: continue
            val sid = e.str("sentence_id")
            val url = sid?.let { "https://www.douyin.com/hot/$it" }
                ?: "https://www.douyin.com/search/${encode(title)}"
            out.add(makeItem("douyin", date, rank, title, e.lng("hot_value"), url, now))
        }
        return normalizeItems(out)
    }

    private fun fetchToutiao(date: String, now: Long): List<HotItem> {
        val root = fetchJson("https://www.toutiao.com/hot-event/hot-board/?origin=toutiao_pc", "https://www.toutiao.com/")
        val entries = root.arr("data") ?: throw IllegalStateException("今日头条缺少 data 数据")
        val out = ArrayList<HotItem>()
        for (i in 0 until entries.length()) {
            val e = entries.optJSONObject(i) ?: continue
            val title = e.str("Title") ?: e.str("QueryWord") ?: continue
            val cid = e.str("ClusterIdStr") ?: e.str("ClusterId")
            val url = cid?.let { "https://www.toutiao.com/trending/$it/" } ?: e.str("Url") ?: continue
            out.add(makeItem("toutiao", date, i + 1, title, e.lng("HotValue"), url, now))
        }
        return normalizeItems(out)
    }

    private fun fetchBilibili(date: String, now: Long): List<HotItem> {
        val root = fetchJson("https://api.bilibili.com/x/web-interface/popular?pn=1&ps=20", "https://www.bilibili.com/")
        val entries = root.obj("data")?.arr("list") ?: throw IllegalStateException("B站缺少 list 数据")
        val out = ArrayList<HotItem>()
        for (i in 0 until entries.length()) {
            val e = entries.optJSONObject(i) ?: continue
            val title = e.str("title") ?: continue
            val bvid = e.str("bvid")
            val url = bvid?.let { "https://www.bilibili.com/video/$it/" } ?: "https://www.bilibili.com/"
            val heat = e.obj("stat")?.lng("view") ?: 0L
            out.add(makeItem("bilibili", date, i + 1, title, heat, url, now))
        }
        return normalizeItems(out)
    }

    private fun fetchThePaper(date: String, now: Long): List<HotItem> {
        val root = fetchJson("https://cache.thepaper.cn/contentapi/wwwIndex/rightSidebar", "https://www.thepaper.cn/")
        val entries = root.obj("data")?.arr("hotNews") ?: throw IllegalStateException("澎湃新闻缺少 hotNews 数据")
        val out = ArrayList<HotItem>()
        for (i in 0 until entries.length()) {
            val e = entries.optJSONObject(i) ?: continue
            val title = e.str("name") ?: continue
            val contId = e.str("contId") ?: e.str("originalContId") ?: continue
            val heat = e.lng("praiseTimes").takeIf { it > 0 } ?: e.lng("interactionNum")
            out.add(makeItem("thepaper", date, i + 1, title, heat,
                "https://www.thepaper.cn/newsDetail_forward_$contId", now))
        }
        return normalizeItems(out)
    }

    private val FETCHERS: List<(String, Long) -> List<HotItem>> = listOf(
        ::fetchWeibo, ::fetchBaidu, ::fetchDouyin,
        ::fetchToutiao, ::fetchBilibili, ::fetchThePaper,
    )

    // ==================== 缓存 / 快照 / 用户数据 ====================

    private const val PREF_CACHE = "lumetro_dailyhot_cache"
    private const val PREF_USER = "lumetro_dailyhot_user"
    private const val PREF_DATES = "lumetro_dailyhot_dates"

    private fun itemJson(it: HotItem): JSONObject = JSONObject().apply {
        put("source", it.source); put("rank", it.rank); put("title", it.title)
        put("heat", it.heat); put("url", it.url); put("date", it.date)
        put("fetchedAt", it.fetchedAt); put("entertainment", it.entertainment); put("tags", it.tags)
    }

    private fun itemFromJson(o: JSONObject): HotItem = HotItem(
        source = o.optString("source"),
        rank = o.optInt("rank"),
        title = o.optString("title"),
        heat = o.optLong("heat"),
        url = o.optString("url"),
        date = o.optString("date"),
        fetchedAt = o.optLong("fetchedAt"),
        entertainment = o.optBoolean("entertainment"),
        tags = o.optString("tags"),
    )

    private fun parseItems(arr: JSONArray?): List<HotItem> {
        if (arr == null) return emptyList()
        val out = ArrayList<HotItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val t = o.optString("title")
            if (t.isNotEmpty()) out.add(itemFromJson(o))
        }
        return out
    }

    private fun parseStatuses(arr: JSONArray?): List<SourceStatus> {
        if (arr == null) return emptyList()
        val out = ArrayList<SourceStatus>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(SourceStatus(o.optString("source"), o.optBoolean("ok"),
                o.optString("message").takeIf { it.isNotEmpty() }, o.optInt("count")))
        }
        return out
    }

    @JvmStatic
    fun cached(context: Context): Outcome {
        return try {
            val raw = context.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE)
                .getString("data", null) ?: return Outcome(emptyList(), emptyList(), 0L, true)
            val o = JSONObject(raw)
            Outcome(parseItems(o.optJSONArray("items")), parseStatuses(o.optJSONArray("statuses")),
                o.optLong("fetchedAt"), true)
        } catch (t: Throwable) {
            Outcome(emptyList(), emptyList(), 0L, true)
        }
    }

    @JvmStatic
    fun cacheAgeMs(context: Context): Long =
        System.currentTimeMillis() - cached(context).fetchedAt

    private fun saveCache(context: Context, outcome: Outcome) {
        try {
            val o = JSONObject().apply {
                put("fetchedAt", outcome.fetchedAt)
                val items = JSONArray(); outcome.items.forEach { items.put(itemJson(it)) }; put("items", items)
                val st = JSONArray(); outcome.statuses.forEach { s ->
                    st.put(JSONObject().apply {
                        put("source", s.source); put("ok", s.ok)
                        put("message", s.message ?: ""); put("count", s.count)
                    })
                }; put("statuses", st)
            }
            context.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE)
                .edit().putString("data", o.toString()).apply()
            // 每日快照：按中国时区日期存最有代表性的一次抓取（有界 14 天）
            val date = outcome.items.firstOrNull()?.date ?: todayInChina()
            context.getSharedPreferences("${PREF_SNAP}_$date", Context.MODE_PRIVATE)
                .edit().putString("data", o.toString()).apply()
            val datesPref = context.getSharedPreferences(PREF_DATES, Context.MODE_PRIVATE)
            val dates = LinkedHashSet(datesPref.getStringSet("dates", emptySet()).orEmpty())
            dates.add(date)
            val sorted = dates.sortedDescending()
            val keep = sorted.take(MAX_SNAPSHOT_DAYS)
            for (old in sorted.drop(MAX_SNAPSHOT_DAYS)) {
                context.getSharedPreferences("${PREF_SNAP}_$old", Context.MODE_PRIVATE)
                    .edit().clear().apply()
            }
            datesPref.edit().putStringSet("dates", keep.toSet()).apply()
        } catch (t: Throwable) { /* 缓存写失败不影响展示 */ }
    }

    private const val PREF_SNAP = "lumetro_dailyhot_snap"

    @JvmStatic
    fun historyDates(context: Context): List<String> =
        context.getSharedPreferences(PREF_DATES, Context.MODE_PRIVATE)
            .getStringSet("dates", emptySet()).orEmpty().sortedDescending()

    @JvmStatic
    fun historyItems(context: Context, date: String): List<HotItem> {
        return try {
            val raw = context.getSharedPreferences("${PREF_SNAP}_$date", Context.MODE_PRIVATE)
                .getString("data", null) ?: return emptyList()
            parseItems(JSONObject(raw).optJSONArray("items"))
        } catch (t: Throwable) { emptyList() }
    }

    @JvmStatic
    fun searchHistory(context: Context, query: String, limit: Int): List<HotItem> {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return emptyList()
        val out = ArrayList<HotItem>()
        for (date in historyDates(context)) {
            for (it in historyItems(context, date)) {
                if (it.title.lowercase(Locale.ROOT).contains(q) || it.sourceName.contains(q)) {
                    out.add(it)
                    if (out.size >= limit) return out
                }
            }
        }
        return out
    }

    private fun userJson(context: Context): JSONObject {
        val raw = context.getSharedPreferences(PREF_USER, Context.MODE_PRIVATE)
            .getString("data", null) ?: return JSONObject()
        return try { JSONObject(raw) } catch (t: Throwable) { JSONObject() }
    }

    private fun saveUser(context: Context, o: JSONObject) {
        context.getSharedPreferences(PREF_USER, Context.MODE_PRIVATE)
            .edit().putString("data", o.toString()).apply()
    }

    @JvmStatic
    fun isFavorite(context: Context, key: String): Boolean =
        userJson(context).optJSONObject("favorites")?.has(key) == true

    @JvmStatic
    fun toggleFavorite(context: Context, item: HotItem): Boolean {
        val o = userJson(context)
        val favs = o.optJSONObject("favorites") ?: JSONObject().also { o.put("favorites", it) }
        val k = item.key
        return if (favs.has(k)) {
            favs.remove(k); saveUser(context, o); false
        } else {
            val entry = itemJson(item)
            entry.put("favoriteAt", System.currentTimeMillis())
            favs.put(k, entry); saveUser(context, o); true
        }
    }

    @JvmStatic
    fun favoriteItems(context: Context): List<HotItem> {
        val favs = userJson(context).optJSONObject("favorites") ?: return emptyList()
        val out = ArrayList<HotItem>()
        val keys = favs.keys()
        while (keys.hasNext()) out.add(itemFromJson(favs.getJSONObject(keys.next())))
        return out.sortedByDescending { it.fetchedAt }
    }

    /** v7.42: 收藏备注（对应上游 FavoriteEntity.note）。旧版纯 itemJson 无 note 时返回空串。 */
    @JvmStatic
    fun getFavoriteNote(context: Context, key: String): String =
        userJson(context).optJSONObject("favorites")?.optJSONObject(key)?.optString("note", "") ?: ""

    @JvmStatic
    fun saveFavoriteNote(context: Context, item: HotItem, note: String) {
        val o = userJson(context)
        val favs = o.optJSONObject("favorites") ?: JSONObject().also { o.put("favorites", it) }
        val k = item.key
        val entry = favs.optJSONObject(k) ?: itemJson(item).also { favs.put(k, it) }
        val text = note.trim()
        if (text.isEmpty()) entry.remove("note") else entry.put("note", text)
        saveUser(context, o)
    }

    @JvmStatic
    fun getNote(context: Context, key: String): String {
        val v = userJson(context).optJSONObject("notes")?.opt(key) ?: return ""
        return if (v is JSONObject) v.optString("content", "") else v.toString()
    }

    private fun noteEntry(context: Context, key: String, item: HotItem? = null): JSONObject? {
        val o = userJson(context)
        val notes = o.optJSONObject("notes") ?: JSONObject().also { o.put("notes", it) }
        val cur = notes.opt(key)
        if (cur is JSONObject) return cur
        val obj = JSONObject()
        if (cur != null) obj.put("content", cur.toString())
        item?.let {
            obj.put("title", it.title); obj.put("url", it.url); obj.put("source", it.source)
            obj.put("date", it.date); obj.put("heat", it.heat); obj.put("rank", it.rank)
        }
        return obj
    }

    @JvmStatic
    fun saveNote(context: Context, key: String, text: String) {
        val o = userJson(context)
        val notes = o.optJSONObject("notes") ?: JSONObject().also { o.put("notes", it) }
        if (text.trim().isEmpty()) {
            notes.remove(key)
        } else {
            val entry = noteEntry(context, key)
            entry?.put("content", text.trim())
            entry?.put("updatedAt", System.currentTimeMillis())
            notes.put(key, entry ?: JSONObject().put("content", text.trim())
                .put("updatedAt", System.currentTimeMillis()))
        }
        saveUser(context, o)
    }

    /** v7.42: 感想 + 用户自定义标签（'|' 分隔，对应上游 NewsNoteEntity.tags / NotesFormat）。 */
    @JvmStatic
    fun saveNoteWithTags(context: Context, item: HotItem, text: String, tags: String) {
        val o = userJson(context)
        val notes = o.optJSONObject("notes") ?: JSONObject().also { o.put("notes", it) }
        val k = item.key
        if (text.trim().isEmpty()) {
            notes.remove(k)
        } else {
            val entry = noteEntry(context, k, item) ?: JSONObject()
            entry.put("content", text.trim())
            entry.put("title", item.title); entry.put("url", item.url)
            entry.put("source", item.source); entry.put("date", item.date)
            entry.put("heat", item.heat); entry.put("rank", item.rank)
            entry.put("updatedAt", System.currentTimeMillis())
            val parsed = parseNoteTags(tags)
            if (parsed.isEmpty()) entry.remove("tags") else entry.put("tags", parsed.joinToString("|"))
            notes.put(k, entry)
        }
        saveUser(context, o)
    }

    @JvmStatic
    fun parseNoteTags(value: String?): List<String> =
        (value ?: "").split('|', ',', '，', '、', ' ').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    @JvmStatic
    fun getNoteTags(context: Context, key: String): List<String> {
        val v = userJson(context).optJSONObject("notes")?.opt(key) ?: return emptyList()
        return if (v is JSONObject) parseNoteTags(v.optString("tags", "")) else emptyList()
    }

    @JvmStatic
    fun allNoteTags(context: Context): List<String> {
        val notes = userJson(context).optJSONObject("notes") ?: return emptyList()
        val out = LinkedHashSet<String>()
        val keys = notes.keys()
        while (keys.hasNext()) {
            val v = notes.opt(keys.next())
            if (v is JSONObject) out.addAll(parseNoteTags(v.optString("tags", "")))
        }
        return out.sorted()
    }

    /** 供笔记按标签筛选：返回带自定义标签的感想条目 key -> content。 */
    @JvmStatic
    fun noteEntries(context: Context): List<NoteRecord> {
        val notes = userJson(context).optJSONObject("notes") ?: return emptyList()
        val out = ArrayList<NoteRecord>()
        val keys = notes.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = notes.opt(k) ?: continue
            if (v is JSONObject) {
                out.add(NoteRecord(k, v.optString("title", k), v.optString("url", ""),
                    v.optString("source", ""), v.optString("date", ""),
                    v.optString("content", ""), parseNoteTags(v.optString("tags", "")),
                    v.optLong("updatedAt", 0L)))
            } else {
                out.add(NoteRecord(k, k, "", "", "", v.toString(), emptyList(), 0L))
            }
        }
        return out.sortedByDescending { it.updatedAt }
    }

    data class NoteRecord(
        val key: String, val title: String, val url: String, val source: String,
        val date: String, val content: String, val tags: List<String>, val updatedAt: Long,
    )

    /** 对应上游 buildNotesMarkdown：导出全部感想为 Markdown。 */
    @JvmStatic
    fun buildNotesMarkdown(context: Context): String = buildString {
        appendLine("# DailyHot 我的笔记")
        appendLine()
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)
        for (n in noteEntries(context)) {
            appendLine("## ${n.title}")
            appendLine()
            if (n.source.isNotEmpty()) appendLine("- 来源：${sourceDisplayName(n.source)}")
            if (n.updatedAt > 0L) appendLine("- 更新时间：${fmt.format(Date(n.updatedAt))}")
            if (n.tags.isNotEmpty()) appendLine("- 标签：${n.tags.joinToString("、")}")
            if (n.url.isNotEmpty()) appendLine("- 原文：${n.url}")
            appendLine()
            appendLine(n.content)
            appendLine()
        }
    }

    @JvmStatic
    fun notedItems(context: Context): List<Pair<String, String>> {
        // Java 侧用 notedKeys / getNote 访问；此重载供 Kotlin 使用
        return noteEntries(context).map { it.key to it.content }
    }

    @JvmStatic
    fun notedKeys(context: Context): List<String> {
        val notes = userJson(context).optJSONObject("notes") ?: return emptyList()
        val out = ArrayList<String>()
        val keys = notes.keys()
        while (keys.hasNext()) out.add(keys.next())
        return out
    }

    // ==================== 设置 / 快照开关 ====================

    @JvmStatic
    fun settings(context: Context): JSONObject =
        userJson(context).optJSONObject("settings") ?: JSONObject()

    @JvmStatic
    fun setSetting(context: Context, key: String, value: Any?) {
        val o = userJson(context)
        val s = o.optJSONObject("settings") ?: JSONObject().also { o.put("settings", it) }
        if (value == null) s.remove(key) else s.put(key, value)
        saveUser(context, o)
    }

    @JvmStatic
    fun dailySnapshotEnabled(context: Context): Boolean =
        settings(context).optBoolean("dailySnapshot", true)

    // ==================== 数据导入导出（供加密 ZIP 备份） ====================

    @JvmStatic
    fun exportPayload(context: Context): JSONObject {
        val o = JSONObject()
        o.put("schemaVersion", 2)
        o.put("createdAt", System.currentTimeMillis())
        o.put("cache", context.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE).getString("data", null) ?: "")
        val snaps = JSONObject()
        for (d in historyDates(context)) {
            val raw = context.getSharedPreferences("${PREF_SNAP}_$d", Context.MODE_PRIVATE)
                .getString("data", null)
            if (raw != null) snaps.put(d, raw)
        }
        o.put("snapshots", snaps)
        o.put("user", userJson(context).toString())
        return o
    }

    @JvmStatic
    fun importPayload(context: Context, payload: JSONObject): Int {
        val cache = payload.optString("cache", "")
        if (cache.isNotEmpty()) {
            context.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE)
                .edit().putString("data", cache).apply()
        }
        val snaps = payload.optJSONObject("snapshots")
        val dates = LinkedHashSet<String>()
        if (snaps != null) {
            val keys = snaps.keys()
            while (keys.hasNext()) {
                val d = keys.next()
                val raw = snaps.optString(d, "")
                if (raw.isNotEmpty() && d.matches(Regex("\\d{4}-\\d{2}-\\d{2}"))) {
                    context.getSharedPreferences("${PREF_SNAP}_$d", Context.MODE_PRIVATE)
                        .edit().putString("data", raw).apply()
                    dates.add(d)
                }
            }
        }
        if (dates.isNotEmpty()) {
            val keep = dates.sortedDescending().take(MAX_SNAPSHOT_DAYS)
            for (old in dates.sortedDescending().drop(MAX_SNAPSHOT_DAYS)) {
                context.getSharedPreferences("${PREF_SNAP}_$old", Context.MODE_PRIVATE).edit().clear().apply()
            }
            context.getSharedPreferences(PREF_DATES, Context.MODE_PRIVATE)
                .edit().putStringSet("dates", keep.toSet()).apply()
        }
        val user = payload.optString("user", "")
        if (user.isNotEmpty()) {
            // 合并：备份数据补齐当前缺失项，不覆盖本机已有的收藏/感想（保住现有数据）
            val cur = userJson(context)
            val inc = try { JSONObject(user) } catch (t: Throwable) { JSONObject() }
            for (section in arrayOf("favorites", "notes")) {
                val target = cur.optJSONObject(section) ?: JSONObject().also { cur.put(section, it) }
                val incoming = inc.optJSONObject(section)
                if (incoming != null) {
                    val ks = incoming.keys()
                    while (ks.hasNext()) {
                        val k = ks.next()
                        if (!target.has(k)) target.put(k, incoming.opt(k))
                    }
                }
            }
            val kws = LinkedHashSet(followKeywords(context))
            kws.addAll(followKeywordsFrom(inc))
            val arr = JSONArray(); kws.forEach { arr.put(it) }; cur.put("keywords", arr)
            val s = cur.optJSONObject("settings") ?: JSONObject().also { cur.put("settings", it) }
            val incS = inc.optJSONObject("settings")
            if (incS != null) {
                val sk = incS.keys()
                while (sk.hasNext()) { val k = sk.next(); if (!s.has(k)) s.put(k, incS.opt(k)) }
            }
            saveUser(context, cur)
        }
        return dates.size
    }

    private fun followKeywordsFrom(o: JSONObject): List<String> {
        val arr = o.optJSONArray("keywords") ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i).trim()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    @JvmStatic
    fun followKeywords(context: Context): List<String> {
        val arr = userJson(context).optJSONArray("keywords") ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i).trim()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    @JvmStatic
    fun addFollowKeyword(context: Context, keyword: String) {
        val k = keyword.trim()
        if (k.isEmpty()) return
        val o = userJson(context)
        val arr = o.optJSONArray("keywords") ?: JSONArray().also { o.put("keywords", it) }
        val cur = followKeywords(context)
        if (!cur.contains(k)) arr.put(k)
        saveUser(context, o)
    }

    @JvmStatic
    fun removeFollowKeyword(context: Context, keyword: String) {
        val o = userJson(context)
        val arr = JSONArray()
        followKeywords(context).filterNot { it == keyword }.forEach { arr.put(it) }
        o.put("keywords", arr)
        saveUser(context, o)
    }

    @JvmStatic
    fun matchesFollow(title: String, keywords: List<String>): Boolean {
        val lower = title.lowercase(Locale.ROOT)
        return keywords.any { it.isNotBlank() && lower.contains(it.trim().lowercase(Locale.ROOT)) }
    }

    // ==================== 并发抓取（失败源保留旧缓存） ====================

    /** 同步抓取，须在后台线程调用。 */
    @JvmStatic
    fun fetch(context: Context, force: Boolean): Outcome {
        val old = cached(context)
        if (!force && old.fetchedAt > 0L && cacheAgeMs(context) < CACHE_TTL_MS) return old
        val now = System.currentTimeMillis()
        val date = todayInChina()
        val pool = Executors.newFixedThreadPool(SOURCE_KEYS.size)
        val results = arrayOfNulls<Result<List<HotItem>>>(SOURCE_KEYS.size)
        val latch = CountDownLatch(SOURCE_KEYS.size)
        try {
            for (i in SOURCE_KEYS.indices) {
                val idx = i
                pool.submit {
                    try {
                        results[idx] = Result.success(FETCHERS[idx](date, now))
                    } catch (t: Throwable) {
                        results[idx] = Result.failure(t)
                    } finally {
                        latch.countDown()
                    }
                }
            }
            latch.await(FETCH_WAIT_MS, TimeUnit.MILLISECONDS)
        } finally {
            pool.shutdownNow()
        }
        val oldBySource = old.items.groupBy { it.source }
        val statuses = ArrayList<SourceStatus>(SOURCE_KEYS.size)
        val items = ArrayList<HotItem>()
        var anySuccess = false
        for (i in SOURCE_KEYS.indices) {
            val key = SOURCE_KEYS[i]
            val res = results[i]
            if (res != null && res.isSuccess && res.getOrThrow().isNotEmpty()) {
                val got = res.getOrThrow()
                statuses.add(SourceStatus(key, true, null, got.size))
                items.addAll(got)
                anySuccess = true
            } else {
                val msg = res?.exceptionOrNull()?.message ?: "未获取到数据"
                statuses.add(SourceStatus(key, false, msg, 0))
                // 上游 SnapshotMerger 语义：失败源沿用上次成功缓存
                oldBySource[key]?.let { items.addAll(it) }
            }
        }
        // 成功源按归一化热度降序，跨平台排序不改变同源 rank 展示
        val merged = if (anySuccess) Outcome(items, statuses, now, false) else old
        if (anySuccess) saveCache(context, merged)
        return merged
    }

    // ==================== 归一化热度排序（移植 Ranking.kt） ====================

    /** 各源内热度归一化到 0–100，解决微博千万级与澎湃无 heat 混排失真。 */
    @JvmStatic
    fun normalizedHeatScore(item: HotItem, maxHeatBySource: Map<String, Long>): Int {
        val max = maxHeatBySource[item.source] ?: 0L
        return if (max <= 0L || item.heat <= 0L) 0 else ((item.heat * 100.0) / max).toInt().coerceIn(0, 100)
    }

    @JvmStatic
    fun maxHeatBySource(items: List<HotItem>): Map<String, Long> =
        items.groupBy { it.source }.mapValues { (_, list) -> list.maxOfOrNull { it.heat } ?: 0L }

    /** 对应上游 sortByNormalizedHeat：归一化分数 → 原始热度 → 源顺序 → 名次。 */
    @JvmStatic
    fun sortByNormalizedHeat(items: List<HotItem>): List<HotItem> {
        val maxima = maxHeatBySource(items)
        val order = SOURCE_KEYS.toList()
        return items.sortedWith(
            compareByDescending<HotItem> { normalizedHeatScore(it, maxima) }
                .thenByDescending { it.heat }
                .thenBy { order.indexOf(it.source).let { i -> if (i < 0) 99 else i } }
                .thenBy { it.rank }
        )
    }

    // ==================== 跨平台热点聚合（移植 CrossPlatformClusterer） ====================

    @JvmStatic
    fun cluster(items: List<HotItem>, limit: Int): List<Cluster> {
        val byHeat = items.sortedByDescending { it.heat }
        val clusters = ArrayList<MutableList<HotItem>>()
        for (item in byHeat) {
            val existing = clusters.firstOrNull { cl ->
                cl.none { it.source == item.source } && cl.any { similarTitle(it.title, item.title) }
            }
            if (existing == null) clusters.add(mutableListOf(item)) else existing.add(item)
        }
        return clusters
            .filter { it.map { x -> x.source }.distinct().size >= 2 }
            .map { cl ->
                val normalizedScore = cl.map { maxOf(0, MAX_PER_SOURCE - it.rank) * 10 }
                val score = normalizedScore.sum() / cl.size + cl.map { it.source }.distinct().size * 100
                Cluster(
                    title = cl.maxByOrNull { it.heat }?.title ?: "",
                    sourceNames = cl.map { it.sourceName }.distinct(),
                    score = score,
                    items = cl.sortedByDescending { it.heat },
                )
            }
            .sortedByDescending { it.score }
            .take(limit)
    }

    private fun similarTitle(first: String, second: String): Boolean {
        val a = normalizeTitle(first)
        val b = normalizeTitle(second)
        if (a.length < 4 || b.length < 4) return false
        val shorter = minOf(a.length, b.length)
        if (shorter >= 5 && (a.contains(b) || b.contains(a))) return true
        val ag = charBigrams(a)
        val bg = charBigrams(b)
        if (ag.isEmpty() || bg.isEmpty()) return false
        val common = ag.intersect(bg).size
        val union = ag.union(bg).size
        return common >= 3 && union > 0 && common.toDouble() / union >= 0.32
    }

    private fun charBigrams(v: String): Set<String> =
        (1 until v.length).mapTo(HashSet()) { v.substring(it - 1, it + 1) }

    @JvmStatic
    fun openUrl(context: Context, url: String): Boolean {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        return try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
            true
        } catch (t: Throwable) {
            false
        }
    }
}
