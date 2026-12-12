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
 * 小文件热更新器。
 *
 * 把与 rootfs 无关的轻量文件（codexd.py / index.html / launch.sh）打成 update.zip
 * 放进 App 私有目录，校验 md5 后写入 files/payload/，重启后端即由 BackendService.boot()
 * 的 copyText 覆盖到运行目录生效。全程不碰 rootfs.gztar、bin 目录、VERSION、.payload-version。
 *
 * 更新包格式（zip 根）：
 *   manifest.json  {"version":165,"note":"...","files":{"codexd.py":"<md5>", ...}}
 *   codexd.py / index.html / launch.sh
 */
object PayloadUpdater {
    private const val TAG = "PayloadUpdater"
    private const val MANIFEST = "manifest.json"

    /** 逻辑名 -> payload member 名（白名单）。不在表里的文件一律忽略。 */
    private val ALLOWED = linkedMapOf(
        "codexd.py" to "codexweb/codexd.py",
        "index.html" to "codexweb/ui/index.html",
        "launch.sh" to "codexweb/launch.sh"
    )

    data class Entry(val name: String, val member: String, val md5: String, val size: Int)
    data class Prepared(val source: File, val version: Int, val note: String, val entries: List<Entry>)

    class UpdateException(message: String) : Exception(message)

    private fun md5(bytes: ByteArray): String {
        val d = MessageDigest.getInstance("MD5").digest(bytes)
        val sb = StringBuilder()
        for (b in d) sb.append(String.format("%02x", b.toInt() and 0xff))
        return sb.toString()
    }

    /** App 私有外部目录里的 update.zip（无需任何存储权限）。 */
    fun privateZip(context: Context): File? {
        val f = File(context.getExternalFilesDir(null), "update.zip")
        return if (f.isFile) f else null
    }

    /** 把 SAF 选到的 Uri 复制成私有 update.zip，返回它。 */
    fun importUri(context: Context, uri: Uri): File {
        val dst = File(context.getExternalFilesDir(null), "update.zip")
        dst.parentFile?.mkdirs()
        val input = context.contentResolver.openInputStream(uri)
            ?: throw UpdateException("无法打开更新包")
        input.use { ins ->
            FileOutputStream(dst).use { out ->
                val buf = ByteArray(262144)
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                out.flush()
                out.fd.sync()
            }
        }
        ExternalLogger.log(TAG, "imported update.zip len=" + dst.length())
        return dst
    }

    /** 解析并校验更新包；任一 md5 不符则整体失败，不进入应用阶段。 */
    fun prepare(context: Context, zipFile: File): Prepared {
        ExternalLogger.log(TAG, "prepare ${zipFile.name} len=${zipFile.length()}")
        val z: ZipFile
        try {
            z = ZipFile(zipFile)
        } catch (t: Throwable) {
            throw UpdateException("无法打开更新包：${t.message}")
        }
        return z.use { zip ->
            val me = zip.getEntry(MANIFEST) ?: throw UpdateException("更新包缺少 $MANIFEST")
            val mfText = zip.getInputStream(me).bufferedReader().use { it.readText() }
            val mf = try {
                JSONObject(mfText)
            } catch (t: Throwable) {
                throw UpdateException("manifest 解析失败：${t.message}")
            }
            val version = mf.optInt("version", -1)
            if (version <= 0) throw UpdateException("manifest 版本号无效：$version")
            val note = mf.optString("note", "")
            val filesObj = mf.optJSONObject("files") ?: throw UpdateException("manifest 缺少 files")

            val entries = ArrayList<Entry>()
            for ((name, member) in ALLOWED) {
                if (!filesObj.has(name)) continue
                val want = filesObj.getString(name).lowercase()
                val ze = zip.getEntry(name) ?: throw UpdateException("更新包缺少文件 $name")
                val bytes = zip.getInputStream(ze).use { it.readBytes() }
                val got = md5(bytes)
                if (got != want) {
                    throw UpdateException("$name 校验失败（期望 $want，实际 $got）")
                }
                entries.add(Entry(name, member, got, bytes.size))
            }
            if (entries.isEmpty()) throw UpdateException("更新包没有可更新的文件")
            ExternalLogger.log(TAG, "prepare ok version=$version entries=${entries.size}")
            Prepared(zipFile, version, note, entries)
        }
    }

    /** 校验通过后写入 files/payload/ 对应文件；先写临时文件再替换，避免写坏运行文件。 */
    fun apply(context: Context, prepared: Prepared): Int {
        val zip = ZipFile(prepared.source)
        return zip.use { z ->
            var count = 0
            for (e in prepared.entries) {
                val ze = z.getEntry(e.name) ?: throw UpdateException("应用时 zip 缺少 ${e.name}")
                val bytes = z.getInputStream(ze).use { it.readBytes() }
                if (md5(bytes) != e.md5) throw UpdateException("应用时 ${e.name} 校验失败")
                val dst = RuntimePayload.member(context, e.member)
                dst.parentFile?.mkdirs()
                val tmp = File(dst.absolutePath + ".upd")
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    out.flush()
                    out.fd.sync()
                }
                if (!tmp.renameTo(dst)) {
                    // FUSE 上 rename 到已存在文件偶发失败，退回直接覆盖
                    FileOutputStream(dst).use { out ->
                        out.write(bytes)
                        out.flush()
                        out.fd.sync()
                    }
                    tmp.delete()
                }
                count++
                ExternalLogger.log(TAG, "applied ${e.name} -> ${dst.name} ${bytes.size}B md5=${e.md5}")
            }
            count
        }
    }

    /** 当前生效的 payload 版本标记（仅用于界面显示）。 */
    fun currentVersion(context: Context): String = try {
        RuntimePayload.member(context, "VERSION").readText().trim()
    } catch (t: Throwable) {
        "?"
    }

    /** 重启后端服务，让新的 payload 文件经 copyText 生效。 */
    fun restartBackend(context: Context) {
        try { BackendService.stop(context) } catch (t: Throwable) {
            ExternalLogger.log(TAG, "restart stop: ${t.message}")
        }
        try { BackendService.start(context) } catch (t: Throwable) {
            ExternalLogger.log(TAG, "restart start: ${t.message}")
        }
        ExternalLogger.log(TAG, "backend restarted")
    }
}
