package com.pocketeverything.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import com.pocketeverything.app.data.SettingsRepository
import com.pocketeverything.app.fs.FileOpener
import com.pocketeverything.app.fs.FileSystemProvider
import com.pocketeverything.app.fs.NormalFileProvider
import com.pocketeverything.app.fs.PrivilegedFileProvider
import com.pocketeverything.app.indexer.TwoTierIndexManager
import com.pocketeverything.app.parser.ExtractorDispatcher
import com.pocketeverything.app.search.AccessMode
import com.pocketeverything.app.search.SearchResultItem
import com.pocketeverything.app.search.SqliteSearchDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.io.File

/**
 * Lumetro 侧最小桥接：只暴露「全局」tab 需要的检索/索引/打开/复制能力。
 * 引擎来自 Pinpoint (GPLv3, yyzmiao)，未引 Compose / libsu / WorkManager / PDFBox。
 * 与 codexd.py / index.html / 五符号 / system 前缀零关联，零 cache miss。
 */
object PinpointBridge {
    data class Row(
        val name: String,
        val path: String,
        val size: Long,
        val mtime: Long,
        val isDir: Boolean,
        val ext: String,
        val snippet: String
    )

    private var app: Context? = null
    private var settings: SettingsRepository? = null
    private var db: SqliteSearchDatabase? = null
    private var normalProvider: NormalFileProvider? = null
    private var shizukuProvider: PrivilegedFileProvider? = null
    private var indexer: TwoTierIndexManager? = null
    private var opener: FileOpener? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @JvmStatic
    fun init(context: Context) {
        if (app != null) return
        synchronized(this) {
            if (app != null) return
            val ctx = context.applicationContext
            val repo = SettingsRepository(ctx)
            val database = SqliteSearchDatabase(File(ctx.filesDir, "pinpoint_index_v1.db").absolutePath) {
                val s = repo.settings.value
                if (s.showRetainedModeRecords) AccessMode.ROOT.code else s.accessMode.code
            }
            val normal = NormalFileProvider(ctx)
            val shizuku = PrivilegedFileProvider(ctx, AccessMode.SHIZUKU)
            val resolve: (AccessMode) -> FileSystemProvider = { mode ->
                when (mode) {
                    AccessMode.NORMAL -> normal
                    AccessMode.SHIZUKU -> shizuku
                    AccessMode.ROOT -> shizuku
                }
            }
            val extractor = ExtractorDispatcher()
            val mgr = TwoTierIndexManager(
                context = ctx,
                db = database,
                settingsRepo = repo,
                providerResolver = resolve,
                extractorDispatcher = extractor
            )
            app = ctx
            settings = repo
            db = database
            normalProvider = normal
            shizukuProvider = shizuku
            indexer = mgr
            opener = FileOpener(ctx, resolve)
        }
    }

    @JvmStatic
    fun isReady(): Boolean = app != null && db != null && indexer != null

    @JvmStatic
    fun modeName(): String = settings?.settings?.value?.accessMode?.label ?: "普通模式"

    @JvmStatic
    fun isShizukuMode(): Boolean = settings?.settings?.value?.accessMode == AccessMode.SHIZUKU

    /** 切到 Shizuku 模式（穿透 /Android/data），返回可直接展示给用户的结果文案。 */
    @JvmStatic
    fun enableShizukuMode(): String {
        init(app ?: return "引擎未初始化")
        val ctx = app ?: return "引擎未初始化"
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) return "Shizuku 服务未运行，请先启动 Shizuku"
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) {
            runCatching { Shizuku.requestPermission(1) }
            return "请在 Shizuku 中授权 Lumetro 后重试"
        }
        settings?.updateAccessMode(AccessMode.SHIZUKU)
        triggerSync()
        return "已切换 Shizuku 模式，正在增量建库"
    }

    @JvmStatic
    fun useNormalMode(): String {
        init(app ?: return "引擎未初始化")
        settings?.updateAccessMode(AccessMode.NORMAL)
        triggerSync()
        return "已切换普通模式"
    }

    @JvmStatic
    fun triggerSync() {
        indexer?.triggerStartupSync()
    }

    /** 当前索引/统计一行状态文案，供「全局」tab 顶部展示。 */
    @JvmStatic
    fun statusText(): String {
        val mgr = indexer ?: return "全局检索未就绪"
        val p = mgr.progress.value
        val stats = runCatching { db?.getStats() }.getOrNull()
        val count = stats?.totalEntries ?: 0L
        val busy = p.tier1Phase.name != "IDLE" || p.tier2Phase.name != "IDLE"
        val head = if (busy) "索引中 ${p.statusMessage}" else "已索引 $count 项"
        return "$head · ${modeName()}"
    }

    @JvmField
    var lastSearchInfo: String = ""

    @JvmStatic
    fun search(query: String, limit: Int): List<Row> {
        val database = db ?: run { lastSearchInfo = "引擎未就绪"; return emptyList() }
        return runCatching {
            val resp = database.search(rawQuery = query, limit = limit.coerceIn(1, 200))
            val err = resp.queryError?.let { " · $it" } ?: ""
            lastSearchInfo = "命中 ${resp.totalReturned} 项 · ${resp.elapsedMs}ms$err"
            resp.items.map { it.toRow() }
        }.getOrElse {
            lastSearchInfo = "查询失败：${it.message ?: "未知错误"}"
            emptyList()
        }
    }

    @JvmStatic
    fun searchWithError(query: String, limit: Int): String {
        val database = db ?: return "引擎未就绪"
        return runCatching {
            val resp = database.search(rawQuery = query, limit = limit.coerceIn(1, 200))
            val err = resp.queryError?.let { " · $it" } ?: ""
            "命中 ${resp.totalReturned} 项 · ${resp.elapsedMs}ms$err"
        }.getOrElse { "查询失败：${it.message ?: "未知错误"}" }
    }

    @JvmStatic
    fun openPath(context: Context, path: String, isDir: Boolean): String {
        val database = db ?: return "引擎未就绪"
        val item = runCatching {
            database.getFileMetaByPath(path)?.let { meta ->
                SearchResultItem(
                    id = meta.id,
                    name = meta.name,
                    path = meta.path,
                    parentPath = meta.parentPath,
                    ext = meta.ext,
                    size = meta.size,
                    mtime = meta.mtime,
                    isDir = meta.isDir,
                    accessMode = meta.accessMode,
                    tier2Status = meta.tier2Status,
                    matchedNameRanges = emptyList(),
                    matchedPathRanges = emptyList(),
                    snippets = emptyList(),
                    contentMatchCount = 0,
                    score = 0.0
                )
            }
        }.getOrNull()
        if (item == null) {
            copyPath(context, path)
            return "已复制路径（索引记录不存在）"
        }
        scope.launch {
            val result = runCatching { opener?.openWithSystemApp(item) }
            if (result.isFailure || result.getOrNull()?.isFailure == true) {
                copyPath(context, path)
            }
        }
        return "正在打开 ${item.name}"
    }

    @JvmStatic
    fun copyPath(context: Context, path: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("路径", path))
    }

    private fun SearchResultItem.toRow(): Row {
        val snip = snippets.firstOrNull()?.text?.trim().orEmpty()
        val displaySnippet = if (snip.length > 120) snip.take(120) + "…" else snip
        return Row(name, path, size, mtime, isDir, ext, displaySnippet)
    }
}
