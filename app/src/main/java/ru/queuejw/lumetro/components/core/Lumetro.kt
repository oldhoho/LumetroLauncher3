package ru.queuejw.lumetro.components.core

import android.app.Activity
import android.app.Application
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import rikka.shizuku.Shizuku
import ru.queuejw.lumetro.components.core.sidebar.AccessibilityRecovery
import ru.queuejw.lumetro.components.freeform.util.CrashLogger
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger
import ru.queuejw.lumetro.utils.MlKitOcr
import me.fleey.ppocrv5.ocr.OcrModelAssets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class Lumetro : Application() {

    companion object {
        private const val TAG = "Lumetro"
        lateinit var instance: Lumetro
            private set

        /**
         * v6.64: 本应用是否有 Activity 处于前台（started）。
         * 用 Activity 生命周期配对计数，替代不可靠的无障碍窗口事件包名判断——
         * 后者在从微信按 HOME 回主页后可能不更新，导致主页键无法复位本地搜索。
         */
        @JvmStatic @Volatile private var startedCount = 0

        @JvmStatic
        fun isAppForeground(): Boolean = startedCount > 0
    }

    /** 生命周期回调：started/stopped 成对，避免 dialog/短暂切焦点误判为后台。 */
    private val activityLifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
            startedCount++
            ExternalLogger.log("AppFg", "started ${activity.javaClass.simpleName} count=$startedCount")
        }
        override fun onActivityStopped(activity: Activity) {
            startedCount = (startedCount - 1).coerceAtLeast(0)
            ExternalLogger.log("AppFg", "stopped ${activity.javaClass.simpleName} count=$startedCount")
        }
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        registerActivityLifecycleCallbacks(activityLifecycleCallbacks)

        // ========== 安装日志捕获（外部存储优先，尽早安装）==========
        try {
            ExternalLogger.install(this)
        } catch (e: Exception) {
            Log.e(TAG, "ExternalLogger install failed", e)
        }
        try {
            CrashLogger.install(this)
        } catch (e: Exception) {
            Log.e(TAG, "CrashLogger install failed", e)
        }
        // =====================================

        // v6.61: 启动无障碍常驻巡检。进程存活期间每 4s 自检一次健康度，
        // 掉线即在 Shizuku 授权后静默重绑，覆盖「后台几秒就丢」场景（无需用户交互）。
        try {
            AccessibilityRecovery.startMonitor(this)
        } catch (e: Exception) {
            Log.e(TAG, "a11y monitor start error", e)
        }

        // v8.11: 后台预热并常驻 PaddleOCR 引擎。此前每轮 detect 用完即销毁、
        // 下一轮重新加载 34MB 模型，实测单次识屏 2~14s；预热后任务首步即命中常驻引擎。
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching {
                OcrModelAssets.prewarm(this@Lumetro)
                MlKitOcr.preload()
            }.onFailure { Log.w(TAG, "OCR prewarm failed", it) }
        }

        try {
            // 检查 Shizuku 是否可用
            if (Shizuku.pingBinder()) {
                checkShizukuPermission()
            } else {
                // 等待 Shizuku 连接
                Shizuku.addBinderReceivedListener {
                    checkShizukuPermission()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Shizuku init error", e)
        }
    }

    private fun checkShizukuPermission() {
        try {
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                Log.d(TAG, "Shizuku permission granted")
                // v6.59: Shizuku 就绪后尝试自愈无障碍权限（静默恢复被 ROM/签名变更清掉的授权）。
                // 延时 1.5s 给无障碍服务绑定留时间，避免误判为掉线。
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    try {
                        AccessibilityRecovery.scheduleIfNeeded(this, "app-shizuku-ready")
                    } catch (e: Exception) {
                        Log.e(TAG, "a11y recovery check error", e)
                    }
                }, 1500)
            } else {
                Log.d(TAG, "Shizuku permission not granted")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Shizuku permission check error", e)
        }
    }
}