package ru.queuejw.lumetro.components.core.ai

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger

/**
 * v8.68: 自动朗读开关 + 驾驶模式状态中枢。
 *
 * 纯本地 SharedPreferences 与内存状态，零 token、不碰缓存红线。
 * 自动朗读开关默认 OFF；开启驾驶模式时强制 ON 并记住进入前偏好，退出时恢复。
 */
object DriveModeController {
    private const val TAG = "DriveMode"
    private const val PREFS_NAME = "lumetro_voice_prefs"
    private const val KEY_AUTO_READ = "auto_read_enabled"
    private val main = Handler(Looper.getMainLooper())

    interface Listener {
        fun onAutoReadChanged(enabled: Boolean) {}
        fun onDriveModeChanged(enabled: Boolean) {}
    }

    @Volatile private var driveMode = false
    private var preAutoRead = false
    private var prefs: SharedPreferences? = null
    private var listener: Listener? = null

    fun setListener(l: Listener?) {
        listener = l
    }

    private fun prefs(ctx: Context): SharedPreferences {
        val cur = prefs
        if (cur != null) return cur
        val p = ctx.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = p
        return p
    }

    @JvmStatic
    fun isDriveMode(): Boolean = driveMode

    /** 驾驶模式期间强制返回 true，但持久化值保持用户原偏好。 */
    @JvmStatic
    fun isAutoRead(ctx: Context): Boolean = driveMode || prefs(ctx).getBoolean(KEY_AUTO_READ, false)

    @JvmStatic
    fun setAutoRead(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_AUTO_READ, enabled).apply()
        ExternalLogger.log(TAG, "autoRead=$enabled drive=$driveMode", force = true)
        main.post { listener?.onAutoReadChanged(isAutoRead(ctx)) }
    }

    @JvmStatic
    fun toggleDriveMode(ctx: Context) {
        if (driveMode) exitDriveMode(ctx) else enterDriveMode(ctx)
    }

    private fun enterDriveMode(ctx: Context) {
        preAutoRead = prefs(ctx).getBoolean(KEY_AUTO_READ, false)
        driveMode = true
        vibrate(ctx, 30L)
        ExternalLogger.log(TAG, "ENTER driveMode preAutoRead=$preAutoRead", force = true)
        main.post {
            listener?.onAutoReadChanged(true)
            listener?.onDriveModeChanged(true)
        }
    }

    @JvmStatic
    fun exitDriveMode(ctx: Context) {
        if (!driveMode) return
        driveMode = false
        prefs(ctx).edit().putBoolean(KEY_AUTO_READ, preAutoRead).apply()
        vibrate(ctx, 20L)
        ExternalLogger.log(TAG, "EXIT driveMode restoreAutoRead=$preAutoRead", force = true)
        main.post {
            listener?.onAutoReadChanged(preAutoRead)
            listener?.onDriveModeChanged(false)
        }
    }

    @JvmStatic
    fun vibrate(ctx: Context, durationMs: Long = 25L) {
        try {
            val v = ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(durationMs)
            }
        } catch (_: Throwable) {}
    }
}
