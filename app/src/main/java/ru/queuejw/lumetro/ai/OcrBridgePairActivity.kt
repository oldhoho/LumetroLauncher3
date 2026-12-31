package ru.queuejw.lumetro.ai

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.ResultReceiver

/**
 * v8.42 P0-1 配对确认界面：不同签名的外部 App 必须经用户显式确认，
 * 才能获知本install随机生成的 OCR 桥接 Token 并读取屏幕文字。
 */
class OcrBridgePairActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        val reply: ResultReceiver? = intent?.getParcelableExtra(OcrBridgeReceiver.EXTRA_RECEIVER)
        val callers = intent?.getStringArrayExtra(OcrBridgeReceiver.EXTRA_CALLER_PACKAGES)
            ?.filter { !it.isNullOrEmpty() } ?: emptyList()

        if (callers.isEmpty() || reply == null) {
            OcrBridgeReceiver.sendError(reply, "配对请求缺少调用方或回传通道")
            finish()
            return
        }

        // 同签名调用方自动信任，直接回传动态 Token。
        if (callers.any { OcrBridgeReceiver.isSameSignature(this, it) }) {
            val b = Bundle()
            b.putString(OcrBridgeReceiver.KEY_PAIRED_TOKEN, OcrBridgeReceiver.getOrCreateToken(this))
            try { reply.send(0, b) } catch (ignored: Throwable) {}
            finish()
            return
        }

        val pkg = callers.joinToString("、")
        val fp = callers.joinToString("\n") { p ->
            "$p (签名 ${OcrBridgeReceiver.signatureFingerprint(this, p)})"
        }

        AlertDialog.Builder(this)
            .setTitle("允许配对屏幕识屏能力？")
            .setMessage(
                "调用方：$pkg\n$fp\n\n" +
                    "允许后该应用可按需触发本应用的无障碍截屏与 OCR，并取回屏幕文字。" +
                    "仅在你信任该应用时点击「允许配对」。"
            )
            .setPositiveButton("允许配对") { _, _ ->
                callers.forEach { OcrBridgeReceiver.addPaired(this, it) }
                val b = Bundle()
                b.putString(OcrBridgeReceiver.KEY_PAIRED_TOKEN, OcrBridgeReceiver.getOrCreateToken(this))
                try { reply.send(0, b) } catch (ignored: Throwable) {}
                finish()
            }
            .setNegativeButton("拒绝") { _, _ ->
                OcrBridgeReceiver.sendError(reply, "用户拒绝配对")
                finish()
            }
            .setOnCancelListener {
                OcrBridgeReceiver.sendError(reply, "用户取消配对")
                finish()
            }
            .show()
    }
}
