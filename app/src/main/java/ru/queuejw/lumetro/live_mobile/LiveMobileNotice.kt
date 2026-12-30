package ru.queuejw.lumetro.live_mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build

/** a13n-go 风格的常驻控制通知：暂停 / 继续 / 结束，不创建 overlay window。 */
object LiveMobileNotice {
    private const val CHANNEL = "lumetro_live_mobile"
    private const val ID = 4242
    const val ACTION_PAUSE = "lumetro.live.pause"
    const val ACTION_RESUME = "lumetro.live.resume"
    const val ACTION_END = "lumetro.live.end"

    fun ensureChannel(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Live Mobile 控制", NotificationManager.IMPORTANCE_LOW)
        )
        return controlsEnabled(context)
    }

    fun controlsEnabled(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        val channel = manager.getNotificationChannel(CHANNEL) ?: return false
        return manager.areNotificationsEnabled() && channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun show(context: Context, run: String, paused: Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val command = { action: String ->
            PendingIntent.getBroadcast(
                context, 0,
                Intent(context, Controls::class.java).setAction("$action|$run"),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
        val launch = PendingIntent.getActivity(
            context, 0,
            context.packageManager.getLaunchIntentForPackage(context.packageName),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val title = if (paused) "Live Mobile 已暂停" else "Live Mobile 控制中"
        val text = if (paused) "点击继续恢复手机控制" else "正在按顺序执行操作，随时可暂停或结束"
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(launch)
            .setDeleteIntent(command(ACTION_END))
            .addAction(Notification.Action.Builder(null,
                if (paused) "继续" else "暂停",
                command(if (paused) ACTION_RESUME else ACTION_PAUSE)).build())
            .addAction(Notification.Action.Builder(null, "结束", command(ACTION_END)).build())
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        manager.notify(ID, builder.build())
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(ID)
    }

    class Controls : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            val ctrl = LiveMobileController.get(context)
            when {
                action.startsWith("$ACTION_PAUSE|") -> ctrl.pause()
                action.startsWith("$ACTION_RESUME|") -> ctrl.resume()
                action.startsWith("$ACTION_END|") -> ctrl.close()
            }
        }
    }
}
