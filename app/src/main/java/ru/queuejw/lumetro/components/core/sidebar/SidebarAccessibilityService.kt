package ru.queuejw.lumetro.components.core.sidebar

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import ru.queuejw.lumetro.components.core.ai.AiStatusManager
import ru.queuejw.lumetro.components.core.ai.AiStatusOverlay
import ru.queuejw.lumetro.components.core.ai.AiLogOverlay
import ru.queuejw.lumetro.components.core.receivers.AppReceiver
import ru.queuejw.lumetro.ai.AiConsoleClient
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger
import ru.queuejw.lumetro.components.freeform.WorkbenchManager
import ru.queuejw.lumetro.components.freeform.WorkbenchSettings
import ru.queuejw.lumetro.components.freeform.gesture.LeftGestureStripManager
import ru.queuejw.lumetro.components.freeze.ShizukuHelper
import ru.queuejw.lumetro.components.inspire.ScreenContentController
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.plus
import ru.queuejw.lumetro.gesture.GestureManager
import ru.queuejw.lumetro.inspire.ManagedBitmap
import ru.queuejw.lumetro.inspire.InspireFloating

class SidebarAccessibilityService : AccessibilityService(), CoroutineScope {

    private val serviceJob = SupervisorJob()
    override val coroutineContext: CoroutineContext = Dispatchers.Main + serviceJob

    val gestureManager: GestureManager? = null

    suspend fun takeManagedScreenshot(): ManagedBitmap? =
        takeScreenshot()?.let(ManagedBitmap::from)

    companion object {
        private const val TAG = "SidebarA11yService"
        var sidebarManager: SidebarManager? = null
            private set
        var workbenchManager: WorkbenchManager? = null
            private set
        var gestureStripManager: LeftGestureStripManager? = null
            private set
        private var instance: SidebarAccessibilityService? = null

        // v8.09 A2: 事件驱动 UI 变更版本。只有真实界面事件才推进 rev，
        // PhoneControl.executeOcr 据此判断缓存是否仍有效（rev 不变即复用 OCR 正文），
        // 彻底取代"固定盲等 + 无条件全屏重识别"。纯本地、零 token、不碰任何前缀。
        @Volatile private var uiChangeRev = 0L
        @Volatile private var uiChangeAt = 0L
        @Volatile private var lastWakeLogAt = 0L

        @JvmStatic fun active(): SidebarAccessibilityService? = instance
        @JvmStatic fun uiChangeRev(): Long = uiChangeRev
        @JvmStatic fun uiChangeAt(): Long = uiChangeAt

        @JvmStatic fun noteUiChange(event: AccessibilityEvent?) {
            if (event == null) return
            // v8.11: vivo/Android 16 会把状态栏、输入法、系统插件、自身浮层的
            // WINDOW_STATE_CHANGED 频繁当成 rev 推进（实测每 1~3s 一次），
            // 使 rev==lastOcrRev 的 OCR 缓存几乎永不命中。只认真实应用窗口的
            // 状态变化与前台包内的控件事件，不改发给模型的任何字节。
            val pkg = event.packageName?.toString() ?: ""
            val selfPkg = instance?.applicationContext?.packageName ?: ""
            if (pkg.isEmpty() || pkg == selfPkg) return
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                if (pkg.contains("systemui", ignoreCase = true) ||
                    pkg.contains("inputmethod", ignoreCase = true) ||
                    pkg.contains("wetype", ignoreCase = true) ||
                    pkg.contains("upslide", ignoreCase = true)) return
                val winType = runCatching {
                    instance?.windows?.firstOrNull { it.id == event.windowId }?.type ?: -1
                }.getOrDefault(-1)
                if (winType >= 0 && winType != AccessibilityWindowInfo.TYPE_APPLICATION) return
            } else if (pkg != (instance?.currentForegroundPackage() ?: "")) {
                return
            }
            val rev = ++uiChangeRev
            uiChangeAt = System.currentTimeMillis()
            val now = uiChangeAt
            if (now - lastWakeLogAt >= 1000L || rev % 10L == 0L) {
                lastWakeLogAt = now
                runCatching {
                    ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                        "A11yWake",
                        "rev=$rev type=${event.eventType} pkg=${event.packageName} at=$now",
                        force = true)
                }
            }
        }

        @JvmStatic fun getInstance(): SidebarAccessibilityService? = instance

        fun startScreenContent(): Boolean {
            val service = instance ?: return false
            service.startScreenContentSelection()
            return true
        }

        fun isServiceEnabled(context: Context): Boolean {
            val serviceName = "${context.packageName}/${SidebarAccessibilityService::class.java.name}"
            return try {
                val enabled = android.provider.Settings.Secure.getInt(
                    context.contentResolver,
                    android.provider.Settings.Secure.ACCESSIBILITY_ENABLED,
                    0
                )
                if (enabled == 1) {
                    val enabledServices = android.provider.Settings.Secure.getString(
                        context.contentResolver,
                        android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                    )
                    enabledServices?.contains(serviceName) == true
                } else false
            } catch (e: Exception) { false }
        }

        fun toggleWorkbench() {
            try {
                workbenchManager?.toggle()
            } catch (e: Exception) {
                Log.e(TAG, "toggleWorkbench error", e)
            }
        }

        fun isWorkbenchShowing(): Boolean {
            return try {
                workbenchManager?.isShowing() ?: false
            } catch (e: Exception) {
                false
            }
        }

        fun openRecentTasks() {
            try {
                instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            } catch (e: Exception) {
                Log.e(TAG, "openRecentTasks error", e)
            }
        }

        fun updateForegroundApp(packageName: String) {
            try {
                workbenchManager?.updateForegroundApp(packageName)
            } catch (e: Exception) {
                Log.e(TAG, "updateForegroundApp error", e)
            }
        }

        fun showWorkbench() {
            try {
                workbenchManager?.show()
            } catch (e: Exception) {
                Log.e(TAG, "showWorkbench error", e)
            }
        }

        fun refreshGestureStrip() {
            try {
                gestureStripManager?.show()
            } catch (e: Exception) {
                Log.e(TAG, "refreshGestureStrip error", e)
            }
        }

        /** v6.58: 手动编程——显示滚动录制球并开始录制（供前端 CXNative 调用）。 */
        @JvmStatic
        fun startGestureRecord(title: String) {
            try { ru.queuejw.lumetro.web.GestureRecorder.startFromUi(title) }
            catch (e: Exception) { Log.e(TAG, "startGestureRecord error", e) }
        }

        /** v6.58: 前端再次点击——结束录制或开始。 */
        @JvmStatic
        fun toggleGestureRecord() {
            try { ru.queuejw.lumetro.web.GestureRecorder.toggleFromUi() }
            catch (e: Exception) { Log.e(TAG, "toggleGestureRecord error", e) }
        }

        @JvmStatic
        fun isGestureRecording(): Boolean =
            try { ru.queuejw.lumetro.web.GestureRecorder.isRecording() } catch (e: Exception) { false }

        /** v6.58: 注册录制结束回调（前端刷新快捷栏/提示）。 */
        @JvmStatic
        fun setGestureRecordCallback(cb: ru.queuejw.lumetro.web.GestureRecorder.FinishCallback?) {
            try { ru.queuejw.lumetro.web.GestureRecorder.finishCallback = cb }
            catch (e: Exception) { Log.e(TAG, "setGestureRecordCallback error", e) }
        }
    }

    private var receiver: BroadcastReceiver? = null
    private var appReceiver: AppReceiver? = null
    private var aiStatusOverlay: AiStatusOverlay? = null
    private val aiStatusListener: (String, String?) -> Unit = { state, text ->
        aiStatusOverlay?.update(state, text)
    }
    // v158: AI 过程日志悬浮层（独立窗口）。服务与 AiConsoleClient 同为默认进程，
    // 直接注册 addListener 读快照，不再经广播。
    private var aiLogOverlay: AiLogOverlay? = null
    private val aiLogListener: () -> Unit = {
        try {
            val snap = AiConsoleClient.logSnapshot().split("\u0001", limit = 5)
            val running = snap.getOrElse(0) { "false" }.toBoolean()
            val status = snap.getOrElse(1) { "" }
            val step = snap.getOrElse(2) { "" }
            val body = snap.getOrElse(3) { "" }
            val pending = snap.getOrElse(4) { "" }
            ExternalLogger.log("AiLogLayer", "listener fired running=$running status=$status pending=${pending.take(40)}", force = true)
            aiLogOverlay?.onState(running, status, step, body, "", pending, AiConsoleClient.webStepCount())
        } catch (e: Exception) {
            ExternalLogger.log("AiLogLayer", "listener error: ${e.message}")
        }
    }
    private var lastPackage = ""
    private var isFullscreen = false
    private var fullscreenCheckHandler = Handler(Looper.getMainLooper())
    private var fullscreenCheckRunnable: Runnable? = null
    private var fullscreenCheckPending = false

    // v7.53: 顶部浮层 Toast（无障碍浮层 z-order 最高，不被 AI 窗/工作台/键盘遮挡）
    private var topToastView: android.view.View? = null
    private var topToastRunnable: Runnable? = null
    private val topToastHandler = Handler(Looper.getMainLooper())

    // ===== v7.06: AI 浮层层级让出——窗口列表快照差集 =====
    // 不依赖 AccessibilityEvent 的 packageName/windowId 归属（AI 窗内触发的
    // 弹窗/粘贴栏、不发包名变化事件的浮窗都会漏判），直接对无障碍窗口列表
    // 做差集：只要出现呼出之后才注册的非本包新窗口，就立刻收起 AI 窗。
    private val floatYieldSnapshot = mutableSetOf<Int>()
    private var floatYieldSnapshotAt = 0L
    private val floatYieldHandler = Handler(Looper.getMainLooper())
    private var floatYieldScanRunnable: Runnable? = null
    private val FLOAT_YIELD_POLL_MS = 250L
    private val FLOAT_YIELD_POLL_SPAN_MS = 2500L
    // v7.10: 浮层自身窗口的子窗口（长按菜单/文本选择/粘贴栏）。
    // 这类窗口必须留在 AI 浮层之上，否则一并收起浮层会让菜单随父窗口消失。
    private val floatAttachedMenuIds = mutableSetOf<Int>()
    private var floatAttachedMenuActiveUntil = 0L

    fun isFloatAttachedMenuActive(): Boolean =
        floatAttachedMenuIds.isNotEmpty() && System.currentTimeMillis() < floatAttachedMenuActiveUntil
    private var screenContentController: ScreenContentController? = null
    private val screenshotExecutor: ExecutorService =
        ThreadPoolExecutor(1, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(10))

    /**
     * v7.53: 顶部居中系统级提示条（TYPE_ACCESSIBILITY_OVERLAY，层级高于 AI 窗/工作台/键盘），
     * 替代会被遮挡的系统 Toast；单例复用，重复调用只替换文本并顺延消失时间。
     */
    fun showTopToastOverlay(text: String, durationMs: Long): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            topToastHandler.post { showTopToastOverlay(text, durationMs) }
            return true
        }
        return try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager
                ?: return false
            val dm = resources.displayMetrics
            val d = dm.density
            topToastRunnable?.let { topToastHandler.removeCallbacks(it) }
            topToastView?.let { runCatching { wm.removeView(it) } }
            topToastView = null
            topToastRunnable = null

            val tv = android.widget.TextView(this).apply {
                this.text = text
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 13f
                gravity = android.view.Gravity.CENTER
                maxLines = 2
                setPadding((16 * d).toInt(), (9 * d).toInt(), (16 * d).toInt(), (9 * d).toInt())
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(0xEE26262A.toInt())
                    cornerRadius = 12f * d
                    setStroke((1 * d).toInt().coerceAtLeast(1), 0x44FFFFFF)
                }
            }
            var statusH = 0
            try {
                val id = resources.getIdentifier("status_bar_height", "dimen", "android")
                if (id > 0) statusH = resources.getDimensionPixelSize(id)
            } catch (_: Throwable) {}
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1)
                android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            else
                @Suppress("DEPRECATION") android.view.WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
            val lp = android.view.WindowManager.LayoutParams(
                android.view.WindowManager.LayoutParams.WRAP_CONTENT,
                android.view.WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                android.view.WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                        android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                android.graphics.PixelFormat.TRANSLUCENT
            ).apply {
                gravity = android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
                y = statusH + (10 * d).toInt()
            }
            wm.addView(tv, lp)
            topToastView = tv
            val r = Runnable {
                try {
                    if (topToastView === tv) {
                        topToastView = null
                        topToastRunnable = null
                        runCatching { wm.removeView(tv) }
                    }
                } catch (_: Throwable) {}
            }
            topToastRunnable = r
            topToastHandler.postDelayed(r, durationMs.coerceIn(1200L, 5000L))
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        try {
            ru.queuejw.lumetro.live_mobile.LiveMobileController.get(this).attachHost(this)
            ru.queuejw.lumetro.live_mobile.LiveMobileBridge.start(this)
        } catch (_: Throwable) {}

        try {
            serviceInfo?.let { info ->
                info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                        AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
                info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
                info.flags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                        AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE or
                        AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                        AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
                // v8.08: a13n-go 原项目 mobile_accessibility.xml 声明 canPerformGestures=true；
                // 移植时漏了这一项，导致 dispatchGesture 下发后系统静默丢弃、回调永不触发。
                info.notificationTimeout = 100
                serviceInfo = info
                try {
                    ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                        "LiveMobile",
                        "a11y connected canPerformGestures=${ru.queuejw.lumetro.live_mobile.gesturesEnabled(serviceInfo)}",
                        force = true)
                } catch (_: Throwable) {}
            }
            Log.d(TAG, "Accessibility service connected")

            try {
                // ========== 初始化 Shizuku ==========
                try {
                    ShizukuHelper.getInstance().init(applicationContext)
                    Log.d(TAG, "Shizuku initialized")
                } catch (e: Exception) {
                    Log.e(TAG, "Shizuku init failed", e)
                }

                // ========== 初始化 WorkbenchManager ==========
                workbenchManager = WorkbenchManager.init(this, this)
                workbenchManager?.show()
                Log.d(TAG, "Workbench initialized via WorkbenchManager")

                // ========== 从持久化设置恢复手势条配置 ==========
                val settings = WorkbenchSettings(this)
                val density = resources.displayMetrics.density
                
                gestureStripManager = LeftGestureStripManager.getInstance(this, this).apply {
                    stripWidth = (settings.gestureStripWidth * density).toInt()
                    stripHeight = if (settings.gestureStripHeight > 0) (settings.gestureStripHeight * density).toInt() else 0
                    stripOffset = (settings.gestureStripOffset * density).toInt()
                    stripAlpha = settings.gestureStripAlpha
                    
                    Log.d(TAG, "Restored gesture strip settings: width=${settings.gestureStripWidth}, height=${settings.gestureStripHeight}, offset=${settings.gestureStripOffset}, alpha=${settings.gestureStripAlpha}")
                    
                    onSwipeRight = {
                        try {
                            performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                            Log.d(TAG, "Left gesture: swipe right -> back")
                        } catch (e: Exception) {
                            Log.e(TAG, "Swipe right failed", e)
                            try {
                                SidebarAccessibilityService.getInstance()?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                            } catch (e2: Exception) {
                                Log.e(TAG, "Back fallback failed", e2)
                            }
                        }
                    }
                    
                    show()
                }
                Log.d(TAG, "Left gesture strip initialized with restored settings")

                // ========== 初始化右侧手势条和磁贴面板（检查开关） ==========
                if (settings.tilesPanelEnabled) {
                    sidebarManager = SidebarManager(this).apply {
                        createGestureStrip()
                        configureTouchPassthrough()
                    }
                    Log.d(TAG, "Sidebar initialized (enabled)")
                } else {
                    Log.d(TAG, "Sidebar disabled by user setting")
                    sidebarManager = SidebarManager(this)
                }

            } catch (e: Exception) {
                Log.e(TAG, "Failed to init", e)
            }

            aiStatusOverlay?.release()
            aiStatusOverlay = AiStatusOverlay(this)
            // v158: 初始化 AI 日志悬浮层并直接注册状态监听（同进程）
            aiLogOverlay?.release()
            aiLogOverlay = AiLogOverlay(this)
            AiConsoleClient.addListener(aiLogListener)
            // v7.76: 无障碍服务重建后恢复未过期的挂起态，底部图层与持续通知一并重挂。
            AiConsoleClient.restorePending()
            ExternalLogger.log("AiLogLayer", "service connected: overlay inited + listener registered", force = true)
            AiStatusManager.init(this)
            AiStatusManager.addListener(aiStatusListener)
            // 工作台重建后若状态还在 10 秒有效期内，立即恢复显示
            if (AiStatusManager.isFresh(AiStatusOverlay.TIMEOUT_MS)) {
                aiStatusOverlay?.update(AiStatusManager.state, AiStatusManager.text)
            }
            setupReceiver()
            setupAppReceiver()
            screenContentController = ScreenContentController(this)

            // v6.58: 手动编程录制器挂到本服务（悬浮球 + onTouchEvent 采集）
            try { ru.queuejw.lumetro.web.GestureRecorder.attach(this) }
            catch (e: Exception) { Log.e(TAG, "GestureRecorder.attach error", e) }

        } catch (e: Exception) {
            Log.e(TAG, "onServiceConnected error", e)
        }
    }

    /** 系统感知模块读取当前前台包名（sense foreground）。 */
    fun currentForegroundPackage(): String = lastPackage

    /** v7.06: AI 浮层 addView 成功后拍下当前窗口 ID 基线，并启动 120ms 差集扫描。 */
    fun snapshotWindowsForFloatYield() {
        floatYieldSnapshot.clear()
        windows?.forEach { floatYieldSnapshot.add(it.id) }
        floatYieldSnapshotAt = System.currentTimeMillis()
        startFloatYieldScan()
        ExternalLogger.log("FloatYield", "snapshot size=${floatYieldSnapshot.size} lastPkg=$lastPackage")
    }

    fun clearFloatYieldSnapshot() {
        floatYieldSnapshot.clear()
        floatYieldSnapshotAt = 0L
        floatAttachedMenuIds.clear()
        floatAttachedMenuActiveUntil = 0L
        floatYieldScanRunnable?.let { floatYieldHandler.removeCallbacks(it) }
        floatYieldScanRunnable = null
    }

    // v7.52: 轮询只在呼出后 2.5s 稳定期内进行（补窗口列表同步延迟），之后靠窗口状态事件触发，
    // 避免横屏常驻浮层期间 120ms 永久主线程扫描（读 Settings + 遍历无障碍窗口 + w.root）。
    private fun startFloatYieldScan() {
        if (floatYieldScanRunnable != null) return
        val r = object : Runnable {
            override fun run() {
                try {
                    if (!ru.queuejw.lumetro.web.WebConsoleActivity.isFloatShown()
                        || System.currentTimeMillis() - floatYieldSnapshotAt > FLOAT_YIELD_POLL_SPAN_MS) {
                        floatYieldScanRunnable = null
                        return
                    }
                    maybeYieldFloatForNewWindows("poll")
                } catch (e: Exception) {
                    ExternalLogger.log("FloatYield", "scan err: ${e.message}")
                }
                floatYieldHandler.postDelayed(this, FLOAT_YIELD_POLL_MS)
            }
        }
        floatYieldScanRunnable = r
        floatYieldHandler.postDelayed(r, FLOAT_YIELD_POLL_MS)
    }

    /**
     * v7.12: 只针对「外部应用新窗口」让出 AI 浮层层级。
     * 本包窗口不再一律收浮层——浮层内菜单/弹窗改为提升自身窗口属性到
     * TYPE_APPLICATION_OVERLAY（showFloatingDialog），原生 Activity 由工作台
     * 明确外部动作入口主动收浮层；旧的「任何基线外窗口即 collapseFloat」
     * 会误伤浮层内 ➤ 发送到 AI 对话、快捷栏新增/长按管理等正常流程。
     * 排除：键盘本体（TYPE_INPUT_METHOD）、输入法包名窗口、常驻系统栏。
     */
    private fun maybeYieldFloatForNewWindows(reason: String) {
        if (!ru.queuejw.lumetro.web.WebConsoleActivity.isFloatShown()) return
        val selfPkg = applicationContext.packageName
        val ws = windows ?: return
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val now = System.currentTimeMillis()
        // v7.52: 绝大多数轮询时没有新窗口——先做纯内存差集，空则立即返回，
        // 避免每次都读 Settings.Secure、遍历窗口并调 w.root（横屏常驻时的主线程开销源）。
        var hasUnknown = false
        for (w in ws) {
            if (w.id !in floatYieldSnapshot) { hasUnknown = true; break }
        }
        if (!hasUnknown) {
            val aliveIds0 = ws.map { it.id }.toSet()
            floatAttachedMenuIds.retainAll(aliveIds0)
            return
        }
        val imePkg = runCatching {
            android.provider.Settings.Secure.getString(contentResolver, "default_input_method")
                ?.substringBefore('/') ?: ""
        }.getOrDefault("")
        // v7.10: 先定位 AI 浮层自身全屏根窗 ID，用于识别挂在它上面的子窗口
        // （长按菜单 / 文本选择 / 上下文菜单 / 粘贴栏都是浮层窗口的子窗口）。
        val aiFloatWindowId = findAiFloatWindowId(ws, selfPkg, screenW, screenH)
        val newForeign = mutableListOf<String>()
        val keptMenus = mutableListOf<String>()
        for (w in ws) {
            if (w.id in floatYieldSnapshot) continue
            val type = getWindowType(w)
            if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            val pkg = runCatching { w.root?.packageName?.toString() }.getOrDefault(null) ?: continue
            // 输入法窗口（键盘/候选栏/粘贴栏）不收 AI 窗——收起会把正在输入的
            // 输入框一起关掉；键盘面板已避让到键盘之上，键盘区触摸直达 IME。
            if (imePkg.isNotEmpty() && pkg == imePkg) continue
            if (pkg.contains("inputmethod", ignoreCase = true)) continue
            // v7.07: 呼出后 1s 内的本包窗口（AI 浮层 addView 后无障碍窗口列表可能
            // 尚未同步，以及宿主 Activity/工作台）先纳入基线，避免浮层把自身收掉。
            if (pkg == selfPkg && now - floatYieldSnapshotAt < 1000L) {
                floatYieldSnapshot.add(w.id)
                continue
            }
            // 呼出后 1s 内、属于当前前台应用的主窗口：注册延迟，纳入基线不误收
            if (now - floatYieldSnapshotAt < 1000L
                && type == AccessibilityWindowInfo.TYPE_APPLICATION && pkg == lastPackage) {
                floatYieldSnapshot.add(w.id)
                continue
            }
            // 常驻系统栏（状态栏 / 导航栏）不算新弹窗
            if (type == AccessibilityWindowInfo.TYPE_SYSTEM) {
                val b = android.graphics.Rect()
                w.getBoundsInScreen(b)
                if (b.height() < 120.dpToPx() && (b.top <= 0 || b.bottom >= screenH - 8)) continue
            }
            // v7.10: 浮层自身触发的附属菜单不收起 AI 窗——菜单是浮层窗口的子窗口，
            // 收起浮层会连菜单一起销毁；且子窗口 z-order 本就在浮层之上，无需让出。
            // v7.53: 本包 ACCESSIBILITY_OVERLAY（工作台/手势条/顶部 Toast）不是弹窗，直接纳入基线。
            if (pkg == selfPkg && type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                floatYieldSnapshot.add(w.id)
                continue
            }
            if (isFloatAttachedMenu(w, type, pkg, aiFloatWindowId, selfPkg, screenW, screenH)) {
                floatYieldSnapshot.add(w.id)
                floatAttachedMenuIds.add(w.id)
                floatAttachedMenuActiveUntil = now + 3000L
                keptMenus.add("id=${w.id} type=$type pkg=$pkg")
                continue
            }
            // v7.13: 本包窗口按类型区分——
            // ① 浮层内菜单/弹窗已提升为 TYPE_APPLICATION_OVERLAY(2038)，不是 TYPE_APPLICATION；
            //    纳入基线不收浮层，保住 ➤ 发送、快捷栏新增/长按管理等流程。
            // ② 本包「启动器设置」等独立 Activity 窗口为 TYPE_APPLICATION(1) 且大面积，
            //    层级低于 2038 的 AI 浮层，必须让出，否则设置页被挡住。
            if (pkg == selfPkg) {
                if (isSelfSettingsActivity(w, type, screenW, screenH)) {
                    newForeign.add("SETTINGS=${w.id} type=$type pkg=$pkg")
                } else {
                    floatYieldSnapshot.add(w.id)
                }
                continue
            }
            newForeign.add("id=${w.id} type=$type pkg=$pkg")
        }
        // 菜单已关闭则清掉活跃标记，不无限压制"点窗外收起"
        val aliveIds = ws.map { it.id }.toSet()
        floatAttachedMenuIds.retainAll(aliveIds)
        if (keptMenus.isNotEmpty()) {
            ExternalLogger.log("FloatYield", "$reason keep=[${keptMenus.joinToString("; ")}]")
        }
        if (newForeign.isNotEmpty()) {
            ExternalLogger.log("FloatYield", "$reason new=[${newForeign.joinToString("; ")}] -> collapseFloat")
            ru.queuejw.lumetro.web.WebConsoleActivity.collapseFloat()
            floatYieldSnapshot.clear()
        }
    }

    /** v7.10: 找到 AI 浮层自身的全屏根窗（本包 + TYPE_APPLICATION_OVERLAY + 近全屏）。 */
    private fun findAiFloatWindowId(
        ws: List<AccessibilityWindowInfo>, selfPkg: String, screenW: Int, screenH: Int
    ): Int {
        for (w in ws) {
            if (getWindowType(w) != android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY) continue
            val pkg = runCatching { w.root?.packageName?.toString() }.getOrDefault("") ?: continue
            if (pkg != selfPkg) continue
            val b = android.graphics.Rect()
            w.getBoundsInScreen(b)
            if (b.width() >= screenW * 9 / 10 && b.height() >= screenH * 9 / 10) return w.id
        }
        return -1
    }

    /**
     * v7.10: 判定是否为浮层自身触发的附属菜单窗口。
     * 1) parent 指向 AI 浮层根窗：PopupWindow/Editor 长按菜单、文本选择菜单的最强证据；
     * 2) 本包小尺寸 PANEL / SUB_PANEL / ABOVE_SUB_PANEL：部分 ROM 不回填 parent 时的兜底。
     * 刻意不把 TYPE_APPLICATION（启动器设置）与 ATTACHED_DIALOG（二次确认弹窗）
     * 归入此类，保住 v7.07 的"新窗口即让出层级"修复。
     */
    private fun isFloatAttachedMenu(
        w: AccessibilityWindowInfo, type: Int, pkg: String?,
        aiFloatWindowId: Int, selfPkg: String, screenW: Int, screenH: Int
    ): Boolean {
        val b = android.graphics.Rect()
        w.getBoundsInScreen(b)
        val area = b.width().toLong() * b.height().toLong()
        val screenArea = screenW.toLong() * screenH.toLong()
        if (area <= 0L || area > screenArea * 55 / 100) return false
        if (aiFloatWindowId >= 0 && runCatching { w.parent?.id }.getOrDefault(-1) == aiFloatWindowId) {
            return true
        }
        if (pkg != selfPkg) return false
        if (type == 1000       // WindowManager.LayoutParams.TYPE_APPLICATION_PANEL
            || type == 1002    // TYPE_APPLICATION_SUB_PANEL
            || type == 1009    // TYPE_APPLICATION_ABOVE_SUB_PANEL
        ) return true
        // 兜底：部分 ROM 把长按菜单/自绘弹出层上报为 2038 小浮窗。
        // 仅放行「紧随浮层内触摸 1.5s 内出现、面积 < 40% 屏」的本包小浮窗；
        // 启动器设置与二次确认弹窗均为 TYPE_APPLICATION/ATTACHED_DIALOG，不受此兜底影响。
        return type == android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                && area <= screenArea * 40 / 100
                && System.currentTimeMillis() - ru.queuejw.lumetro.web.WebConsoleActivity.lastFloatTouchAt() < 1500L
    }

    /** v7.13: 本包独立设置 Activity（启动器设置及子设置页）判定。
     *  它们挂在 Activity 窗口(type=1)，z-order 低于 2038 的 AI 浮层，必须让出；
     *  浮层内菜单/弹窗已提升为 2038 overlay，不会命中本判据。 */
    private fun isSelfSettingsActivity(
        w: AccessibilityWindowInfo, type: Int, screenW: Int, screenH: Int
    ): Boolean {
        if (type != AccessibilityWindowInfo.TYPE_APPLICATION) return false
        val b = android.graphics.Rect()
        w.getBoundsInScreen(b)
        val area = b.width().toLong() * b.height().toLong()
        val screenArea = screenW.toLong() * screenH.toLong()
        if (area < screenArea * 55 / 100) return false
        val cls = runCatching { w.root?.className?.toString() ?: "" }.getOrDefault("")
        if (cls.contains("WebConsoleActivity")) return false
        return cls.isEmpty() || cls.contains("Settings")
                || cls.contains("StyleActivity") || cls.contains("PickerActivity")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            if (event == null) return
            ru.queuejw.lumetro.live_mobile.LiveMobileController.peek()?.onUiEvent(event)
            // v8.09 A2: 与 a13n-go observeAfterInput 一致，只认四类实质界面事件，
            // 避免 CONTENT_CHANGED 洪流让 OCR 缓存永久失效。
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
                event.eventType == AccessibilityEvent.TYPE_VIEW_SELECTED
            ) {
                noteUiChange(event)
            }
            when (event.eventType) {
                AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> {
                    // v166: 系统感知——把媒体播放通知喂给 SystemSense，作为 OCR 之外的
                    // 第二路感知（判断"是否真的在播放"比屏幕文字可靠）。纯本地、零 token。
                    runCatching {
                        ru.queuejw.lumetro.ai.SystemSense.onNotification(
                            event, event.packageName?.toString())
                    }
                }
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                    try {
                        val packageName = event.packageName?.toString() ?: return
                        val selfPkg = applicationContext.packageName
                        val winType = windows?.firstOrNull { it.id == event.windowId }?.type ?: -1
                        val clsName = event.className?.toString() ?: ""
                        val isImeWindow = winType == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                                || (winType < 0 && (clsName.contains("InputMethod", ignoreCase = true)
                                    || clsName.contains("ImeService", ignoreCase = true)))

                        // v7.06: 即时走窗口差集扫描（不依赖事件包名/窗口归属），
                        // 覆盖所有新窗口/弹窗/新浮窗，避免 v7.05 按 event.packageName 漏判。
                        maybeYieldFloatForNewWindows("windowState pkg=$packageName")

                        // 前台应用跟踪只认真实应用窗口，避免键盘/系统浮窗把 lastPackage 污染成输入法包名
                        if (packageName == selfPkg || isImeWindow) return
                        if (winType >= 0 && winType != AccessibilityWindowInfo.TYPE_APPLICATION) return
                        if (packageName != lastPackage) {
                            lastPackage = packageName
                            updateForegroundApp(packageName)
                            checkFullscreenState(packageName)
                            // v6.58: 手动编程录制——记录启动应用步骤
                            try { ru.queuejw.lumetro.web.GestureRecorder.onForegroundPackage(packageName) }
                            catch (e: Exception) {}
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Window state changed error", e)
                    }
                }
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
            // v7.53: 只接受三类事件（去掉 TYPES_ALL_MASK 的点击/滚动/焦点/文本变化洪流），
            // 内容变化继续做 500ms 节流，且排队期间不再每次 remove/post 抢占主线程消息队列。
            if (!fullscreenCheckPending) {
                fullscreenCheckPending = true
                if (fullscreenCheckRunnable == null) {
                    fullscreenCheckRunnable = Runnable {
                        fullscreenCheckPending = false
                        checkFullscreenState(lastPackage)
                    }
                }
                fullscreenCheckHandler.postDelayed(fullscreenCheckRunnable!!, 500)
            }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "onAccessibilityEvent error", e)
        }
    }

    // ========== dp转px ==========
    private fun Int.dpToPx(): Int {
        return (this * resources.displayMetrics.density).toInt()
    }

    // ========== 获取窗口类型（兼容方法） ==========
    private fun getWindowType(window: AccessibilityWindowInfo): Int {
        return try {
            window.getType()
        } catch (e: Exception) {
            -1
        }
    }

    // ========== 检查全屏状态 ==========
    private fun checkFullscreenState(packageName: String) {
        try {
            if (packageName == applicationContext.packageName) {
                return
            }
            
            val windows = windows ?: emptyList()
            var navigationBarVisible = false
            var hasTargetAppWindow = false
            
            val screenHeight = resources.displayMetrics.heightPixels
            
            for (window in windows) {
                try {
                    val type = getWindowType(window)
                    
                    if (type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                        val root = window.getRoot()
                        val windowPackage = root?.getPackageName()?.toString()
                        if (windowPackage != packageName) {
                            continue
                        }
                        hasTargetAppWindow = true
                    }
                    
                    if (type == AccessibilityWindowInfo.TYPE_SYSTEM) {
                        val bounds = android.graphics.Rect()
                        window.getBoundsInScreen(bounds)
                        
                        if (bounds.top > screenHeight * 0.7f && bounds.height() < 150.dpToPx()) {
                            navigationBarVisible = true
                        }
                    }
                } catch (e: Exception) {
                    // 忽略
                }
            }
            
            if (!hasTargetAppWindow) return
            
            val isFullscreenNow = !navigationBarVisible
            
            if (isFullscreenNow && !isFullscreen) {
                isFullscreen = true
                Log.d(TAG, "Fullscreen detected ($packageName), hiding workbench")
                workbenchManager?.hide()
                workbenchManager?.hideAppsList()
            } 
            else if (!isFullscreenNow && isFullscreen) {
                isFullscreen = false
                Log.d(TAG, "Exited fullscreen ($packageName), showing workbench")
                workbenchManager?.show()
            }
        } catch (e: Exception) {
            Log.e(TAG, "checkFullscreenState error", e)
        }
    }

    override fun onInterrupt() {
        Log.d(TAG, "Service interrupted")
    }

    /**
     * v7.00: 浮层存在时，系统级操作统一收起浮层（返回/音量/HOME/电源键）。
     * 无障碍服务常驻且能收到全局按键，是浮层退后台后唯一可靠的按键入口。
     * - 返回键：浮层在 → 收浮层并消费(true)，避免穿透到下层应用；不在 → 放行(false)。
     * - 音量/HOME/电源键：浮层在 → 收浮层但放行(false)，保留系统原生行为（调音量/回桌面/锁屏）。
     */
    override fun onKeyEvent(event: android.view.KeyEvent?): Boolean {
        if (event == null) return false
        try {
            val shown = ru.queuejw.lumetro.web.WebConsoleActivity.isFloatShown()
            if (!shown) return false
            // v7.10: 浮层内长按菜单开着时，返回键先交给菜单关闭，不收 AI 浮层
            if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK && isFloatAttachedMenuActive()) {
                return false
            }
            // v7.12: 上层提升后的 Dialog 或 IME 持有焦点时，返回键交给它们，
            // 无障碍服务不越权拦截，否则会把 AI 浮层连同菜单一起收掉。
            if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK
                && !ru.queuejw.lumetro.web.WebConsoleActivity.isFloatFocused()) {
                return false
            }
            when (event.action) {
                android.view.KeyEvent.ACTION_DOWN -> {
                    if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK) {
                        // v7.11: 返回键走统一逐级消费链（窗内次级层先关闭，无次级层才收浮层）
                        ru.queuejw.lumetro.web.WebConsoleActivity.handleFloatBack()
                        return true
                    }
                    when (event.keyCode) {
                        android.view.KeyEvent.KEYCODE_VOLUME_UP,
                        android.view.KeyEvent.KEYCODE_VOLUME_DOWN,
                        android.view.KeyEvent.KEYCODE_HOME,
                        android.view.KeyEvent.KEYCODE_POWER -> {
                            ru.queuejw.lumetro.web.WebConsoleActivity.collapseFloat()
                            Log.d(TAG, "onKeyEvent key=${event.keyCode} -> collapseFloat")
                            return false
                        }
                    }
                }
                android.view.KeyEvent.ACTION_UP -> {
                    // v7.03: 返回键 UP 同样消费，避免 DOWN 收浮层后 UP 穿透到下层应用；
                    // v7.10: 菜单活跃时 DOWN/UP 一并放行
                    if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK && !isFloatAttachedMenuActive()) return true
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "onKeyEvent error", e)
        }
        return false
    }

    fun startScreenContentSelection() {
        val floating = inspireFloating ?: InspireFloating(this).also { inspireFloating = it }
        floating.show()
    }

    private var inspireFloating: InspireFloating? = null

    fun processClipboardText(text: String) {
        screenContentController?.processClipboardText(text)
            ?: Log.w(TAG, "Screen content controller is not ready")
    }

    fun processClipboardImage(uri: android.net.Uri) {
        screenContentController?.processClipboardImage(uri)
            ?: Log.w(TAG, "Screen content controller is not ready")
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    suspend fun takeScreenshot(): Bitmap? = withTimeoutOrNull(3500L) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return@withTimeoutOrNull null
        }
        suspendCancellableCoroutine { continuation ->
            takeScreenshot(0, screenshotExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    if (!continuation.isActive) {
                        screenshot.hardwareBuffer.close()
                        return
                    }
                    val bitmap = runCatching {
                        var hardwareBitmap: Bitmap? = null
                        try {
                            hardwareBitmap = Bitmap.wrapHardwareBuffer(
                                screenshot.hardwareBuffer,
                                screenshot.colorSpace,
                            )
                            hardwareBitmap?.copy(Bitmap.Config.ARGB_8888, true)
                        } finally {
                            hardwareBitmap?.recycle()
                            screenshot.hardwareBuffer.close()
                        }
                    }.getOrNull()
                    continuation.resume(bitmap) { bitmap?.recycle() }
                }

                override fun onFailure(errorCode: Int) {
                    if (continuation.isActive) continuation.resume(null)
                }
            })
        }
    }

    override fun onDestroy() {
        try { ru.queuejw.lumetro.live_mobile.LiveMobileController.peek()?.detachHost(this) } catch (_: Throwable) {}
        try { ru.queuejw.lumetro.web.GestureRecorder.detach() } catch (e: Exception) {}
        inspireFloating?.destroy()
        inspireFloating = null
        serviceJob.cancel()
        super.onDestroy()
        instance = null
        screenContentController?.destroy()
        screenContentController = null
        screenshotExecutor.shutdownNow()
        fullscreenCheckHandler.removeCallbacksAndMessages(null)
        fullscreenCheckPending = false
        topToastRunnable?.let { topToastHandler.removeCallbacks(it) }
        topToastRunnable = null
        topToastView?.let { v ->
            try {
                (getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager)
                    ?.removeView(v)
            } catch (_: Throwable) {}
        }
        topToastView = null
        try {
            receiver?.let { unregisterReceiver(it) }
            appReceiver?.let { unregisterReceiver(it) }
            AiStatusManager.removeListener(aiStatusListener)
            AiConsoleClient.removeListener(aiLogListener)
            aiStatusOverlay?.release()
            aiStatusOverlay = null
            aiLogOverlay?.release()
            aiLogOverlay = null

            LeftGestureStripManager.destroyInstance()
            gestureStripManager = null

            WorkbenchManager.destroyInstance()
            workbenchManager = null

            sidebarManager?.destroy()
            sidebarManager = null        } catch (e: Exception) {
            Log.e(TAG, "onDestroy error", e)
        }
    }

    private fun setupReceiver() {
        try {
            receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent?) {
                    when (intent?.action) {
                        "ru.queuejw.lumetro.SHOW_PANEL" -> {
                            // 磁贴面板已移除，空操作
                        }
                        "ru.queuejw.lumetro.UPDATE_PANEL_BG" -> {
                            // 磁贴面板已移除，空操作
                        }
                        "ru.queuejw.lumetro.UPDATE_TILES" -> {
                            // 磁贴面板已移除，空操作
                        }
                        "ru.queuejw.lumetro.EXPAND_NOTIFICATION" -> {
                            try {
                                performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
                            } catch (e: Exception) {
                                Log.e(TAG, "EXPAND_NOTIFICATION error", e)
                            }
                        }
                        "ru.queuejw.lumetro.TOGGLE_WORKBENCH" -> {
                            try {
                                toggleWorkbench()
                            } catch (e: Exception) {
                                Log.e(TAG, "TOGGLE_WORKBENCH error", e)
                            }
                        }
                        "ru.queuejw.lumetro.SHOW_WORKBENCH" -> {
                            try {
                                workbenchManager?.showFast()
                            } catch (e: Exception) {
                                Log.e(TAG, "SHOW_WORKBENCH error", e)
                            }
                        }
                        "ru.queuejw.lumetro.AI_STATUS" -> {
                            try {
                                AiStatusManager.update(
                                    context,
                                    intent.getStringExtra("state") ?: AiStatusManager.STATE_HIDDEN,
                                    intent.getStringExtra("text")
                                )
                            } catch (e: Exception) {
                                Log.e(TAG, "AI_STATUS error", e)
                            }
                        }
                        "ru.queuejw.lumetro.UPDATE_GESTURE_STRIP" -> {
                            try {
                                refreshGestureStrip()
                            } catch (e: Exception) {
                                Log.e(TAG, "UPDATE_GESTURE_STRIP error", e)
                            }
                        }
                        // v7.00: 锁屏/关机/用户切换 → 收起 AI 悬浮窗（浮层是系统级窗口，
                        // 锁屏不会自动 removeView，解锁后残留；必须主动收）。
                        Intent.ACTION_SCREEN_OFF, Intent.ACTION_SHUTDOWN,
                        Intent.ACTION_USER_BACKGROUND -> {
                            try {
                                ru.queuejw.lumetro.web.WebConsoleActivity.collapseFloat()
                                Log.d(TAG, "system event ${intent.action} -> collapseFloat")
                            } catch (e: Exception) {
                                Log.e(TAG, "collapseFloat on ${intent.action} error", e)
                            }
                        }
                    }
                }
            }
            ContextCompat.registerReceiver(this, receiver, IntentFilter().apply {
                addAction("ru.queuejw.lumetro.SHOW_PANEL")
                addAction("ru.queuejw.lumetro.UPDATE_PANEL_BG")
                addAction("ru.queuejw.lumetro.UPDATE_TILES")
                addAction("ru.queuejw.lumetro.EXPAND_NOTIFICATION")
                addAction("ru.queuejw.lumetro.TOGGLE_WORKBENCH")
                addAction("ru.queuejw.lumetro.SHOW_WORKBENCH")
                addAction("ru.queuejw.lumetro.UPDATE_GESTURE_STRIP")
                addAction("ru.queuejw.lumetro.AI_STATUS")
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SHUTDOWN)
                addAction(Intent.ACTION_USER_BACKGROUND)
            }, ContextCompat.RECEIVER_EXPORTED)
        } catch (e: Exception) {
            Log.e(TAG, "setupReceiver error", e)
        }
    }

    private fun setupAppReceiver() {
        try {
            appReceiver = AppReceiver(
                onAppInstalled = { pkg ->
                    Log.d(TAG, "App installed: $pkg")
                },
                onAppRemoved = { pkg ->
                    Log.d(TAG, "App removed: $pkg")
                },
                onAppChanged = {
                    Log.d(TAG, "App changed")
                }
            )
            registerReceiver(appReceiver, IntentFilter(Intent.ACTION_PACKAGE_CHANGED).apply {
                addDataScheme("package")
            })
        } catch (e: Exception) {
            Log.e(TAG, "setupAppReceiver error", e)
        }
    }
}