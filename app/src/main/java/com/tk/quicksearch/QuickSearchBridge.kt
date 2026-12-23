package com.tk.quicksearch

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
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
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Lumetro <-> Quick Search (MIT, Copyright (c) 2025 Teja Karlapudi) bridge.
 * Pure native-side unified search for the AI floating window "全局" tab.
 * Does not touch the CodexWeb backend or WebView assets.
 */
object QuickSearchBridge {

    data class Row(
        val kind: String,   // TOOL / APP / FILE / WEB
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

    @JvmStatic
    fun query(context: Context, raw: String, limit: Int = 24): List<Row> {
        val q = raw.trim()
        if (q.isEmpty()) return emptyList()
        val out = ArrayList<Row>(limit + 8)

        // 1) Quick Search instant tools: calculator + unit conversion
        if (CalculatorUtils.isMathExpression(q)) {
            CalculatorUtils.evaluateExpression(q)?.let { res ->
                out.add(Row("TOOL", "= $res", q, "copy:$res", 10000))
            }
        }
        UnitConverterUtils.convertQuery(q)?.let { res ->
            out.add(Row("TOOL", "= $res", q, "copy:$res", 9990))
        }

        // 2) Installed apps via Quick Search fuzzy algorithm (subsequence / acronym / typo / nickname)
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

        // 3) Device files (MediaStore snapshot + Quick Search file ranking)
        runCatching {
            val extQuery = parseExtensionQuery(q)
            val candidates = loadFileCandidates(context, q, extQuery)
            if (candidates.isNotEmpty()) {
                val fileQ = extQuery?.nameQuery?.takeIf { it.isNotEmpty() } ?: q
                val ranked = FileSearchAlgorithm.search(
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
                    resultLimit = limit.coerceIn(1, 40),
                )
                for (f in ranked) {
                    val type = FileTypeUtilsLabel.label(FileTypeUtilsType.of(f))
                    out.add(Row("FILE", f.displayName, type + (f.relativePath?.let { " · $it" } ?: ""),
                        "file:${f.uri}", 50))
                }
            }
        }

        // 4) App shortcuts (LauncherApps static/dynamic shortcuts)
        runCatching { out.addAll(QuickSearchSources.searchShortcuts(context, q, limit)) }

        // 5) Device settings (Quick Search DeviceSettingsSearchAlgorithm)
        runCatching { out.addAll(QuickSearchSources.searchSettings(context, q, limit)) }

        // 6) Contacts (Quick Search FuzzyMatcher ranking)
        runCatching { out.addAll(QuickSearchSources.searchContacts(context, q, limit)) }

        // 7) Web search engines + aliases (g / ddg / bing / bd / yt)
        runCatching { out.addAll(QuickSearchSources.searchEngines(q)) }

        return out.sortedByDescending { it.score }
    }

    private data class ExtQuery(val ext: String, val nameQuery: String)

    private val extPattern = Regex("^ext:([a-zA-Z0-9]{1,10})(?:\\s+(.*))?$", RegexOption.IGNORE_CASE)

    private fun parseExtensionQuery(q: String): ExtQuery? {
        extPattern.matchEntire(q)?.let { m ->
            return ExtQuery(m.groupValues[1].lowercase(Locale.ROOT), m.groupValues[2].trim())
        }
        return null
    }

    private fun loadFileCandidates(context: Context, q: String, ext: ExtQuery?): List<DeviceFile> {
        val base = MediaStore.Files.getContentUri("external")
        val proj = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.DATE_MODIFIED,
        )
        val sel: String?
        val args: Array<String>
        if (ext != null) {
            sel = "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE ?"
            args = arrayOf("%.${ext.ext}")
        } else {
            val token = q.split(Regex("\\s+")).firstOrNull { it.length >= 2 } ?: q
            sel = "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE ?"
            args = arrayOf("%$token%")
        }
        val out = ArrayList<DeviceFile>(512)
        context.contentResolver.query(
            base, proj, sel, args, "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC LIMIT 2000"
        )?.use { cur ->
            val iId = cur.getColumnIndex(MediaStore.Files.FileColumns._ID)
            val iName = cur.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
            val iMime = cur.getColumnIndex(MediaStore.Files.FileColumns.MIME_TYPE)
            val iDate = cur.getColumnIndex(MediaStore.Files.FileColumns.DATE_MODIFIED)
            while (cur.moveToNext()) {
                val name = if (iName >= 0) cur.getString(iName) ?: "" else ""
                if (name.isEmpty()) continue
                val id = if (iId >= 0) cur.getLong(iId) else continue
                val mime = if (iMime >= 0) cur.getString(iMime) else null
                val date = if (iDate >= 0) cur.getLong(iDate) else 0L
                out.add(DeviceFile(
                    uri = ContentUris.withAppendedId(base, id),
                    displayName = name,
                    mimeType = mime,
                    lastModified = date,
                    isDirectory = mime == "vnd.android.document/directory",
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
        if (idx <= 0) {
            lastError = "动作格式无效"
            return false
        }
        val kind = action.substring(0, idx)
        val payload = action.substring(idx + 1)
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
                        // MediaStore content:// 由系统 ContentResolver 推断 MIME 更可靠，
                        // 强制 setDataAndType 在部分 ROM 上会导致无匹配应用。
                        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } else if (kind == "contact") {
                        intent.action = Intent.ACTION_DIAL
                    }
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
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

    private fun guessMime(action: String): String =
        when (action.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "pdf" -> "application/pdf"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "mp4" -> "video/mp4"
            "mp3" -> "audio/mpeg"
            "txt", "md" -> "text/plain"
            "zip" -> "application/zip"
            else -> "*/*"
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
