package ru.queuejw.lumetro.live_mobile

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import ru.queuejw.lumetro.ai.PhoneControl
import ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private typealias Reply = CompletableFuture<JSONObject>
private fun Reply.fail(reason: String) = complete(JSONObject().put("error", reason))
private fun Reply.accept(accepted: Boolean = true) = complete(JSONObject().put("accepted", accepted))

private const val OBSERVATION_DELAY_MS = 150L

/**
 * Live Mobile 控制闭环——移植自 a13n-go 的 MobileModule。
 * 与原项目一致：本地只做确定性身份/窗口/显示校验，不做业务裁决；
 * 每次输入返回 accepted_count / stopped_at，中断绝不重放。
 */
class LiveMobileController private constructor(
    private val context: Context,
) {
    companion object {
        @Volatile private var instance: LiveMobileController? = null
        fun get(context: Context): LiveMobileController =
            instance ?: synchronized(this) {
                instance ?: LiveMobileController(context.applicationContext).also { instance = it }
            }
        fun peek(): LiveMobileController? = instance
    }

    private val main = Handler(Looper.getMainLooper())
    // v8.05: OCR/识屏必须离开主线程——主线程 runBlocking 会冻结 A11y 服务与
    // WebConsoleActivity 共用的 Looper（AI 窗收不掉 + 全屏卡死 + 系统 ANR 崩溃）。
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val nodes = MobileNodes()
    private var host: AccessibilityService? = null
    private var projection: MediaProjection? = null
    private var screen: ScreenCapture? = null

    private var owner: String? = null
    private var pkg = ""
    private var paused = false
    private var frame: GestureFrame? = null
    private var observedFrame: GestureFrame? = null
    private var batchScreen = 0L
    private var revision = 0L
    private var takeover = 0L
    private var screenRevision = 0L
    private var screenSize = Point()
    private var rotation = -1
    private var completedTaps = 0
    private var pending: Reply? = null
    private var waiting: (() -> Unit)? = null
    private var wake: ((AccessibilityEvent) -> Unit)? = null

    private val displays: DisplayManager
        get() = checkNotNull(context.getSystemService(DisplayManager::class.java))
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayRemoved(id: Int) = Unit
        override fun onDisplayChanged(id: Int) {
            if (id == Display.DEFAULT_DISPLAY) updateDisplay()
        }
    }

    fun attachHost(service: AccessibilityService) {
        if (host === service) return
        host = service
        if (android.os.Build.VERSION.SDK_INT >= 33) service.setCacheEnabled(false)
        updateDisplay()
    }

    fun detachHost(service: AccessibilityService) {
        if (host === service) close()
    }

    fun onUiEvent(event: AccessibilityEvent) {
        if (!paused && pending?.isDone == false) wake?.invoke(event)
    }

    fun attachProjection(proj: MediaProjection) {
        projection = proj
        screen = ScreenCapture(proj) { close() }
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { close() }
        }, main)
    }

    fun hasProjection(): Boolean = screen != null

    private fun unlocked(): Boolean {
        val pm = context.getSystemService(PowerManager::class.java) ?: return false
        return pm.isInteractive
    }

    private fun active(): Boolean =
        unlocked() && owner != null && host != null && LiveMobileNotice.controlsEnabled(context)

    private fun checkGrant(): Boolean {
        if (active()) return true
        close()
        return false
    }

    /** 同步调用接口，供 DeviceBridge 在 IO 线程调用；所有状态迁移在主线程执行。 */
    fun call(method: String, args: JSONObject = JSONObject(), timeoutMs: Long = 50_000): JSONObject {
        val result = callAsync(method, args)
        return try {
            result.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            result.cancel(false)
            // v8.07: 超时后必须释放 pending，否则后续请求在 handle() 的
            // `pending != null` 分支被误报为 "No available Live Mobile grant"。
            main.post {
                if (pending === result) {
                    pending = null
                    wake = null
                    ExternalLogger.log("LiveMobile", "timeout cleanup method=$method", force = true)
                }
            }
            JSONObject().put("error", "Live Mobile timeout: ${e.javaClass.simpleName}")
        }
    }

    fun callAsync(method: String, args: JSONObject = JSONObject()): Reply {
        val result = Reply()
        main.post {
            if (result.isDone) return@post
            val t0 = SystemClock.uptimeMillis()
            try {
                handle(method, args, result)
            } finally {
                val cost = SystemClock.uptimeMillis() - t0
                if (cost >= 50L || method in setOf("start", "snapshot", "ocr", "open", "gesture", "taps")) {
                    ExternalLogger.log("LiveMobile",
                        "handle method=$method mainCost=${cost}ms pending=${pending != null}", force = true)
                }
            }
        }
        return result
    }

    private fun handle(method: String, args: JSONObject, result: Reply) {
        if (method == "accessibility") {
            result.complete(JSONObject().put("enabled", host != null))
            return
        }
        if (method == "status") {
            result.complete(JSONObject()
                .put("active", active())
                .put("paused", paused)
                .put("accessibility", host != null)
                .put("projection", screen != null)
                .put("owner", owner ?: ""))
            return
        }
        if (method == "permission_activity") {
            val intent = Intent(context, LiveMobilePermissionActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            result.accept(true)
            return
        }
        if (method == "accessibility_settings") {
            val service = ComponentName(context, SidebarAccessibilityService::class.java)
                .flattenToString()
            val details = Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
                .putExtra(Intent.EXTRA_COMPONENT_NAME, service)
            try {
                context.startActivity(details.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                result.accept(true)
            } catch (_: Exception) {
                try {
                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    result.accept(true)
                } catch (_: Exception) {
                    result.fail("Accessibility settings unavailable")
                }
            }
            return
        }
        val run = args.optString("run").ifBlank { "live" }
        if (method == "stop") {
            close()
            result.accept(true)
            return
        }
        if (method == "start") {
            start(run, result)
            return
        }
        if (method == "pause") {
            pause()
            result.accept(true)
            return
        }
        if (method == "resume") {
            resume()
            result.accept(true)
            return
        }
        if (owner != run || pending != null || !checkGrant()) {
            result.fail("No available Live Mobile grant for run=$run")
            return
        }
        if (method == "begin_code") {
            if (paused) result.fail("Live control unavailable. Discard this program.")
            else {
                updateDisplay()
                result.complete(JSONObject().put("takeover", takeover).put("screen_revision", screenRevision))
            }
            return
        }
        if (args.has("takeover") && (paused || args.optLong("takeover", -1) != takeover)) {
            result.complete(JSONObject().put("interrupted", true)
                .put("error", "User took over. Discard the old plan and inspect before continuing."))
            return
        }
        if (paused) {
            pending = result
            waiting = {
                if (method in setOf("snapshot", "screenshot", "list_apps")) handle(method, args, result)
                else result.fail("User took over. Discard the old action and inspect the screen again.")
            }
            return
        }
        val svc = checkNotNull(host)
        if (args.optBoolean("batch")) {
            updateDisplay()
            if (!args.has("continuation")) batchScreen = screenRevision
            if (batchScreen != screenRevision || args.optLong("program_screen", screenRevision) != screenRevision) {
                result.complete(screenChanged())
                return
            }
        }
        if (args.has("continuation") && (args.optLong("continuation") != revision ||
                observedFrame != gestureFrame(svc))) {
            result.fail("Batch interrupted. Inspect the current screen.")
            return
        }
        if (!args.has("continuation") && args.optBoolean("batch")) nodes.beginBatch()
        revision++
        val previous = if (args.has("continuation")) observedFrame else frame
        completedTaps = 0
        if (method == "list_apps") {
            val query = args.optString("query").trim()
            val offset = args.optInt("offset", 0)
            if (offset < 0) result.fail("Invalid list offset")
            else {
                val apps = context.launchableApps()
                result.complete(apps.appPage(query, offset))
            }
            return
        }
        if (method != "snapshot") frame = null
        val action = systemAction(method)
        if (action != null) {
            nodes.clear()
            if (svc.performGlobalAction(action)) {
                pending = result
                observeAfterInput(svc, result)
            } else completeObserved(svc, result, JSONObject().put("error", "Android rejected the system action"))
            return
        }
        if (method == "open") {
            if (args.has("app")) {
                val name = args.optString("app").trim()
                if (name.isEmpty() || args.has("package")) {
                    result.fail("Specify one app name or exact package")
                    return
                }
                val apps = context.launchableApps()
                val matches = apps.matchName(name)
                val match = matches.singleOrNull()
                if (match == null) result.complete(apps.lookupError(name, matches))
                else launch(svc, match.info, result)
                return
            }
            val target = args.optString("package")
            val info = launcher(target)
            if (info != null) launch(svc, info, result)
            else result.fail("No external launcher for that package")
            return
        }
        if (method == "home") {
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val target = context.packageManager.resolveActivity(home, 0)?.activityInfo?.packageName
            navigate(svc, target, result) {
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            }
            return
        }
        if (method == "return_to_lumetro") {
            nodes.clear()
            val mainIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            if (mainIntent != null) svc.startActivity(mainIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            result.accept(true)
            return
        }
        if (method == "snapshot") {
            val response = JSONObject()
            val current = observeScreen(svc, true, response)
            val observation = response.optJSONObject("observation")
            if (observation == null) result.fail("No accessibility tree. Use mobile_screenshot to inspect the screen.")
            else result.complete(current.describe(observation))
            return
        }
        val root = svc.rootInActiveWindow
        val foreground = root?.packageName?.toString()
        if (method == "gesture" || method == "taps") {
            // v8.06: 坐标手势以最近一次 snapshot / screenshot 的帧为基准，
            // 不再强制要求先截图（LIVE_MOBILE_PROMPT 与观察阶段都没有 screenshot 步骤，
            // 旧逻辑使模型输出的所有 x,y 手势必拒）。帧身份/屏幕版本严格校验，变化即停。
            val currentFrame = gestureFrame(svc)
            val base = previous ?: observedFrame
            if (base == null || base != currentFrame) {
                if (base != null && base.screenRevision != currentFrame.screenRevision) result.complete(screenChanged())
                else result.fail("Inspect the screen again before a gesture.")
                return
            }
            if (method == "taps" || args.optString("kind") in setOf("tap", "double_tap")) nodes.clearObservation()
            else nodes.clear()
            pending = result
            val beforeSig = gestureSignature(svc, base)
            if (method == "taps") {
                dispatchTaps(svc, base, args, result)
                return
            }
            MobileGesture(svc, base, {
                pending === result && !paused && !result.isDone && checkGrant() && base == gestureFrame(svc)
            }) { error ->
                if (pending === result && !paused) {
                    // v8.07: 回调丢失但 UI 已变化 → 手势已生效，按观察接受，绝不重放；
                    // UI 无变化则如实回报，由模型换用节点/文字动作。
                    val acceptedByChange = error?.contains("Gesture result timeout") == true &&
                        gestureSignature(svc, base) != beforeSig
                    if (error != null && !acceptedByChange) {
                        ExternalLogger.log("LiveMobile", "gesture rejected by callback: $error", force = true)
                        completeObserved(svc, result, JSONObject().put("error", error))
                    } else observeAfterInput(svc, result)
                }
            }.start(args)
            return
        }
        if (method == "ocr") {
            // v8.05: 复用 Lumetro 现有本地 OCR（在 IO 协程异步执行，绝不占主线程）。
            // 主线程只负责发起，完成回调直接 complete CompletableFuture；
            // 超时 8s 兜底，避免首次加载 PaddleOCR 引擎时把整个启动器进程冻住。
            val pkg = foreground
            ioScope.launch {
                val t0 = SystemClock.uptimeMillis()
                val ocr = try {
                    // 不附主线 collectClickableHints 的 N1..N60，避免与 Live Mobile
                    // 节点清单 N1..N80 命名空间冲突导致 tap N<id> 点错/被拒。
                    withTimeout(8000L) { PhoneControl.executeOcr(true, withHints = false) }
                } catch (t: Throwable) {
                    JSONObject().put("ok", false)
                        .put("error", "OCR failed: ${t.javaClass.simpleName}")
                }
                val cost = SystemClock.uptimeMillis() - t0
                val text = ocr.optString("out", "")
                ExternalLogger.log("LiveMobile",
                    "ocr done cost=${cost}ms ok=${ocr.optBoolean("ok", false)} chars=${text.length}",
                    force = true)
                if (ocr.optBoolean("ok", false) && text.isNotBlank()) {
                    result.complete(JSONObject()
                        .put("ok", true)
                        .put("ocr_text", text)
                        .put("package", pkg ?: "unknown"))
                } else {
                    result.fail(ocr.optString("error", "OCR unavailable"))
                }
            }
            return
        }
        if (method == "screenshot") {
            val capture = screen
            if (capture == null) {
                result.fail("Screen sharing unavailable. Grant projection first.")
                return
            }
            if (foreground != pkg) followLiveWindow(foreground)
            pending = result
            val before = gestureFrame(svc)
            val size = before.captureSize
            capture.capture(size, context.resources.displayMetrics.densityDpi) { jpeg ->
                if (pending !== result || paused) return@capture
                pending = null
                if (!checkGrant()) {
                    result.fail("Screen unavailable")
                    return@capture
                }
                val response = JSONObject()
                val controls = args.optBoolean("controls", true)
                val current = observeScreen(svc, controls, response)
                when {
                    jpeg == null -> response.put("error", "No screenshot. Use controls or restart projection if capture keeps failing.")
                    before != current -> response.put("error", "Screen changed during capture. Use current controls or refresh.")
                    else -> {
                        frame = current
                        current.describe(response).put("package", current.pkg ?: "unknown").put("jpeg", jpeg)
                    }
                }
                result.complete(response)
            }
            return
        }
        if (root == null || foreground == null) {
            nodes.clear()
            result.fail("No accessibility tree. Use mobile_screenshot to inspect the screen.")
            return
        }
        if (foreground != pkg) {
            nodes.clear()
            if (method != "snapshot") {
                val response = JSONObject().put("error", "Foreground changed before input")
                completeObserved(svc, result, response)
                return
            }
            if (launcher(foreground) == null) {
                result.fail("No external launcher for the foreground app")
                return
            }
            pkg = foreground
        }
        if (method == "snapshot") {
            result.complete(nodes.snapshot(root, pkg))
            return
        }
        if (args.has("continuation") && nodes.label(args) != null) nodes.snapshot(root, pkg)
        if (args.has("continuation") && (method == "tap" || method == "type" || method == "swipe") &&
            nodes.missingLabel(args)) {
            pending = result
            main.postDelayed({
                if (pending !== result || paused || result.isDone) return@postDelayed
                val current = if (checkGrant()) host?.rootInActiveWindow else null
                if (current == null || observedFrame != gestureFrame(svc, current)) {
                    pending = null
                    nodes.clear()
                    if (batchScreen != screenRevision) result.complete(screenChanged())
                    else result.fail("Batch interrupted. Inspect the current screen.")
                    return@postDelayed
                }
                nodes.snapshot(current, pkg)
                dispatchNode(svc, current, method, args, result)
            }, OBSERVATION_DELAY_MS)
            return
        }
        dispatchNode(svc, root, method, args, result)
    }

    private fun start(run: String, result: Reply) {
        if (!unlocked()) {
            result.fail("Screen is locked")
            return
        }
        val svc = host
        if (svc == null) {
            result.fail("Accessibility service not enabled for Lumetro")
            return
        }
        if (!LiveMobileNotice.ensureChannel(context)) {
            result.fail("Control notification channel is blocked")
            return
        }
        closeInternal(notify = false)
        owner = run
        paused = false
        displays.registerDisplayListener(displayListener, main)
        LiveMobileNotice.show(context, run, paused)
        // v8.05: 启动 Live Mobile 时立即收起 AI 浮层，不依赖窗口差集扫描的
        // 后续主线程轮询；避免 AI 窗残留在控制闭环上方/遮挡新前台应用。
        try { ru.queuejw.lumetro.web.WebConsoleActivity.collapseFloatIfShown() } catch (_: Throwable) {}
        ExternalLogger.log("LiveMobile", "start run=$run", force = true)
        try {
            if (svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)) {
                result.complete(JSONObject().put("accepted", true).put("run", run).put("home", true))
            } else {
                result.complete(JSONObject().put("accepted", true).put("run", run).put("home", false))
            }
        } catch (_: SecurityException) {
            result.complete(JSONObject().put("accepted", true).put("run", run).put("home", false))
        }
    }

    private fun observeScreen(svc: AccessibilityService, controls: Boolean, response: JSONObject): GestureFrame {
        val root = svc.rootInActiveWindow
        val current = gestureFrame(svc, root)
        if (current.pkg != pkg) followLiveWindow(current.pkg)
        observedFrame = current
        nodes.clear()
        if (controls && root != null && current.pkg != null) {
            response.put("observation", nodes.snapshot(root, current.pkg, current))
        }
        return current
    }

    private fun dispatchNode(
        svc: AccessibilityService, root: AccessibilityNodeInfo,
        method: String, args: JSONObject, result: Reply,
    ) {
        val current = if (active() && !paused && !result.isDone) svc.rootInActiveWindow else null
        if (current == null || current.packageName != pkg || current.windowId != root.windowId) {
            pending = null
            nodes.clear()
            result.fail("Window changed before input. Inspect the screen again.")
            return
        }
        val started = SystemClock.uptimeMillis()
        val outcome = if (method == "back") {
            nodes.clear()
            if (svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)) NodeOutcome.ACCEPTED
            else NodeOutcome.REJECTED
        } else nodes.perform(current, method, args)
        pending = result
        when (outcome) {
            NodeOutcome.ACCEPTED -> observeAfterInput(svc, result, method = method, started = started)
            NodeOutcome.TEXT_APPLIED -> completeObserved(svc, result, JSONObject().put("accepted", true))
            NodeOutcome.REJECTED -> completeObserved(svc, result, JSONObject().put("accepted", false))
            null -> {
                val reason = when {
                    args.has("continuation") && args.has("node") && nodes.label(args) == null ->
                        "Original control changed or unavailable. Verify the current page before continuing."
                    method == "swipe" -> "No valid scroll target. Use a coordinate swipe from a fresh screenshot."
                    method == "type" -> "No valid editable target. Check focus. For the focused field, omit node."
                    else -> "No unique actionable target. Check the latest controls or use x,y from a fresh screenshot."
                }
                completeObserved(svc, result, JSONObject().put("error", reason))
            }
        }
    }

    private fun dispatchTaps(svc: AccessibilityService, initial: GestureFrame, args: JSONObject, result: Reply) {
        val points = args.optJSONArray("points")
        val interval = args.optLong("interval_ms")
        if (points == null || points.length() !in 2..32 || interval !in 1L..1000L || initial.window == null) {
            pending = null
            result.fail("Invalid tap sequence or missing window")
            return
        }
        var firstStart = 0L
        fun current() = pending === result && !paused && !result.isDone && active() && initial == gestureFrame(svc)
        fun stopTaps(error: String = "Tap sequence interrupted. Inspect the screen before continuing.") {
            completeObserved(svc, result, JSONObject().put("accepted_count", completedTaps).put("error", error))
        }
        fun next() {
            if (pending !== result || paused || result.isDone) return
            if (!checkGrant()) return
            if (initial != gestureFrame(svc)) return stopTaps()
            val point = points.optJSONObject(completedTaps) ?: return stopTaps()
            val start = SystemClock.uptimeMillis()
            if (completedTaps == 0) firstStart = start
            MobileGesture(svc, initial, ::current) { error ->
                if (pending !== result || paused || result.isDone) return@MobileGesture
                if (!active()) return@MobileGesture close()
                if (error != null) return@MobileGesture stopTaps(error)
                completedTaps++
                if (completedTaps == points.length()) {
                    observeAfterInput(svc, result, JSONObject().put("accepted", true).put("tap_span_ms", start - firstStart))
                } else main.postAtTime(::next, start + interval)
            }.start(point.put("kind", "tap"), tapDuration = minOf(5L, interval))
        }
        next()
    }

    private fun observeAfterInput(
        svc: AccessibilityService, result: Reply,
        response: JSONObject = JSONObject().put("accepted", true),
        method: String = "", started: Long = SystemClock.uptimeMillis(),
    ) {
        val finish = Runnable {
            if (pending !== result || paused || result.isDone) return@Runnable
            if (active()) completeObserved(svc, result, response)
            else close()
        }
        wake = { event ->
            val relevant = when (event.eventType) {
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> true
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> method == "type"
                AccessibilityEvent.TYPE_VIEW_FOCUSED, AccessibilityEvent.TYPE_VIEW_SELECTED -> method == "tap"
                else -> false
            }
            if (relevant && event.eventTime >= started && event.packageName == pkg &&
                svc.rootInActiveWindow?.windowId == event.windowId) {
                main.removeCallbacks(finish)
                finish.run()
            }
        }
        main.postDelayed(finish, OBSERVATION_DELAY_MS)
    }

    private fun completeObserved(svc: AccessibilityService, result: Reply, response: JSONObject) {
        wake = null
        val current = gestureFrame(svc)
        if (batchScreen != current.screenRevision) screenChanged(response)
        if (current.pkg != pkg) followLiveWindow(current.pkg)
        else if (response.optBoolean("accepted") && !response.has("screen_changed")) {
            if (current != observedFrame) nodes.clear()
            observedFrame = current
            response.put("continuation", revision)
        }
        pending = null
        result.complete(response)
    }

    private fun screenChanged(response: JSONObject = JSONObject()) = response
        .put("screen_changed", true).put("error", "Display changed. Replan using the new screenshot.")

    @Suppress("DEPRECATION")
    private fun updateDisplay() {
        val display = displays.getDisplay(Display.DEFAULT_DISPLAY) ?: return
        val size = Point().also(display::getRealSize)
        val angle = display.rotation
        if (size != screenSize || angle != rotation) {
            screenSize = size
            rotation = angle
            screenRevision++
            nodes.clear()
        }
    }

    private fun gestureFrame(svc: AccessibilityService, root: AccessibilityNodeInfo? = svc.rootInActiveWindow): GestureFrame {
        updateDisplay()
        return GestureFrame(root?.packageName?.toString(), root?.windowId,
            Rect(0, 0, screenSize.x, screenSize.y), rotation, screenRevision)
    }

    /** 轻量 UI 签名：回调丢失时用于判定手势是否已经改变屏幕，避免误判与重放。 */
    private fun gestureSignature(svc: AccessibilityService, frame: GestureFrame): String {
        val root = svc.rootInActiveWindow ?: return "null"
        val sb = StringBuilder("${frame.pkg}|${frame.window}|${frame.screenRevision}|${root.windowId}|${root.packageName}")
        val queue = ArrayList<AccessibilityNodeInfo>()
        val rect = Rect()
        queue.add(root)
        var i = 0
        while (i < queue.size && queue.size < 200) {
            val n = queue[i++]
            n.getBoundsInScreen(rect)
            sb.append('|').append(n.className).append(':').append(n.text)
                .append(':').append(n.contentDescription).append(':').append(rect)
                .append(':').append(n.isClickable).append(':').append(n.isFocused)
                .append(':').append(n.isSelected).append(':').append(n.isChecked)
            val count = n.childCount
            for (c in 0 until count) {
                n.getChild(c)?.let { queue.add(it) }
                if (queue.size >= 200) break
            }
        }
        return sb.toString()
    }

    private fun followLiveWindow(foreground: String?) {
        nodes.clear()
        pkg = foreground.orEmpty()
    }

    fun pause() {
        if (paused || !active()) return
        paused = true
        takeover++
        wake = null
        revision++
        frame = null
        screen?.cancel()
        nodes.clear()
        pending?.let { reply ->
            val interrupted = JSONObject().put("interrupted", true)
                .put("error", "User took over. Discard the old plan and inspect before continuing.")
                .put("accepted_count", completedTaps)
            waiting = { reply.complete(interrupted) }
        }
        owner?.let { LiveMobileNotice.show(context, it, true) }
    }

    fun resume() {
        if (!paused || !checkGrant() || pending?.isDone == true) return
        paused = false
        owner?.let { LiveMobileNotice.show(context, it, false) }
        val next = waiting
        waiting = null
        pending = null
        next?.invoke()
    }

    private fun launcher(target: String): ActivityInfo? {
        if (target.isBlank() || target == context.packageName) return null
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(target)
        return context.packageManager.resolveActivity(intent, 0)?.activityInfo
            ?.takeIf { it.exported && it.packageName == target }
    }

    private fun launch(svc: AccessibilityService, info: ActivityInfo, result: Reply) {
        val target = info.packageName
        val intent = Intent.makeMainActivity(ComponentName(target, info.name))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        navigate(svc, target, result) { svc.startActivity(intent); true }
    }

    private fun navigate(svc: AccessibilityService, target: String?, result: Reply, start: () -> Boolean) {
        nodes.clear()
        pending = result
        fun failed(reason: String) {
            pending = null
            completeObserved(svc, result, JSONObject().put("error", reason))
        }
        try {
            if (!start()) { failed("Android rejected the navigation request"); return }
        } catch (_: Exception) { failed("App unavailable"); return }
        val deadline = SystemClock.uptimeMillis() + 4000
        var missingSince: Long? = null
        fun verify(poll: Boolean = true) {
            if (pending !== result || paused || result.isDone) return
            if (!active()) { close(); return }
            val foreground = svc.rootInActiveWindow?.packageName?.toString()
            val now = SystemClock.uptimeMillis()
            missingSince = if (foreground == null) missingSince ?: now else null
            when {
                target != null && foreground == target -> {
                    pending = null
                    pkg = target
                    completeObserved(svc, result, JSONObject()
                        .put("accepted", true).put("package", target).put("mode", "control"))
                }
                missingSince?.let { now - it >= 600 } == true -> failed(
                    "No accessible foreground. Launch unverified. Inspect the screenshot before continuing.")
                now >= deadline -> failed(
                    "Could not verify ${target ?: "Home"} in the foreground. Inspect the actual foreground.")
                poll -> main.postDelayed({ verify() }, OBSERVATION_DELAY_MS)
            }
        }
        wake = { event ->
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && event.packageName == target)
                verify(poll = false)
        }
        verify()
    }

    fun close() = closeInternal(notify = true)

    private fun closeInternal(notify: Boolean) {
        main.removeCallbacksAndMessages(null)
        if (owner != null && notify) LiveMobileNotice.cancel(context)
        owner = null
        frame = null
        pkg = ""
        paused = false
        if (host != null) {
            try { displays.unregisterDisplayListener(displayListener) } catch (_: Exception) {}
        }
        wake = null
        waiting = null
        nodes.clear()
        screen?.close()
        screen = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        pending?.complete(JSONObject().put("error", "Sharing stopped or declined")
            .put("accepted_count", completedTaps))
        completedTaps = 0
        pending = null
    }
}
