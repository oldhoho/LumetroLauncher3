package com.tk.quicksearch

import android.content.Context
import com.tk.quicksearch.search.data.bookmarks.BookmarkHtmlParser
import com.tk.quicksearch.search.data.bookmarks.BookmarkHtmlWriter
import com.tk.quicksearch.search.data.bookmarks.BookmarkUrls
import com.tk.quicksearch.search.models.BookmarkInfo
import com.tk.quicksearch.search.utils.FuzzyMatcher
import com.tk.quicksearch.search.utils.SearchTextNormalizer
import org.json.JSONObject
import java.util.Locale

/**
 * v7.31: 轻量本地书签库，复刻上游 BookmarkRepository 的去重/导入/导出语义，
 * 用 SharedPreferences JSON 替代 Room；纯本地，零 token。
 */
object QuickSearchBookmarks {

    private const val PREF = "lumetro_qs_bookmarks"
    private const val KEY_ITEMS = "items"
    private const val MAX_BOOKMARKS = 200
    private val writeLock = Any()

    @JvmStatic
    fun list(context: Context): List<BookmarkInfo> {
        val raw = runCatching {
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_ITEMS, "[]").orEmpty()
        }.getOrDefault("[]")
        return runCatching {
            val arr = org.json.JSONArray(raw)
            val out = ArrayList<BookmarkInfo>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val url = o.optString("url").orEmpty()
                if (!BookmarkUrls.isWebUrl(url)) continue
                out.add(BookmarkInfo(
                    bookmarkId = o.optLong("id"),
                    name = o.optString("name").ifBlank { BookmarkUrls.displayHost(url) },
                    url = url,
                    browserPackageName = null,
                    faviconVersion = 0L,
                    createdAtMillis = o.optLong("created"),
                ))
            }
            out
        }.getOrDefault(emptyList())
    }

    /** 新增或更新书签；URL 归一化并按 dedupeKey 去重，已有项移到最前。 */
    @JvmStatic
    fun add(context: Context, rawName: String, rawUrl: String): Boolean {
        val url = BookmarkUrls.normalize(rawUrl) ?: return false
        val name = rawName.trim().ifBlank { BookmarkUrls.displayHost(url) }
        synchronized(writeLock) {
            val items = list(context).toMutableList()
            val key = BookmarkUrls.dedupeKey(url)
            items.removeAll { BookmarkUrls.dedupeKey(it.url) == key }
            items.add(0, BookmarkInfo(
                bookmarkId = System.currentTimeMillis(),
                name = name,
                url = url,
                browserPackageName = null,
                createdAtMillis = System.currentTimeMillis(),
            ))
            save(context, items.take(MAX_BOOKMARKS))
        }
        return true
    }

    /** 按 URL 反查书签 ID（供长按菜单删除），先精确匹配再按去重键匹配。 */
    @JvmStatic
    fun findIdByUrl(context: Context, url: String): Long {
        val items = list(context)
        items.firstOrNull { it.url == url }?.let { return it.bookmarkId }
        val key = BookmarkUrls.dedupeKey(url)
        return items.firstOrNull { BookmarkUrls.dedupeKey(it.url) == key }?.bookmarkId ?: -1L
    }

    @JvmStatic
    fun remove(context: Context, bookmarkId: Long) {
        synchronized(writeLock) {
            save(context, list(context).filterNot { it.bookmarkId == bookmarkId })
        }
    }

    @JvmStatic
    fun clear(context: Context) {
        synchronized(writeLock) { save(context, emptyList()) }
    }

    /** 导入 Netscape 书签 HTML（Chrome / Firefox / Edge / Safari 导出格式）。 */
    @JvmStatic
    fun importHtml(context: Context, html: String): Int {
        val parsed = BookmarkHtmlParser.parse(html)
        if (parsed.isEmpty()) return 0
        synchronized(writeLock) {
            val items = list(context).toMutableList()
            val keys = items.map { BookmarkUrls.dedupeKey(it.url) }.toHashSet()
            val now = System.currentTimeMillis()
            for ((i, item) in parsed.withIndex()) {
                val key = BookmarkUrls.dedupeKey(item.url)
                if (!keys.add(key)) continue
                items.add(0, BookmarkInfo(
                    bookmarkId = now + i,
                    name = item.name,
                    url = item.url,
                    browserPackageName = null,
                    createdAtMillis = now,
                ))
            }
            save(context, items.take(MAX_BOOKMARKS))
        }
        return parsed.size
    }

    @JvmStatic
    fun exportHtml(context: Context): String = BookmarkHtmlWriter.write(list(context))

    @JvmStatic
    fun query(context: Context, raw: String, limit: Int = 10): List<BookmarkInfo> {
        val q = raw.trim()
        if (q.isEmpty()) return emptyList()
        val qNorm = SearchTextNormalizer.normalizeForSearch(q)
        val qLower = q.lowercase(Locale.ROOT)
        val hasCjk = q.any { it.code >= 0x4E00 }
        return list(context).mapNotNull { b ->
            val nameScore = if (hasCjk) {
                if (b.name.contains(q, ignoreCase = true)) 100 else 0
            } else FuzzyMatcher.score(qNorm, SearchTextNormalizer.normalizeForSearch(b.name))
            val urlScore = if (hasCjk) 0 else FuzzyMatcher.score(qNorm, SearchTextNormalizer.normalizeForSearch(
                BookmarkUrls.displayHost(b.url) + " " + b.url))
            val direct = if (!hasCjk && (b.name.lowercase(Locale.ROOT).contains(qLower) ||
                b.url.lowercase(Locale.ROOT).contains(qLower))) 70 else 0
            val score = maxOf(nameScore, urlScore, direct)
            if (score <= 0) null else score to b
        }.sortedByDescending { it.first }.take(limit.coerceIn(1, 80)).map { it.second }
    }

    private fun save(context: Context, items: List<BookmarkInfo>) {
        val arr = org.json.JSONArray()
        for (b in items) {
            arr.put(JSONObject()
                .put("id", b.bookmarkId)
                .put("name", b.name)
                .put("url", b.url)
                .put("created", b.createdAtMillis))
        }
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(KEY_ITEMS, arr.toString()).apply()
    }
}
