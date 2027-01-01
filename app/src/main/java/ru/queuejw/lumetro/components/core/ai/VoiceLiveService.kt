package ru.queuejw.lumetro.components.core.ai

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import ru.queuejw.lumetro.ai.AiConsoleClient
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger
import ru.queuejw.lumetro.R

/**
 * v8.61: 移植自原项目 saurlax/a13n-go 的 VoiceService.kt（前台服务 + 持续通知 + 控制动作），
 * 承载 [VoiceLiveSession] 的连续语音对话 lifecycle。
 *
 * 用户中途开口插话时：VAD 触发 [VoiceLiveSession.onBargeIn] → 立即停播报、
 * 调 AiConsoleClient.pauseToAsk() 挂起当前任务（不杀进程、不丢阶段上下文）→
 * 系统识别插话内容 → 在悬浮窗内提交为新指令，实现「语音直接对话 + 随时插话」。
 */
class VoiceLiveService : Service() {
    companion object {
        private const val TAG = "VoiceLiveSvc"
        private const val CHANNEL = "lumetro_voice_live"
        private const val NOTICE = 8821
        private const val ACTION_START = "start"
        private const val ACTION_STOP = "stop"
        private const val ACTION_PAUSE = "pause"
        private const val ACTION_MUTE = "mute"

        @Volatile
        var current: VoiceLiveSession? = null
            private set

        val isActive: Boolean get() = current?.isActive == true

        @JvmStatic
        fun start(ctx: Context) {
            if (isActive) return
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ExternalLogger.log(TAG, "RECORD_AUDIO not granted -> permission activity", force = true)
                try {
                    ctx.startActivity(Intent(ctx, VoicePermissionActivity::class.java)
                        .putExtra("auto_start_live", true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) {
                    ExternalLogger.log(TAG, "permission activity FAILED: ${e.message}", force = true)
                }
                return
            }
            try {
                val intent = Intent(ctx, VoiceLiveService::class.java).setAction(ACTION_START)
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent)
                else ctx.startService(intent)
            } catch (e: Exception) {
                ExternalLogger.log(TAG, "start FAILED: ${e.message}", force = true)
            }
        }

        /** 通知栏 / 对话窗一键切换语音对话；返回当前是否处于活跃态。 */
        @JvmStatic
        fun toggle(ctx: Context): Boolean {
            if (isActive) {
                stop(ctx)
                return false
            }
            start(ctx)
            return true
        }

        @JvmStatic
        fun stop(ctx: Context) {
            try {
                ctx.stopService(Intent(ctx, VoiceLiveService::class.java))
            } catch (_: Throwable) {}
            current?.stop()
        }

        @JvmStatic
        fun speak(text: String) {
            current?.speak(text)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var stateLabel = "🎧 语音对话 · 聆听中"

    /** v8.62: AI 回复完成时的唯一朗读入口（消费一次性朗读令牌，零额外 token）。 */
    private val replyListener: (String) -> Unit = { raw ->
        val clean = raw.replace(Regex("[\\[\\]()*#`|>]"), "").trim().take(220)
        if (clean.isNotBlank() && current?.isActive == true) {
            ExternalLogger.log(TAG, "reply speak len=${clean.length}", force = true)
            current?.speak(clean)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "语音实时对话", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "连续语音监听与插话打断"
                    setShowBadge(false)
                }
            )
        }
    }

    private fun actionIntent(action: String): PendingIntent {
        val i = Intent(this, VoiceLiveService::class.java).setAction(action)
        return PendingIntent.getService(
            this, action.hashCode(), i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun notice(): Notification {
        val stopped = actionIntent(ACTION_STOP)
        val paused = actionIntent(ACTION_PAUSE)
        val muted = actionIntent(ACTION_MUTE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Lumetro 语音实时对话")
            .setContentText(stateLabel)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_media_pause, "暂停/恢复", paused)
            .addAction(android.R.drawable.ic_menu_info_details, "静音/取消", muted)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "结束", stopped)
            .setContentIntent(stopped)
            .build()
    }

    private fun updateNotice() {
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.notify(NOTICE, notice())
        } catch (e: Exception) {
            ExternalLogger.log(TAG, "notice FAILED: ${e.message}", force = true)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                current?.stop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                val s = current ?: return START_NOT_STICKY
                s.setPaused(!s.currentState.let { it == VoiceLiveSession.State.PAUSED })
                return START_NOT_STICKY
            }
            ACTION_MUTE -> {
                current?.toggleMute()
                return START_NOT_STICKY
            }
        }
        if (current != null) return START_NOT_STICKY
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTICE, notice(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                @Suppress("DEPRECATION")
                startForeground(NOTICE, notice())
            }
        } catch (e: Exception) {
            ExternalLogger.log(TAG, "startForeground FAILED: ${e.message}", force = true)
        }
        val session = VoiceLiveSession(
            ctx = this,
            onState = { st ->
                stateLabel = when (st) {
                    VoiceLiveSession.State.CONNECTING -> "🎧 正在连接语音…"
                    VoiceLiveSession.State.LISTENING -> "🎧 聆听中 · 开口即可插话"
                    VoiceLiveSession.State.BARGE_IN -> "🗣 识别插话中…"
                    VoiceLiveSession.State.THINKING -> "🧠 正在处理你的语音…"
                    VoiceLiveSession.State.SPEAKING -> "🔊 播报中 · 开口即可打断"
                    VoiceLiveSession.State.MUTED -> "🔇 已静音"
                    VoiceLiveSession.State.PAUSED -> "⏸ 已暂停"
                }
                updateNotice()
                PendingStickyBar.onVoiceLiveState(stateLabel)
            },
            onPartial = { text ->
                PendingStickyBar.showLiveVoice(this, text)
            },
            onFinalText = { text ->
                submitSpeech(text)
            },
            onBargeIn = {
                // 插话立即打断当前任务（保留阶段上下文，不杀进程）
                if (AiConsoleClient.isRunning()) {
                    AiConsoleClient.pauseToAsk()
                    ExternalLogger.log(TAG, "barge-in pauseToAsk", force = true)
                }
            },
            onStop = {
                current = null
                AiConsoleClient.removeLocalReplyListener(replyListener)
                PendingStickyBar.onVoiceLiveState("")
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } catch (_: Throwable) {}
                stopSelf()
            }
        )
        current = session
        AiConsoleClient.addLocalReplyListener(replyListener)
        updateNotice()
        session.start()
        return START_NOT_STICKY
    }

    /** 等待暂停/停止落地后，把识别出的语音文本作为新指令提交（零额外 token）。 */
    private fun submitSpeech(text: String) {
        val clean = text.trim()
        if (clean.isBlank()) return
        ExternalLogger.log(TAG, "submitSpeech len=${clean.length} q=${clean.take(60)}", force = true)
        // 任务运行中用户直接说话 = 语音插话：先挂起旧任务，保留阶段上下文再提交新指令
        if (AiConsoleClient.isRunning()) {
            AiConsoleClient.pauseToAsk()
            ExternalLogger.log(TAG, "voice barge-in pauseToAsk", force = true)
        }
        var tries = 0
        fun attempt() {
            if (current == null) return
            if (!AiConsoleClient.canSubmit()) {
                if (tries++ < 25) {
                    main.postDelayed({ attempt() }, 120L)
                } else {
                    ExternalLogger.log(TAG, "submitSpeech deferred: job still running", force = true)
                    PendingStickyBar.showLiveVoice(this, "上一条仍在执行，稍后重试：「${clean.take(40)}」")
                }
                return
            }
            PendingStickyBar.submitLiveVoice(this, clean)
        }
        attempt()
    }

    override fun onDestroy() {
        current?.stop()
        current = null
        AiConsoleClient.removeLocalReplyListener(replyListener)
        super.onDestroy()
    }
}
