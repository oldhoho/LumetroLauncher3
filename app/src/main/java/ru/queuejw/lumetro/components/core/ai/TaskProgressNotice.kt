package ru.queuejw.lumetro.components.core.ai

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import ru.queuejw.lumetro.ai.AiConsoleClient
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger
import ru.queuejw.lumetro.web.WebConsoleActivity

/**
 * v7.76: 借用 a13n-go 的持续通知（ongoing notification）机制，作为任务进度与
 * 「等你补充」的独立可靠通道。
 *
 * a13n-go 的 spec/live-mobile.md 明确写着 "Go creates no overlay windows"：
 * 它的任务进度显示并不靠系统悬浮窗，而是靠 MobileNotifications.controlNotice()
 * 的 setOngoing(true) + setOnlyAlertOnce(true) + BigTextStyle + Live replies
 * 更新同一条通知，并在 Android 16 上请求 promoted ongoing。
 *
 * 本通道与 TYPE_ACCESSIBILITY_OVERLAY 的底部任务图层互补：即使无障碍浮层被
 * ROM/Activity 跳转吞掉，用户仍能在通知栏看到「第 N 步 · 当前动作」或
 * 「❓ 等你补充 · 任务已暂停」，点一下直达对话窗继续，不必重发原指令。
 * 纯本地、零 token、不触碰任何缓存/提示词字节。
 */
object TaskProgressNotice {
    const val TAG = "TaskNotice"
    private const val CHANNEL = "lumetro_task_progress"
    private const val NOTE_ID = 4491

    const val ACTION_REPLY = "lumetro.task.notice.reply"
    const val ACTION_STOP = "lumetro.task.notice.stop"
    const val ACTION_VOICE = "lumetro.task.notice.voice"
    const val ACTION_SELFTEST = "lumetro.task.notice.selftest"

    private fun ensureChannel(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val nm = ctx.getSystemService(NotificationManager::class.java) ?: return false
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "任务进度与等待补充", NotificationManager.IMPORTANCE_LOW)
                        .apply { description = "手机控制任务进度、等待用户补充时持续显示" }
                )
            } catch (e: Exception) {
                ExternalLogger.log(TAG, "channel FAILED: ${e.message}", force = true)
                return false
            }
        }
        val ok = try {
            NotificationManagerCompat.from(ctx).areNotificationsEnabled()
        } catch (_: Throwable) {
            false
        }
        // v7.78: 此前通知权限未授予时静默 return，连一条诊断都不留；
        // 强制落盘让反馈包能区分「挂起未触发」与「系统通知被拒」。
        if (!ok) ExternalLogger.log(TAG, "notifications disabled channel=$CHANNEL", force = true)
        return ok
    }

    private fun openConsole(ctx: Context): PendingIntent {
        val i = Intent(ctx, WebConsoleActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(ctx, NOTE_ID, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun action(ctx: Context, act: String): PendingIntent =
        PendingIntent.getBroadcast(ctx, act.hashCode(), Intent(ctx, TaskNoticeActionReceiver::class.java).setAction(act),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun base(ctx: Context, title: String, text: String, detail: String, pending: Boolean): NotificationCompat.Builder {
        val b = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setContentIntent(openConsole(ctx))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(if (pending) NotificationCompat.PRIORITY_DEFAULT else NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(if (pending) NotificationCompat.VISIBILITY_PUBLIC else NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(android.R.drawable.ic_menu_send, "回复/继续", action(ctx, ACTION_REPLY))
            .addAction(android.R.drawable.ic_btn_speak_now, "🎤 语音对话", action(ctx, ACTION_VOICE))
            .addAction(android.R.drawable.ic_menu_info_details, "🔍 语音自检", action(ctx, ACTION_SELFTEST))
            .addAction(android.R.drawable.ic_delete, "停止", action(ctx, ACTION_STOP))
        return b
    }

    fun showProgress(ctx: Context, step: String, detail: String) {
        if (!ensureChannel(ctx)) return
        val title = "⚙ 任务进行中 · $step"
        val text = detail.take(120).ifBlank { "正在执行手机控制任务" }
        val big = buildString {
            append("当前步骤：").append(step).append('\n')
            if (detail.isNotBlank()) append(detail.take(400))
        }
        try {
            NotificationManagerCompat.from(ctx).notify(NOTE_ID, base(ctx, title, text, big, pending = false).build())
            ExternalLogger.log(TAG, "progress step=$step detailLen=${detail.length}")
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "progress FAILED: ${e.message}", force = true)
        }
    }

    fun showPending(ctx: Context, question: String, prefix: String = "", mode: String = "slot") {
        if (!ensureChannel(ctx)) return
        val q = question.take(300).ifBlank { "请告诉我要搜什么具体内容，或回复「随便」由我选。" }
        val followup = mode == "followup"
        val title = if (followup) "✅ 任务已完成 · 还需要做什么？" else "❓ 等你补充 · 任务已暂停"
        val big = buildString {
            if (prefix.isNotBlank()) append(prefix.take(200)).append('\n')
            if (followup) {
                append("会话保持中，直接回复下一步指令；回复「不需要/结束/退下」或点「结束」关闭。\n").append(q)
            } else {
                append("已执行的部分已保留，直接回复关键词即可继续（无需重发原指令）：\n").append(q)
            }
        }
        try {
            NotificationManagerCompat.from(ctx).notify(
                NOTE_ID,
                base(ctx, title, q, big, pending = true).build()
            )
            ExternalLogger.log(TAG, "pending shown mode=$mode q=${q.take(60)}", force = true)
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "pending FAILED: ${e.message}", force = true)
        }
    }

    fun cancel(ctx: Context) {
        try {
            NotificationManagerCompat.from(ctx).cancel(NOTE_ID)
            ExternalLogger.log(TAG, "cancel")
        } catch (_: Throwable) {}
    }
}

/** 通知栏「回复/继续」「停止」动作；纯本地状态操作，零 token。 */
class TaskNoticeActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            TaskProgressNotice.ACTION_REPLY -> {
                // v7.79: 与内联问答条一致——不跳转 AI 窗、不打断进程，
                // 直接重挂底部问答条供用户在原地回复。
                try { TaskProgressNotice.cancel(context) } catch (_: Throwable) {}
                try {
                    if (AiConsoleClient.isPending()) {
                        PendingStickyBar.show(context, AiConsoleClient.pendingQuestion(), AiConsoleClient.pendingMode())
                    } else {
                        AiConsoleClient.restorePending()
                    }
                } catch (e: Exception) {
                    ExternalLogger.log(TaskProgressNotice.TAG, "reply inline FAILED: ${e.message}", force = true)
                }
            }
            TaskProgressNotice.ACTION_VOICE -> {
                // v8.62: 常驻通知一键开启/结束连续语音对话（原项目 Mobile 页入口等价）
                try { PendingStickyBar.toggleVoiceLive(context.applicationContext) } catch (e: Exception) {
                    ExternalLogger.log(TaskProgressNotice.TAG, "voice action FAILED: ${e.message}", force = true)
                }
            }
            TaskProgressNotice.ACTION_SELFTEST -> {
                // v8.63: 通知栏一键语音自检（引擎枚举 + 离线/在线真实试识别）
                try { VoiceSelfTest.run(context.applicationContext) } catch (e: Exception) {
                    ExternalLogger.log(TaskProgressNotice.TAG, "selftest action FAILED: ${e.message}", force = true)
                }
            }
            TaskProgressNotice.ACTION_STOP -> {
                try { AiConsoleClient.latchEmergencyStop() } catch (_: Throwable) {}
                try { ru.queuejw.lumetro.web.WebConsoleActivity.emergencyStop() } catch (_: Throwable) {}
                try { TaskProgressNotice.cancel(context) } catch (_: Throwable) {}
                ExternalLogger.log(TaskProgressNotice.TAG, "stop action", force = true)
            }
        }
    }
}
