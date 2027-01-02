package ru.queuejw.lumetro.components.core.ai

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.animation.ValueAnimator
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView
import ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger
import kotlin.math.abs
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * v8.68: 键盘上沿语音输入大按钮（两段式 + 长按驾驶模式 + 自动结束判定）。
 *
 * 本机（vivo V2352A / Android 16）无系统 SpeechRecognizer，但微信键盘自带语音识别，
 * 且用户在快捷栏添加了「语音输入」按钮；录音态键盘变为「轻触编辑 + 波形」，
 * 轻触键盘区域即结束语音输入并回填文字。
 *
 * 位置：无论询问窗还是 AI 窗，统一为键盘上沿正上方居中 +18dp、84dp 圆形，
 * 以独立 TYPE_APPLICATION_OVERLAY 悬浮覆盖在窗口上方；键盘收起立即 hide()，零遮挡。
 *
 * 交互：
 *   短按（<600ms）点 1（🎤 点我说话）→ 点快捷栏「语音输入」；
 *               点 2（🔴 结束并发送）→ 轻触键盘区域结束、回填后发送；
 *   长按（≥600ms）→ 切换驾驶模式（自动朗读 + 询问窗出现自动开语音 + 说完自动发送）。
 *
 * 结束判定（v8.73，文本端点检测 = 社区 VAD 的 UI 等价物）：
 *   实时读取输入框文本；末尾出现句末标点后静默 1.0/1.2s 即结束，
 *   无标点但已有文字时静默 2.2/2.6s 兜底；期间来新文字自动重置计时。
 *   另有显式点按钮 + 硬上限（驾驶 15s、普通 20s）兜底；文本非空才提交 + 1.5s 去重。
 *   录音期间零无障碍节点树遍历、零 token、零密钥、不碰缓存红线。
 */
object KeyboardVoiceBubble {
    private const val TAG = "KeyboardVoice"
    private val main = Handler(Looper.getMainLooper())

    private const val LONG_PRESS_MS = 600L
    private const val MAX_RECORD_DRIVE_MS = 15_000L
    private const val MAX_RECORD_NORMAL_MS = 20_000L
    private const val DEDUPE_MS = 1_500L
    private const val AUTO_START_DELAY_MS = 450L
    // v8.73: 文本端点判停参数（对齐社区 Silero ~1.8s / 搜狗 demo 1s 后静音）
    private const val MIN_TEXT_END_MS = 800L
    private const val PUNCT_SILENCE_DRIVE_MS = 1_000L
    private const val PUNCT_SILENCE_NORMAL_MS = 1_200L
    private const val PLAIN_SILENCE_DRIVE_MS = 2_200L
    private const val PLAIN_SILENCE_NORMAL_MS = 2_600L
    private val SENTENCE_END_PUNCT = charArrayOf('。', '！', '？', '!', '?', '…', '.')

    /** 当前输入框宿主：询问窗或 AI 对话窗，决定读哪个输入框、往哪里提交。 */
    interface VoiceHost {
        fun currentText(): String
        fun submit(text: String)
        fun clearText() {}
        /** v8.89: 输入框屏幕矩形，用于把半透明光效精确覆盖在输入框上层。 */
        fun inputRect(): Rect? = null
        /** v8.90: 右侧热区矩形（短按说话/结束、长按驾驶模式），避开发送按钮。 */
        fun hotRect(): Rect? = null
        /** v8.89: 主动刷新输入框矩形（AI 窗需异步向 WebView 查询输入区位置）。 */
        fun refreshInputRect() {}
    }

    const val MODE_STICKY = 0   // 统一：跟随输入框矩形覆盖上层
    @Deprecated("v8.68 起 AI 窗与询问窗统一悬浮位置，保留常量仅兼容旧调用")
    const val MODE_AI = 1

    /**
     * v8.89: 原语音大按钮改造为「半透明长方形炫酷光效」覆盖在输入框上层：
     * 视觉层 FLAG_NOT_TOUCHABLE 完整透传输入，右侧热区保留点按说话 / 长按驾驶模式。
     * 同时保留键盘多源测高、驾驶模式自动语音、文本端点判停与自动提交。
     */
    const val BIG_BUTTON_ENABLED = true

    @Volatile private var showing = false
    @Volatile private var stage = 0          // 0=IDLE, 1=RECORDING
    @Volatile private var host: VoiceHost? = null
    @Volatile private var mode = MODE_STICKY
    @Volatile private var extraOffsetDp = 0
    private var wm: WindowManager? = null
    private var overlayView: android.view.View? = null
    private var overlayLp: WindowManager.LayoutParams? = null
    private var hotView: TextView? = null
    private var hotLp: WindowManager.LayoutParams? = null
    private var overlayAnim: ValueAnimator? = null
    private var lastRectSig = ""
    private var appCtx: Context? = null
    private var windowCtx: Context? = null
    /** v8.90: 记录上次挂载时的宿主/上下文，宿主切换时强制重建浮层，避免被新窗口反超。 */
    private var attachedHost: VoiceHost? = null
    private var attachedWindowCtx: Context? = null
    /** v8.90: 宿主矩形尚未就绪的起始时刻，避免 fallback 矩形闪现错位。 */
    private var rectMissingSinceMs = 0L
    /** v8.90: 文本端点判停/自动发送独立于视觉层 showing，键盘收起或视觉隐藏也不丢判停。 */
    @Volatile private var monitorActive = false
    /** v8.91: 检测切页导致的 IME 重绑，避免驾驶模式语音无声终止。 */
    private var lastImeSourceKey = ""
    private var lastImeSourceSwitchMs = 0L
    @Volatile private var usingA11yOverlay = false
    private var everImeSeen = false
    private var noImePolls = 0

    // v8.71: 多入口（询问窗 / AI 窗 / watchdog）都会调 show()，原实现每次 show 末尾直接
    // syncPosition() 并再 postDelayed 一条 400ms 自循环，导致轮询链线性叠加、
    // 主线程与无障碍 Binder 压力随使用时长暴涨（无 Java 堆栈的 native/system 重启诱因）。
    @Volatile private var pollPosted = false
    private var lastBeatMs = 0L
    private var lastClickMs = 0L
    private var lastBringToFrontMs = 0L
    private var lastLoggedY = -1
    private val poll = Runnable {
        pollPosted = false
        syncPosition()
    }

    private fun schedulePoll(delayMs: Long = 400L) {
        if (pollPosted) return
        pollPosted = true
        main.postDelayed(poll, delayMs)
    }

    // v8.72: 独立的 1s 录音看门狗，与定位轮询链解耦。
    // 反馈包实证第二轮自动开语音后 3.2s 定位链即停止、心跳与 15s 上限全失效，
    // 36s 后进程重启；看门狗保证最长时长一定触发、心跳持续打点。
    @Volatile private var watchdogPosted = false
    private val recordWatchdog = Runnable {
        watchdogPosted = false
        try {
            ExternalLogger.beat()
            val ctx = appCtx
            if (ctx != null && monitorActive && stage == 1 && !ending && recordStartMs > 0L) {
                // v8.73: 看向门狗也驱动文本端点判停，即使定位轮询链异常也不影响「说完即发」。
                monitorRecording()
                val now = SystemClock.elapsedRealtime()
                val drive = DriveModeController.isDriveMode()
                val maxMs = if (drive) MAX_RECORD_DRIVE_MS else MAX_RECORD_NORMAL_MS
                if (now - recordStartMs >= maxMs) {
                    ExternalLogger.log(
                        TAG,
                        "watchdog auto-end reason=max-duration drive=$drive limit=${maxMs}ms",
                        force = true
                    )
                    finishVoiceAndSend(ctx, auto = true)
                }
            }
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "recordWatchdog FAILED: ${e.message}", force = true)
        } finally {
            scheduleWatchdog()
        }
    }

    private fun scheduleWatchdog() {
        if (watchdogPosted) return
        watchdogPosted = true
        main.postDelayed(recordWatchdog, 1_000L)
    }

    /** v8.76: 多源键盘几何信息，按钮与 AI 窗必须使用同一来源，避免各算各的。 */
    data class ImeInfo(val top: Int, val height: Int, val source: String)

    private var measureView: android.view.View? = null
    private var lastImeLogMs = 0L
    private var lastImeSig = ""
    /**
     * v8.78: AI 窗冷启动入口先绑定 context / 1×1 测量窗，但不急着 addView。
     * 打破此前「imeInfo() 要 appCtx → appCtx 只在 show() 里设 → show() 要 imeInfo() 判 open」
     * 的入口死锁：从「对话」键直接打开 AI 窗时大按钮永远不会挂载。
     */
    @JvmStatic
    fun prepare(ctx: Context) {
        main.post {
            try {
                appCtx = ctx.applicationContext
                windowCtx = ctx
                wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                ensureMeasureView(ctx)
            } catch (e: Throwable) {
                ExternalLogger.log(TAG, "prepare FAILED: ${e.message}", force = true)
            }
        }
    }

    /** 反馈包自证：明确写出大按钮当前独立浮窗状态与几何。 */
    @JvmStatic
    fun debugState(): String {
        val p = overlayLp
        return "voiceOverlay=$BIG_BUTTON_ENABLED showing=$showing host=${host?.javaClass?.simpleName ?: "-"} " +
            "rect=${p?.width ?: -1}x${p?.height ?: -1}@${p?.x ?: -1},${p?.y ?: -1} " +
            "stage=$stage monitor=$monitorActive a11y=$usingA11yOverlay ime=${imeInfo()}"
    }

    /**
     * 三级多源键盘高度（与按钮、AI 窗同源）：
     * v8.78: 顺序改为 ① 无障碍 TYPE_INPUT_METHOD 窗口 bounds（vivo A16 真机日志稳定
     * top=1615 h=785；insets 同时给 top=1796，两者差 181px，各算各的会让 AI 窗盖住按钮）；
     * ② 1×1 无焦点测量窗的 getWindowVisibleDisplayFrame；③ WindowMetrics IME insets。
     * 且 context 多源兜底，不依赖 show() 是否已执行。任一来源 height > 80dp 即认为键盘已弹出。
     */
    @JvmStatic
    fun imeInfo(): ImeInfo? {
        val c = appCtx ?: windowCtx?.applicationContext
            ?: SidebarAccessibilityService.active()?.applicationContext ?: return null
        val minH = dp(c, 80)
        val screenH = c.resources.displayMetrics.heightPixels
        // ① 无障碍 INPUT_METHOD 窗口（同源优先，避免与 AI 窗高度抖动不一致）
        val b = imeBounds()
        if (b != null && b.height() > minH) return ImeInfo(b.top, b.height(), "a11y")
        // ② 独立测量窗可见区
        val mv = measureView
        if (mv != null) {
            try {
                val f = android.graphics.Rect()
                mv.getWindowVisibleDisplayFrame(f)
                val h = (screenH - f.bottom).coerceAtLeast(0)
                if (h > minH) return ImeInfo(f.bottom, h, "measure")
            } catch (_: Throwable) {}
        }
        // ③ WindowMetrics IME insets
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            try {
                val w = wm ?: windowCtx?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                val insets = w?.currentWindowMetrics?.windowInsets
                    ?.getInsets(android.view.WindowInsets.Type.ime())
                val h = insets?.bottom ?: 0
                if (h > minH) return ImeInfo((screenH - h).coerceAtLeast(0), h, "insets")
            } catch (_: Throwable) {}
        }
        return null
    }

    /** 键盘上沿（与 AI 窗同源的多源判定）。 */
    @JvmStatic
    fun imeTopPx(): Int? = imeInfo()?.top

    /** 安装 1×1 测量窗；无 FLAG_LAYOUT_IN_SCREEN / NO_LIMITS，真实反映输入法遮挡。 */
    private fun ensureMeasureView(ctx: Context) {
        if (measureView != null) return
        try {
            val w = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
            val v = android.view.View(ctx)
            val lp = WindowManager.LayoutParams(
                1, 1, 0, 0,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                android.graphics.PixelFormat.TRANSPARENT
            )
            lp.gravity = android.view.Gravity.TOP or android.view.Gravity.START
            if (android.os.Build.VERSION.SDK_INT >= 26) lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            w.addView(v, lp)
            measureView = v
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "measureView FAILED: ${e.message}", force = true)
        }
    }

    // 长按 / 驾驶模式
    private var downAtMs = 0L
    private var downX = 0f
    private var downY = 0f
    private var longPressFired = false
    private var pendingDriveToggle = false
    private var cancelLongPressSwipeDp = 12
    private val longPressTick = Runnable { onLongPressTick() }

    // 录音态监控（v8.73 文本端点判停）
    private var recordStartMs = 0L
    private var lastSeenText = ""
    private var lastTextChangeMs = 0L
    private var textChangedSinceStart = false
    private var ending = false
    private var lastSubmitText = ""
    private var lastSubmitMs = 0L
    private val autoStartVoice = Runnable { autoStartVoiceNow() }
    private var autoStartCtx: Context? = null

    @JvmStatic fun setHost(h: VoiceHost?) { host = h }

    @JvmStatic
    fun setMode(m: Int, extraOffset: Int = 0) {
        mode = m
        extraOffsetDp = extraOffset
    }

    /** 驾驶模式下由询问窗/长按进入时调用：等键盘稳定后自动点开微信键盘「语音输入」。 */
    @JvmStatic
    fun autoStartVoice(ctx: Context) {
        main.removeCallbacks(autoStartVoice)
        autoStartCtx = ctx.applicationContext
        autoStartRetries = 0
        main.postDelayed(autoStartVoice, AUTO_START_DELAY_MS)
    }

    private var autoStartRetries = 0

    /**
     * v8.91: 切换页面（搜索/对话/模式）会更换输入框并让 IME 重绑，旧语音会话随之终止。
     * 先干净复位录音态，再由调用方重新弹出键盘，autoStartVoice 会等新键盘就绪后自动重新激活语音。
     */
    @JvmStatic
    fun resetVoiceForPageSwitch() {
        main.post {
            main.removeCallbacks(autoStartVoice)
            main.removeCallbacks(checkFilled)
            main.removeCallbacks(shortcutResetNext)
            main.removeCallbacks(longPressTick)
            shortcutResetting = false
            pendingDriveToggle = false
            ending = false
            stage = 0
            monitorActive = false
            resetRecordingMonitor()
            renderIcon()
            ExternalLogger.log(TAG, "voice reset on page switch", force = true)
        }
    }

    private fun autoStartVoiceNow() {
        try {
            val ctx = autoStartCtx ?: appCtx ?: return
            if (!DriveModeController.isDriveMode() || stage != 0 || ending) return
            // v8.86: 大按钮已移除，不再以 showing 作为可语音输入的前提；
            // 仍保留 bindWindow 完成的检查，避免未绑定上下文时盲点无障碍节点。
            if (wm == null) {
                if (autoStartRetries++ < 3) main.postDelayed(autoStartVoice, 300L)
                return
            }
            // v8.91: 切页重弹键盘时 IME 可能尚未就位，等键盘出现再点快捷入口，避免空点/误触发
            if (imeBounds() == null) {
                if (autoStartRetries++ < 6) main.postDelayed(autoStartVoice, 320L)
                return
            }
            ExternalLogger.log(TAG, "drive auto start voice (shortcut mode)", force = true)
            ExternalLogger.beat()
            startVoiceByShortcut(ctx, auto = true)
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "autoStartVoiceNow FAILED: ${e.message}", force = true)
        }
    }

    /** 驾驶模式切换后刷新大按钮外观（蓝绿双环/角标文案）。 */
    @JvmStatic
    fun refreshAppearance() {
        main.post { renderIcon() }
    }

    /**
     * v8.70: 保持与询问窗一致的 TYPE_APPLICATION_OVERLAY（v8.68 已验证路径），
     * AI 窗显示后调用 [bringToFront] 重建按钮以保证 z-order 高于 AI 窗。
     * 保留 TYPE_ACCESSIBILITY_OVERLAY 分支作为极端遮挡时的可选提级，默认不启用，
     * 避免无障碍服务生命周期与浮层耦合（v8.69 连续语音对话重启的疑似诱因）。
     */
    private fun bindWindow(ctx: Context): Boolean = try {
        appCtx = ctx.applicationContext
        val targetCtx: Context = ctx
        val w = targetCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return false
        wm = w
        windowCtx = targetCtx
        usingA11yOverlay = false
        true
    } catch (e: Throwable) {
        ExternalLogger.log(TAG, "bindWindow FAILED: ${e.message}", force = true)
        false
    }

    /**
     * v8.70: AI 窗重建后刷新按钮 z-order（同 type 下后 addView 者在上）。
     * v8.78: 若已在主线程则同步执行（AI 窗 addView 之后立刻重挂，杜绝异步 post 被
     * AI 窗反超）；force=true 绕过 600ms 节流，专供 AI 窗挂载/高度变更时强制提级。
     */
    @JvmStatic
    @JvmOverloads
    fun bringToFront(force: Boolean = false) {
        val job = Runnable {
            try {
                if (!BIG_BUTTON_ENABLED) return@Runnable
                val now = SystemClock.elapsedRealtime()
                if (!force && now - lastBringToFrontMs < 600L) return@Runnable
                lastBringToFrontMs = now
                val ctx = windowCtx ?: appCtx ?: return@Runnable
                val w = wm ?: return@Runnable
                if (showing) {
                    removeOverlayViewsOnly()
                    attachOverlayViews(ctx, w)
                    syncPosition()
                    ExternalLogger.log(TAG, "voice overlay bringToFront OK force=$force", force = true)
                } else {
                    show(ctx)
                }
            } catch (e: Throwable) {
                ExternalLogger.log(TAG, "bringToFront FAILED: ${e.message}", force = true)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) job.run() else main.post(job)
    }

    @JvmStatic
    fun show(ctx: Context) {
        main.post {
            try {
                // v8.92: 早期 v8.68 的「询问窗在场时不挂光条」守卫误拦了询问窗自己的 show()，
                // 导致询问窗一直没有光条/热区/语音自动发送。宿主切换已由调用方保证
                // （询问窗=stickyVoiceHost，AI 窗 attachAiVoiceBubble 在询问窗在场时直接返回）。
                if (!bindWindow(ctx)) return@post
                val w = wm ?: return@post
                val hostCtx = windowCtx ?: return@post
                ensureMeasureView(hostCtx)
                cancelLongPressVisual()
                // v8.90: 询问窗 / AI 窗先后 addView 都会把新窗口排在旧光条之上；
                // 宿主或窗口上下文变化时重建两层浮窗，保证 z-order 始终压在输入框上层。
                val hostChanged = host !== attachedHost || hostCtx != attachedWindowCtx
                if (!showing || hostChanged) {
                    if (showing) removeOverlayViewsOnly()
                    attachOverlayViews(hostCtx, w)
                    attachedHost = host
                    attachedWindowCtx = hostCtx
                    rectMissingSinceMs = SystemClock.elapsedRealtime()
                    everImeSeen = false
                    noImePolls = 0
                    if (stage == 0) resetRecordingMonitor()
                    renderIcon()
                    ExternalLogger.log(
                        TAG,
                        "voice overlay addView OK mode=$mode a11y=$usingA11yOverlay host=${host?.javaClass?.simpleName ?: "-"}",
                        force = true
                    )
                }
                scheduleWatchdog()
                // 幂等：已有唯一轮询链在驱动定位；仅在首次挂载时立刻定位一次。
                if (!pollPosted) syncPosition()
            } catch (e: Throwable) {
                ExternalLogger.log(TAG, "show FAILED: ${e.message}", force = true)
            }
        }
    }

    /** 视觉层（完全穿透触摸）+ 右侧热区层（短按说话/长按驾驶模式），同 type 下后挂在上。 */
    private fun attachOverlayViews(ctx: Context, w: WindowManager) {
        val ov = buildOverlayView(ctx)
        val ovLp = overlayParams(ctx, 0, 0, 1, 1, touchable = false)
        val hv = buildHotView(ctx)
        val hvLp = overlayParams(ctx, 0, 0, 1, 1, touchable = true)
        w.addView(ov, ovLp)
        w.addView(hv, hvLp)
        overlayView = ov
        overlayLp = ovLp
        hotView = hv
        hotLp = hvLp
        showing = true
        startOverlayAnim()
    }

    private fun startOverlayAnim() {
        overlayAnim?.cancel()
        overlayAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1_400L
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { anim ->
                (overlayView?.background as? VoiceOverlayDrawable)?.phase = anim.animatedValue as Float
            }
            start()
        }
    }

    private fun removeOverlayViewsOnly() {
        overlayAnim?.cancel()
        overlayAnim = null
        val w = wm
        overlayView?.let { try { w?.removeView(it) } catch (_: Throwable) {} }
        hotView?.let { try { w?.removeView(it) } catch (_: Throwable) {} }
        overlayView = null
        overlayLp = null
        hotView = null
        hotLp = null
        lastRectSig = ""
    }

    private fun removeBubbleView() {
        if (showing) {
            removeOverlayViewsOnly()
            ExternalLogger.log(TAG, "voice overlay removeView", force = true)
        }
        showing = false
        stage = 0
        everImeSeen = false
        noImePolls = 0
        lastLoggedY = -1
        lastImeSig = ""
    }

    /** v8.86: 仅清掉残留大按钮视图，不打断驾驶模式语音判停看门狗。 */
    @JvmStatic
    fun hideBubbleOnly() {
        main.post {
            removeBubbleView()
            attachedHost = null
            attachedWindowCtx = null
            rectMissingSinceMs = 0L
        }
    }

    /**
     * v8.90: 退出驾驶模式时只收光条视觉层，正在进行中的语音判停与自动发送照常完成。
     */
    @JvmStatic
    fun hideVisualOnly() {
        main.post {
            if (stage == 0 && !ending) {
                hideInternal()
            } else {
                removeBubbleView()
                attachedHost = null
                attachedWindowCtx = null
                rectMissingSinceMs = 0L
            }
        }
    }

    @JvmStatic
    fun hide() {
        main.post { hideInternal() }
    }

    private fun hideInternal() {
        try {
            main.removeCallbacks(poll)
            pollPosted = false
            main.removeCallbacks(recordWatchdog)
            watchdogPosted = false
            main.removeCallbacks(checkFilled)
            main.removeCallbacks(autoStartVoice)
            main.removeCallbacks(shortcutResetNext)
            shortcutResetting = false
            shortcutResetCtx = null
            cancelLongPressVisual()
            pendingDriveToggle = false
            monitorActive = false
            resetRecordingMonitor()
            removeBubbleView()
            attachedHost = null
            attachedWindowCtx = null
            rectMissingSinceMs = 0L
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "hide FAILED: ${e.message}", force = true)
        }
    }

    private fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density).roundToInt()

    /** 圆形底 + 状态描边 + 长按 600ms 环形进度；驾驶模式叠蓝绿双环。 */
    /**
     * v8.89: 半透明长方形炫酷光效：深色薄底 + 流光扫过 + 呼吸霓虹描边 +
     * 底缘动态声波条 + 长按进度线。全程透明可透视输入框文字，视觉层不接触摸。
     */
    /**
     * v8.91: 玻璃拟态 + 虹彩流光 + 斜向高光扫掠 + 镜像声波 + 四角精密卡扣。
     * 全半透明、仅可见时 1400ms 单动画驱动，视觉穿透不挡文字输入。
     */
    private class VoiceOverlayDrawable(ctx: Context) : Drawable() {
        private val unit = dp(ctx, 1).toFloat()
        private val radius = dp(ctx, 13).toFloat()
        private val progressH = unit * 2.5f
        private val glass = Paint(Paint.ANTI_ALIAS_FLAG)
        private val sheen = Paint(Paint.ANTI_ALIAS_FLAG)
        private val iridescent = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = unit * 1.4f
        }
        private val glowWide = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(ctx, 6).toFloat()
        }
        private val hairline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f
            color = Color.parseColor("#40FFFFFF")
        }
        private val waveUp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = unit * 1.8f
        }
        private val waveDown = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = unit * 1.1f
        }
        private val corner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = unit * 1.6f
            strokeCap = Paint.Cap.ROUND
        }
        private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        var phase = 0f
        var drive = false
        var recording = false
        var progress = 0f

        fun setAppearance(isDrive: Boolean, isRecording: Boolean) {
            drive = isDrive
            recording = isRecording
            invalidateSelf()
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 0 || h <= 0) return
            val r = RectF(0f, 0f, w, h)
            val accent = when {
                recording -> Color.parseColor("#FFFF7A7A")
                drive -> Color.parseColor("#FF6EE7B7")
                else -> Color.parseColor("#FF5AC8FA")
            }
            val accent2 = when {
                recording -> Color.parseColor("#FFFFB86B")
                drive -> Color.parseColor("#FF7DD3FC")
                else -> Color.parseColor("#FFA78BFA")
            }
            val breathe = 0.5f + 0.5f * sin(phase * 2.0 * PI).toFloat()
            // 1) 深色玻璃底：上浅下深，极淡不遮阅读
            glass.shader = LinearGradient(0f, 0f, 0f, h,
                intArrayOf(0x38152228, 0x200D1622, 0x32111C2B), null, Shader.TileMode.CLAMP)
            canvas.drawRoundRect(r, radius, radius, glass)
            // 2) 斜向镜面高光带缓慢扫过
            val sweep = (phase * 1.6f - 0.3f) * (w + h * 1.8f)
            sheen.shader = LinearGradient(
                sweep - w * 0.28f, 0f, sweep + w * 0.28f, h * 0.65f,
                intArrayOf(0x00000000, 0x1EFFFFFF, 0x0C93C5FD, 0x00000000),
                null, Shader.TileMode.CLAMP)
            canvas.save()
            canvas.clipPath(Path().apply { addRoundRect(r, radius, radius, Path.Direction.CW) })
            canvas.drawRect(0f, 0f, w, h, sheen)
            // 3) 顶缘细高光 + 全息微光栅
            hairline.alpha = (36 + 44 * breathe).toInt()
            canvas.drawLine(radius, 1f, w - radius, 1f, hairline)
            canvas.restore()
            // 4) 外缘柔光（三层递减排线模拟辉光，GPU 友好）
            val colors = intArrayOf(
                (accent and 0x00FFFFFF) or 0x00000000,
                accent2, accent, accent2,
                (accent and 0x00FFFFFF) or 0x00000000
            )
            val shift = ((phase * 1.4f) % 1f) * w * 1.6f - w * 0.3f
            iridescent.shader = LinearGradient(
                shift - w * 0.6f, 0f, shift + w * 0.6f, h,
                colors, null, Shader.TileMode.CLAMP)
            glowWide.shader = iridescent.shader
            glowWide.alpha = (12 + 18 * breathe).toInt()
            canvas.drawRoundRect(r, radius, radius, glowWide)
            iridescent.alpha = (110 + 105 * breathe).toInt()
            canvas.drawRoundRect(r, radius, radius, iridescent)
            // 5) 四角精密卡扣，突出「高级仪表」质感
            val arm = minOf(unit * 12f, w * 0.06f, h * 0.25f)
            val inset = unit * 5f
            corner.color = accent2
            corner.alpha = (95 + 90 * breathe).toInt()
            floatArrayOf(
                inset, inset + arm, inset, inset, inset + arm, inset,
                w - inset - arm, inset, w - inset, inset, w - inset, inset + arm,
                inset, h - inset - arm, inset, h - inset, inset + arm, h - inset,
                w - inset - arm, h - inset, w - inset, h - inset, w - inset, h - inset - arm
            ).let { pts ->
                for (i in 0 until 4) {
                    val o = i * 6
                    canvas.drawLine(pts[o], pts[o + 1], pts[o + 2], pts[o + 3], corner)
                    canvas.drawLine(pts[o + 2], pts[o + 3], pts[o + 4], pts[o + 5], corner)
                }
            }
            // 6) 底缘镜像声波（上主波 + 下淡倒影）
            val bars = 26
            val step = w / (bars + 3f)
            val amp = if (recording) h * 0.34f else if (drive) h * 0.22f else h * 0.11f
            waveUp.color = accent
            waveUp.alpha = if (recording) 205 else if (drive) 160 else 95
            waveDown.color = accent2
            waveDown.alpha = if (recording) 92 else if (drive) 70 else 38
            val baseY = h - unit * 3f
            for (i in 0 until bars) {
                val x = step * (i + 2f)
                val env = sin((i + 0.5f) / bars * PI).toFloat()
                val v = 0.22f + 0.78f * abs(sin(phase * 4.0 * PI + i * 0.58)).toFloat()
                val bh = (amp * env * v).coerceAtMost(h * 0.42f)
                if (bh >= 1f) {
                    canvas.drawLine(x, baseY - bh, x, baseY, waveUp)
                    canvas.drawLine(x, baseY + 0.5f, x, baseY + bh * 0.32f, waveDown)
                }
            }
            // 7) 长按驾驶模式进度条（底部流光）
            if (progress > 0f) {
                val pw = w * progress.coerceIn(0f, 1f)
                progressPaint.shader = LinearGradient(0f, 0f, pw, 0f,
                    intArrayOf(accent2 and 0x00FFFFFF or 0x99000000.toInt(), accent2, accent),
                    null, Shader.TileMode.CLAMP)
                canvas.drawRoundRect(
                    RectF(0f, h - progressH, pw, h), progressH / 2f, progressH / 2f, progressPaint)
            }
        }

        override fun setAlpha(alpha: Int) {
            glass.alpha = alpha; sheen.alpha = alpha; iridescent.alpha = alpha
            glowWide.alpha = alpha; hairline.alpha = alpha; waveUp.alpha = alpha
            waveDown.alpha = alpha; corner.alpha = alpha; progressPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {}
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun buildOverlayView(ctx: Context): android.view.View =
        android.view.View(ctx).apply { background = VoiceOverlayDrawable(ctx) }

    /** 右侧可点击热区：透明胶囊 + 状态图标，承担点按说话 / 长按驾驶模式。 */
    private fun buildHotView(ctx: Context): TextView = TextView(ctx).apply {
        text = "🎤"
        textSize = 16f
        setTextColor(Color.parseColor("#E6FFFFFF"))
        gravity = Gravity.CENTER
        isClickable = true
        isLongClickable = false
        cancelLongPressSwipeDp = dp(ctx, 12)
        background = GradientDrawable().apply {
            cornerRadius = dp(ctx, 12).toFloat()
            setColor(Color.parseColor("#24152228"))
            setStroke(dp(ctx, 1), Color.parseColor("#4E6EE7B7"))
        }
        setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downAtMs = SystemClock.elapsedRealtime()
                    downX = ev.rawX
                    downY = ev.rawY
                    longPressFired = false
                    main.removeCallbacks(longPressTick)
                    main.postDelayed(longPressTick, 30L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(ev.rawX - downX) > cancelLongPressSwipeDp ||
                        abs(ev.rawY - downY) > cancelLongPressSwipeDp
                    ) cancelLongPressVisual()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    cancelLongPressVisual()
                    if (!longPressFired) onBubbleClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    cancelLongPressVisual()
                    true
                }
                else -> false
            }
        }
    }

    private fun onLongPressTick() {
        try {
            if (hotView == null) return
            val elapsed = SystemClock.elapsedRealtime() - downAtMs
            val p = (elapsed.toFloat() / LONG_PRESS_MS).coerceIn(0f, 1f)
            (overlayView?.background as? VoiceOverlayDrawable)?.let {
                it.progress = p
                it.invalidateSelf()
            }
            if (p >= 1f) {
                longPressFired = true
                onLongPress()
            } else {
                main.postDelayed(longPressTick, 30L)
            }
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "onLongPressTick FAILED: ${e.message}", force = true)
        }
    }

    private fun cancelLongPressVisual() {
        main.removeCallbacks(longPressTick)
        (overlayView?.background as? VoiceOverlayDrawable)?.let {
            it.progress = 0f
            it.invalidateSelf()
        }
    }

    private fun onLongPress() {
        val ctx = appCtx ?: return
        try {
            DriveModeController.vibrate(ctx, 35L)
            val wasDrive = DriveModeController.isDriveMode()
            ExternalLogger.log(
                TAG,
                "long press >=${LONG_PRESS_MS}ms -> toggle drive mode stage=$stage current=$wasDrive",
                force = true
            )
            if (stage == 1) {
                // 录音中：先结束本轮录音并发送，回填/发送完成后再切换驾驶模式
                pendingDriveToggle = true
                finishVoiceAndSend(ctx, auto = true)
            } else {
                DriveModeController.toggleDriveMode(ctx)
                refreshAppearance()
                main.postDelayed({ showNotice() }, 120L)
                // v8.69/v8.90: 长按开启驾驶模式时，询问窗或 AI 对话窗若已在输入态即自动开语音
                if (!wasDrive && DriveModeController.isDriveMode() &&
                    (PendingStickyBar.isShown() || (showing && imeInfo() != null))
                ) {
                    autoStartVoice(ctx)
                }
            }
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "onLongPress FAILED: ${e.message}", force = true)
        }
    }

    private fun showNotice() {
        val text = if (DriveModeController.isDriveMode())
            "🚗 已进入驾驶模式：自动朗读 + 自动语音输入"
        else "🚗 已退出驾驶模式，恢复原朗读设置"
        // v8.69: 统一用顶部 toast，绝不覆写询问窗 questionView（否则会顶掉问题文本/TTS 内容）
        try {
            appCtx?.let { ru.queuejw.lumetro.utils.FloatToast.show(it, text, android.widget.Toast.LENGTH_SHORT) }
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "showNotice FAILED: ${e.message}", force = true)
        }
    }

    private fun overlayParams(
        ctx: Context, x: Int, y: Int, width: Int, height: Int, touchable: Boolean
    ): WindowManager.LayoutParams {
        val type = when {
            usingA11yOverlay && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1 ->
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ->
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> WindowManager.LayoutParams.TYPE_PHONE
        }
        val flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        return WindowManager.LayoutParams(
            width.coerceAtLeast(1), height.coerceAtLeast(1), type, flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                title = if (touchable) "LUMETRO_VOICE_HOT" else "LUMETRO_VOICE_GLOW"
            }
        }
    }

    /** 无宿主矩形时用键盘上沿推算输入条区域，保证 AI 窗/询问窗都有长方形覆盖。 */
    private fun fallbackInputRect(ctx: Context, info: ImeInfo): Rect {
        val barH = dp(ctx, 62)
        return Rect(0, (info.top - barH).coerceAtLeast(0), ctx.resources.displayMetrics.widthPixels, info.top)
    }

    /** 400ms 单一轮询链：按宿主输入框矩形同步半透明光条 + 右侧热区。 */
    private fun syncPosition() {
        try {
            val beatNow = SystemClock.elapsedRealtime()
            if (beatNow - lastBeatMs >= 2_000L) {
                lastBeatMs = beatNow
                ExternalLogger.beat()
            }
            monitorRecording()
            // v8.90: 视觉层隐藏但语音判停仍在执行时保持单轮询链，确保自动发送不丢失
            if (!showing) {
                if (monitorActive) schedulePoll(250L)
                return
            }
            val ctx = appCtx ?: return
            val w = wm ?: return
            val ov = overlayView ?: return
            val ovLp = overlayLp ?: return
            val hv = hotView ?: return
            val hvLp = hotLp ?: return
            val info = imeInfo()
            val nowLog = SystemClock.elapsedRealtime()
            val srcKey = info?.source.orEmpty()
            if (srcKey.isNotEmpty() && lastImeSourceKey.isNotEmpty() && srcKey != lastImeSourceKey &&
                DriveModeController.isDriveMode() && stage == 0 && !ending &&
                nowLog - lastImeSourceSwitchMs >= 2000L
            ) {
                lastImeSourceSwitchMs = nowLog
                appCtx?.let {
                    ExternalLogger.log(TAG, "ime source changed -> drive voice re-arm src=$srcKey", force = true)
                    autoStartVoice(it)
                }
            }
            if (srcKey.isNotEmpty()) lastImeSourceKey = srcKey
            val sig = info?.let { "${it.source}:${it.top}:${it.height}" } ?: "none"
            if (sig != lastImeSig && nowLog - lastImeLogMs >= 300L) {
                lastImeSig = sig
                lastImeLogMs = nowLog
                ExternalLogger.log(
                    TAG,
                    "ime info src=${info?.source ?: "none"} top=${info?.top ?: -1} h=${info?.height ?: 0}",
                    force = true
                )
            }
            if (info == null) {
                // 键盘尚未弹起时先留驻轮询（focusAndShowKeyboard 有 0/320/700ms 三次重试）；
                // 曾经出现键盘后又收起，或连续 10s 无键盘，才移除光条。
                if (everImeSeen || ++noImePolls > 25) {
                    hideBubbleOnly()
                    return
                }
                schedulePoll()
                return
            }
            everImeSeen = true
            noImePolls = 0
            // v8.90: 先请求刷新（WebView 为异步 JS 桥），再读取本轮已回传的真实矩形
            host?.refreshInputRect()
            var rect = host?.inputRect()
            if (rect == null || rect.width() <= 0 || rect.height() <= 0) {
                // 宿主矩形未就绪时先用键盘上沿兜底，但只等 800ms，避免用旧 fallback 覆盖真实矩形
                if (rectMissingSinceMs == 0L) rectMissingSinceMs = nowLog
                rect = if (nowLog - rectMissingSinceMs >= 800L) fallbackInputRect(ctx, info) else null
            } else {
                rectMissingSinceMs = 0L
            }
            if (rect == null || rect.width() <= 0 || rect.height() <= 0) {
                schedulePoll(200L)
                return
            }
            // v8.90: 热区优先取宿主提供的精确矩形（WebView 输入行右侧，避开发送按钮）
            val hotW = minOf(dp(ctx, 82), (rect.width() * 0.30f).toInt().coerceAtLeast(dp(ctx, 48)))
            val hot = host?.hotRect()?.takeIf { it.width() > 0 && it.height() > 0 }
                ?: Rect(rect.right - hotW, rect.top, rect.right, rect.bottom)
            hot.intersect(rect)
            if (hot.width() <= 0 || hot.height() <= 0) {
                schedulePoll(200L)
                return
            }
            if (ovLp.x != rect.left || ovLp.y != rect.top ||
                ovLp.width != rect.width() || ovLp.height != rect.height()
            ) {
                ovLp.x = rect.left; ovLp.y = rect.top
                ovLp.width = rect.width(); ovLp.height = rect.height()
                try { w.updateViewLayout(ov, ovLp) } catch (_: Throwable) {}
            }
            if (hvLp.x != hot.left || hvLp.y != hot.top ||
                hvLp.width != hot.width() || hvLp.height != hot.height()
            ) {
                hvLp.x = hot.left; hvLp.y = hot.top
                hvLp.width = hot.width(); hvLp.height = hot.height()
                try { w.updateViewLayout(hv, hvLp) } catch (_: Throwable) {}
            }
            val rectSig = "${rect.left},${rect.top},${rect.width()},${rect.height()}" +
                "/hot=${hot.left},${hot.top},${hot.width()},${hot.height()}"
            if (rectSig != lastRectSig) {
                lastRectSig = rectSig
                lastLoggedY = rect.top
                ExternalLogger.log(
                    TAG,
                    "voice overlay rect=$rectSig host=${host?.javaClass?.simpleName ?: "-"} imeTop=${info.top}",
                    force = true
                )
            }
            schedulePoll(250L)
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "syncPosition FAILED: ${e.message}", force = true)
            schedulePoll(600L)
        }
    }

    private fun resetRecordingMonitor() {
        recordStartMs = 0L
        lastSeenText = ""
        lastTextChangeMs = 0L
        textChangedSinceStart = false
        ending = false
    }

    /**
     * v8.73 文本端点判停（社区 VAD 的 UI 等价物）：
     * 微信键盘实时回填 EditText，因此直接以「输入框文字不再增长」作为 SPEECH_END 证据。
     * ① 末尾出现句末标点 → 静默 1.0s(驾驶)/1.2s(普通) 即结束；
     * ② 无标点但已有文字 → 静默 2.2s(驾驶)/2.6s(普通) 兜底；
     * ③ 期间来新文字自动重置计时；④ 独立看门狗 15s/20s 硬上限兜底。
     * 全程零无障碍节点树遍历，避免 v8.70/v8.71 的 native/Binder 重启。
     */
    private fun monitorRecording() {
        try {
            val ctx = appCtx ?: return
            // v8.90: 判停与自动发送不再依赖浮层 showing，长按/快捷键启动的语音会话都能闭环
            if (!monitorActive || stage != 1 || ending) return
            val now = SystemClock.elapsedRealtime()
            val text = currentText()
            if (text != lastSeenText) {
                lastSeenText = text
                lastTextChangeMs = now
                textChangedSinceStart = true
                ExternalLogger.log(TAG, "voice-text len=${text.length} tail=${text.takeLast(24)}", force = true)
            }
            if (!textChangedSinceStart || text.isBlank() || now - recordStartMs < MIN_TEXT_END_MS) return
            val quietMs = now - lastTextChangeMs
            val tail = text.trimEnd().takeLast(1)
            val hasEndPunct = tail.isNotEmpty() && tail[0] in SENTENCE_END_PUNCT
            val threshold = if (hasEndPunct) {
                if (DriveModeController.isDriveMode()) PUNCT_SILENCE_DRIVE_MS else PUNCT_SILENCE_NORMAL_MS
            } else {
                if (DriveModeController.isDriveMode()) PLAIN_SILENCE_DRIVE_MS else PLAIN_SILENCE_NORMAL_MS
            }
            if (quietMs >= threshold) {
                ExternalLogger.log(
                    TAG,
                    "auto-end reason=text-${if (hasEndPunct) "punct" else "plain"}-silence " +
                        "quiet=${quietMs}ms threshold=${threshold}ms len=${text.length}",
                    force = true
                )
                finishVoiceAndSend(ctx, auto = true)
            }
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "monitorRecording FAILED: ${e.message}", force = true)
        }
    }

    private fun imeBounds(): Rect? {
        val svc = SidebarAccessibilityService.active() ?: return null
        var win: AccessibilityWindowInfo? = null
        return try {
            win = svc.windows?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                ?: return null
            val r = Rect()
            win!!.getBoundsInScreen(r)
            if (r.width() <= 0 || r.height() <= 0) null else r
        } catch (_: Throwable) { null } finally {
            try { win?.recycle() } catch (_: Throwable) {}
        }
    }

    private fun renderIcon() {
        try {
            val v = hotView ?: return
            val drive = DriveModeController.isDriveMode()
            v.text = when {
                drive && stage == 1 -> "🚗 聆听中"
                drive -> "🚗 点我说话"
                stage == 0 -> "🎤"
                else -> "🔴 结束发送"
            }
            v.textSize = if (drive) 11f else 15f
            (overlayView?.background as? VoiceOverlayDrawable)?.setAppearance(drive, stage == 1)
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "renderIcon FAILED: ${e.message}", force = true)
        }
    }

    private fun currentText(): String = host?.currentText() ?: PendingStickyBar.currentInputText()

    private fun submitText(ctx: Context, text: String) {
        // v8.78: 微信键盘回填常带上一轮残留的句首标点（16:22 实证「。先从搜索框搜音乐」），
        // 提交前本地规整前导标点/空白，不增加 token、不改模型前缀/缓存。
        val clean = text.trimStart('。', '，', '、', '；', '：', '！', '？', ' ', '\n', '\r')
        if (clean.isBlank()) return
        val now = SystemClock.elapsedRealtime()
        if (clean == lastSubmitText && now - lastSubmitMs < DEDUPE_MS) {
            ExternalLogger.log(TAG, "submit deduped len=${clean.length}", force = true)
            return
        }
        lastSubmitText = clean
        lastSubmitMs = now
        host?.clearText()
        val h = host
        if (h != null) h.submit(clean) else PendingStickyBar.submitCurrent(ctx)
    }

    private fun onBubbleClick() {
        try {
            val ctx = appCtx ?: return
            // v8.71: 反馈包实证同一次操作触发 3 次 bubble click + 3 次 dispatchGesture，
            // 形成手势风暴并紧接进程重启；录音结束中或 700ms 内重复点击直接忽略。
            val now = SystemClock.elapsedRealtime()
            if (ending) {
                ExternalLogger.log(TAG, "bubble click ignored: ending", force = true)
                return
            }
            if (now - lastClickMs < 700L) {
                ExternalLogger.log(TAG, "bubble click ignored: debounce ${now - lastClickMs}ms", force = true)
                return
            }
            lastClickMs = now
            ExternalLogger.log(TAG, "bubble click stage=$stage mode=$mode", force = true)
            if (stage == 0) startVoiceByShortcut(ctx)
            else finishVoiceAndSend(ctx)
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "onBubbleClick FAILED: ${e.message}", force = true)
        }
    }

    // v8.74: 微信键盘粘贴/候选条占住快捷栏时，点一次删除键会清掉该条并露出「语音输入」。
    @Volatile private var shortcutResetting = false
    private var shortcutResetAttempt = 0
    private var shortcutResetAuto = false
    private var shortcutResetCtx: Context? = null
    private val shortcutResetNext = Runnable { onShortcutResetCheck() }

    /** 点 1：短点击输入法快捷栏「语音输入」按钮；被粘贴条挡住时先点一次删除键复位。 */
    private fun startVoiceByShortcut(ctx: Context, auto: Boolean = false) {
        try {
            if (shortcutResetting) {
                ExternalLogger.log(TAG, "startVoiceByShortcut ignored: shortcut resetting", force = true)
                return
            }
            val r = findVoiceShortcut()
            if (r != null) {
                launchVoiceByShortcut(ctx, r, auto)
                return
            }
            val beforeLen = currentText().length
            ExternalLogger.log(
                TAG,
                "voice shortcut NOT FOUND; try delete-key reset auto=$auto inputLen=$beforeLen",
                force = true
            )
            // v8.76: 微信键盘把上一轮语音上屏词留在粘贴/候选条占住快捷栏时，输入框往往
            // 仍有残留文字。按真机实证先点一次删除键即可收起粘贴条露出「语音输入」，
            // 不再要求输入框为空；最多 2 次、每次仅删 1 字符，有界且可核对。
            shortcutResetting = true
            shortcutResetAttempt = 0
            shortcutResetAuto = auto
            shortcutResetCtx = ctx.applicationContext
            tapDeleteKeyForShortcut()
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "startVoiceByShortcut FAILED: ${e.message}", force = true)
            stage = 0
            ending = false
            monitorActive = false
            renderIcon()
        }
    }

    private fun tapDeleteKeyForShortcut() {
        val ctx = shortcutResetCtx
        if (ctx == null || !shortcutResetting) {
            appCtx?.let { onShortcutMissing(it, shortcutResetAuto) }
            return
        }
        val del = findDeleteKey()
        if (del == null) {
            ExternalLogger.log(
                TAG,
                "delete-key NOT FOUND for shortcut reset attempt=${shortcutResetAttempt + 1}",
                force = true
            )
            shortcutResetting = false
            onShortcutMissing(ctx, shortcutResetAuto)
            return
        }
        val cx = (del.left + del.right) / 2f
        val cy = (del.top + del.bottom) / 2f
        ExternalLogger.log(
            TAG,
            "shortcut reset: tap delete key attempt=${shortcutResetAttempt + 1} rect=$del at=$cx,$cy",
            force = true
        )
        val ok = tapAt(cx, cy, 90L)
        if (!ok) ExternalLogger.log(TAG, "shortcut reset: delete gesture failed", force = true)
        main.removeCallbacks(shortcutResetNext)
        main.postDelayed(shortcutResetNext, 550L)
    }

    private fun onShortcutResetCheck() {
        val ctx = shortcutResetCtx ?: appCtx
        val auto = shortcutResetAuto
        try {
            val r = findVoiceShortcut()
            if (r != null) {
                ExternalLogger.log(TAG, "shortcut reset OK after delete key -> bounds=$r", force = true)
                shortcutResetting = false
                if (ctx != null) launchVoiceByShortcut(ctx, r, auto)
                return
            }
            shortcutResetAttempt++
            ExternalLogger.log(
                TAG,
                "shortcut still missing after delete key attempt=$shortcutResetAttempt inputLen=${currentText().length}",
                force = true
            )
            if (shortcutResetAttempt < 2 && (showing || monitorActive)) {
                tapDeleteKeyForShortcut()
            } else {
                shortcutResetting = false
                if (ctx != null) onShortcutMissing(ctx, auto)
            }
        } catch (e: Throwable) {
            shortcutResetting = false
            ExternalLogger.log(TAG, "onShortcutResetCheck FAILED: ${e.message}", force = true)
            if (ctx != null) onShortcutMissing(ctx, auto)
        }
    }

    private fun onShortcutMissing(ctx: Context, auto: Boolean) {
        ExternalLogger.log(TAG, "voice shortcut NOT FOUND; dump=see next line auto=$auto", force = true)
        dumpImeNodes("shortcut-miss")
        if (ctx == appCtx || ctx == appCtx?.applicationContext) {
            ru.queuejw.lumetro.utils.FloatToast.show(
                ctx, "未找到输入法快捷栏「语音输入」按钮，请看反馈包 KeyboardVoice 节点转储",
                android.widget.Toast.LENGTH_SHORT
            )
        }
    }

    private fun launchVoiceByShortcut(ctx: Context, r: Rect, auto: Boolean) {
        val cx = (r.left + r.right) / 2f
        val cy = (r.top + r.bottom) / 2f
        ExternalLogger.log(TAG, "voiceShortcut bounds=$r auto=$auto", force = true)
        ExternalLogger.beat()
        // v8.71: 不再失败重试注入手势，避免与后续判停手势叠加冲击 InputDispatcher。
        val ok = tapAt(cx, cy, 90L)
        if (!ok) ExternalLogger.log(TAG, "shortcut gesture failed (no retry)", force = true)
        stage = 1
        ending = false
        monitorActive = true
        recordStartMs = SystemClock.elapsedRealtime()
        lastSeenText = currentText()
        lastTextChangeMs = recordStartMs
        textChangedSinceStart = false
        renderIcon()
    }

    /** 点 2（或自动判停）：轻触整个键盘区域结束语音输入，回填后直接发送。 */
    private fun finishVoiceAndSend(ctx: Context, auto: Boolean = false) {
        try {
            if (ending) {
                ExternalLogger.log(TAG, "finishVoice ignored: already ending", force = true)
                return
            }
            val ime = imeBounds()
            if (ime == null) {
                // v8.90: 键盘已收起但输入框仍有识别文字时直接自动提交，不丢本轮语音
                val typed = currentText()
                ExternalLogger.log(TAG, "finishVoice: IME gone inputLen=${typed.length}", force = true)
                if (typed.isNotBlank()) submitText(ctx, typed)
                stage = 0
                ending = false
                monitorActive = false
                renderIcon()
                finishPendingDriveToggle()
                return
            }
            ending = true
            // v8.72: 不再遍历 IME 节点找「轻触编辑」，直接点键盘主体（第一轮已实证
            // via=ime-body 成功回填「返回B站首页」并自动发送），彻底零录音态节点遍历。
            val r = ime
            val cx = (r.left + r.right) / 2f
            val cy = r.top + r.height() * 0.45f
            ExternalLogger.log(
                TAG,
                "finishVoice auto=$auto tap keyboard via=ime-body rect=$r at=$cx,$cy",
                force = true
            )
            val ok = tapAt(cx, cy, 90L)
            if (!ok) ExternalLogger.log(TAG, "finishVoice gesture failed (no retry)", force = true)
            main.removeCallbacks(checkFilled)
            main.postDelayed(checkFilled, 650L)
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "finishVoiceAndSend FAILED: ${e.message}", force = true)
            stage = 0
            ending = false
            monitorActive = false
            renderIcon()
            finishPendingDriveToggle()
        }
    }

    private fun finishPendingDriveToggle() {
        if (!pendingDriveToggle) return
        pendingDriveToggle = false
        try {
            DriveModeController.toggleDriveMode(appCtx ?: return)
            refreshAppearance()
            main.postDelayed({ showNotice() }, 120L)
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "finishPendingDriveToggle FAILED: ${e.message}", force = true)
        }
    }

    private val checkFilled = Runnable {
        try {
            // v8.90: 视觉层隐藏也必须完成回填检测与自动发送
            if (stage != 1) return@Runnable
            val text = currentText()
            ExternalLogger.log(TAG, "after-end-voice inputLen=${text.length} q=${text.take(60)}", force = true)
            if (text.isNotBlank()) {
                ExternalLogger.log(TAG, "voice auto-send len=${text.length}", force = true)
                submitText(appCtx ?: return@Runnable, text)
                stage = 0
                ending = false
                monitorActive = false
                renderIcon()
                finishPendingDriveToggle()
            } else {
                // 回填可能稍慢，再给一次机会；仍为空则转储节点便于诊断。
                main.postDelayed({
                    try {
                        if (stage != 1) return@postDelayed
                        val late = currentText()
                        ExternalLogger.log(TAG, "after-end-voice late inputLen=${late.length}", force = true)
                        if (late.isNotBlank()) {
                            ExternalLogger.log(TAG, "voice auto-send late len=${late.length}", force = true)
                            submitText(appCtx ?: return@postDelayed, late)
                        } else {
                            dumpImeNodes("no-text")
                            appCtx?.let {
                                ru.queuejw.lumetro.utils.FloatToast.show(
                                    it, "未识别到文字，请确认微信键盘「语音输入」已启动",
                                    android.widget.Toast.LENGTH_SHORT
                                )
                            }
                        }
                        stage = 0
                        ending = false
                        monitorActive = false
                        renderIcon()
                        finishPendingDriveToggle()
                    } catch (e: Throwable) {
                        ExternalLogger.log(TAG, "checkFilled late FAILED: ${e.message}", force = true)
                        stage = 0
                        ending = false
                        monitorActive = false
                        renderIcon()
                    }
                }, 900L)
            }
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "checkFilled FAILED: ${e.message}", force = true)
            stage = 0
            ending = false
            monitorActive = false
            renderIcon()
        }
    }

    /** 找快捷栏「语音输入」按钮：只返回坐标，所有 AccessibilityNodeInfo/WindowInfo 立即 recycle。 */
    private fun findVoiceShortcut(): Rect? {
        return try {
            val svc = SidebarAccessibilityService.active() ?: return null
            var win: AccessibilityWindowInfo? = null
            try {
                win = svc.windows?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                    ?: return null
                val root = win!!.root ?: return null
                val ime = imeBounds() ?: return null
                val ctx = appCtx ?: return null
            val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
            var best: Rect? = null
            var bestScore = Int.MAX_VALUE
            var visited = 0
            while (queue.isNotEmpty() && visited++ < 120) {
                val n = queue.removeFirst()
                try {
                    val txt = n.text?.toString().orEmpty()
                    val desc = n.contentDescription?.toString().orEmpty()
                    val label = "$txt|$desc"
                    val r = Rect(); n.getBoundsInScreen(r)
                    val hit = label.contains("语音输入") ||
                        (label.contains("语音") && (label.contains("快捷") || label.contains("输入") || label.contains("voice"))) ||
                        (r.top - ime.top < dp(ctx, 110) &&
                            (label.contains("麦克风") || label.contains("话筒") || label.contains("mic")))
                    if (hit && r.width() >= 48 && r.height() >= 28 && r.width() <= ime.width() * 0.6) {
                        val score = r.top - ime.top + if (txt.contains("语音输入")) -1000 else 0
                        if (score < bestScore) {
                            bestScore = score
                            best = r
                        }
                    }
                    val cnt = n.childCount
                    for (i in 0 until cnt) n.getChild(i)?.let { queue.add(it) }
                } finally {
                    try { n.recycle() } catch (_: Throwable) {}
                }
            }
            best
        } finally {
            try { win?.recycle() } catch (_: Throwable) {}
        }
    } catch (e: Throwable) {
        ExternalLogger.log(TAG, "findVoiceShortcut FAILED: ${e.message}", force = true)
        null
    }
    }

    /**
     * v8.74: 找输入法删除/退格键。优先明确文案/描述（删除、退格、delete、backspace），
     * 其次带 ACTION_DELETE(4096) 且位于键盘区、尺寸合理的节点，评分偏向右侧主键区。
     * 只返回 Rect?，所有节点与窗口立即 recycle()，访问上限 240。
     */
    private fun findDeleteKey(): Rect? {
        return try {
            val svc = SidebarAccessibilityService.active() ?: return null
            var win: AccessibilityWindowInfo? = null
            try {
                win = svc.windows?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                    ?: return null
                val root = win!!.root ?: return null
                val ime = imeBounds() ?: return null
                val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
                var best: Rect? = null
                var bestScore = Int.MIN_VALUE
                var visited = 0
                while (queue.isNotEmpty() && visited++ < 240) {
                    val n = queue.removeFirst()
                    try {
                        val label = "${n.text?.toString().orEmpty()}|${n.contentDescription?.toString().orEmpty()}"
                            .lowercase()
                        val named = label.contains("删除") || label.contains("退格") ||
                            label.contains("delete") || label.contains("backspace")
                        val hasDeleteAction = n.actionList?.any { it.id == 4096 } == true
                        val r = Rect()
                        n.getBoundsInScreen(r)
                        val inKeyboard = r.top >= ime.top &&
                            r.width() in 50..320 && r.height() in 50..420
                        if (inKeyboard && (named || hasDeleteAction)) {
                            val score = (if (named) 1000 else 0) +
                                (if (hasDeleteAction) 400 else 0) + r.left
                            if (score > bestScore) {
                                bestScore = score
                                best = r
                                ExternalLogger.log(
                                    TAG,
                                    "delete-key candidate named=$named act4096=$hasDeleteAction r=$r",
                                    force = true
                                )
                            }
                        }
                        val cnt = n.childCount
                        for (i in 0 until cnt) n.getChild(i)?.let { queue.add(it) }
                    } finally {
                        try { n.recycle() } catch (_: Throwable) {}
                    }
                }
                best
            } finally {
                try { win?.recycle() } catch (_: Throwable) {}
            }
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "findDeleteKey FAILED: ${e.message}", force = true)
            null
        }
    }

    /** 录音态键盘主体「轻触编辑」节点；只返回坐标，所有节点立即 recycle。 */
    private fun findTouchToEditNode(): Rect? {
        return try {
            val svc = SidebarAccessibilityService.active() ?: return null
            var win: AccessibilityWindowInfo? = null
            try {
                win = svc.windows?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                    ?: return null
                val root = win!!.root ?: return null
                val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
                var visited = 0
                while (queue.isNotEmpty() && visited++ < 120) {
                    val n = queue.removeFirst()
                    try {
                        val label = "${n.text?.toString().orEmpty()}|${n.contentDescription?.toString().orEmpty()}"
                        val r = Rect(); n.getBoundsInScreen(r)
                        if (label.contains("轻触编辑") || label.contains("点击结束") || label.contains("停止语音")) {
                            return r
                        }
                        val cnt = n.childCount
                        for (i in 0 until cnt) n.getChild(i)?.let { queue.add(it) }
                    } finally {
                        try { n.recycle() } catch (_: Throwable) {}
                    }
                }
                null
            } finally {
                try { win?.recycle() } catch (_: Throwable) {}
            }
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "findTouchToEditNode FAILED: ${e.message}", force = true)
            null
        }
    }

    /** 转储 INPUT_METHOD 窗口前 30 个可见节点；每行带 TAG 保证完整进入反馈包，节点全部 recycle。 */
    private fun dumpImeNodes(reason: String) {
        val svc = SidebarAccessibilityService.active() ?: return
        var win: AccessibilityWindowInfo? = null
        try {
            win = svc.windows?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } ?: return
            val root = win!!.root ?: return
            val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
            val lines = mutableListOf<String>()
            var visited = 0
            while (queue.isNotEmpty() && lines.size < 30 && visited++ < 120) {
                val n = queue.removeFirst()
                try {
                    val txt = n.text?.toString().orEmpty()
                    val desc = n.contentDescription?.toString().orEmpty()
                    val r = Rect(); n.getBoundsInScreen(r)
                    if (txt.isNotBlank() || desc.isNotBlank() || n.isClickable || n.isLongClickable) {
                        val acts = n.actionList?.map { it.id }?.joinToString(",").orEmpty()
                        lines.add("IME[${lines.size}] t=$txt d=$desc r=$r click=${n.isClickable} long=${n.isLongClickable} acts=$acts")
                    }
                    val cnt = n.childCount
                    for (i in 0 until cnt) n.getChild(i)?.let { queue.add(it) }
                } finally {
                    try { n.recycle() } catch (_: Throwable) {}
                }
            }
            ExternalLogger.log(TAG, "IME dump reason=$reason lines=${lines.size}", force = true)
            lines.forEach { ExternalLogger.log(TAG, it.take(220), force = true) }
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "IME dump FAILED: ${e.message}", force = true)
        } finally {
            try { win?.recycle() } catch (_: Throwable) {}
        }
    }

    @SuppressLint("MissingPermission")
    private fun tapAt(x: Float, y: Float, durationMs: Long): Boolean {
        val svc = SidebarAccessibilityService.active() ?: return false
        return try {
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
            val desc = GestureDescription.Builder().addStroke(stroke).build()
            val ok = svc.dispatchGesture(desc, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    try { ExternalLogger.log(TAG, "tap gesture completed", force = true) } catch (_: Throwable) {}
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    try { ExternalLogger.log(TAG, "tap gesture CANCELLED", force = true) } catch (_: Throwable) {}
                }
            }, null)
            ExternalLogger.log(TAG, "dispatchGesture ok=$ok at=$x,$y dur=$durationMs", force = true)
            ok
        } catch (e: Throwable) {
            ExternalLogger.log(TAG, "dispatchGesture FAILED: ${e.message}", force = true)
            false
        }
    }
}
