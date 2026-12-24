package com.tk.quicksearch

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * v7.42: 移植 DailyHot backup/（BackupArchive + BackupCrypto + BackupRepository）。
 * 纯 JDK ZIP + AES-256-GCM / PBKDF2WithHmacSHA256(120000, 256bit)，零新依赖。
 * 与上游格式对齐：manifest.json(schemaVersion=1, createdAt, encrypted) +
 * payload.json 或 payload.enc（salt:iv:ciphertext 三段 Base64）；解压上限 50MB。
 */
object QuickSearchDailyHotBackup {

    private const val MANIFEST = "manifest.json"
    private const val PAYLOAD = "payload.json"
    private const val PAYLOAD_ENC = "payload.enc"
    private const val ITERATIONS = 120_000
    private const val KEY_BITS = 256
    private const val MAX_UNCOMPRESSED = 50 * 1024 * 1024
    private val random = SecureRandom()

    data class ImportResult @JvmOverloads constructor(
        val ok: Boolean, val message: String, val snapshots: Int = 0
    )

    /** 导出当前新闻页全部本地数据（缓存 / 14 天快照 / 收藏含备注 / 感想含标签 / 关注词 / 设置）。 */
    @JvmStatic
    fun exportBackup(context: Context, out: OutputStream, password: String? = null) {
        val plain = QuickSearchDailyHot.exportPayload(context).toString()
        val encrypted = !password.isNullOrBlank()
        val manifest = JSONObject().apply {
            put("schemaVersion", 1)
            put("createdAt", System.currentTimeMillis())
            put("encrypted", encrypted)
        }
        val entryName = if (encrypted) PAYLOAD_ENC else PAYLOAD
        val content = if (encrypted) encrypt(plain, password.orEmpty()) else plain
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(MANIFEST))
            zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(entryName))
            zip.write(content.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.flush()
        }
    }

    @JvmStatic
    fun importBackup(context: Context, input: InputStream, password: String? = null): ImportResult {
        return try {
            val entries = readEntries(input)
            val manifestText = entries[MANIFEST]
                ?: return ImportResult(false, "备份缺少 manifest.json")
            val manifest = JSONObject(manifestText)
            val ver = manifest.optInt("schemaVersion", -1)
            if (ver != 1) return ImportResult(false, "不支持的备份版本：$ver")
            val payloadText = if (manifest.optBoolean("encrypted", false)) {
                val enc = entries[PAYLOAD_ENC]
                    ?: return ImportResult(false, "备份缺少加密内容")
                if (password.isNullOrBlank()) return ImportResult(false, "该备份需要密码")
                try { decrypt(enc, password) }
                catch (t: Throwable) { return ImportResult(false, "备份密码或数据格式错误") }
            } else {
                entries[PAYLOAD] ?: return ImportResult(false, "备份缺少数据内容")
            }
            val payload = JSONObject(payloadText)
            if (payload.optInt("schemaVersion", 0) != 2) {
                return ImportResult(false, "备份数据结构不兼容")
            }
            val snapshots = QuickSearchDailyHot.importPayload(context, payload)
            ImportResult(true, "导入成功：恢复 $snapshots 天快照并合并收藏/感想/关注词", snapshots)
        } catch (t: Throwable) {
            ImportResult(false, "导入失败：${t.message ?: "格式错误"}")
        }
    }

    private fun readEntries(input: InputStream): Map<String, String> {
        val result = HashMap<String, String>()
        var total = 0
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val buf = ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (true) {
                    val n = zip.read(chunk)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_UNCOMPRESSED) throw IllegalArgumentException("备份文件过大")
                    buf.write(chunk, 0, n)
                }
                result[entry.name] = buf.toString("UTF-8")
                zip.closeEntry()
            }
        }
        return result
    }

    /** 与上游 BackupCrypto 完全一致的算法参数，Base64 使用 android.util.Base64 兼容 API 24。 */
    @JvmStatic
    fun encrypt(value: String, password: String): String {
        val salt = ByteArray(16).also(random::nextBytes)
        val iv = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(password, salt), GCMParameterSpec(128, iv))
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return listOf(b64(salt), b64(iv), b64(encrypted)).joinToString(":")
    }

    @JvmStatic
    fun decrypt(value: String, password: String): String {
        val parts = value.split(":", limit = 3)
        require(parts.size == 3) { "备份密码或数据格式错误" }
        val salt = unb64(parts[0])
        val iv = unb64(parts[1])
        val encrypted = unb64(parts[2])
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, deriveKey(password, salt), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }

    private fun deriveKey(password: String, salt: ByteArray): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(password.toCharArray(), salt, ITERATIONS, KEY_BITS)
        return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
    }

    private fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun unb64(s: String): ByteArray = Base64.decode(s, Base64.DEFAULT)
}
