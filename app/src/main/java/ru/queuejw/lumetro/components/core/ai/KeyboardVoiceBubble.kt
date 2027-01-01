package ru.queuejw.lumetro.components.core.ai

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView
import ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger
import kotlin.math.roundToInt

/**
 * v8.67: 借微信输入法「语音输入」快捷按钮的大图标桥接（两段式）。
 *
 * 本机（vivo V2352A / Android 16）无系统 SpeechRecognizer，但微信键盘自带语音识别，
 * 且用户在快捷栏添加了「语音输入」按钮；录音态键盘变为「轻触编辑 + 波形」，
 * 轻触键盘区域即结束语音输入并回填文字。
 *
 * 大图标锚定在键盘上沿正上方（询问窗场景贴键盘居中；AI 窗场景自动上移输入行高度，
 * 不遮挡输入框），两段式交互：
 *   点 1（🎤 点我说话）→ 短点击快捷栏「语音输入」按钮，开始语音识别；
 *   点 2（🔴 结束并发送）→ 轻触键盘区域结束语音，等待文字回填后直接发送。
 * 随键盘收起自动隐藏。零 token、零密钥、不碰缓存红线。
 */
object KeyboardVoiceBubble {
    private const val TAG = "KeyboardVoice"
    private val main = Handler(Looper.getMainLooper())

    /** 当前输入框宿主：询问窗或 AI 对话窗，决定读哪个输入框、往哪里提交。 */
    interface VoiceHost {
        fun currentText(): String
        fun submit(text: String)
    }

    const val MODE_STICKY = 0   // 询问窗：贴键盘上沿居中
    const val MODE_AI = 1       // AI 对话窗：额外上移输入行高度，避免压住输入框

    @Volatile private var showing = false
    @Volatile private var stage = 0          // 0=IDLE, 1=RECORDING
    @Volatile private var host: VoiceHost? = null
    @Volatile private var mode = MODE_STICKY
    @Volatile private var extraOffsetDp = 0
    private var wm: WindowManager? = null
    private var view: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var appCtx: Context? = null
    private var everImeSeen = false
    private var noImePolls = 0
    private val poll = Runnable { syncPosition() }

    @JvmStatic fun setHost(h: VoiceHost?) { host = h }

    @JvmStatic
    fun setMode(m: Int, extraOffset: Int = 0) {
        mode = m
        extraOffsetDp = extraOffset
    }

    @JvmStatic
    fun show(ctx: Context) {
        main.post {
            val w = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
            appCtx = ctx.applicationContext
            wm = w
            if (!showing) {
                val icon = buildView(ctx)
                val lp = buildParams(w, ctx)
                try {
                    w.addView(icon, lp)
                    showing = true
                    view = icon
                    params = lp
                    stage = 0
                    everImeSeen = false
                    noImePolls = 0
                    renderIcon()
                    ExternalLogger.log(TAG, "bubble addView OK size=${lp.width} y=${lp.y} mode=$mode", force = true)
                } catch (e: Exception) {
                    ExternalLogger.log(TAG, "bubble addView FAILED: ${e.message}", force = true)
                    return@post
                }
            }
            syncPosition()
        }
    }

    @JvmStatic
    fun hide() {
        main.post {
            main.removeCallbacks(poll)
            main.removeCallbacks(checkFilled)
            val w = wm
            val v = view
            if (showing && w != null && v != null) {
                try { w.removeView(v) } catch (_: Throwable) {}
                ExternalLogger.log(TAG, "bubble removeView", force = true)
            }
            showing = false
            view = null
            params = null
            stage = 0
            everImeSeen = false
            noImePolls = 0
        }
    }

    private fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density).roundToInt()

    private fun buildView(ctx: Context): TextView = TextView(ctx).apply {
        text = "🎤\n点我说话"
        textSize = 13f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        isClickable = true
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#E6272D33"))
            setStroke(dp(ctx, 2), Color.parseColor("#FF5AC8FA"))
        }
        setOnClickListener { onBubbleClick() }
    }

    private fun buildParams(w: WindowManager, ctx: Context): WindowManager.LayoutParams {
        val size = dp(ctx, 84)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE
        return WindowManager.LayoutParams(
            size, size, type,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (w.defaultDisplay.width - size) / 2
            y = 0
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) title = "LUMETRO_IME_VOICE_BUBBLE"
        }
    }

    /** 用无障碍窗口树里的 INPUT_METHOD bounds 精确锚定键盘上沿，400ms 轮询跟随。 */
    private fun syncPosition() {
        if (!showing) return
        val size = view?.width.takeIf { it != null && it > 0 } ?: dp(appCtx ?: return, 84)
        val w = wm ?: return
        val lp = params ?: return
        val imeRect = imeBounds()
        val screenH = w.defaultDisplay.height
        if (imeRect == null || imeRect.top > screenH - dp(appCtx ?: return, 140)) {
            // 键盘尚未弹起时先留驻轮询（focusAndShowKeyboard 有 0/320/700ms 三次重试）；
            // 曾经出现键盘后又收起，或连续 10s 无键盘，才移除图标。
            if (everImeSeen || ++noImePolls > 25) {
                hide()
                return
            }
            main.postDelayed(poll, 400L)
            return
        }
        everImeSeen = true
        noImePolls = 0
        val gap = dp(appCtx ?: return, 18) +
            (if (mode == MODE_AI) dp(appCtx ?: return, extraOffsetDp) else 0)
        val y = (imeRect.top - size - gap).coerceAtLeast(0)
        if (lp.y != y) {
            lp.y = y
            try { w.updateViewLayout(view, lp) } catch (_: Throwable) {}
        }
        main.postDelayed(poll, 400L)
    }

    private fun imeBounds(): Rect? {
        val svc = SidebarAccessibilityService.active() ?: return null
        return try {
            val win = svc.windows?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                ?: return null
            val r = Rect()
            win.getBoundsInScreen(r)
            if (r.width() <= 0 || r.height() <= 0) null else r
        } catch (_: Throwable) { null }
    }

    private fun renderIcon() {
        val v = view ?: return
        v.text = if (stage == 0) "🎤\n点我说话" else "🔴\n结束并发送"
        (v.background as? GradientDrawable)?.setStroke(
            dp(v.context, 2),
            Color.parseColor(if (stage == 0) "#FF5AC8FA" else "#FFFF6B6B")
        )
    }

    private fun currentText(): String = host?.currentText() ?: PendingStickyBar.currentInputText()

    private fun submitText(ctx: Context, text: String) {
        val h = host
        if (h != null) h.submit(text) else PendingStickyBar.submitCurrent(ctx)
    }

    private fun onBubbleClick() {
        val ctx = appCtx ?: return
        ExternalLogger.log(TAG, "bubble click stage=$stage mode=$mode", force = true)
        if (stage == 0) startVoiceByShortcut(ctx)
        else finishVoiceAndSend(ctx)
    }

    /** 点 1：短点击输入法快捷栏「语音输入」按钮（不是长按 0 键）。 */
    private fun startVoiceByShortcut(ctx: Context) {
        val target = findVoiceShortcut()
        if (target == null) {
            ExternalLogger.log(TAG, "voice shortcut NOT FOUND; dump=see next line", force = true)
            dumpImeNodes("shortcut-miss")
            PendingStickyBar.showNoticeText("未找到输入法快捷栏「语音输入」按钮，请看反馈包 KeyboardVoice 节点转储")
            return
        }
        val (node, r) = target
        val cx = (r.left + r.right) / 2f
        val cy = (r.top + r.bottom) / 2f
        ExternalLogger.log(TAG, "voiceShortcut bounds=$r clickable=${node.isClickable}", force = true)
        val ok = tapAt(cx, cy, 90L)
        if (!ok) {
            val a11y = try { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Throwable) { false }
            ExternalLogger.log(TAG, "shortcut gesture failed -> a11y CLICK ok=$a11y", force = true)
        }
        stage = 1
        renderIcon()
        main.postDelayed({ dumpImeNodes("after-start") }, 800L)
    }

    /** 点 2：轻触整个键盘区域结束语音输入，回填后直接发送。 */
    private fun finishVoiceAndSend(ctx: Context) {
        val ime = imeBounds()
        if (ime == null) {
            ExternalLogger.log(TAG, "finishVoice: IME gone", force = true)
            stage = 0
            renderIcon()
            return
        }
        val editNode = findTouchToEditNode()
        val r = editNode?.second ?: ime
        val cx = (r.left + r.right) / 2f
        val cy = if (editNode != null) (r.top + r.bottom) / 2f
        else r.top + r.height() * 0.45f
        ExternalLogger.log(TAG, "finishVoice tap keyboard via=${if (editNode != null) "touch-to-edit" else "ime-body"} rect=$r at=$cx,$cy", force = true)
        val ok = tapAt(cx, cy, 90L)
        if (!ok && editNode != null) {
            val a11y = try { editNode.first.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Throwable) { false }
            ExternalLogger.log(TAG, "finishVoice gesture failed -> a11y CLICK ok=$a11y", force = true)
        }
        main.removeCallbacks(checkFilled)
        main.postDelayed(checkFilled, 650L)
    }

    private val checkFilled = Runnable {
        if (!showing || stage != 1) return@Runnable
        val text = currentText()
        ExternalLogger.log(TAG, "after-end-voice inputLen=${text.length} q=${text.take(60)}", force = true)
        if (text.isNotBlank()) {
            ExternalLogger.log(TAG, "voice auto-send len=${text.length}", force = true)
            submitText(appCtx ?: return@Runnable, text)
            stage = 0
            renderIcon()
        } else {
            // 回填可能稍慢，再给一次机会；仍为空则转储节点便于诊断。
            main.postDelayed({
                if (!showing || stage != 1) return@postDelayed
                val late = currentText()
                ExternalLogger.log(TAG, "after-end-voice late inputLen=${late.length}", force = true)
                if (late.isNotBlank()) {
                    ExternalLogger.log(TAG, "voice auto-send late len=${late.length}", force = true)
                    submitText(appCtx ?: return@postDelayed, late)
                } else {
                    dumpImeNodes("no-text")
                    PendingStickyBar.showNoticeText("未识别到文字，请确认微信键盘「语音输入」已启动")
                }
                stage = 0
                renderIcon()
            }, 900L)
        }
    }

    /** 找快捷栏「语音输入」按钮：优先 text 含「语音输入」且位于键盘最上方的节点。 */
    private fun findVoiceShortcut(): Pair<AccessibilityNodeInfo, Rect>? {
        val svc = SidebarAccessibilityService.active() ?: return null
        val win = svc.windows?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } ?: return null
        val root = win.root ?: return null
        val ime = imeBounds() ?: return null
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        var best: Pair<AccessibilityNodeInfo, Rect>? = null
        var bestScore = Int.MAX_VALUE
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            val txt = n.text?.toString().orEmpty()
            val desc = n.contentDescription?.toString().orEmpty()
            val label = "$txt|$desc"
            val r = Rect(); n.getBoundsInScreen(r)
            val hit = label.contains("语音输入") ||
                (label.contains("语音") && (label.contains("快捷") || label.contains("输入") || label.contains("voice"))) ||
                (r.top - ime.top < dp(appCtx ?: return null, 110) &&
                    (label.contains("麦克风") || label.contains("话筒") || label.contains("mic")))
            if (hit && r.width() >= 48 && r.height() >= 28 && r.width() <= ime.width() * 0.6) {
                val score = r.top - ime.top + if (txt.contains("语音输入")) -1000 else 0
                if (score < bestScore) {
                    bestScore = score
                    best = n to r
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        return best
    }

    /** 录音态键盘主体「轻触编辑」节点；找不到则直接点击键盘区域。 */
    private fun findTouchToEditNode(): Pair<AccessibilityNodeInfo, Rect>? {
        val svc = SidebarAccessibilityService.active() ?: return null
        val win = svc.windows?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } ?: return null
        val root = win.root ?: return null
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            val label = "${n.text?.toString().orEmpty()}|${n.contentDescription?.toString().orEmpty()}"
            val r = Rect(); n.getBoundsInScreen(r)
            if (label.contains("轻触编辑") || label.contains("点击结束") || label.contains("停止语音")) {
                return n to r
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        return null
    }

    /** 全量转储 INPUT_METHOD 窗口前 45 个可见节点，便于定位快捷栏与结束语音热区。 */
    private fun dumpImeNodes(reason: String) {
        val svc = SidebarAccessibilityService.active() ?: return
        try {
            val win = svc.windows?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } ?: return
            val root = win.root ?: return
            val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
            val lines = mutableListOf<String>()
            while (queue.isNotEmpty() && lines.size < 45) {
                val n = queue.removeFirst()
                val txt = n.text?.toString().orEmpty()
                val desc = n.contentDescription?.toString().orEmpty()
                val r = Rect(); n.getBoundsInScreen(r)
                if (txt.isNotBlank() || desc.isNotBlank() || n.isClickable || n.isLongClickable) {
                    val acts = n.actionList?.map { it.id }?.joinToString(",").orEmpty()
                    lines.add("t=$txt d=$desc r=$r click=${n.isClickable} long=${n.isLongClickable} acts=$acts")
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
            }
            ExternalLogger.log(TAG, "IME dump reason=$reason lines=${lines.size}", force = true)
            lines.forEachIndexed { idx, l -> ExternalLogger.log(TAG, "IME[$idx] ${l.take(220)}", force = true) }
        } catch (e: Exception) {
            ExternalLogger.log(TAG, "IME dump FAILED: ${e.message}", force = true)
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
                    ExternalLogger.log(TAG, "tap gesture completed", force = true)
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    ExternalLogger.log(TAG, "tap gesture CANCELLED", force = true)
                }
            }, null)
            ExternalLogger.log(TAG, "dispatchGesture ok=$ok at=$x,$y dur=$durationMs", force = true)
            ok
        } catch (e: Exception) {
            ExternalLogger.log(TAG, "dispatchGesture FAILED: ${e.message}", force = true)
            false
        }
    }
}
