package com.tk.quicksearch

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * v7.42: 移植 DailyHot WorkScheduler + DailySnapshotWorker（每日 21:00 Asia/Shanghai 快照）。
 * 用现有 SCHEDULE_EXACT_ALARM + AlarmManager 替代 WorkManager，零新依赖、零模型 token。
 */
object QuickSearchDailyHotScheduler {

    private const val ACTION = "com.tk.quicksearch.DAILYHOT_SNAPSHOT"
    private const val REQ_CODE = 942_700
    private val ZONE = ZoneId.of("Asia/Shanghai")

    @JvmStatic
    fun nextTriggerMillis(hour: Int = 21, minute: Int = 0): Long {
        val zone = ZONE
        val now = LocalDateTime.now(zone)
        var next = now.withHour(hour).withMinute(minute).withSecond(0).withNano(0)
        if (!next.isAfter(now)) next = next.plusDays(1)
        return next.atZone(zone).toInstant().toEpochMilli()
    }

    @JvmStatic
    fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, QuickSearchDailyHotSnapshotReceiver::class.java).setAction(ACTION)
        return PendingIntent.getBroadcast(
            context, REQ_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    @JvmStatic
    fun ensureScheduled(context: Context) {
        if (!QuickSearchDailyHot.dailySnapshotEnabled(context)) return
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val trigger = nextTriggerMillis()
        val pi = pendingIntent(context)
        try {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pi)
        } catch (t: Throwable) {
            try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pi) }
            catch (ignored: Throwable) {}
        }
    }

    @JvmStatic
    fun cancel(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        try { am.cancel(pendingIntent(context)) } catch (ignored: Throwable) {}
    }
}

class QuickSearchDailyHotSnapshotReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            QuickSearchDailyHotScheduler.ensureScheduled(context)
            return
        }
        if (action != "com.tk.quicksearch.DAILYHOT_SNAPSHOT") return
        val pending = goAsync()
        Thread({
            try {
                if (QuickSearchDailyHot.dailySnapshotEnabled(context)) {
                    QuickSearchDailyHot.fetch(context, true)
                }
            } catch (ignored: Throwable) {
            } finally {
                try { QuickSearchDailyHotScheduler.ensureScheduled(context) } catch (ignored: Throwable) {}
                try { pending.finish() } catch (ignored: Throwable) {}
            }
        }, "dailyhot-snapshot").start()
    }
}
