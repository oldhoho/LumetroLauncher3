package ru.queuejw.lumetro.components.freeform

import ru.queuejw.lumetro.components.freeform.util.DimEditView
import ru.queuejw.lumetro.components.freeform.util.DimOverlayView
import ru.queuejw.lumetro.components.freeform.util.LogBuffer
import ru.queuejw.lumetro.components.freeform.util.TouchLogger
import android.widget.ScrollView
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.telephony.TelephonyManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.*
import kotlin.math.sqrt
import kotlin.math.atan2
import ru.queuejw.lumetro.components.core.icons.IconLoader
import ru.queuejw.lumetro.components.core.sidebar.AppListPanel
import ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings
import ru.queuejw.lumetro.ai.AiConsoleClient
import ru.queuejw.lumetro.components.freeze.ShizukuHelper
import ru.queuejw.lumetro.components.freeform.helper.FreeformHackHelper
import ru.queuejw.lumetro.components.freeform.util.U
import ru.queuejw.lumetro.model.App
import java.io.File
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.content.BroadcastReceiver

class WorkbenchOverlay(
    private val service: AccessibilityService,
    private val manager: WorkbenchManager
) {

    private val context: Context = service.applicationContext
    private val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val coroutineScope = manager.getCoroutineScope()
    private var iconLoader: IconLoader? = manager.getIconLoader()
    private val iconCache: MutableMap<String, Bitmap> = manager.getIconCache()
    private val settings = manager.getSettings()
    private val style = WorkbenchStyle(context)
    private val prefs = context.getSharedPreferences("workbench", Context.MODE_PRIVATE)

    // ========== dpToPx 扩展函数（类级别，全局可用） ==========
    private fun Int.dpToPx(): Int {
        return (this * context.resources.displayMetrics.density).toInt()
    }

    private fun Float.dpToPx(): Int {
        return (this * context.resources.displayMetrics.density).toInt()
    }
    // =========================================================

    private var appMenuView: View? = null
private var appMenuParams: WindowManager.LayoutParams? = null
    
    private val perfLogEnabled = true   // v3.2.27: 临时开启，写入 ExternalLogger 便于实机追踪 AI 窗链路

private fun perfLog(message: String) {
    if (!perfLogEnabled) return
    val timestamp = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.getDefault()).format(java.util.Date())
    val logMessage = "[$timestamp] $message"
    Log.d("WorkbenchOverlay_Perf", logMessage)
    try { ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log("BenchPerf", message) } catch (_: Throwable) {}
}

    private var overlayViewRef: WeakReference<FrameLayout>? = null
    private var appsPanelViewRef: WeakReference<FrameLayout>? = null
    private var pageIndicatorRef: WeakReference<LinearLayout>? = null

    private var preCreatedAppListPanel: AppListPanel? = null
    private var preCreatedView: View? = null
    private var isAppListReady = false
    private var preCreateJob: Job? = null

    private var cachedAppsHash: Int = 0

    private var appsPanelParams: WindowManager.LayoutParams? = null
    private var workbenchParams: WindowManager.LayoutParams? = null

    private var isShowing = false
    private var isScreenOff = false
    private var barHeight = 0
    private val appContainer = LinearLayout(context)
    private var isContainerInitialized = false

    private var isAppsPanelShowing = false
    /** v3.2.18: 竖屏用原生 AI 窗取代九键面板；横屏保留九键 */
    private var portraitAiMode = true
    private var landscapeOverlay: LandscapeWorkbenchOverlay? = null

    private val keycapStates = HashMap<Int, android.graphics.drawable.Drawable.ConstantState?>()

    @Volatile
private var cachedApps: MutableList<App> = mutableListOf()

    private val MAX_SLOTS = 7
    private val MAX_APPS = 50
    private val appSlots = mutableListOf<Pair<String, String>>()
    private val workbenchAppSlots = mutableListOf<Pair<String, String>>()
    private val searchAppSlots = mutableListOf<Pair<String, String>>()
    private var isSearchMode = false
    private var currentPage = 0
    private val ITEMS_PER_PAGE = 6
    private val blacklist = mutableSetOf<String>()

    private enum class Mode {
        NORMAL, ADD, REMOVE
    }

    private val TAG = "WorkbenchOverlay"
    private var currentMode = Mode.NORMAL
    private var foregroundPackage = ""

    private var longPressRunnable: Runnable? = null
    private var longPressPackage = ""
    private var longPressName = ""
    private var longPressDownY = 0f
    private var isLongPressTriggered = false
    private val handler = Handler(Looper.getMainLooper())

    private var lockOverlayView: View? = null
    private var lockOverlayParams: WindowManager.LayoutParams? = null
    private var isLockOverlayShowing = false
    private var lockTotalDistance = 0f
    private var lockLastX = 0f
    private var lockLastY = 0f

    // ========== 竖屏锁定图层 ==========
    private var lockTouchStartX = 0f
    private var lockTouchStartY = 0f
    
// ========== 省电暗幕图层 ==========
private var dimOverlayView: DimOverlayView? = null
private var dimOverlayParams: WindowManager.LayoutParams? = null
private var dimButtonContainer: View? = null
private var dimButtonParams: WindowManager.LayoutParams? = null
private var dimAlphaSlider: android.widget.SeekBar? = null
private var dimSliderContainer: View? = null
private var dimSliderParams: WindowManager.LayoutParams? = null
private var isDimOverlayShowing = false
private var dimControlBarHeight: Int = 0
// 编辑模式的独立窗口
private var dimEditView: DimEditView? = null
private var dimEditParams: WindowManager.LayoutParams? = null

// 生效模式的 4 个矩形屏蔽窗口
private var dimBlockerViews: MutableList<View> = mutableListOf()
private var dimBlockerParamsList: MutableList<WindowManager.LayoutParams> = mutableListOf()

// 持久化的框选状态
private val dimPrefs by lazy {
    context.getSharedPreferences("dim_overlay", Context.MODE_PRIVATE)
}

    private fun showLockOverlay() {
        if (isLockOverlayShowing) return

        val density = context.resources.displayMetrics.density

        val lockIcon = TextView(context).apply {
            text = "🚫"
            textSize = 20f
            gravity = Gravity.CENTER
            includeFontPadding = false
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                rightMargin = (16 * density).toInt()
                bottomMargin = (16 * density).toInt()
            }
        }

        val rootView = FrameLayout(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            addView(lockIcon)

            setOnTouchListener { _, event ->
                handleLockTouch(event)
                true
            }
        }

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
        }

        lockOverlayParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            windowType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                    WindowManager.LayoutParams.FLAG_FULLSCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }

        try {
            windowManager.addView(rootView, lockOverlayParams)
            lockOverlayView = rootView
            isLockOverlayShowing = true
        } catch (e: Exception) {
            Log.e(TAG, "showLockOverlay failed", e)
        }
    }

    fun hideLockOverlay() {
        if (!isLockOverlayShowing) return

        try {
            lockOverlayView?.let { windowManager.removeView(it) }
        } catch (e: Exception) {}

        lockOverlayView = null
        lockOverlayParams = null
        isLockOverlayShowing = false
    }

    fun isLockShowing(): Boolean = isLockOverlayShowing

    /** v7.15: 老版九键「隐藏/锁定」键长按触发的锁定图层入口（供快捷绑定调用）。 */
    fun showLockLayer() = showLockOverlay()

    /** v7.15: 老版九键「控制/省电」键长按触发的省电暗幕图层入口（供快捷绑定调用）。 */
    fun showPowerSaveLayer() = showDimOverlay()

    private fun handleLockTouch(event: MotionEvent) {
        val density = context.resources.displayMetrics.density
        val unlockThreshold = 500f * density

        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                lockTouchStartX = event.x
                lockTouchStartY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                val horizontalDistance = kotlin.math.abs(event.x - lockTouchStartX)
                val verticalDistance = kotlin.math.abs(event.y - lockTouchStartY)

                if (horizontalDistance > unlockThreshold || verticalDistance > unlockThreshold) {
                    hideLockOverlay()
                }
            }
            MotionEvent.ACTION_UP -> {
                val horizontalDistance = kotlin.math.abs(event.x - lockTouchStartX)
                val verticalDistance = kotlin.math.abs(event.y - lockTouchStartY)

                if (horizontalDistance > unlockThreshold || verticalDistance > unlockThreshold) {
                    hideLockOverlay()
                }
            }
        }
    }
    // ============================================================
// ========== 省电暗幕图层 ==========
// ============================================================
private fun showDimOverlay() {
    if (isDimOverlayShowing) return

    try {
        val dm = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(dm)
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
        }

        // ========== 图层 A：暗幕（不可触摸） ==========
        val overlay = DimOverlayView(context).apply {
    dimAlpha = dimPrefs.getInt("alpha", 200)
    editAlpha = 100
    editing = false   // ← 每次进来都是生效模式

            val l = dimPrefs.getFloat("left", -1f)
val t = dimPrefs.getFloat("top", -1f)
val r = dimPrefs.getFloat("right", -1f)
val b = dimPrefs.getFloat("bottom", -1f)
perfLog("showDimOverlay LOAD: l=$l t=$t r=$r b=$b")
if (l >= 0 && t >= 0 && r > l && b > t) {
    holeRect.set(l, t, r, b)
    perfLog("showDimOverlay APPLIED: $holeRect")
} else {
    perfLog("showDimOverlay SKIP (prefs invalid)")
}
        }
        dimOverlayView = overlay

        dimOverlayParams = WindowManager.LayoutParams(
            screenW,
            screenH,
            windowType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_FULLSCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }

        windowManager.addView(overlay, dimOverlayParams)

        // ========== 图层 B：编辑窗口（全屏，仅编辑模式） ==========
val editView = DimEditView(context).apply {
    holeRect.set(overlay.holeRect)
}
dimEditView = editView

dimEditParams = WindowManager.LayoutParams(
    screenW,
    screenH,
    windowType,
    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
    PixelFormat.TRANSLUCENT
).apply {
    gravity = Gravity.TOP or Gravity.START
    x = 0
    y = 0
}

// 无条件 add editView，但初始 visibility 跟随 editing
editView.visibility = if (overlay.editing) View.VISIBLE else View.GONE
windowManager.addView(editView, dimEditParams)

isDimOverlayShowing = true

        // 联动
        editView.onHoleChanged = {
    perfLog("onHoleChanged: editView=${editView.holeRect}")
    overlay.holeRect.set(editView.holeRect)
    overlay.invalidate()
    saveDimHole()
}

        overlay.post {
            overlay.ensureHoleInitialized(overlay.width, overlay.height)
            editView.holeRect.set(overlay.holeRect)
        }

        showDimControlBar()

    } catch (e: Exception) {
        Log.e(TAG, "showDimOverlay failed", e)
    }
}

private fun hideDimOverlay() {
    if (!isDimOverlayShowing) return

    // ========== 退出前保存 ==========
try {
    perfLog("hideDimOverlay BEFORE: overlay=${dimOverlayView?.holeRect} editView=${dimEditView?.holeRect}")
    dimEditView?.let { ev ->
        dimOverlayView?.holeRect?.set(ev.holeRect)
    }
    dimOverlayView?.let { view ->
        perfLog("hideDimOverlay SAVE: ${view.holeRect}")
        dimPrefs.edit()
            .putFloat("left", view.holeRect.left)
            .putFloat("top", view.holeRect.top)
            .putFloat("right", view.holeRect.right)
            .putFloat("bottom", view.holeRect.bottom)
            .putInt("alpha", view.dimAlpha)
            .apply()
    }
} catch (e: Exception) {
    perfLog("hideDimOverlay SAVE FAILED: ${e.message}")
}

    try {
        dimOverlayView?.let { windowManager.removeView(it) }
    } catch (e: Exception) {}
    dimOverlayView = null
    dimOverlayParams = null

    // 关键：真正 remove editView
    try {
        dimEditView?.let { windowManager.removeView(it) }
    } catch (e: Exception) {}
    dimEditView = null
    dimEditParams = null

    // 清理 4 个 blocker 窗口
    for (v in dimBlockerViews) {
        try { windowManager.removeView(v) } catch (e: Exception) {}
    }
    dimBlockerViews.clear()
    dimBlockerParamsList.clear()

    try {
        dimButtonContainer?.let { windowManager.removeView(it) }
    } catch (e: Exception) {}
    dimButtonContainer = null
    dimButtonParams = null

    try {
        dimSliderContainer?.let { windowManager.removeView(it) }
    } catch (e: Exception) {}
    dimSliderContainer = null
    dimSliderParams = null
    dimAlphaSlider = null

    isDimOverlayShowing = false
}

fun isDimOverlayShowing(): Boolean = isDimOverlayShowing

private fun saveDimHole() {
    val view = dimOverlayView ?: return
    dimPrefs.edit()
        .putFloat("left", view.holeRect.left)
        .putFloat("top", view.holeRect.top)
        .putFloat("right", view.holeRect.right)
        .putFloat("bottom", view.holeRect.bottom)
        .apply()
}

private fun showDimControlBar() {
    val density = context.resources.displayMetrics.density

    val statusBarHeight = run {
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        if (resId > 0) context.resources.getDimensionPixelSize(resId)
        else (24 * density).toInt()
    }

    // ========== 左侧：编辑按钮（替代"暗"字） ==========
    val editBtn = TextView(context).apply {
        text = "✎"
        textSize = 18f
        setTextColor(Color.parseColor("#66FFFFFF"))
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(
            (28 * density).toInt(),
            (28 * density).toInt()
        ).apply {
            marginEnd = (10 * density).toInt()
        }
        setOnClickListener {
    val overlay = dimOverlayView ?: return@setOnClickListener
    val newEditing = !overlay.editing
    overlay.editing = newEditing
    updateDimOverlayTouchable()
    setTextColor(
        if (newEditing) Color.parseColor("#CCFFFFFF")
        else Color.parseColor("#66FFFFFF")
    )
}
    }

    // ========== 中间：暗度滑块，2px 轨 + 圆点 ==========
    val seekBar = android.widget.SeekBar(context, null, 0).apply {
        max = 255
        progress = dimOverlayView?.dimAlpha ?: 200
        layoutParams = LinearLayout.LayoutParams(
            (270 * density).toInt(),
            (20 * density).toInt()
        )
        background = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        // 轨道：2px 高，半透明白
        progressDrawable = android.graphics.drawable.GradientDrawable().apply {
    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
    cornerRadius = 1 * density
    setColor(Color.parseColor("#22FFFFFF"))   // ← 从 #55 改成 #22
    setSize(0, (2 * density).toInt())
}
        // 圆点：8dp 白圆
        thumb = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(Color.parseColor("#CCFFFFFF"))
            setSize((8 * density).toInt(), (8 * density).toInt())
        }
        thumbOffset = 0
        splitTrack = false

        setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                dimOverlayView?.dimAlpha = progress
                dimOverlayView?.invalidate()
                dimPrefs.edit().putInt("alpha", progress).apply()
                updateDimOverlayTouchable()
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
        })
    }
    dimAlphaSlider = seekBar

    // ========== 右侧：关闭按钮 ==========
    val closeBtn = TextView(context).apply {
    text = "✕"
    textSize = 18f
    setTextColor(Color.parseColor("#66FFFFFF"))
    gravity = Gravity.CENTER
    layoutParams = LinearLayout.LayoutParams(
        (28 * density).toInt(),
        (28 * density).toInt()
    ).apply {
        marginStart = (10 * density).toInt()
    }
    setOnClickListener {
    perfLog("closeBtn clicked")
    dimEditView?.let { ev ->
        dimOverlayView?.holeRect?.set(ev.holeRect)
    }
    saveDimHole()
    dimOverlayView?.let { view ->
        dimPrefs.edit().putInt("alpha", view.dimAlpha).apply()
    }
    hideDimOverlay()
}
}

    // ========== 整条：左编辑 + 中滑块 + 右关闭 ==========
    val row = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Color.parseColor("#33000000"))
        setPadding(
            (10 * density).toInt(),
            0,
            (10 * density).toInt(),
            0
        )
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            statusBarHeight
        )
        addView(editBtn)
        addView(seekBar)
        addView(closeBtn)
    }
    row.alpha = 0.5f

    val container = FrameLayout(context).apply {
        setBackgroundColor(Color.TRANSPARENT)
        addView(row)
    }

    val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
    } else {
        WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
    }

    dimSliderParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        windowType,
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        y = 0
    }

    windowManager.addView(container, dimSliderParams)
    dimSliderContainer = container
}

/**
 * 返回 true：主遮罩接收触摸（编辑模式 / 暗度 ≥ 200）
 * 返回 false：主遮罩不接收触摸（触摸穿透，暗度 < 200 且非编辑模式）
 */
/**
 * 编辑模式：不屏蔽（用户要拖框选）
 * 生效模式：暗度 ≥ 阈值时屏蔽框外触摸
 */
private fun shouldBlockTouch(): Boolean {
    val view = dimOverlayView ?: return false
    if (view.editing) return false
    return view.dimAlpha >= 200
}

/**
 * 编辑模式：显示全屏编辑窗口
 * 生效模式 + 暗度 < 阈值：全部移除
 * 生效模式 + 暗度 ≥ 阈值：显示 4 个矩形屏蔽窗口
 */
private fun updateDimOverlayTouchable() {
    val overlay = dimOverlayView ?: return
    val editView = dimEditView ?: return
    val editing = overlay.editing

    // 先清理 blocker 窗口
    for (v in dimBlockerViews) {
        try { windowManager.removeView(v) } catch (e: Exception) {}
    }
    dimBlockerViews.clear()
    dimBlockerParamsList.clear()

    // 编辑窗口：用 visibility 切换，不 remove/add
editView.visibility = if (editing) View.VISIBLE else View.GONE

if (editing) {
    return
}

    if (overlay.dimAlpha < 200) return

    // 生效模式 + 暗度 ≥ 阈值：创建 4 个 blocker
    val dm = android.util.DisplayMetrics()
    @Suppress("DEPRECATION")
    windowManager.defaultDisplay.getRealMetrics(dm)
    val screenW = dm.widthPixels
    val screenH = dm.heightPixels

    val hole = overlay.holeRect
    val top = hole.top.toInt().coerceIn(0, screenH)
    val bottom = hole.bottom.toInt().coerceIn(0, screenH)
    val left = hole.left.toInt().coerceIn(0, screenW)
    val right = hole.right.toInt().coerceIn(0, screenW)

    val statusBarHeight = run {
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        if (resId > 0) context.resources.getDimensionPixelSize(resId)
        else (24 * context.resources.displayMetrics.density).toInt()
    }
    val controlBarBottom = statusBarHeight + (4 * context.resources.displayMetrics.density).toInt()

    val rects = listOf(
        intArrayOf(0, controlBarBottom, screenW, top),
        intArrayOf(0, bottom, screenW, screenH),
        intArrayOf(0, top, left, bottom),
        intArrayOf(right, top, screenW, bottom)
    )

    val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
    } else {
        WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
    }

    for (r in rects) {
        val w = r[2] - r[0]
        val h = r[3] - r[1]
        if (w <= 0 || h <= 0) continue

        val blocker = object : View(context) {
            override fun onTouchEvent(event: MotionEvent): Boolean {
                return true
            }
        }

        val params = WindowManager.LayoutParams(
            w,
            h,
            windowType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = r[0]
            y = r[1]
        }

        try {
            windowManager.addView(blocker, params)
            dimBlockerViews.add(blocker)
            dimBlockerParamsList.add(params)
        } catch (e: Exception) {
            Log.e(TAG, "add blocker failed", e)
        }
    }
}

    // ========== v6.65: 来电/通话挤掉工作台后自动恢复 ==========
    // 工作台被系统来电全屏界面顶掉后，TYPE_ACCESSIBILITY_OVERLAY 窗口常被移除；
    // 原恢复路径只挂 ACTION_USER_PRESENT（解锁），若通话结束未解锁则永不恢复。
    // 这里补两条兜底：①亮屏 ACTION_SCREEN_ON ②电话挂断 CALL_STATE_IDLE。
    @Volatile
    private var isInCall = false
    @Volatile
    private var wasShowingBeforeCall = false
    private var phoneStateReceiver: BroadcastReceiver? = null

    /** v6.66: 锁屏时不应恢复工作台——亮屏但未解锁由 USER_PRESENT 负责恢复。 */
    private fun isDeviceLocked(): Boolean = try {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE)
                as? android.app.KeyguardManager
        km?.isKeyguardLocked == true
    } catch (e: Exception) {
        false
    }

    /** 记录来电前的可见状态，用于挂断后决定是否恢复 */
    private fun onCallStarted() {
        if (isInCall) return
        isInCall = true
        wasShowingBeforeCall = isShowing
        perfLog("call started, wasShowing=$wasShowingBeforeCall")
    }

    /**
     * 通话结束兜底恢复：延迟等来电界面退出后再挂载，避免刚挂断就被系统再次顶掉。
     * 幂等：restoreWorkbenchOnScreenOn 内部按 view.parent 判断，重复调用安全。
     */
    private fun onCallEnded() {
        if (!isInCall) return
        isInCall = false
        perfLog("call ended, wasShowing=$wasShowingBeforeCall")
        if (!wasShowingBeforeCall) return
        handler.postDelayed({
            try {
                if (!isShowing && !isDeviceLocked()) {
                    perfLog("call-end restore trigger")
                    restoreWorkbenchOnScreenOn()
                } else {
                    perfLog("call-end restore skipped: showing=$isShowing locked=${isDeviceLocked()}")
                }
            } catch (e: Exception) {
                Log.e(TAG, "call-end restore failed", e)
            }
        }, 1200)
    }

    private val phoneStateListener by lazy {
        object : android.telephony.PhoneStateListener() {
            override fun onCallStateChanged(state: Int, incomingNumber: String?) {
                when (state) {
                    TelephonyManager.CALL_STATE_RINGING,
                    TelephonyManager.CALL_STATE_OFFHOOK -> onCallStarted()
                    TelephonyManager.CALL_STATE_IDLE -> onCallEnded()
                }
            }
        }
    }

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenOff = true
                    hideWorkbenchOnScreenOff()
                }
                Intent.ACTION_SCREEN_ON -> {
                    isScreenOff = false
                    // v6.66: 亮屏恢复必须排除锁屏态——锁屏点亮会触发 SCREEN_ON，
                    // 但此时工作台应继续隐藏，等真正解锁(USER_PRESENT)再恢复。
                    // 通话中由 onCallEnded 负责，避免来电界面期间反复挂载。
                    val locked = isDeviceLocked()
                    perfLog("screen-on locked=$locked inCall=$isInCall showing=$isShowing")
                    if (!locked && !isInCall && !isShowing) {
                        handler.postDelayed({
                            try {
                                if (!isShowing && !isInCall && !isDeviceLocked()) {
                                    restoreWorkbenchOnScreenOn()
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "screen-on restore failed", e)
                            }
                        }, 400)
                    }
                }
                Intent.ACTION_USER_PRESENT -> {
                    isScreenOff = false
                    restoreWorkbenchOnScreenOn()
                }
            }
        }
    }

    private val configChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_CONFIGURATION_CHANGED) {
                handler.post {
                    val dm = context.resources.displayMetrics
                    val isLandscape = dm.widthPixels > dm.heightPixels
                    // 横竖屏切换时关闭省电图层
if (isDimOverlayShowing) {
    hideDimOverlay()
}

                    val hadLock = isLockOverlayShowing || (landscapeOverlay?.isLockShowing() == true)

                    hideLockOverlay()
                    landscapeOverlay?.hideLockOverlay()

                    if (hadLock) {
                        if (isLandscape) {
                            hide()
                            show()
                            landscapeOverlay?.show()
                            landscapeOverlay?.showLockOverlay()
                        } else {
                            landscapeOverlay?.hide()
                            hide()
                            show()
                            showLockOverlay()
                        }
                    } else {
                        if (isLandscape) {
                            hide()
                            show()
                            landscapeOverlay?.show()
                        } else {
                            landscapeOverlay?.hide()
                            hide()
                            show()
                        }
                    }
                }
            }
        }
    }

    init {
        perfLog("WorkbenchOverlay init START")
        val initStart = System.currentTimeMillis()

        val filter = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_CONFIGURATION_CHANGED)
        }
        try {
            context.registerReceiver(screenStateReceiver, filter)
            context.registerReceiver(configChangeReceiver, filter)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register receiver", e)
        }

        // v6.65: 注册电话状态监听——来电/通话会顶掉工作台，挂断后据此恢复
        try {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            tm?.listen(phoneStateListener, android.telephony.PhoneStateListener.LISTEN_CALL_STATE)
            perfLog("phoneStateListener registered")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register phoneStateListener", e)
        }

        loadBlacklist()
        initSlots()
        initAppContainer()

        try {
            iconLoader?.getIconForPackage(context, context.packageName)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load icon", e)
        }

        landscapeOverlay = LandscapeWorkbenchOverlay(service, manager)

        perfLog("WorkbenchOverlay init END: ${System.currentTimeMillis() - initStart}ms")

        preCreateAppListPanel()
        // v6.7.4: appQuerySink 常驻注册——主页直达后不再经过 showAppsList()，
        // 原唯一注册点失效导致搜索框字母 T9 匹配失灵。此处随浮层初始化幂等注册，
        // 无论从哪个入口进主页都有效。
        registerAppQuerySink()
    }

    /**
     * v6.7.4: 幂等注册拼音回传 sink。
     * init 块常驻调用 + showAppsList 分支复用，确保唯一逻辑源，避免两处漂移。
     * 输入字母 → 转发给预创建面板做 T9 匹配；空串 → 工作台复位。
     */
    private fun registerAppQuerySink() {
        try {
            AiConsoleClient.init(context)
            AiConsoleClient.appQuerySink = { q ->
                isSearchMode = q.isNotEmpty()
                preCreatedAppListPanel?.matchAppsFromAiQuery(q)
                // v5.4: 本地搜索清空输入框 → 工作台真正复位（分页归零 + 恢复常驻应用槽位）。
                if (q.isEmpty()) resetWorkbench()
            }
            ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                "AppQuery", "registerAppQuerySink: registered (常驻)")
        } catch (e: Throwable) {
            ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                "AppQuery", "registerAppQuerySink FAILED: ${e.message}")
        }
    }

    private fun hideWorkbenchOnScreenOff() {
        try {
            landscapeOverlay?.onScreenOff()
            // 锁屏时关闭省电图层
if (isDimOverlayShowing) {
    hideDimOverlay()
}

            val view = overlayViewRef?.get()
            if (view != null && isShowing) {
                windowManager.removeView(view)
            }
            isShowing = false
        } catch (e: Exception) {
            Log.e(TAG, "hideWorkbenchOnScreenOff failed", e)
        }
    }

    private fun restoreWorkbenchOnScreenOn() {
        try {
            val dm = context.resources.displayMetrics
            if (dm.widthPixels > dm.heightPixels) {
                hide()
                show()
                landscapeOverlay?.onScreenOn()
            } else {
                val view = overlayViewRef?.get()
                val params = workbenchParams
                if (view != null && params != null && view.parent == null) {
                    windowManager.addView(view, params)
                    isShowing = true
                } else {
                    show()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "restoreWorkbenchOnScreenOn failed", e)
            show()
        }
    }

    private fun preCreateAppListPanel() {
        perfLog("preCreateAppListPanel START")
        val startTime = System.currentTimeMillis()

        preCreateJob?.cancel()
        preCreateJob = coroutineScope.launch(Dispatchers.IO) {
            try {
                val apps = manager.getCachedApps()
                cachedApps = apps.toMutableList()
cachedAppsHash = apps.hashCode()
                perfLog("preCreateAppListPanel: got ${apps.size} apps in ${System.currentTimeMillis() - startTime}ms")

                val createStart = System.currentTimeMillis()
                val loader = iconLoader ?: IconLoader(false, null)
                val panel = AppListPanel(
    context = context,
    iconLoader = loader,
    coroutineScope = coroutineScope,
    onHidePanel = { hideAppsList() },
    onRefreshTiles = {},
    onShowSettings = {
        try {
            val intent = Intent(context, WorkbenchSettingsActivity::class.java)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            hideFloatForOutsideAction()   // v7.13: 设置页层级低于 AI 浮层，主动让出
            context.startActivity(intent)
            hideTransientOverlays()
        } catch (e: Exception) {
            ru.queuejw.lumetro.utils.FloatToast.show(context, "无法打开设置", Toast.LENGTH_SHORT)
        }
    },
    onShowFreezeDialog = {},
    onPinApp = {},
    onRefreshApps = { manager.refreshApps() },
    onAppsChanged = { apps ->
        updateSearchSlots(apps)
    },
    onPageChangeRequested = { direction ->
        if (direction > 0) {
            nextPage()
        } else {
            previousPage()
        }
    },
    onOpenNotificationCenter = {
        hideAppsList()
        try {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
        } catch (e: Exception) {
            try {
                val statusBarService = context.getSystemService(Context.STATUS_BAR_SERVICE)
                val method = statusBarService.javaClass.getMethod("expandNotificationsPanel")
                method.invoke(statusBarService)
            } catch (e2: Exception) {}
        }
    },
    onOpenControlCenter = {
        hideAppsList()
        try {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
        } catch (e: Exception) {
            try {
                val statusBarService = context.getSystemService(Context.STATUS_BAR_SERVICE)
                val method = statusBarService.javaClass.getMethod("expandSettingsPanel")
                method.invoke(statusBarService)
            } catch (e2: Exception) {}
        }
    },
    onLockRequested = {
        hide()
        showLockOverlay()
    },
    onUnlockRequested = {
        if (!isShowing) {
            show()
        }
    },
    // v4.5: 九键长按快捷已移除（能力迁至本地搜索「快捷」栏）。
    onKeyLongPress = null,
    overlayContext = service,
    onHideWorkbench = { hide() },
    onPowerSaveRequested = {
    showDimOverlay()
},
    // v3.2.18: 竖屏用原生 AI 窗取代九键面板
    useAiWindow = true,
    onAiAppQuery = { q ->
        // 输入即进入搜索模式；匹配为零（空串）时恢复工作台常驻应用
        isSearchMode = q.isNotEmpty()
        preCreatedAppListPanel?.matchAppsFromAiQuery(q)
        // v5.4: 清空输入框 → 工作台复位（分页归零 + 恢复默认槽位）
        if (q.isEmpty()) resetWorkbench()
    },
    aiWindowBoundsProvider = { computeAiWindowBounds() }
)


                val view = panel.createView()
                perfLog("preCreateAppListPanel: created view in ${System.currentTimeMillis() - createStart}ms")

                val loadStart = System.currentTimeMillis()
                panel.loadApps(apps)
                perfLog("preCreateAppListPanel: loaded data in ${System.currentTimeMillis() - loadStart}ms")

                withContext(Dispatchers.Main) {
                    preCreatedAppListPanel = panel
                    preCreatedView = view
                    isAppListReady = true
                    preheatAppListView(view)
                    val elapsed = System.currentTimeMillis() - startTime
                    perfLog("preCreateAppListPanel END: total ${elapsed}ms")
                    Log.d(TAG, "AppListPanel pre-created in ${elapsed}ms")
                }
            } catch (e: Exception) {
                perfLog("preCreateAppListPanel FAILED: ${e.message}")
                Log.e(TAG, "Pre-create AppListPanel failed", e)
            }
        }
    }

    private fun preheatAppListView(view: View) {
        val metrics = context.resources.displayMetrics
        val width = (metrics.widthPixels * settings.appListWidthRatio.coerceIn(0.5f, 1.0f)).toInt()
        val availableHeight = metrics.heightPixels - settings.height.dpToPx()
        val height = (availableHeight * settings.appListHeightRatio.coerceIn(0.1f, 2.0f)).toInt()
        if (width <= 0 || height <= 0) return

        android.os.Handler(android.os.Looper.getMainLooper()).post {
            if (view.width != 0 || view.height != 0) return@post
            try {
                view.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
                )
                view.layout(0, 0, width, height)
            } catch (e: Exception) {
                Log.e(TAG, "preheatAppListView failed", e)
            }
        }
    }

    private suspend fun getAppsWithCache(): List<App> {
        val apps = manager.getCachedApps()
        val newHash = apps.hashCode()

        if (cachedAppsHash != newHash) {
    perfLog("getAppsWithCache: apps changed, updating cache")
    cachedApps = apps.toMutableList()
    cachedAppsHash = newHash
}

val snapshot = cachedApps
return if (snapshot.isNotEmpty()) snapshot else apps
    }

    private fun updateSearchSlots(apps: List<App>) {
        searchAppSlots.clear()

        for (i in 0 until 6) {
            searchAppSlots.add("" to "")
        }

        for (app in apps.take(MAX_APPS)) {
            val pkg = app.mPackage ?: continue
            searchAppSlots.add(pkg to app.mName)
        }

        if (isSearchMode) {
            mergeSlots()
            currentPage = 1
            refreshAppSlots()
            updatePageIndicator()
        }
    }

    private fun mergeSlots() {
        appSlots.clear()
        appSlots.addAll(workbenchAppSlots.take(6))
        appSlots.addAll(searchAppSlots)
    }

    private fun loadBlacklist() {
        val saved = manager.getBlacklist()
        blacklist.clear()
        blacklist.addAll(saved)
    }

    private fun saveBlacklist() {
        manager.setBlacklist(blacklist)
    }

    private fun initSlots() {
        workbenchAppSlots.clear()
        searchAppSlots.clear()
        appSlots.clear()

        val saved = settings.appSlots
        if (saved.isNotEmpty()) {
            workbenchAppSlots.addAll(saved)
            while (workbenchAppSlots.size < 6) {
                workbenchAppSlots.add("" to "")
            }
        } else {
            val settingsPkg = "com.android.settings"
            val pkg = if (isAppInstalled(settingsPkg)) settingsPkg else ""
            val name = if (pkg.isEmpty()) "" else "设置"
            for (i in 0 until 6) {
                workbenchAppSlots.add(pkg to name)
            }
        }
        saveSlots()
    }

    private fun saveSlots() {
        settings.appSlots = workbenchAppSlots
    }

    private fun isAppInstalled(packageName: String): Boolean {
        return try {
            context.packageManager.getApplicationInfo(packageName, 0)
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun initAppContainer() {
        appContainer.removeAllViews()
        appContainer.orientation = LinearLayout.HORIZONTAL
        appContainer.gravity = Gravity.CENTER
        appContainer.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.MATCH_PARENT
        )
        appSlots.clear()
        appSlots.addAll(workbenchAppSlots)
        refreshAppSlots()
        isContainerInitialized = true
    }

    fun updateForegroundApp(packageName: String) {
        if (packageName == context.packageName) return
        if (blacklist.contains(packageName)) return
        if (manager.isAppFrozen(packageName)) return
        if (currentMode != Mode.NORMAL) return

        foregroundPackage = packageName

        try {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            val appName = pm.getApplicationLabel(appInfo).toString()

            workbenchAppSlots.removeAll { it.first == "" }

            workbenchAppSlots.removeAll { it.first == packageName }
            workbenchAppSlots.add(0, packageName to appName)

            while (workbenchAppSlots.size > MAX_APPS) {
                workbenchAppSlots.removeAt(workbenchAppSlots.size - 1)
            }

            while (workbenchAppSlots.size < 6) {
                workbenchAppSlots.add("" to "")
            }

            if (!isSearchMode) {
                appSlots.clear()
                appSlots.addAll(workbenchAppSlots)
            }

            saveSlots()
            refreshAppSlots()
        } catch (e: Exception) {
            Log.e(TAG, "updateForegroundApp failed", e)
        }
    }

    fun show() {
        animateSlotsOnNextRefresh = true
        if (isShowing) return

        val displayMetrics = context.resources.displayMetrics
        // v7.50: 横屏工作台适配——放到右半屏顶部，与左半屏 AI 窗、右半屏九键并排
        val landscape = displayMetrics.widthPixels > displayMetrics.heightPixels
        val barWidth = if (landscape) displayMetrics.widthPixels / 2 else displayMetrics.widthPixels

        if (overlayViewRef?.get() != null) {
            val view = overlayViewRef?.get()
            val params = workbenchParams
            if (view != null && params != null && params.width == barWidth) {
                try {
                    windowManager.addView(view, params)
                    isShowing = true
                    perfLog("show: re-added existing view")
                    return
                } catch (e: Exception) {
                    Log.e(TAG, "show: re-add failed", e)
                    overlayViewRef = null
                }
            } else {
                hide()
            }
        }
        if (isScreenOff) {
            prepareViews()
            return
        }

        currentPage = 0
        activateFreeformMode()

        val navBarHeight = getNavBarHeight()
        barHeight = navBarHeight

        val container = createWorkbenchView(barWidth)
        overlayViewRef = WeakReference(container)

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
        }

        val workbenchHeight = settings.height.dpToPx()
        workbenchParams = WindowManager.LayoutParams(
            barWidth,
            workbenchHeight,
            windowType,
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = if (landscape) (Gravity.TOP or Gravity.RIGHT)
                      else (Gravity.BOTTOM or Gravity.START)
            x = 0
            y = 0
        }

        try {
            windowManager.addView(container, workbenchParams)
            isShowing = true
        } catch (e: Exception) {
            Log.e(TAG, "show failed", e)
        }

        updatePageIndicator()
    }

    fun hide() {
        if (isAppsPanelShowing) {
            preCreatedAppListPanel?.clearSearch()
            hideAppsList()
        }
        currentMode = Mode.NORMAL
        currentPage = 0
        isSearchMode = false

        overlayViewRef?.get()?.let {
            try {
                windowManager.removeView(it)
            } catch (e: Exception) {
                Log.e(TAG, "hide failed", e)
            }
        }
        overlayViewRef = null
        workbenchParams = null
        isShowing = false
    }

    fun toggle() {
        if (isShowing) hide() else show()
    }

    fun isShowing(): Boolean = isShowing

    fun forceRefreshIcons() {
        iconLoader = manager.getIconLoader()
        perfLog("forceRefreshIcons")
        refreshAppSlots()

        val apps = manager.getCachedApps()
        cachedApps = apps.toMutableList()
        cachedAppsHash = apps.hashCode()

        if (isAppsPanelShowing) {
            preCreatedAppListPanel?.refresh(apps)
            Log.d(TAG, "App list panel refreshed with ${apps.size} apps")
        }

        var count = 0
        for (app in apps) {
            app.mPackage?.let { pkg ->
                val icon = iconLoader?.getIconForPackage(context, pkg)
                if (icon != null) {
                    count++
                }
            }
        }
        Log.d(TAG, "Preloaded $count icons")
    }

    fun removeAppFromSlots(packageName: String) {
        perfLog("removeAppFromSlots: $packageName")
        workbenchAppSlots.removeAll { it.first == packageName }
        if (!isSearchMode) {
            appSlots.clear()
            appSlots.addAll(workbenchAppSlots)
        }
        saveSlots()
        refreshAppSlots()
    }

    // ========== 应用列表面板 ==========
    private var isLoadingApps = false    // ← 新增字段

fun showAppsList(keepFloat: Boolean = false, filterOverride: String = "") {
    // v7.19: 「已冻结 / 未冻结 / 全部列表」快捷属于悬浮窗内动作，不收起 AI 悬浮窗，
    // 也不走 portraitAiMode 启动 Activity，而是直接把过滤结果刷到工作台图标列表。
    val filterSp = context.getSharedPreferences("ninekey_special", android.content.Context.MODE_PRIVATE)
    val pendingFilter = filterOverride.ifEmpty { filterSp.getString("pending_filter", "") ?: "" }
    if (pendingFilter.isNotEmpty()) filterSp.edit().putString("pending_filter", "").apply()
    val listShortcut = keepFloat || pendingFilter.isNotEmpty()
    if (!listShortcut) {
        // v7.02: 应用列表/AI 窗属于悬浮窗之外的动作，先收起悬浮窗。
        hideFloatForOutsideAction()
    }
    animateSlotsOnNextRefresh = true
    perfLog("showAppsList START listShortcut=$listShortcut filter=$pendingFilter")

    // v3.2.30: 竖屏 AI 栏启动全屏 Web 对话 Activity（Activity 窗口天然有 IME token，
    // 键盘回避交给系统 adjustResize）。工作台是 TYPE_ACCESSIBILITY_OVERLAY 底部一条，
    // 与 Activity 不冲突 —— 保持常驻，用作拼音字母的实时 T9 应用匹配显示。
    if (portraitAiMode && !listShortcut) {
        ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
            "BenchPerf", "showAppsList AI branch: launch WebConsoleActivity")
        // v6.7.4: 复用常驻注册方法（init 块已注册，此处幂等再确认），
        // 拼音回传 sink 统一在此方法内定义，不再各写一份。
        registerAppQuerySink()
        try {
            // 不再 suspend/hide 工作台：底部浮层不抢焦点、不挡 Activity，保持常驻显示匹配结果。
            val intent = android.content.Intent(context,
                ru.queuejw.lumetro.web.WebConsoleActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (e: Throwable) {
            ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                "BenchPerf", "launch AI Activity failed: ${e.message}")
        }
        return
    }

    // v7.20: 列表快捷绝不显示全屏旧九键图层；若此前已残留则先移除，避免全透明层阻断触摸
    if (isAppsPanelShowing) {
        hideAppsList()
        if (!listShortcut) return
    }

    if (!isShowing) {
        show()
    }

    // ★ 如果已经在加载中，直接返回，不再递归
    if (isLoadingApps) {
        perfLog("showAppsList: already loading, skip")
        return
    }

    isSearchMode = true
    searchAppSlots.clear()

    for (i in 0 until 6) {
        searchAppSlots.add("" to "")
    }

    val managerApps = manager.getCachedApps()
    if (managerApps.isNotEmpty()) {
        cachedApps = managerApps.toMutableList()
        cachedAppsHash = managerApps.hashCode()
        perfLog("showAppsList: synced cachedApps from manager (${managerApps.size})")
    }
    val allApps = managerApps.ifEmpty { cachedApps }
    // v7.19: 列表快捷按冻结状态过滤，直接刷到工作台图标列表
    val displayApps = if (pendingFilter.isEmpty()) allApps else {
        val hidden = ru.queuejw.lumetro.components.freeze.FreezeManager.getHiddenList(context).toSet()
        allApps.filter { app ->
            val pkg = app.mPackage ?: return@filter false
            if (pkg in hidden) return@filter false
            when (pendingFilter) {
                "frozen" -> ru.queuejw.lumetro.components.freeze.FreezeManager.isFrozen(context, pkg)
                "unfrozen" -> !ru.queuejw.lumetro.components.freeze.FreezeManager.isFrozen(context, pkg)
                else -> true
            }
        }.sortedBy { it.mName }
    }
    for (app in displayApps.take(MAX_APPS)) {
        val pkg = app.mPackage ?: continue
        searchAppSlots.add(pkg to app.mName)
    }

    mergeSlots()
    currentPage = 1
    refreshAppSlots()
    updatePageIndicator()

    if (listShortcut) {
        // v7.20: 列表快捷只把过滤结果刷到底部工作台图标，完全跳过
        // showPreCreatedAppList / showAppsListFallback —— 它们会 addView 全屏
        // TYPE_ACCESSIBILITY_OVERLAY 旧九键图层（dimAlpha=0 时全透明且阻断触摸）。
        if (allApps.isEmpty()) {
            isLoadingApps = true
            coroutineScope.launch(Dispatchers.IO) {
                val apps = manager.getCachedApps()
                withContext(Dispatchers.Main) {
                    cachedApps = apps.toMutableList()
                    cachedAppsHash = apps.hashCode()
                    isLoadingApps = false
                    if (apps.isNotEmpty()) showAppsList(true, pendingFilter)
                }
            }
        }
        perfLog("showAppsList: list shortcut done, full-screen app list skipped")
        return
    }

    if (cachedApps.isEmpty()) {
        perfLog("showAppsList: cachedApps is empty, loading from manager")
        isLoadingApps = true
        coroutineScope.launch(Dispatchers.IO) {
            val apps = manager.getCachedApps()
            withContext(Dispatchers.Main) {
                cachedApps = apps.toMutableList()
                cachedAppsHash = apps.hashCode()
                isLoadingApps = false
                // ★ 只有加载到非空数据才重试
                if (apps.isNotEmpty()) {
                    showAppsList(keepFloat, pendingFilter)
                } else {
                    perfLog("showAppsList: manager also returned empty, abort")
                    ru.queuejw.lumetro.utils.FloatToast.show(context, "无法加载应用列表", Toast.LENGTH_SHORT)
                }
            }
        }
        return
    }

    if (isAppListReady && preCreatedView != null && preCreatedAppListPanel != null) {
        showPreCreatedAppList(pendingFilter, displayApps)
        return
    }

    perfLog("showAppsList: pre-created not ready, using fallback")
    showAppsListFallback(pendingFilter, displayApps)
}

    private fun getOverlayWindowType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } catch (e: Exception) {
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            }
        } else {
            WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
        }
    }

    /** v3.2.18: AI 窗取代九键面板，沿用同一套面板尺寸/位置参数（宽/高比 + 垂直偏移）。 */
    private fun computeAiWindowBounds(): android.graphics.Rect {
        val sw = context.resources.displayMetrics.widthPixels
        val sh = context.resources.displayMetrics.heightPixels
        val widthRatio = settings.appListWidthRatio.coerceIn(0.5f, 1.0f)
        // v3.2.21: 上限从 2.0 压到 1.0，窗口不得高于可用区，避免盖住底部手势条
        val heightRatio = settings.appListHeightRatio.coerceIn(0.1f, 1.0f)
        val verticalOffset = settings.appListVerticalOffset.coerceIn(-400, 400).dpToPx()
        val appsWidth = (sw * widthRatio).toInt()
        val workbenchHeight = settings.height.dpToPx()
        // 底部给系统手势条留安全区（约 32dp），窗口底边不得超过它
        val gestureSafeBottom = sh - 32.dpToPx()
        val availableHeight = (gestureSafeBottom - workbenchHeight).coerceAtLeast(1)
        val appsHeight = (availableHeight * heightRatio).toInt().coerceAtLeast(1)
        val topMargin = ((availableHeight - appsHeight) / 2) + verticalOffset
        val left = ((sw - appsWidth) / 2).coerceAtLeast(0)
        // top 上限钳制：窗口底边不越过手势安全区
        val top = topMargin.coerceIn(0, (gestureSafeBottom - appsHeight).coerceAtLeast(0))
        return android.graphics.Rect(left, top, left + appsWidth, top + appsHeight)
    }

    private fun showPreCreatedAppList(pendingFilter: String = "", displayApps: List<App> = emptyList()) {
        val startTime = System.currentTimeMillis()
        perfLog("showPreCreatedAppList START")

        try {
            val screenWidth = context.resources.displayMetrics.widthPixels
            val screenHeight = context.resources.displayMetrics.heightPixels

            val widthRatio = settings.appListWidthRatio.coerceIn(0.5f, 1.0f)
            val heightRatio = settings.appListHeightRatio.coerceIn(0.1f, 2.0f)
            val verticalOffset = settings.appListVerticalOffset.coerceIn(-400, 400).dpToPx()
            val cornerRadius = settings.appListCornerRadius.coerceIn(0, 50).dpToPx().toFloat()
            val dimAlpha = settings.appListDimAlpha.coerceIn(0.0f, 0.9f)

            val appsWidth = (screenWidth * widthRatio).toInt()
            val workbenchHeight = settings.height.dpToPx()
            val availableHeight = screenHeight - workbenchHeight
            val appsHeight = (availableHeight * heightRatio).toInt()
            val topMargin = ((availableHeight - appsHeight) / 2) + verticalOffset

            val rootContainer = FrameLayout(context).apply {
                val alphaInt = (dimAlpha * 255).toInt()
                setBackgroundColor(Color.argb(alphaInt, 0, 0, 0))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setOnTouchListener { _, event ->
                    // 这个监听器只会收到「面板以外」的事件：面板内的 DOWN 会被
                    // contentContainer 的子 View 消费。原先只在 ACTION_UP 且位移
                    // 很小时才收起，滑动空白区域既不收起也无法透传给桌面，手感很糟。
                    // 现在外部任意按下（点击或滑动起手）都立刻收起面板。
                    if (event.action == MotionEvent.ACTION_DOWN) {
                        hideAppsList()
                    }
                    false
                }

                isFocusable = true
                isFocusableInTouchMode = true
                requestFocus()
                setOnKeyListener { _, keyCode, event ->
                    if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                        perfLog("Back key pressed, hiding app list")
                        hideAppsList()
                        true
                    } else {
                        false
                    }
                }
            }

            val contentContainer = FrameLayout(context).apply {
                setBackgroundColor(Color.TRANSPARENT)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: android.graphics.Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, cornerRadius)
                        }
                    }
                    clipToOutline = true
                    elevation = if (style.reduceEffects) 0f else 24f
                }
            }

            val contentParams = FrameLayout.LayoutParams(appsWidth, appsHeight)
            contentParams.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            contentParams.topMargin = topMargin
            contentContainer.layoutParams = contentParams

            val view = preCreatedView
            if (view != null) {
                (view.parent as? ViewGroup)?.removeView(view)
                contentContainer.addView(view)

                val currentApps = manager.getCachedApps()
                cachedApps = currentApps.toMutableList()
                cachedAppsHash = currentApps.hashCode()
            }

            rootContainer.addView(contentContainer)

            val windowType = getOverlayWindowType()
            perfLog("showPreCreatedAppList: using windowType=$windowType")

            appsPanelParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                windowType,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
            }

            appsPanelViewRef = WeakReference(rootContainer)
            val addStart = System.currentTimeMillis()
            windowManager.addView(rootContainer, appsPanelParams)
            perfLog("showPreCreatedAppList: addView in ${System.currentTimeMillis() - addStart}ms")
            isAppsPanelShowing = true

            rootContainer.post {
                rootContainer.requestFocus()
                preCreatedAppListPanel?.refresh(manager.getCachedApps())
                // v7.19: refresh 会按全量应用重刷图标列表，列表快捷需在其后重新施加过滤结果
                if (pendingFilter.isNotEmpty()) updateSearchSlots(displayApps)
            }

            val elapsed = System.currentTimeMillis() - startTime
            perfLog("showPreCreatedAppList END: ${elapsed}ms")
            Log.d(TAG, "Pre-created AppList shown in ${elapsed}ms")

        } catch (e: Exception) {
            perfLog("showPreCreatedAppList FAILED: ${e.message}")
            Log.e(TAG, "showPreCreatedAppList failed", e)
            showAppsListFallback()
        }
    }

    private fun showAppsListFallback(pendingFilter: String = "", displayApps: List<App> = emptyList()) {
        val startTime = System.currentTimeMillis()
        perfLog("showAppsListFallback START")

        try {
            val snapFB = cachedApps
if (snapFB.isEmpty()) {
    perfLog("showAppsListFallback: cachedApps is empty, loading...")
    val apps = runBlocking { manager.getCachedApps() }
    cachedApps = apps.toMutableList()
    cachedAppsHash = apps.hashCode()
    if (apps.isEmpty()) {
        perfLog("showAppsListFallback: no apps loaded!")
        ru.queuejw.lumetro.utils.FloatToast.show(context, "无法加载应用列表", Toast.LENGTH_SHORT)
        return
    }
}

            val screenWidth = context.resources.displayMetrics.widthPixels
            val screenHeight = context.resources.displayMetrics.heightPixels

            val widthRatio = settings.appListWidthRatio.coerceIn(0.5f, 1.0f)
            val heightRatio = settings.appListHeightRatio.coerceIn(0.1f, 2.0f)
            val verticalOffset = settings.appListVerticalOffset.coerceIn(0, 400).dpToPx()
            val cornerRadius = settings.appListCornerRadius.coerceIn(0, 50).dpToPx().toFloat()
            val dimAlpha = settings.appListDimAlpha.coerceIn(0.0f, 0.9f)

            val appsWidth = (screenWidth * widthRatio).toInt()
            val workbenchHeight = settings.height.dpToPx()
            val availableHeight = screenHeight - workbenchHeight
            val appsHeight = (availableHeight * heightRatio).toInt()
            val topMargin = ((availableHeight - appsHeight) / 2) + verticalOffset

            val rootContainer = FrameLayout(context).apply {
                val alphaInt = (dimAlpha * 255).toInt()
                setBackgroundColor(Color.argb(alphaInt, 0, 0, 0))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setOnTouchListener { _, event ->
                    // 这个监听器只会收到「面板以外」的事件：面板内的 DOWN 会被
                    // contentContainer 的子 View 消费。原先只在 ACTION_UP 且位移
                    // 很小时才收起，滑动空白区域既不收起也无法透传给桌面，手感很糟。
                    // 现在外部任意按下（点击或滑动起手）都立刻收起面板。
                    if (event.action == MotionEvent.ACTION_DOWN) {
                        hideAppsList()
                    }
                    false
                }

                isFocusable = true
                isFocusableInTouchMode = true
                requestFocus()
                setOnKeyListener { _, keyCode, event ->
                    if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                        perfLog("Back key pressed, hiding app list")
                        hideAppsList()
                        true
                    } else {
                        false
                    }
                }
            }

            val contentContainer = FrameLayout(context).apply {
                setBackgroundColor(Color.TRANSPARENT)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: android.graphics.Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, cornerRadius)
                        }
                    }
                    clipToOutline = true
                    elevation = if (style.reduceEffects) 0f else 24f
                }
            }

            val contentParams = FrameLayout.LayoutParams(appsWidth, appsHeight)
            contentParams.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            contentParams.topMargin = topMargin
            contentContainer.layoutParams = contentParams

            val createStart = System.currentTimeMillis()
            val loader = iconLoader ?: IconLoader(false, null)
            val panel = AppListPanel(
    context = context,
    iconLoader = loader,
    coroutineScope = coroutineScope,
    onHidePanel = { hideAppsList() },
    onRefreshTiles = {},
    onShowSettings = {
        try {
            val intent = Intent(context, WorkbenchSettingsActivity::class.java)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            hideFloatForOutsideAction()   // v7.13: 设置页层级低于 AI 浮层，主动让出
            context.startActivity(intent)
            hideTransientOverlays()
        } catch (e: Exception) {
            ru.queuejw.lumetro.utils.FloatToast.show(context, "无法打开设置", Toast.LENGTH_SHORT)
        }
    },
    onShowFreezeDialog = {},
    onPinApp = {},
    onRefreshApps = { manager.refreshApps() },
    onAppsChanged = { apps ->
        updateSearchSlots(apps)
    },
    onPageChangeRequested = { direction ->
        if (direction > 0) {
            nextPage()
        } else {
            previousPage()
        }
    },
    onOpenNotificationCenter = {
        hideAppsList()
        try {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
        } catch (e: Exception) {
            try {
                val statusBarService = context.getSystemService(Context.STATUS_BAR_SERVICE)
                val method = statusBarService.javaClass.getMethod("expandNotificationsPanel")
                method.invoke(statusBarService)
            } catch (e2: Exception) {}
        }
    },
    onOpenControlCenter = {
        hideAppsList()
        try {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
        } catch (e: Exception) {
            try {
                val statusBarService = context.getSystemService(Context.STATUS_BAR_SERVICE)
                val method = statusBarService.javaClass.getMethod("expandSettingsPanel")
                method.invoke(statusBarService)
            } catch (e2: Exception) {}
        }
    },
    onLockRequested = {
        hide()
        showLockOverlay()
    },
    onUnlockRequested = {
        if (!isShowing) {
            show()
        }
    },
    // v4.5: 九键长按快捷已移除（能力迁至本地搜索「快捷」栏）。
    onKeyLongPress = null,
    overlayContext = service,
    onHideWorkbench = { hide() },
    onPowerSaveRequested = {
    showDimOverlay()
},
    useAiWindow = true,
    onAiAppQuery = { q ->
        isSearchMode = q.isNotEmpty()
        preCreatedAppListPanel?.matchAppsFromAiQuery(q)
        // v5.4: 清空输入框 → 工作台复位（分页归零 + 恢复默认槽位）
        if (q.isEmpty()) resetWorkbench()
    },
    aiWindowBoundsProvider = { computeAiWindowBounds() }
)
            preCreatedAppListPanel = panel

            val view = panel.createView()
            preCreatedView = view
            perfLog("showAppsListFallback: created view in ${System.currentTimeMillis() - createStart}ms")

            contentContainer.addView(view)
            view.setOnTouchListener { _, _ -> false }

            val loadStart = System.currentTimeMillis()
            panel.loadApps(cachedApps.toList())
            perfLog("showAppsListFallback: loaded ${cachedApps.size} apps in ${System.currentTimeMillis() - loadStart}ms")

            rootContainer.addView(contentContainer)

            val windowType = getOverlayWindowType()

            appsPanelParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                windowType,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
            }

            appsPanelViewRef = WeakReference(rootContainer)
            windowManager.addView(rootContainer, appsPanelParams)
            isAppsPanelShowing = true
            isAppListReady = true

            rootContainer.post {
                rootContainer.requestFocus()
                preCreatedAppListPanel?.refresh(manager.getCachedApps())
                // v7.19: refresh 会按全量应用重刷图标列表，列表快捷需在其后重新施加过滤结果
                if (pendingFilter.isNotEmpty()) updateSearchSlots(displayApps)
            }

            val elapsed = System.currentTimeMillis() - startTime
            perfLog("showAppsListFallback END: ${elapsed}ms")
            Log.d(TAG, "Fallback AppList shown in ${elapsed}ms")

        } catch (e: Exception) {
            perfLog("showAppsListFallback FAILED: ${e.message}")
            Log.e(TAG, "showAppsListFallback failed", e)
            ru.queuejw.lumetro.utils.FloatToast.show(context, "无法打开应用列表", Toast.LENGTH_SHORT)
        }
    }

    /**
     * 跳上层 Activity（设置/Web/控制台）前收起所有瞬时浮层。
     * 竖屏 AI 窗是独立浮窗、不走 isAppsPanelShowing，必须显式隐藏；
     * 运行日志浮层与 AI 窗会盖在新开的 Activity 上，一并收起。
     */
    private fun hideTransientOverlays() {
        runCatching { preCreatedAppListPanel?.hideAiWindow() }
        runCatching { hideAppsList() }
        runCatching { ru.queuejw.lumetro.components.core.ai.AiLogOverlay.hideActive() }
    }

    fun hideAppsList() {
        perfLog("hideAppsList")
        // v7.14: 锁定模式开启时九键面板不自动收起，再次点「锁定模式」解锁
        val locked = try {
            context.getSharedPreferences("ninekey_special", android.content.Context.MODE_PRIVATE)
                .getBoolean("lock_mode", false)
        } catch (e: Exception) { false }
        if (locked) {
            ru.queuejw.lumetro.utils.FloatToast.show(context, "锁定模式已开启，再次点「锁定模式」解锁", Toast.LENGTH_SHORT)
            return
        }
        if (!isAppsPanelShowing) return
        preCreatedAppListPanel?.clearSearch()

        isSearchMode = false
        appSlots.clear()
        appSlots.addAll(workbenchAppSlots)
        currentPage = 0
        refreshAppSlots()
        updatePageIndicator()

        try {
            appsPanelViewRef?.get()?.let {
                windowManager.removeView(it)
                (it as? ViewGroup)?.removeAllViews()
            }
        } catch (e: Exception) {
            Log.e(TAG, "hideAppsList failed", e)
        }
        appsPanelViewRef = null
        appsPanelParams = null
        isAppsPanelShowing = false
    }

    /** 外观设置变更后丢弃旧的九键视图并重新预创建 */
    fun invalidateAppListCache() {
        hideAppsList()
        preCreateJob?.cancel()
        preCreatedAppListPanel?.clearResources()
        preCreatedAppListPanel = null
        preCreatedView = null
        isAppListReady = false
        preCreateAppListPanel()
    }

    fun toggleAppsList() {
        // v7.02: 应用列表/AI 窗属于悬浮窗外动作，先收起悬浮窗。
        hideFloatForOutsideAction()
        // v3.2.18: 竖屏——九键面板已被原生 AI 窗取代，toggle AI 窗；横屏仍走九键面板。
        if (portraitAiMode) {
            val panel = preCreatedAppListPanel
            if (panel?.isAiWindowVisible() == true) {
                panel.hideAiWindow()
                // 收起 AI 窗后清空匹配、恢复工作台常驻应用
                isSearchMode = false
                appSlots.clear()
                appSlots.addAll(workbenchAppSlots)
                currentPage = 0
                refreshAppSlots()
                updatePageIndicator()
            } else {
                AiConsoleClient.init(context)
                panel?.showAiWindow()
            }
            return
        }
        if (isAppsPanelShowing) {
            hideAppsList()
        } else {
            showAppsList()
        }
    }

    private fun prepareViews() {
        if (overlayViewRef?.get() == null) {
            val displayMetrics = context.resources.displayMetrics
            val screenWidth = displayMetrics.widthPixels
            val container = createWorkbenchView(screenWidth)
            overlayViewRef = WeakReference(container)
            perfLog("prepareViews: views pre-created")
        }
    }

    // ========== 工作台视图 ==========
    private fun createWorkbenchView(screenWidth: Int): FrameLayout {
        val workbenchHeight = settings.height.dpToPx()
        barHeight = workbenchHeight
        keycapStates.clear()

        val container = GestureContainer(context,
            // v7.02: phase2「上滑不松手接下滑」= HOME 键，回只有壁纸和手势区的空白主页。
            onHomeGesture = {
                hideFloatForOutsideAction()
                performHome()
            },
            // 以下手势均在悬浮窗之外完成 → 先收起悬浮窗再执行原动作。
            onPrevPage = {
                // v7.14: 左右滑动工作台图标可能是在 T9 映射选择应用，不收起悬浮窗
                previousPage()
            },
            onNextPage = {
                // v7.14: 同上，保持悬浮窗常驻
                nextPage()
            },
            onRecentGesture = {
                hideFloatForOutsideAction()
                performRecent()
            },
            // v7.02: phase1「上滑松手」与左侧搜索键功能一致——悬浮窗开关
            // （不存在则呼出+复位搜索页+聚焦弹键盘；已存在则隐藏）。
            onOpenKeyboard = {
                toggleSearchFloat()
            }
        ).apply {
            background = StyleImageStore.background(
                context, StyleImageStore.WORKBENCH, style.workbenchAlpha
            ) ?: android.graphics.drawable.ColorDrawable(style.workbenchBackground)
            val radius = style.workbenchCornerDp.dpToPx().toFloat()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: android.graphics.Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, radius)
                    }
                }
                clipToOutline = true
                elevation = if (style.reduceEffects) 0f else 12f
            }
        }

        val glowLine = View(context).apply {
            setBackgroundColor(WorkbenchStyle.colorOf(style.workbenchLineColor))
            visibility = if (style.workbenchLineVisible) View.VISIBLE else View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                1.dpToPx()
            )
        }
        container.addView(glowLine)

        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(0, 0, 0, 0)
            layoutParams = FrameLayout.LayoutParams(
                screenWidth,
                workbenchHeight
            )
        }

        val fixedContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        }

        if (!isContainerInitialized) {
            initAppContainer()
        }
        appContainer.parent?.let { (it as? ViewGroup)?.removeView(appContainer) }

        appContainer.gravity = Gravity.CENTER
        fixedContainer.addView(appContainer)
        topBar.addView(fixedContainer)
        container.addView(topBar)

        return container
    }

    // ========== 手势容器 ==========
private inner class GestureContainer(
    context: Context,
    private val onHomeGesture: () -> Unit,
    private val onPrevPage: () -> Unit,
    private val onNextPage: () -> Unit,
    private val onRecentGesture: () -> Unit,
    private val onOpenKeyboard: () -> Unit
) : FrameLayout(context) {

    private var touchStartX = 0f
    private var touchStartY = 0f
    private var touchStartRawX = 0f
    private var touchStartRawY = 0f
    private var gesturePhase = 0
    private var lastMoveY = 0f
    private var gestureCompleted = false
    private var isIntercepting = false
    private var isTimeout = false
    private var isDragging = false
    private var downTime = 0L

    private val handler = Handler(Looper.getMainLooper())

    private var timeoutRunnable: Runnable? = null

    private val SWIPE_THRESHOLD = 50f          // 从 25f 提到 50f
    private val TIMEOUT_MS = 500L
    private val ANGLE_MIN = 10.0
    private val ANGLE_MAX = 90.0
    private val DISTANCE_MIN = 15f
    private val LONG_PRESS_GUARD_MS = 400L

    private val screenWidth = context.resources.displayMetrics.widthPixels.toFloat()
    private val screenHeight = context.resources.displayMetrics.heightPixels.toFloat()

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                // 工作台被触摸 = AI 窗外的操作，主动收起 AI 窗
                // （工作台是更高层的 ACCESSIBILITY_OVERLAY，AI 窗收不到外部触摸）
                ru.queuejw.lumetro.ai.NativeAiChatWindow.hideActive()
                ru.queuejw.lumetro.web.WebAiChatWindow.hideActive()
                touchStartX = event.x
                touchStartY = event.y
                touchStartRawX = event.rawX
                touchStartRawY = event.rawY
                lastMoveY = event.y
                gesturePhase = 0
                gestureCompleted = false
                isIntercepting = false
                isTimeout = false
                isDragging = false
                downTime = System.currentTimeMillis()

                TouchLogger.log(
                    "IC_DOWN x=${event.x} y=${event.y} rawX=${event.rawX} rawY=${event.rawY} " +
                    "inMain=${isInMainArea(event.x)} inLeftBottom=${isInLeftBottomRegion(event.rawX, event.rawY)}"
                )

                timeoutRunnable = Runnable {
                    if (!gestureCompleted) {
                        isTimeout = true
                        gestureCompleted = true
                        isIntercepting = false
                        parent?.requestDisallowInterceptTouchEvent(false)
                        TouchLogger.log("IC_TIMEOUT")
                    }
                }
                handler.postDelayed(timeoutRunnable!!, TIMEOUT_MS)

                return false
            }

            MotionEvent.ACTION_MOVE -> {
                if (gestureCompleted || isTimeout) return false

                val dx = event.x - touchStartX
                val dy = event.y - touchStartY
                val distance = sqrt(dx * dx + dy * dy)
                val elapsed = System.currentTimeMillis() - downTime

                if (isIntercepting) {
                    TouchLogger.log("IC_MOVE already intercepting d=$distance")
                    return true
                }

                // 长按保护期：400ms 内小幅移动不拦截
                if (elapsed < LONG_PRESS_GUARD_MS && distance < SWIPE_THRESHOLD) {
                    TouchLogger.log("IC_MOVE guard d=$distance elapsed=$elapsed")
                    return false
                }

                if (distance > SWIPE_THRESHOLD) {
                    val inMainArea = isInMainArea(touchStartX)
                    val inLeftBottom = isInLeftBottomRegion(touchStartRawX, touchStartRawY)

                    TouchLogger.log(
                        "IC_MOVE exceed d=$distance dx=$dx dy=$dy elapsed=$elapsed " +
                        "inMain=$inMainArea inLeftBottom=$inLeftBottom"
                    )

                    if (inMainArea || inLeftBottom) {
                        isIntercepting = true
                        isDragging = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                        TouchLogger.log("IC_MOVE -> INTERCEPT")
                        return true
                    } else {
                        gestureCompleted = true
                        gesturePhase = 0
                        timeoutRunnable?.let { handler.removeCallbacks(it) }
                        TouchLogger.log("IC_MOVE -> NOT INTERCEPT (outside area)")
                        return false
                    }
                }
                return false
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                TouchLogger.log(
                    "IC_UP/CANCEL action=${event.action} gestureCompleted=$gestureCompleted isTimeout=$isTimeout isIntercepting=$isIntercepting"
                )
                if (!gestureCompleted) {
                    timeoutRunnable?.let { handler.removeCallbacks(it) }
                    resetState()
                }
                return false
            }
        }
        return super.onInterceptTouchEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_MOVE -> {
                if (gestureCompleted || isTimeout) return true

                val dx = event.x - touchStartX
                val dy = event.y - touchStartY
                val distance = sqrt(dx * dx + dy * dy)

                if (distance < 10) return true

                if (isInMainArea(touchStartX)) {
                    if (gesturePhase == 0 && dy < -SWIPE_THRESHOLD) {
                        gesturePhase = 1
                        lastMoveY = event.y
                        TouchLogger.log("TE phase=1 (up-detect) dy=$dy")
                    }
                    if (gesturePhase == 1 && event.y - lastMoveY > SWIPE_THRESHOLD) {
                        gesturePhase = 2
                        TouchLogger.log("TE phase=2 (search gesture)")
                    }
                    if (gesturePhase == 0 && dx > SWIPE_THRESHOLD) {
                        gesturePhase = 4
                        TouchLogger.log("TE phase=4 (swipe left)")
                    }
                    if (gesturePhase == 0 && dx < -SWIPE_THRESHOLD) {
                        gesturePhase = 5
                        TouchLogger.log("TE phase=5 (swipe right)")
                    }
                }

                if (isInLeftBottomRegion(touchStartRawX, touchStartRawY)) {
                    val angle = kotlin.math.abs(Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())))
                    if (distance > DISTANCE_MIN && angle in ANGLE_MIN..ANGLE_MAX) {
                        if (gesturePhase != 3) {
                            gesturePhase = 3
                            TouchLogger.log("TE phase=3 (recent) angle=$angle")
                        }
                    }
                }

                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                TouchLogger.log(
                    "TE_UP action=${event.action} phase=$gesturePhase isTimeout=$isTimeout gestureCompleted=$gestureCompleted"
                )
                timeoutRunnable?.let { handler.removeCallbacks(it) }

                if (isTimeout) {
                    resetState()
                    return true
                }

                if (!gestureCompleted) {
                    when (gesturePhase) {
                        1 -> {
                            gestureCompleted = true
                            TouchLogger.log("TE -> onOpenKeyboard (v7.02: toggleSearchFloat)")
                            onOpenKeyboard()
                            resetState()
                            return true
                        }
                        2 -> {
                            gestureCompleted = true
                            TouchLogger.log("TE -> onHomeGesture (v7.02: HOME home screen)")
                            onHomeGesture()
                            resetState()
                            return true
                        }
                        3 -> {
                            gestureCompleted = true
                            TouchLogger.log("TE -> onRecentGesture")
                            onRecentGesture()
                            resetState()
                            return true
                        }
                        4 -> {
                            gestureCompleted = true
                            TouchLogger.log("TE -> onPrevPage")
                            onPrevPage()
                            resetState()
                            return true
                        }
                        5 -> {
                            gestureCompleted = true
                            TouchLogger.log("TE -> onNextPage")
                            onNextPage()
                            resetState()
                            return true
                        }
                        else -> {
                            TouchLogger.log("TE -> no phase matched")
                        }
                    }
                }

                resetState()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun resetState() {
        gesturePhase = 0
        gestureCompleted = false
        isIntercepting = false
        isTimeout = false
        isDragging = false
        timeoutRunnable = null
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    private fun isInMainArea(x: Float): Boolean {
        val width = width.toFloat()
        return x > width / 4
    }

    private fun isInLeftBottomRegion(rawX: Float, rawY: Float): Boolean {
        val inLeft = rawX < screenWidth / 4
        val inBottom = rawY > screenHeight / 2
        return inLeft && inBottom
    }
}

    // ========== 分页功能 ==========
    private fun previousPage() {
        // v7.14: 去掉 hideFloatForOutsideAction——左右滑图标可能是 T9 映射选应用
        val filtered = getFilteredApps()
        val totalPages = ((filtered.size + ITEMS_PER_PAGE - 1) / ITEMS_PER_PAGE).coerceAtLeast(1)
        currentPage = (currentPage - 1 + totalPages) % totalPages
        animateSlotsOnNextRefresh = true
        refreshAppSlots()
        updatePageIndicator()
    }

    private fun nextPage() {
        // v7.14: 同上，翻页不收悬浮窗
        val filtered = getFilteredApps()
        val totalPages = ((filtered.size + ITEMS_PER_PAGE - 1) / ITEMS_PER_PAGE).coerceAtLeast(1)
        currentPage = (currentPage + 1) % totalPages
        animateSlotsOnNextRefresh = true
        refreshAppSlots()
        updatePageIndicator()
    }

    private fun getFilteredApps(): List<Pair<String, String>> {
        return when (currentMode) {
            Mode.NORMAL, Mode.ADD -> {
                if (isSearchMode) {
                    appSlots.filter {
                        it.first.isNotEmpty() && !blacklist.contains(it.first)
                    }
                } else {
                    appSlots.filter {
                        it.first.isNotEmpty() && !blacklist.contains(it.first) && !manager.isAppFrozen(it.first)
                    }
                }
            }
            Mode.REMOVE -> {
                blacklist.map { pkg ->
                    try {
                        val pm = context.packageManager
                        val info = pm.getApplicationInfo(pkg, 0)
                        val name = pm.getApplicationLabel(info).toString()
                        pkg to name
                    } catch (e: Exception) {
                        pkg to pkg
                    }
                }
            }
        }
    }

    private fun getCurrentPageApps(): List<Pair<String, String>> {
        val filtered = getFilteredApps()
        val start = currentPage * ITEMS_PER_PAGE
        val end = minOf(start + ITEMS_PER_PAGE, filtered.size)
        return if (start < filtered.size) filtered.subList(start, end) else emptyList()
    }

    private fun getTotalPages(): Int {
        val total = getFilteredApps().size
        return ((total + ITEMS_PER_PAGE - 1) / ITEMS_PER_PAGE).coerceAtLeast(1)
    }

    private fun updatePageIndicator() {
        val totalPages = getTotalPages()
        if (totalPages <= 1) {
            pageIndicatorRef?.get()?.visibility = View.GONE
            return
        }

        var indicator = pageIndicatorRef?.get()
        if (indicator == null) {
            indicator = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                visibility = View.VISIBLE
                val dotSize = 2.dpToPx()
                setPadding(0, 0, 0, 0)
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    dotSize
                ).apply {
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    bottomMargin = 1.dpToPx()
                }
            }
            overlayViewRef?.get()?.addView(indicator)
            pageIndicatorRef = WeakReference(indicator)
        }

        indicator?.let {
            it.removeAllViews()
            it.visibility = View.VISIBLE

            val dotSize = 2.dpToPx()
            val spacing = 2.dpToPx()
            val halfSpacing = spacing / 2

            for (i in 0 until totalPages) {
                val dot = View(context).apply {
                    val lp = LinearLayout.LayoutParams(dotSize, dotSize)
                    lp.setMargins(halfSpacing, 0, halfSpacing, 0)
                    layoutParams = lp
                    setBackgroundColor(if (i == currentPage) Color.WHITE else Color.parseColor("#33FFFFFF"))
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        outlineProvider = object : android.view.ViewOutlineProvider() {
                            override fun getOutline(view: View, outline: android.graphics.Outline) {
                                outline.setRoundRect(0, 0, view.width, view.height, dotSize / 2f)
                            }
                        }
                        clipToOutline = true
                    }
                }
                it.addView(dot)
            }

            val params = it.layoutParams as? FrameLayout.LayoutParams
            params?.let { p ->
                p.height = dotSize
                p.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                p.bottomMargin = 1.dpToPx()
                it.layoutParams = p
            }
        }
    }

    private fun resetWorkbench() {
        currentPage = 0
        isSearchMode = false
        appSlots.clear()
        appSlots.addAll(workbenchAppSlots)
        refreshAppSlots()
        updatePageIndicator()
    }

    private var animateSlotsOnNextRefresh = false

    private fun animateSlotsIn(container: ViewGroup) {
        val density = context.resources.displayMetrics.density
        container.post {
            for (i in 0 until container.childCount) {
                val child = container.getChildAt(i)
                child.alpha = 0f
                child.translationY = 24f * density
                child.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setStartDelay((i * 30).toLong())
                    .setDuration(220L)
                    .start()
            }
        }
    }

    fun refreshAppSlots() {
        appContainer.removeAllViews()

        // v7.50: 横屏工作台条只占右半屏，槽位宽度按实际条宽计算
        val screenWidth = workbenchParams?.width ?: context.resources.displayMetrics.widthPixels
        val slotWidth = screenWidth / MAX_SLOTS

        val wrapper = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setPadding(0, 0, 0, 0)
        }

        val currentApps = getCurrentPageApps()

        // v7.48: 工作台键帽四向间距（上/下/左/右独立）；未改过时左右沿用旧 iconSpacing，外观不变
        val gapLeftPx = style.workbenchKeycapGapLeftDp.coerceIn(0, 30).dpToPx()
        val gapRightPx = style.workbenchKeycapGapRightDp.coerceIn(0, 30).dpToPx()
        val gapTopPx = style.workbenchKeycapGapTopDp.coerceIn(0, 30).dpToPx()
        val gapBottomPx = style.workbenchKeycapGapBottomDp.coerceIn(0, 30).dpToPx()
        val itemWidth = (slotWidth - gapLeftPx - gapRightPx).coerceAtLeast(1)

        val slot1View = createSlot1View(itemWidth)
        (slot1View.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.setMargins(gapLeftPx, gapTopPx, gapRightPx, gapBottomPx)
            slot1View.layoutParams = lp
        }
        wrapper.addView(slot1View)

        val maxItems = MAX_SLOTS - 1
        for (i in 0 until maxItems) {
            if (i < currentApps.size) {
                val (pkg, name) = currentApps[i]
                val isForeground = (pkg == foregroundPackage)
                wrapper.addView(createAppItem(pkg, name, isForeground, itemWidth))
            } else {
                wrapper.addView(createEmptySlot(itemWidth))
            }
            val last = wrapper.getChildAt(wrapper.childCount - 1)
            (last.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.setMargins(gapLeftPx, gapTopPx, gapRightPx, gapBottomPx)
                last.layoutParams = lp
            }
        }

        appContainer.addView(wrapper)
        updatePageIndicator()

        if (animateSlotsOnNextRefresh) {
            animateSlotsOnNextRefresh = false
            animateSlotsIn(wrapper)
        }
    }

    // ========== 添加 createAppItem 方法 ==========
    // ========== 创建应用图标 ==========
private fun keycapBg(tint: Int? = null): android.graphics.drawable.Drawable {
    val cacheKey = tint ?: 0
    val state = keycapStates.getOrPut(cacheKey) { buildKeycapBg(tint).constantState }
    return state?.newDrawable()?.mutate() ?: buildKeycapBg(tint)
}

private fun buildKeycapBg(tint: Int?): android.graphics.drawable.Drawable =
    ru.queuejw.lumetro.components.ui.keycap.KeycapHelper.create(
        context = context,
        cornerDp = style.workbenchKeycapCornerDp.toFloat(),
        depthDp = style.workbenchKeycapDepthDp.toFloat(),
        tint = tint,
        baseColor = WorkbenchStyle.colorOf(style.workbenchKeyPressedTopColor),
        topColor = WorkbenchStyle.colorOf(style.workbenchKeyTopColor),
        bottomColor = WorkbenchStyle.colorOf(style.workbenchKeyBottomColor),
        pressedTopColor = WorkbenchStyle.colorOf(style.workbenchKeyPressedTopColor),
        pressedBottomColor = WorkbenchStyle.colorOf(style.workbenchKeyPressedBottomColor),
        frameVisible = style.workbenchKeycapFrameEnabled,
        frameImage = StyleImageStore.load(context, StyleImageStore.KEYCAP_FRAME),
        frameAlpha = style.workbenchKeycapFrameAlpha * 255 / 100,
        image = StyleImageStore.load(context, StyleImageStore.KEYCAP),
        style = style.workbenchKeycapStyle
    )

private fun createAppItem(packageName: String, appName: String, isForeground: Boolean, slotWidth: Int): View {
    // ========== 空白占位符处理 ==========
    if (packageName.isEmpty()) {
        return createEmptySlot(slotWidth)
    }

    val isFrozen = manager.isAppFrozen(packageName)

    val item = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(0, 0, 0, 0)
        layoutParams = LinearLayout.LayoutParams(
            slotWidth,
            LinearLayout.LayoutParams.MATCH_PARENT
        )

        when {
            currentMode == Mode.ADD && !blacklist.contains(packageName) -> background = keycapBg(0x22FFFFFF)
            currentMode == Mode.REMOVE && blacklist.contains(packageName) -> background = keycapBg(0x33FF4444)
            isForeground -> background = keycapBg()
            else -> background = keycapBg()
        }

        setOnClickListener {
            when (currentMode) {
                Mode.NORMAL -> {
                    // v7.56: 已冻结图标第一次点击只是「解冻」，不是启动，因此不是「已启动」的隐藏契机——
                    // 保持 AI 窗与当前搜索结果不变，解冻后刷新图标（❄ 消失），第二次点击才启动并隐藏。
                    if (isFrozen && packageName.isNotEmpty()) {
                        unfreezeApp(packageName, appName)
                    } else {
                        // v6.99: 除「需要在悬浮窗内完成的操作」外，任何窗口外操作都收起 AI 浮层。
                        // 点击应用键帽 / 快捷 / 任务流 = 离开浮层去执行别的事，先隐藏浮层。
                        // 搜索键(createSlot1View)与上滑走 resetToLocalSearch 呼出，不在这里。
                        hideFloatForOutsideAction()
                        // v5.0: 字母匹配命中的快捷/任务虚拟项分流（不按包名启动应用）
                        if (packageName.startsWith("cxsc:")) {
                            val digit = packageName.substringAfter("cxsc:")
                            val binding = ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings
                                .getInstance(context).getBinding(digit)
                            if (binding.type == ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.AI_TASK) {
                                // 任务回放：交给 Activity 弹窗（纯本地、零 token）
                                try {
                                    context.startActivity(
                                        android.content.Intent(context, ru.queuejw.lumetro.web.WebConsoleActivity::class.java)
                                            .putExtra("cx_replay_task", binding.value)
                                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                    )
                                } catch (e: Exception) {}
                            } else {
                                ru.queuejw.lumetro.components.core.sidebar.AppListPanel.Companion
                                    .executeBindingForShortcut(context, binding)
                            }
                            resetWorkbench()
                        } else if (packageName.startsWith("cxtask:")) {
                            val taskId = packageName.substringAfter("cxtask:")
                            try {
                                context.startActivity(
                                    android.content.Intent(context, ru.queuejw.lumetro.web.WebConsoleActivity::class.java)
                                            .putExtra("cx_replay_task", taskId)
                                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                )
                            } catch (e: Exception) {}
                            resetWorkbench()
                        } else if (packageName.isNotEmpty()) {
                            switchToApp(packageName, appName)
                        }
                    }
                }
                Mode.ADD -> {
                    if (packageName.isNotEmpty() && !blacklist.contains(packageName)) {
                        blacklist.add(packageName)
                        saveBlacklist()
                        workbenchAppSlots.removeAll { it.first == packageName }
                        if (!isSearchMode) {
                            appSlots.clear()
                            appSlots.addAll(workbenchAppSlots)
                        }
                        saveSlots()
                        refreshAppSlots()
                        ru.queuejw.lumetro.utils.FloatToast.show(context, "已屏蔽 $appName", Toast.LENGTH_SHORT)
                    } else if (blacklist.contains(packageName)) {
                        ru.queuejw.lumetro.utils.FloatToast.show(context, "$appName 已在黑名单中", Toast.LENGTH_SHORT)
                    }
                }
                Mode.REMOVE -> {
                    if (packageName.isNotEmpty() && blacklist.contains(packageName)) {
                        blacklist.remove(packageName)
                        saveBlacklist()
                        refreshAppSlots()
                        ru.queuejw.lumetro.utils.FloatToast.show(context, "已移除 $appName", Toast.LENGTH_SHORT)
                    }
                }
            }
        }

        setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    if (packageName.isNotEmpty()) {
                        longPressPackage = packageName
                        longPressName = appName
                        longPressDownY = event.rawY
                        isLongPressTriggered = false

                        val runnable = Runnable {
                            if (longPressRunnable != null) {
                                isLongPressTriggered = true
                                try {
                                    val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                        vibrator.vibrate(VibrationEffect.createOneShot(30, 50))
                                    } else {
                                        vibrator.vibrate(30)
                                    }
                                } catch (e: Exception) {
                                    Log.e(TAG, "Vibrate failed", e)
                                }

                                val actionText = if (isFrozen) "上滑解冻" else "上滑冻结"
                                ru.queuejw.lumetro.utils.FloatToast.show(context, "$actionText $appName", Toast.LENGTH_SHORT)
                                view.background = keycapBg(0x44FFAA00)
                            }
                        }
                        longPressRunnable = runnable
                        handler.postDelayed(runnable, 500)
                    }
                    false
                }

                MotionEvent.ACTION_MOVE -> {
                    val dy = longPressDownY - event.rawY
                    if (Math.abs(dy) > 30 && !isLongPressTriggered) {
                        handler.removeCallbacksAndMessages(null)
                        longPressRunnable = null
                        isLongPressTriggered = false
                        longPressPackage = ""
                        longPressName = ""
                        view.background = keycapBg()
                        when {
                            currentMode == Mode.ADD && !blacklist.contains(packageName) -> view.background = keycapBg(0x22FFFFFF)
                            currentMode == Mode.REMOVE && blacklist.contains(packageName) -> view.background = keycapBg(0x33FF4444)
                            isForeground -> view.background = keycapBg(0x33FF8800)
                            else -> view.background = keycapBg()
                        }
                        return@setOnTouchListener false
                    }

                    if (isLongPressTriggered && longPressPackage.isNotEmpty()) {
                        if (dy > 60) {
                            handler.removeCallbacksAndMessages(null)
                            longPressRunnable = null

                            if (isFrozen) {
                                unfreezeApp(packageName, appName)
                            } else {
                                freezeApp(packageName, appName)
                            }

                            isLongPressTriggered = false
                            longPressPackage = ""
                            longPressName = ""
                            return@setOnTouchListener true
                        }
                    }
                    false
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacksAndMessages(null)
                    longPressRunnable = null

                    if (isLongPressTriggered) {
                        when {
                            isFrozen -> view.background = keycapBg(0x33AADDFF)
                            currentMode == Mode.ADD && !blacklist.contains(packageName) -> view.background = keycapBg(0x22FFFFFF)
                            currentMode == Mode.REMOVE && blacklist.contains(packageName) -> view.background = keycapBg(0x33FF4444)
                            isForeground -> view.background = keycapBg(0x33FF8800)
                            else -> view.background = keycapBg()
                        }
                    }

                    val wasLongPress = isLongPressTriggered
                    isLongPressTriggered = false
                    longPressPackage = ""
                    longPressName = ""
                    wasLongPress
                }

                else -> false
            }
        }
    }

    if (packageName.isNotEmpty()) {
        val iconSize = (style.workbenchIconSizeDp + if (isForeground) 4 else 0).dpToPx()

        // ========== 图标容器（用于添加角标） ==========
        val iconContainer = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(iconSize, iconSize)
        }

        val rawIcon: Drawable? =
            iconLoader?.getIconForPackage(context, packageName)
                ?.let { android.graphics.drawable.BitmapDrawable(context.resources, it) }
                ?: fallbackIcon(packageName)

        // 图标包已覆盖的图标：自身风格与形状已统一，直接显示原图，不做裁切窗口。
        // 系统默认图标：仍套统一裁切窗口，把大小/形状各异的图标收敛成同一造型。
        val coveredByPack = iconLoader?.isCoveredByIconPack(context, packageName) == true
        val iconView = if (coveredByPack) {
            ImageView(context).apply {
                setImageDrawable(rawIcon)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = FrameLayout.LayoutParams(iconSize, iconSize)
            }
        } else {
            View(context).apply {
                background = ru.queuejw.lumetro.components.ui.keycap.IconWindowDrawable(
                    rawIcon, WorkbenchStyle.colorOf(style.workbenchLineColor), isForeground,
                    style.workbenchIconCropStyle
                )
                layoutParams = FrameLayout.LayoutParams(iconSize, iconSize)
            }
        }
        iconContainer.addView(iconView)

        // ========== 冻结角标（右上角❄，圆角小胶囊） ==========
        if (isFrozen) {
            val badgeSize = 11.dpToPx()
            val badge = TextView(context).apply {
                text = "❄"
                textSize = 7f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = badgeSize / 2f
                    setColor(WorkbenchStyle.colorOf(style.badgeColor))
                }
                layoutParams = FrameLayout.LayoutParams(badgeSize, badgeSize).apply {
                    gravity = Gravity.TOP or Gravity.END
                    rightMargin = (-2).dpToPx()
                    topMargin = (-2).dpToPx()
                }
            }
            iconContainer.addView(badge)
        }

        item.addView(iconContainer)

        val nameView = TextView(context).apply {
            text = appName
            textSize = style.workbenchNameTextSizeSp.toFloat()
            setTextColor(if (isForeground) Color.WHITE else WorkbenchStyle.colorOf(style.workbenchNameColor))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setPadding(0, 2.dpToPx(), 0, 0)
            maxLines = 1
            if (isForeground) {
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
        }
        item.addView(nameView)
    }

    return item
}


    private fun createSlot1View(slotWidth: Int): View {
        val item = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                slotWidth,
                LinearLayout.LayoutParams.MATCH_PARENT
            )

            when (currentMode) {
                Mode.NORMAL -> background = keycapBg()
                Mode.ADD -> background = keycapBg(0x22FFFFFF)
                Mode.REMOVE -> background = keycapBg(0x33FF4444)
            }

            setOnClickListener {
                when (currentMode) {
                    Mode.NORMAL -> {
                        // v7.02: 搜索键与工作台上滑（phase1）功能一致——悬浮窗开关：
                        // 悬浮窗不存在时呼出并复位搜索页+聚焦弹键盘；已存在时隐藏悬浮窗。
                        toggleSearchFloat()
                    }
                    Mode.ADD -> {
                        hideFloatForOutsideAction()
                        currentMode = Mode.NORMAL
                        refreshAppSlots()
                        ru.queuejw.lumetro.utils.FloatToast.show(context, "退出添加模式", Toast.LENGTH_SHORT)
                    }
                    Mode.REMOVE -> {
                        hideFloatForOutsideAction()
                        currentMode = Mode.NORMAL
                        refreshAppSlots()
                        ru.queuejw.lumetro.utils.FloatToast.show(context, "退出移除模式", Toast.LENGTH_SHORT)
                    }
                }
            }

            setOnLongClickListener {
                when (currentMode) {
                    Mode.NORMAL -> {
                        hideFloatForOutsideAction()
                        currentMode = Mode.ADD
                        refreshAppSlots()
                        ru.queuejw.lumetro.utils.FloatToast.show(context, "添加模式（点击应用加入黑名单）", Toast.LENGTH_SHORT)
                        true
                    }
                    Mode.ADD -> {
                        hideFloatForOutsideAction()
                        currentMode = Mode.REMOVE
                        refreshAppSlots()
                        ru.queuejw.lumetro.utils.FloatToast.show(context, "移除模式（点击移除黑名单）", Toast.LENGTH_SHORT)
                        true
                    }
                    else -> false
                }
            }
        }

        when (currentMode) {
            Mode.NORMAL -> {
                // v6.87: 左侧键改回搜索键——放大镜图标 + "搜索"文字，点击呼出主界面本地搜索页。
                // 图标沿用 searchIconDrawable()，不再套裁切窗口，按图标大小等比显示。
                val size = style.workbenchIconSizeDp.dpToPx()
                item.addView(ImageView(context).apply {
                    setImageDrawable(searchIconDrawable())
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    layoutParams = LinearLayout.LayoutParams(size, size)
                })

                val nameView = TextView(context).apply {
                    text = "搜索"
                    textSize = style.workbenchNameTextSizeSp.toFloat()
                    setTextColor(WorkbenchStyle.colorOf(style.workbenchNameColor))
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    setPadding(0, 2.dpToPx(), 0, 0)
                    maxLines = 1
                }
                item.addView(nameView)
            }
            Mode.ADD -> {
                val iconView = TextView(context).apply {
                    text = "+"
                    textSize = 24f
                    setTextColor(Color.parseColor("#88FFFFFF"))
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                }
                item.addView(iconView)

                val nameView = TextView(context).apply {
                    text = "添加"
                    textSize = 7f
                    setTextColor(Color.parseColor("#88FFFFFF"))
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    setPadding(0, 2.dpToPx(), 0, 0)
                    maxLines = 1
                }
                item.addView(nameView)
            }
            Mode.REMOVE -> {
                val iconView = TextView(context).apply {
                    text = "✕"
                    textSize = 24f
                    setTextColor(Color.parseColor("#88FF4444"))
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                }
                item.addView(iconView)

                val nameView = TextView(context).apply {
                    text = "退出"
                    textSize = 7f
                    setTextColor(Color.parseColor("#88FF4444"))
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    setPadding(0, 2.dpToPx(), 0, 0)
                    maxLines = 1
                }
                item.addView(nameView)
            }
        }

        return item
    }

    /** 取搜索槽位图标的 Drawable，原始直显（不套裁切窗口） */
    private fun searchIconDrawable(): Drawable? = try {
        val resId = context.resources.getIdentifier("windows11_logo", "mipmap", context.packageName)
        if (resId != 0) context.resources.getDrawable(resId, context.theme)
        else context.getDrawable(android.R.drawable.ic_menu_recent_history)
    } catch (e: Exception) {
        Log.e(TAG, "searchIconDrawable failed", e)
        context.getDrawable(android.R.drawable.ic_menu_recent_history)
    }

    /** v6.7.2: 主页键图标——系统 home 图标（@hide，按名字动态取，避免编译期 R 引用），
     *  染色跟随工作台文字色；取不到时回退到当前应用的启动器图标。 */
    private fun homeIconDrawable(): Drawable? = try {
        val resId = context.resources.getIdentifier("ic_menu_home", "drawable", "android")
        val d = if (resId != 0) context.getDrawable(resId)
                else context.packageManager.getApplicationIcon(context.packageName)
        try { d?.setTint(WorkbenchStyle.colorOf(style.workbenchNameColor)) } catch (_: Throwable) {}
        d
    } catch (e: Exception) {
        Log.e(TAG, "homeIconDrawable failed", e)
        try { context.packageManager.getApplicationIcon(context.packageName) } catch (_: Throwable) { null }
    }

    private val keyBindings = KeyboardKeyBindings.getInstance(context)

    private var bindingDialogView: View? = null
    private var bindingDialogParams: WindowManager.LayoutParams? = null

    fun showDigitBindingDialog(digit: String) {
        showKeyBindingDialog(digit)
    }

    private fun showKeyBindingDialog(digit: String) {
        try {
            dismissKeyBindingDialog()

            val density = context.resources.displayMetrics.density

            val rootLayout = FrameLayout(context).apply {
                setBackgroundColor(Color.parseColor("#CC000000"))
                setOnClickListener {
                    dismissKeyBindingDialog()
                }
            }

            val contentLayout = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#FF1A1A1A"))
                setPadding(16.dpToPx(), 16.dpToPx(), 16.dpToPx(), 16.dpToPx())
            }

            val titleView = TextView(context).apply {
                text = "设置 $digit 键"
                textSize = 16f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 16.dpToPx())
            }
            contentLayout.addView(titleView)

            val selectAppBtn = TextView(context).apply {
                text = "📱 绑定应用"
                textSize = 15f
                setTextColor(Color.WHITE)
                setPadding(16.dpToPx(), 14.dpToPx(), 16.dpToPx(), 14.dpToPx())
                setBackgroundColor(Color.parseColor("#FF2A2A2A"))
                setOnClickListener {
                    dismissKeyBindingDialog()
                    showAppPickerDialog(digit)
                }
            }
            contentLayout.addView(selectAppBtn)

            val selectShortcutBtn = TextView(context).apply {
                text = "⚡ 绑定快捷方式"
                textSize = 15f
                setTextColor(Color.WHITE)
                setPadding(16.dpToPx(), 14.dpToPx(), 16.dpToPx(), 14.dpToPx())
                setBackgroundColor(Color.parseColor("#FF2A2A2A"))
                setOnClickListener {
                    dismissKeyBindingDialog()
                    showShortcutPickerDialog(digit)
                }
            }
            val shortcutLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = 8.dpToPx()
            }
            selectShortcutBtn.layoutParams = shortcutLp
            contentLayout.addView(selectShortcutBtn)

            // v7.15: 严格按 GitHub 历史中老版九键键盘的特殊键/长按动作
            val B = KeyboardKeyBindings.BuiltinAction
            val builtinActions = listOf(
                B.SCREEN_CONTENT to "屏幕取字",
                B.CLIPBOARD_CONTENT to "剪贴板取字",
                B.PIN_POOL to "📌 Pin 池",
                B.FROZEN_LIST to "❄ 已冻结列表（「已冻结」键短按）",
                B.UNFROZEN_LIST to "✓ 未冻结列表（「未冻结」键短按）",
                B.ALL_LIST to "📋 全部列表（「全部」键短按）",
                B.ONE_KEY_FREEZE to "⚡ 一键冻结（「已冻结」键长按）",
                B.POWER_SAVE to "🌙 省电图层（「控制/省电」键长按）",
                B.LOCK_MODE to "🔒 隐藏并锁定（「隐藏/锁定」键长按）"
            )
            val builtinBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            for ((action, actionLabel) in builtinActions) {
                val builtinBtn = TextView(context).apply {
                    text = actionLabel
                    textSize = 15f
                    setTextColor(Color.WHITE)
                    setPadding(16.dpToPx(), 14.dpToPx(), 16.dpToPx(), 14.dpToPx())
                    setBackgroundColor(Color.parseColor("#FF2A2A2A"))
                    setOnClickListener {
                        keyBindings.setBinding(digit, KeyboardKeyBindings.Binding(
                            type = KeyboardKeyBindings.BindingType.BUILTIN,
                            value = action,
                            label = actionLabel
                        ))
                        ru.queuejw.lumetro.utils.FloatToast.show(context, "$digit 键已绑定：$actionLabel", Toast.LENGTH_SHORT)
                        dismissKeyBindingDialog()
                        refreshAppList()
                    }
                }
                val builtinLp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = 8.dpToPx()
                }
                builtinBtn.layoutParams = builtinLp
                builtinBox.addView(builtinBtn)
            }
            contentLayout.addView(android.widget.ScrollView(context).apply { addView(builtinBox) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

            val currentBinding = keyBindings.getBinding(digit)
            if (currentBinding.type != KeyboardKeyBindings.BindingType.NONE) {
                val clearBtn = TextView(context).apply {
                    text = "❌ 清除绑定（${currentBinding.label}）"
                    textSize = 15f
                    setTextColor(Color.parseColor("#FFFF6666"))
                    setPadding(16.dpToPx(), 14.dpToPx(), 16.dpToPx(), 14.dpToPx())
                    setBackgroundColor(Color.parseColor("#FF2A2A2A"))
                    setOnClickListener {
                        keyBindings.clearBinding(digit)
                        ru.queuejw.lumetro.utils.FloatToast.show(context, "$digit 键绑定已清除", Toast.LENGTH_SHORT)
                        dismissKeyBindingDialog()
                        refreshAppList()
                    }
                }
                val clearLp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = 8.dpToPx()
                }
                clearBtn.layoutParams = clearLp
                contentLayout.addView(clearBtn)
            }

            val cancelBtn = TextView(context).apply {
                text = "取消"
                textSize = 15f
                setTextColor(Color.GRAY)
                gravity = Gravity.CENTER
                setPadding(16.dpToPx(), 14.dpToPx(), 16.dpToPx(), 14.dpToPx())
                setOnClickListener {
                    dismissKeyBindingDialog()
                }
            }
            val cancelLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = 16.dpToPx()
            }
            cancelBtn.layoutParams = cancelLp
            contentLayout.addView(cancelBtn)

            val contentParams = FrameLayout.LayoutParams(
                (280 * density).toInt(),
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER
            }
            contentLayout.layoutParams = contentParams

            rootLayout.addView(contentLayout)

            val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
            }

            bindingDialogParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                windowType,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                        WindowManager.LayoutParams.FLAG_FULLSCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
            }

            windowManager.addView(rootLayout, bindingDialogParams)
            bindingDialogView = rootLayout
        } catch (e: Exception) {
            Log.e(TAG, "showKeyBindingDialog failed", e)
        }
    }

    private fun dismissKeyBindingDialog() {
        bindingDialogView?.let {
            try { windowManager.removeView(it) } catch (e: Exception) {}
        }
        bindingDialogView = null
        bindingDialogParams = null
    }

    private var appPickerView: View? = null
    private var appPickerParams: WindowManager.LayoutParams? = null

    private fun showAppPickerDialog(digit: String) {
        try {
            dismissAppPicker()

            val pm = context.packageManager
            val apps = pm.getInstalledApplications(0)
                .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
                .sortedBy { pm.getApplicationLabel(it).toString() }

            val density = context.resources.displayMetrics.density

            val rootLayout = FrameLayout(context).apply {
                setBackgroundColor(Color.parseColor("#CC000000"))
            }

            val contentLayout = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#FF1A1A1A"))
                setPadding(16.dpToPx(), 16.dpToPx(), 16.dpToPx(), 16.dpToPx())
            }

            val titleView = TextView(context).apply {
                text = "选择应用绑定到 $digit 键"
                textSize = 16f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 16.dpToPx())
            }
            contentLayout.addView(titleView)

            val scrollView = ScrollView(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            }

            val listContainer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }

            for (app in apps) {
                val label = pm.getApplicationLabel(app).toString()
                val itemView = TextView(context).apply {
                    text = label
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    setPadding(16.dpToPx(), 12.dpToPx(), 16.dpToPx(), 12.dpToPx())
                    setOnClickListener {
                        keyBindings.setBinding(digit, KeyboardKeyBindings.Binding(
                            type = KeyboardKeyBindings.BindingType.APP,
                            value = app.packageName,
                            label = label
                        ))
                        ru.queuejw.lumetro.utils.FloatToast.show(context, "$digit 键已绑定到 $label", Toast.LENGTH_SHORT)
                        dismissAppPicker()
                        refreshAppList()
                    }
                }
                listContainer.addView(itemView)
            }

            scrollView.addView(listContainer)
            contentLayout.addView(scrollView)

            val cancelBtn = TextView(context).apply {
                text = "取消"
                textSize = 15f
                setTextColor(Color.GRAY)
                gravity = Gravity.CENTER
                setPadding(16.dpToPx(), 12.dpToPx(), 16.dpToPx(), 12.dpToPx())
                setOnClickListener {
                    dismissAppPicker()
                }
            }
            contentLayout.addView(cancelBtn)

            val contentParams = FrameLayout.LayoutParams(
                (300 * density).toInt(),
                (500 * density).toInt()
            ).apply {
                gravity = Gravity.CENTER
            }
            contentLayout.layoutParams = contentParams

            rootLayout.addView(contentLayout)

            val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
            }

            appPickerParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                windowType,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                        WindowManager.LayoutParams.FLAG_FULLSCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
            }

            windowManager.addView(rootLayout, appPickerParams)
            appPickerView = rootLayout
        } catch (e: Exception) {
            Log.e(TAG, "showAppPickerDialog failed", e)
        }
    }

    private fun dismissAppPicker() {
        appPickerView?.let {
            try { windowManager.removeView(it) } catch (e: Exception) {}
        }
        appPickerView = null
        appPickerParams = null
    }

    private var shortcutPickerView: View? = null
    private var shortcutPickerParams: WindowManager.LayoutParams? = null

    private fun showShortcutPickerDialog(digit: String) {
        try {
            dismissShortcutPicker()

            val density = context.resources.displayMetrics.density

            val rootLayout = FrameLayout(context).apply {
                setBackgroundColor(Color.parseColor("#CC000000"))
            }

            val contentLayout = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#FF1A1A1A"))
                setPadding(16.dpToPx(), 16.dpToPx(), 16.dpToPx(), 16.dpToPx())
            }

            val titleView = TextView(context).apply {
                text = "选择快捷方式绑定到 $digit 键"
                textSize = 16f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 16.dpToPx())
            }
            contentLayout.addView(titleView)

            val shortcuts = listOf(
                Triple("🌐 打开浏览器", "android.intent.action.VIEW|https://www.google.com", "打开浏览器"),
                Triple("📷 打开相机", "android.media.action.IMAGE_CAPTURE", "打开相机"),
                Triple("📞 打开拨号", "android.intent.action.DIAL", "打开拨号"),
                Triple("💬 打开短信", "android.intent.action.MAIN|android.intent.category.APP_MESSAGING", "打开短信"),
                Triple("⚙️ 打开设置", "android.settings.SETTINGS", "打开设置"),
                Triple("📶 打开WiFi设置", "android.settings.WIFI_SETTINGS", "WiFi设置"),
                Triple("🔵 打开蓝牙设置", "android.settings.BLUETOOTH_SETTINGS", "蓝牙设置"),
                Triple("🔋 打开电池设置", "android.settings.BATTERY_SAVER_SETTINGS", "电池设置"),
                Triple("📱 打开应用设置", "android.settings.APPLICATION_SETTINGS", "应用设置"),
                Triple("🎵 打开音乐", "android.intent.action.MUSIC_PLAYER", "打开音乐")
            )

            val scrollView = ScrollView(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            }

            val listContainer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }

            for ((displayName, intentUri, label) in shortcuts) {
                val itemView = TextView(context).apply {
                    text = displayName
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    setPadding(16.dpToPx(), 12.dpToPx(), 16.dpToPx(), 12.dpToPx())
                    setOnClickListener {
                        keyBindings.setBinding(digit, KeyboardKeyBindings.Binding(
                            type = KeyboardKeyBindings.BindingType.SHORTCUT,
                            value = intentUri,
                            label = label
                        ))
                        ru.queuejw.lumetro.utils.FloatToast.show(context, "$digit 键已绑定到 $label", Toast.LENGTH_SHORT)
                        dismissShortcutPicker()
                        refreshAppList()
                    }
                }
                listContainer.addView(itemView)
            }

            scrollView.addView(listContainer)
            contentLayout.addView(scrollView)

            val cancelBtn = TextView(context).apply {
                text = "取消"
                textSize = 15f
                setTextColor(Color.GRAY)
                gravity = Gravity.CENTER
                setPadding(16.dpToPx(), 12.dpToPx(), 16.dpToPx(), 12.dpToPx())
                setOnClickListener {
                    dismissShortcutPicker()
                }
            }
            contentLayout.addView(cancelBtn)

            val contentParams = FrameLayout.LayoutParams(
                (300 * density).toInt(),
                (500 * density).toInt()
            ).apply {
                gravity = Gravity.CENTER
            }
            contentLayout.layoutParams = contentParams

            rootLayout.addView(contentLayout)

            val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
            }

            shortcutPickerParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                windowType,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                        WindowManager.LayoutParams.FLAG_FULLSCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
            }

            windowManager.addView(rootLayout, shortcutPickerParams)
            shortcutPickerView = rootLayout
        } catch (e: Exception) {
            Log.e(TAG, "showShortcutPickerDialog failed", e)
        }
    }

    private fun dismissShortcutPicker() {
        shortcutPickerView?.let {
            try { windowManager.removeView(it) } catch (e: Exception) {}
        }
        shortcutPickerView = null
        shortcutPickerParams = null
    }

    private fun refreshAppList() {
        preCreatedAppListPanel?.refresh(cachedApps.toList())
    }

    private fun createEmptySlot(slotWidth: Int): View {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                slotWidth,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.TRANSPARENT)
            isClickable = false
            isFocusable = false
        }
    }

    private fun freezeApp(pkg: String, name: String) {
        manager.freezeApp(pkg) { success ->
            if (success) {
                refreshAppSlots()
            }
        }
    }

    private fun unfreezeApp(pkg: String, name: String) {
        manager.unfreezeApp(pkg) { success ->
            if (success) {
                refreshAppSlots()
                // v7.56: 明确「第一次点击只解冻、不启动」，避免用户以为启动失败
                ru.queuejw.lumetro.utils.FloatToast.show(context, "已解冻 $name，再次点击启动", Toast.LENGTH_SHORT)
            }
        }
    }

    private fun fallbackIcon(packageName: String): Drawable? {
        return try {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
            pm.getApplicationIcon(appInfo)
        } catch (e: Exception) {
            context.getDrawable(android.R.drawable.sym_def_app_icon)
        }
    }

    private fun switchToApp(packageName: String, appName: String) {
    // 记录点击历史
    preCreatedAppListPanel?.recordAppClick(packageName)

    // 图标显示与实际冻结状态不一致时，先解冻再启动，避免点击无反应
    if (isAppActuallyFrozen(packageName)) {
        ru.queuejw.lumetro.utils.FloatToast.show(context, "$appName 已冻结，正在解冻…", Toast.LENGTH_SHORT)
        manager.unfreezeApp(packageName) { ok ->
            if (ok) {
                refreshAppSlots()
                // 解冻后系统状态更新有延迟，稍等再拉启
                handler.postDelayed({ launchAppByIntent(packageName, appName) }, 300)
            } else {
                ru.queuejw.lumetro.utils.FloatToast.show(context, "解冻失败，无法启动 $appName", Toast.LENGTH_SHORT)
            }
        }
        return
    }

    // 先收起工作台，避免等待后台恢复任务期间界面无响应
    hideAppsList()

    val shizuku = ShizukuHelper.getInstance()
    coroutineScope.launch(Dispatchers.IO) {
        // Shizuku 可能重连过，状态缓存不可靠，每次点击先刷新，否则会误走冷启动
        val restored = try {
            shizuku.checkStatus()
            shizuku.isReady() && shizuku.moveTaskToFront(packageName)
        } catch (e: Exception) {
            Log.e(TAG, "restoreRunningTask failed", e)
            false
        }

        withContext(Dispatchers.Main) {
            if (restored) {
                ru.queuejw.lumetro.utils.FloatToast.show(context, appName, Toast.LENGTH_SHORT)
            } else {
                launchAppByIntent(packageName, appName)
            }
            resetWorkbench()

            workbenchAppSlots.removeAll { it.first == "" }
            workbenchAppSlots.removeAll { it.first == packageName }
            workbenchAppSlots.add(0, packageName to appName)
            while (workbenchAppSlots.size > MAX_APPS) {
                workbenchAppSlots.removeAt(workbenchAppSlots.size - 1)
            }

            while (workbenchAppSlots.size < 6) {
                workbenchAppSlots.add("" to "")
            }

            isSearchMode = false
            appSlots.clear()
            appSlots.addAll(workbenchAppSlots)
            currentPage = 0
            saveSlots()
            refreshAppSlots()
        }
    }
}

    /**
     * 无法恢复已有任务栈时的回退启动。
     * getLaunchIntentForPackage 自带 RESET_TASK_IF_NEEDED，会重置已有任务导致应用重启，
     * 这里覆盖为仅 NEW_TASK。
     */
    private fun isAppActuallyFrozen(packageName: String): Boolean {
        return try {
            val info = context.packageManager.getApplicationInfo(packageName, 0)
            !info.enabled || (info.flags and android.content.pm.ApplicationInfo.FLAG_SUSPENDED) != 0
        } catch (e: Exception) {
            false
        }
    }

    private fun launchAppByIntent(packageName: String, appName: String) {
        try {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
            if (launchIntent != null) {
                launchIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launchIntent)
                ru.queuejw.lumetro.utils.FloatToast.show(context, appName, Toast.LENGTH_SHORT)
            } else {
                ru.queuejw.lumetro.utils.FloatToast.show(context, "无法启动 $appName", Toast.LENGTH_SHORT)
            }
        } catch (e: Exception) {
            Log.e(TAG, "switchToApp failed", e)
            ru.queuejw.lumetro.utils.FloatToast.show(context, "启动失败", Toast.LENGTH_SHORT)
        }
    }

    private fun getNavBarHeight(): Int {
        var result = 0
        val resourceId = context.resources.getIdentifier("navigation_bar_height", "dimen", "android")
        if (resourceId > 0) {
            result = context.resources.getDimensionPixelSize(resourceId)
        }
        if (result == 0) {
            val statusBarHeight = getStatusBarHeight()
            result = (statusBarHeight * 1.5f).toInt()
        }
        if (result == 0) {
            result = (120 * context.resources.displayMetrics.density).toInt()
        }
        return result
    }

    private fun getStatusBarHeight(): Int {
        var result = 0
        val resourceId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        if (resourceId > 0) {
            result = context.resources.getDimensionPixelSize(resourceId)
        }
        if (result == 0) {
            result = (80 * context.resources.displayMetrics.density).toInt()
        }
        return result
    }

    private fun activateFreeformMode() {
        if (U.canDrawOverlays(context) && U.hasFreeformSupport(context)) {
            if (!FreeformHackHelper.getInstance().isFreeformHackActive()) {
                FreeformHackHelper.getInstance().reset()
                U.stopFreeformHack(context)
                U.startFreeformHack(context, true)
            }
        }
    }

    /**
     * v6.99: 窗口外操作统一收起 AI 悬浮窗。
     * 语义：除「必须在悬浮窗内完成的操作」（在浮层面板里输入/切换/点击）外，
     * 其它一切操作——点工作台键帽、启动应用、运行快捷/任务流、按 Home 等——
     * 都先隐藏浮层，露出下方正在使用的内容。只收浮层，不动任何 task / 前台应用。
     */
    private fun hideFloatForOutsideAction() {
        try {
            ru.queuejw.lumetro.web.WebConsoleActivity.collapseFloat()
        } catch (e: Exception) { /* 浮层未创建时静默跳过 */ }
    }

    private fun performHome() {
        // v7.02: HOME 属于悬浮窗外动作，先收浮层再回只有壁纸和手势区的空白主页。
        hideFloatForOutsideAction()
        try {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        } catch (e: Exception) {
            Log.e(TAG, "performHome via service failed", e)
            try {
                val homeIntent = Intent(Intent.ACTION_MAIN)
                homeIntent.addCategory(Intent.CATEGORY_HOME)
                homeIntent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                context.startActivity(homeIntent)
            } catch (e2: Exception) {
                Log.e(TAG, "performHome via intent failed", e2)
            }
        }
        resetWorkbench()
    }

    /**
     * v7.02: 搜索键 / 工作台上滑（phase1）的统一开关。
     * - 悬浮窗不存在：呼出 AI 悬浮窗 + 复位到槽0搜索页 + 聚焦光标弹键盘；
     * - 悬浮窗已存在：直接隐藏悬浮窗（只 removeView，不动 task / 前台应用）。
     */
    private fun toggleSearchFloat() {
        val shown = try {
            ru.queuejw.lumetro.web.WebConsoleActivity.isFloatShown()
        } catch (e: Exception) { false }
        if (shown) {
            hideFloatForOutsideAction()
            resetWorkbench()
            Log.d(TAG, "toggleSearchFloat -> collapse float")
        } else {
            Log.d(TAG, "toggleSearchFloat -> summon float + reset search")
            resetToLocalSearch()
        }
    }

    /**
     * 呼出 WebConsole 悬浮窗并复位到「本机搜索」页（槽0）。
     * v7.02: 这是搜索键与工作台上滑（phase1）在浮层不存在时的统一动作——
     * 只呼出浮层，绝不回主页；冷启动时走 EXTRA_GOTO_SLOT 同样复位+聚焦弹键盘。
     */
    private fun resetToLocalSearch() {
        // v6.97: 优先就地重挂浮层（不启动 Activity、不 moveTaskToBack）——前台应用保持不动，
        // 浮层盖其上，符合"悬浮窗覆盖任意应用"。仅当 Activity 实例尚未创建（冷启动）才 startActivity。
        val summoned = try {
            ru.queuejw.lumetro.web.WebConsoleActivity.summonFloat(0)
        } catch (e: Exception) { Log.w(TAG, "summonFloat unavailable, fallback cold start", e); false }
        if (!summoned) {
            try {
                val intent = Intent(context, ru.queuejw.lumetro.web.WebConsoleActivity::class.java)
                    .putExtra(ru.queuejw.lumetro.web.WebConsoleActivity.EXTRA_GOTO_SLOT, 0)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                context.startActivity(intent)
            } catch (e: Exception) {
                Log.e(TAG, "resetToLocalSearch cold start failed, stay put", e)
            }
        }
        resetWorkbench()
    }

    /**
     * v6.64: 前台是否为本启动器。改用 Activity 生命周期判定（Lumetro.isAppForeground），
     * 替代 v6.63 的无障碍窗口事件包名判断——后者从微信按 HOME 回主页后 lastPackage
     * 不一定更新为本包，导致第二次点主页键仍走 performHome、无法复位本地搜索。
     * 生命周期是系统对「App 是否可见」的权威回调，覆盖该场景。
     */
    private fun isLauncherForeground(): Boolean {
        val byLifecycle = try {
            ru.queuejw.lumetro.components.core.Lumetro.isAppForeground()
        } catch (e: Exception) { false }
        // 诊断：同时记录旧信号，便于实机对照两者差异。
        val lastPkg = try {
            ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService
                .getInstance()?.currentForegroundPackage() ?: ""
        } catch (e: Exception) { "" }
        ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
            "HomeKey", "fg byLifecycle=$byLifecycle lastPkg=$lastPkg pkg=${context.packageName}")
        return byLifecycle
    }

    private fun performRecent() {
        // v7.02: 最近任务属于悬浮窗外动作，先收起悬浮窗。
        hideFloatForOutsideAction()
        try {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
        } catch (e: Exception) {
            Log.e(TAG, "performRecent via service failed", e)
            try {
                val intent = Intent(Intent.ACTION_MAIN)
                intent.addCategory(Intent.CATEGORY_LAUNCHER)
                intent.setPackage("com.android.systemui")
                context.startActivity(intent)
            } catch (e2: Exception) {
                Log.e(TAG, "performRecent via intent failed", e2)
                ru.queuejw.lumetro.utils.FloatToast.show(context, "无法打开最近任务", Toast.LENGTH_SHORT)
            }
        }
        resetWorkbench()
    }

    fun cleanup() {
    perfLog("cleanup")
    try {
        context.unregisterReceiver(screenStateReceiver)
        context.unregisterReceiver(configChangeReceiver)
    } catch (e: Exception) {
        Log.e(TAG, "unregisterReceiver failed", e)
    }
    try {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        tm?.listen(phoneStateListener, android.telephony.PhoneStateListener.LISTEN_NONE)
    } catch (e: Exception) {
        Log.e(TAG, "unregister phoneStateListener failed", e)
    }
    preCreateJob?.cancel()
    preCreateJob = null
    hide()
    landscapeOverlay?.cleanup()
    if (isAppsPanelShowing) {
        preCreatedAppListPanel?.clearSearch()
        hideAppsList()
    }
    dismissKeyBindingDialog()
    dismissAppPicker()
    dismissShortcutPicker()
    hideLockOverlay()
    hideDimOverlay()                       // ← 新增
    handler.removeCallbacksAndMessages(null)
}
}