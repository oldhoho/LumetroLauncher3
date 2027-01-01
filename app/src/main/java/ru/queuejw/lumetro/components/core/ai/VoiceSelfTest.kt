package ru.queuejw.lumetro.components.core.ai

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Toast
import androidx.core.content.ContextCompat
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger
import java.util.LinkedHashSet

/**
 * v8.63: 一键语音自检——回答「系统 SpeechRecognizer 到底能不能用」。
 *
 * 分三层给出确定结论（纯本地、零 token、不触碰任何缓存/提示词红线）：
 *   1. 权限与引擎枚举：queryIntentServices(ACTION_RECOGNIZE_SPEECH) 列出真实引擎包名；
 *   2. 离线试识别：EXTRA_PREFER_OFFLINE=true，真实 startListening 一次；
 *   3. 离线失败自动回退在线：EXTRA_PREFER_OFFLINE=false，再真实识别一次。
 *
 * 所有结论强制落盘到 ExternalLogger（标签 VoiceSelfTest），反馈包可直接检索；
 * 同时以 Toast + 询问窗提示回显，用户无需连电脑即可看到结果。
 */
object VoiceSelfTest {
    private const val TAG = "VoiceSelfTest"
    private const val PROBE_TIMEOUT_MS = 9000L
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running = false

    @JvmStatic
    fun run(ctx: Context) {
        if (running) {
            ExternalLogger.log(TAG, "already running", force = true)
            return
        }
        if (VoiceLiveService.isActive) {
            val msg = "请先结束语音对话，再做自检"
            ExternalLogger.log(TAG, "skip: voice live active", force = true)
            show(ctx, msg)
            return
        }
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ExternalLogger.log(TAG, "RECORD_AUDIO denied -> permission activity", force = true)
            try {
                ctx.startActivity(Intent(ctx, VoicePermissionActivity::class.java)
                    .putExtra("auto_start_selftest", true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) {
                ExternalLogger.log(TAG, "permission activity FAILED: ${e.message}", force = true)
                show(ctx, "麦克风权限申请失败，无法自检")
            }
            return
        }
        running = true
        val app = ctx.applicationContext
        val engines = listEngines(app)
        val available = try { SpeechRecognizer.isRecognitionAvailable(app) } catch (_: Throwable) { false }
        ExternalLogger.log(TAG, "start available=$available engines=$engines", force = true)
        show(app, "语音自检中：离线→在线…")
        if (!available || engines.isEmpty()) {
            finish(app, available, engines, Probe(false, -1, "", false), null)
            return
        }

        probe(app, offline = true) { offline ->
            if (offline.ok) {
                finish(app, available, engines, offline, null)
            } else {
                ExternalLogger.log(TAG, "offline failed err=${offline.error} -> fallback online", force = true)
                probe(app, offline = false) { online ->
                    finish(app, available, engines, offline, online)
                }
            }
        }
    }

    private fun listEngines(ctx: Context): List<String> {
        return try {
            val infos = ctx.packageManager.queryIntentServices(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH), 0
            )
            val set = LinkedHashSet<String>()
            for (info in infos) {
                set.add("${info.serviceInfo.packageName}/${info.serviceInfo.name}")
            }
            set.toList()
        } catch (e: Exception) {
            ExternalLogger.log(TAG, "listEngines FAILED: ${e.message}", force = true)
            emptyList()
        }
    }

    private data class Probe(val ok: Boolean, val error: Int, val text: String, val timeout: Boolean)

    /** 真实唤起一次系统识别；onReadyForSpeech 后等待 onResults/onError，超时兜底。 */
    private fun probe(ctx: Context, offline: Boolean, done: (Probe) -> Unit) {
        val mode = if (offline) "offline" else "online"
        if (!try {
                SpeechRecognizer.isRecognitionAvailable(ctx)
            } catch (_: Throwable) { false }
        ) {
            ExternalLogger.log(TAG, "$mode skip: no recognizer service", force = true)
            done(Probe(false, -1, "", false))
            return
        }
        var sr: SpeechRecognizer? = null
        var finished = false
        var timeout: Runnable? = null
        fun cleanup() {
            timeout?.let { main.removeCallbacks(it) }
            try { sr?.cancel() } catch (_: Throwable) {}
            try { sr?.destroy() } catch (_: Throwable) {}
            sr = null
        }
        fun complete(p: Probe) {
            if (finished) return
            finished = true
            ExternalLogger.log(TAG, "$mode RESULT ok=${p.ok} err=${p.error} text=${p.text.take(40)}", force = true)
            cleanup()
            done(p)
        }
        timeout = Runnable {
            if (finished) return@Runnable
            finished = true
            ExternalLogger.log(TAG, "$mode TIMEOUT after ${PROBE_TIMEOUT_MS}ms", force = true)
            cleanup()
            done(Probe(false, -1, "", true))
        }
        try {
            sr = SpeechRecognizer.createSpeechRecognizer(ctx.applicationContext)
            sr?.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    ExternalLogger.log(TAG, "$mode ready", force = true)
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partial: Bundle?) {}
                override fun onResults(results: Bundle?) {
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty()
                    complete(Probe(text.isNotBlank(), 0, text, false))
                }
                override fun onError(error: Int) {
                    complete(Probe(false, error, "", false))
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, offline)
                putExtra(RecognizerIntent.EXTRA_PROMPT, "语音自检，请说一句话")
            }
            sr?.startListening(intent)
            // v8.64: 从 startListening 起算总超时；部分 ROM 引擎缺失时 onReadyForSpeech
            // 永不回调，仅在 ready 后计时会让自检永久挂起、running 卡死。
            timeout?.let { main.postDelayed(it, PROBE_TIMEOUT_MS + 1500L) }
            ExternalLogger.log(TAG, "$mode startListening preferOffline=$offline", force = true)
        } catch (e: Exception) {
            ExternalLogger.log(TAG, "$mode FAILED: ${e.message}", force = true)
            complete(Probe(false, -1, "", false))
        }
    }

    private fun finish(ctx: Context, available: Boolean, engines: List<String>, offline: Probe, online: Probe?) {
        running = false
        val verdict = when {
            !available || engines.isEmpty() -> "系统无语音识别引擎（请改用键盘语音大图标）"
            offline.ok -> "离线可用（引擎已就绪）"
            online?.ok == true -> "离线不可用，在线可用（已自动回退）"
            online?.timeout == true -> "识别无响应（超时，检查麦克风/网络）"
            else -> "识别失败（离线 err=${offline.error}，在线 err=${online?.error}）"
        }
        ExternalLogger.log(
            TAG,
            "CONCLUSION available=$available engines=${engines.joinToString(",")} " +
                "offline=${if (offline.ok) "OK:${offline.text.take(30)}" else "ERR:${offline.error}"} " +
                "online=${if (online == null) "skipped" else if (online.ok) "OK:${online.text.take(30)}" else "ERR:${online.error}"} " +
                "verdict=$verdict",
            force = true
        )
        show(ctx, "🔍 语音自检：$verdict")
    }

    private fun show(ctx: Context, msg: String) {
        main.post {
            try {
                Toast.makeText(ctx.applicationContext, msg, Toast.LENGTH_LONG).show()
            } catch (_: Throwable) {}
            try { PendingStickyBar.showNoticeText(msg) } catch (_: Throwable) {}
        }
    }
}
