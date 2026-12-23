package ru.queuejw.lumetro.web

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.roundToInt

import ru.queuejw.lumetro.ai.AiConsoleClient
import ru.queuejw.lumetro.components.freeform.WorkbenchManager
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger

/**
 * v3.2.24 —— 竖屏 AI 窗的 WebView 镶嵌版。
 *
 * 背景：原生一比一复刻的 [ru.queuejw.lumetro.ai.NativeAiChatWindow] 维护成本极高
 * （手写 topbar/抽屉/Markdown/主题/键盘，任何 Web 端调整都要原生同步）。本类把
 * "对话 UI" 直接换成 WebView 加载本机完整 Web 端（127.0.0.1:8123），天然一比一：
 * 汉堡抽屉、搜索图标、会话管理、日夜间、模式开关全部是 Web 端原生实现，不再复刻。
 *
 * 窗口骨架 100% 照搬已验证的 NativeAiChatWindow：
 *  - TYPE_APPLICATION_OVERLAY 独立浮窗，boundsProvider 实时定位（工作台参数）
 *  - global layout + 轮询双保险压缩窗口高度回避键盘（SOFT_INPUT_ADJUST_NOTHING）
 *  - 外部触摸/返回键/工作台主动调用主动收起（activeRef/hideActive）
 *  - 横屏不用本类，仍是九键面板；本类仅竖屏 useAiWindow=true 时使用。
 *
 * 桥接（CXNative）只实现 Web 端对话运行态所需的最小集合，全部复用已验证的
 * AiConsoleClient：aiLog/aiJob 驱动悬浮日志层与紧急刹车；新增 aiAppQuery 把输入框
 * 拼音字母回传原生做 T9 应用匹配。confirm/文件选择/分享在 Service context 下安全降级。
 */
@SuppressLint("ViewConstructor")
class WebAiChatWindow(
    private val ctx: Context,
    private val windowBounds: Rect? = null,
    private val boundsProvider: (() -> Rect)? = null,
    private val onAppQuery: ((String) -> Unit)? = null,
    private val onClose: (() -> Unit)? = null,
) : FrameLayout(ctx) {

    companion object {
        private var activeRef: java.lang.ref.WeakReference<WebAiChatWindow>? = null

        /** 工作台/手势条等外部操作时调用：只要 AI 窗可见就收起 */
        @JvmStatic
        fun hideActive() {
            val w = activeRef?.get() ?: return
            if (w.isVisible()) {
                w.dismissKeyboard()
                w.hide()
                w.onClose?.invoke()
            }
        }

        /**
         * v6.44（反馈包 FILE_1797650487474 最后一个 bili 任务实证）：设备控制任务结束后，
         * AI 用 shell input tap/key 操作外部 app（本例 do_openapp 重启 bili 抢前台焦点），
         * 系统窗口焦点/IME 会话被挂到外部 app 窗口；任务结束前端 autoArchiveAndClear 只清
         * chatLog、不恢复 IME，native focusInputBox 也只在 show/onPageFinished 调用——结果
         * 用户点 WebView 里的 #prompt 时 showSoftInput 被系统静默忽略，键盘弹不出；切到微信
         * 或快捷页再回来，窗口焦点重新分配、IME 会话重建才恢复。
         * 这里在任务结束的确切时刻主动重置 IME 会话（hide→重新聚焦 #prompt→延时 show），
         * 等价于用户"切 app 恢复"的效果但自动化。纯 native/WebView 层，不碰任何发给模型的
         * 字节（codexd.py/system 前缀/五符号零改动）→ 缓存命中率零影响。
         */
        @JvmStatic
        fun onTaskFinished() {
            val w = activeRef?.get() ?: return
            if (!w.isVisible() || !w.windowAdded) return
            w.restoreImeAfterTask()
        }

        private const val TAG = "WebAI"
    }

    private val handler = Handler(Looper.getMainLooper())
    private fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).roundToInt()

    private lateinit var web: WebView

    // ---- 窗口管理（照搬 NativeAiChatWindow）----
    private var windowManager: WindowManager? = null
    private var windowAdded = false
    private var activeBounds: Rect? = null
    private var imeWatcher: ViewTreeObserver.OnGlobalLayoutListener? = null
    private var imePoll: Runnable? = null
    private var keyboardOpen = false
    private var appliedImeHeight = 0
    private var fullWindowHeight = 0

    // ---- 后端就绪轮询 ----
    private var bootAttempt = 0
    private var bootStarted = false
    private var destroyed = false
    private var loadedOnce = false
    /** 页面就绪前的可见遮罩：确保点搜索键立即有反馈，非白屏等待。 */
    private lateinit var loadingView: android.widget.TextView

    private fun log(msg: String) {
        runCatching { ExternalLogger.log(TAG, msg) }
    }

    init {
        isClickable = true
        setBackgroundColor(Color.WHITE)
        visibility = GONE
        // 关键修复：绝不在构造期创建 WebView。
        // 本类在 AppListPanel.createView() 里构造，而后者在 Dispatchers.IO 后台线程预创建；
        // 后台线程 + application context 创建 WebView 会在部分 ROM（如 vivo A16）抛异常，
        // 导致整个面板预创建失败 → panel=null → 点搜索键空操作（日志里连 [WebAI] 都没有）。
        // 构造期只建轻量占位，WebView 延迟到 show() 在主线程创建。
        buildShell()
    }

    /** 构造期轻量壳：只有加载遮罩，不含 WebView。 */
    private fun buildShell() {
        loadingView = android.widget.TextView(ctx).apply {
            text = "AI 对话启动中…"
            textSize = 15f
            setTextColor(Color.parseColor("#61666B"))
            gravity = Gravity.CENTER
            setBackgroundColor(Color.WHITE)
        }
        addView(loadingView, LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private var webBuilt = false

    /** 在主线程首次创建 WebView。失败时返回 false，show() 会给出可见错误。 */
    private fun ensureWeb(): Boolean {
        if (webBuilt) return true
        return try {
            // 优先用 service context（overlayContext），它比 application context 更适合 WebView；
            // 再包一层主题，规避纯 Application context 的渲染/输入法问题。
            val base = ctx
            val webCtx = android.view.ContextThemeWrapper(base, android.R.style.Theme_Material_Light)
            web = WebView(webCtx).apply { setBackgroundColor(Color.WHITE) }
            configureWeb(web)
            addView(web, 0, LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            webBuilt = true
            log("ensureWeb OK ctx=${base.javaClass.simpleName}")
            true
        } catch (t: Throwable) {
            log("ensureWeb FAILED: ${t.message}")
            false
        }
    }

    private fun configureWeb(w: WebView) {
        val s = w.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true       // localStorage(session id) 必须
        s.databaseEnabled = true
        s.loadWithOverviewMode = true
        s.useWideViewPort = true
        s.cacheMode = WebSettings.LOAD_NO_CACHE
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        // 让 WebView 输入框可聚焦、可弹 IME
        s.javaScriptCanOpenWindowsAutomatically = false
        w.addJavascriptInterface(WebBridge(), "CXNative")
        // v6.21: 手机控制桥——浮窗里的页面同样调 window.CXPhoneBridge.*，补注入。
        runCatching { w.addJavascriptInterface(PhoneBridge(ctx.applicationContext), "CXPhoneBridge") }
        w.setWebViewClient(object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                val u = runCatching { Uri.parse(url) }.getOrNull()
                if (u != null && (u.scheme == "http" || u.scheme == "https")) {
                    val host = u.host
                    val port = if (u.port > 0) u.port else if (u.scheme == "https") 443 else 80
                    if (host == "127.0.0.1" && port == 8123) return false
                    // 其它外链交给系统浏览器（Service context 需 NEW_TASK）
                    runCatching {
                        val i = Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        ctx.applicationContext.startActivity(i)
                    }
                    return true
                }
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                log("onPageFinished url=${url?.take(40)}")
                // 页面就绪：收起"启动中"遮罩，显示真正对话界面
                loadingView.visibility = View.GONE
                // 页面把 ?token= 从地址栏抹掉；同源再注入拼音回传钩子（幂等）
                injectAppQueryHook()
                focusInputBox()
            }
        })
        w.setWebChromeClient(object : WebChromeClient() {
            // Service context 弹不了原生 dialog。破坏性操作默认取消（安全），
            // 需要执行时用户可从侧栏「Web 端（局域网）」进全屏 Web 端操作。
            override fun onJsAlert(
                view: WebView?, url: String?, message: String?, result: android.webkit.JsResult?
            ): Boolean {
                toast("提示：$message")
                result?.confirm()
                return true
            }

            override fun onJsConfirm(
                view: WebView?, url: String?, message: String?, result: android.webkit.JsResult?
            ): Boolean {
                // 浮窗内一律取消破坏性确认，避免误删；提示去全屏 Web 端。
                toast("该操作请在「Web 端」中确认")
                result?.cancel()
                return true
            }

            override fun onShowFileChooser(
                view: WebView?, cb: ValueCallback<Array<Uri>>?, params: FileChooserParams?
            ): Boolean {
                cb?.onReceiveValue(null)
                toast("上传附件请从侧栏「Web 端」进入")
                return true
            }
        })
    }

    private fun toast(msg: String) {
        handler.post { ru.queuejw.lumetro.utils.FloatToast.show(ctx.applicationContext, msg, Toast.LENGTH_SHORT) }
    }

    /**
     * 注入运行时钩子（幂等，不改前端文件）：
     *  1) 拼音回传：监听 #prompt 的 composition，把纯字母串回传原生做 T9 匹配；
     *  2) PIN 兜底出口：若 PIN 弹窗出现（cxkey 通道失效等极端情况），
     *     在弹窗里插入「打开控制台」按钮，走原生前台 Activity 进入全屏 Web（那里能看到 PIN）。
     */
    private fun injectAppQueryHook() {
        val js = """
            (function(){
              if (window.__cxAppQueryHook) return;
              window.__cxAppQueryHook = true;
              // --- 1) 拼音回传 ---
              var el = document.getElementById('prompt');
              if (el){
                function push(){
                  try{
                    if (!window.CXNative || typeof CXNative.aiAppQuery!=='function') return;
                    var v = el.value || '';
                    var m = v.match(/[A-Za-z]+$/);
                    CXNative.aiAppQuery(m ? m[0].toLowerCase() : '');
                  }catch(e){}
                }
                el.addEventListener('compositionupdate', push);
                el.addEventListener('input', push);
                el.addEventListener('compositionend', function(){ setTimeout(push, 0); });
                el.addEventListener('blur', function(){ try{ if(window.CXNative&&CXNative.aiAppQuery) CXNative.aiAppQuery(''); }catch(e){} });
              }
              // --- 2) PIN 弹窗兜底出口：仅原生浮窗(CXNative)环境注入 ---
              function addPinExit(){
                try{
                  if (!window.CXNative || typeof CXNative.openConsole!=='function') return;
                  var box = document.getElementById('pinBox');
                  if (!box || box.querySelector('.cxConsoleBtn')) return;
                  var b = document.createElement('button');
                  b.className = 'cxConsoleBtn';
                  b.textContent = '打开控制台查看 PIN';
                  b.style.marginTop='12px'; b.style.background='transparent';
                  b.style.color='var(--brand, #4a7dff)'; b.style.border='1px solid var(--border-l2, #ccc)';
                  b.style.height='40px'; b.style.borderRadius='20px'; b.style.width='100%';
                  b.onclick = function(){ try{ CXNative.openConsole(); }catch(e){} };
                  var card = box.querySelector('.card') || box;
                  card.appendChild(b);
                }catch(e){}
              }
              addPinExit();
              var obs = new MutationObserver(addPinExit);
              obs.observe(document.documentElement, {attributes:true, subtree:true, childList:true, attributeFilter:['class']});
            })();
        """.trimIndent()
        runCatching { web.evaluateJavascript(js, null) }
    }

    /** 精简 JS 桥接：复用已验证的 AiConsoleClient，不改变任何缓存/system 前缀逻辑。 */
    private inner class WebBridge {
        @JavascriptInterface
        fun aiLog(phase: String?, label: String?, detail: String?) {
            runCatching {
                AiConsoleClient.pushWebLog(
                    phase ?: "", label ?: "", detail ?: "")
            }
        }

        @JavascriptInterface
        fun aiJob(job: String?) {
            runCatching { AiConsoleClient.setWebJob(job ?: "") }
        }

        @JavascriptInterface
        fun aiAppQuery(q: String?) {
            val letters = q ?: ""
            handler.post { onAppQuery?.invoke(letters) }
        }

        @JavascriptInterface
        fun batteryState(): String = "unsupported"

        @JavascriptInterface
        fun requestBattery() { /* 浮窗不支持，避免打断对话 */ }

        @JavascriptInterface
        fun doStop() {
            handler.post { runCatching { WebConsoleActivity.emergencyStop() } }
        }

        @JavascriptInterface
        fun exitWeb() {
            handler.post { hideActive() }
        }

        /** PIN 兜底出口：收起浮窗，以前台 Activity 打开全屏 Web 端（那里能看到 PIN 并登录）。 */
        @JavascriptInterface
        fun openConsole() {
            handler.post {
                runCatching {
                    hideActive()
                    val i = android.content.Intent(ctx.applicationContext, WebConsoleActivity::class.java)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.applicationContext.startActivity(i)
                }.onFailure { log("openConsole failed: ${it.message}") }
            }
        }

        @JavascriptInterface
        fun allowBoxOrigin(url: String?) { /* 浮窗不需要盒子 iframe */ }

        @JavascriptInterface
        fun openBoxConsole(url: String?) { toast("盒子控制台请从全屏 Web 端进入") }

        @JavascriptInterface
        fun shareText(text: String?) {
            handler.post {
                runCatching {
                    val i = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, text ?: "")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    ctx.applicationContext.startActivity(Intent.createChooser(i, "分享"))
                }
            }
        }

        @JavascriptInterface
        fun shareBundle(text: String?) { shareText(text) }
    }

    fun isVisible(): Boolean = visibility == View.VISIBLE

    fun show() {
        log("show() bounds=${activeBounds} loadedOnce=$loadedOnce destroyed=$destroyed webBuilt=$webBuilt")
        if (!ensureWeb()) {
            // WebView 创建失败：弹一个可见的独立错误窗，而不是静默无反应
            loadingView.text = "AI 窗初始化失败\n请从侧栏「Web 端」使用完整对话"
            activeBounds = runCatching { boundsProvider?.invoke() }.getOrNull() ?: windowBounds
            addStandaloneWindow()
            visibility = View.VISIBLE
            return
        }
        activeBounds = runCatching { boundsProvider?.invoke() }.getOrNull() ?: windowBounds
        addStandaloneWindow()
        visibility = View.VISIBLE
        if (activeRef?.get() !== this) activeRef = java.lang.ref.WeakReference(this)
        startImePolling()
        // 后端就绪后加载一次；后续复用同一 WebView 不再重复加载
        if (!loadedOnce) {
            startBackendAndLoad(0)
        } else {
            // 已加载过但页面空白（如首次超时）时重试，避免永久白屏
            web.evaluateJavascript("document.getElementById('prompt')?1:0") { r ->
                if (r == "0") {
                    log("page blank on re-show, reload")
                    reloadCurrentBackend()
                }
            }
            focusInputBox()
        }
    }

    /**
     * 用本机私有凭证重新加载（不重新轮询启动）。
     * 优先 cxkey（launch_key，可复用强凭证，专为无法输 PIN 的启动器设计，永不弹 PIN）；
     * 没有再回退一次性 token。
     */
    private fun reloadCurrentBackend() {
        runCatching {
            BackendService.readState(BackendService.stateFile(ctx)) { state ->
                val key = BackendService.extract(state, "launch_key")
                val token = BackendService.extract(state, "token")
                val cred = if (!key.isNullOrEmpty()) "cxkey=$key"
                           else if (!token.isNullOrEmpty()) "token=$token"
                           else null
                if (cred != null) {
                    val url = "http://127.0.0.1:8123/?$cred"
                    handler.post { if (!destroyed) web.loadUrl(url) }
                }
            }
        }
    }

    fun hide() {
        stopImePolling()
        removeStandaloneWindow()
        visibility = View.GONE
        if (activeRef?.get() === this) activeRef = null
    }

    fun release() {
        hide()
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        runCatching { web.destroy() }
    }

    /** 启动内置后端 → 轮询 state.json 拿 token → 加载 127.0.0.1:8123 */
    private fun startBackendAndLoad(attempt: Int) {
        if (destroyed || loadedOnce) return
        if (!bootStarted) {
            bootStarted = true
            // 关键修复（历史踩坑）：Android 8+ 禁止后台应用 startService。无障碍 Service
            // 没有可见 Activity、不是前台服务，直接 startService 会被系统拦截，后端永远起不来。
            // 改走透明中转 Activity，借它的前台 context 启动后端（已验证路径），瞬间 finish。
            val ok = runCatching {
                val i = android.content.Intent(ctx, BackendBootActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(i)
            }.onFailure { log("boot activity launch failed: ${it.message}") }.isSuccess
            if (!ok) {
                // 中转失败兜底：仍尝试直接启动（部分 ROM 无障碍进程被视为前台，可能放行）
                runCatching { BackendService.start(ctx.applicationContext) }
                    .onFailure { log("fallback backend start failed: ${it.message}") }
            } else {
                log("boot via BackendBootActivity (foreground context)")
            }
        }
        runCatching {
            BackendService.readState(BackendService.stateFile(ctx)) { state ->
                // 本机私有通道：cxkey（launch_key）可复用、不弹 PIN，是启动器/浮窗的正解；
                // token 是一次性的，被全屏 Web 端消费后浮窗会 401 弹 PIN —— 优先 cxkey。
                val key = BackendService.extract(state, "launch_key")
                val token = BackendService.extract(state, "token")
                val cred = if (!key.isNullOrEmpty()) "cxkey=$key"
                           else if (!token.isNullOrEmpty()) "token=$token"
                           else null
                if (cred != null) {
                    loadedOnce = true
                    val url = "http://127.0.0.1:8123/?$cred"
                    handler.post {
                        if (!destroyed) {
                            log("loadUrl local backend via ${cred.substringBefore('=')} (len=${url.length})")
                            web.loadUrl(url)
                        }
                    }
                } else if (attempt < 140 && !destroyed) {
                    if (attempt % 20 == 0) log("waiting backend cred attempt=$attempt stateLen=${state?.length}")
                    handler.postDelayed({ startBackendAndLoad(attempt + 1) }, 500)
                } else {
                    log("backend boot TIMEOUT")
                    handler.post {
                        toast("AI 后端启动超时，请稍后重试")
                        loadingView.text = "AI 后端启动超时\n请从侧栏「Web 端」启动后再试"
                    }
                }
            }
        }.onFailure {
            log("readState failed: ${it.message}")
            if (attempt < 140 && !destroyed) handler.postDelayed({ startBackendAndLoad(attempt + 1) }, 500)
        }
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
        // 只带 FLAG_LAYOUT_IN_SCREEN：不加 NOT_TOUCH_MODAL/WATCH_OUTSIDE_TOUCH，
        // 否则 IME 焦点被底层抢走（NativeAiChatWindow 已实测）。外部隐藏由工作台主动调 hideActive。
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
        val added = runCatching { wm.addView(this, lp) }
        windowAdded = added.isSuccess
        log("addView type=$type b=$b w=${lp.width} h=${lp.height} ok=${added.isSuccess} err=${added.exceptionOrNull()?.message}")
        attachImeWatcher()
    }

    private fun removeStandaloneWindow() {
        dismissKeyboard()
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
    }

    private fun focusInputBox() {
        // WebView 输入框聚焦由页面点击触发；这里只请求 WebView 自身焦点，避免抢 IME。
        if (!isAttachedToWindow || visibility != VISIBLE) return
        runCatching {
            web.requestFocus()
            web.evaluateJavascript(
                "(function(){var e=document.getElementById('prompt');" +
                    "if(e){e.focus();}})();", null)
        }
    }

    private fun dismissKeyboard() {
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE)
            as? android.view.inputmethod.InputMethodManager ?: return
        val token = windowToken
        if (token != null) imm.hideSoftInputFromWindow(token, 0)
    }

    /** v6.44: 任务结束后重建 IME 会话。见 companion.onTaskFinished 注释。
     *  先 hide 掉可能仍绑在外部 app 的旧会话，再让 WebView/#prompt 重新聚焦，
     *  分两次延时强制 showSoftInput（vivo/部分 ROM 第一次常被静默忽略）。
     *  若用户此刻已主动离开（窗口不可见/未挂载），直接跳过，不打扰。 */
    private fun restoreImeAfterTask() {
        // finishFromResult 可能来自 SSE 后台线程，全部 WebView/IME 操作串行到主线程。
        handler.post {
            val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE)
                as? android.view.inputmethod.InputMethodManager ?: return@post
            runCatching {
                // 1) 解除旧会话（外部 app 窗口可能还占着 IME）
                val tok = windowToken
                if (tok != null) imm.hideSoftInputFromWindow(tok, 0)
                // 2) 让 WebView + #prompt 重新拿焦点
                web.requestFocus()
                web.evaluateJavascript(
                    "(function(){var e=document.getElementById('prompt');if(e){e.focus();}})();", null)
            }
            fun grabIme() {
                if (!isAttachedToWindow || visibility != VISIBLE) return
                runCatching {
                    web.requestFocus()
                    if (!imm.showSoftInput(web, 0)) {
                        imm.showSoftInput(web, android.view.inputmethod.InputMethodManager.SHOW_FORCED)
                    }
                }
            }
            handler.postDelayed({ grabIme() }, 120)
            handler.postDelayed({ grabIme() }, 400)
            log("restoreImeAfterTask: hide+refocus+show scheduled")
        }
    }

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
                PowerBaseline.get().incImeTick() // 耗电基线：IME 布局轮询计数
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
     * 依据可见区把窗口压到键盘上沿。必须用真实屏幕高度检测键盘（不能用窗口自身高度）。
     * WebView 内部会随窗口高度变化重新布局，输入框随之露出。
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
        val targetH = if (open) (frame.bottom - windowTop).coerceAtLeast(dp(180)) else normalH
        if (open == keyboardOpen && abs(targetH - appliedImeHeight) < dp(12)) return
        keyboardOpen = open
        appliedImeHeight = targetH
        lp.height = targetH
        runCatching { wm.updateViewLayout(this, lp) }
        log("键盘 open=$open ime=${ime}px → lp.height=${targetH}px")
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            dismissKeyboard()
            hide()
            onClose?.invoke()
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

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
