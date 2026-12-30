package ru.queuejw.lumetro.main

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.app.WallpaperManager
import android.app.usage.UsageStatsManager
import android.provider.Settings
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import rikka.shizuku.Shizuku
import ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService
import ru.queuejw.lumetro.components.core.sidebar.AccessibilityRecovery
import ru.queuejw.lumetro.components.freeform.WorkbenchManager
import ru.queuejw.lumetro.components.freeform.WorkbenchSettings

class MainActivity : AppCompatActivity() {

    private var startX = 0f
    private var startY = 0f
    private var isDragging = false
    private var touchCount = 0
    private lateinit var wallpaperView: ImageView
    private var bgReceiver: BroadcastReceiver? = null
    private var volumePressCount = 0
    private var lastVolumePressTime = 0L
    private var unlockReceiver: BroadcastReceiver? = null

    companion object {
        /** v6.87: 恢复空白主页——HOME 归属已回到本 MainActivity（Manifest）。
         *  homeToAi=false 让按 HOME/开机真正停在空白桌面，不再自动拉起 WebConsole 主界面；
         *  主界面改由工作台左侧搜索键 / 工作台上滑随时呼出。 */
        @JvmStatic @Volatile var homeToAi = false
    }
    /** 权限齐全后才允许拉 AI 窗，避免和权限设置页跳转打架。 */
    private var homeAiReady = false

    override fun onResume() {
    super.onResume()
    // 每次回到前台，检查权限是否给了
    checkAndReloadApps()
    // v8.35: 无障碍已在设置里开启时不再自动恢复跳转；仅当设置层确实未启用才复查自愈。
    // 旧版无条件 800ms 后 scheduleIfNeeded，在 home 页返回时会因实例未连上而
    // am start A11yRebindActivity 弹走当前页。
    if (!SidebarAccessibilityService.isServiceEnabled(this)) {
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                AccessibilityRecovery.scheduleIfNeeded(this, "main-resume")
            } catch (e: Exception) { }
        }, 800)
    }
}

override fun onNewIntent(intent: Intent?) {
    super.onNewIntent(intent)
    // v6.7.0: HOME 键回到启动器 → 落到 AI 窗（替代空白主页）。
    // 只在明确的 HOME intent 时触发；返回键露出桌面走 onResume、不拉，避免"返回键闪回/无法退出"。
    val isHome = intent?.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_HOME)
    if (isHome) {
        // v6.99: 按 HOME 只回干净空白主页——收起系统浮层，绝不呼出悬浮窗。
        // 只 removeView、不动 task；本 MainActivity 是 CATEGORY_HOME，系统会把本空白桌面带到前台。
        // v6.97 曾在此调 maybeOpenAiHome，虽被 homeToAi=false 挡住，但语义易误导且存在竞态，
        // 现彻底移除——HOME 与「呼出浮层」两个职责完全分离。
        try { ru.queuejw.lumetro.web.WebConsoleActivity.collapseFloat() } catch (e: Exception) {}
    }
}

private fun checkAndReloadApps() {
    try {
        val pm = packageManager
        val all = pm.getInstalledApplications(0)
        if (all.size >= 5) {
            // 权限有了，通知 manager 重新加载
            WorkbenchManager.getInstance()?.let { manager ->
                if (manager.getCachedApps().size < 5) {
                    manager.forceReloadApps()
                }
            }
        }
    } catch (e: Exception) { }
}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setupBaseUI()
        checkAllPermissions()
        registerUnlockReceiver()
    }

    private fun setupBaseUI() {
    // wallpaperView 保留初始化，但设为 GONE，不再用于显示
    wallpaperView = ImageView(this).apply {
        setBackgroundColor(0xFF1A1A1A.toInt())
        scaleType = ImageView.ScaleType.CENTER_CROP
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        visibility = View.GONE
    }

    val rootLayout = FrameLayout(this).apply {
        fitsSystemWindows = false
        addView(wallpaperView)
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        // v7.04: 保持非 clickable——让触摸冒泡到 Activity.onTouchEvent 处理主页手势；
        // 若设为 clickable，View 树会消费 DOWN，Activity.onTouchEvent 反而收不到。
    }
    setContentView(rootLayout)

    // 让窗口背景显示系统壁纸
    window.setFlags(
        WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER,
        WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER
    )
    window.setBackgroundDrawableResource(android.R.color.transparent)

    window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
    window.statusBarColor = android.graphics.Color.TRANSPARENT
    window.navigationBarColor = android.graphics.Color.TRANSPARENT

    // 保留你原来的 systemUiVisibility 那几行
    window.decorView.systemUiVisibility =
        View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
        View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
        View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
}

    private fun checkAllPermissions() {
        // 1. 管理文件权限（Android 11+）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!android.os.Environment.isExternalStorageManager()) {
                ru.queuejw.lumetro.utils.FloatToast.show(this, "需要管理所有文件权限", Toast.LENGTH_SHORT)
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                    .setData(Uri.parse("package:${packageName}"))
                startActivity(intent)
                return
            }
        }

        // 2. 悬浮窗权限
        if (!Settings.canDrawOverlays(this)) {
            ru.queuejw.lumetro.utils.FloatToast.show(this, "需要悬浮窗权限", Toast.LENGTH_SHORT)
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${packageName}")
            )
            startActivity(intent)
            return
        }

        // 3. 使用情况访问权限
        if (!hasUsageStatsPermission()) {
            ru.queuejw.lumetro.utils.FloatToast.show(this, "需要使用情况访问权限", Toast.LENGTH_LONG)
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            return
        }

        // 4. 无障碍服务
        if (!SidebarAccessibilityService.isServiceEnabled(this)) {
            // v6.59: 设置里彻底没声明 → 先试 Shizuku 静默恢复；失败再引导手动开。
            AccessibilityRecovery.scheduleIfNeeded(this, "check-permission")
            ru.queuejw.lumetro.utils.FloatToast.show(this, "正在尝试自动恢复无障碍权限，若未恢复请手动开启", Toast.LENGTH_LONG)
            Handler(Looper.getMainLooper()).postDelayed({
                if (!SidebarAccessibilityService.isServiceEnabled(this)) {
                    try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } catch (e: Exception) {}
                }
            }, 1500)
            return
        }
        // v8.35: 设置里已声明启用时不再因「实例暂未连上」触发自动恢复跳转，
        // 避免 home 页返回/前台切换被 A11yRebindActivity 弹走。
        initApp()
    }

    private fun hasUsageStatsPermission(): Boolean {
        val usageStatsManager = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
        if (usageStatsManager == null) return false
        val now = System.currentTimeMillis()
        val stats = usageStatsManager.queryUsageStats(
            UsageStatsManager.INTERVAL_BEST,
            now - 1000 * 60,
            now
        )
        return stats != null && stats.isNotEmpty()
    }

    private fun initApp() {
        Handler(Looper.getMainLooper()).postDelayed({
            loadWallpaper()
        }, 300)

        setupReceiver()

        Handler(Looper.getMainLooper()).postDelayed({
            initShizuku()
        }, 500)

        Handler(Looper.getMainLooper()).postDelayed({
            if (!SidebarAccessibilityService.isServiceEnabled(this)) {
                ru.queuejw.lumetro.utils.FloatToast.show(this, "请开启无障碍服务", Toast.LENGTH_LONG)
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }, 1000)

        // v6.7.0: 权限齐全后主页落到 AI 窗。延迟避开权限设置页的返回竞态。
        homeAiReady = true
        Handler(Looper.getMainLooper()).postDelayed({
            maybeOpenAiHome("boot")
        }, 450)
    }

    /**
     * v6.7.0 主页=AI窗：把全屏 AI 控制台（四槽 WebView）拉到前台代替空白主页。
     * WebConsoleActivity 是 singleTask，重复调用只 resume 已在实例，不会叠加任务栈；
     * 手机控制任务执行 openapp 打开目标 App 时 AI 窗自然退到后台、不遮挡、不被 OCR 读回。
     * 纯 Kotlin 改动，不触碰 codexd.py 的 system/缓存前缀与任何红线资产。
     */
    private fun maybeOpenAiHome(from: String) {
        if (!homeToAi || !homeAiReady || isFinishing || isDestroyed) return
        try {
            val i = Intent(this,
                ru.queuejw.lumetro.web.WebConsoleActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            startActivity(i)
            ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                "HomeAi", "open AI home from=$from")
        } catch (t: Throwable) {
            ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                "HomeAi", "open FAILED from=$from err=${t.message}")
        }
    }

    private fun loadWallpaper() {
        try {
            val wallpaperManager = WallpaperManager.getInstance(this)
            val wallpaperDrawable = wallpaperManager.drawable
            if (wallpaperDrawable != null) {
                wallpaperView.setImageDrawable(wallpaperDrawable)
            } else {
                wallpaperView.setBackgroundColor(0xFF1A1A1A.toInt())
                Handler(Looper.getMainLooper()).postDelayed({
                    try {
                        val retryDrawable = WallpaperManager.getInstance(this).drawable
                        if (retryDrawable != null) {
                            wallpaperView.setImageDrawable(retryDrawable)
                        }
                    } catch (e: Exception) { }
                }, 500)
            }
        } catch (e: Exception) {
            wallpaperView.setBackgroundColor(0xFF1A1A1A.toInt())
        }
    }

    private fun setupReceiver() {
        bgReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                loadWallpaper()
            }
        }
        registerReceiver(bgReceiver, IntentFilter("ru.queuejw.lumetro.UPDATE_MAIN_BG"), RECEIVER_EXPORTED)
    }

    private fun registerUnlockReceiver() {
        unlockReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (Intent.ACTION_USER_PRESENT == intent.action) {
                    Handler(Looper.getMainLooper()).postDelayed({
                        try {
                            WorkbenchManager.getInstance()?.apply {
                                getCachedApps()
                            }
                        } catch (e: Exception) {
                            // 忽略
                        }
                    }, 50)
                }
            }
        }
        registerReceiver(unlockReceiver, IntentFilter(Intent.ACTION_USER_PRESENT))
    }

    private fun initShizuku() {
        try {
            if (Shizuku.pingBinder()) {
                requestShizukuPermission()
            } else {
                Shizuku.addBinderReceivedListener {
                    requestShizukuPermission()
                }
            }
        } catch (e: Exception) {
            // 静默处理
        }
    }

    private fun requestShizukuPermission() {
        try {
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Handler(Looper.getMainLooper()).postDelayed({
                    try {
                        Shizuku.requestPermission(100)
                    } catch (e: Exception) { }
                }, 500)
            }
        } catch (e: Exception) { }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        Handler(Looper.getMainLooper()).postDelayed({
            checkAllPermissions()
        }, 300)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val currentTime = System.currentTimeMillis()
            if (currentTime - lastVolumePressTime > 1000) {
                volumePressCount = 0
            }
            volumePressCount++
            lastVolumePressTime = currentTime
            if (volumePressCount >= 3) {
                volumePressCount = 0
                SidebarAccessibilityService.sidebarManager?.showPanel()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.rawX
                startY = event.rawY
                isDragging = false
                touchCount = event.pointerCount
                // v7.04: 必须消费 DOWN 才能持续收到 MOVE/UP，否则手势无法完成
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val diffX = event.rawX - startX
                val diffY = event.rawY - startY
                if (Math.abs(diffX) > 20 || Math.abs(diffY) > 20) {
                    isDragging = true
                }
            }
            MotionEvent.ACTION_UP -> {
                val diffX = event.rawX - startX
                val diffY = event.rawY - startY
                val absDiffX = Math.abs(diffX)
                val absDiffY = Math.abs(diffY)

                if (!isDragging) {
                    return true
                }

                val isHorizontal = absDiffX > absDiffY
                val isVertical = absDiffY > absDiffX

                if (touchCount >= 2) {
                    if (isVertical && (diffY > 80 || diffY < -80)) {
                        return true
                    }
                }

                when {
                    isHorizontal && diffX < -80 -> {
                        // ========== 检查磁贴面板是否启用 ==========
                        val settings = WorkbenchSettings(this)
                        if (settings.tilesPanelEnabled) {
                            SidebarAccessibilityService.sidebarManager?.let {
                                if (it.isPanelExpanded()) {
                                    it.hidePanel()
                                } else {
                                    it.showPanel()
                                }
                            }
                        }
                        return true
                    }
                    isVertical && diffY < -80 -> {
                        // v7.04: 主页空白区上滑 = 呼出 AI 悬浮窗并复位到搜索页（与搜索键/工作台上滑一致）
                        try {
                            val summoned = ru.queuejw.lumetro.web.WebConsoleActivity.summonFloat(0)
                            if (summoned != true) {
                                val intent = Intent(
                                    this,
                                    ru.queuejw.lumetro.web.WebConsoleActivity::class.java
                                )
                                    .putExtra(
                                        ru.queuejw.lumetro.web.WebConsoleActivity.EXTRA_GOTO_SLOT,
                                        0
                                    )
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                startActivity(intent)
                            }
                        } catch (e: Exception) {
                            e.printStackTrace()
                            try { WorkbenchManager.getInstance()?.showAppsList() } catch (ignored: Exception) {}
                        }
                        return true
                    }
                    isVertical && diffY > 80 -> {
                        // v7.04: 下滑先收浮层再拉通知栏（下拉信息栏）
                        try { ru.queuejw.lumetro.web.WebConsoleActivity.collapseFloatIfShown() } catch (e: Exception) {}
                        SidebarAccessibilityService.getInstance()?.performGlobalAction(
                            android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
                        )
                        return true
                    }
                }
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDestroy() {
        super.onDestroy()
        bgReceiver?.let { unregisterReceiver(it) }
        unlockReceiver?.let { unregisterReceiver(it) }
    }

    override fun onBackPressed() {}
}