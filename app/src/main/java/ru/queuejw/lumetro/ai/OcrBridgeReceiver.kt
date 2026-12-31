package ru.queuejw.lumetro.ai

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.ResultReceiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * v8.42 安全加固：把启动器现成的识屏能力(无障碍截屏 + PP-OCRv5)开放成受控的
 * 进程间接口，供独立 CodexWeb App 的「手机控制」模式调用。
 *
 * 修复 P0-1（公开固定 Token 可被任意 App 窃取屏幕文字）：
 * - 移除固定字面量 Token，改为每安装随机生成 256-bit Token，仅存本应用私有 SharedPreferences；
 * - 调用方必须通过「显式用户配对」(ACTION_PAIR → OcrBridgePairActivity) 才能拿到 Token，
 *   且每次 OCR 请求同时校验「调用方包名/签名」+「动态 Token」；
 * - 同签名调用方自动信任（无需配对），不同签名者必须配对后才可触发；
 * - ResultReceiver 点对点回传，不落盘、不广播结果。
 */
class OcrBridgeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != ACTION_OCR && action != ACTION_PAIR) return
        @Suppress("DEPRECATION")
        val reply = intent.getParcelableExtra<ResultReceiver>(EXTRA_RECEIVER) ?: return
        val callers = callerPackages(context)
        if (callers.isEmpty()) {
            sendError(reply, "无法识别调用方身份")
            return
        }

        if (action == ACTION_PAIR) {
            val i = Intent(context, OcrBridgePairActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(EXTRA_CALLER_PACKAGES, callers.toTypedArray())
                putExtra(EXTRA_RECEIVER, reply)
            }
            try { context.startActivity(i) }
            catch (t: Throwable) { sendError(reply, "配对界面启动失败：${t.message}") }
            return
        }

        val sameSig = callers.any { isSameSignature(context, it) }
        val paired = callers.any { isPaired(context, it) }
        val supplied = intent.getStringExtra(EXTRA_TOKEN) ?: ""
        val token = getOrCreateToken(context)
        val tokenOk = supplied.isNotEmpty() && constantTimeEquals(token, supplied)
        if (!sameSig && !(paired && tokenOk)) {
            sendError(reply, "未授权：请先通过 OCR_PAIR 由用户确认配对")
            return
        }

        // 不使用 goAsync()：PendingResult 约 10s 超时会杀掉启动器进程。
        // 用应用级长生命周期协程执行，18s 主动回传错误 (< CodexWeb 20s 超时)。
        scope.launch {
            val bundle = Bundle()
            try {
                val result = withTimeoutOrNull(REPLY_TIMEOUT_MS) {
                    PhoneControl.execute("ocr", "")
                }
                if (result == null) {
                    bundle.putBoolean(KEY_OK, false)
                    bundle.putString(KEY_OUT, "")
                    bundle.putString(KEY_ERR, "识屏超时：${REPLY_TIMEOUT_MS / 1000}s 内未完成，引擎首次加载较慢请重试")
                    bundle.putInt(KEY_COUNT, 0)
                } else {
                    bundle.putBoolean(KEY_OK, result.optBoolean("ok", false))
                    bundle.putString(KEY_OUT, result.optString("out", ""))
                    bundle.putString(KEY_ERR, result.optString("error", ""))
                    bundle.putInt(KEY_COUNT, result.optInt("count", 0))
                }
            } catch (t: Throwable) {
                bundle.putBoolean(KEY_OK, false)
                bundle.putString(KEY_OUT, "")
                bundle.putString(KEY_ERR, "${t.javaClass.simpleName}: ${t.message}")
                bundle.putInt(KEY_COUNT, 0)
            } finally {
                try { reply.send(0, bundle) } catch (ignored: Throwable) {}
            }
        }
    }

    companion object {
        const val ACTION_OCR = "com.aishell.codexweb.action.OCR_REQUEST"
        const val ACTION_PAIR = "com.aishell.codexweb.action.OCR_PAIR"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_RECEIVER = "receiver"
        const val EXTRA_CALLER_PACKAGES = "caller_packages"

        const val KEY_OK = "ok"
        const val KEY_OUT = "out"
        const val KEY_ERR = "err"
        const val KEY_COUNT = "count"
        const val KEY_PAIRED_TOKEN = "paired_token"

        private const val PREFS = "ocr_bridge_secure"
        private const val KEY_TOKEN = "bridge_token"
        private const val KEY_PAIRED = "paired_callers"
        private const val REPLY_TIMEOUT_MS = 18_000L

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun getOrCreateToken(ctx: Context): String {
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val existing = sp.getString(KEY_TOKEN, "")
            if (!existing.isNullOrEmpty() && existing.length == 64) return existing
            val buf = ByteArray(32)
            SecureRandom().nextBytes(buf)
            val token = buf.joinToString("") { "%02x".format(it) }
            sp.edit().putString(KEY_TOKEN, token).commit()
            return token
        }

        fun isPaired(ctx: Context, pkg: String): Boolean {
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return sp.getStringSet(KEY_PAIRED, emptySet())?.contains(pkg) == true
        }

        fun addPaired(ctx: Context, pkg: String) {
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val set = (sp.getStringSet(KEY_PAIRED, emptySet()) ?: emptySet()).toMutableSet()
            set.add(pkg)
            sp.edit().putStringSet(KEY_PAIRED, set).commit()
        }

        fun callerPackages(ctx: Context): Set<String> {
            val uid = Binder.getCallingUid()
            return try {
                ctx.packageManager.getPackagesForUid(uid)?.toSet() ?: emptySet()
            } catch (_: Throwable) {
                emptySet()
            }
        }

        fun signatureFingerprint(ctx: Context, pkg: String): String {
            return try {
                val pi = ctx.packageManager.getPackageInfo(
                    pkg, PackageManager.GET_SIGNING_CERTIFICATES
                )
                val sig = pi.signingInfo?.apkContentsSigners?.firstOrNull()
                    ?: pi.signatures?.firstOrNull()
                    ?: return "-"
                val digest = MessageDigest.getInstance("SHA-256")
                digest.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }.take(12)
            } catch (_: Throwable) {
                "-"
            }
        }

        fun isSameSignature(ctx: Context, pkg: String): Boolean {
            if (pkg == ctx.packageName) return true
            val mine = signatureFingerprint(ctx, ctx.packageName)
            val other = signatureFingerprint(ctx, pkg)
            return mine != "-" && mine == other
        }

        fun constantTimeEquals(a: String, b: String): Boolean {
            return MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
        }

        fun sendError(reply: ResultReceiver?, msg: String) {
            if (reply == null) return
            try {
                val b = Bundle()
                b.putBoolean(KEY_OK, false)
                b.putString(KEY_OUT, "")
                b.putString(KEY_ERR, msg)
                b.putInt(KEY_COUNT, 0)
                reply.send(0, b)
            } catch (ignored: Throwable) {}
        }
    }
}
