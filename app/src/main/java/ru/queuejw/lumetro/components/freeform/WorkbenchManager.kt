package ru.queuejw.lumetro.components.freeform

import android.graphics.Color
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.*
import ru.queuejw.lumetro.components.core.AppManager
import ru.queuejw.lumetro.components.core.icons.IconLoader
import ru.queuejw.lumetro.components.core.sidebar.AccessibilityRecovery
import ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService
import ru.queuejw.lumetro.components.freeze.FreezeManager
import ru.queuejw.lumetro.components.freeze.ShizukuHelper
import ru.queuejw.lumetro.model.App
import java.io.File
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class WorkbenchManager(
    private val context: Context,
    private val accessibilityService: AccessibilityService
) {

    companion object {
        private const val TAG = "WorkbenchManager"

        @Volatile
        private var instance: WorkbenchManager? = null

        fun getInstance(): WorkbenchManager? = instance

        fun init(context: Context, accessibilityService: AccessibilityService): WorkbenchManager {
            Log.d(TAG, "=== WorkbenchManager.init() 被调用 ===")
            if (instance == null) {
                synchronized(this) {
                    if (instance == null) {
                        instance = WorkbenchManager(context, accessibilityService)
                        Log.d(TAG, "WorkbenchManager 实例创建成功")
                    }
                }
            } else {
                Log.d(TAG, "WorkbenchManager 实例已存在")
            }
            return instance!!
        }

        fun destroyInstance() {
            synchronized(this) {
                instance?.cleanup()
                instance = null
            }
        }

        fun isWorkbenchShowing(): Boolean {
            return instance?.isShowing() ?: false
        }

        /** v8.49 P0-2: 横屏下工作台与左半屏 AI 窗同属一个工作区，同步显隐。 */
        private fun isLandscapeWorkbench(): Boolean = try {
            val d = instance?.context?.resources?.displayMetrics
            d != null && d.widthPixels > d.heightPixels
        } catch (_: Throwable) { false }

        @JvmStatic
        fun toggleWorkbench() {
            if (isLandscapeWorkbench()) {
                if (isWorkbenchShowing()) hideWorkbench() else showWorkbench()
            } else {
                instance?.toggle()
            }
        }

        @JvmStatic
        fun showWorkbench() {
            instance?.show()
            if (isLandscapeWorkbench() && !ru.queuejw.lumetro.web.WebConsoleActivity.isFloatShown()) {
                try { ru.queuejw.lumetro.web.WebConsoleActivity.ensureFloatShown() } catch (_: Throwable) {}
            }
        }

        @JvmStatic
        fun hideWorkbench() {
            instance?.hide()
            if (isLandscapeWorkbench() && ru.queuejw.lumetro.web.WebConsoleActivity.isFloatShown()) {
                try { ru.queuejw.lumetro.web.WebConsoleActivity.collapseFloatIfShown() } catch (_: Throwable) {}
            }
        }

        /**
         * 跳上层 Activity（设置/Web/控制台）前挂起工作台：仅当原本可见才 hide，
         * 并记录「被挂起」状态；返回时由 [restoreWorkbenchAfterActivity] 恢复。
         * 解决「从 AI 窗进设置后工作台消失，必须手动开关才恢复」的问题。
         */
        @Volatile
        private var suspendedForActivity = false

        @JvmStatic
        fun suspendWorkbenchForActivity() {
            val inst = instance ?: return
            suspendedForActivity = inst.isShowing()
            if (suspendedForActivity) {
                inst.hide()
                Log.d(TAG, "workbench suspended for activity")
            }
        }

        @JvmStatic
        fun restoreWorkbenchAfterActivity() {
            if (!suspendedForActivity) return
            suspendedForActivity = false
            val inst = instance ?: return
            if (!inst.isShowing()) {
                inst.show()
                Log.d(TAG, "workbench restored after activity")
            }
        }

        fun updateForegroundApp(packageName: String) {
            instance?.updateForegroundApp(packageName)
        }
    }
    
    fun forceReloadApps() {
    Log.d(TAG, "forceReloadApps: reloading")
    coroutineScope.launch(Dispatchers.IO) {
        try {
            val apps = loadAppsFromPackageManager()
            Log.d(TAG, "forceReloadApps: loaded ${apps.size} apps")
            if (apps.isNotEmpty()) {
                synchronized(cacheLock) {
                    cachedAppList = apps
                    cacheTimestamp = System.currentTimeMillis()
                    cachedAppsHash = apps.hashCode()
                    cachedApps = apps.toMutableList()
                }
                withContext(Dispatchers.Main) {
                    workbenchOverlayRef?.get()?.forceRefreshIcons()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "forceReloadApps failed", e)
        }
    }
}
    
    /**
 * 检查"读取应用列表"权限（vivo/小米等 ROM 特有）
 * 读不到就弹提示 + 跳设置
 */
private fun checkAppListPermission() {
    try {
        val pm = context.packageManager
        val all = pm.getInstalledApplications(0)
        Log.d(TAG, "checkAppListPermission: installed=${all.size}")

        // 正常情况下应该能看到几十到几百个应用
        // 如果少于 5 个，说明权限没开
        if (all.size < 5) {
            Log.w(TAG, "App list permission missing! Only ${all.size} apps visible")

            // 在主线程弹提示 + 跳设置
            Handler(Looper.getMainLooper()).post {
                try {
                    ru.queuejw.lumetro.utils.FloatToast.show(
                        context,
                        "请授予「读取应用列表」权限，否则无法显示应用",
                        Toast.LENGTH_LONG
                    )

                    // 跳转应用详情页（用户手动开权限）
                    val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = android.net.Uri.parse("package:${context.packageName}")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to open app settings", e)
                }
            }
        }
    } catch (e: Exception) {
        Log.e(TAG, "checkAppListPermission failed", e)
    }
}

    // ========== 性能日志 ==========
    private val perfLogEnabled = false   // 默认关闭：不再向外部存储写性能日志
    
    private fun perfLog(message: String) {
        if (!perfLogEnabled) return
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault()).format(Date())
        val logMessage = "[$timestamp] [WorkbenchManager] $message"
        Log.d("WorkbenchManager_Perf", logMessage)
        
        // 日志仅保留在 logcat；不再写入公共 Downloads
    }

    // ========== 核心组件 ==========
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
    private val prefs = context.getSharedPreferences("workbench", Context.MODE_PRIVATE)
    private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val iconCache = mutableMapOf<String, Bitmap>()
    private var iconLoader: IconLoader? = null

    // ========== 工作台实例 ==========
    private var workbenchOverlayRef: WeakReference<WorkbenchOverlay>? = null

    // ========== 状态 ==========
    private var isInitialized = false
    @Volatile
private var cachedApps = mutableListOf<App>()
    private var settings = WorkbenchSettings(context)

    // ========== 当前 Activity 引用 ==========
    private var currentActivityRef: WeakReference<Activity>? = null

    // ========== 协程任务 ==========
    private var refreshJob: Job? = null
    private var preCreateJob: Job? = null

    // ========== 应用列表缓存 ==========
    private var cachedAppList: List<App>? = null
    private var cacheTimestamp: Long = 0
    private val CACHE_VALID_DURATION = 60000L
    private var cachedAppsHash: Int = 0
    private val cacheLock = Any()
    private var isLoadingApps = false
    
    // ========== 锁屏状态 ==========
    private var isScreenOff = false
    private var isWorkbenchPrepared = false
    
    // ========== 应用安装/卸载广播接收器 ==========
    private val appInstallReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action
            val data = intent.data
            val packageName = data?.schemeSpecificPart
            
            if (packageName == null || packageName == context.packageName) return
            
            when (action) {
                Intent.ACTION_PACKAGE_ADDED,
                Intent.ACTION_PACKAGE_REPLACED -> {
                    perfLog("App installed/replaced: $packageName")
                    // 清除缓存，强制刷新
                    invalidateAppCache()
                    coroutineScope.launch {
                        delay(300)
                        refreshApps()
                    }
                }
                Intent.ACTION_PACKAGE_REMOVED -> {
                    perfLog("App removed: $packageName")
                    // ========== 从槽位和黑名单中移除 ==========
                    removeAppFromWorkbench(packageName)
                    // 清除缓存，强制刷新
                    invalidateAppCache()
                    coroutineScope.launch {
                        delay(300)
                        refreshApps()
                    }
                }
            }
        }
    }

    // ========== 从工作台移除已卸载的应用 ==========
    private fun removeAppFromWorkbench(packageName: String) {
        perfLog("removeAppFromWorkbench: $packageName")
        
        // 1. 从 appSlots 中移除
        val overlay = workbenchOverlayRef?.get()
        overlay?.removeAppFromSlots(packageName)
        
        // 2. 从黑名单中移除
        if (isInBlacklist(packageName)) {
            removeFromBlacklist(packageName)
            perfLog("Removed $packageName from blacklist")
        }
        
        // 3. 从冻结列表中移除
        if (isInFreezeList(packageName)) {
            removeFromFreezeList(packageName)
            perfLog("Removed $packageName from freeze list")
        }
        
        // 4. 从隐藏列表中移除
        if (isHidden(packageName)) {
            toggleHidden(packageName)
            perfLog("Removed $packageName from hidden list")
        }
        
        // 5. 从图标缓存中移除
        iconCache.remove(packageName)
    }

    // ========== 屏幕状态广播接收器 ==========
    private val screenStateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenOff = true
                    perfLog("Screen off, preparing for resume")
                }
                Intent.ACTION_USER_PRESENT -> {
                    isScreenOff = false
                    perfLog("User present, pre-initializing workbench")
                    preInitializeAfterUnlock()
                }
                Intent.ACTION_SCREEN_ON -> {
                    // 屏幕点亮
                }
            }
        }
    }

    // ========== 初始化 ==========
    init {
        perfLog("WorkbenchManager init START")
        val initStart = System.currentTimeMillis()
        
        try {
            ShizukuHelper.getInstance().init(context.applicationContext)
            Log.d(TAG, "Shizuku initialized")
        } catch (e: Exception) {
            Log.e(TAG, "Shizuku init failed", e)
        }

        val iconPack = prefs.getString("icon_pack_package", null)
        iconLoader = IconLoader(iconPack != null, iconPack)

        // 先同步加载应用列表，再创建 overlay —— 保证 preCreateAppListPanel 预创建时能拿到数据
        perfLog("init: loading apps synchronously")
        val apps = loadAppsFromPackageManager()
        synchronized(cacheLock) {
            cachedAppList = apps
            cacheTimestamp = System.currentTimeMillis()
            cachedAppsHash = apps.hashCode()
            cachedApps = apps.toMutableList()
        }
        perfLog("init: loaded ${apps.size} apps")

        initializeWorkbench()
        
        // ========== 检查"读取应用列表"权限 ==========
        checkAppListPermission()

        
        
        // ========== 注册应用安装/卸载广播 ==========
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addDataScheme("package")
            }
            context.registerReceiver(appInstallReceiver, filter)
            perfLog("App install receiver registered")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register app install receiver", e)
            perfLog("Failed to register app install receiver: ${e.message}")
        }
        
        // ========== 注册屏幕状态广播 ==========
        try {
            val filter = android.content.IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            context.registerReceiver(screenStateReceiver, filter)
            perfLog("Screen state receiver registered")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register screen receiver", e)
        }
        
        perfLog("WorkbenchManager init END: ${System.currentTimeMillis() - initStart}ms")
    }

    private fun initializeWorkbench() {
        try {
            val overlay = WorkbenchOverlay(
                service = accessibilityService,
                manager = this
            )
            workbenchOverlayRef = WeakReference(overlay)
            Log.d(TAG, "Workbench initialized successfully")
            isInitialized = true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize workbench", e)
            isInitialized = false
        }
    }

    // ========== 解锁后预初始化 ==========
    private fun preInitializeAfterUnlock() {
        if (!isInitialized) {
            initializeWorkbench()
        }
        
        coroutineScope.launch(Dispatchers.IO) {
            try {
                perfLog("preInitializeAfterUnlock: pre-creating app list")
                val apps = getCachedApps()
cachedApps = apps.toMutableList()
                
                withContext(Dispatchers.Main) {
                    if (workbenchOverlayRef?.get() == null) {
                        val overlay = WorkbenchOverlay(
                            service = accessibilityService,
                            manager = this@WorkbenchManager
                        )
                        workbenchOverlayRef = WeakReference(overlay)
                        perfLog("preInitializeAfterUnlock: overlay re-created")
                    }
                }
            } catch (e: Exception) {
                perfLog("preInitializeAfterUnlock failed: ${e.message}")
                Log.e(TAG, "preInitializeAfterUnlock error", e)
            }
        }
    }

    // ========== 应用列表缓存方法 ==========
    
    suspend fun getCachedApps(forceRefresh: Boolean = false): List<App> {
        val now = System.currentTimeMillis()
        
        synchronized(cacheLock) {
            if (!forceRefresh && cachedAppList != null && (now - cacheTimestamp) < CACHE_VALID_DURATION) {
                perfLog("getCachedApps: using cache, ${cachedAppList?.size} apps")
                return cachedAppList!!
            }
        }
        
        var retryCount = 0
while (isLoadingApps && retryCount < 10) {
    delay(50)
    retryCount++
    synchronized(cacheLock) {
        // 只有非强制刷新才返回缓存
        if (!forceRefresh && cachedAppList != null && (now - cacheTimestamp) < CACHE_VALID_DURATION) {
            return cachedAppList!!
        }
    }
}
        
        perfLog("getCachedApps: loading fresh")
        val loadStart = System.currentTimeMillis()
        
        synchronized(cacheLock) {
            isLoadingApps = true
        }
        
        try {
            val apps = withContext(Dispatchers.IO) {
                loadAppsFromPackageManager()
            }
            
            synchronized(cacheLock) {
                cachedAppList = apps
                cacheTimestamp = System.currentTimeMillis()
                cachedAppsHash = apps.hashCode()
                cachedApps = apps.toMutableList()
                isLoadingApps = false
            }
            
            perfLog("getCachedApps: loaded ${apps.size} apps in ${System.currentTimeMillis() - loadStart}ms")
            return apps
        } catch (e: Exception) {
            perfLog("getCachedApps FAILED: ${e.message}")
            synchronized(cacheLock) {
                isLoadingApps = false
            }
            synchronized(cacheLock) {
                if (cachedAppList != null) {
                    return cachedAppList!!
                }
            }
            return emptyList()
        }
    }
    
    // v8.42 P1-2: 由 O(N) 次 Binder IPC 降为 2 次（一次 queryIntentActivities +
    // 一次 getInstalledApplications），避免无障碍服务冷启动/重绑时主线程 ANR。
    private fun loadAppsFromPackageManager(): List<App> {
        val pm = context.packageManager
        val launcherPkgs = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
            PackageManager.GET_DISABLED_COMPONENTS
        ).map { it.activityInfo.packageName }.toSet()
        val all = pm.getInstalledApplications(PackageManager.GET_META_DATA)
        val list = ArrayList<App>()
        for (info in all) {
            if (info.packageName == context.packageName) continue
            if (!launcherPkgs.contains(info.packageName)) continue
            list.add(App(info.loadLabel(pm).toString(), info.packageName, 0))
        }
        return list
    }
    
    fun getCachedAppsSync(): List<App> {
        val now = System.currentTimeMillis()
        
        synchronized(cacheLock) {
            if (cachedAppList != null && (now - cacheTimestamp) < CACHE_VALID_DURATION) {
                return cachedAppList!!
            }
        }
        
        perfLog("getCachedAppsSync: loading synchronously")
        val apps = loadAppsFromPackageManager()
        synchronized(cacheLock) {
    cachedAppList = apps
    cacheTimestamp = now
    cachedAppsHash = apps.hashCode()
    cachedApps = apps.toMutableList()
}
        return apps
    }
    
    fun isAppCacheValid(): Boolean {
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            return cachedAppList != null && (now - cacheTimestamp) < CACHE_VALID_DURATION
        }
    }
    
    fun invalidateAppCache() {
        synchronized(cacheLock) {
            cachedAppList = null
            cacheTimestamp = 0
            cachedAppsHash = 0
        }
        perfLog("invalidateAppCache: cache invalidated")
    }
    
    fun getCachedAppsHash(): Int {
        synchronized(cacheLock) {
            return cachedAppsHash
        }
    }

    // ========== 公共接口 ==========

    fun getIconLoader(): IconLoader? = iconLoader

    fun getIconCache(): MutableMap<String, Bitmap> = iconCache

    fun getSettings(): WorkbenchSettings = settings

    fun getCoroutineScope(): CoroutineScope = coroutineScope

    // ========== 工作台控制 ==========

    fun show() {
        if (!isInitialized) {
            initializeWorkbench()
        }
        workbenchOverlayRef?.get()?.show()
        Log.d(TAG, "Workbench shown")
    }

    fun showFast() {
        perfLog("showFast START")
        
        if (isShowing()) {
            perfLog("showFast: already showing")
            return
        }
        
        var overlay = workbenchOverlayRef?.get()
        if (overlay == null) {
            perfLog("showFast: overlay is null, creating new")
            overlay = WorkbenchOverlay(
                service = accessibilityService,
                manager = this
            )
            workbenchOverlayRef = WeakReference(overlay)
        }
        
        overlay.show()
        Log.d(TAG, "Workbench shown fast")
    }

    fun hide() {
        workbenchOverlayRef?.get()?.hide()
        Log.d(TAG, "Workbench hidden")
    }

    fun toggle() {
        val overlay = workbenchOverlayRef?.get()
        if (overlay?.isShowing() == true) {
            hide()
        } else {
            show()
        }
    }

    fun isShowing(): Boolean {
        return workbenchOverlayRef?.get()?.isShowing() ?: false
    }

    fun updateForegroundApp(packageName: String) {
        if (packageName == context.packageName) return
        workbenchOverlayRef?.get()?.updateForegroundApp(packageName)
    }

    fun showDigitBindingDialog(digit: String) {
        workbenchOverlayRef?.get()?.showDigitBindingDialog(digit)
    }

    /** v7.19: keepFloat=true 时列表快捷不收起 AI 悬浮窗。 */
    fun showAppsList(keepFloat: Boolean = false, filterOverride: String = "") {
        workbenchOverlayRef?.get()?.showAppsList(keepFloat = keepFloat, filterOverride = filterOverride)
    }

    fun hideAppsList() {
        workbenchOverlayRef?.get()?.hideAppsList()
    }

    /** 重建九键视图（外观设置变更后） */
    fun rebuildAppList() {
        workbenchOverlayRef?.get()?.invalidateAppListCache()
    }

    /** 重建工作条（外观设置变更后），仅在工作台原本可见时重新显示 */
    fun refreshWorkbenchAppearance() {
        val overlay = workbenchOverlayRef?.get() ?: return
        val wasShowing = overlay.isShowing()
        overlay.hide()
        if (wasShowing) overlay.show()
    }

    fun toggleAppsList() {
        workbenchOverlayRef?.get()?.toggleAppsList()
    }

    // ========== 冻结列表管理 ==========

    fun showFreezeManagementDialog(activity: Activity) {
    try {
        currentActivityRef = WeakReference(activity)
        val freezeList = getFreezeList()
        val pm = context.packageManager
        val appList = mutableListOf<Pair<String, String>>()

        val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
        for (info in apps) {
            if (info.packageName == context.packageName) continue
            if ((info.flags and ApplicationInfo.FLAG_SYSTEM) != 0) continue
            val name = pm.getApplicationLabel(info).toString()
            appList.add(info.packageName to name)
        }
        appList.sortBy { it.second }

        val recyclerView = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (400 * activity.resources.displayMetrics.density).toInt()
            )
        }
        
        // ========== 先声明 adapter 为可变变量 ==========
        var adapter: FreezeListAdapter? = null
        
        adapter = FreezeListAdapter(
            context = context,
            appList = appList,
            freezeList = freezeList,
            onItemClick = { pkg, name, isInList ->
                if (isInList) {
                    removeFromFreezeList(pkg)
                    ru.queuejw.lumetro.utils.FloatToast.show(context, "已从冻结列表移除: $name", Toast.LENGTH_SHORT)
                } else {
                    addToFreezeList(pkg)
                    ru.queuejw.lumetro.utils.FloatToast.show(context, "已添加到冻结列表: $name", Toast.LENGTH_SHORT)
                }
                // 使用 adapter 引用
                adapter?.updateFreezeList(getFreezeList())
            }
        )
        
        recyclerView.adapter = adapter

        ru.queuejw.lumetro.web.WebConsoleActivity.showFloatingDialog(
            android.app.AlertDialog.Builder(activity)
                .setTitle("冻结列表管理\n(点击 切换)")
                .setView(recyclerView)
                .setNegativeButton("关闭") { _, _ -> currentActivityRef = null }
                .setOnDismissListener { currentActivityRef = null }
        )

    } catch (e: Exception) {
        Log.e(TAG, "showFreezeManagementDialog error", e)
        ru.queuejw.lumetro.utils.FloatToast.show(context, "打开失败: ${e.message}", Toast.LENGTH_SHORT)
    }
}

    fun showHiddenManagementDialog(activity: Activity) {
        try {
            currentActivityRef = WeakReference(activity)
            val hiddenList = getHiddenList()
            val pm = context.packageManager
            val appList = mutableListOf<Pair<String, String>>()
            
            val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            for (info in apps) {
                if (info.packageName == context.packageName) continue
                val name = pm.getApplicationLabel(info).toString()
                appList.add(info.packageName to name)
            }
            appList.sortBy { it.second }
            
            val items = appList.map { (pkg, name) ->
                val isHidden = hiddenList.contains(pkg)
                "${if (isHidden) "✕ " else "  "}$name"
            }.toTypedArray()
            
            ru.queuejw.lumetro.web.WebConsoleActivity.showFloatingDialog(
                android.app.AlertDialog.Builder(activity)
                    .setTitle("隐藏列表管理\n(点击切换)")
                    .setItems(items) { _, which ->
                        try {
                            val (pkg, name) = appList[which]
                            toggleHidden(pkg)
                            ru.queuejw.lumetro.utils.FloatToast.show(context, if (hiddenList.contains(pkg)) "已隐藏: $name" else "已取消隐藏: $name", Toast.LENGTH_SHORT)
                            showHiddenManagementDialog(activity)
                        } catch (e: Exception) {
                            Log.e(TAG, "Hidden management item click error", e)
                            ru.queuejw.lumetro.utils.FloatToast.show(context, "操作失败: ${e.message}", Toast.LENGTH_SHORT)
                        }
                    }
                    .setNegativeButton("关闭") { _, _ -> currentActivityRef = null }
                    .setOnDismissListener { currentActivityRef = null }
            )
                
        } catch (e: Exception) {
            Log.e(TAG, "showHiddenManagementDialog error", e)
            ru.queuejw.lumetro.utils.FloatToast.show(context, "打开失败: ${e.message}", Toast.LENGTH_SHORT)
        }
    }

    // ========== 应用列表管理 ==========

    fun refreshApps() {
    refreshJob?.cancel()
    refreshJob = coroutineScope.launch(Dispatchers.IO) {
        try {
            val apps = getCachedApps(forceRefresh = true)
            // 整体替换，避免 clear/addAll 的并发问题
            cachedApps = apps.toMutableList()
            Log.d(TAG, "Apps refreshed: ${cachedApps.size} apps")
            perfLog("Apps refreshed: ${cachedApps.size} apps")

            notifyAppsChanged()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to refresh apps", e)
            perfLog("Apps refresh FAILED: ${e.message}")
        }
    }
}

    // 统一通知 Overlay：应用列表已变化，刷新面板并同步快照
    private fun notifyAppsChanged() {
        coroutineScope.launch(Dispatchers.Main) {
            workbenchOverlayRef?.get()?.forceRefreshIcons()
        }
    }

    fun getCachedApps(): List<App> = cachedApps.toList()

    // ========== 冻结功能 ==========

    fun isAppFrozen(pkg: String): Boolean {
        return try {
            val real = FreezeManager.isActuallyFrozen(context, pkg)
            if (real != FreezeManager.isFrozen(context, pkg)) {
                FreezeManager.setFrozen(context, pkg, real)
            }
            real
        } catch (e: Exception) {
            Log.e(TAG, "isAppFrozen error", e)
            false
        }
    }

    fun freezeApp(pkg: String, callback: ((Boolean) -> Unit)? = null) {
        val sh = ShizukuHelper.getInstance()
        if (!sh.isReady()) {
            ru.queuejw.lumetro.utils.FloatToast.show(context, "Shizuku 未就绪，无法冻结", Toast.LENGTH_SHORT)
            callback?.invoke(false)
            return
        }

        coroutineScope.launch(Dispatchers.IO) {
            try {
                val success = sh.freezeApp(pkg)
                withContext(Dispatchers.Main) {
                    if (success) {
                        FreezeManager.setFrozen(context, pkg, true)
                        ru.queuejw.lumetro.utils.FloatToast.show(context, "已冻结", Toast.LENGTH_SHORT)
                    } else {
                        ru.queuejw.lumetro.utils.FloatToast.show(context, "冻结失败", Toast.LENGTH_SHORT)
                    }
                    callback?.invoke(success)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Log.e(TAG, "freezeApp error", e)
                    ru.queuejw.lumetro.utils.FloatToast.show(context, "冻结失败: ${e.message}", Toast.LENGTH_SHORT)
                    callback?.invoke(false)
                }
            }
        }
    }

    fun unfreezeApp(pkg: String, callback: ((Boolean) -> Unit)? = null) {
        val sh = ShizukuHelper.getInstance()
        if (!sh.isReady()) {
            ru.queuejw.lumetro.utils.FloatToast.show(context, "Shizuku 未就绪，无法解冻", Toast.LENGTH_SHORT)
            callback?.invoke(false)
            return
        }

        coroutineScope.launch(Dispatchers.IO) {
            try {
                val success = sh.unfreezeApp(pkg)
                withContext(Dispatchers.Main) {
                    if (success) {
                        FreezeManager.setFrozen(context, pkg, false)
                        ru.queuejw.lumetro.utils.FloatToast.show(context, "已解冻", Toast.LENGTH_SHORT)
                    } else {
                        ru.queuejw.lumetro.utils.FloatToast.show(context, "解冻失败", Toast.LENGTH_SHORT)
                    }
                    callback?.invoke(success)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Log.e(TAG, "unfreezeApp error", e)
                    ru.queuejw.lumetro.utils.FloatToast.show(context, "解冻失败: ${e.message}", Toast.LENGTH_SHORT)
                    callback?.invoke(false)
                }
            }
        }
    }

    fun toggleFreezeApp(pkg: String, callback: ((Boolean) -> Unit)? = null) {
        if (isAppFrozen(pkg)) {
            unfreezeApp(pkg, callback)
        } else {
            freezeApp(pkg, callback)
        }
    }

    /** v7.15: 老版九键「隐藏/锁定」长按 = 隐藏面板 + 显示锁定图层。 */
    fun triggerLockLayer() {
        workbenchOverlayRef?.get()?.showLockLayer()
    }

    /** v7.15: 老版九键「控制/省电」长按 = 隐藏面板 + 显示省电暗幕图层。 */
    fun triggerPowerSaveLayer() {
        workbenchOverlayRef?.get()?.showPowerSaveLayer()
    }

    fun performOneKeyFreeze() {
        val sh = ShizukuHelper.getInstance()
        if (!sh.isReady()) {
            ru.queuejw.lumetro.utils.FloatToast.show(context, "Shizuku 未就绪", Toast.LENGTH_SHORT)
            return
        }

        val list = FreezeManager.getList(context)
        if (list.isEmpty()) {
            ru.queuejw.lumetro.utils.FloatToast.show(context, "冻结列表为空", Toast.LENGTH_SHORT)
            return
        }

        coroutineScope.launch(Dispatchers.IO) {
            var count = 0
            for (pkg in list) {
                if (FreezeManager.isFrozen(context, pkg)) continue
                if (sh.freezeApp(pkg)) {
                    FreezeManager.setFrozen(context, pkg, true)
                    count++
                    delay(50)
                }
            }
            withContext(Dispatchers.Main) {
                ru.queuejw.lumetro.utils.FloatToast.show(context, "已冻结 $count 个应用", Toast.LENGTH_SHORT)
                refreshApps()
            }
        }
    }

    fun performOneKeyUnfreeze() {
        val sh = ShizukuHelper.getInstance()
        if (!sh.isReady()) {
            ru.queuejw.lumetro.utils.FloatToast.show(context, "Shizuku 未就绪", Toast.LENGTH_SHORT)
            return
        }

        val list = FreezeManager.getList(context)
        if (list.isEmpty()) {
            ru.queuejw.lumetro.utils.FloatToast.show(context, "冻结列表为空", Toast.LENGTH_SHORT)
            return
        }

        coroutineScope.launch(Dispatchers.IO) {
            var count = 0
            for (pkg in list) {
                if (!FreezeManager.isFrozen(context, pkg)) continue
                if (sh.unfreezeApp(pkg)) {
                    FreezeManager.setFrozen(context, pkg, false)
                    count++
                }
            }
            withContext(Dispatchers.Main) {
                ru.queuejw.lumetro.utils.FloatToast.show(context, "已解冻 $count 个应用", Toast.LENGTH_SHORT)
                refreshApps()
            }
        }
    }

    // ========== 黑名单管理 ==========

    fun getBlacklist(): Set<String> {
        return prefs.getStringSet("blacklist", emptySet()) ?: emptySet()
    }

    fun addToBlacklist(pkg: String) {
        val current = prefs.getStringSet("blacklist", emptySet())?.toMutableSet() ?: mutableSetOf()
        current.add(pkg)
        prefs.edit().putStringSet("blacklist", current).apply()
        Log.d(TAG, "Added to blacklist: $pkg")
    }

    fun removeFromBlacklist(pkg: String) {
        val current = prefs.getStringSet("blacklist", emptySet())?.toMutableSet() ?: mutableSetOf()
        current.remove(pkg)
        prefs.edit().putStringSet("blacklist", current).apply()
        Log.d(TAG, "Removed from blacklist: $pkg")
    }

    fun clearBlacklist() {
        prefs.edit().putStringSet("blacklist", emptySet()).apply()
        Log.d(TAG, "Blacklist cleared")
    }

    fun setBlacklist(newList: Set<String>) {
        prefs.edit().putStringSet("blacklist", newList).apply()
        Log.d(TAG, "Blacklist set: ${newList.size} items")
    }

    fun isInBlacklist(pkg: String): Boolean {
        return getBlacklist().contains(pkg)
    }

    // ========== 图标包管理 ==========

    fun getIconPackPackage(): String? {
        return prefs.getString("icon_pack_package", null)
    }

    fun setIconPackPackage(pkg: String?) {
        prefs.edit().putString("icon_pack_package", pkg).apply()
        iconLoader = IconLoader(pkg != null, pkg)
        iconCache.clear()
        workbenchOverlayRef?.get()?.forceRefreshIcons()
        Log.d(TAG, "Icon pack set to: $pkg")
    }

    fun reloadIcons() {
        val pkg = getIconPackPackage()
        iconLoader = IconLoader(pkg != null, pkg)
        iconCache.clear()
        workbenchOverlayRef?.get()?.forceRefreshIcons()
        Log.d(TAG, "Icons reloaded")
    }

    // ========== 图标包选择器 ==========

    fun showIconPackPicker(activity: Activity) {
        try {
            Log.d(TAG, "=== showIconPackPicker() 被调用 ===")
            currentActivityRef = WeakReference(activity)

            val pm = context.packageManager
            val iconPacks = mutableListOf<Pair<String, String>>()

            val intents1 = pm.queryIntentActivities(Intent("org.adw.launcher.THEMES"), PackageManager.GET_META_DATA)
            val intents2 = pm.queryIntentActivities(Intent("com.gau.go.launcherex.theme"), PackageManager.GET_META_DATA)
            val intents3 = pm.queryIntentActivities(Intent("com.novalauncher.THEME"), PackageManager.GET_META_DATA)

            Log.d(TAG, "intents1: ${intents1.size}, intents2: ${intents2.size}, intents3: ${intents3.size}")

            val allIntents = (intents1 + intents2 + intents3).distinctBy { it.activityInfo.packageName }
            iconPacks.addAll(allIntents.mapNotNull { ri ->
                try {
                    val pkg = ri.activityInfo.packageName
                    if (pkg == context.packageName) null
                    else {
                        val app = pm.getApplicationInfo(pkg, 0)
                        pkg to pm.getApplicationLabel(app).toString()
                    }
                } catch (e: Exception) {
                    null
                }
            }.distinctBy { it.first }.sortedBy { it.second })

            Log.d(TAG, "找到图标包数量: ${iconPacks.size}")

            if (iconPacks.isEmpty()) {
                ru.queuejw.lumetro.utils.FloatToast.show(context, "未找到图标包\n\n请安装第三方图标包后重试", Toast.LENGTH_LONG)
                return
            }

            val names = iconPacks.map { it.second }.toTypedArray()
            ru.queuejw.lumetro.web.WebConsoleActivity.showFloatingDialog(
                android.app.AlertDialog.Builder(activity)
                    .setTitle("选择图标包")
                    .setItems(names) { _, which ->
                        try {
                            val (pkg, name) = iconPacks[which]
                            setIconPackPackage(pkg)
                            ru.queuejw.lumetro.utils.FloatToast.show(context, "已应用: $name", Toast.LENGTH_SHORT)
                        } catch (e: Exception) {
                            Log.e(TAG, "Apply icon pack error", e)
                            ru.queuejw.lumetro.utils.FloatToast.show(context, "应用失败: ${e.message}", Toast.LENGTH_SHORT)
                        }
                    }
                    .setNegativeButton("取消") { _, _ -> currentActivityRef = null }
                    .setOnDismissListener { currentActivityRef = null }
            )

            Log.d(TAG, "=== 图标包加载完成 ===")

        } catch (e: Exception) {
            Log.e(TAG, "showIconPackPicker error", e)
            ru.queuejw.lumetro.utils.FloatToast.show(context, "加载图标包失败: ${e.message}", Toast.LENGTH_LONG)
        }
    }

    // ========== 权限检查 ==========

    fun canDrawOverlays(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else {
            true
        }
    }

    fun isAccessibilityServiceEnabled(): Boolean {
        val serviceName = "${context.packageName}/${SidebarAccessibilityService::class.java.name}"
        return try {
            val enabled = Settings.Secure.getInt(
                context.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                0
            )
            if (enabled == 1) {
                val enabledServices = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
                enabledServices?.contains(serviceName) == true
            } else false
        } catch (e: Exception) {
            Log.e(TAG, "isAccessibilityServiceEnabled error", e)
            false
        }
    }

    fun openAccessibilitySettings() {
        // v8.47: 用户手动点击仍立即打开（force=true），但与其它入口共用互斥锁，
        // 防止同帧重复拉起多个无障碍设置页。
        if (!AccessibilityRecovery.openSettingsIfNeeded(context, "workbench-open", force = true)) {
            ru.queuejw.lumetro.utils.FloatToast.show(context, "正在打开无障碍设置", Toast.LENGTH_SHORT)
        }
    }

    fun openOverlaySettings() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            }
        } catch (e: Exception) {
            Log.e(TAG, "openOverlaySettings error", e)
            ru.queuejw.lumetro.utils.FloatToast.show(context, "无法打开悬浮窗设置", Toast.LENGTH_SHORT)
        }
    }

    // ========== 扩展函数 ==========

    private fun Int.dpToPx(): Int {
        return (this * context.resources.displayMetrics.density).toInt()
    }
    
    // ========== Shizuku 权限 ==========

    fun isShizukuReady(): Boolean {
        return ShizukuHelper.getInstance().isReady()
    }

    fun checkShizukuStatus(): Boolean {
        ShizukuHelper.getInstance().checkStatus()
        return ShizukuHelper.getInstance().isReady()
    }

    // ========== 冻结列表管理 ==========

    fun getFreezeList(): List<String> {
        return FreezeManager.getList(context)
    }

    fun addToFreezeList(pkg: String) {
        FreezeManager.addToList(context, pkg)
    }

    fun removeFromFreezeList(pkg: String) {
        FreezeManager.removeFromList(context, pkg)
    }

    fun isInFreezeList(pkg: String): Boolean {
        return FreezeManager.getList(context).contains(pkg)
    }

    // ========== 隐藏名单管理 ==========

    fun getHiddenList(): List<String> {
        return FreezeManager.getHiddenList(context)
    }

    fun toggleHidden(pkg: String) {
        FreezeManager.toggleHidden(context, pkg)
    }

    fun isHidden(pkg: String): Boolean {
        return FreezeManager.getHiddenList(context).contains(pkg)
    }

    // ========== 权限检查 ==========

    fun checkAndRequestOverlayPermission(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (!Settings.canDrawOverlays(context)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                )
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            }
        }
    }

    fun checkAndRequestAccessibilityPermission() {
        if (!isAccessibilityServiceEnabled()) {
            AccessibilityRecovery.openSettingsIfNeeded(context, "workbench-request")
        }
    }

    // ========== Shizuku 授权 ==========

    fun requestShizukuPermission() {
        try {
            ShizukuHelper.getInstance().checkStatus()
            if (!ShizukuHelper.getInstance().isReady()) {
                ru.queuejw.lumetro.utils.FloatToast.show(context, "请先启动 Shizuku 并授权", Toast.LENGTH_LONG)
                try {
                    val intent = context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                    if (intent != null) {
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "requestShizukuPermission error", e)
                    ru.queuejw.lumetro.utils.FloatToast.show(context, "请手动打开 Shizuku 应用", Toast.LENGTH_LONG)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "requestShizukuPermission error", e)
            ru.queuejw.lumetro.utils.FloatToast.show(context, "Shizuku 未启动", Toast.LENGTH_SHORT)
        }
    }

    // ========== 清理 ==========

    fun cleanup() {
        perfLog("cleanup")
        try {
            context.unregisterReceiver(appInstallReceiver)
        } catch (e: Exception) {
            Log.e(TAG, "unregister app install receiver failed", e)
        }
        try {
            context.unregisterReceiver(screenStateReceiver)
        } catch (e: Exception) {
            Log.e(TAG, "unregister receiver failed", e)
        }
        try {
            currentActivityRef = null
            refreshJob?.cancel()
            refreshJob = null
            preCreateJob?.cancel()
            preCreateJob = null
            workbenchOverlayRef?.get()?.cleanup()
            workbenchOverlayRef = null
            coroutineScope.cancel()
            Log.d(TAG, "WorkbenchManager cleaned up")
        } catch (e: Exception) {
            Log.e(TAG, "Cleanup error", e)
        }
    }
    class FreezeListAdapter(
    private val context: Context,
    private val appList: List<Pair<String, String>>,
    private var freezeList: List<String>,
    private val onItemClick: (String, String, Boolean) -> Unit
) : RecyclerView.Adapter<FreezeListAdapter.ViewHolder>() {

    class ViewHolder(val container: LinearLayout, val textView: TextView) : RecyclerView.ViewHolder(container)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(24, 14, 24, 14)
            gravity = Gravity.CENTER_VERTICAL
        }
        val textView = TextView(context).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
        }
        container.addView(textView)
        return ViewHolder(container, textView)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val (pkg, name) = appList[position]
        val isInList = freezeList.contains(pkg)
        holder.textView.text = "${if (isInList) "✓ " else "  "}$name"
        holder.textView.setTextColor(if (isInList) Color.parseColor("#FF4CAF50") else Color.WHITE)
        
        holder.container.setOnClickListener {
            onItemClick(pkg, name, isInList)
        }
    }

    override fun getItemCount(): Int = appList.size

    fun updateFreezeList(newList: List<String>) {
        freezeList = newList
        notifyDataSetChanged()
    }
}
}