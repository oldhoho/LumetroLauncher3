package ru.queuejw.lumetro.components.core.ai

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.view.animation.DecelerateInterpolator
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import ru.queuejw.lumetro.ai.AiConsoleClient
import ru.queuejw.lumetro.components.freeform.WorkbenchSettings
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger

/**
 * v158: AI 运行时的过程日志悬浮层。
 *
 * 独立于工作台(WorkbenchOverlay)生命周期：由无障碍服务持有。
 * 服务与 AiConsoleClient 同为默认进程，直接 addListener 读快照驱动显隐，
 * 不经广播。窗口类型 TYPE_ACCESSIBILITY_OVERLAY，与工作台同级、后添加
 * 覆盖其上；gravity BOTTOM 贴底并向上展开一大块，盖住工作台并留出日志空间。
 * 点击悬浮层同进程直接调 AiConsoleClient.stopJob 停止任务。
 */
class AiLogOverlay(private val service: AccessibilityService) {

    companion object {
        private const val TAG = "AiLogOverlay"

        /** v6.6.1: 任务结束后完成态停留时长。v6.6.8: 用户要求缩短到 0.5 秒，避免遮挡工作台。 */
        private const val FINISH_VISIBLE_MS = 500L

        /** 当前存活的日志浮层实例（弱引用），供外部操作（跳 Web/控制台/设置）统一收起。 */
        private var activeRef: java.lang.ref.WeakReference<AiLogOverlay>? = null

        /** 收起当前日志浮层，若不存在则空操作。线程安全：切到主线程执行。
         *  v7.75: 挂起等待用户补充时常驻入口是唯一提示，瞬态收起入口一律不得误杀；
         *  只有用户点「点此回复」(clearPending) 或新任务 start / 服务销毁才真正收起。 */
        fun hideActive() {
            val overlay = activeRef?.get() ?: return
            if (AiConsoleClient.isPending()) {
                ExternalLogger.log(TAG, "hideActive skipped: pending_user sticky", force = true)
                return
            }
            overlay.main.post { overlay.hide() }
        }
    }

    init {
        activeRef = java.lang.ref.WeakReference(this)
    }

    private val wm = service.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    private var container: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var statusView: TextView? = null
    private var bodyView: TextView? = null
    private var scrollerView: ScrollView? = null
    // v8.59: 底部任务指示器美化——呼吸脉冲点 + 入场/状态动画（纯本地视图，零 token）
    private var pulseDot: View? = null
    private var pulseAnim: ValueAnimator? = null
    private var pulseColor = 0xFFFF7CFC00.toInt()

    /** v6.6.1: 上一帧的运行态，用于识别"刚结束"的边沿，空闲重复通知不再误弹完成态。 */
    private var wasRunning = false
    /** v6.6.1: 完成态是否正在展示。结束往往连发多帧 false，展示期间只刷新正文不再收起。 */
    private var finishShown = false
    /** v6.6.1: 结束边沿那一刻锁定的成败判定，后续帧刷新正文时不改图标，避免闪烁。 */
    private var finishFailed = false
    /** v6.6.1: 完成态自动收起的定时任务；新任务/主动收起时撤销。 */
    private var finishHideRunnable: Runnable? = null
    /** v7.73: 等待用户补充下一步指令的提问；非空时常驻显示，不自动收起。 */
    private var pendingPrompt = ""
    /** v7.75: 挂起常驻看门狗——窗口被任何外部路径移除时自动重挂，直到 pending 被清。 */
    private var pendingWatch: Runnable? = null

    /** 同进程监听器驱动：更新状态与日志。线程安全，切主线程操作窗口。 */
    fun onState(running: Boolean, statusText: String?, step: String?, process: String?, logText: String?,
                pending: String = "", stepNo: Int = 0) {
        main.post {
            // v7.76: 关键状态强制落盘（v7.36 后普通日志不落盘，导致反馈包无法区分
            // 「bridge 未置位」与「浮层被收起」）。force=true 纯本地零 token。
            ExternalLogger.log(TAG, "onState running=$running status=$statusText step=$step stepNo=$stepNo bodyLen=${process?.length ?: 0} pending=${pending.take(40)}", force = true)
            val st = statusText.orEmpty()
            val stp = step.orEmpty()
            val body = if (!process.isNullOrBlank()) process else logText.orEmpty()
            val pend = pending.orEmpty().trim()
            if (pend.isNotBlank()) {
                // v7.78: 顶层挂起常驻条（PendingStickyBar，TYPE_APPLICATION_OVERLAY）已接管时，
                // 无障碍层让位并收起运行层，避免贴底出现两条重叠；若顶层条因权限失败未挂上，
                // 仍走下方原有常驻兜底，保证至少有一条入口可见。
                // v8.49: 顶部询问窗口与贴底活动指示器不重叠；「暂停并询问」态下
                // 必须保留底部指示器，供用户再次点击执行强制停止。普通 slot/followup
                // 询问仍按 v7.78 委派收起，避免双条。
                if (ru.queuejw.lumetro.components.core.ai.PendingStickyBar.isShown()
                        && !AiConsoleClient.isPaused()) {
                    ExternalLogger.log(TAG, "pending delegated to PendingStickyBar", force = true)
                    hide()
                    return@post
                }
                // v7.73 分级确定性：确定部分已执行、缺关键槽位，常驻询问下一步，
                // 不进入完成态也不自动收起，等用户点此回复。
                cancelFinishHide()
                wasRunning = false
                finishShown = false
                pendingPrompt = pend
                show(st, stp, body, finishing = false, stepNo = stepNo)
                schedulePendingWatch()
                return@post
            }
            if (pendingPrompt.isNotBlank()) {
                cancelPendingWatch()
                pendingPrompt = ""
            }
            if (running) {
                // 新任务开始：撤销任何待执行的完成态收起，正常展示运行日志。
                cancelFinishHide()
                wasRunning = true
                finishShown = false
                show(st, stp, body, finishing = false, stepNo = stepNo)
                return@post
            }
            if (finishShown) {
                // 完成态展示期间的后续 false 帧（归档等触发）：只刷新正文到最终结果，
                // 成败图标与收起计时保持不变——绝不再 hide，否则又变成"闪一下就没"。
                show(st, stp, body, finishing = true, stepNo = stepNo)
                return@post
            }
            // running=false 且未在展示完成态，有两类：(1) 刚从 true 跳到 false 的真实
            // 结束边沿；(2) 空闲期监听器被其他事件反复触发。只有 (1) 才展示完成态。
            if (!wasRunning) {
                // v7.76 末尾兜底：若 SSE step 被前端去重/闩锁漏掉导致的挂起未呈现，
                // 结束边沿从后端跨进程信号文件恢复常驻入口（纯本地零 token）。
                if (AiConsoleClient.restorePending(false)) {
                    val pend = AiConsoleClient.logSnapshot().split("\u0001", limit = 5).getOrElse(4) { "" }
                    if (pend.isNotBlank()) {
                        pendingPrompt = pend
                        show("等待你的下一步指令", "", pend, finishing = false)
                        schedulePendingWatch()
                        return@post
                    }
                }
                hide()
                return@post
            }
            wasRunning = false
            finishShown = true
            finishFailed = looksFailed(body, stp)
            ExternalLogger.log(TAG, "finish edge locked failed=$finishFailed step=$stp bodyLen=${body.length}", force = true)
            show(st, stp, body, finishing = true, stepNo = stepNo)
            scheduleFinishHide()
        }
    }

    /** v6.6.1: 完成态停留 FINISH_VISIBLE_MS 后收起；重复调用先撤旧任务。 */
    private fun scheduleFinishHide() {
        finishHideRunnable?.let { main.removeCallbacks(it) }
        val r = Runnable {
            ExternalLogger.log(TAG, "finish state visible timeout -> hide", force = true)
            hide()
        }
        finishHideRunnable = r
        main.postDelayed(r, FINISH_VISIBLE_MS)
    }

    private fun cancelFinishHide() {
        finishHideRunnable?.let { main.removeCallbacks(it) }
        finishHideRunnable = null
    }

    /** v7.75: 挂起态常驻看门狗（1s 一次，纯本地零 token）。
     *  覆盖层可能被 Activity 跳转/窗口重建等路径移除，而任务已 end 不再有
     *  后续 SSE 事件驱动 onState；只要 webPending 仍在，就自动重挂常驻入口。 */
    private fun schedulePendingWatch() {
        if (pendingWatch != null) return
        val r = object : Runnable {
            override fun run() {
                if (!AiConsoleClient.isPending()) {
                    pendingWatch = null
                    return
                }
                if (pendingPrompt.isBlank()) {
                    pendingPrompt = AiConsoleClient.logSnapshot().split("\u0001", limit = 5).getOrElse(4) { "" }
                }
                val c = container
                if (c == null || c.parent == null) {
                    ExternalLogger.log(TAG, "pending watchdog: re-attach sticky overlay", force = true)
                    show("等待你的下一步指令", "", pendingPrompt, finishing = false)
                }
                main.postDelayed(this, 1000L)
            }
        }
        pendingWatch = r
        main.postDelayed(r, 1000L)
    }

    private fun cancelPendingWatch() {
        pendingWatch?.let { main.removeCallbacks(it) }
        pendingWatch = null
    }

    fun release() {
        main.post {
            cancelFinishHide()
            hide()
        }
    }

    private fun show(statusText: String, step: String, log: String, finishing: Boolean = false,
                     stepNo: Int = 0) {
        val c = container ?: buildView().also { container = it }
        val head = statusView ?: return
        val body = bodyView ?: return

        if (pendingPrompt.isNotBlank()) {
            head.text = if (AiConsoleClient.isPaused()) "⏸ 已暂停\n↳ 再点强制停止"
                        else "❓ 等你补充\n↳ 点此回复"
        } else if (finishing) {
            // v6.6.1: 结束边沿不再直接 removeView。给出明确终态：成败在结束边沿锁定，
            // 后续帧只刷新正文不改图标。正文保留最近几行（通常含最终"回复 › …"或错误原因）。
            head.text = if (finishFailed) "❌ 任务未完成\n↳ 已记入失败记录" else "✅ 任务已完成\n↳ 结果见对话"
        } else {
            // v166/v7.76: 左侧图标随当前步骤类型切换，并附 a13n-go 风格的步骤进度
            // （#N = 已执行动作数，纯本地计数，零 token、不进模型字节）。
            val (icon, phase) = phaseIcon(step)
            head.text = buildString {
                append(icon).append(' ').append(phase)
                if (stepNo > 0) append(" #").append(stepNo)
                val s = flat(step)
                if (s.isNotBlank()) append("\n↳ " + s.take(30))
            }
        }
        // v163: 只显示最近 3 行，内容不超出 46dp 视口 → 内层垂直居中生效；
        // 同时始终露出最新日志，自动滚底兜底。
        val recent = if (log.isNotBlank()) {
            log.trimEnd().split("\n").takeLast(3).joinToString("\n")
        } else ""
        body.text = if (pendingPrompt.isNotBlank()) {
            flat(pendingPrompt).take(100)
        } else if (recent.isNotBlank()) recent else "等待日志…"
        scrollerView?.post { scrollerView?.fullScroll(View.FOCUS_DOWN) }

        // v8.59: 状态色驱动呼吸点（暂停琥珀 / 等待薄荷 / 失败珊瑚 / 运行荧光绿）
        pulseColor = when {
            pendingPrompt.isNotBlank() && AiConsoleClient.isPaused() -> 0xFFFF9EF01A.toInt()
            pendingPrompt.isNotBlank() -> 0xFFFF6EE7B7.toInt()
            finishing && finishFailed -> 0xFFFF6B6B.toInt()
            else -> 0xFFFF7CFC00.toInt()
        }
        applyPulseColor()
        val lp = buildParams()
        params = lp
        if (c.parent == null) {
            try {
                c.alpha = 0.45f
                c.translationY = dp(10).toFloat()
                wm.addView(c, lp)
                c.animate().alpha(1f).translationY(0f)
                    .setDuration(220).setInterpolator(DecelerateInterpolator()).start()
                startPulse()
                ExternalLogger.log(TAG, "addView OK h=${lp.height} x=${lp.x} y=${lp.y} gravity=${lp.gravity} w=${lp.width}", force = true)
            } catch (e: Exception) {
                ExternalLogger.log(TAG, "addView FAILED: ${e.message}")
            }
        } else {
            try {
                wm.updateViewLayout(c, lp)
                startPulse()
            } catch (e: Exception) {
                ExternalLogger.log(TAG, "updateViewLayout FAILED: ${e.message}")
            }
        }
    }

    /** 呼吸脉冲动画：运行中/暂停态持续，完成态收起后停止，不占用额外资源。 */
    private fun startPulse() {
        val dot = pulseDot ?: return
        if (pulseAnim?.isRunning == true) return
        val paused = AiConsoleClient.isPaused()
        val anim = ValueAnimator.ofFloat(0.35f, 1f, 0.35f).apply {
            duration = if (paused) 1600L else 1100L
            repeatCount = ValueAnimator.INFINITE
            interpolator = DecelerateInterpolator()
            addUpdateListener { v ->
                val a = v.animatedValue as Float
                dot.alpha = a
                dot.scaleX = 0.84f + 0.32f * a
                dot.scaleY = 0.84f + 0.32f * a
            }
        }
        pulseAnim = anim
        anim.start()
    }

    private fun stopPulse() {
        pulseAnim?.cancel()
        pulseAnim = null
        pulseDot?.alpha = 1f
        pulseDot?.scaleX = 1f
        pulseDot?.scaleY = 1f
    }

    private fun applyPulseColor() {
        (pulseDot?.background as? GradientDrawable)?.setColor(pulseColor)
        (container?.background as? GradientDrawable)?.setStroke(dp(1), (pulseColor and 0x00FFFFFF) or 0x33000000)
    }

    private fun hide() {
        cancelFinishHide()
        cancelPendingWatch()
        finishShown = false
        wasRunning = false
        pendingPrompt = ""
        stopPulse()
        val c = container ?: return
        c.animate().cancel()
        if (c.parent == null) return
        try {
            wm.removeViewImmediate(c)
            ExternalLogger.log(TAG, "removeView OK", force = true)
        } catch (e: Exception) {
            ExternalLogger.log(TAG, "removeView FAILED: ${e.message}")
        }
    }

    private fun buildView(): LinearLayout {
        // v8.59: 呼吸脉冲点——状态色由 show() 驱动，运行中/暂停态有生命感。
        val dot = View(service).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pulseColor)
            }
        }
        pulseDot = dot

        // v162: 左侧状态——固定窄宽 + 垂直居中 + 最多 2 行，46dp 高度内不裁半行。
        val head = TextView(service).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#FF7CFC00"))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.0f)
        }
        statusView = head

        // v163: 右侧日志——规整多行、紧凑行距。
        val body = TextView(service).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#FFD8D8D8"))
            typeface = Typeface.MONOSPACE
            setSingleLine(false)
            gravity = Gravity.CENTER_VERTICAL
            setLineSpacing(0f, 1.05f)
        }
        bodyView = body

        // v163: 内层容器垂直居中 + 外层 fillViewport：日志行数少时与左侧一样居中，
        // 行数多到超出视口时内层自然增高、ScrollView 仍可滚（show 只喂最近几行）。
        val centerBox = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(body, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val scroller = ScrollView(service).apply {
            isFillViewport = true
            addView(centerBox, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            setBackgroundResource(android.R.color.transparent)
        }
        scrollerView = scroller

        // v162: 横向布局——左侧固定宽状态栏 + 分隔线 + 右侧日志占满剩余高度。
        // 复用工作台那一条的高度，垂直居中对齐，不再向上展开盖住半屏。
        return LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            // v8.59: 圆角胶囊卡片 + 状态色描边，沿用原项目深色半透明风格
            background = GradientDrawable().apply {
                // v8.60: 圆角随条高自适应，36dp 低高度工作台也不会变成半圆胶囊
                cornerRadius = minOf(dp(14), heightPxForRadius() / 3).toFloat()
                setColor(Color.parseColor("#EE141618"))
                setStroke(dp(1), (pulseColor and 0x00FFFFFF) or 0x33000000)
            }
            setPadding(dp(12), dp(4), dp(12), dp(4))
            addView(dot, LinearLayout.LayoutParams(dp(7), dp(7)).apply {
                rightMargin = dp(8)
            })
            addView(head, LinearLayout.LayoutParams(dp(96), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                rightMargin = dp(10)
            })
            // 分隔线：1dp 竖线
            addView(View(service).apply { setBackgroundColor(Color.parseColor("#33FFFFFF")) },
                LinearLayout.LayoutParams(dp(1), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                    rightMargin = dp(10)
                })
            addView(scroller, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
            // v165: 点击=紧急刹车。真因：原生 HTTP 发 /api/chat/stop 未带凭证被后端
            // 401 拒绝（Web 侧 doStop 带 token+launchKey+cookie 才通）。改为首选经
            // WebView 静态引用直接 evaluateJavascript("doStop()")，走前端已验证链路；
            // native stopWebJob/stopJob 作兜底（万一 WebView 已销毁）。
            setOnClickListener {
                // v8.49: 运行中点击活动流程指示器=暂停任务并进入询问窗口（不再直接结束）。
                if (AiConsoleClient.isPaused()) {
                    // v8.49: 询问窗口出现后再次点击活动指示器=强制停止。
                    ExternalLogger.log(TAG, "clicked -> force stop from paused ask", force = true)
                    try {
                        ru.queuejw.lumetro.components.core.ai.PendingStickyBar.hide(service.applicationContext)
                    } catch (e: Exception) {
                        ExternalLogger.log(TAG, "hide pending bar FAILED: ${e.message}", force = true)
                    }
                } else if (pendingPrompt.isNotBlank()) {
                    // v7.79: 普通等待补充态点击=唤起内联问答条直接回复，不跳转 AI 窗、不打断进程。
                    ExternalLogger.log(TAG, "clicked -> pending_user reply: inline bar", force = true)
                    hide()
                    try {
                        if (AiConsoleClient.isPending()) {
                            ru.queuejw.lumetro.components.core.ai.PendingStickyBar.show(
                                service.applicationContext, AiConsoleClient.pendingQuestion(),
                                AiConsoleClient.pendingMode())
                        } else {
                            AiConsoleClient.restorePending()
                        }
                    } catch (e: Exception) {
                        ExternalLogger.log(TAG, "pending reply inline FAILED: ${e.message}", force = true)
                    }
                    return@setOnClickListener
                } else {
                    ExternalLogger.log(TAG, "clicked -> pause to ask (not stop)", force = true)
                    try { AiConsoleClient.pauseToAsk() } catch (e: Exception) {
                        ExternalLogger.log(TAG, "pauseToAsk FAILED: ${e.message}", force = true)
                    }
                    return@setOnClickListener
                }
                ExternalLogger.log(TAG, "clicked -> emergency brake (native latch first + front doStop + fallback)")
                // v6.6.3: 第一步同步闩住 native 运行态——不依赖 SSE end（doStop 故意不发），
                // 也不等 evaluateJavascript 回调。闩锁后所有迟到 observe 帧被 pushWebLog
                // 丢弃，浮层立即进入 ❌ 完成态并停留，不再"表面停了又复活"。
                try {
                    AiConsoleClient.latchEmergencyStop()
                } catch (e: Exception) {
                    ExternalLogger.log(TAG, "latchEmergencyStop FAILED: ${e.message}")
                }
                // 首选：经 WebView 直连前端 doStop（真正停后端 + 写失败归档）
                try {
                    ru.queuejw.lumetro.web.WebConsoleActivity.emergencyStop()
                } catch (e: Exception) {
                    ExternalLogger.log(TAG, "front doStop dispatch FAILED: ${e.message}")
                }
                // 兜底：原生 HTTP 链路，覆盖原生 AI 窗任务。
                try {
                    AiConsoleClient.stopJob { _, _ -> }
                } catch (e: Exception) {
                    ExternalLogger.log(TAG, "stopJob fallback FAILED: ${e.message}")
                }
                // 不再直接 hide()：由闩锁触发的 running=false → ❌ 完成态停留
                // FINISH_VISIBLE_MS 后自动收起；直接 hide 会让用户看不到终态、误以为没停。
            }
            // 不设 NOT_TOUCHABLE：图层区域内由自身消费点击(停止任务)，
            // 窗口 flag 已带 NOT_TOUCH_MODAL，区域外触摸仍穿透给下层。
        }
    }

    /** v8.60: 胶囊圆角与真实条高联动，避免与 buildParams 的高度计算分歧。 */
    private fun heightPxForRadius(): Int {
        val dm = wm.defaultDisplay.let { android.graphics.Point().also { p -> it.getSize(p) } }
        val workbenchPx = dp(WorkbenchSettings(service).height)
        return workbenchPx.coerceIn(dp(36), (dm.y * 0.22f).toInt())
    }

    private fun buildParams(): WindowManager.LayoutParams {
        val dm = wm.defaultDisplay.let {
            android.graphics.Point().also { p -> it.getSize(p) }
        }
        // v161: 只复用工作台那一条的高度，不再按九键面板/半屏展开。
        // 高度 = 工作台高度(默认 46dp)，贴底正好盖住工作台。
        val workbenchDp = WorkbenchSettings(service).height
        val workbenchPx = dp(workbenchDp)
        val heightPx = workbenchPx.coerceIn(dp(36), (dm.y * 0.22f).toInt())
        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
        }
        // v161: flag 组合与工作台保持一致(NO_LIMITS + WATCH_OUTSIDE_TOUCH)，
        // 确保悬浮层与工作台那一条完全重合、贴底对齐。gravity=BOTTOM + y=0。
        // v8.60: 修正 v8.59 的 y=-dp(4) 导致胶囊上移 4dp、底部露出工作台黑条错位；
        // 恢复 y=0 与工作台贴底重合，仅左右各留 8dp 让圆角胶囊完整可见。
        val lp = WindowManager.LayoutParams(
            dm.x - dp(16),
            heightPx,
            windowType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            x = dp(8)
            y = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                title = "AI_LOG_OVERLAY"
            }
        }
        ExternalLogger.log(TAG, "buildParams screen=${dm.x}x${dm.y} workbenchPx=$workbenchPx heightPx=$heightPx x=${lp.x} y=${lp.y}", force = true)
        return lp
    }

    /** v162: 压平换行/控制字符，避免文字在窄高里撑出半行。 */
    /**
     * 按当前步骤文本判定阶段图标。step 来自 webStep（SSE label 经 flatLog 去 emoji），
     * 形如 "decide · tap_text" / "do_tap" / "observe" / "appsearch" / "finish"。
     * 纯视图映射，零 token。
     */
    private fun phaseIcon(step: String): Pair<String, String> {
        val s = step.lowercase()
        return when {
            // v6.18: 预告态优先——"准备点击文字/思考中"尚未真正执行，绝不能显示
            // 成"点击中"，否则指示与动作错位。此分支须排在 tap/点击 之前。
            s.contains("准备") || s.contains("思考") || s.contains("think") ||
                s.contains("即将") -> "🤔" to "准备中"
            s.contains("finish") || s.contains("end") || s.contains("结束") ->
                if (looksFailed("", step)) "❌" to "未结束" else "✅" to "已结束"
            s.contains("sense") || s.contains("感知") -> "📡" to "感知中"
            s.contains("observe") || s.contains("ocr") || s.contains("看") ||
                s.contains("识别") || s.contains("识屏") -> "👁" to "查看中"
            s.contains("search") || s.contains("搜索") -> "🔍" to "搜索中"
            // v6.18: 滑动动作（反馈包里 b站翻页全是 swipe）此前无分支，落到
            // "运行中"白点，指示对不上动作；补上独立图标。
            s.contains("swipe") || s.contains("滑动") -> "↕️" to "滑动中"
            s.contains("tap_text") || s.contains("do_tap") || s.contains("点击") ||
                s.contains("tap") -> "👆" to "点击中"
            s.contains("key") || s.contains("按键") -> "⌨️" to "按键中"
            s.contains("下一步指令") || s.contains("等你补充") -> "❓" to "等你补充"
            s.contains("wait") || s.contains("等待") -> "⏳" to "等待中"
            s.contains("text") || s.contains("回复") -> "💬" to "输出中"
            // v167: 运行中改用中性白圆 ⚪（此前 🔵 蓝色圆点突兀），与 Web 对话一致。
            else -> "⚪" to "运行中"
        }
    }

    /**
     * v6.6.1: 从结束时的累积日志判断本次任务是成功还是失败。零 token、纯字符串匹配。
     * 只认高置信失败信号，避免把正常的"完成任务/回复"文案误判成失败。
     */
    private fun looksFailed(log: String, step: String): Boolean {
        val low = (log + "\n" + step).lowercase()
        if (low.isBlank()) return false
        // "退出码 0" 是成功；"退出码 1/非0" 才是失败。
        val badExit = Regex("退出码\\s*([1-9]\\d*)").find(low)?.groupValues?.get(1)?.let { it != "0" } == true
        if (badExit) return true
        return listOf("失败记录", "任务未完成", "编排结果无法解析", "技能编排请求失败",
            "技能参数有误", "出错", "error", "exception", "failed", "归档失败",
            // v6.6.3: 点击日志浮层急停——闩锁写入"用户急停/用户已停止"，必须判 ❌，
            // 否则会被误显示成"✅ 任务已完成"，让用户以为急停失败。
            "用户急停", "用户已停止", "用户主动停止",
            // v8.41 P1-7: back-limit / 策略闸门 / 未能确认完成均属失败，
            // 不得显示成「✅ 任务已完成」（反馈包 20:03 拼多多搜熊猫实证）。
            "重试 2 次后仍与预期不符", "未能确认完成", "策略闸门主动止损",
            "policy-stop", "back-limit", "已执行最多 16 步")
            .any { low.contains(it) }
    }

    private fun flat(s: String): String {
        val b = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (Character.isHighSurrogate(c) || Character.isLowSurrogate(c)) { i++; continue }
            if (c == '\n' || c == '\r' || c == '\t') { b.append(' '); i++; continue }
            if (c.code < 0x20) { i++; continue }
            b.append(c); i++
        }
        return b.toString().replace(Regex("\\s+"), " ").trim()
    }

    private fun dp(value: Int): Int = (value * service.resources.displayMetrics.density).toInt()
}
