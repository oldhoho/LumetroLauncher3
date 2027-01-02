package ru.queuejw.lumetro.components.core.ai

import android.Manifest
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import ru.queuejw.lumetro.ai.AiConsoleClient
import ru.queuejw.lumetro.ai.TtsAudioFocus
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger
import java.util.Locale
import kotlin.math.roundToInt

// v8.41 P2-9: 收键盘节流，规避 Android 16 InputMethodManager.hideSoftInputFromWindow
// 与 ViewGroup.hasWindowInsetsAnimationCallback 的竞态 NPE（反馈包 20:07:11）。
private var lastHideImeMs = 0L
// v8.71: 反馈包实证「结束」按钮在一次操作中 16~22ms 内被连发 3 次，
// 随后紧接无 Java 堆栈的进程重启；对结束/朗读开关做去重防抖。
private var lastEndClickMs = 0L
private var lastSpeakClickMs = 0L

/**
 * v8.95: 询问窗双层退出识别（本地零 token，不碰 codexd.py 红线）。
 *
 * 后端 `_END_SESSION_RE` 仅整句匹配有限口令，口语化表达（「那我退下啦」「先这样吧」
 * 「没别的事了」「不用麻烦了」等）会漏过并让模型回一句「那我退下啦，有事情再告诉我」。
 * 这里user 侧扩展匹配 + model 侧告别语兜底，任一命中即关闭询问窗并清挂起态。
 */
private val EXIT_DEVICE_ACTION_RE = Regex(
    """退出(?:导航|播放|音乐|视频|应用|程序|微信|账号|登录)|"""
    + """结束(?:导航|播放|音乐|视频|任务执行)|"""
    + """关闭(?:导航|播放|音乐|视频|应用|程序|窗口|页面|蓝牙|WiFi|Wi-Fi)"""
)
private val EXIT_NEGATE_RE = Regex(
    """(?:不要|别|暂不|先别)(?:退出|退下|结束|关闭|停)|还要|继续(?:做|执行|播放|打开|搜)"""
)
private val EXIT_USER_STRICT_RE = Regex(
    """^(?:那)?\s*(?:我|你)?\s*(?:就)?\s*"""
    + """(?:不需要(?:了|啦|了啦)?|不用(?:了|啦|了吧|了啦|麻烦了|帮我了|了谢谢|谢谢|谢谢啦)?|"""
    + """不必(?:了)?|没事(?:了|啦|吧)?|没别的事(?:了|啦)?|没(?:别的)?了|够了|"""
    + """就这样(?:吧|哈|了|了哈)?|先这样(?:吧|哈|了)?|到此为止|算了(?:吧|了)?|"""
    + """不弄(?:了|啦)?|不搞(?:了|啦)?|别弄(?:了|啦)?|别做(?:了|啦)?|停(?:吧|了|下|下吧)?|"""
    + """退下(?:吧|了|啦|了啦)?|我退(?:下|了)|你退(?:下|吧)|撤(?:吧|了)?|下线(?:吧)?|"""
    + """结束(?:吧|了|任务(?:了)?|会话(?:了)?|对话(?:了)?)?|"""
    + """关闭(?:吧|会话|对话)?|退出(?:吧|会话|对话)?|"""
    + """拜拜|再见|886|bye|done|finish|ok(?:了|啦)?|好(?:了|吧|啦|了哈)|行(?:了|吧|啦)|"""
    + """得嘞|妥了|可以了|谢谢(?:啦|了)?(?:不用|不用了)?|不用啦|不用了哈)"""
    + """\s*[。！？!?~～，,、\s]*$""",
    RegexOption.IGNORE_CASE
)
private val EXIT_USER_PHRASE_RE = Regex(
    """(?:那我退下|(?:我|你)退下(?:啦|了|吧)|不用(?:了|啦|麻烦|帮我)|不需要(?:了|啦)|"""
    + """先这样(?:吧|哈)|没别的事|没事了|有事情再告诉我|有需要再叫我)|"""
    + """(?:结束|关闭|退出)(?:本次|当前)?(?:会话|对话)""",
    RegexOption.IGNORE_CASE
)
/** 模型/编排层表达「收工告别」时的措辞，命中即认定会话已收束。 */
private val EXIT_MODEL_REPLY_RE = Regex(
    """(?:退下(?:啦|了|吧)|有(?:什么|事情|事|需要|需要我)?(?:再|随时|另行)?(?:告诉|叫|喊|找|吩咐)(?:我)?|"""
    + """那我先(?:退下|走|歇|不打扰)|不打扰(?:你|您)了|我(?:先)?歇着(?:了|吧)|"""
    + """随时(?:叫|喊|找)我|等你(?:吩咐|需要)|(?:会话|任务)(?:已|已经)?(?:关闭|结束))"""
)

private fun isExitUserIntent(raw: String): Boolean {
    val s = raw.trim()
    if (s.isEmpty()) return false
    if (EXIT_NEGATE_RE.containsMatchIn(s)) return false
    if (EXIT_DEVICE_ACTION_RE.containsMatchIn(s) && !EXIT_USER_STRICT_RE.matches(s)) return false
    return EXIT_USER_STRICT_RE.matches(s) || EXIT_USER_PHRASE_RE.containsMatchIn(s)
}

private fun isExitModelReply(raw: String): Boolean {
    val s = raw.trim()
    if (s.isEmpty() || EXIT_NEGATE_RE.containsMatchIn(s)) return false
    return EXIT_MODEL_REPLY_RE.containsMatchIn(s)
}

/**
 * v7.79: 挂起态专用顶层内联问答条，独立于无障碍服务与 AiLogOverlay 生命周期。
 *
 * 交互要求（用户 v7.79 明确）：中途询问不跳转 AI 对话窗，直接在悬浮窗内回答，
 * 回答完立刻关闭悬浮窗，不破坏当前进程与前台应用。
 *
 * v8.59: 与原项目 AiChatOverlay 视觉统一（深色圆角卡片 + chip 操作按钮 + 入场动画），
 * 并补齐语音对话闭环：🎤 系统 SpeechRecognizer 识别后直接填入并发送，
 * 🔊 本地 TTS 朗读询问文本（复用 TtsAudioFocus，音乐/来电时自动避让）。
 * 纯本地零 token、不触碰 system 前缀 / 五符号 / HTML / 缓存。
 */
object PendingStickyBar {
    private const val TAG = "PendingBar"

    private val main = Handler(Looper.getMainLooper())

    init {
        DriveModeController.setListener(object : DriveModeController.Listener {
            override fun onAutoReadChanged(enabled: Boolean) {
                main.post { refreshSpeakChip() }
            }
            override fun onDriveModeChanged(enabled: Boolean) {
                main.post {
                    // v8.90: 退出驾驶模式只收光条视觉层，进行中的语音判停/自动发送照常闭环
                    if (!enabled) KeyboardVoiceBubble.hideVisualOnly()
                    KeyboardVoiceBubble.refreshAppearance()
                    refreshSpeakChip()
                }
            }
        })
    }
    @Volatile
    private var container: LinearLayout? = null
    @Volatile
    private var requested = false
    private var headView: TextView? = null
    private var questionView: TextView? = null
    private var editView: EditText? = null
    private var micView: TextView? = null
    private var speakView: TextView? = null
    private var appContext: Context? = null
    private var watch: Runnable? = null
    private var lastQuestion = ""
    private var lastQuestionText = ""
    private var dragStartX = 0
    private var dragStartY = 0
    private var touchStartX = 0f
    private var touchStartY = 0f

    // v8.59 语音对话状态
    private var speech: SpeechRecognizer? = null
    private var recognizing = false
    private var voicePulse: ValueAnimator? = null
    private var pendingMicRetry = false

    /** 是否已挂上或已请求挂载（供 AiLogOverlay 让位，避免 post 时序竞争造成双条）。 */
    @JvmStatic
    fun isShown(): Boolean = requested || container?.parent != null

    @Volatile
    private var barMode = "slot"
    @Volatile
    private var barHead = ""
    /** v8.61: 连续语音对话模式（移植 a13n-go 实时语音+插话打断） */
    @Volatile
    private var voiceLive = false

    /** v8.19: 后端常驻条文案带「阶段 N · 应用 · 已归档 M 阶段｜正文」，拆出阶段抬头。 */
    private fun splitStage(q: String): String {
        val i = q.indexOf('｜')
        if (i > 0 && q.startsWith("阶段 ")) {
            barHead = q.substring(0, i).trim()
            return q.substring(i + 1).trim()
        }
        barHead = ""
        return q.trim()
    }

    @JvmStatic
    fun show(ctx: Context, question: String, mode: String = "slot") {
        requested = true
        barMode = if (mode == "followup") "followup" else if (mode == "pause") "pause" else "slot"
        main.post { attach(ctx.applicationContext, question) }
    }

    /** v8.61: 语音实时识别 partial 回填；无挂起态时以语音对话模式弹出询问窗。 */
    @JvmStatic
    fun showLiveVoice(ctx: Context, text: String) {
        main.post {
            voiceLive = true
            barMode = "pause"
            barHead = ""
            attach(ctx.applicationContext, text)
        }
    }

    /** v8.63: 仅更新当前悬浮窗文本，不改变语音会话状态（供自检结果回显）。 */
    @JvmStatic
    fun showNoticeText(text: String) {
        main.post {
            if (container != null) questionView?.text = text
        }
    }

    /** v8.65: 键盘语音大图标读取询问窗输入框当前文本。 */
    @JvmStatic
    fun currentInputText(): String = editView?.text?.toString().orEmpty()

    /** v8.65: 键盘语音大图标提交询问窗输入框当前文本。 */
    @JvmStatic
    fun submitCurrent(ctx: Context) {
        val text = editView?.text?.toString().orEmpty()
        if (text.isNotBlank()) main.post { submit(ctx, text) }
    }

    /** v8.67 / v8.68: 询问窗作为键盘语音大图标的输入宿主。 */
    private fun stickyVoiceHost(): KeyboardVoiceBubble.VoiceHost =
        object : KeyboardVoiceBubble.VoiceHost {
            override fun currentText(): String = currentInputText()
            override fun submit(text: String) {
                if (text.isNotBlank()) main.post { submit(appContext ?: return@post, text) }
            }
            override fun clearText() {
                main.post { editView?.setText("") }
            }
            /** v8.89: 把半透明光效精确覆盖在询问窗原生 EditText 上层。 */
            override fun inputRect(): Rect? {
                val e = editView ?: return null
                if (e.width <= 0 || e.height <= 0) return null
                val loc = IntArray(2)
                e.getLocationOnScreen(loc)
                return Rect(loc[0], loc[1], loc[0] + e.width, loc[1] + e.height)
            }
            /** v8.90: 右侧热区只占输入行尾部，承载点按说话/长按驾驶模式。 */
            override fun hotRect(): Rect? {
                val r = inputRect() ?: return null
                val e = editView ?: return null
                val w = minOf((e.context.resources.displayMetrics.density * 82).roundToInt(),
                    (r.width() * 0.30f).toInt().coerceAtLeast((e.context.resources.displayMetrics.density * 48).roundToInt()))
                return Rect(r.right - w, r.top, r.right, r.bottom)
            }
        }

    /** v8.62: 语音 final 文本直接在悬浮窗提交，连续语音会话保持开启以接收下一轮。 */
    @JvmStatic
    fun submitLiveVoice(ctx: Context, text: String) {
        main.post {
            voiceLive = false
            submit(ctx, text)
        }
    }

    /** v8.62: 通知栏/对话窗一键切换连续语音对话（无需先弹出询问窗）。 */
    @JvmStatic
    fun toggleVoiceLive(ctx: Context) {
        main.post {
            val active = VoiceLiveService.toggle(ctx)
            voiceLive = active
            ExternalLogger.log(TAG, "toggleVoiceLive active=$active", force = true)
        }
    }

    @JvmStatic
    fun onVoiceLiveState(label: String) {
        main.post {
            if (label.isBlank()) {
                micView?.text = "🎤 语音"
                stopMicPulse()
            } else {
                micView?.text = "🎤 对话中"
                startMicPulse()
            }
        }
    }

    private fun accentColor(): Int = when (barMode) {
        "pause" -> 0xFFFF9EF01A.toInt()
        "followup" -> 0xFFFF6EE7B7.toInt()
        else -> 0xFF9EFFB0.toInt()
    }

    /** v8.76: 像人与人对话一样只留极短抬头，彻底隐藏「阶段 N · 已归档 M 阶段」机器抬头。 */
    private fun headText(): String = when {
        voiceLive -> "🎧 语音对话中"
        barMode == "pause" -> "⏸ 已暂停"
        barMode == "followup" -> "接下来？"
        else -> "请说"
    }

    /** v8.72: 像人与人对话一样简短，只留一句核心结果，不堆阶段/页面元素/提示尾巴。 */
    private fun compactQuestion(raw: String): String {
        var s = raw.trim()
        val pageIdx = s.indexOf("当前页面：")
        if (pageIdx >= 0) {
            val end = s.indexOf('。', pageIdx)
            s = (if (end > pageIdx) s.substring(end + 1) else s.substring(pageIdx)).trim()
        }
        val cut = listOf("阶段内继续下指令", "请继续下指令", "还需要做什么").firstOrNull { s.contains(it) }
        if (cut != null) s = s.substring(0, s.indexOf(cut)).trim()
        s = s.replace("✅", "").replace("✔", "").replace("✨", "").trim()
        val dot = s.indexOf('。')
        if (dot in 6..40) s = s.substring(0, dot).trim()
        if (s.length > 32) s = s.take(32).trimEnd() + "…"
        return s.ifBlank { raw.take(24) }
    }

    private fun hintText(): String = "说点什么…"

    @JvmStatic
    fun hide(ctx: Context? = null) {
        requested = false
        main.post {
            cancelWatch()
            KeyboardVoiceBubble.hide()
            KeyboardVoiceBubble.setHost(null)
            stopVoiceRecognition()
            releaseTts()
            // v8.62: 窗口隐藏不再结束连续语音会话，否则每轮提交都会杀掉语音服务
            voiceLive = false
            val c = container ?: return@post
            val app = appContext ?: ctx ?: c.context.applicationContext
            val wm = app?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
            c.animate().cancel()
            try {
                val imm = app.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                val token = editView?.windowToken ?: c.windowToken
                val now = SystemClock.elapsedRealtime()
                if (token != null && now - lastHideImeMs >= 400L) {
                    lastHideImeMs = now
                    imm?.hideSoftInputFromWindow(token, 0)
                }
            } catch (_: Throwable) {}
            if (c.parent != null) {
                try {
                    wm.removeViewImmediate(c)
                    ExternalLogger.log(TAG, "removeView OK", force = true)
                } catch (e: Exception) {
                    ExternalLogger.log(TAG, "removeView FAILED: ${e.message}", force = true)
                }
            }
            container = null
            headView = null
            questionView = null
            editView = null
            micView = null
            speakView = null
            lastQuestion = ""
            lastQuestionText = ""
        }
    }

    private fun attach(ctx: Context, rawQuestion: String) {
        // v8.95: 模型/编排层已给出告别语（如「那我退下啦，有事情再告诉我」），
        // 说明会话已收束，直接关掉询问窗，不再让用户手动点结束。
        if (isExitModelReply(rawQuestion)) {
            ExternalLogger.log(TAG, "model farewell -> close bar q=${rawQuestion.take(60)}", force = true)
            try { AiConsoleClient.clearPending() } catch (_: Throwable) {}
            hide(ctx)
            return
        }
        val question = splitStage(rawQuestion)
        if (!voiceLive && !AiConsoleClient.isPending()) {
            hide(ctx)
            return
        }
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val c = container
        if (c != null && c.parent != null) {
            val fresh = question != lastQuestion
            lastQuestion = question
            applyAccent(c)
            headView?.visibility = View.GONE
            questionView?.text = compactQuestion(question).also { lastQuestionText = it }
            editView?.hint = hintText()
            if (fresh && !voiceLive) {
                focusAndShowKeyboard(ctx, c)
                onFreshQuestion(ctx)
            }
            if (!voiceLive) {
                KeyboardVoiceBubble.setMode(KeyboardVoiceBubble.MODE_STICKY, 0)
                KeyboardVoiceBubble.setHost(stickyVoiceHost())
                KeyboardVoiceBubble.show(ctx)
                KeyboardVoiceBubble.bringToFront(true)
                // v8.89: 驾驶模式开启时，每次打开询问窗默认激活语音输入；
                // 自动朗读开启的情况由 onFreshQuestion 在播报结束后激活，避免抢麦。
                if (DriveModeController.isDriveMode() && !DriveModeController.isAutoRead(ctx)) {
                    KeyboardVoiceBubble.autoStartVoice(ctx)
                }
            }
            scheduleWatch(ctx)
            return
        }
        val root = buildView(ctx, question)
        val lp = buildParams(wm, ctx)
        try {
            root.alpha = 0f
            root.translationY = -dp(ctx, 16).toFloat()
            wm.addView(root, lp)
            // v8.90: 新询问窗 addView 后排在光条之上，立即把两层语音浮层提级到最上层
            KeyboardVoiceBubble.bringToFront(true)
            root.animate().alpha(1f).translationY(0f)
                .setDuration(240).setInterpolator(DecelerateInterpolator()).start()
            appContext = ctx
            container = root
            lastQuestion = question
            ExternalLogger.log(TAG, "addView OK pos=TOP x=${lp.x} y=${lp.y} mode=$barMode type=${lp.type} h=${lp.height} w=${lp.width} shown=${compactQuestion(question)} rawLen=${question.length}", force = true)
            root.post {
                ExternalLogger.log(TAG, "measured w=${root.width} h=${root.height} y=${lp.y}", force = true)
            }
            if (!voiceLive) {
                focusAndShowKeyboard(ctx, root)
                onFreshQuestion(ctx)
            }
            if (!voiceLive) {
                KeyboardVoiceBubble.setMode(KeyboardVoiceBubble.MODE_STICKY, 0)
                KeyboardVoiceBubble.setHost(stickyVoiceHost())
                KeyboardVoiceBubble.show(ctx)
                KeyboardVoiceBubble.bringToFront(true)
                // v8.89: 驾驶模式开启时，每次打开询问窗默认激活语音输入；
                // 自动朗读开启的情况由 onFreshQuestion 在播报结束后激活，避免抢麦。
                if (DriveModeController.isDriveMode() && !DriveModeController.isAutoRead(ctx)) {
                    KeyboardVoiceBubble.autoStartVoice(ctx)
                }
            }
            scheduleWatch(ctx)
        } catch (e: Exception) {
            requested = false
            ExternalLogger.log(TAG, "addView FAILED: ${e.message} -> fallback AiLogOverlay", force = true)
            try { AiConsoleClient.notifyOverlayFallback() } catch (_: Throwable) {}
        }
    }

    private fun applyAccent(c: LinearLayout) {
        (c.background as? GradientDrawable)?.setStroke(dp(c.context, 1), accentColor())
        (headView?.background as? GradientDrawable)?.setColor(
            (accentColor() and 0x00FFFFFF) or 0x22000000)
    }

    /** v8.68: 「🔊 朗读」单次动作 → 「🔊 自动朗读」持久化开关。 */
    private fun refreshSpeakChip() {
        val v = speakView ?: return
        val on = DriveModeController.isAutoRead(v.context)
        v.text = if (on) "🔊 自动朗读" else "🔊 朗读"
        v.setTextColor(Color.parseColor(if (on) "#FF6EE7B7" else "#FFC8D4DC"))
        (v.background as? GradientDrawable)?.apply {
            setColor(Color.parseColor(if (on) "#FF173A2D" else "#FF262A2E"))
            setStroke(dp(v.context, 1), Color.parseColor(if (on) "#FF6EE7B7" else "#FF454A50"))
        }
    }

    /** 新问题出现：自动朗读开关 ON 时本地 TTS 播报；驾驶模式在播报后自动开语音。 */
    private fun onFreshQuestion(ctx: Context) {
        if (DriveModeController.isAutoRead(ctx)) {
            speakQuestion(ctx) {
                if (DriveModeController.isDriveMode()) KeyboardVoiceBubble.autoStartVoice(ctx)
            }
        } else if (DriveModeController.isDriveMode()) {
            KeyboardVoiceBubble.autoStartVoice(ctx)
        }
    }

    /** 原项目 AiChatOverlay 风格 chip 按钮：深色圆角描边 + 强调色文字。 */
    private fun chip(ctx: Context, label: String, fg: Int, minW: Int = 0): TextView =
        TextView(ctx).apply {
            text = label
            textSize = 11.5f
            setTextColor(fg)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(ctx, 9), dp(ctx, 6), dp(ctx, 9), dp(ctx, 6))
            background = GradientDrawable().apply {
                cornerRadius = dp(ctx, 10).toFloat()
                setColor(Color.parseColor("#FF262A2E"))
                setStroke(dp(ctx, 1), Color.parseColor("#FF454A50"))
            }
            if (minW > 0) minimumWidth = dp(ctx, minW)
        }

    private fun buildView(ctx: Context, question: String): LinearLayout {
        val accent = accentColor()
        val head = TextView(ctx).apply {
            // v8.72: 去掉「阶段 N · 已归档 M 阶段」抬头，对话更简洁
            visibility = View.GONE
            text = headText()
            textSize = 12f
            setTextColor(accent)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                cornerRadius = dp(ctx, 8).toFloat()
                setColor((accent and 0x00FFFFFF) or 0x22000000)
            }
            setPadding(dp(ctx, 8), dp(ctx, 3), dp(ctx, 8), dp(ctx, 3))
            // v8.60: v8.59 把抬头改为 WRAP_CONTENT，长阶段名会撑宽整个卡片导致右侧
            // 操作按钮被裁；恢复 MATCH_PARENT + 单行省略，宽度始终受窗口约束。
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setOnTouchListener { v, ev ->
                val c = container ?: return@setOnTouchListener false
                val app = appContext ?: v.context.applicationContext
                val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                    ?: return@setOnTouchListener false
                val lp = c.layoutParams as? WindowManager.LayoutParams ?: return@setOnTouchListener false
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        dragStartX = lp.x
                        dragStartY = lp.y
                        touchStartX = ev.rawX
                        touchStartY = ev.rawY
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        lp.x = dragStartX + (ev.rawX - touchStartX).toInt()
                        lp.y = dragStartY + (ev.rawY - touchStartY).toInt()
                        runCatching { wm.updateViewLayout(c, lp) }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        ExternalLogger.log(TAG, "drag pos x=${lp.x} y=${lp.y}", force = true)
                        true
                    }
                    else -> false
                }
            }
        }
        headView = head
        val q = TextView(ctx).apply {
            text = compactQuestion(question).also { lastQuestionText = it }
            textSize = 14f
            setTextColor(Color.parseColor("#FFE8E8E8"))
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        questionView = q

        val edit = EditText(ctx).apply {
            hint = hintText()
            textSize = 13f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#FF9A9A9A"))
            background = GradientDrawable().apply {
                cornerRadius = dp(ctx, 10).toFloat()
                setColor(Color.parseColor("#FF22262A"))
                setStroke(dp(ctx, 1), Color.parseColor("#FF3A4046"))
            }
            setPadding(dp(ctx, 10), dp(ctx, 6), dp(ctx, 10), dp(ctx, 6))
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { v, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submit(ctx, v.text.toString())
                    true
                } else false
            }
        }
        editView = edit

        // v8.67: 移除 🎤 语音 / 🔍 自检 chip，语音统一由键盘上沿大图标承担；
        // 输入栏独立成行，操作按钮另起一行，避免挤在同一行导致输入框过窄。
        val speak = chip(ctx, "🔊 朗读", Color.parseColor("#FFC8D4DC"), 58).apply {
            setOnClickListener {
                val now = SystemClock.elapsedRealtime()
                if (now - lastSpeakClickMs < 400L) return@setOnClickListener
                lastSpeakClickMs = now
                val next = !DriveModeController.isAutoRead(ctx)
                DriveModeController.setAutoRead(ctx, next)
                refreshSpeakChip()
                if (next) {
                    speakQuestion(ctx) {
                        if (DriveModeController.isDriveMode()) KeyboardVoiceBubble.autoStartVoice(ctx)
                    }
                } else {
                    releaseTts()
                }
            }
        }
        speakView = speak
        refreshSpeakChip()
        val send = chip(ctx, "发送", Color.parseColor("#FF101010"), 56).apply {
            (background as? GradientDrawable)?.apply {
                setColor(accent)
                setStroke(dp(ctx, 1), accent)
            }
            setOnClickListener { submit(ctx, edit.text.toString()) }
        }
        val done = chip(ctx, "结束", Color.parseColor("#FFE8E8E8"), 52).apply {
            setOnClickListener {
                val now = SystemClock.elapsedRealtime()
                if (now - lastEndClickMs < 600L) {
                    ExternalLogger.log(TAG, "inline end button ignored: debounce ${now - lastEndClickMs}ms", force = true)
                    return@setOnClickListener
                }
                lastEndClickMs = now
                isEnabled = false
                ExternalLogger.log(TAG, "inline end button click", force = true)
                DriveModeController.exitDriveMode(ctx)
                hide(ctx)
                try { AiConsoleClient.endSession() } catch (_: Throwable) {}
            }
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            addView(speak, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(send, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(ctx, 5)
            })
            addView(done, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(ctx, 5)
            })
        }
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(ctx, 16).toFloat()
                setColor(Color.parseColor("#F0181A1D"))
                setStroke(dp(ctx, 1), accent)
            }
            setPadding(dp(ctx, 12), dp(ctx, 9), dp(ctx, 12), dp(ctx, 9))
            addView(head, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(q, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(ctx, 5)
                bottomMargin = dp(ctx, 7)
            })
            addView(edit, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(ctx, 6)
            })
            addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    // ============ v8.59 语音对话：系统 SpeechRecognizer + 本地 TTS ============

    /** 透明权限申请页回调；授权成功后自动续跑被点开的实时语音对话。 */
    @JvmStatic
    fun onVoicePermissionResult(granted: Boolean) {
        if (granted && pendingMicRetry) {
            pendingMicRetry = false
            appContext?.let { main.post { startVoiceLive(it) } }
        } else {
            pendingMicRetry = false
            ExternalLogger.log(TAG, "record audio permission granted=$granted", force = true)
            if (!granted) questionView?.text = "未授予麦克风权限，可直接打字输入"
        }
    }

    /** v8.62: 启动/停止原项目同款连续语音对话（权限由 VoiceLiveService 统一申请）。 */
    private fun startVoiceLive(ctx: Context) {
        val active = VoiceLiveService.toggle(ctx)
        voiceLive = active
        if (!active) {
            onVoiceLiveState("")
            questionView?.text = "已结束语音对话"
        } else {
            questionView?.text = "🎧 语音对话已开启，开口即可说话或插话"
        }
        ExternalLogger.log(TAG, "voice live toggle active=$active", force = true)
    }

    private fun startVoiceRecognition(ctx: Context) {
        if (recognizing) {
            stopVoiceRecognition()
            return
        }
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pendingMicRetry = true
            questionView?.text = "正在申请麦克风权限…"
            try {
                ctx.startActivity(Intent(ctx, VoicePermissionActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) {
                pendingMicRetry = false
                questionView?.text = "麦克风权限申请失败，可直接打字输入"
                ExternalLogger.log(TAG, "voice permission activity FAILED: ${e.message}", force = true)
            }
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
            questionView?.text = "本机无系统语音识别服务，可直接打字输入"
            ExternalLogger.log(TAG, "SpeechRecognizer unavailable", force = true)
            return
        }
        stopVoiceRecognition()
        val sr = try { SpeechRecognizer.createSpeechRecognizer(ctx) } catch (e: Exception) {
            ExternalLogger.log(TAG, "createSpeechRecognizer FAILED: ${e.message}", force = true)
            questionView?.text = "语音引擎初始化失败，可直接打字输入"
            return
        }
        speech = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                recognizing = true
                startMicPulse()
                micView?.text = "🎤 聆听中"
                questionView?.text = "正在听，说完自动发送…"
                ExternalLogger.log(TAG, "voice ready", force = true)
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                stopMicPulse()
                micView?.text = "🎤 识别中"
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val txt = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull().orEmpty()
                if (txt.isNotBlank()) editView?.setText(txt)
            }
            override fun onResults(results: Bundle?) {
                val txt = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull().orEmpty()
                stopVoiceRecognition()
                if (txt.isNotBlank()) {
                    ExternalLogger.log(TAG, "voice result len=${txt.length}", force = true)
                    editView?.setText(txt)
                    submit(ctx, txt)
                } else {
                    questionView?.text = lastQuestionText
                }
            }
            override fun onError(error: Int) {
                stopVoiceRecognition()
                ExternalLogger.log(TAG, "voice error=$error", force = true)
                questionView?.text = "语音识别未完成（$error），可直接打字输入"
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val drive = DriveModeController.isDriveMode()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            // B 层：系统 ASR 可用时的端点参数调优（官方注明部分识别器可能忽略，仅作辅助）
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                if (drive) 800L else 1200L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 800L)
        }
        try {
            sr.startListening(intent)
            ExternalLogger.log(TAG, "voice startListening", force = true)
        } catch (e: Exception) {
            stopVoiceRecognition()
            ExternalLogger.log(TAG, "startListening FAILED: ${e.message}", force = true)
            questionView?.text = "语音启动失败，可直接打字输入"
        }
    }

    private fun stopVoiceRecognition() {
        recognizing = false
        stopMicPulse()
        micView?.text = "🎤 语音"
        try { speech?.stopListening() } catch (_: Throwable) {}
        try { speech?.destroy() } catch (_: Throwable) {}
        speech = null
    }

    private fun startMicPulse() {
        stopMicPulse()
        val v = micView ?: return
        val a = ValueAnimator.ofFloat(1f, 1.10f, 1f).apply {
            duration = 900L
            repeatCount = ValueAnimator.INFINITE
            interpolator = DecelerateInterpolator()
            addUpdateListener { x ->
                val s = x.animatedValue as Float
                v.scaleX = s
                v.scaleY = s
            }
        }
        voicePulse = a
        a.start()
    }

    private fun stopMicPulse() {
        voicePulse?.cancel()
        voicePulse = null
        micView?.scaleX = 1f
        micView?.scaleY = 1f
    }

    private var ttsFinishCallback: (() -> Unit)? = null

    private fun fireTtsFinish() {
        val cb = ttsFinishCallback
        ttsFinishCallback = null
        if (cb != null) main.post { cb() }
    }

    private fun speakQuestion(ctx: Context, onFinished: (() -> Unit)? = null) {
        ttsFinishCallback = onFinished
        val raw = questionView?.text?.toString()?.trim().orEmpty()
        if (raw.isBlank()) {
            fireTtsFinish()
            return
        }
        val plain = raw.replace(Regex("[\\[\\]()*#`|]"), "").take(180)
        AiSpeaker.speak(ctx, PendingStickyBar, plain) { fireTtsFinish() }
    }

    private fun releaseTts() {
        ttsFinishCallback = null
        AiSpeaker.stop(PendingStickyBar)
    }

    /** 在悬浮窗内直接提交回答：立即关窗、清挂起、复用后端续跑，不跳转 AI 窗、不打断进程。 */
    private fun submit(ctx: Context, raw: String) {
        val ans = raw.trim()
        if (ans.isBlank()) return
        // v8.95: 口语化退出本地零 token 立即生效，不再送给模型多耗一轮并等它回「那我退下啦」
        if (isExitUserIntent(ans)) {
            ExternalLogger.log(TAG, "local exit intent -> close bar q=${ans.take(60)}", force = true)
            hide(ctx)
            try { AiConsoleClient.clearPending() } catch (_: Throwable) {}
            ru.queuejw.lumetro.utils.FloatToast.show(
                ctx, "已结束会话", android.widget.Toast.LENGTH_SHORT
            )
            return
        }
        if (!AiConsoleClient.canSubmit()) {
            ExternalLogger.log(TAG, "submit deferred: previous job still running", force = true)
            questionView?.text = "上一条仍在执行，请稍候再发「${ans.take(40)}」"
            return
        }
        ExternalLogger.log(TAG, "inline answer submit len=${ans.length} mode=$barMode q=${ans.take(40)}", force = true)
        if (voiceLive) voiceLive = false
        try {
            val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            editView?.let { imm?.hideSoftInputFromWindow(it.windowToken, 0) }
        } catch (_: Throwable) {}
        hide(ctx)
        try { AiConsoleClient.clearPending() } catch (_: Throwable) {}
        try {
            AiConsoleClient.sendTask(ans, false) { ok, msg ->
                ExternalLogger.log(TAG, "resume sendTask ok=$ok msg=${msg.take(80)}", force = true)
                if (!ok) {
                    try { AiConsoleClient.restorePendingForRetry("发送未成功：$msg（请重试）", barMode) }
                    catch (_: Throwable) {}
                }
            }
        } catch (e: Exception) {
            ExternalLogger.log(TAG, "resume sendTask FAILED: ${e.message}", force = true)
            try { AiConsoleClient.restorePendingForRetry("发送失败：${e.message}（请重试）", barMode) }
            catch (_: Throwable) {}
        }
    }

    private fun buildParams(wm: WindowManager, ctx: Context): WindowManager.LayoutParams {
        val dm = android.graphics.Point().also { wm.defaultDisplay.getSize(it) }
        val statusTop = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                wm.currentWindowMetrics.windowInsets
                    ?.getInsets(WindowInsets.Type.statusBars())?.top ?: dp(ctx, 28)
            }.getOrDefault(dp(ctx, 28))
        } else dp(ctx, 28)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        }
        // v8.60: v8.59 新增 🎤/🔊 两枚 chip 后内容实测约 106dp，固定 104dp
        // 会把底部操作行压裁；改为 WRAP_CONTENT 让窗口高度随内容自适应。
        return WindowManager.LayoutParams(
            dm.x - dp(ctx, 24),
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(ctx, 12)
            y = statusTop + dp(ctx, 6)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) title = "LUMETRO_PENDING_STICKY"
        }
    }

    /** 询问时默认对焦输入框并弹出键盘；等窗口 token 到位后重试，vivo 延时兜底。 */
    private fun focusAndShowKeyboard(ctx: Context, root: LinearLayout) {
        val edit = editView ?: return
        edit.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) main.post { requestKeyboard(ctx, edit) }
        }
        fun tryFocus() {
            if (!AiConsoleClient.isPending() || container !== root) return
            if (!edit.hasFocus()) runCatching { edit.requestFocus() }
            if (edit.windowToken != null) requestKeyboard(ctx, edit)
        }
        main.post { tryFocus() }
        main.postDelayed({ tryFocus() }, 320L)
        main.postDelayed({ tryFocus() }, 700L)
    }

    private fun requestKeyboard(ctx: Context, edit: EditText) {
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        val ok = imm.showSoftInput(edit, 0)
        ExternalLogger.log(TAG, "keyboard show ok=$ok focus=${edit.hasFocus()} token=${edit.windowToken != null}", force = true)
        if (!ok) imm.showSoftInput(edit, InputMethodManager.SHOW_FORCED)
    }

    private fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density).roundToInt()

    /** 1s 看门狗：系统切换/Activity 重建把窗口移除后自动重挂，直到 pending 被清。 */
    private fun scheduleWatch(ctx: Context) {
        cancelWatch()
        val r = object : Runnable {
            override fun run() {
                try {
                    if (!AiConsoleClient.isPending() && !voiceLive) {
                        hide(ctx)
                        return
                    }
                    if (container?.parent == null) {
                        ExternalLogger.log(TAG, "watchdog: re-attach sticky bar", force = true)
                        attach(ctx, AiConsoleClient.pendingQuestion())
                    } else {
                        barMode = AiConsoleClient.pendingMode()
                        headView?.text = headText()
                        container?.let { applyAccent(it) }
                    }
                } catch (e: Exception) {
                    ExternalLogger.log(TAG, "watchdog error: ${e.message}", force = true)
                }
                main.postDelayed(this, 1000L)
            }
        }
        watch = r
        main.postDelayed(r, 1000L)
    }

    private fun cancelWatch() {
        watch?.let { main.removeCallbacks(it) }
        watch = null
    }
}
