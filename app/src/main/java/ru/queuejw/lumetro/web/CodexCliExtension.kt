package ru.queuejw.lumetro.web

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * 可选 Codex CLI 外置扩展包（v8.111）。
 *
 * APK 内只保留 14 MB 精简 rootfs；非直连 `codex exec` 模式所需的两个二进制
 * （/opt/codex/codex 与 codex-code-mode-host，未压缩共 363.8 MB）单独打成
 * 144.9 MB 的 codex-cli-ext.zip，不打包进 APK。
 *
 * 放置方式（二选一，均无需存储权限）：
 *  1. 拷到 /sdcard/Android/data/ru.queuejw.lumetro/files/codex-cli-ext.zip，启动自动生效；
 *  2. 在「CodexWeb 控制台设置 → 可选 Codex CLI 扩展包」用 SAF 选包导入并重启后端。
 *
 * 包格式（zip 根）：
 *   manifest.json {"format":"codex-cli-ext","version":1,"files":{"opt/codex/codex":"<md5>",...}}
 *   opt/codex/codex / opt/codex/codex-code-mode-host
 *
 * 校验 md5 后流式解压到 files/rootfs/opt/codex/；标记绑定 payload VERSION + rootfs stamp + zip md5，
 * rootfs 重建或更换扩展包时自动重应用。任何失败只记日志、不阻断后端启动；
 * 未注入时 DeepSeek 直连 chat/secretary、device、custom(direct) 与米粒朗读全部照常工作。
 */
object CodexCliExtension {
    private const val TAG = "CodexCliExt"
    private const val FILE_NAME = "codex-cli-ext.zip"
    private const val MANIFEST = "manifest.json"
    private const val MARK = ".codex-cli-ext-applied"
    private val ALLOWED = setOf("opt/codex/codex", "opt/codex/codex-code-mode-host")

    class ExtException(message: String) : Exception(message)

    data class Entry(val name: String, val md5: String, val size: Long)
    data class Prepared(val source: File, val zipMd5: String, val entries: List<Entry>)

    private fun md5Hex(bytes: ByteArray): String {
        val d = MessageDigest.getInstance("MD5").digest(bytes)
        val sb = StringBuilder(32)
        for (b in d) sb.append(String.format("%02x", b.toInt() and 0xff))
        return sb.toString()
    }

    private fun md5OfFile(file: File): String {
        val d = MessageDigest.getInstance("MD5")
        val buf = ByteArray(1 shl 20)
        file.inputStream().use { ins ->
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                d.update(buf, 0, n)
            }
        }
        val sb = StringBuilder(32)
        for (b in d.digest()) sb.append(String.format("%02x", b.toInt() and 0xff))
        return sb.toString()
    }

    /** App 外部私有目录，无需任何存储权限。 */
    fun externalZip(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, FILE_NAME)

    /** 把 SAF 选中的扩展包复制成私有 codex-cli-ext.zip。 */
    fun importUri(context: Context, uri: Uri): File {
        val dst = externalZip(context)
        dst.parentFile?.mkdirs()
        val tmp = File(dst.absolutePath + ".tmp")
        val ins = context.contentResolver.openInputStream(uri)
            ?: throw ExtException("无法打开扩展包")
        try {
            FileOutputStream(tmp).use { out ->
                val buf = ByteArray(1 shl 18)
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                out.flush()
                out.fd.sync()
            }
            if (tmp.length() <= 0) throw ExtException("扩展包为空")
            if (!tmp.renameTo(dst)) {
                FileOutputStream(dst).use { out ->
                    tmp.inputStream().use { it.copyTo(out, 1 shl 18) }
                    out.flush()
                    out.fd.sync()
                }
                tmp.delete()
            }
        } finally {
            try { ins.close() } catch (_: Throwable) {}
            tmp.delete()
        }
        ExternalLogger.log(TAG, "imported ${dst.name} len=${dst.length()}")
        return dst
    }

    /** 解析并全量校验 manifest；任一文件 md5 不符则整体拒绝。 */
    fun prepare(context: Context, zipFile: File = externalZip(context)): Prepared {
        if (!zipFile.isFile) throw ExtException("未找到 $FILE_NAME")
        val zip: ZipFile
        try {
            zip = ZipFile(zipFile)
        } catch (t: Throwable) {
            throw ExtException("无法打开扩展包：${t.message}")
        }
        return zip.use { z ->
            val me = z.getEntry(MANIFEST) ?: throw ExtException("扩展包缺少 $MANIFEST")
            val mf = try {
                JSONObject(z.getInputStream(me).bufferedReader().use { it.readText() })
            } catch (t: Throwable) {
                throw ExtException("manifest 解析失败：${t.message}")
            }
            if (mf.optString("format") != "codex-cli-ext") {
                throw ExtException("不是 Codex CLI 扩展包")
            }
            val files = mf.optJSONObject("files") ?: throw ExtException("manifest 缺少 files")
            val entries = ArrayList<Entry>()
            for (name in files.keys()) {
                if (name !in ALLOWED) throw ExtException("扩展包含不允许的路径：$name")
                val ze = z.getEntry(name) ?: throw ExtException("扩展包缺少 $name")
                val want = files.getString(name)
                val d = MessageDigest.getInstance("MD5")
                var size = 0L
                z.getInputStream(ze).use { ins ->
                    val buf = ByteArray(1 shl 18)
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        d.update(buf, 0, n)
                        size += n
                    }
                }
                val got = buildString {
                    for (b in d.digest()) append(String.format("%02x", b.toInt() and 0xff))
                }
                if (!got.equals(want, ignoreCase = true)) {
                    throw ExtException("$name md5 校验失败")
                }
                entries.add(Entry(name, got, size))
            }
            if (entries.isEmpty()) throw ExtException("扩展包没有可用文件")
            ExternalLogger.log(TAG, "prepare ok entries=${entries.size} zipMd5=${md5OfFile(zipFile)}")
            Prepared(zipFile, md5OfFile(zipFile), entries)
        }
    }

    private fun rootfsStamp(context: Context): String =
        try {
            File(context.filesDir, ".rootfs-stamp").readText().trim()
        } catch (_: Throwable) {
            ""
        }

    private fun markText(context: Context, zipMd5: String): String =
        "${RuntimePayload.VERSION}:${rootfsStamp(context)}:$zipMd5"

    /** 后端启动时调用：有扩展包且标记不匹配才应用，失败不阻断启动。 */
    @JvmStatic
    fun ensureOnBoot(context: Context) {
        try {
            val zip = externalZip(context)
            if (!zip.isFile) return
            val mark = File(context.filesDir, MARK)
            val prepared = prepare(context, zip)
            val want = markText(context, prepared.zipMd5)
            if (mark.isFile && mark.readText().trim() == want) {
                ExternalLogger.log(TAG, "already applied, skip")
                return
            }
            apply(context, prepared)
        } catch (t: Throwable) {
            ExternalLogger.log(TAG, "boot apply skipped: ${t.message}")
        }
    }

    /** 校验通过后流式解压进 rootfs/opt/codex/ 并写入应用标记。 */
    fun apply(context: Context, prepared: Prepared): Int {
        val rootfs = File(context.filesDir, RuntimePayload.ROOTFS_DIR)
        val zip = ZipFile(prepared.source)
        var count = 0
        try {
            for (e in prepared.entries) {
                val dst = File(rootfs, e.name)
                dst.parentFile?.mkdirs()
                val tmp = File(dst.absolutePath + ".ext")
                zip.getInputStream(zip.getEntry(e.name)).use { ins ->
                    FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(1 shl 18)
                        while (true) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                        out.flush()
                        out.fd.sync()
                    }
                }
                if (tmp.length() != e.size) {
                    tmp.delete()
                    throw ExtException("${e.name} 解压长度不符")
                }
                tmp.setExecutable(true, false)
                tmp.setReadable(true, false)
                if (!tmp.renameTo(dst)) {
                    FileOutputStream(dst).use { out ->
                        tmp.inputStream().use { it.copyTo(out, 1 shl 18) }
                        out.flush()
                        out.fd.sync()
                    }
                    tmp.delete()
                }
                dst.setExecutable(true, false)
                count++
                ExternalLogger.log(TAG, "applied ${e.name} ${dst.length()}B md5=${e.md5}")
            }
            File(context.filesDir, MARK).writeText(markText(context, prepared.zipMd5))
            return count
        } finally {
            try { zip.close() } catch (_: Throwable) {}
        }
    }

    /** 设置页状态显示。 */
    fun status(context: Context): String {
        val zip = externalZip(context)
        if (!zip.isFile) return "未导入扩展包（APK 精简模式，直连对话不受影响）"
        return try {
            val p = prepare(context, zip)
            val mark = File(context.filesDir, MARK)
            val on = mark.isFile && mark.readText().trim() == markText(context, p.zipMd5)
            "已就绪：${p.entries.size} 个二进制，%.2f MB，%s".format(
                zip.length() / 1048576.0,
                if (on) "已应用到 rootfs" else "待应用（重启后端生效）"
            )
        } catch (t: Throwable) {
            "扩展包校验失败：${t.message}"
        }
    }

    /** 删除已应用标记，迫使下次启动重新应用扩展包。 */
    fun clearMark(context: Context) {
        File(context.filesDir, MARK).delete()
    }
}
