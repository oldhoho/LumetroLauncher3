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

        if (!crashHandlerInstalled) {
            crashHandlerInstalled = true
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                try {
                    val sw = StringWriter()
                    val pw = PrintWriter(sw)
                    throwable.printStackTrace(pw)
                    pw.flush()
                    log("FATAL", "uncaught on '${thread.name}':\n${sw}")
                } catch (e: Exception) {
                    Log.e(TAG, "write crash failed", e)
                }
                try { flushCrash() } catch (_: Exception) {}
                previous?.uncaughtException(thread, throwable)
            }
        }
    }

    /** 单条追加日志。线程安全，任何异常都吞掉，绝不影响业务。 */
    fun log(tag: String, msg: String) {
        val line = "[${fmt.format(Date())}][$tag] $msg"
        try { Log.i(TAG, line) } catch (_: Exception) {}
        val ctx = appContext ?: return
        val text = line + "\n"
        // 保底：应用外部私有目录（无需权限，一定可写）
        writeFile(primaryExternalFile(ctx), text)
        // 主路径：公共 Download（用户易取）
        writePublic(ctx, text)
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
                    resolver.openOutputStream(uri, "wa")?.use { os ->
                        os.write(text.toByteArray(Charsets.UTF_8))
                        os.flush()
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

    private fun primaryExternalFile(ctx: Context): File {
        val dir = File(ctx.getExternalFilesDir(null), "logs")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, FILE_NAME)
    }

    @Synchronized
    private fun writeFile(file: File, text: String) {
        try {
            // 单一文件：超过上限就清空重写（保留最新日志），不再轮转出 .old/.1 副本。
            if (file.exists() && file.length() + text.toByteArray(Charsets.UTF_8).size > MAX_SIZE) {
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
        log("ExternalLogger", "===== CRASH FLUSHED =====")
    }

    /** 供 UI 主动导出：返回日志文件绝对路径（保底路径），可能为 null。 */
    fun dumpPath(): String? = appContext?.let { primaryExternalFile(it).absolutePath }
}
