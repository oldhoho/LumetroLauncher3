package ru.queuejw.lumetro.ai

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import ru.queuejw.lumetro.components.core.ai.KeyboardVoiceBubble
import ru.queuejw.lumetro.components.core.ai.PendingStickyBar
import ru.queuejw.lumetro.components.freeform.WorkbenchManager
import ru.queuejw.lumetro.components.freeform.WorkbenchSettingsActivity
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger
import ru.queuejw.lumetro.web.WebConsoleActivity
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 原生 AI 对话窗 —— 一比一复刻 CodexWeb 网页端的「对话区」。
 *
 * 与旧版 [AiChatOverlay] 的区别：旧版是多年累积的深色控制台，塞了设置面板、
 * 工作模式条、诊断栏、余额、主题、TTS 等一堆与对话无关的东西；本类只做一件事：
 * 把 Web 端 `.chatScroll` + `.composer` 那一块原样搬到原生，视觉、配色、流式、
 * 开关、会话都对齐网页端。设置类能力不在这里重造，统一留三个入口跳出去：
 * 完整 Web 端、原生服务控制台、启动器设置。
 *
 * 数据流完全复用 [AiConsoleClient]：会话、SSE 流式、token/命中率、模式开关、
 * 附件等都与 Web 端同源，缓存命中的 system 前缀不受影响。
 *
 * 窗口以独立 TYPE_APPLICATION_OVERLAY 呈现，[windowBounds] 非空时按工作台面板
 * 参数定位尺寸（竖屏 AI 窗），为空时全屏兼容。
 */
@SuppressLint("ViewConstructor")
class NativeAiChatWindow(
    private val ctx: Context,
    private val windowBounds: Rect? = null,
    /** show() 时实时拉取窗口位置/尺寸；非空则覆盖静态 windowBounds（设置改后能立即生效） */
    private val boundsProvider: (() -> Rect)? = null,
    private val onAppQuery: ((String) -> Unit)? = null,
    private val onClose: (() -> Unit)? = null,
    private val onPickFile: (() -> Unit)? = null,
) : FrameLayout(ctx) {

    companion object {
        /** 当前存活的 AI 窗弱引用，供工作台/手势等外部操作主动收起（外部触摸到不了本窗） */
        private var activeRef: java.lang.ref.WeakReference<NativeAiChatWindow>? = null

        /** 工作台/手势条等外部操作时调用：只要 AI 窗可见就收起，并清掉宿主搜索态 */
        @JvmStatic
        fun hideActive() {
            val w = activeRef?.get() ?: return
            if (w.isVisible()) {
                w.dismissKeyboard()
                w.hide()
                w.onClose?.invoke()
            }
        }

    }

    // ------------------------------------------------------------------
    // 主题色：取自 Web index.html 的 design tokens。字段名与浅色常量保持一致，
    // 切换日/夜/跟随系统时由 applyThemeColors() 重新赋值，所有引用点零改动。
    // ------------------------------------------------------------------
    private var C_BG = "#FFFFFF"
    private var C_SIDER = "#F9FAFB"
    private var C_BORDER = "#E5E7EB"
    private var C_BRAND = "#3964FE"
    private var C_BRAND_SOFT = "#EDF3FE"
    private var C_TEXT = "#0F1115"
    private var C_TEXT2 = "#61666B"
    private var C_TEXT3 = "#81858C"
    private var C_BUBBLE = "#EDF3FE"
    private var C_ERR = "#EC1313"
    private var C_CODE_BG = "#F3F4F6"

    /** Web 主题三态：light / dark / auto，存 SharedPreferences（key 与 Web 一致） */
    private val themePrefs by lazy { ctx.getSharedPreferences("codexweb", Context.MODE_PRIVATE) }
    private var themeMode: String
        get() = themePrefs.getString("cx.theme", "light") ?: "light"
        set(v) = themePrefs.edit().putString("cx.theme", v).apply()

    private val handler = Handler(Looper.getMainLooper())
    private fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).roundToInt()
    private fun sp(v: Float) = v * ctx.resources.displayMetrics.scaledDensity
    private fun color(hex: String) = Color.parseColor(hex)

    // ------------------------------------------------------------------
    // Web 同款矢量线性图标：直接复刻 index.html 里的 <symbol> path 数据，
    // 用 Path 描边绘制（stroke/fill=none/stroke-width=1.8），不再用 emoji。
    // ------------------------------------------------------------------
    private object Ico {
        // 全部只用 M/L/H/V/Z 折线命令，供上面的极简解析器绘制（线性 stroke 风格，对齐 Web）
        const val MENU = "M3 6H21M3 12H21M3 18H21"
        const val SEARCH = "M12 4H7L4 7V12L7 16H12L16 12V7L12 4ZM17 17H21"
        const val LOGO = "M12 3L14 9L18 12L14 15L12 21L10 15L6 12L10 9L12 3Z"
        const val PLUS = "M12 5V19M5 12H19"
        const val TERMINAL = "M4 6H20V18H4ZM7 10L10 12L7 14M12 15H17"
        const val FILES = "M4 6H10L12 8H20V18H4Z"
        const val PROMPT = "M4 6H20M4 11H14M4 16H15M15 19L17 21L21 17"
        const val SESSIONS = "M5 3H19V19H5ZM8 7H16M8 11H16M8 15H13"
        const val FILE = "M14 3H6V21H18V8ZM14 3V8H19"
        const val SETTINGS = "M9 12H15M12 9V15"
        const val MOON = "M17 16H13L11 13L8 15L6 12L9 7L13 5L17 8L18 12L17 16Z"
        const val SUN = "M12 8V16M8 12H16M10 10L14 14M14 10L10 14"
        const val CLOSE = "M6 6L18 18M18 6L6 18"
        const val LOGIN = "M14 4H19V20H14M10 17L5 12L10 7M5 12H15"
    }

    /** 极简 SVG path 解析器：支持 M L H V Z，自维护游标（currentPoint 非公开 API）。 */
    private fun svgPath(d: String): Path {
        val p = Path()
        val tokens = d.replace(',', ' ').trim().split(Regex("\\s+"))
        var i = 0
        var cmd = ' '
        var cx = 0f
        var cy = 0f
        fun num(): Float = tokens.getOrNull(i++)?.toFloatOrNull() ?: 0f
        while (i < tokens.size) {
            val t = tokens[i]
            if (t[0].isLetter()) { cmd = t[0].uppercaseChar(); i++ }
            when (cmd) {
                'M' -> { cx = num(); cy = num(); p.moveTo(cx, cy) }
                'L' -> { cx = num(); cy = num(); p.lineTo(cx, cy) }
                'H' -> { cx = num(); p.lineTo(cx, cy) }
                'V' -> { cy = num(); p.lineTo(cx, cy) }
                'Z' -> p.close()
            }
        }
        return p
    }

    /** 生成矢量图标 Drawable（24 viewBox，stroke 1.8 round，与 Web .ic 一致） */
    private fun svgDrawable(d: String, tintHex: String): Drawable {
        val path = svgPath(d)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = color(tintHex)
            strokeWidth = 1.8f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        return object : Drawable() {
            override fun draw(canvas: Canvas) {
                canvas.save()
                canvas.scale(bounds.width() / 24f, bounds.height() / 24f)
                canvas.drawPath(path, paint)
                canvas.restore()
            }
            override fun setAlpha(a: Int) { paint.alpha = a; invalidateSelf() }
            override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf; invalidateSelf() }
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    /** 生成矢量图标 ImageView（用于独立放置的图标，如顶栏/brand） */
    private fun iconView(d: String, tintHex: String, sizeDp: Int = 16): ImageView =
        ImageView(ctx).apply {
            val px = dp(sizeDp)
            setImageDrawable(svgDrawable(d, tintHex))
            layoutParams = LinearLayout.LayoutParams(px, px)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }

    /** 主题三态应用：light / dark / auto（跟随系统）。来自 Web body[data-theme] tokens。 */
    private fun applyThemeColors() {
        val dark = when (themeMode) {
            "dark" -> true
            "auto" -> (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
            else -> false
        }
        if (dark) {
            C_BG = "#151517"; C_SIDER = "#1B1B1C"; C_BORDER = "#303033"
            C_BRAND = "#5686FE"; C_BRAND_SOFT = "#283142"; C_TEXT = "#F9FAFB"
            C_TEXT2 = "#CFD3D6"; C_TEXT3 = "#81858C"; C_BUBBLE = "#2C2C2E"
            C_ERR = "#F25A5A"; C_CODE_BG = "#1B1B1C"
        } else {
            C_BG = "#FFFFFF"; C_SIDER = "#F9FAFB"; C_BORDER = "#E5E7EB"
            C_BRAND = "#3964FE"; C_BRAND_SOFT = "#EDF3FE"; C_TEXT = "#0F1115"
            C_TEXT2 = "#61666B"; C_TEXT3 = "#81858C"; C_BUBBLE = "#EDF3FE"
            C_ERR = "#EC1313"; C_CODE_BG = "#F3F4F6"
        }
    }

    private lateinit var topTitle: TextView
    private lateinit var topSub: TextView
    private lateinit var welcome: LinearLayout
    private lateinit var chatList: LinearLayout
    private lateinit var chatScroll: ScrollView
    private lateinit var inputBox: EditText
    private var inputBoxContainer: LinearLayout? = null
    private lateinit var sendBtn: TextView
    private lateinit var stopBtn: TextView
    private lateinit var thinkBtn: TextView
    private lateinit var searchBtn: TextView
    private lateinit var runMeter: TextView
    private lateinit var menuAnchor: View
    private lateinit var diagView: TextView
    private lateinit var searchIconTop: View
    private lateinit var modeIconTop: View
    // 抽屉侧栏（一比一复刻 Web .sider）
    private lateinit var drawer: LinearLayout
    private lateinit var drawerMask: View
    private var drawerOpen = false
    private lateinit var sessionListBox: LinearLayout
    private lateinit var sessionScroll: ScrollView
    private lateinit var themeToggleLabel: TextView
    private lateinit var themeToggleIcon: ImageView

    private var menuPopup: PopupWindow? = null
    private var windowManager: WindowManager? = null
    private var windowAdded = false
    /** 本次 show 实际采用的窗口边界（show 时实时拉取，设置改后立即生效） */
    private var activeBounds: Rect? = null
    /** 键盘检测：global layout 即时触发 + 轮询兜底，两者共用 applyImeLayout 防抖 */
    private var imeWatcher: ViewTreeObserver.OnGlobalLayoutListener? = null
    private var imePoll: Runnable? = null
    private var keyboardOpen = false
    private var appliedImeHeight = 0
    private var fullWindowHeight = 0

    private var followIntent = true
    private var forceScrollNext = false
    private var renderedSid = ""
    private var renderedCount = -1
    private var lastSig = ""
    private var headerWasRunning = false
    private var runningSince = 0L
    private var bubbleRefs = mutableListOf<BubbleRef>()

    private data class BubbleRef(
        val wrap: LinearLayout,
        val body: TextView,
        val reasonBody: TextView?,
        val reasonDet: TextView?,
        val procBody: TextView?,
        val sig: String,
        var text: String,
        var reasoning: String,
        var process: String,
    )

    private val renderListener: () -> Unit = { render() }

    private val ticker = object : Runnable {
        override fun run() {
            if (!isVisible() || !AiConsoleClient.running) return
            updateRunMeter()
            handler.postDelayed(this, 1000)
        }
    }

    init {
        isClickable = true
        setBackgroundColor(color(C_BG))
        visibility = GONE
        buildUi()
    }

    // ------------------------------------------------------------------
    // UI 构建：对齐 Web 端 topbar / welcome / chatScroll / composer
    // ------------------------------------------------------------------
    private fun buildUi() {
        applyThemeColors()
        // FrameLayout 根：主区(.main) + 抽屉(.sider) + 遮罩(.drawerMask)，与 Web .frame 一致
        val root = FrameLayout(ctx).apply {
            setBackgroundColor(color(C_BG))
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        val main = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        main.addView(buildTopbar())

        diagView = TextView(ctx).apply {
            textSize = 10f
            setTextColor(color(C_TEXT3))
            setPadding(dp(16), dp(3), dp(12), dp(3))
            setBackgroundColor(color(C_SIDER))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        main.addView(diagView)

        // chatScroll：欢迎页与消息列表互斥，与 Web 的 .sessionView.empty 逻辑一致
        chatList = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        chatScroll = ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            isVerticalScrollBarEnabled = false
            var downY = 0f
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { followIntent = false; downY = ev.y }
                    MotionEvent.ACTION_MOVE -> {
                        if (abs(ev.y - downY) > dp(8)) {
                            followIntent = false
                            scrollTo(scrollX, scrollY) // 打断平滑滚动
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        followIntent = !v.canScrollVertically(1)
                }
                false
            }
            setOnClickListener { dismissKeyboard() }
            addView(chatList)
        }
        main.addView(chatScroll)

        welcome = buildWelcome()
        main.addView(welcome, 2) // 插在 chatScroll 之上，空会话时盖住消息列表

        main.addView(buildComposer())
        root.addView(main)

        // 遮罩：Web .drawerMask，点击收起抽屉
        drawerMask = View(ctx).apply {
            setBackgroundColor(Color.parseColor("#55000000"))
            visibility = GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setOnClickListener { closeDrawer() }
        }
        root.addView(drawerMask)

        // 抽屉侧栏：Web .sider（288dp，translateX(-100%) 默认隐藏）
        drawer = buildSidebar().apply {
            layoutParams = FrameLayout.LayoutParams(dp(268),
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START)
            translationX = (-dp(268)).toFloat()
        }
        root.addView(drawer)

        addView(root, LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun openDrawer() {
        if (drawerOpen) return
        dismissKeyboard()
        drawerOpen = true
        drawerMask.visibility = VISIBLE
        drawer.animate().translationX(0f).setDuration(200).start()
        refreshSessionList()
    }

    private fun closeDrawer() {
        if (!drawerOpen) return
        drawerOpen = false
        drawer.animate().translationX((-dp(268)).toFloat()).setDuration(200).start()
        drawerMask.visibility = GONE
    }

    /**
     * 抽屉侧栏：一比一复刻 Web 的 .sider。
     * brand（LOGO + CODEX WEB / WORKSPACE + 收起）+ 新建会话 + 置顶/最近会话
     * + 系统分组（搜索会话 / 会话管理 / 启动器设置 / 日夜间模式 / Web端 / 控制台）。
     * Web 里用不到的功能项（终端/文件/抓包/APK/DIY/手机控制/提示词库/审查/说明/退出控制台）不搬。
     */
    private fun buildSidebar(): LinearLayout {
        val side = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(C_SIDER))
        }

        // brand（.brand）：logo + CODEX WEB / WORKSPACE + 收起按钮
        val brand = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(color(C_SIDER))
            setPadding(dp(12), dp(10), dp(8), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52))
        }
        brand.addView(TextView(ctx).apply {
            text = "✦"; textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(color(C_BRAND))
            }
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
        })
        val brandText = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { leftMargin = dp(9) }
        }
        brandText.addView(TextView(ctx).apply {
            text = "CODEX WEB"; textSize = 12f; setTextColor(color(C_TEXT))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        brandText.addView(TextView(ctx).apply {
            text = "WORKSPACE"; textSize = 9f; setTextColor(color(C_TEXT3))
        })
        brand.addView(brandText)
        brand.addView(ImageView(ctx).apply {
            setImageDrawable(object : Drawable() {
                val p = svgPath(Ico.MENU)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE; color = color(C_TEXT2)
                    strokeWidth = 1.8f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
                }
                val px = dp(18)
                override fun draw(c: Canvas) { c.save(); c.scale(bounds.width()/24f, bounds.height()/24f); c.drawPath(p, paint); c.restore() }
                override fun setAlpha(a: Int) { paint.alpha = a; invalidateSelf() }
                override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf; invalidateSelf() }
                override fun getOpacity() = PixelFormat.TRANSLUCENT
            })
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
            setOnClickListener { closeDrawer() }
        })
        side.addView(brand)

        // 新建会话（.newChat）：描边品牌色
        side.addView(TextView(ctx).apply {
            text = "新建会话"; textSize = 12.5f; setTextColor(color(C_BRAND))
            gravity = Gravity.CENTER; setCompoundDrawablesWithIntrinsicBounds(svgDrawable(Ico.PLUS, C_BRAND), null, null, null)
            compoundDrawablePadding = dp(6); setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(9).toFloat(); setColor(color(C_BRAND_SOFT))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(38)
            ).apply { leftMargin = dp(10); rightMargin = dp(10); topMargin = dp(6); bottomMargin = dp(4) }
            setOnClickListener {
                closeDrawer()
                AiConsoleClient.newSession { _, msg ->
                    ru.queuejw.lumetro.utils.FloatToast.show(ctx, msg, Toast.LENGTH_SHORT)
                    forceScrollNext = true; render(); refreshSessionList()
                }
            }
        })

        // 会话列表（置顶 + 最近），可滚动
        sessionListBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        sessionScroll = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(sessionListBox)
        }
        side.addView(sessionScroll)

        // 系统分组（.navGroup）：navLabel + 若干 navItem
        fun navLabel(text: String) = TextView(ctx).apply {
            this.text = text; textSize = 10f; setTextColor(color(C_TEXT3))
            setPadding(dp(18), dp(10), dp(10), dp(4))
        }
        fun navItem(icon: String, label: String, tint: String = C_TEXT2, click: () -> Unit): TextView =
            TextView(ctx).apply {
                this.text = label; textSize = 12f; setTextColor(color(tint))
                gravity = Gravity.CENTER_VERTICAL
                setCompoundDrawablesWithIntrinsicBounds(svgDrawable(icon, tint), null, null, null)
                compoundDrawablePadding = dp(11); setPadding(dp(18), dp(8), dp(10), dp(8))
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(36))
                setOnClickListener { click() }
            }

        val sysGroup = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        sysGroup.addView(navLabel("系统"))
        sysGroup.addView(navItem(Ico.SEARCH, "搜索会话") { closeDrawer(); showSessionSearch() })
        sysGroup.addView(navItem(Ico.SESSIONS, "会话管理") { closeDrawer(); showSessionManager() })
        sysGroup.addView(navItem(Ico.SETTINGS, "启动器设置") { closeDrawer(); openLauncherSettings() })
        // 日夜间模式切换：三态循环，图标/文案随主题变化（与 Web #themeToggle 一致）
        val themeRow = navItem(Ico.MOON, "夜间模式") { cycleTheme() }
        themeToggleLabel = themeRow
        sysGroup.addView(themeRow)
        sysGroup.addView(navItem(Ico.LOGIN, "Web 端（局域网）", C_BRAND) { closeDrawer(); openWeb(false) })
        sysGroup.addView(navItem(Ico.TERMINAL, "控制台") { closeDrawer(); openWeb(true) })
        side.addView(sysGroup)

        // 底部收起项
        side.addView(navItem(Ico.CLOSE, "收起面板", C_TEXT3) {
            closeDrawer(); dismissKeyboard(); hide(); onClose?.invoke()
        })

        updateThemeToggleUi()
        return side
    }

    /** 三态循环 light → dark → auto，与 Web #themeToggle 一致；切换后重建 UI 使颜色生效。 */
    private fun cycleTheme() {
        val order = listOf("light", "dark", "auto")
        themeMode = order[(order.indexOf(themeMode) + 1) % order.size]
        val name = when (themeMode) { "dark" -> "深色"; "auto" -> "跟随系统"; else -> "浅色" }
        ru.queuejw.lumetro.utils.FloatToast.show(ctx, "主题：$name", Toast.LENGTH_SHORT)
        closeDrawer()
        rebuildForTheme()
    }

    private fun updateThemeToggleUi() {
        if (!::themeToggleLabel.isInitialized) return
        val dark = themeMode == "dark" || (themeMode == "auto" &&
                (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES)
        themeToggleLabel.text = if (dark) "日间模式" else "夜间模式"
        themeToggleLabel.setCompoundDrawablesWithIntrinsicBounds(
            svgDrawable(if (dark) Ico.SUN else Ico.MOON, C_TEXT2), null, null, null)
    }

    /** 重建整棵 UI 让新主题色生效（保留窗口、监听器不变）。 */
    private fun rebuildForTheme() {
        removeAllViews()
        buildUi()
        render()
        refreshSessionList()
    }

    /** Web 同款顶栏：☰汉堡（打开抽屉）+ LOGO·对话/token + 右🔍搜索 + 模式按钮 */
    private fun buildTopbar(): View {
        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(9), dp(8), dp(8))
            setBackgroundColor(color(C_BG))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        fun iconBtn(d: String, tint: String, click: () -> Unit): ImageView = ImageView(ctx).apply {
            setImageDrawable(object : Drawable() {
                val p = svgPath(d)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE; color = color(tint)
                    strokeWidth = 1.8f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
                }
                val sz = dp(18)
                override fun draw(c: Canvas) { c.save(); c.scale(bounds.width()/24f, bounds.height()/24f); c.drawPath(p, paint); c.restore() }
                override fun setAlpha(a: Int) { paint.alpha = a; invalidateSelf() }
                override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf; invalidateSelf() }
                override fun getOpacity() = PixelFormat.TRANSLUCENT
            })
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
            setOnClickListener { click() }
        }

        // 汉堡：打开抽屉（Web .menuOnly #menuBtn）
        bar.addView(iconBtn(Ico.MENU, C_TEXT2) { openDrawer() })

        // 标题区：LOGO + 对话（.tbTitle）
        val titleCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { leftMargin = dp(6); rightMargin = dp(6) }
        }
        titleCol.addView(iconView(Ico.LOGO, C_BRAND, 16))
        val titleText = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        topTitle = TextView(ctx).apply {
            text = "对话"; textSize = 14f; setTextColor(color(C_TEXT))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }
        topSub = TextView(ctx).apply {
            text = "token · 等待输入"; textSize = 9.5f; setTextColor(color(C_TEXT3))
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }
        titleText.addView(topTitle); titleText.addView(topSub)
        titleCol.addView(titleText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .apply { leftMargin = dp(6) })
        bar.addView(titleCol)

        // 右上角：搜索图标（.iconBtn #searchBtn）+ 模式按钮（.modeBtn #modeBtn）
        searchIconTop = iconBtn(Ico.SEARCH, C_TEXT2) { showSessionSearch() }
        bar.addView(searchIconTop)
        modeIconTop = TextView(ctx).apply {
            text = "模式"; textSize = 12f; setTextColor(color(C_TEXT))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER; setPadding(dp(8), dp(4), dp(9), dp(4))
            setCompoundDrawablesWithIntrinsicBounds(svgDrawable(Ico.LOGO, C_BRAND), null, null, null)
            compoundDrawablePadding = dp(4)
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat(); setColor(color(C_SIDER))
                setStroke(dp(1), color(C_BORDER))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply { leftMargin = dp(2) }
            setOnClickListener { showModePicker() }
        }
        bar.addView(modeIconTop)
        menuAnchor = modeIconTop
        return bar
    }

    /** Web 欢迎页：logo + 主标题 + 副标题，字号/文案取自 index.html */
    private fun buildWelcome(): LinearLayout {
        val logo = TextView(ctx).apply {
            text = "✦"
            textSize = 26f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color(C_BRAND))
            }
            layoutParams = LinearLayout.LayoutParams(dp(50), dp(50)).apply { bottomMargin = dp(16) }
        }
        val greet = TextView(ctx).apply {
            text = "今天有什么可以帮到你？"
            textSize = 20f
            setTextColor(color(C_TEXT))
            gravity = Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val sub = TextView(ctx).apply {
            text = "让 Codex 帮你写代码、跑命令、管文件"
            textSize = 12f
            setTextColor(color(C_TEXT3))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(color(C_BG))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(logo)
            addView(greet)
            addView(sub)
            setOnClickListener { focusInputBox() }
        }
    }

    /** 输入区：圆角输入框 + 深度思考/联网搜索 toggle + 运行仪表 + 附件 + 发送 */
    private fun buildComposer(): View {
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
            setBackgroundColor(color(C_BG))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(9), dp(10), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(color(C_SIDER))
                setStroke(dp(1), color(C_BORDER))
            }
        }
        inputBoxContainer = box

        inputBox = EditText(ctx).apply {
            hint = "发消息…"
            setHintTextColor(color(C_TEXT3))
            setTextColor(color(C_TEXT))
            textSize = 14f
            maxLines = 4
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            background = null
            setPadding(0, 0, 0, dp(2))
            isFocusable = true
            isFocusableInTouchMode = true
            setOnFocusChangeListener { _, hasFocus -> if (hasFocus) showKeyboardForInput() }
            setOnEditorActionListener { _, actionId, event ->
                val send = actionId == EditorInfo.IME_ACTION_SEND ||
                    (event != null && event.action == KeyEvent.ACTION_DOWN &&
                        event.keyCode == KeyEvent.KEYCODE_ENTER && !event.isShiftPressed)
                if (send) { submit(); true } else false
            }
            // 与旧窗一致：纯字母（含输入法 composing 拼音）上报宿主，用于匹配工作台应用
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                    val q = s?.toString().orEmpty()
                    val lettersOnly = q.isNotEmpty() && q.all { it in 'a'..'z' || it in 'A'..'Z' }
                    onAppQuery?.invoke(if (lettersOnly) q.lowercase() else "")
                }
                override fun afterTextChanged(s: android.text.Editable?) {}
            })
        }
        box.addView(inputBox)

        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        fun toggle(label: String): TextView = TextView(ctx).apply {
            text = label
            textSize = 11f
            setTextColor(color(C_TEXT2))
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            isClickable = true
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.TRANSPARENT)
            }
        }
        thinkBtn = toggle("深度思考").apply { setOnClickListener { toggleQuick("think") } }
        searchBtn = toggle("联网搜索").apply { setOnClickListener { toggleQuick("search") } }
        // v8.62: Live 语音对话入口（原项目 Mobile 页 Start Live Mobile 等价），
        // 开启后麦克风常开、说话即执行、AI 回复自动朗读、随时开口插话打断。
        val voiceBtn = toggle("🎤 语音").apply {
            setOnClickListener {
                ru.queuejw.lumetro.components.core.ai.PendingStickyBar.toggleVoiceLive(ctx)
                post {
                    text = if (ru.queuejw.lumetro.components.core.ai.VoiceLiveService.isActive)
                        "🎧 对话中" else "🎤 语音"
                }
            }
        }
        // v8.63/v8.64: 一键语音自检（引擎包名 + 离线/在线真实试识别，结论落盘 + Toast）
        // v8.64 加描边底色，避免被当成普通文字链接而找不到入口
        val selfTestBtn = toggle("🔍 自检").apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#243A4046"))
                setStroke(dp(1), Color.parseColor("#77C8D4DC"))
            }
            setOnClickListener { ru.queuejw.lumetro.components.core.ai.VoiceSelfTest.run(ctx) }
        }
        row.addView(thinkBtn)
        row.addView(searchBtn)
        row.addView(voiceBtn)
        row.addView(selfTestBtn)

        runMeter = TextView(ctx).apply {
            textSize = 10f
            setTextColor(color(C_TEXT3))
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { leftMargin = dp(4); rightMargin = dp(4) }
            visibility = GONE
        }
        row.addView(runMeter)

        val attachBtn = TextView(ctx).apply {
            text = "＋"
            textSize = 18f
            setTextColor(color(C_TEXT2))
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(2), dp(8), dp(2))
            setOnClickListener {
                dismissKeyboard()
                if (onPickFile != null) onPickFile.invoke()
                else ru.queuejw.lumetro.utils.FloatToast.show(ctx, "请在会话页使用添加文件", Toast.LENGTH_SHORT)
            }
        }
        row.addView(attachBtn)

        sendBtn = TextView(ctx).apply {
            text = "发送"
            textSize = 12f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(9).toFloat()
                setColor(color(C_BRAND))
            }
            setOnClickListener { submit() }
        }
        stopBtn = TextView(ctx).apply {
            text = "停止"
            textSize = 12f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            visibility = GONE
            background = GradientDrawable().apply {
                cornerRadius = dp(9).toFloat()
                setColor(color(C_ERR))
            }
            setOnClickListener {
                isEnabled = false
                AiConsoleClient.stopJob { _, msg ->
                    ru.queuejw.lumetro.utils.FloatToast.show(ctx, msg, Toast.LENGTH_SHORT)
                    isEnabled = true
                    render()
                }
            }
        }
        row.addView(sendBtn)
        row.addView(stopBtn)
        box.addView(row)
        wrap.addView(box)
        return wrap
    }

    // ------------------------------------------------------------------
    // 消息渲染
    // ------------------------------------------------------------------
    private fun structSig(m: ChatMessage): String =
        "${m.role}|${m.turnId}|${m.failed}|${m.retryText.isNotBlank()}|" +
            "${m.reasoning.isNotBlank()}|${m.sources.size > 0}|${m.process.isNotBlank()}"

    private fun render() {
        if (!::chatList.isInitialized) return
        val msgs = AiConsoleClient.messages
        val sid = AiConsoleClient.currentSessionId() ?: "—"

        topTitle.text = AiConsoleClient.knownTitle(sid)?.takeIf { it.isNotBlank() } ?: "对话"
        topSub.text = AiConsoleClient.usageHeaderText()
        diagView.text = "会话 $sid · ${msgs.size} 条消息 · " +
            if (AiConsoleClient.hasServerConfigured()) AiConsoleClient.serverLabel() else "未配置服务器地址"
        refreshToggles()
        updateStopButton()

        // Web 端 auto_title 在结束时改写标题：运行结束强制重拉一次（knownTitle 由轮询刷新）
        val runningNow = AiConsoleClient.running
        val justFinished = headerWasRunning && !runningNow
        headerWasRunning = runningNow
        if (runningNow) {
            if (runningSince == 0L) runningSince = System.currentTimeMillis()
            handler.removeCallbacks(ticker)
            handler.post(ticker)
        } else {
            runningSince = 0L
            handler.removeCallbacks(ticker)
            updateRunMeter()
        }
        if (justFinished) forceScrollNext = true

        welcome.visibility = if (msgs.isEmpty()) View.VISIBLE else View.GONE
        chatScroll.visibility = if (msgs.isEmpty()) View.GONE else View.VISIBLE

        val sig = msgs.joinToString("|") { structSig(it) }
        val needRebuild = sid != renderedSid || msgs.size != renderedCount || sig != lastSig
        if (needRebuild) {
            chatList.removeAllViews()
            bubbleRefs.clear()
            msgs.forEachIndexed { i, m -> addBubble(m, i) }
            renderedSid = sid
            renderedCount = msgs.size
            lastSig = sig
        } else {
            for (i in msgs.indices) {
                val m = msgs[i]
                val ref = bubbleRefs.getOrNull(i) ?: continue
                if (m.text != ref.text) {
                    ref.body.text = MarkdownText.render(m.text)
                    ref.text = m.text
                }
                if (m.reasoning != ref.reasoning) {
                    ref.reasonBody?.text = m.reasoning
                    val expanded = ref.reasonBody?.visibility == View.VISIBLE
                    ref.reasonDet?.text = if (expanded)
                        "▾ 已深度思考（${m.reasoning.length} 字）"
                    else "🧠 已深度思考（${m.reasoning.length} 字）"
                    ref.reasoning = m.reasoning
                }
                if (m.process != ref.process) {
                    ref.procBody?.text = m.process
                    ref.process = m.process
                }
            }
        }
        if (forceScrollNext) {
            followIntent = true
            chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
            forceScrollNext = false
        } else if (followIntent) {
            chatScroll.post {
                chatScroll.smoothScrollTo(0, chatScroll.getChildAt(0)?.height ?: 0)
            }
        }
    }

    private fun addBubble(m: ChatMessage, index: Int) {
        val isUser = m.role == "user"
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (isUser) Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(if (isUser) 12 else 16) }
        }
        val body = TextView(ctx).apply {
            text = MarkdownText.render(m.text)
            textSize = 14f
            setTextColor(color(C_TEXT))
            setPadding(if (isUser) dp(12) else 0, if (isUser) dp(9) else dp(2),
                if (isUser) dp(12) else 0, dp(2))
            maxWidth = (ctx.resources.displayMetrics.widthPixels * 0.86f).roundToInt()
            setTextIsSelectable(true)
            isLongClickable = true
            if (isUser) {
                background = GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                    setColor(color(C_BUBBLE))
                }
            }
        }
        wrap.addView(body)

        var reasonBody: TextView? = null
        var reasonDet: TextView? = null
        if (!isUser && m.reasoning.isNotBlank()) {
            reasonBody = TextView(ctx).apply {
                text = m.reasoning
                textSize = 12f
                setTextColor(color(C_TEXT2))
                setPadding(dp(10), dp(7), dp(10), dp(7))
                visibility = View.GONE
                setTextIsSelectable(true)
                maxWidth = (ctx.resources.displayMetrics.widthPixels * 0.86f).roundToInt()
                background = GradientDrawable().apply {
                    cornerRadius = dp(9).toFloat()
                    setColor(color(C_CODE_BG))
                }
            }
            reasonDet = TextView(ctx).apply {
                text = "🧠 已深度思考（${m.reasoning.length} 字）"
                textSize = 11f
                setTextColor(color(C_TEXT3))
                setPadding(dp(2), dp(4), dp(2), dp(2))
                setOnClickListener {
                    reasonBody.visibility =
                        if (reasonBody.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    text = if (reasonBody.visibility == View.VISIBLE)
                        "▾ 已深度思考（${reasonBody.text.length} 字）"
                    else "🧠 已深度思考（${reasonBody.text.length} 字）"
                }
            }
            wrap.addView(reasonDet)
            wrap.addView(reasonBody)
        }

        var procBody: TextView? = null
        if (!isUser && m.process.isNotBlank()) {
            procBody = TextView(ctx).apply {
                text = m.process
                textSize = 11f
                setTextColor(color(C_TEXT3))
                setPadding(dp(10), dp(6), dp(10), dp(6))
                maxWidth = (ctx.resources.displayMetrics.widthPixels * 0.86f).roundToInt()
                background = GradientDrawable().apply {
                    cornerRadius = dp(9).toFloat()
                    setColor(color(C_SIDER))
                }
            }
            wrap.addView(procBody)
        }

        if (!isUser && m.sources.isNotEmpty()) {
            val det = TextView(ctx).apply {
                text = "搜索来源（${m.sources.size}）"
                textSize = 11f
                setTextColor(color(C_BRAND))
                setPadding(dp(2), dp(4), dp(2), dp(2))
            }
            wrap.addView(det)
        }

        chatList.addView(wrap)
        bubbleRefs.add(BubbleRef(
            wrap = wrap, body = body,
            reasonBody = reasonBody, reasonDet = reasonDet, procBody = procBody,
            sig = structSig(m), text = m.text, reasoning = m.reasoning, process = m.process,
        ))
    }

    // ------------------------------------------------------------------
    // 交互
    // ------------------------------------------------------------------
    /** v8.67: AI 对话窗作为键盘语音大图标的输入宿主。 */
    private val aiVoiceHost = object : KeyboardVoiceBubble.VoiceHost {
        override fun currentText(): String =
            if (::inputBox.isInitialized) inputBox.text?.toString().orEmpty() else ""

        override fun submit(text: String) {
            if (!::inputBox.isInitialized) return
            val t = text.trim()
            if (t.isEmpty()) return
            if (inputBox.text?.toString()?.trim() != t) inputBox.setText(t)
            submit()
        }
    }

    private fun submit() {
        val text = inputBox.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        if (AiConsoleClient.running) {
            ru.queuejw.lumetro.utils.FloatToast.show(ctx, "正在运行，先点停止", Toast.LENGTH_SHORT)
            return
        }
        inputBox.setText("")
        inputBox.text?.clear()
        dismissKeyboard()
        forceScrollNext = true
        AiConsoleClient.sendTask(text, false) { ok, msg ->
            if (!ok) ru.queuejw.lumetro.utils.FloatToast.show(ctx, msg, Toast.LENGTH_LONG)
            render()
        }
        render()
    }

    private fun refreshToggles() {
        if (!::thinkBtn.isInitialized) return
        val cfg = AiConsoleClient.effectiveCfg()
        fun style(btn: TextView, on: Boolean) {
            btn.setTextColor(color(if (on) C_BRAND else C_TEXT2))
            (btn.background as? GradientDrawable)?.setColor(color(if (on) "#EDF3FE" else "#FFFFFF"))
        }
        style(thinkBtn, cfg.think)
        style(searchBtn, cfg.search)
    }

    private fun toggleQuick(kind: String) {
        dismissKeyboard()
        AiConsoleClient.toggleQuick(kind) { _, msg ->
            ru.queuejw.lumetro.utils.FloatToast.show(ctx, msg, Toast.LENGTH_SHORT)
            refreshToggles()
        }
        refreshToggles()
    }

    private fun updateStopButton() {
        if (!::stopBtn.isInitialized) return
        val running = AiConsoleClient.running
        stopBtn.visibility = if (running) View.VISIBLE else View.GONE
        sendBtn.visibility = if (running) View.GONE else View.VISIBLE
        runMeter.visibility = if (running) View.VISIBLE else View.GONE
        if (!running) stopBtn.isEnabled = true
    }

    private fun updateRunMeter() {
        if (!::runMeter.isInitialized) return
        val sec = if (runningSince > 0) (System.currentTimeMillis() - runningSince) / 1000 else 0
        runMeter.text = "${sec}s · ${AiConsoleClient.step.take(12)} · ${AiConsoleClient.usageHeaderText()}"
    }

    /** 侧栏会话列表：置顶 + 最近，复用 /api/sessions 同一批会话 */
    private fun refreshSessionList() {
        if (!::sessionListBox.isInitialized) return
        AiConsoleClient.loadSessions { list ->
            sessionListBox.post {
                sessionListBox.removeAllViews()
                fun sectionLabel(text: String) {
                    sessionListBox.addView(TextView(ctx).apply {
                        this.text = text
                        textSize = 9.5f
                        setTextColor(color(C_TEXT3))
                        setPadding(dp(10), dp(8), dp(8), dp(3))
                    })
                }
                fun row(s: AiConsoleClient.SessionItem) {
                    val wrap = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(8), dp(6), dp(4), dp(6))
                        isClickable = true
                        background = GradientDrawable().apply {
                            cornerRadius = dp(7).toFloat()
                            setColor(Color.TRANSPARENT)
                        }
                        setOnClickListener {
                            dismissKeyboard()
                            AiConsoleClient.switchSession(s.id) { _, msg ->
                                ru.queuejw.lumetro.utils.FloatToast.show(ctx, msg, Toast.LENGTH_SHORT)
                                forceScrollNext = true
                                render()
                                refreshSessionList()
                            }
                        }
                    }
                    val title = TextView(ctx).apply {
                        text = (if (s.pinned) "★ " else "") + s.title
                        textSize = 10.5f
                        setTextColor(color(if (s.id == AiConsoleClient.currentSessionId()) C_BRAND else C_TEXT))
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    wrap.addView(title)
                    // 置顶/取消置顶按钮
                    wrap.addView(TextView(ctx).apply {
                        text = if (s.pinned) "★" else "☆"
                        textSize = 12f
                        setTextColor(color(if (s.pinned) C_BRAND else C_TEXT3))
                        setPadding(dp(4), 0, dp(4), 0)
                        setOnClickListener { togglePin(s) }
                    })
                    sessionListBox.addView(wrap)
                }
                val sorted = list.sortedByDescending { it.mtime }
                val pinned = sorted.filter { it.pinned }
                val recent = sorted.filter { !it.pinned }.take(20)
                if (pinned.isNotEmpty()) {
                    sectionLabel("置顶会话 (${pinned.size})")
                    pinned.forEach { row(it) }
                }
                if (recent.isNotEmpty()) {
                    sectionLabel("最近会话")
                    recent.forEach { row(it) }
                }
                if (pinned.isEmpty() && recent.isEmpty()) {
                    sessionListBox.addView(TextView(ctx).apply {
                        text = "暂无会话\n点上方新建"
                        textSize = 10f
                        setTextColor(color(C_TEXT3))
                        gravity = Gravity.CENTER
                        setPadding(dp(8), dp(20), dp(8), dp(8))
                    })
                }
            }
        }
    }

    /** 置顶/取消置顶：复用 /api/sessions/meta */
    private fun togglePin(s: AiConsoleClient.SessionItem) {
        val patch = JSONObject().apply { put("pinned", !s.pinned) }
        AiConsoleClient.api("POST", "/api/sessions/meta",
            JSONObject().apply { put("id", s.id); put("meta", patch) }.toString()) { _ ->
            runCatching { refreshSessionList() }
        }
    }

    /** 全局搜索会话：复用 /api/sessions/search?q= */
    private fun showSessionSearch() {
        dismissKeyboard()
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(color(C_BG))
                setStroke(dp(1), color(C_BORDER))
            }
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        val input = EditText(ctx).apply {
            hint = "搜索会话标题 / 内容"
            textSize = 13f
            setTextColor(color(C_TEXT))
            setHintTextColor(color(C_TEXT3))
            background = null
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val results = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        content.addView(input)
        content.addView(TextView(ctx).apply {
            text = "输入关键词自动搜索"
            textSize = 9.5f
            setTextColor(color(C_TEXT3))
            setPadding(dp(6), dp(2), dp(6), dp(6))
        })
        content.addView(results)

        var debounce: Runnable? = null
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                debounce?.let { handler.removeCallbacks(it) }
                val q = s?.toString()?.trim().orEmpty()
                if (q.isEmpty()) {
                    results.removeAllViews()
                    return
                }
                debounce = Runnable {
                    AiConsoleClient.api("GET",
                        "/api/sessions/search?q=${AiConsoleClient.urlEncode(q)}", null) { r ->
                        results.post {
                            results.removeAllViews()
                            val arr = r?.optJSONArray("sessions") ?: r?.optJSONArray("results")
                                ?: org.json.JSONArray()
                            if (arr.length() == 0) {
                                results.addView(TextView(ctx).apply {
                                    text = "没有匹配的会话"
                                    textSize = 11f
                                    setTextColor(color(C_TEXT3))
                                    setPadding(dp(8), dp(12), dp(8), dp(8))
                                })
                            }
                            for (i in 0 until arr.length()) {
                                val o = arr.optJSONObject(i) ?: continue
                                val sid = o.optString("id")
                                val ttl = o.optString("title").ifBlank { sid }
                                results.addView(TextView(ctx).apply {
                                    text = "· $ttl"
                                    textSize = 11f
                                    setTextColor(color(C_TEXT))
                                    setPadding(dp(8), dp(7), dp(8), dp(7))
                                    isClickable = true
                                    setOnClickListener {
                                        popup?.dismiss()
                                        dismissKeyboard()
                                        AiConsoleClient.switchSession(sid) { _, msg ->
                                            ru.queuejw.lumetro.utils.FloatToast.show(ctx, msg, Toast.LENGTH_SHORT)
                                            forceScrollNext = true
                                            render()
                                            refreshSessionList()
                                        }
                                    }
                                })
                            }
                        }
                    }
                }
                handler.postDelayed(debounce!!, 350)
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        popup = PopupWindow(content, dp(250), dp(300), true).apply {
            setBackgroundDrawable(ColorDrawable(color(C_BG)))
            isOutsideTouchable = true
            showAsDropDown(searchIconTop, -dp(120), dp(6))
        }
        input.post { input.requestFocus() }
    }

    /** 会话管理：列出最近会话，支持删除（复用 /api/sessions/delete） */
    private fun showSessionManager() {
        dismissKeyboard()
        AiConsoleClient.loadSessions { list ->
            val content = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(color(C_BG))
                    setStroke(dp(1), color(C_BORDER))
                }
                setPadding(dp(6), dp(6), dp(6), dp(6))
            }
            content.addView(TextView(ctx).apply {
                text = "会话管理 · 点标题切换，点 ✕ 删除"
                textSize = 10f
                setTextColor(color(C_TEXT3))
                setPadding(dp(8), dp(6), dp(8), dp(8))
            })
            list.sortedByDescending { it.mtime }.take(30).forEach { s ->
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(6), dp(4), dp(6))
                }
                row.addView(TextView(ctx).apply {
                    text = s.title
                    textSize = 11f
                    setTextColor(color(C_TEXT))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener {
                        popup?.dismiss()
                        dismissKeyboard()
                        AiConsoleClient.switchSession(s.id) { _, msg ->
                            ru.queuejw.lumetro.utils.FloatToast.show(ctx, msg, Toast.LENGTH_SHORT)
                            forceScrollNext = true
                            render()
                            refreshSessionList()
                        }
                    }
                })
                row.addView(TextView(ctx).apply {
                    text = "✕"
                    textSize = 12f
                    setTextColor(color(C_ERR))
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                    setOnClickListener {
                        AiConsoleClient.api("POST", "/api/sessions/delete",
                            JSONObject().apply { put("id", s.id) }.toString()) { _ ->
                            handler.post {
                                ru.queuejw.lumetro.utils.FloatToast.show(ctx, "已删除：${s.title}", Toast.LENGTH_SHORT)
                                showSessionManager()
                                refreshSessionList()
                                render()
                            }
                        }
                    }
                })
                content.addView(row)
            }
            handler.post {
                popup = PopupWindow(content, dp(260), dp(360), true).apply {
                    setBackgroundDrawable(ColorDrawable(color(C_BG)))
                    isOutsideTouchable = true
                    showAsDropDown(menuAnchor, -dp(130), dp(6))
                }
            }
        }
    }

    /** ☰ 菜单：新建会话 / 工作模式 / 最近会话，全部复用客户端已有接口 */
    private fun showSessionMenu(anchor: View) {
        dismissKeyboard()
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(color(C_BG))
                setStroke(dp(1), color(C_BORDER))
            }
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        fun item(label: String, onClick: () -> Unit) {
            content.addView(TextView(ctx).apply {
                text = label
                textSize = 13f
                setTextColor(color(C_TEXT))
                setPadding(dp(12), dp(9), dp(12), dp(9))
                isClickable = true
                setOnClickListener {
                    popup?.dismiss()
                    onClick()
                }
            })
        }
        item("＋ 新建会话") {
            AiConsoleClient.newSession { _, msg ->
                ru.queuejw.lumetro.utils.FloatToast.show(ctx, msg, Toast.LENGTH_SHORT)
                forceScrollNext = true
                render()
            }
        }
        item("🛠 工作模式") { showModePicker() }
        AiConsoleClient.loadSessions { list ->
            val recent = list.sortedByDescending { it.mtime }.take(6)
            if (recent.isEmpty()) return@loadSessions
            content.post {
                content.addView(TextView(ctx).apply {
                    text = "最近会话"
                    textSize = 10f
                    setTextColor(color(C_TEXT3))
                    setPadding(dp(12), dp(8), dp(12), dp(2))
                })
                recent.forEach { s ->
                    item(s.title.ifBlank { s.id.take(8) }) {
                        AiConsoleClient.switchSession(s.id) { _, msg ->
                            ru.queuejw.lumetro.utils.FloatToast.show(ctx, msg, Toast.LENGTH_SHORT)
                            forceScrollNext = true
                            render()
                        }
                    }
                }
                popup?.update()
            }
        }
        popup = PopupWindow(content, dp(210), ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            showAsDropDown(anchor, 0, dp(6))
        }
    }

    private var popup: PopupWindow? = null

    private fun showModePicker() {
        val keys = AiConsoleClient.MODE_DEFAULTS.keys.toList()
        val labels = keys.map { AiConsoleClient.modeLabel(it) }.toTypedArray()
        val checked = keys.indexOf(AiConsoleClient.currentMode()).coerceAtLeast(0)
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(color(C_BG))
                setStroke(dp(1), color(C_BORDER))
            }
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        labels.forEachIndexed { i, label ->
            content.addView(TextView(ctx).apply {
                text = (if (i == checked) "✓ " else "   ") + label
                textSize = 13f
                setTextColor(color(if (i == checked) C_BRAND else C_TEXT))
                setPadding(dp(12), dp(8), dp(12), dp(8))
                isClickable = true
                setOnClickListener {
                    popup?.dismiss()
                    AiConsoleClient.setMode(keys[i]) { _, msg ->
                        ru.queuejw.lumetro.utils.FloatToast.show(ctx, msg, Toast.LENGTH_SHORT)
                        render()
                    }
                }
            })
        }
        popup = PopupWindow(content, dp(190), ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            showAsDropDown(menuAnchor, 0, dp(6))
        }
    }

    /**
     * 三个入口：Web 对话 / 原生控制台 / 启动器设置。
     *
     * 浮层图层比 Activity 高，若不先收起，跳过去后 AI 窗/工作台/日志层会盖在
     * Web、控制台、设置界面上，表现为「打开了却看不见」。这里统一先收起所有
     * 浮层再 startActivity，做到「外层操作自动隐藏图层」。
     */
    private fun launch(cls: Class<*>, extraConsole: Boolean = false) {
        dismissKeyboard()
        hideAllOverlays()
        val intent = Intent(ctx, cls).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (extraConsole) intent.putExtra(WebConsoleActivity.EXTRA_OPEN_CONSOLE, true)
        runCatching { ctx.startActivity(intent) }
            .onFailure { ru.queuejw.lumetro.utils.FloatToast.show(ctx, "无法打开：${it.message}", Toast.LENGTH_SHORT) }
    }

    /**
     * 离开浮层去上层 Activity 前，收起本 AI 窗 + 工作台 + 运行日志浮层。
     * 三者都是 WindowManager 浮层，不移除会盖住新开的 Activity。全部走静态入口，
     * 避免持有 Activity/Service 引用导致泄漏。
     */
    private fun hideAllOverlays() {
        runCatching { hide() }
        runCatching { ru.queuejw.lumetro.web.WebConsoleActivity.collapseFloat() }  // v7.13: 让出设置页层级
        runCatching { WorkbenchManager.suspendWorkbenchForActivity() }
        runCatching { ru.queuejw.lumetro.components.core.ai.AiLogOverlay.hideActive() }
    }

    private fun openWeb(console: Boolean) = launch(WebConsoleActivity::class.java, console)

    /** 启动器设置 = 工作台设置页（含 AI 窗/九键面板开关），不是基础设置页 */
    private fun openLauncherSettings() = launch(WorkbenchSettingsActivity::class.java)

    // ------------------------------------------------------------------
    // 键盘 / 窗口管理（沿用旧窗验证过的逻辑）
    // ------------------------------------------------------------------
    private fun showKeyboardForInput() {
        if (!isAttachedToWindow || visibility != VISIBLE) return
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        if (!imm.showSoftInput(inputBox, 0)) imm.showSoftInput(inputBox, InputMethodManager.SHOW_FORCED)
    }

    private fun dismissKeyboard() {
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        val token = inputBox.windowToken ?: windowToken
        if (token != null) imm.hideSoftInputFromWindow(token, 0)
        if (inputBox.hasFocus()) inputBox.clearFocus()
        inputBox.post { imm.hideSoftInputFromWindow(inputBox.windowToken ?: windowToken, 0) }
    }

    fun focusInputBox() {
        inputBox.isFocusable = true
        inputBox.isFocusableInTouchMode = true
        fun request() {
            if (!isAttachedToWindow || visibility != VISIBLE) return
            inputBox.requestFocus()
            showKeyboardForInput()
        }
        inputBox.post { request() }
        inputBox.postDelayed({ request() }, 180)
        inputBox.postDelayed({ request() }, 500)
    }

    fun prefill(text: String) {
        inputBox.setText(text)
        inputBox.setSelection(text.length)
        focusInputBox()
    }

    fun isVisible(): Boolean = visibility == View.VISIBLE

    fun show() {
        // 每次弹出都实时重算边界：设置里改 AI 窗宽/高/偏移后立即生效
        activeBounds = runCatching { boundsProvider?.invoke() }.getOrNull() ?: windowBounds
        addStandaloneWindow()
        visibility = View.VISIBLE
        render()
        refreshSessionList()
        AiConsoleClient.addListener(renderListener)
        AiConsoleClient.startPollingIfRunning()
        focusInputBox()
        startImePolling()
        activeRef = java.lang.ref.WeakReference(this)
    }

    fun hide() {
        stopImePolling()
        removeStandaloneWindow()
        popup?.dismiss()
        popup = null
        visibility = View.GONE
        AiConsoleClient.removeListener(renderListener)
        handler.removeCallbacks(ticker)
        if (activeRef?.get() === this) activeRef = null
    }

    fun release() {
        hide()
        AiConsoleClient.removeListener(renderListener)
        if (activeRef?.get() === this) activeRef = null
    }

    private fun addStandaloneWindow() {
        if (windowAdded) return
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        windowManager = wm
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
        val b = activeBounds
        val screenH = ctx.resources.displayMetrics.heightPixels
        val normalH = b?.height() ?: screenH
        // 对齐旧窗已验证方案：只带 FLAG_LAYOUT_IN_SCREEN。
        //  - 不能带 NOT_TOUCH_MODAL/WATCH_OUTSIDE_TOUCH：实测这两个 flag 会让 IME
        //    焦点被底层抢走，getWindowVisibleDisplayFrame 测不到键盘 → 窗口下边缘
        //    不抬高、输入框被盖。工作台层级比本窗高（ACCESSIBILITY_OVERLAY），
        //    点工作台/手势条的事件本就到不了本窗，外部隐藏改由工作台主动调 hideActive()。
        val flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        val lp = WindowManager.LayoutParams(
            b?.width() ?: WindowManager.LayoutParams.MATCH_PARENT,
            normalH,
            type,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = b?.left ?: 0
            y = b?.top ?: 0
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        }
        fullWindowHeight = normalH
        appliedImeHeight = normalH
        keyboardOpen = false
        runCatching { wm.addView(this, lp) }
        windowAdded = true
        attachImeWatcher()
    }

    private fun removeStandaloneWindow() {
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
        val wm = windowManager
        if (wm != null && windowAdded) {
            imeWatcher?.let { runCatching { viewTreeObserver.removeOnGlobalLayoutListener(it) } }
            imeWatcher = null
            runCatching { wm.removeViewImmediate(this) }
        }
        windowAdded = false
        windowManager = null
        keyboardOpen = false
        appliedImeHeight = 0
        if (!PendingStickyBar.isShown()) {
            KeyboardVoiceBubble.hide()
            KeyboardVoiceBubble.setHost(null)
        }
    }

    // ------------------------------------------------------------------
    // 键盘回避：对齐旧窗已验证方案。global layout 即时触发 + 轮询兜底，
    // 两者都走 applyImeLayout 的像素级防抖，不会互相打架。
    // ------------------------------------------------------------------
    private fun attachImeWatcher() {
        if (imeWatcher != null) return
        val listener = object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (!isAttachedToWindow || visibility != VISIBLE) return
                applyImeLayout()
            }
        }
        imeWatcher = listener
        viewTreeObserver.addOnGlobalLayoutListener(listener)
    }

    private fun startImePolling() {
        stopImePolling()
        val task = object : Runnable {
            override fun run() {
                if (!isVisible() || !windowAdded) return
                applyImeLayout()
                handler.postDelayed(this, 250)
            }
        }
        imePoll = task
        handler.post(task)
    }

    private fun stopImePolling() {
        imePoll?.let { handler.removeCallbacks(it) }
        imePoll = null
    }

    /**
     * 依据当前可见区把窗口压到键盘上沿。frame.bottom 是全局屏幕坐标下的可见区底边，
     * 必须用真实屏幕高度检测键盘（不能用窗口自身高度，否则恒为负→检测不到）。
     */
    private fun applyImeLayout() {
        val wm = windowManager ?: return
        val lp = layoutParams as? WindowManager.LayoutParams ?: return
        val frame = Rect()
        getWindowVisibleDisplayFrame(frame)
        val screenH = ctx.resources.displayMetrics.heightPixels
        val ime = (screenH - frame.bottom).coerceAtLeast(0)
        val open = ime > dp(80)
        val windowTop = activeBounds?.top ?: 0
        val normalH = fullWindowHeight
        // 键盘弹出：窗口底边贴到键盘上沿（frame.bottom - 窗口顶），输入行露出；收起：还原。
        val targetH = if (open) (frame.bottom - windowTop).coerceAtLeast(dp(180)) else normalH
        if (open == keyboardOpen && abs(targetH - appliedImeHeight) < dp(12)) return
        keyboardOpen = open
        appliedImeHeight = targetH
        lp.height = targetH
        runCatching { wm.updateViewLayout(this, lp) }
        runCatching {
            ExternalLogger.log("NativeAI", "键盘 open=$open ime=${ime}px top=${windowTop} " +
                "frameBottom=${frame.bottom} screenH=${screenH} → lp.height=${targetH}px")
        }
        // v8.67: AI 对话窗键盘弹出时也显示语音输入大图标，收起即隐藏；
        // 询问窗显示时让位给询问窗宿主，避免重复挂载或打断录音态。
        if (!PendingStickyBar.isShown()) {
            if (open) {
                val rowDp = ((inputBoxContainer?.height ?: 0) / ctx.resources.displayMetrics.density)
                    .roundToInt().coerceIn(70, 160)
                KeyboardVoiceBubble.setMode(KeyboardVoiceBubble.MODE_AI, rowDp)
                KeyboardVoiceBubble.setHost(aiVoiceHost)
                KeyboardVoiceBubble.show(ctx)
            } else {
                KeyboardVoiceBubble.hide()
                KeyboardVoiceBubble.setHost(null)
            }
        }
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    /** 点窗口外部自动收起（配合 FLAG_WATCH_OUTSIDE_TOUCH） */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            dismissKeyboard()
            hide()
            onClose?.invoke()
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    /** 返回键兜底收起浮窗，不误伤下层 */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
            dismissKeyboard()
            hide()
            onClose?.invoke()
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
