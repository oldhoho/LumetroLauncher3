package ru.queuejw.lumetro.components.core.ai

import android.accessibilityservice.AccessibilityService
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
    }

    private val wm = service.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    private var container: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var statusView: TextView? = null
    private var bodyView: TextView? = null
    private var scrollerView: ScrollView? = null

    /** 同进程监听器驱动：更新状态与日志。线程安全，切主线程操作窗口。 */
    fun onState(running: Boolean, statusText: String?, step: String?, process: String?, logText: String?) {
        main.post {
            ExternalLogger.log(TAG, "onState running=$running status=$statusText step=$step bodyLen=${process?.length ?: 0}")
            if (!running) {
                hide()
                return@post
            }
            val st = statusText.orEmpty()
            val stp = step.orEmpty()
            val body = if (!process.isNullOrBlank()) process else logText.orEmpty()
            show(st, stp, body)
        }
    }

    fun release() {
        main.post { hide() }
    }

    private fun show(statusText: String, step: String, log: String) {
        val c = container ?: buildView().also { container = it }
        val head = statusView ?: return
        val body = bodyView ?: return

        // v166: 左侧图标随当前步骤类型切换（不再固定眼睛）：
        //   🔵 运行/思考(decide) · 🔍 搜索(appsearch/text) · 👁 看屏(observe/ocr) · ✅ 结束(finish)。
        // 状态文案与 step 分行，单行单步、不换行不溢出；step 仍走 flat 去 emoji。
        val (icon, phase) = phaseIcon(step)
        head.text = buildString {
            append(icon).append(' ').append(phase)
            val s = flat(step)
            if (s.isNotBlank()) append("\n↳ " + s.take(30))
        }
        // v163: 只显示最近 3 行，内容不超出 46dp 视口 → 内层垂直居中生效；
        // 同时始终露出最新日志，自动滚底兜底。
        val recent = if (log.isNotBlank()) {
            log.trimEnd().split("\n").takeLast(3).joinToString("\n")
        } else ""
        body.text = if (recent.isNotBlank()) recent else "等待日志…"
        scrollerView?.post { scrollerView?.fullScroll(View.FOCUS_DOWN) }

        val lp = buildParams()
        params = lp
        if (c.parent == null) {
            try {
                wm.addView(c, lp)
                ExternalLogger.log(TAG, "addView OK h=${lp.height} y=${lp.y} gravity=${lp.gravity} w=${lp.width}")
            } catch (e: Exception) {
                ExternalLogger.log(TAG, "addView FAILED: ${e.message}")
            }
        } else {
            try {
                wm.updateViewLayout(c, lp)
            } catch (e: Exception) {
                ExternalLogger.log(TAG, "updateViewLayout FAILED: ${e.message}")
            }
        }
    }

    private fun hide() {
        val c = container ?: return
        if (c.parent == null) return
        try {
            wm.removeViewImmediate(c)
            ExternalLogger.log(TAG, "removeView OK")
        } catch (e: Exception) {
            ExternalLogger.log(TAG, "removeView FAILED: ${e.message}")
        }
    }

    private fun buildView(): LinearLayout {
        // v162: 左侧状态——固定窄宽 + 垂直居中 + 最多 2 行，46dp 高度内不裁半行。
        val head = TextView(service).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#FF7CFC00"))
            typeface = Typeface.MONOSPACE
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
            setBackgroundColor(Color.parseColor("#F0101010"))
            setPadding(dp(10), dp(3), dp(8), dp(3))
            addView(head, LinearLayout.LayoutParams(dp(104), LinearLayout.LayoutParams.MATCH_PARENT).apply {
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
                ExternalLogger.log(TAG, "clicked -> emergency brake (front doStop + native fallback)")
                // 首选：经 WebView 直连前端 doStop（带凭证，真正能停）
                try {
                    ru.queuejw.lumetro.web.WebConsoleActivity.emergencyStop()
                } catch (e: Exception) {
                    ExternalLogger.log(TAG, "front doStop dispatch FAILED: ${e.message}")
                }
                // 兜底：原生 HTTP 链路。doStop 走前端；若 WebView 已不在，emergencyStop
                // 内部已回退 stopWebJob。这里再兜一层 stopJob 覆盖原生 AI 窗任务。
                try {
                    AiConsoleClient.stopJob { _, _ -> }
                } catch (e: Exception) {
                    ExternalLogger.log(TAG, "stopJob fallback FAILED: ${e.message}")
                }
                hide()
            }
            // 不设 NOT_TOUCHABLE：图层区域内由自身消费点击(停止任务)，
            // 窗口 flag 已带 NOT_TOUCH_MODAL，区域外触摸仍穿透给下层。
        }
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
        val lp = WindowManager.LayoutParams(
            dm.x,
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
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                title = "AI_LOG_OVERLAY"
            }
        }
        ExternalLogger.log(TAG, "buildParams screen=${dm.x}x${dm.y} workbenchPx=$workbenchPx heightPx=$heightPx")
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
            s.contains("finish") || s.contains("end") || s.contains("结束") -> "✅" to "已结束"
            s.contains("sense") || s.contains("感知") -> "📡" to "感知中"
            s.contains("observe") || s.contains("ocr") || s.contains("看") ||
                s.contains("识别") || s.contains("识屏") -> "👁" to "查看中"
            s.contains("search") || s.contains("搜索") -> "🔍" to "搜索中"
            s.contains("tap_text") || s.contains("do_tap") || s.contains("点击") ||
                s.contains("tap") -> "👆" to "点击中"
            s.contains("key") || s.contains("按键") -> "⌨️" to "输入中"
            s.contains("wait") || s.contains("等待") -> "⏳" to "等待中"
            s.contains("text") || s.contains("回复") -> "💬" to "输出中"
            // v167: 运行中改用中性白圆 ⚪（此前 🔵 蓝色圆点突兀），与 Web 对话一致。
            else -> "⚪" to "运行中"
        }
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
