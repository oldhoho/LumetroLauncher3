package com.tk.quicksearch

import android.content.Context
import com.tk.quicksearch.search.utils.FuzzyMatcher
import com.tk.quicksearch.search.utils.SearchTextNormalizer
import org.json.JSONObject
import java.util.Locale

/**
 * v7.32: 轻量本地笔记库，复刻上游 NoteEntity / NotesTextUtils 的搜索与命中行预览语义，
 * 用 SharedPreferences JSON 替代 Room；纯本地，零 Compose / Room / token。
 */
object QuickSearchNotes {

    private const val PREF = "lumetro_qs_notes"
    private const val KEY_ITEMS = "items"
    private const val MAX_NOTES = 100
    private val writeLock = Any()

    data class Note(
        val id: Long,
        val title: String,
        val content: String,
        val createdAtMillis: Long,
        val updatedAtMillis: Long,
    )

    @JvmStatic
    fun list(context: Context): List<Note> {
        val raw = runCatching {
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_ITEMS, "[]").orEmpty()
        }.getOrDefault("[]")
        return runCatching {
            val arr = org.json.JSONArray(raw)
            val out = ArrayList<Note>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(Note(
                    id = o.optLong("id"),
                    title = o.optString("title").orEmpty(),
                    content = o.optString("content").orEmpty(),
                    createdAtMillis = o.optLong("created"),
                    updatedAtMillis = o.optLong("updated"),
                ))
            }
            out.sortedByDescending { it.updatedAtMillis }
        }.getOrDefault(emptyList())
    }

    @JvmStatic
    fun get(context: Context, id: Long): Note? = list(context).firstOrNull { it.id == id }

    @JvmStatic
    fun add(context: Context, rawTitle: String, rawContent: String): Long {
        val title = rawTitle.trim()
        val content = rawContent.trim()
        if (title.isEmpty() && content.isEmpty()) return -1L
        val now = System.currentTimeMillis()
        val note = Note(
            id = now,
            title = title.ifBlank { content.lineSequence().firstOrNull()?.take(24) ?: "未命名笔记" },
            content = content,
            createdAtMillis = now,
            updatedAtMillis = now,
        )
        synchronized(writeLock) {
            save(context, (list(context) + note).take(MAX_NOTES))
        }
        return note.id
    }

    @JvmStatic
    fun update(context: Context, id: Long, rawTitle: String, rawContent: String): Boolean {
        val existing = get(context, id) ?: return false
        val title = rawTitle.trim()
        val content = rawContent.trim()
        if (title.isEmpty() && content.isEmpty()) return false
        val updated = existing.copy(
            title = title.ifBlank { content.lineSequence().firstOrNull()?.take(24) ?: "未命名笔记" },
            content = content,
            updatedAtMillis = System.currentTimeMillis(),
        )
        synchronized(writeLock) {
            save(context, list(context).map { if (it.id == id) updated else it })
        }
        return true
    }

    @JvmStatic
    fun remove(context: Context, id: Long) {
        synchronized(writeLock) { save(context, list(context).filterNot { it.id == id }) }
    }

    @JvmStatic
    fun suggestions(context: Context, limit: Int = 5): List<Note> = list(context).take(limit.coerceIn(1, 30))

    /** 标题/正文模糊检索，正文命中时返回以命中行居中的单行预览。 */
    @JvmStatic
    fun query(context: Context, raw: String, limit: Int = 10): List<Pair<Note, String>> {
        val q = raw.trim()
        if (q.isEmpty()) return emptyList()
        val qNorm = SearchTextNormalizer.normalizeForSearch(q)
        val qLower = q.lowercase(Locale.ROOT)
        // 中文用包含匹配，避免 FuzzyMatcher 对汉字给出 33–50 的噪声分；英文/数字保留模糊容错。
        val hasCjk = q.any { it.code >= 0x4E00 }
        return list(context).mapNotNull { n ->
            val titleScore = if (hasCjk) {
                if (n.title.contains(q, ignoreCase = true)) 100 else 0
            } else FuzzyMatcher.score(qNorm, SearchTextNormalizer.normalizeForSearch(n.title))
            val bodyScore = if (hasCjk) {
                if (n.content.contains(q, ignoreCase = true)) 90 else 0
            } else FuzzyMatcher.score(qNorm, SearchTextNormalizer.normalizeForSearch(n.content))
            val direct = if (!hasCjk && (n.title.lowercase(Locale.ROOT).contains(qLower) ||
                n.content.lowercase(Locale.ROOT).contains(qLower))) 80 else 0
            val score = maxOf(titleScore, bodyScore, direct)
            if (score == 0) null else score to (n to preview(n, q))
        }.sortedByDescending { it.first }.take(limit.coerceIn(1, 40)).map { it.second }
    }

    /** 复刻 NotesTextUtils.matchCenteredPreview：取命中行及上下各一行，折叠为单行摘要。 */
    private fun preview(note: Note, q: String): String {
        val title = note.title.trim()
        val lines = note.content.replace("\r\n", "\n").replace('\r', '\n')
            .split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        val qLower = q.lowercase(Locale.ROOT)
        val idx = lines.indexOfFirst { it.lowercase(Locale.ROOT).contains(qLower) }
        val snippet = if (idx >= 0) {
            val from = (idx - 1).coerceAtLeast(0)
            val to = (idx + 1).coerceAtMost(lines.size - 1)
            lines.subList(from, to + 1).joinToString(" · ")
        } else {
            lines.firstOrNull() ?: ""
        }
        val flat = snippet.replace(Regex("\\s+"), " ").trim()
        return if (flat.isEmpty()) "笔记 · $title" else flat
    }

    private fun save(context: Context, items: List<Note>) {
        val arr = org.json.JSONArray()
        for (n in items) {
            arr.put(JSONObject()
                .put("id", n.id)
                .put("title", n.title)
                .put("content", n.content)
                .put("created", n.createdAtMillis)
                .put("updated", n.updatedAtMillis))
        }
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(KEY_ITEMS, arr.toString()).apply()
    }
}
