package ru.queuejw.lumetro.components.core.sidebar

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import rikka.shizuku.Shizuku
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger
import java.util.concurrent.atomic.AtomicLong

/**
 * v6.59.0-a11yrecover：无障碍权限自检与自愈。
 *
 * 背景：本启动器的真实 UI（工作台/手势条 TYPE_ACCESSIBILITY_OVERLAY）完全依赖
 * SidebarAccessibilityService。权限一旦丢失（换签名被系统当新应用、ROM 省电策略
 * 关闭、服务进程被杀后未重绑），桌面直接消失且无自动恢复。原 isServiceEnabled()
 * 只查 Settings.Secure 里的组件名字符串——服务被杀但字符串还在时返回 true（假阳性），
 * 导致既不引导也不恢复，用户彻底卡死。
 *
 * 本工具类：
 *  1) isReallyEnabled() 同时校验「设置里启用」+「服务实例已连接」，消除假阳性；
 *  2) 借助已有的 Shizuku root shell，静默重写 enabled_accessibility_services /
 *     accessibility_enabled，再 force-stop 让系统重新绑定服务（无需用户手动进设置页）；
 *  3) 节流 + 失败次数退避，避免重启循环。
 *
 * 纯本地逻辑：不调用模型、不传图、不碰 codexd.py 的 system 前缀/缓存红线。
 */
object AccessibilityRecovery {
    private const val TAG = "A11yRecovery"

    // 节流：两次自愈尝试的最小间隔（避免短时间内反复拉起 Activity）
    private const val MIN_INTERVAL_MS = 8_000L
    // v6.61：去掉「3 次永久放弃」硬上限。旧版 MAX_ATTEMPTS=3 且 resetAttempts 无调用点，
    // 一旦用尽 3 次就再也不自愈——这是「后台几秒就丢且再也回不来」的重要原因之一。
    // 改为纯时间退避：连续失败逐步拉长间隔，但永不永久放弃；一旦检测到健康立即清零。
    private const val MAX_BACKOFF_MS = 60_000L
    private const val PREFS = "a11y_recovery"
    private const val K_LAST_AT = "last_attempt_at"
    private const val K_FAIL_STREAK = "fail_streak"
    // v8.47: 无障碍设置页统一引导冷却，杜绝 MainActivity 双定时器 +
    // onActivityResult 递归 checkAllPermissions 造成的「设置页反复弹出」。
    private const val SETTINGS_COOLDOWN_MS = 30_000L
    private const val K_LAST_SETTINGS_AT = "last_settings_at"

    private val lastAttempt = AtomicLong(0L)
    private val settingsOpen = java.util.concurrent.atomic.AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun log(msg: String) {
        Log.d(TAG, msg)
        try { ExternalLogger.log(TAG, msg) } catch (_: Throwable) {}
    }

    /** 组件全名：包名/服务类名（与 Settings.Secure 里存的格式一致）。 */
    fun serviceComponentName(context: Context): String =
        "${context.packageName}/${SidebarAccessibilityService::class.java.name}"

    /**
     * 修复假阳性：设置里启用 且 服务实例真的连上，才算健康。
     * - settings 记录由 isServiceEnabled 提供（保留其原有定义）。
     * - 实例连接以 getInstance() != null 为准（onServiceConnected 里赋值）。
     */
    fun isReallyEnabled(context: Context): Boolean {
        val declared = SidebarAccessibilityService.isServiceEnabled(context)
        val connected = SidebarAccessibilityService.getInstance() != null
        log("isReallyEnabled declared=$declared connected=$connected")
        return declared && connected
    }

    /** 仅判断设置层面是否声明启用（不含实例连接）。 */
    fun isDeclaredEnabled(context: Context): Boolean =
        SidebarAccessibilityService.isServiceEnabled(context)

    /**
     * v8.47: 无障碍系统设置页的唯一入口（互斥 + 30s 冷却 + 已声明启用短路）。
     *
     * 旧版 MainActivity.checkAllPermissions 的 1500ms 定时器、initApp 的 1000ms
     * 定时器、onActivityResult 递归复查三条路径各自 startActivity，从设置页返回
     * 若 vivo 尚未完成绑定就会再次弹出，形成「无障碍界面反复弹出」。
     * 静默恢复刚触发（lastAttempt 5s 内）时也不再弹设置页，给 Shizuku 重绑留时间。
     */
    fun openSettingsIfNeeded(context: Context, tag: String, force: Boolean = false): Boolean {
        val app = context.applicationContext
        if (!force) {
            if (isDeclaredEnabled(app)) {
                log("openSettingsIfNeeded[$tag] declared enabled, skip")
                return false
            }
            if (shizukuGranted() && System.currentTimeMillis() - lastAttempt.get() < 5_000L) {
                log("openSettingsIfNeeded[$tag] silent restore in progress, skip")
                return false
            }
        }
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!force && now - prefs.getLong(K_LAST_SETTINGS_AT, 0L) < SETTINGS_COOLDOWN_MS) {
            log("openSettingsIfNeeded[$tag] cooldown dt=${now - prefs.getLong(K_LAST_SETTINGS_AT, 0L)}ms")
            return false
        }
        if (!settingsOpen.compareAndSet(false, true)) {
            log("openSettingsIfNeeded[$tag] already launching")
            return false
        }
        prefs.edit().putLong(K_LAST_SETTINGS_AT, now).apply()
        val launch = {
            try {
                app.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                log("openSettingsIfNeeded[$tag] launched settings")
            } catch (t: Throwable) {
                log("openSettingsIfNeeded[$tag] failed ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                settingsOpen.set(false)
            }
        }
        if (force) launch() else mainHandler.postDelayed(launch, 150)
        return true
    }

    private fun shizukuGranted(): Boolean = try {
        Shizuku.pingBinder() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (e: Throwable) {
        false
    }

    /**
     * 在 IO 线程执行一次 shell 命令（复用 PhoneControl 的反射 newProcess 手法，
     * 因为启动器依赖的 Shizuku API 13.1.5 把 newProcess 标成 private）。
     * 返回 exit code，异常返回 -1。
     */
    private fun execShell(cmd: String): Int = try {
        val m = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java, Array<String>::class.java, String::class.java
        )
        m.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val proc = m.invoke(null, arrayOf("/system/bin/sh", "-c", cmd), null, null) as Process
        runCatching { proc.outputStream?.close() }
        val out = proc.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        val err = proc.errorStream.use { it.readBytes().toString(Charsets.UTF_8) }
        val code = proc.waitFor()
        log("execShell exit=$code out=${out.trim().take(200)} err=${err.trim().take(200)}")
        code
    } catch (t: Throwable) {
        log("execShell error ${t.javaClass.simpleName}: ${t.message}")
        -1
    }

    /**
     * 静默恢复无障碍权限并让系统重绑服务。必须在 IO 线程调用。
     * 返回 true 表示命令执行成功（exit 0）；实际重绑是否完成由后续巡检观察。
     *
     * v6.61 关键修复：删除 v6.59 的 `am force-stop <pkg>`。那是致命错误——
     * 被 force-stop 的 App 进入 STOPPED 状态，系统 non 再 bind 其无障碍服务，
     * 静态广播也全部失效；本 App 是默认桌面(HOME)，进程被杀后用户连图标都点不到，
     * 于是「越自愈越丢」。改为写 settings 后拉起透明 Activity 把进程带回前台，
     * 由 AccessibilityManagerService 依据 settings 声明重新 bind 服务。
     */
    private fun restoreNow(context: Context): Boolean {
        val app = context.applicationContext
        val comp = serviceComponentName(app)
        // 保留已启用的其它服务，仅确保本服务在内；避免清掉用户开的 TalkBack 等
        val current = try {
            Settings.Secure.getString(
                app.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: ""
        } catch (e: Throwable) { "" }
        val kept = current.split(':').filter { it.isNotBlank() && it != comp }
        val newList = (kept + comp).joinToString(":")
        // 写回启用列表 + 打开总开关（不再 force-stop）
        val cmd = "settings put secure enabled_accessibility_services '$newList'; " +
                  "settings put secure accessibility_enabled 1"
        log("restoreNow comp=$comp list=$newList (was=$current)")
        val code = execShell(cmd)
        if (code != 0) {
            log("restoreNow FAILED write settings exit=$code")
            return false
        }
        // 回读校验：确认 settings 真正写入（vivo 深度 ROM 可能拦截 secure 写入）
        val verify = execShellCapture(
            "settings get secure enabled_accessibility_services"
        )
        val okWritten = verify?.contains(comp) == true
        log("restoreNow verify written=$okWritten readback=${verify?.take(200)}")

        // 拉起透明 Activity 把进程带回前台，触发系统按 settings 重新 bind 无障碍服务。
        // 前台 Activity 启动不受 Android 8+ 后台限制；瞬间 finish，用户无感。
        Thread.sleep(200)
        val rebind = "am start -n ${app.packageName}/" +
                     "ru.queuejw.lumetro.components.core.receivers.A11yRebindActivity"
        val rcode = execShell(rebind)
        log("restoreNow rebind Activity am start exit=$rcode (NO force-stop)")
        return true
    }

    /** 执行 shell 并捕获 stdout（用于回读校验），异常返回 null。 */
    private fun execShellCapture(cmd: String): String? = try {
        val m = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java, Array<String>::class.java, String::class.java
        )
        m.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val proc = m.invoke(null, arrayOf("/system/bin/sh", "-c", cmd), null, null) as Process
        runCatching { proc.outputStream?.close() }
        val out = proc.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        proc.waitFor()
        out.trim()
    } catch (t: Throwable) {
        log("execShellCapture error ${t.javaClass.simpleName}: ${t.message}")
        null
    }

    /**
     * 按需自愈入口（异步，自动节流 + 时间退避，永不永久放弃）。
     * @param tag 触发来源，便于日志定位（app-start / resume / boot / monitor）
     * @param force 忽略节流（仅调试用，常规调用传 false）
     */
    fun scheduleIfNeeded(context: Context, tag: String, force: Boolean = false) {
        // v8.35: 无障碍已在系统设置里开启时，绝不做自动恢复跳转。
        // 旧判据 isReallyEnabled 要求「声明 + 服务实例已连接」，声明已开但实例暂未
        // 连上的瞬时窗口会触发 restoreNow 的 `am start A11yRebindActivity`，
        // 表现为「无障碍明明已开启，在 home 页返回还是跳转」。
        // 只有设置层确实未声明启用才允许静默恢复；已声明开启即完全不干预。
        if (isDeclaredEnabled(context)) {
            resetAttempts(context)
            return
        }
        // 已经健康：无需动作，并清零失败退避（下次真掉线可立即恢复）
        if (isReallyEnabled(context)) {
            resetAttempts(context)
            return
        }
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val last = maxOf(lastAttempt.get(), prefs.getLong(K_LAST_AT, 0L))
        val streak = prefs.getInt(K_FAIL_STREAK, 0)
        // 退避间隔：MIN_INTERVAL_MS * 2^streak，封顶 MAX_BACKOFF_MS。永不永久放弃。
        val backoff = minOf(MIN_INTERVAL_MS shl minOf(streak, 4), MAX_BACKOFF_MS)
        if (!force && now - last < backoff) {
            log("scheduleIfNeeded[$tag] throttled: dt=${now - last}ms < backoff=$backoff streak=$streak")
            return
        }
        if (!shizukuGranted()) {
            log("scheduleIfNeeded[$tag] Shizuku not granted, cannot silent-restore")
            return
        }
        lastAttempt.set(now)
        prefs.edit().putLong(K_LAST_AT, now).apply()
        log("scheduleIfNeeded[$tag] restoring via Shizuku (streak=$streak)")
        Thread {
            val ok = restoreNow(app)
            // 拉活后给系统 1.2s 完成 bind，再回读健康状态决定清零还是累加退避
            Thread.sleep(1200)
            val healthy = isReallyEnabled(app)
            val newStreak = if (ok && healthy) 0 else streak + 1
            prefs.edit().putInt(K_FAIL_STREAK, newStreak).apply()
            log("scheduleIfNeeded[$tag] restore=$ok healthy=$healthy newStreak=$newStreak")
        }.start()
    }

    /**
     * 重置失败退避（检测到无障碍健康时调用，保证下次真掉线能立即自愈）。
     */
    fun resetAttempts(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putInt(K_FAIL_STREAK, 0).putLong(K_LAST_AT, 0L).apply()
        lastAttempt.set(0L)
    }

    // ===== 常驻后台巡检（v6.61）=====

    @Volatile
    private var monitorStarted = false
    private const val MONITOR_INTERVAL_MS = 4_000L

    /**
     * 在 Application 进程存活期间常驻巡检无障碍健康度。
     * 覆盖「后台几秒就丢」场景：进程活着但服务实例掉线/settings 被 ROM 关掉时，
     * 无需用户交互即可自动恢复。进程被彻底杀死时靠前台服务保活 + 开机/解锁广播兜底。
     */
    fun startMonitor(context: Context) {
        if (monitorStarted) return
        monitorStarted = true
        val app = context.applicationContext
        mainHandler.post(object : Runnable {
            override fun run() {
                try {
                    // v8.35: 巡检同样只看设置层声明；已开启就不触发 restoreNow 跳转
                    if (!isDeclaredEnabled(app)) {
                        log("monitor a11y declared off, triggering self-heal")
                        scheduleIfNeeded(app, "monitor")
                    } else {
                        // 健康：清零退避，保证下次掉线立即恢复
                        resetAttempts(app)
                    }
                } catch (t: Throwable) {
                    log("monitor error ${t.javaClass.simpleName}: ${t.message}")
                }
                mainHandler.postDelayed(this, MONITOR_INTERVAL_MS)
            }
        })
        log("startMonitor started, interval=$MONITOR_INTERVAL_MS ms")
    }
}
