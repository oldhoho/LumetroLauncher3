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
import kotlinx.coroutines.withTimeoutOrNull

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

        // v2.8 修复：不使用 goAsync()。
        // goAsync() 的 PendingResult 有约 10s 的系统超时窗口，而首次 PP-OCRv5 引擎
        // 加载 + 全屏 CPU 推理很容易超过它，超时会被系统判为广播无响应，进而杀掉
        // 启动器进程（表现为「调用时启动器崩溃」）。改用应用级长生命周期协程执行，
        // 不受广播超时约束；并用 withTimeoutOrNull 在 18s（< CodexWeb 20s 超时）
        // 主动回传错误，避免调用方干等到超时降级。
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
                try {
                    reply.send(0, bundle)
                } catch (ignored: Throwable) {
                }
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

        // 必须小于 CodexWeb 侧 OCR_TIMEOUT_MS(20000)，以便主动回传、不触发其降级。
        private const val REPLY_TIMEOUT_MS = 18_000L

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
