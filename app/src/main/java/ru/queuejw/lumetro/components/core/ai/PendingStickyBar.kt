package ru.queuejw.lumetro.components.core.ai

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import ru.queuejw.lumetro.ai.AiConsoleClient
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger
import kotlin.math.roundToInt

// v8.41 P2-9: 收键盘节流，规避 Android 16 InputMethodManager.hideSoftInputFromWindow
// 与 ViewGroup.hasWindowInsetsAnimationCallback 的竞态 NPE（反馈包 20:07:11）。
private var lastHideImeMs = 0L

/**
 * v7.79: 挂起态专用顶层内联问答条，独立于无障碍服务与 AiLogOverlay 生命周期。
 *
 * 交互要求（用户 v7.79 明确）：中途询问不跳转 AI 对话窗，直接在悬浮窗内回答，
 * 回答完立刻关闭悬浮窗，不破坏当前进程与前台应用。
 *
 * 窗口用 TYPE_APPLICATION_OVERLAY，在挂起时后添加，z-order 高于已打开的对话窗；
 * 贴底常驻不随 end 收起，直到用户在条内提交答案 / 新任务 start / 急停。
 * 提交答案后直接调 AiConsoleClient.sendTask(answer) 复用后端续跑链路
 * （_pending_resume_line 注入原目标 + 补充词），零跳转、不打断进程。
 * 纯本地、零 token、不触碰 system 前缀 / 五符号 / HTML / 缓存。
 */
object PendingStickyBar {
    private const val TAG = "PendingBar"

    private val main = Handler(Looper.getMainLooper())
    @Volatile
    private var container: LinearLayout? = null
    @Volatile
    private var requested = false
    private var headView: TextView? = null
    private var questionView: TextView? = null
    private var editView: EditText? = null
    private var appContext: Context? = null
    private var watch: Runnable? = null
    // v8.27: 阶段常驻窗改挂顶部（状态栏下方），彻底绕开 vivo/Android 16 上
    // TYPE_APPLICATION_OVERLAY 的 IME 可见区/insets 测算失效（v8.26 反馈包仍零条
    // ime avoid 实证）。顶部与从底部弹出的软键盘天然不重叠；头部可拖动避开应用顶栏。
    private var lastQuestion = ""
    private var dragStartX = 0
    private var dragStartY = 0
    private var touchStartX = 0f
    private var touchStartY = 0f

    /** 是否已挂上或已请求挂载（供 AiLogOverlay 让位，避免 post 时序竞争造成双条）。 */
    @JvmStatic
    fun isShown(): Boolean = requested || container?.parent != null

    @Volatile
    private var barMode = "slot"
    @Volatile
    private var barHead = ""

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
        // v8.23: 原始文案统一交 attach 里 splitStage（此前 show 先剥掉「阶段 N」抬头，
        // attach 再 splitStage 一次会把 barHead 清空，导致阶段抬头永远显示不出来）。
        main.post { attach(ctx.applicationContext, question) }
    }

    private fun headText(): String =
        if (barHead.isNotBlank()) barHead
        else if (barMode == "pause") "⏸ 任务已暂停 · 再点活动指示器强制停止"
        else if (barMode == "followup") "✅ 已完成 · 下一步？" else "❓ 等你补充 · 直接在此回答"

    private fun hintText(): String = when (barMode) {
        "pause" -> "输入补充指令继续，或再点活动指示器强制停止"
        "followup" -> "阶段内继续下指令，或点结束"
        else -> "输入关键词后发送"
    }

    @JvmStatic
    fun hide(ctx: Context? = null) {
        requested = false
        main.post {
            cancelWatch()
            val c = container ?: return@post
            val app = appContext ?: ctx ?: c.context.applicationContext
            val wm = app?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
            // 收键盘，避免 hide 后残留输入焦点。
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
            lastQuestion = ""
        }
    }

    private fun attach(ctx: Context, rawQuestion: String) {
        val question = splitStage(rawQuestion)
        if (!AiConsoleClient.isPending()) {
            hide(ctx)
            return
        }
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val c = container
        if (c != null && c.parent != null) {
            val fresh = question != lastQuestion
            lastQuestion = question
            headView?.text = headText()
            questionView?.text = question.take(110)
            editView?.hint = hintText()
            // 只有新询问才对焦弹键盘；1s 看门狗的同问题重检不反复抢焦点。
            if (fresh) focusAndShowKeyboard(ctx, c)
            scheduleWatch(ctx)
            return
        }
        val root = buildView(ctx, question)
        val lp = buildParams(wm, ctx)
        try {
            wm.addView(root, lp)
            appContext = ctx
            container = root
            lastQuestion = question
            ExternalLogger.log(TAG, "addView OK pos=TOP x=${lp.x} y=${lp.y} mode=$barMode type=${lp.type} h=${lp.height} q=${question.take(60)}", force = true)
            focusAndShowKeyboard(ctx, root)
            scheduleWatch(ctx)
        } catch (e: Exception) {
            // 顶层窗口权限不足等：回退给无障碍层 AiLogOverlay 常驻兜底。
            requested = false
            ExternalLogger.log(TAG, "addView FAILED: ${e.message} -> fallback AiLogOverlay", force = true)
            try { AiConsoleClient.notifyOverlayFallback() } catch (_: Throwable) {}
        }
    }

    private fun buildView(ctx: Context, question: String): LinearLayout {
        val head = TextView(ctx).apply {
            text = headText()
            textSize = 12f
            setTextColor(Color.parseColor(if (barMode == "followup") "#FF6EE7B7" else "#FF9EF01A"))
            typeface = Typeface.DEFAULT_BOLD
            // v8.27: 顶部常驻条支持按住抬头拖动，避开应用顶栏/搜索框。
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
            text = question.take(110)
            textSize = 11f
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
            background = null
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
        val send = Button(ctx).apply {
            text = "发送"
            textSize = 12f
            setTextColor(Color.parseColor("#FF101010"))
            setBackgroundColor(Color.parseColor("#FF9EF01A"))
            minimumWidth = dp(ctx, 60)
            setOnClickListener { submit(ctx, edit.text.toString()) }
        }
        // v7.80: 明确结束按钮——点它即关闭持续会话，不跳窗、不打断进程。
        val done = Button(ctx).apply {
            text = "结束"
            textSize = 12f
            setTextColor(Color.parseColor("#FFE8E8E8"))
            setBackgroundColor(Color.parseColor("#FF333333"))
            minimumWidth = dp(ctx, 56)
            setOnClickListener {
                ExternalLogger.log(TAG, "inline end button click", force = true)
                hide(ctx)
                try { AiConsoleClient.endSession() } catch (_: Throwable) {}
            }
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(edit, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(send, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(ctx, 32)).apply {
                rightMargin = dp(ctx, 6)
            })
            addView(done, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(ctx, 32)))
        }
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#F2121212"))
            setPadding(dp(ctx, 14), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8))
            addView(head, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(q, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(ctx, 6)
            })
            addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    /** 在悬浮窗内直接提交回答：立即关窗、清挂起、复用后端续跑，不跳转 AI 窗、不打断进程。 */
    private fun submit(ctx: Context, raw: String) {
        val ans = raw.trim()
        if (ans.isBlank()) return
        // v7.80: 上一条 job 仍在运行时不吞输入——保留问答条与输入内容，提示稍候再发。
        if (!AiConsoleClient.canSubmit()) {
            ExternalLogger.log(TAG, "submit deferred: previous job still running", force = true)
            questionView?.text = "上一条仍在执行，请稍候再发「${ans.take(40)}」"
            return
        }
        ExternalLogger.log(TAG, "inline answer submit len=${ans.length} mode=$barMode q=${ans.take(40)}", force = true)
        // 立刻收键盘、关闭悬浮窗，避免任何 Activity/窗口重建。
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
                    // 后端未接受（重复提交/连接异常等）：恢复挂起态并重挂问答条，不吞用户指令。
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
        // v8.27: 阶段常驻窗置顶（状态栏下方），软键盘从底部弹出不遮挡；
        // 不设 FLAG_NOT_FOCUSABLE：输入框需获取焦点以唤起输入法；
        // NOT_TOUCH_MODAL 保证条外触摸仍穿透给下层应用。
        return WindowManager.LayoutParams(
            dm.x,
            dp(ctx, 104),
            type,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = statusTop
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
        if (!ok) {
            imm.showSoftInput(edit, InputMethodManager.SHOW_FORCED)
        }
    }

    private fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density).roundToInt()

    /** 1s 看门狗：系统切换/Activity 重建把窗口移除后自动重挂，直到 pending 被清。 */
    private fun scheduleWatch(ctx: Context) {
        cancelWatch()
        val r = object : Runnable {
            override fun run() {
                try {
                    if (!AiConsoleClient.isPending()) {
                        hide(ctx)
                        return
                    }
                    if (container?.parent == null) {
                        ExternalLogger.log(TAG, "watchdog: re-attach sticky bar", force = true)
                        attach(ctx, AiConsoleClient.pendingQuestion())
                    } else {
                        barMode = AiConsoleClient.pendingMode()
                        headView?.text = headText()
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
