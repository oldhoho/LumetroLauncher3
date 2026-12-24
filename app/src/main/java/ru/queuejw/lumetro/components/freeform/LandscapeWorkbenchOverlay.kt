package ru.queuejw.lumetro.components.freeform

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.*
import ru.queuejw.lumetro.components.core.icons.IconLoader
import ru.queuejw.lumetro.components.core.sidebar.AppListPanel
import ru.queuejw.lumetro.model.App

class LandscapeWorkbenchOverlay(
    private val service: AccessibilityService,
    private val manager: WorkbenchManager
) {
    
    companion object {
        private const val TAG = "LandscapeWorkbench"
        // 底部上滑手势条：触摸区尽量小但可稳定命中，视觉细条更窄。
        private const val STRIP_TOUCH_W_DP = 96      // 触摸区宽度
        private const val STRIP_TOUCH_H_DP = 18      // 触摸区高度（贴底）
        private const val STRIP_VISUAL_W_DP = 56     // 可见细条宽度
        private const val STRIP_VISUAL_H_DP = 3      // 可见细条高度
        private const val SWIPE_UP_THRESHOLD_DP = 36 // 上滑触发阈值
    }
    
    private val context: Context = service.applicationContext
    private val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val coroutineScope = manager.getCoroutineScope()
    private val iconLoader: IconLoader? = manager.getIconLoader()
    private val iconCache: MutableMap<String, Bitmap> = manager.getIconCache()
    private val style = WorkbenchStyle(context)
    private val handler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    
    private var isShowing = false
    private var isAppListShowing = false
    private var isLockOverlayShowing = false
    
    private var buttonViewRef: View? = null
    private var buttonParams: WindowManager.LayoutParams? = null

    // 上滑手势状态
    private var stripDownX = 0f
    private var stripDownY = 0f
    private var stripDragging = false
    
    private var appListViewRef: View? = null
    private var appListParams: WindowManager.LayoutParams? = null
    private var backgroundViewRef: View? = null
    private var backgroundParamsRef: WindowManager.LayoutParams? = null
    private var lockOverlayView: View? = null
    private var lockOverlayParams: WindowManager.LayoutParams? = null
    
    private var appListPanel: AppListPanel? = null
    private var appListContainerRef: LinearLayout? = null
    
    private var lockTouchStartX = 0f
    
    private val configChangeReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_CONFIGURATION_CHANGED) {
            // 横屏的旋转处理交给竖屏 WorkbenchOverlay 统一管理
            // 这里不做处理，避免冲突
        }
    }
}
    
    init {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_CONFIGURATION_CHANGED)
        }
        try {
            context.registerReceiver(configChangeReceiver, filter)
        } catch (e: Exception) {
            Log.e(TAG, "register configChangeReceiver failed", e)
        }
    }
    
    private fun getWindowType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
        }
    }
    
    private fun isLandscape(): Boolean {
        val dm = context.resources.displayMetrics
        return dm.widthPixels > dm.heightPixels
    }
    
    fun show() {
        if (isShowing) return

        val dm = context.resources.displayMetrics
        val touchW = (STRIP_TOUCH_W_DP * dm.density).toInt()
        val touchH = (STRIP_TOUCH_H_DP * dm.density).toInt()

        val strip = createSwipeStrip(touchW, touchH)
        buttonViewRef = strip

        buttonParams = WindowManager.LayoutParams(
            touchW,
            touchH,
            getWindowType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            // 底部居中，尽量贴底；触摸区很窄，不遮挡正常桌面操作
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            x = 0
            y = 0
        }

        try {
            windowManager.addView(strip, buttonParams)
            isShowing = true
        } catch (e: Exception) {
            Log.e(TAG, "show failed", e)
        }
    }

    /**
     * 底部上滑手势条：外层是较窄的透明触摸区，内部只画一条极细的可见横条。
     * 上滑超过阈值即呼出九键面板；点击不做任何事，避免误触。
     */
    private fun createSwipeStrip(touchW: Int, touchH: Int): View {
        val dm = context.resources.displayMetrics
        val visualW = (STRIP_VISUAL_W_DP * dm.density).toInt()
        val visualH = (STRIP_VISUAL_H_DP * dm.density).toInt().coerceAtLeast(1)

        val strip = FrameLayout(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isClickable = true
            setOnTouchListener { _, event -> handleStripTouch(event) }
        }

        // 可见细条：半透明白色圆角横条，贴在触摸区底部
        val visual = View(context).apply {
            setBackgroundColor(Color.parseColor("#80FFFFFF"))
            alpha = 0.55f
        }
        strip.addView(visual, FrameLayout.LayoutParams(visualW, visualH).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            bottomMargin = (2 * dm.density).toInt()
        })

        return strip
    }

    private fun handleStripTouch(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                stripDownX = event.x
                stripDownY = event.y
                stripDragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - stripDownX
                val dy = stripDownY - event.y  // 向上为正
                if (!stripDragging && kotlin.math.abs(dy) > touchSlop && kotlin.math.abs(dy) > kotlin.math.abs(dx)) {
                    stripDragging = true
                }
                if (stripDragging && dy > (SWIPE_UP_THRESHOLD_DP * context.resources.displayMetrics.density)) {
                    // v7.50: 上滑到达阈值：呼出 AI 悬浮窗（左半屏）+ 右半屏工作台键盘，消费事件
                    stripDragging = false
                    summonLandscapeFloat()
                    return true
                }
                return stripDragging
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val dx = event.x - stripDownX
                val dy = stripDownY - event.y
                if (dy > (SWIPE_UP_THRESHOLD_DP * context.resources.displayMetrics.density)
                        && kotlin.math.abs(dy) > kotlin.math.abs(dx)) {
                    summonLandscapeFloat()
                }
                stripDragging = false
                return true
            }
        }
        return false
    }

    /** v7.50: 横屏底部手势条上滑——优先就地重挂 AI 悬浮窗，冷启动再起 Activity，并展开右半屏键盘。 */
    private fun summonLandscapeFloat() {
        val summoned = try {
            ru.queuejw.lumetro.web.WebConsoleActivity.summonFloat(0)
        } catch (e: Exception) {
            Log.w(TAG, "summonFloat unavailable, fallback cold start", e)
            false
        }
        if (!summoned) {
            try {
                val intent = Intent(context, ru.queuejw.lumetro.web.WebConsoleActivity::class.java)
                    .putExtra(ru.queuejw.lumetro.web.WebConsoleActivity.EXTRA_GOTO_SLOT, 0)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                context.startActivity(intent)
            } catch (e: Exception) {
                Log.e(TAG, "summon landscape float failed", e)
            }
        }
        if (!isAppListShowing) showAppList()
    }
    
    fun hide() {
        if (!isShowing) return
        
        try {
            buttonViewRef?.let { windowManager.removeView(it) }
        } catch (e: Exception) {}
        
        buttonViewRef = null
        buttonParams = null
        isShowing = false
        
        hideAppList()
        hideLockOverlay()
    }
    
    fun toggle() {
        if (isShowing) hide() else show()
    }
    
    fun isShowing(): Boolean = isShowing

    /** v7.49: 右半屏九键键盘是否已展开（供 AI 窗横屏联动） */
    fun isKeyboardShowing(): Boolean = isAppListShowing
    
    fun showAppList() {
        if (isAppListShowing) {
            hideAppList()
            return
        }
        
        val dm = context.resources.displayMetrics
        
        val rootLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = StyleImageStore.background(
                context, StyleImageStore.WORKBENCH, style.workbenchAlpha
            ) ?: android.graphics.drawable.ColorDrawable(style.workbenchBackground)
        }
        
        val listScrollView = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                0.4f
            )
            setBackgroundColor(Color.parseColor("#FF222222"))
        }
        
        val appListContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        appListContainerRef = appListContainer
        listScrollView.addView(appListContainer)
        rootLayout.addView(listScrollView)
        
        if (appListPanel == null) {
            appListPanel = AppListPanel(
                context = context,
                iconLoader = iconLoader ?: IconLoader(false, null),
                coroutineScope = coroutineScope,
                onHidePanel = { hideAppList() },
                onRefreshTiles = {},
                onShowSettings = {
                    try {
                        val intent = Intent(context, WorkbenchSettingsActivity::class.java)
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                        hideAppList()
                    } catch (e: Exception) {}
                },
                onShowFreezeDialog = {},
                onPinApp = {},
                onRefreshApps = { manager.refreshApps() },
                onAppsChanged = { apps ->
                    handler.post {
                        appListContainerRef?.let { container ->
                            updateAppList(container, apps)
                        }
                    }
                },
                onPageChangeRequested = null,
                onOpenNotificationCenter = { hideAppList() },
                onOpenControlCenter = { hideAppList() },
                onLockRequested = {
                    hide()
                    showLockOverlay()
                },
                onUnlockRequested = {
                    hideLockOverlay()
                    show()
                },
                // v4.5: 九键长按快捷已移除（能力迁至本地搜索「快捷」栏）。
                onKeyLongPress = null,
                // v2.5: 横屏九键面板不显示 AI 栏（竖屏工作台保持不变）
                showAiBar = false
            )
        }
        
        val keyboardView = appListPanel?.createView()
        keyboardView?.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            0.6f
        )
        rootLayout.addView(keyboardView)
        
        loadAppListData(appListContainer)
        
        val backgroundView = FrameLayout(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_DOWN) {
                    hideAppList()
                    true
                } else {
                    false
                }
            }
        }
        
        val windowType = getWindowType()

        // v7.50: 右半屏顶部留给横屏工作台条，键盘与背景只占其下方；
        // 严格限定在右半屏 [W/2, W]，绝不覆盖左半屏 AI 窗的顶部标签。
        val halfWidth = dm.widthPixels / 2
        val barHeight = (WorkbenchSettings(context).height * dm.density).toInt()
        val keyboardHeight = (dm.heightPixels - barHeight).coerceAtLeast(1)
        val flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        backgroundParamsRef = WindowManager.LayoutParams(
            halfWidth,
            keyboardHeight,
            windowType,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.RIGHT
            x = 0
            y = 0
        }

        appListParams = WindowManager.LayoutParams(
            halfWidth,
            keyboardHeight,
            windowType,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.RIGHT
            x = 0
            y = 0
        }
        
        try {
            windowManager.addView(backgroundView, backgroundParamsRef)
            backgroundViewRef = backgroundView
            
            windowManager.addView(rootLayout, appListParams)
            appListViewRef = rootLayout
            isAppListShowing = true
        } catch (e: Exception) {
            Log.e(TAG, "showAppList failed", e)
        }
    }
    
    private fun loadAppListData(container: LinearLayout) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                val apps = manager.getCachedAppsSync()
                withContext(Dispatchers.Main) {
                    if (apps.isNotEmpty()) {
                        appListPanel?.loadApps(apps)
                        updateAppList(container, apps)
                    } else {
                        showEmptyMessage(container, "无法加载应用列表")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "load apps failed", e)
                withContext(Dispatchers.Main) {
                    showEmptyMessage(container, "加载失败: ${e.message}")
                }
            }
        }
    }
    
    private fun updateAppList(container: LinearLayout, apps: List<App>) {
        container.removeAllViews()
        
        if (apps.isEmpty()) {
            showEmptyMessage(container, "无匹配应用")
            return
        }
        
        for (app in apps) {
            val itemView = TextView(context).apply {
                text = app.mName
                textSize = 28f
                setTextColor(Color.WHITE)
                setPadding(16, 16, 16, 16)
                setOnClickListener {
                    launchApp(app)
                }
            }
            container.addView(itemView)
        }
        
        container.post {
            val scrollView = container.parent as? ScrollView
            scrollView?.scrollTo(0, 0)
        }
    }
    
    private fun showEmptyMessage(container: LinearLayout, message: String) {
        val emptyText = TextView(context).apply {
            text = message
            textSize = 28f
            setTextColor(Color.GRAY)
            gravity = Gravity.CENTER
            setPadding(0, 20, 0, 20)
        }
        container.removeAllViews()
        container.addView(emptyText)
    }
    
    private fun launchApp(app: App) {
        val pkg = app.mPackage ?: return
        try {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                hideAppList()
            }
        } catch (e: Exception) {}
    }
    
    // ========== 锁定图层（横向滑动解锁） ==========
    fun showLockOverlay() {
    if (isLockOverlayShowing) return

    val density = context.resources.displayMetrics.density

    val lockIcon = TextView(context).apply {
        text = "🚫"
        textSize = 20f  // 缩小
        gravity = Gravity.CENTER
        includeFontPadding = false
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.END  // 右下角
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
    
    lockOverlayParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        getWindowType(),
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

private var lockTouchStartY = 0f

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
    
    // public 方法供竖屏调用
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
    
    // ========== 锁屏解除 ==========
    fun onScreenOff() {
        hideLockOverlay()
    }
    
    // ========== 屏幕开启检测方向 ==========
    fun onScreenOn() {
        if (isLandscape()) {
            show()
        } else {
            hide()
        }
    }
    
    fun hideAppList() {
        if (!isAppListShowing) return
        
        try {
            backgroundViewRef?.let { windowManager.removeView(it) }
        } catch (e: Exception) {}
        backgroundViewRef = null
        backgroundParamsRef = null
        
        try {
            appListViewRef?.let { windowManager.removeView(it) }
        } catch (e: Exception) {}
        appListViewRef = null
        appListParams = null
        appListContainerRef = null
        isAppListShowing = false

        // 释放旧的键盘视图，下次打开时按当前外观设置重建
        appListPanel?.clearResources()
        appListPanel = null
    }
    
    fun cleanup() {
        try {
            context.unregisterReceiver(configChangeReceiver)
        } catch (e: Exception) {}
        
        hide()
        hideAppList()
        hideLockOverlay()
        appListPanel?.clearResources()
        appListPanel = null
    }
}