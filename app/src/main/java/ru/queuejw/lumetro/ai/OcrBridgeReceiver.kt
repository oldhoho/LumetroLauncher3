package ru.queuejw.lumetro.ai

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.ResultReceiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * v144: 把启动器现成的识屏能力(无障碍截屏 + PP-OCRv5)开放成一个受控的
 * 进程间接口,供独立 CodexWeb App 的「手机控制」模式调用。
 *
 * 设计要点:
 * - 显式组件广播 + 共享密钥校验:两个 App 签名不同,不能用 signature 权限;
 *   因此用 exported receiver + 固定 token,只有知道 token 的调用方才能触发。
 * - ResultReceiver 点对点回传:不落盘、不广播结果,避免别的 App 拿到屏幕文字。
 * - 能力全部复用 PhoneControl.execute("ocr") -> executeOcr(),这里只做协议层,
 *   不复制任何 OCR/截屏逻辑;要调整"重要信息"格式仍只改 formatOcrText。
 */
class OcrBridgeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (ACTION != intent.action) return
        if (TOKEN != intent.getStringExtra(EXTRA_TOKEN)) return

        @Suppress("DEPRECATION")
        val reply = intent.getParcelableExtra<ResultReceiver>(EXTRA_RECEIVER) ?: return

        val pending = goAsync()
        scope.launch {
            val bundle = Bundle()
            try {
                val result = PhoneControl.execute("ocr", "")
                bundle.putBoolean(KEY_OK, result.optBoolean("ok", false))
                bundle.putString(KEY_OUT, result.optString("out", ""))
                bundle.putString(KEY_ERR, result.optString("error", ""))
                bundle.putInt(KEY_COUNT, result.optInt("count", 0))
            } catch (t: Throwable) {
                bundle.putBoolean(KEY_OK, false)
                bundle.putString(KEY_OUT, "")
                bundle.putString(KEY_ERR, "${t.javaClass.simpleName}: ${t.message}")
                bundle.putInt(KEY_COUNT, 0)
            } finally {
                try {
                    reply.send(0, bundle)
                } catch (ignored: Throwable) {
                }
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION = "com.aishell.codexweb.action.OCR_REQUEST"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_RECEIVER = "receiver"

        const val KEY_OK = "ok"
        const val KEY_OUT = "out"
        const val KEY_ERR = "err"
        const val KEY_COUNT = "count"

        // 与 CodexWeb PhoneControlBridge.OCR_TOKEN 保持一致。
        const val TOKEN = "cx-ocr-bridge-2026"

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
