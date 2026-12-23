package ru.queuejw.lumetro.web

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.EditText
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * v6.58: 手动编程——录制悬浮球 + getevent 触摸轨迹采集（纯本地、零 token）。
 *
 * 设计红线：
 * - 全部在 native 层，不碰 codexd.py 的 system/缓存前缀、五符号、DEVICE_ACTIONS；
 *   录制产物是 stepsJson，走既有 FlowRunner→DeviceBridge→PhoneControl 回放，不发模型。
 * - 悬浮球用无障碍服务的 TYPE_ACCESSIBILITY_OVERLAY（无需额外授权弹窗）。
 * - 原始触摸轨迹经 Shizuku 执行 getevent 读取（无障碍服务无 onTouchEvent 回调、
 *   全屏 overlay 又会吞触摸，getevent 是唯一不影响用户操作且能拿多指的通道）。
 *
 * 交互：
 * - 点击悬浮球：开始/结束录制（结束即把流程归档到快捷列表，自包含、可微调）。
 * - 长按悬浮球：插入一个"输入文字"步骤（overlay 输入框，回放走 text 动作）。
 * - 录制期间用户正常操作手机：点击/滑动/长按/拖动/双指/三指/启动应用均被识别为步骤。
 */
object GestureRecorder {

    private const val TAG = "GestureRecorder"
    private val main = Handler(Looper.getMainLooper())
    private var service: AccessibilityService? = null
    private var wm: WindowManager? = null
    private var ball: View? = null
    private var ballLabel: TextView? = null
    private var ballLp: WindowManager.LayoutParams? = null

    @Volatile
    private var recording = false

    private val steps = JSONArray()
    private var title = "手动编程"
    private var lastPkg = ""
    private var reader: TouchTraceReader? = null

    /** 录制结束回调（供前端刷新/提示；可为空）。Java 友好的单方法接口。 */
    interface FinishCallback { fun onFinish(count: Int, title: String) }
    @Volatile
    var finishCallback: FinishCallback? = null

    fun attach(svc: AccessibilityService) {
        service = svc
        wm = svc.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    }

    fun detach() {
        try { reader?.stop() } catch (t: Throwable) {}
        reader = null
        try { ball?.let { wm?.removeView(it) } } catch (t: Throwable) {}
        try { inputOverlay?.let { wm?.removeView(it) } } catch (t: Throwable) {}
        ball = null; ballLabel = null; ballLp = null; inputOverlay = null
        if (recording) finishInternal()
        service = null; wm = null
    }

    fun isRecording(): Boolean = recording

    /** 由前端「手动编程」按钮触发：显示悬浮球并立即开始录制。 */
    fun startFromUi(defaultTitle: String = "手动编程") {
        main.post {
            title = if (defaultTitle.isBlank()) "手动编程" else defaultTitle
            ensureBall()
            if (!recording) beginRecording()
        }
    }

    /** 前端再次点击按钮：结束录制（若正在录制）。 */
    fun toggleFromUi() {
        main.post {
            if (!ballShown()) ensureBall()
            if (recording) finishInternal() else beginRecording()
        }
    }

    private fun ballShown(): Boolean = ball != null && ball?.parent != null

    private fun ensureBall() {
        val svc = service ?: return
        val manager = wm ?: return
        if (ballShown()) return
        val ctx = svc.applicationContext

        val label = TextView(ctx).apply {
            text = "●"; textSize = 16f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; isClickable = false
        }
        ballLabel = label
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E6236BDA")); setStroke(2, Color.WHITE)
            }
            // 缩小视觉球 48dp→38dp：占位更小、遮挡更少，仍保留可点区域
            addView(label, LinearLayout.LayoutParams(dp(38), dp(38)))
            alpha = 0.92f
        }
        ball = container

        val lp = WindowManager.LayoutParams(
            dp(44), dp(44),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = svc.resources.displayMetrics.widthPixels - dp(70)
            y = (svc.resources.displayMetrics.heightPixels * 0.32f).toInt()
        }
        ballLp = lp

        // 跟手关键：用屏幕绝对坐标(rawX/rawY)记位移基准，与悬浮球自身位置解耦。
        // 旧实现用 ev.x/ev.y(相对 view 坐标)：view 一移动，触点相对坐标就回跳，
        // dx 随 updateViewLayout 形成反馈震荡 → 视觉上抖动、不跟手。
        var startRawX = 0f; var startRawY = 0f; var startX = 0; var startY = 0
        var dragging = false; var downT = 0L; var longFired = false
        container.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = ev.rawX; startRawY = ev.rawY; startX = lp.x; startY = lp.y
                    downT = System.currentTimeMillis(); dragging = false; longFired = false; true
                }
                MotionEvent.ACTION_MOVE -> {
                    // 位移 = 当前屏幕触点 - 按下时屏幕触点，不再受 view 自身移动影响
                    val dx = ev.rawX - startRawX; val dy = ev.rawY - startRawY
                    if (!dragging && (kotlin.math.abs(dx) > dp(8) || kotlin.math.abs(dy) > dp(8))) dragging = true
                    if (dragging) {
                        lp.x = startX + kotlin.math.round(dx).toInt()
                        lp.y = startY + kotlin.math.round(dy).toInt()
                        try { wm?.updateViewLayout(v, lp) } catch (t: Throwable) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val dur = System.currentTimeMillis() - downT
                    if (!dragging && dur >= 550L) { longFired = true; if (recording) promptTextInput() }
                    if (!dragging && !longFired) { if (recording) finishInternal() else beginRecording() }
                    true
                }
                else -> true
            }
        }
        try { manager.addView(container, lp) } catch (t: Throwable) {}
        refreshBallUi()
    }

    private fun refreshBallUi() {
        main.post {
            ballLabel?.text = if (recording) "■" else "●"
            (ball?.background as? GradientDrawable)?.setColor(
                Color.parseColor(if (recording) "#E6E5484B" else "#E6236BDA"))
        }
    }

    private fun beginRecording() {
        while (steps.length() > 0) steps.remove(steps.length() - 1)
        recording = true
        lastPkg = try { ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService.getInstance()?.currentForegroundPackage() ?: "" } catch (t: Throwable) { "" }
        refreshBallUi()
        toast("开始录制：正常操作手机，点悬浮球结束")
        // 启动 getevent 轨迹采集
        val ctx = service?.applicationContext
        if (ctx != null) {
            reader = TouchTraceReader(ctx, steps, ::ballArea, ::isRecording).also { it.start() }
        }
    }

    private fun finishInternal() {
        if (!recording) return
        recording = false
        try { reader?.stop() } catch (t: Throwable) {}
        reader = null
        val cnt = steps.length()
        if (cnt > 0) {
            archiveToShortcut()
            toast("已归档手动编程到快捷栏：$title · $cnt 步")
        } else {
            toast("未记录到任何动作，已取消")
        }
        try { finishCallback?.onFinish(cnt, title) } catch (t: Throwable) {}
        // 录制结束后自动隐藏悬浮球；再次录制会经 startFromUi/toggleFromUi 的 ensureBall 重建
        hideBall()
    }

    /** 录制结束后隐藏悬浮球，并清空引用（重复调用安全）。 */
    private fun hideBall() {
        main.post {
            // 若隐藏动作排队期间用户又重新开始录制，则不移除（避免误删新球）
            if (recording || ball == null) return@post
            try { ball?.let { wm?.removeView(it) } } catch (t: Throwable) {}
            ball = null; ballLabel = null; ballLp = null
        }
    }

    /** 供 reader 过滤悬浮球/输入框区域的触摸。返回 (x1,y1,x2,y2) 屏幕矩形列表。 */
    private fun ballArea(): List<IntArray> {
        val out = ArrayList<IntArray>()
        ballLp?.let { out.add(intArrayOf(it.x - dp(6), it.y - dp(6), it.x + dp(50), it.y + dp(50))) }
        return out
    }

    // ===== 前台包名变化 → openapp 步骤 =====
    fun onForegroundPackage(pkg: String) {
        if (!recording || pkg.isBlank() || pkg == lastPkg) return
        lastPkg = pkg
        if (pkg.contains("lumetro") || pkg.contains("launcher") ||
            pkg.contains("systemui") || pkg == "com.android.shell") return
        val o = JSONObject().apply {
            put("action", "openapp"); put("arg", pkg)
            put("label", "启动应用 $pkg"); put("type", "openapp"); put("wait_ms", 300)
        }
        synchronized(steps) { steps.put(o) }
    }

    /** 长按悬浮球：用 overlay 输入框插入 text 步骤。 */
    private var inputOverlay: View? = null
    private fun promptTextInput() {
        val svc = service ?: return
        val manager = wm ?: return
        main.post {
            try {
                if (inputOverlay?.parent != null) return@post
                val ctx = svc.applicationContext
                val input = EditText(ctx).apply {
                    hint = "要输入的文字"; isSingleLine = true
                    setTextColor(Color.parseColor("#222222")); setBackgroundColor(Color.WHITE)
                    isFocusableInTouchMode = true
                }
                val ok = TextView(ctx).apply {
                    text = "插入"; setTextColor(Color.WHITE); textSize = 16f
                    setPadding(dp(16), dp(8), dp(16), dp(8)); setBackgroundColor(Color.parseColor("#236BD6"))
                }
                val cancel = TextView(ctx).apply {
                    text = "取消"; setTextColor(Color.parseColor("#666666")); textSize = 16f
                    setPadding(dp(16), dp(8), dp(16), dp(8))
                }
                val bar = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL; setBackgroundColor(Color.parseColor("#F2F2F5"))
                    addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(dp(10), dp(10), dp(4), dp(10)) })
                    addView(ok, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(4), dp(10), dp(4), dp(10)) })
                    addView(cancel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(4), dp(10), dp(10), dp(10)) })
                }
                val box = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#F2F2F5")); addView(bar)
                }
                val lp = WindowManager.LayoutParams(
                    (svc.resources.displayMetrics.widthPixels * 0.94f).toInt(),
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                    else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = svc.resources.displayMetrics.heightPixels / 3 }
                fun close() { try { manager.removeView(box) } catch (t: Throwable) {}; inputOverlay = null }
                ok.setOnClickListener {
                    val text = input.text?.toString()?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        val o = JSONObject().apply {
                            put("action", "text"); put("arg", text)
                            put("label", "输入：${text.take(16)}"); put("type", "text"); put("wait_ms", 300)
                        }
                        synchronized(steps) { steps.put(o) }
                        toast("已插入输入步骤")
                    }
                    close()
                }
                cancel.setOnClickListener { close() }
                inputOverlay = box
                try { manager.addView(box, lp) } catch (t: Throwable) { inputOverlay = null; toast("无法弹出输入框：${t.message}") }
            } catch (t: Throwable) { toast("无法弹出输入框：${t.message}") }
        }
    }

    /** 归档：写 TaskReplayStore + 烘焙进快捷栏（自包含，复用既有微调）。 */
    private fun archiveToShortcut() {
        val ctx = service?.applicationContext ?: return
        try {
            val stepsJson = synchronized(steps) { steps.toString() }
            val store = TaskReplayStore.getInstance(ctx)
            var recTitle = title
            var id = store.add(recTitle, "[]", stepsJson)
            if (id.isBlank()) {
                recTitle = "$title ${SimpleDateFormat("HHmmss", Locale.getDefault()).format(java.util.Date())}"
                id = store.add(recTitle, "[]", stepsJson)
            }
            if (id.isBlank()) return
            val tr = store.get(id) ?: return
            val baked = TaskReplayStore.packForShortcut(tr)
            val exists = ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Companion
                .getInstance(ctx).listFree().any { b ->
                    b.type == ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.AI_TASK &&
                            id == TaskReplayStore.shortcutId(b.value)
                }
            if (!exists) {
                val binding = ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding(
                    ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.AI_TASK,
                    baked, tr.title, "")
                ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Companion
                    .getInstance(ctx).addFree(binding)
            }
        } catch (t: Throwable) { toast("归档失败：${t.message}") }
    }

    private fun toast(msg: String) {
        main.post {
            try {
                ru.queuejw.lumetro.utils.FloatToast.show(service?.applicationContext ?: return@post, msg, android.widget.Toast.LENGTH_SHORT)
            } catch (t: Throwable) {}
        }
    }

    internal fun dp(v: Int): Int {
        val d = service?.resources?.displayMetrics?.density ?: 1f
        return (v * d).toInt()
    }
}
