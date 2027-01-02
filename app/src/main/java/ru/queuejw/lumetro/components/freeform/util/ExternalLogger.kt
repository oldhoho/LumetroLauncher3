package ru.queuejw.lumetro.components.freeform.util

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 把诊断日志写到用户可直接取到的外部存储，便于无 root / 无 adb 时反馈。
 *
 * 落盘位置（按优先级均可尝试，互不影响）：
 *   1) 公共 Download/Lumetro/lumetro_debug.log  ——  MediaStore（Android 10+ 免权限），
 *      失败则直写 /sdcard/Download/Lumetro/（有 MANAGE_EXTERNAL_STORAGE 时可用）。
 *   2) getExternalFilesDir(null)/lumetro_debug.log  ——  应用外部私有目录保底，无需任何权限。
 */
object ExternalLogger {

    private const val TAG = "ExternalLogger"
    private const val FILE_NAME = "lumetro_debug.log"
    private const val SUB_DIR = "Lumetro"
    private const val MAX_SIZE = 2L * 1024L * 1024L

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var installed = false
    @Volatile
    private var crashHandlerInstalled = false

    // 进程内缓存公共 Download 的 Uri：只在首次 insert 一次，后续一律往同一条记录追加。
    // 之前每次 log() 都 query+insert，vivo 上 query 查不到就反复 insert，生成 31 份单行文件。
    @Volatile
    private var publicUri: Uri? = null

    // v6.0.2: 公共 Download 那份日志此前只追加、无上限（保底私有文件才有 2MB 截断），
    // 会随使用单调滚雪球。这里维护进程内字节计数，首次写入时从实际文件大小初始化，
    // 到 2MB 用 MediaStore "wt"（truncate）清空重写，与保底路径同为有界。
    @Volatile
    private var publicBytes = -1L
    private val publicLock = Any()

    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault())

    fun install(context: Context) {
        if (installed) return
        installed = true
        appContext = context.applicationContext
        log("ExternalLogger", "===== SESSION START =====")
        var vname = "?"
        try {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            vname = pi.versionName ?: "?"
            val vc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else pi.versionCode.toLong()
            log("ExternalLogger", "APP_VERSION name=$vname code=$vc")
        } catch (e: Exception) {
            log("ExternalLogger", "APP_VERSION unknown: ${e.message}")
        }
        log("ExternalLogger", "device=${Build.MANUFACTURER} ${Build.MODEL} android=${Build.VERSION.RELEASE} api=${Build.VERSION.SDK_INT}")

        // v8.70: 无 Java 堆栈的 native/系统级进程重启检测——上次心跳距今 <90s 即疑似异常重启，
        // 强制落盘 [FATAL]，避免反馈包再次出现「只有 a11y connected 却无崩溃点」的盲区。
        checkUnexpectedRestart(context)

        if (!crashHandlerInstalled) {
            crashHandlerInstalled = true
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                try {
                    val sw = StringWriter()
                    val pw = PrintWriter(sw)
                    throwable.printStackTrace(pw)
                    pw.flush()
                    log("FATAL", "uncaught on '${thread.name}':\n${sw}", force = true)
                } catch (e: Exception) {
                    Log.e(TAG, "write crash failed", e)
                }
                try { flushCrash() } catch (_: Exception) {}
                previous?.uncaughtException(thread, throwable)
            }
        }
    }

    private const val LIVENESS_PREFS = "lumetro_liveness"
    private const val KEY_LAST_BEAT = "last_beat_ms"

    /** 关键动作心跳（零 I/O 负担，仅写 SharedPreferences）。 */
    fun beat() {
        val ctx = appContext ?: return
        try {
            ctx.getSharedPreferences(LIVENESS_PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_LAST_BEAT, System.currentTimeMillis()).apply()
        } catch (_: Throwable) {}
    }

    private fun checkUnexpectedRestart(context: Context) {
        try {
            val sp = context.applicationContext.getSharedPreferences(LIVENESS_PREFS, Context.MODE_PRIVATE)
            val last = sp.getLong(KEY_LAST_BEAT, 0L)
            val now = System.currentTimeMillis()
            val gap = now - last
            if (last > 0L && gap in 1..90_000L) {
                log("FATAL", "suspected native/system process restart: gap=${gap}ms since last beat", force = true)
            }
            sp.edit().putLong(KEY_LAST_BEAT, now).apply()
        } catch (_: Throwable) {}
    }

    /** 单条追加日志。线程安全，任何异常都吞掉，绝不影响业务。 */
    // v7.36: 外部存储只保留崩溃与错误日志，普通诊断不再落盘（logcat 仍完整保留）。
    // 所有 log() 调用点无需改动；崩溃 handler 通过 force=true 强制落盘。
    private const val ENABLED = true

    private val errorMarkers = listOf(
        "error", "exception", "fatal", "crash", "failed", "failure",
        "失败", "错误", "异常", "崩溃",
    )

    // v8.42 P0-5: 公共 Download 日志可被其他 App 读取，落盘前二次脱敏 LAN PIN /
    // launch_key / cxkey / 会话 Cookie，防止凭据随日志外泄。
    private val secretRe = Regex(
        "(?i)(cxkey=[A-Za-z0-9._-]{8,}|x-cx-key:\\s*[A-Za-z0-9._-]{8,}"
            + "|cx_lan=[A-Za-z0-9._-]{8,}|launch_key[=:\\\" ]+[A-Za-z0-9._-]{8,}"
            + "|pin[=:\\\" ]+[0-9]{4,6}|sk-[A-Za-z0-9_-]{16,}"
            + "|bearer\\s+[A-Za-z0-9._-]{12,}|token[=:\\\" ]+[A-Za-z0-9_-]{12,})"
    )

    private fun redact(s: String): String = secretRe.replace(s, "***")

    private fun isCritical(tag: String, msg: String): Boolean {
        val t = tag.lowercase(Locale.ROOT)
        val m = msg.lowercase(Locale.ROOT)
        if (t == "fatal" || t.contains("crash") || t.contains("error") ||
            t.contains("exception") || t.contains("emergency")) return true
        return errorMarkers.any { m.contains(it) }
    }

    @JvmOverloads
    fun log(tag: String, msg: String, force: Boolean = false) {
        val line = redact("[${fmt.format(Date())}][$tag] $msg")
        try { Log.i(TAG, line) } catch (_: Exception) {}
        if (!ENABLED || (!force && !isCritical(tag, msg))) return
        val ctx = appContext ?: return
        val text = line + "\n"
        // 保底：应用外部私有目录（无需权限，一定可写）
        writeFile(primaryExternalFile(ctx), text)
        // 主路径：公共 Download（用户易取）
        writePublic(ctx, text)
    }

    /** v8.15: OCR 诊断单独限量落盘，避免被 lumetro_debug.log 的 2MB 清空冲掉。 */
    fun logDiag(tag: String, msg: String) {
        val line = "[${fmt.format(Date())}][$tag] $msg"
        try { Log.i(TAG, line) } catch (_: Exception) {}
        val ctx = appContext ?: return
        val dir = File(ctx.getExternalFilesDir(null), "logs")
        if (!dir.exists()) dir.mkdirs()
        writeFile(File(dir, "ocr_diag.log"), line + "\n", 256L * 1024L)
    }

    private fun writePublic(ctx: Context, text: String) {
        // Android 10+ 用 MediaStore Downloads 集合（字符串 Uri/列名，避免低版本
        // 加载 MediaStore.Downloads 类时 NoClassDefFoundError）。免 READ/WRITE 权限。
        // 关键：Uri 进程内只解析一次（缓存），绝不每次 log() 都 query+insert —— 后者在
        // vivo 上 query 命中不了就反复 insert，产生 N 份单行副本。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val downloadsUri = Uri.parse("content://media/external/downloads")
                val resolver = ctx.contentResolver
                var uri = publicUri
                if (uri == null) {
                    uri = queryDownloadUri(ctx, downloadsUri)
                    if (uri == null) {
                        val values = android.content.ContentValues().apply {
                            put("_display_name", FILE_NAME)
                            put("mime_type", "text/plain")
                            put("relative_path", "${Environment.DIRECTORY_DOWNLOADS}/$SUB_DIR")
                            put("is_pending", 0)
                        }
                        uri = resolver.insert(downloadsUri, values)
                    }
                    publicUri = uri // 无论成败都缓存：失败时下次不再反复 insert（直写 File 会继续工作）
                }
                if (uri != null) {
                    val bytes = text.toByteArray(Charsets.UTF_8)
                    synchronized(publicLock) {
                        // 首次写入：从 MediaStore 记录的实际大小初始化计数（进程重启后计数会丢）。
                        if (publicBytes < 0) publicBytes = queryPublicSize(resolver, uri)
                        if (publicBytes + bytes.size > MAX_SIZE) {
                            // "wt" = write+truncate：清空公共日志后写入轮转标记 + 本条，避免滚雪球。
                            val head = "[${fmt.format(Date())}][ExternalLogger] ===== 公共日志已达上限，已自动清空重写（保留最新）=====\n"
                            resolver.openOutputStream(uri, "wt")?.use { os ->
                                os.write(head.toByteArray(Charsets.UTF_8))
                                os.write(bytes)
                                os.flush()
                            }
                            publicBytes = head.toByteArray(Charsets.UTF_8).size.toLong() + bytes.size
                        } else {
                            resolver.openOutputStream(uri, "wa")?.use { os ->
                                os.write(bytes)
                                os.flush()
                            }
                            publicBytes += bytes.size
                        }
                    }
                    return
                }
            } catch (e: Exception) {
                Log.w(TAG, "MediaStore write failed, fallback to direct file", e)
            }
        }
        // 直写 /sdcard/Download/Lumetro/（MANAGE_EXTERNAL_STORAGE 或旧版可用）
        try {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), SUB_DIR)
            if (!dir.exists()) dir.mkdirs()
            writeFile(File(dir, FILE_NAME), text)
        } catch (_: Exception) {}
    }

    private fun queryDownloadUri(ctx: Context, downloadsUri: Uri): Uri? {
        val cursor = ctx.contentResolver.query(
            downloadsUri, arrayOf("_id"), "_display_name=?", arrayOf(FILE_NAME), null
        ) ?: return null
        var keep: Uri? = null
        val toDelete = mutableListOf<Uri>()
        cursor.use {
            val idx = it.getColumnIndexOrThrow("_id")
            while (it.moveToNext()) {
                val u = android.content.ContentUris.withAppendedId(downloadsUri, it.getLong(idx))
                if (keep == null) keep = u else toDelete.add(u)
            }
        }
        // 收敛旧的多副本：保留第一个，删除其余同名记录，避免用户拿到 N 份单行文件。
        for (u in toDelete) {
            try { ctx.contentResolver.delete(u, null, null) } catch (_: Exception) {}
        }
        return keep
    }

    /** 读公共 Download 日志当前字节数；读不到返回 0（保守，不误清空）。 */
    private fun queryPublicSize(resolver: android.content.ContentResolver, uri: Uri): Long {
        return try {
            resolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (idx >= 0) c.getLong(idx) else 0L
                } else 0L
            } ?: 0L
        } catch (e: Exception) {
            0L
        }
    }

    private fun primaryExternalFile(ctx: Context): File {
        val dir = File(ctx.getExternalFilesDir(null), "logs")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, FILE_NAME)
    }

    @Synchronized
    private fun writeFile(file: File, text: String, maxSize: Long = MAX_SIZE) {
        try {
            // 单一文件：超过上限就清空重写（保留最新日志），不再轮转出 .old/.1 副本。
            if (file.exists() && file.length() + text.toByteArray(Charsets.UTF_8).size > maxSize) {
                val fw0 = FileWriter(file, false)
                try { fw0.write("") ; fw0.flush() } finally { fw0.close() }
            }
            val fw = FileWriter(file, true)
            try {
                fw.write(text)
                fw.flush()
            } finally {
                fw.close()
            }
        } catch (e: Exception) {
            Log.w(TAG, "writeFile ${file.absolutePath} failed", e)
        }
    }

    /** 崩溃落盘后调用：写一个明确的结束标记，方便定位最后一条日志。 */
    private fun flushCrash() {
        log("ExternalLogger", "===== CRASH FLUSHED =====", force = true)
    }

    /** 供 UI 主动导出：返回日志文件绝对路径（保底路径），可能为 null。 */
    fun dumpPath(): String? = appContext?.let { primaryExternalFile(it).absolutePath }

    /** v8.49 P1-1: 清空全部调试日志落盘（私有 logs 目录含 ocr_diag.log、
     *  旧版根目录同名文件、公共 Download/Lumetro 日志），并重置 publicBytes
     *  计数，避免清空后旧计数仍触发无谓轮转。 */
    @JvmStatic
    @Synchronized
    fun clearAll(context: Context) {
        val ctx = context.applicationContext
        val dir = File(ctx.getExternalFilesDir(null), "logs")
        if (dir.isDirectory) {
            dir.listFiles()?.forEach { runCatching { if (it.isFile) it.delete() } }
        }
        runCatching { File(ctx.getExternalFilesDir(null), FILE_NAME).delete() }
        synchronized(publicLock) {
            publicBytes = 0L
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val uri = publicUri
                        ?: queryDownloadUri(ctx, Uri.parse("content://media/external/downloads"))
                    if (uri != null) {
                        ctx.contentResolver.openOutputStream(uri, "wt")?.use { it.write(ByteArray(0)) }
                        publicUri = uri
                        return@synchronized
                    }
                }
            } catch (_: Exception) {}
            try {
                @Suppress("DEPRECATION")
                val pub = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    SUB_DIR
                )
                File(pub, FILE_NAME).writeText("")
            } catch (_: Exception) {}
        }
    }
}
