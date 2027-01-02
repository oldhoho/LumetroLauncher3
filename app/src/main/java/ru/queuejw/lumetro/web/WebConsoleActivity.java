package ru.queuejw.lumetro.web;

import ru.queuejw.lumetro.R;
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger;
import ru.queuejw.lumetro.components.core.ai.KeyboardVoiceBubble;
import ru.queuejw.lumetro.components.core.ai.AiSpeaker;
import ru.queuejw.lumetro.components.core.ai.DriveModeController;
import ru.queuejw.lumetro.components.core.ai.TtsSettingsSheet;
import ru.queuejw.lumetro.ai.AiConsoleClient;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.JsResult;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Collections;
import java.util.Set;

public class WebConsoleActivity extends Activity {
    /**
     * v7.03: API 配置等密码框（HTML type=password）会被 WebView 上报为
     * TYPE_TEXT_VARIATION_WEB_PASSWORD，国产输入法据此切「安全键盘」并禁剪贴板粘贴。
     * 这里只把上报给 IME 的 inputType 变体改成普通文本（保留 TYPE_CLASS_TEXT），
     * HTML 层仍是 password 掩码显示、不回显明文；不动前端/后端/缓存红线。
     */
    public static class PasteFriendlyWebView extends WebView {
        public PasteFriendlyWebView(Context context) {
            super(context);
        }

        @Override
        public android.view.inputmethod.InputConnection onCreateInputConnection(android.view.inputmethod.EditorInfo outAttrs) {
            android.view.inputmethod.InputConnection ic = super.onCreateInputConnection(outAttrs);
            if (outAttrs != null) {
                int variation = outAttrs.inputType & android.text.InputType.TYPE_MASK_VARIATION;
                if (variation == android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                        || variation == android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                        || variation == android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD) {
                    outAttrs.inputType = (outAttrs.inputType & ~android.text.InputType.TYPE_MASK_VARIATION)
                            | android.text.InputType.TYPE_TEXT_VARIATION_NORMAL;
                }
            }
            return ic;
        }
    }

    // v131/v8.42: 仅允许 loopback 与用户配置后端注册为 box console origin，
    // 不再接受任意公网域名（P0-3 JS Bridge 特权外溢）。
    private final Set<String> boxOrigins = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private final Map<WebView, Boolean> jsBridgeAttached =
            Collections.synchronizedMap(new java.util.WeakHashMap<WebView, Boolean>());
    private WebView web;   // v4.1: 指向当前活动槽的 WebView（= slotWebs[activeSlot]）
    private final Handler ui = new Handler(Looper.getMainLooper());

    // ===== v4.1 四槽真隔离：四个独立 WebView，各自持有会话/模式/SSE，切槽只改可见性 =====
    private static final int SLOT_COUNT = 4;
    private WebView[] slotWebs = new WebView[SLOT_COUNT];
    private boolean[] slotLoaded = new boolean[SLOT_COUNT];   // 是否已 loadUrl（懒加载）
    private String[] slotSids = new String[SLOT_COUNT];       // 各槽当前绑定的会话 id
    private String newsAskSid = null;                          // v7.43: 新闻问 AI 的一次性会话，离开 AI 窗销毁
    private String currentBackendUrl;                          // 后端入口 URL（含 token），供懒加载槽复用
    // v4.2: 槽0 本机搜索=原生面板(无会话)；槽2 手机控制=上半原生任务面板+下半WebView对话。
    // 仅槽2 仍有 Web 会话，但离开时改为 clear（保留会话、只清对话内容），不再 delete 重建。
    private static final boolean[] SLOT_EPHEMERAL = {false, false, false, false};
    // 各槽容器（承载 WebView + 底部按钮条），用于切可见性。
    private android.widget.FrameLayout[] slotContainers = new android.widget.FrameLayout[SLOT_COUNT];

    // ===== v6.86: 主界面窗口悬浮化 =====
    // 把 WebConsoleActivity 的窗口从全屏改为「按 AI 窗参数定位的悬浮面板」，
    // 不碰 buildUi/setContentView，故 SSE/会话/桥接/键盘/焦点/result 全部逻辑零改动。
    private static final String PREFS_WORKBENCH_F = "workbench_settings";
    private static final String KEY_CONSOLE_FLOATING = "console_floating_enabled";
    private static final String KEY_TAP_OUTSIDE_HIDE = "console_tap_outside_hide";
    private View consoleRootView;   // buildUi 返回的根 frame，用于圆角裁剪与背景
    private View aiPanelContent;    // v7.08: buildUi 的 content/stage/bar，底板 alpha 统一作用点
    private View aiPanelStage;
    private float aiPanelAlpha = 1.0f;
    private float aiPanelMenuAlpha = 1.0f;           // v7.11: 窗内次级菜单/弹窗图层独立透明度
    // v7.15: 九键面板设置（底色/不透明度）统一作用于 AI 窗底板与 WebView 背景
    private int aiPanelRgb = 0x151517;
    private float aiPanelEffectiveAlpha = 1.0f;
    private int aiPanelRadius = 24;
    private boolean aiPanelBlurEnabled = false;
    private boolean consoleFloatingApplied = false;
    private String lastFloatApplyKey = null;   // v7.52: 同几何/同外观重复 apply 去重（防焦点/回调风暴反复注入 CSS）
    private boolean aiLastAppliedLandscape = false; // v7.54: 上次应用的屏幕方向，用于旋转时清旧方向 IME 缓存
    private int aiLastFloatRootW = 0;           // v7.54: 浮层根上次尺寸，旋转重排后自动重算布局
    private int aiLastFloatRootH = 0;
    private android.hardware.display.DisplayManager.DisplayListener aiDisplayListener = null; // v7.55: 全局显示旋转监听
    private int aiLastDisplayRotation = -1;
    private boolean consoleTapOutsideHide = true;   // v6.88: 点窗外自动收起

    // ===== v6.93: 真·系统浮层（覆盖前台应用，面板外透明）=====
    // 把 buildUi 的 UI 树从 Activity 窗口搬到 TYPE_APPLICATION_OVERLAY 系统浮层，
    // Activity 退为逻辑宿主（不显示自己窗口）。这样浮层盖在微信等前台应用上方、
    // 面板外透明直接看到前台应用；后端/会话/桥接/IME 逻辑仍在本 Activity 内不动。
    private android.view.WindowManager aiWm;                 // 系统 WindowManager
    private android.widget.FrameLayout aiFloatRoot;          // 全屏透明根容器（承接点外收起）
    private android.widget.FrameLayout aiFloatPanel;         // 面板卡片容器（圆角/尺寸/位置作用于此）
    private View floatToastView;                             // v7.19: 浮层内顶层提示条（替代被遮挡的系统 Toast）
    private android.view.WindowManager.LayoutParams aiFloatLp;
    private android.view.View aiBlurView;                    // v7.08: 独立面板矩形背景模糊窗口
    private android.view.WindowManager.LayoutParams aiBlurLp;
    private boolean aiBlurListenerInstalled = false;         // v7.09: 跨窗口模糊运行时开关监听
    private java.util.function.Consumer<Boolean> aiBlurEnabledListener;
    private boolean aiBlurUnsupportedNotified = false;       // v7.09: 不支持时只提示一次
    private final java.util.IdentityHashMap<android.graphics.drawable.Drawable, Integer> nativeBgOrigColors =
            new java.util.IdentityHashMap<>();               // v7.09: 原生背景色原值缓存，防重复缩放 alpha
    private final java.util.IdentityHashMap<android.graphics.drawable.Drawable, Integer> nativeMenuOrigColors =
            new java.util.IdentityHashMap<>();               // v7.13: 次级菜单/控制台背景原值缓存
    private boolean aiFloatShown = false;                    // 浮层是否已 addView
    private static final String TAG_AI_FLOAT = "AiFloat";
    // v8.84: 真机 AI 窗（本类浮层）的语音浮层宿主与输入框镜像
    private volatile String promptTextMirror = "";
    // v8.90: 当前活动槽 WebView 输入区(.composer)与输入行(#prompt)的屏幕矩形，
    // 由运行时 JS 以 CSS px 上报，原生按 density 换算为物理像素，精确覆盖输入框上层
    private volatile android.graphics.Rect promptRect = null;
    private volatile android.graphics.Rect promptHotRect = null;
    private volatile int promptRectSlot = -1;
    private final KeyboardVoiceBubble.VoiceHost aiVoiceHost = new KeyboardVoiceBubble.VoiceHost() {
        @Override public String currentText() { return promptTextMirror; }
        @Override public void submit(String text) {
            if (text == null || text.trim().isEmpty() || web == null) return;
            promptTextMirror = "";
            String js = "window.__cxVoiceSubmit && window.__cxVoiceSubmit("
                    + JSONObject.quote(text) + ")";
            try { web.evaluateJavascript(js, null); } catch (Throwable ignored) {}
            logD(TAG_AI_FLOAT, "voice submit len=" + text.length());
        }
        @Override public void clearText() {
            promptTextMirror = "";
            if (web != null) {
                try {
                    web.evaluateJavascript("(function(){var e=document.getElementById('prompt');"
                            + "if(e){e.value='';e.dispatchEvent(new Event('input',{bubbles:true}));}})();", null);
                } catch (Throwable ignored) {}
            }
        }
        @Override public android.graphics.Rect inputRect() {
            android.graphics.Rect r = promptRect;
            return r == null || promptRectSlot != activeSlot ? null : new android.graphics.Rect(r);
        }
        @Override public android.graphics.Rect hotRect() {
            android.graphics.Rect r = promptHotRect;
            return r == null || promptRectSlot != activeSlot ? null : new android.graphics.Rect(r);
        }
        @Override public void refreshInputRect() {
            WebView w = web;
            if (w != null) {
                try { w.evaluateJavascript("window.__cxPromptRect && window.__cxPromptRect()", null); }
                catch (Throwable ignored) {}
            }
        }
    };

    /** v8.91: 槽0「快捷」原生输入栏宿主——光条精确贴合原生 EditText，不再用键盘上沿兜底偏高矩形。 */
    private final KeyboardVoiceBubble.VoiceHost searchVoiceHost = new KeyboardVoiceBubble.VoiceHost() {
        private android.widget.EditText edit() {
            return searchPanel == null ? null : searchPanel.input();
        }
        @Override public String currentText() {
            android.widget.EditText e = edit();
            return e == null || e.getText() == null ? "" : e.getText().toString();
        }
        @Override public void submit(String text) {
            if (text == null || text.trim().isEmpty()) return;
            ui.post(() -> {
                android.widget.EditText e = edit();
                if (e == null) return;
                e.setText(text);
                e.setSelection(e.length());
                // 走原生输入框既有的键盘发送动作，与手动点「发送」行为完全一致
                try { e.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEND); }
                catch (Throwable ignored) {}
                logD(TAG_AI_FLOAT, "voice submit(native) len=" + text.length());
            });
        }
        @Override public void clearText() {
            ui.post(() -> {
                android.widget.EditText e = edit();
                if (e != null) e.setText("");
            });
        }
        @Override public android.graphics.Rect inputRect() {
            android.widget.EditText e = edit();
            if (e == null || e.getWidth() <= 0 || e.getHeight() <= 0) return null;
            int[] loc = new int[2];
            e.getLocationOnScreen(loc);
            return new android.graphics.Rect(loc[0], loc[1], loc[0] + e.getWidth(), loc[1] + e.getHeight());
        }
        @Override public android.graphics.Rect hotRect() {
            android.graphics.Rect r = inputRect();
            if (r == null) return null;
            float d = getResources().getDisplayMetrics().density;
            int hotW = Math.min((int) (d * 82), Math.max((int) (d * 48), (int) (r.width() * 0.30f)));
            return new android.graphics.Rect(r.right - hotW, r.top, r.right, r.bottom);
        }
        @Override public void refreshInputRect() {}
    };
    // v6.97: 同进程静态弱引用——工作台（无障碍服务）据此只重挂/收起浮层，
    // 不再靠 startActivity 拉起 Activity 到前台（那会 moveTaskToBack 露出主页）。
    private static WeakReference<WebConsoleActivity> sInstance = new WeakReference<>(null);
    private static volatile long sLastFloatTouchAt = 0L;   // v7.10: 浮层内最近触摸时刻，辅助识别附属菜单
    private static volatile long sLastFloatBackAt = 0L;
    private static volatile long sLastHideImeAt = 0L;      // v8.41 P2-9: 收键盘节流，规避 Android 16 IME 动画回调竞态

    public static long lastFloatTouchAt() { return sLastFloatTouchAt; }

    // ===== v4.2 原生专用面板 =====
    private SlotPanels.SearchPanel searchPanel;      // 槽0 本机搜索
    private SlotPanels.TaskPanel taskPanel;          // 槽2 上半部任务复用
    private final SlotPanels.Host slotHost = new SlotPanels.Host() {
        @Override public Context context() { return WebConsoleActivity.this; }
        @Override public void launchApp(String pkg, String name) {
            ui.post(() -> {
                try {
                    Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
                    if (i != null) { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(i); }
                    else ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "无法启动 " + name, Toast.LENGTH_SHORT);
                } catch (Throwable t) {
                    ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "启动失败：" + t.getMessage(), Toast.LENGTH_SHORT);
                }
            });
        }
        @Override public void reusePrompt(String text) {
            ui.post(() -> injectPromptText(text));
        }
        @Override public void openSession(String sid) {
            ui.post(() -> {
                WebView w = slotWebs[2];
                if (w == null) return;
                try {
                    w.evaluateJavascript("(function(){try{openSession(" + JSONObject.quote(sid)
                            + ",true);}catch(e){}})()", null);
                } catch (Throwable ignored) {}
            });
        }
        @Override public void runShortcut(JSONObject skill) {
            ui.post(() -> runShortcutViaWeb(skill));
        }
        @Override public void requestData() {
            ui.postDelayed(WebConsoleActivity.this::fetchPanelData, 300);
        }
        @Override public void submitAppQuery(String token) {
            // v4.4: 本机搜索框末尾 token → 工作台底部浮层实时应用匹配。
            try { AiConsoleClient.INSTANCE.submitAppQuery(token); } catch (Throwable ignored) {}
        }
        /** v6.66: 本地搜索栏回车 → device 模式发指令，真实手机控制由后台 DevicePump 执行。
         *  v6.69: 发送前用后端实时 cxkey 刷新原生鉴权头，修复空凭证导致的 HTTP 401。 */
        @Override public void sendDeviceCommand(String text) {
            ui.post(() -> {
                try {
                    // v7.05: 不在此处收浮层——隐藏时机改为「启动/切换新应用」或新浮窗出现
                    // 时由无障碍窗口事件统一触发，避免识屏类指令误把 AI 窗提前收掉。
                    // 关键：原生 sendTask 走 HTTP，必须带与 WebView 相同的实时凭证。
                    // launch_key 每次后端重启会轮换，故每次发送都从 state.json 现读现用。
                    BackendService.readState(BackendService.stateFile(WebConsoleActivity.this), state -> {
                        String credUrl = BackendService.buildUrl(state);
                        if (credUrl == null) {
                            ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this,
                                    "后端尚未就绪，请稍候再发", Toast.LENGTH_SHORT);
                            return;
                        }
                        AiConsoleClient.INSTANCE.syncLocalCredential(credUrl);
                        AiConsoleClient.INSTANCE.setModeLocal("device");
                        AiConsoleClient.INSTANCE.sendTask(text, false, new kotlin.jvm.functions.Function2<Boolean, String, kotlin.Unit>() {
                            @Override public kotlin.Unit invoke(Boolean ok, String msg) {
                                logD("WebConsole", "localSearch device send ok=" + ok + " msg=" + msg);
                                // v6.73: 重复提交/任务运行中/发送失败必须给用户明确提示。
                                // 旧版只 logD，静默丢弃 → 用户以为没发出去、反复重发。
                                final String hint = msg;
                                if (!ok && hint != null && !hint.isEmpty()) {
                                    ui.post(() -> ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, hint,
                                            Toast.LENGTH_SHORT));
                                }
                                return kotlin.Unit.INSTANCE;
                            }
                        });
                    });
                } catch (Throwable t) {
                    ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "发送失败：" + t.getMessage(), Toast.LENGTH_SHORT);
                }
            });
        }
        /** v6.84: 本地搜索「➤ AI」按钮——【总根因修复】会话新建在 AI 对话界面。
         *  根因：chat.html 整个脚本被 IIFE 包裹，openSession/send/newSession 全在闭包内，
         *  Java evaluateJavascript 全局作用域访问不到（typeof 永远不是 function）——
         *  v6.74~v6.83 所有"从 Java 直接调 Web 函数 / 原生发完再让 Web 显示"的方案
         *  全部因此失败。
         *  修复：chat.html 闭包内暴露 window.__cxAIBtnSend(text)，内部 newSession → 填字
         *  → send()，结果写 window.__cxAIBtnState。本方法只调该桥接函数并轮询状态，
         *  会话从一开始就诞生在 AI 对话界面，发送与显示由 Web 页自己完成。 */
        @Override public void sendToAiChat(String text) {
            sendToAiChatInternal(text, false);
        }

        /** v7.43: 新闻「✦ 问 AI」——纯对话联网裸连、一次性会话离开 AI 窗销毁。 */
        @Override public void sendNewsAskToAiChat(String text) {
            sendToAiChatInternal(text, true);
        }

        private void sendToAiChatInternal(String text, boolean newsAsk) {
            ui.post(() -> {
                try {
                    switchSlot(1);  // 先切到 AI 对话界面
                    if (text == null || text.isEmpty()) return;  // 无内容仅跳转
                    final String sendText = text;
                    logD("WebConsole", "AIbtn v6.84 bridge send len=" + sendText.length() + " news=" + newsAsk);
                    WebView w = slotWebs[1];
                    if (w == null) {
                        ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "对话页尚未就绪，请稍候再发", Toast.LENGTH_SHORT);
                        return;
                    }
                    // 调用闭包内桥接函数（内部等 boot 就绪、等 busy 结束、newSession 新建会话、填字、send）。
                    String js = "(function(){"
                            + "if(typeof window.__cxAIBtnSend!=='function')return 'no-bridge';"
                            + "window.__cxAIBtnState='';"
                            + "window.__cxAIBtnSend(" + jsString(sendText)
                            + (newsAsk ? ",{news:true}" : "") + ");"
                            + "return 'called';})()";
                    w.evaluateJavascript(js, value -> {
                        String v = value == null ? "" : value.replace("\"", "");
                        logD("WebConsole", "AIbtn bridge call result=" + v);
                        if ("no-bridge".equals(v)) {
                            // 页面尚未加载出桥接函数——记下待发送，由 onPageFinished 补注入链重试。
                            pendingPrefill = sendText;
                            prefillNewSession = true;
                            prefillNewsAsk = newsAsk;
                            prefillToken++;
                            return;
                        }
                        pollAiBtnState(sendText, 0);
                    });
                } catch (Throwable t) {
                    logD("WebConsole", "AIbtn outer exception: " + t.getMessage());
                    ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "发送失败：" + t.getMessage(),
                            Toast.LENGTH_SHORT);
                }
            });
        }

        /** v6.83: 让槽1 WebView 打开原生刚发的会话（同源同 sid），显示其历史与回复。
         *  v6.82 日志证明发送已成功、但此显示链从未成功（无 ok 日志）→ 用户以为没发送。
         *  根因：一次性 evaluateJavascript 注入在切槽/页面导航期间被丢弃，且 Java 侧多次
         *  evaluateJavascript 在页面重建时失效。改为【三条保险】：
         *   1) 立刻写 localStorage + slotSids[1]——页面启动链 injectSlotBinding 每次都会读它并
         *      openSession，即使本次注入丢失，页面就绪后也能加载正确会话（最可靠兜底）。
         *   2) JS 内部 async 轮询：在页面内等 openSession/api 就绪后自己 openSession(sid)，
         *      不依赖 Java 反复 evaluateJavascript（navigation 期间会被丢弃）。
         *   3) Java 侧继续重试兜底，兼容带/不带引号的返回值。 */
        private void openSessionInWeb(final String sid, final int attempt) {
            WebView w = slotWebs[1];
            // 保险1：Java 侧立刻记录 sid，injectSlotBinding/页面启动链会复用它。
            slotSids[1] = sid;
            if (w == null) {
                if (attempt < 60) ui.postDelayed(() -> openSessionInWeb(sid, attempt + 1), 250);
                return;
            }
            // 保险1（JS 侧）：先无条件写 localStorage，再 async 等待 openSession 就绪后切换。
            String js = "(function(){"
                    + "try{localStorage.setItem('cx.slot.sid.1'," + jsString(sid) + ");"
                    + "localStorage.setItem('cx.chat.session'," + jsString(sid) + ");}catch(e){}"
                    + "try{CXNative.cxSlotSid(1," + jsString(sid) + ");}catch(e){}"
                    + "if(window.__cxOpenSid===undefined){window.__cxOpenSid='';}"
                    + "if(window.__cxOpenSid===" + jsString(sid) + ")return true;"
                    + "if(typeof openSession!=='function'||typeof api!=='function')return false;"
                    + "window.__cxOpenSid=" + jsString(sid) + ";"
                    + "(async function(){try{await openSession(" + jsString(sid) + ",false);}"
                    + "catch(e){window.__cxOpenSid='';}})();"
                    + "return true;})()";
            try {
                w.evaluateJavascript(js, value -> {
                    String v = value == null ? "" : value.replace("\"", "");
                    if ("true".equals(v)) {
                        logD("WebConsole", "openSessionInWeb ok sid=" + sid);
                    } else if (attempt < 60) {
                        if (attempt % 8 == 0) logD("WebConsole", "openSessionInWeb retry=" + attempt + " not ready");
                        ui.postDelayed(() -> openSessionInWeb(sid, attempt + 1), 250);
                    }
                });
            } catch (Throwable t) {
                if (attempt < 60) ui.postDelayed(() -> openSessionInWeb(sid, attempt + 1), 250);
            }
        }
        /** v6.66: 汉堡栏「历史记录」——切到手机控制槽并打开其历史面板。 */
        @Override public void openHistoryPanel() {
            ui.post(() -> {
                try {
                    switchSlot(2);
                    ui.postDelayed(() -> {
                        WebView w = slotWebs[2];
                        if (w != null) w.evaluateJavascript(
                                "(function(){try{if(typeof openHistoryPanel==='function')openHistoryPanel();}catch(e){}})()", null);
                    }, 500);
                } catch (Throwable t) {
                    ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "打开历史失败：" + t.getMessage(), Toast.LENGTH_SHORT);
                }
            });
        }
        /** v6.66: 汉堡栏「手动编程」——开始录制悬浮球。 */
        @Override public void startManualProgramming() {
            ui.post(() -> {
                try {
                    ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService.startGestureRecord("手动编程");
                    ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "已开始录制：正常操作手机，点悬浮球结束", Toast.LENGTH_SHORT);
                } catch (Throwable t) {
                    ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "无法开始录制：" + t.getMessage(), Toast.LENGTH_SHORT);
                }
            });
        }
        /** v6.66: 汉堡栏「控制台」——原生服务控制台。 */
        @Override public void openConsole() {
            ui.post(WebConsoleActivity.this::showConsole);
        }
        /** v6.72: 汉堡栏「启动器设置」——打开工作台设置页（复用 Web 侧栏同款入口）。 */
        @Override public void openLauncherSettings() {
            ui.post(() -> {
                try {
                    collapseFloat();   // v7.13: 设置页层级低于 AI 浮层，主动让出
                    startActivity(new Intent(WebConsoleActivity.this,
                            ru.queuejw.lumetro.components.freeform.WorkbenchSettingsActivity.class));
                } catch (Throwable t) {
                    ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "无法打开设置：" + t.getMessage(),
                            Toast.LENGTH_SHORT);
                }
            });
        }
        /** v6.67: 汉堡栏内嵌历史面板——收藏归档任务，复用 NativeBridge 既有逻辑。 */
        @Override public void favoriteHistoryTask(String id) {
            new NativeBridge().favoriteArchivedTask(id);
        }
        /** v6.67: 汉堡栏内嵌历史面板——查看失败详情，复用 NativeBridge 既有逻辑。 */
        @Override public void showFailedTaskDetail(String id) {
            new NativeBridge().showFailedTask(id);
        }
        /** v6.69: 任务记录——以下全部复用 NativeBridge 既有原生能力，零 token。 */
        @Override public void exportTaskLog() { new NativeBridge().exportDebugLog(); }
        @Override public void clearFailedTasks() { new NativeBridge().clearFailedTasks(); }
        @Override public void clearDebugData() { new NativeBridge().clearDebugData(); }
        @Override public boolean getDebugRecordState() { return new NativeBridge().getDebugRecord(); }
        @Override public boolean toggleDebugRecord() {
            NativeBridge nb = new NativeBridge();
            boolean next = !nb.getDebugRecord();
            nb.setDebugRecord(next);
            return next;
        }
        @Override public boolean getDiagFullState() { return new NativeBridge().getDiagFull(); }
        @Override public boolean toggleDiagFull() {
            NativeBridge nb = new NativeBridge();
            boolean next = !nb.getDiagFull();
            nb.setDiagFull(next);
            return next;
        }
        @Override public String getSearchExpJson() { return new NativeBridge().getSearchExp(); }
        @Override public boolean clearSearchExpData() { return new NativeBridge().clearSearchExp(); }
        /** v7.18: AI窗外观 DIY 背景图（在浮层内直接选择，无需跳转 Activity） */
        @Override public void pickStyleImage(String key) {
            pendingStyleImageKey = key;
            try {
                startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), REQ_STYLE_IMAGE);
            } catch (Throwable ignored) {}
        }
        @Override public boolean hasStyleImage(String key) {
            return ru.queuejw.lumetro.components.freeform.StyleImageStore.INSTANCE
                    .has(WebConsoleActivity.this, key);
        }
        @Override public void clearStyleImage(String key) {
            ru.queuejw.lumetro.components.freeform.StyleImageStore.INSTANCE
                    .clear(WebConsoleActivity.this, key);
        }
        /** v5.1: 当前本地搜索筛选 token（收藏回写后保留快捷栏排序）。 */
        private String pendingFilter() {
            try { return searchPanel == null ? "" : searchPanel.currentFilter(); } catch (Throwable e) { return ""; }
        }
        @Override public void openShortcutEditor() {
            // v4.5: 九键长按快捷能力迁移而来——打开自包含编辑器，写操作后刷新快捷栏。
            ui.post(() -> {
                try {
                    new ShortcutBindingEditor(WebConsoleActivity.this).show(
                            () -> { if (searchPanel != null) searchPanel.renderShortcuts(); });
                } catch (Throwable t) {
                    logD("WebConsole", "openShortcutEditor failed: " + t.getMessage());
                }
            });
        }
        @Override public void replayTask(String id) {
            ui.post(() -> showTaskReplay(id));
        }
        @Override public void executeTaskFlow(String value) {
            ui.post(() -> {
                // v6.7.9: 收藏快捷已自包含——优先用 value 里烘焙的步骤/对话数据执行，
                // 归档任务被删除或 FIFO 挤出后仍能跑；解不出再回退旧的按 id 查库。
                ru.queuejw.lumetro.web.TaskReplayStore.TaskReplay baked =
                        ru.queuejw.lumetro.web.TaskReplayStore.unpackShortcut(value);
                if (baked != null) {
                    String steps = baked.getStepsJson();
                    int n = 0;
                    try { n = new JSONArray(steps).length(); } catch (Throwable ignored) {}
                    if (n > 0) executeReplayFlow(steps, baked.getTitle());
                    else showTaskReplayData(baked.getTitle(), baked.getTurnsJson(), steps);
                    return;
                }
                executeTaskFlowById(value);
            });
        }
        @Override public void reviewTaskFlow(String id) {
            ui.post(() -> showTaskReview(id));
        }
        @Override public void tuneShortcutFlow(String key, boolean free) {
            ui.post(() -> showShortcutTune(key, free));
        }
        @Override public void renameTask(String id, String newTitle) {
            ui.post(() -> {
                try {
                    ru.queuejw.lumetro.web.TaskReplayStore.getInstance(WebConsoleActivity.this).rename(id, newTitle);
                    if (searchPanel != null) searchPanel.renderShortcuts(pendingFilter());
                    ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "已重命名", Toast.LENGTH_SHORT);
                } catch (Throwable t) { logD("WebConsole", "renameTask failed: " + t.getMessage()); }
            });
        }
        @Override public void renameShortcut(String key, boolean free, String newTitle) {
            ui.post(() -> {
                try {
                    ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings kb =
                            ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Companion
                                    .getInstance(WebConsoleActivity.this);
                    if (free) {
                        for (ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding b : kb.listFree()) {
                            if (key.equals(b.getId())) {
                                kb.updateFree(key, new ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding(
                                        b.getType(), b.getValue(), newTitle, b.getId()));
                                break;
                            }
                        }
                    } else {
                        ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding b = kb.getBinding(key);
                        kb.setBinding(key, new ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding(
                                b.getType(), b.getValue(), newTitle, b.getId()));
                    }
                    if (searchPanel != null) searchPanel.renderShortcuts(pendingFilter());
                    ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "已重命名", Toast.LENGTH_SHORT);
                } catch (Throwable t) { logD("WebConsole", "renameShortcut failed: " + t.getMessage()); }
            });
        }
    };

    // v165: 悬浮日志层"点击=紧急刹车"用。同进程静态弱引用持有当前 WebView，
    // 让原生侧能直接 evaluateJavascript("doStop()") —— 走前端已验证可用的
    // 停止链路（带 token+launchKey+cookie），彻底绕开原生 HTTP 无凭证被 401 的问题。
    private static WeakReference<WebView> sLiveWeb = new WeakReference<>(null);

    /** v6.57: 当前正在运行的本地回放器（快捷列表回放走原生 FlowRunner，不经 WebView）。
     *  工作台指示器点击打断时取消它，与正常 AI 任务的紧急停止语义一致。 */
    private static volatile ru.queuejw.lumetro.web.FlowRunner activeReplayRunner = null;

    /** 悬浮层点击时调用：让前端执行 doStop()（停 chat + 取消设备 + 关 SSE + 更新 UI）。 */
    public static void emergencyStop() {
        // v6.57: 先打断本地回放（若有）——纯内存置位，当前步跑完后停。
        ru.queuejw.lumetro.web.FlowRunner replay = activeReplayRunner;
        if (replay != null) {
            try { replay.cancel(); } catch (Throwable ignored) { }
        }
        WebView w = sLiveWeb.get();
        if (w == null) {
            ExternalLogger.INSTANCE.log("EmergencyStop", "no live WebView, fallback to native stopWebJob");
            AiConsoleClient.INSTANCE.stopWebJob(null);
            return;
        }
        try {
            w.post(() -> {
                try {
                    // v5.9.0 根因修复：四个 UI 的 doStop 都定义在 (function(){...})() 的 IIFE
                    // 闭包内，全局作用域根本访问不到——旧版 evaluateJavascript("typeof doStop...")
                    // 恒返回 no-doStop 空转，且无回调检查、不触发 fallback，所以"点工作台指示刹不住、
                    // 只能在 Web 页里手动点停止按钮"（按钮 onclick 绑定的正是闭包内的 doStop）。
                    // 改为点击各槽都存在、且已在 IIFE 内绑定 onclick=doStop 的停止按钮，走前端
                    // 已验证的完整链路；btnStop/rmStop/全局 doStop 三重探测，全拿不到才回退原生。
                    w.evaluateJavascript(
                        "(function(){"
                        + "try{var b=document.getElementById('btnStop');if(b&&b.onclick){b.click();return 'btnStop-ok';}}catch(e){}"
                        + "try{var r=document.getElementById('rmStop');if(r&&r.onclick){r.click();return 'rmStop-ok';}}catch(e){}"
                        + "try{if(typeof doStop==='function'){doStop();return 'doStop-ok';}}catch(e){}"
                        + "return 'no-stop-handle';})()",
                        value -> {
                            String v = value == null ? "" : value.replace("\"", "");
                            ExternalLogger.INSTANCE.log("EmergencyStop", "front stop result=" + v);
                            if (v.contains("no-stop-handle")) {
                                AiConsoleClient.INSTANCE.stopWebJob(null);
                            }
                        });
                } catch (Throwable t) {
                    ExternalLogger.INSTANCE.log("EmergencyStop", "eval failed: " + t.getMessage());
                    AiConsoleClient.INSTANCE.stopWebJob(null);
                }
            });
        } catch (Throwable t) {
            ExternalLogger.INSTANCE.log("EmergencyStop", "post failed: " + t.getMessage());
            AiConsoleClient.INSTANCE.stopWebJob(null);
        }
    }

    // 原生服务控制台（对齐 CodexWeb 独立版 MainActivity 的“退出到控制台”页）
    private View consoleView;
    private TextView consoleStatus;
    private TextView consolePin;
    private TextView consoleLog;
    private boolean showingConsole = false;

    // v8.98: 会话对话下方「朗读/重读/停止」按钮状态，打断后仍可重新朗读
    private volatile String speakingKey = "";
    private volatile boolean speakingBusy = false;

    // Android WebView file chooser. We deliberately cancel WebView's own
    // FileList and stage the picked content under filesDir, then expose it to
    // the page in base64 chunks via CXFileBridge. This works on Android 7+
    // without READ_EXTERNAL_STORAGE and avoids content:// fetch failures.
    private static final int REQ_PICK_FILE = 1001;
    private static final int REQ_STYLE_IMAGE = 4102;
    private String pendingStyleImageKey = null;
    private ValueCallback<Uri[]> filePathCallback;
    private final Map<String, File> pendingUploads = new ConcurrentHashMap<>();

    // Stage-2 verification channel: intents carrying content:// URIs write
    // files below filesDir so an automated client can push the runtime.
    static final String EXTRA_KIND = "cx_kind";
    // 启动器 AI 入口透传：填入输入框 / 是否自动发送（与 Lumetro AiConsoleActivity 契约一致）
    public static final String EXTRA_PREFILL = "ai_prefill";
    public static final String EXTRA_PREFILL_ONLY = "ai_prefill_only";
    /** 设置页传入：打开即停留在原生服务控制台（重启/停止/远程WEB），不直接进对话。 */
    public static final String EXTRA_OPEN_CONSOLE = "cx_open_console";
    /** v5.0: 工作台字母匹配命中收藏任务时，从 Service 启动本 Activity 请求离线回放。 */
    public static final String EXTRA_REPLAY_TASK = "cx_replay_task";
    /** v6.63: 工作台主页键前台复用——复位到指定槽（0=本机搜索页）。 */
    public static final String EXTRA_GOTO_SLOT = "cx_goto_slot";
    private String pendingPrefill = null;
    private boolean prefillAutoSend = true;
    // v6.79: 本地搜索「➤ AI」按钮发送时，为目标会话新建独立会话（而非复用旧会话）。
    // 仅作用于 AI 按钮触发的发送；外部 intent prefill 链路保持惯用会话不变。
    private boolean prefillNewSession = false;
    private boolean prefillNewsAsk = false;   // v7.43: 补注入链保留新闻问 AI 的联网裸连一次性语义
    // v6.79: 每轮 AI 发送唯一 token，隔离上一轮异步回调，避免快速连发时旧链污染新链状态。
    private long prefillToken = 0;

    // 整合版：本 Activity 启动内置的 proot 后端（CodexWeb 已并入启动器），
    // 加载 127.0.0.1:8123。若内置后端启动失败，回退到用户配置的外部地址。
    private static final String PREFS_AI = "ai_console";
    private static final String KEY_SERVER = "server_url";
    private static final String KEY_LOCAL_BACKEND = "use_local_backend";
    // v6.9.9: 全局调试记录开关（默认开）。SharedPreferences 为 UI 真相源，
    // 同步写 home/debug_enabled.json 供 proot 后端 Python 读取（共享目录映射）。
    private static final String KEY_DEBUG_RECORD = "debug_record_enabled";
    // v6.34: 诊断完整反馈开关（默认关）。开启后导出的反馈包把每轮发给模型的 user 原文
    // 不截断输出，便于离线重放测服务端耗时；默认关沿用 220 字摘要，避免反馈包膨胀/泄敏。
    private static final String KEY_DIAG_FULL = "diag_full_export";
    private static final String DEFAULT_BACKEND = "http://127.0.0.1:8123/";
    private String backendHost = "127.0.0.1";
    private int backendPort = 8123;
    private boolean backendWaitStarted = false;
    private static final int LOCAL_BOOT_MAX_ATTEMPTS = 140; // 70s @ 500ms

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        sInstance = new WeakReference<>(this);   // v6.97: 供工作台只重挂浮层
        // v3.2.32: 进入淡入改由 theme 的 windowAnimationStyle 承担（onCreate 里调
        // overridePendingTransition 对“进入”无效）。WebView 本体在内容就绪后才淡入，
        // 把首帧空底 + 键盘 adjustResize 重排都掩盖在淡入期，消除"呼出闪一下"。
        logD("WebConsole", "onCreate enter");
        pendingPrefill = getIntent().getStringExtra(EXTRA_PREFILL);
        prefillAutoSend = !getIntent().getBooleanExtra(EXTRA_PREFILL_ONLY, false);
        // 从设置页进入控制台：普通全屏 Activity，不挂浮层（浮层只服务对话场景）
        final boolean openConsole = getIntent() != null
                && getIntent().getBooleanExtra(EXTRA_OPEN_CONSOLE, false);
        try {
            View ui = buildUi();
            if (openConsole) {
                setContentView(ui);   // 控制台：UI 留在 Activity 窗口
                applyConsoleAlphaFromPrefs();   // v7.14: 全屏控制台也受透明度滑块控制
                logD("WebConsole", "setContentView(ui) for console");
            } else if (setupAiFloat(ui)) {
                // v6.93: 浮层挂载成功——UI 在系统浮层，Activity 窗口做透明空壳
                // （保留 IME token / 生命周期 / 桥接 / 后端）。
                // v7.16: 空壳窗口彻底不触摸、不拦截手势，避免被系统带回前台时
                // 呈现「和空白主页一样、却吃不到主页上滑/下滑手势」的多余页面。
                setContentView(new android.view.View(this));
                try {
                    android.view.Window shell = getWindow();
                    if (shell != null) {
                        shell.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
                        shell.addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
                        android.view.WindowManager.LayoutParams slp = shell.getAttributes();
                        slp.dimAmount = 0f;
                        shell.setAttributes(slp);
                    }
                } catch (Throwable ignored) {}
                logD("WebConsole", "setContentView(transparent) + setupAiFloat done");
                applyFloatingWindow();   // 作用于系统浮层面板容器
            } else {
                // v6.95: 浮层不可用（无权限/异常）——UI 挂回 Activity 窗口，
                // 保证对话与设置入口始终可见，绝不留「透明空壳 + 没挂上的浮层」。
                setContentView(ui);
                logD("WebConsole", "setupAiFloat failed -> setContentView(ui) fallback");
                applyFallbackActivityWindow(0.85f, 0.9f, 0, 24, 1.0f);
            }
            // v6.9.9: 启动时把调试记录开关同步到 home/debug_enabled.json，
            // 保证后端 Python 读到的值与 UI/SharedPreferences 一致（含首次安装）。
            try {
                boolean dbg = getSharedPreferences(PREFS_AI, MODE_PRIVATE).getBoolean(KEY_DEBUG_RECORD, true);
                java.io.File home = new java.io.File(getFilesDir(), "home");
                if (!home.isDirectory()) home.mkdirs();
                java.io.FileWriter fw = new java.io.FileWriter(new java.io.File(home, "debug_enabled.json"));
                try { fw.write("{\"enabled\":" + dbg + "}"); fw.flush(); } finally { fw.close(); }
            } catch (Throwable ignored) {}
            handleIntent(getIntent());
            logD("WebConsole", "handleIntent done");
        } catch (Throwable t) {
            logD("WebConsole", "FATAL ui setup: " + android.util.Log.getStackTraceString(t));
            throw t;
        }
        // 从设置页进入：停留在原生服务控制台，只启动/刷新后端状态，不自动进 WebView。
        if (openConsole) {
            logD("WebConsole", "openConsole requested, show service console");
            showConsole();
            if (useLocalBackend()) {
                try { BackendService.start(getApplicationContext()); } catch (Throwable ignored) {}
            }
            // v6.21: 持续轮询直到后端就绪（替代此前删 state 后只刷 2 次）。
            pollConsoleStatus(0);
            return;
        }
        // 整合版：默认启动内置 proot 后端并等待其就绪；若用户在设置里关闭了
        // 内置后端，则沿用旧的“加载外部 CodexWeb 地址”路径。
        boolean local = useLocalBackend();
        logD("WebConsole", "useLocalBackend=" + local);
        if (local) {
            try {
                startLocalBackendAndOpen(0);
            } catch (Throwable t) {
                // 内置后端启动的任何意外都不得导致 AI 窗崩溃：回退到外部地址。
                logD("WebConsole", "FATAL startLocal: " + android.util.Log.getStackTraceString(t));
                openConfiguredBackend();
            }
        } else {
            logD("WebConsole", "fallback openConfiguredBackend (local disabled)");
            openConfiguredBackend();
        }
        // v4.3: 默认槽0——把启动器 prefill（工作台拼音/应用 token）导入原生搜索框，
        // 触发本地应用匹配；无 prefill 则聚焦搜索框弹键盘。
        if (pendingPrefill != null && activeSlot == 0 && searchPanel != null) {
            searchPanel.setQuery(pendingPrefill);
            pendingPrefill = null;
        }
        // v6.62: 可见性保险丝——revealWeb 只设 WebView alpha、不依赖焦点，浮层模式下照常执行。
        if (!openConsole && web != null) {
            ui.postDelayed(this::revealWeb, 1200);
        }
        // v6.93: 浮层模式下不主动弹键盘（Activity 即将退后台，Activity token 会失效）。
        // 用户在浮层 WebView 里点输入框时，由浮层窗口自己的 token 弹键盘。
        // 最后退到后台，让原来的前台应用回到前台，系统浮层盖在其上。
        if (!openConsole && aiFloatShown) {
            ui.postDelayed(this::enterFloatMode, 350);
        }
    }

    /** v6.93: 进入浮层模式——Activity 退后台，前台应用回到前台，浮层悬浮其上。 */
    private void enterFloatMode() {
        if (!aiFloatShown) return;
        logD(TAG_AI_FLOAT, "enterFloatMode moveTaskToBack");
        try { moveTaskToBack(true); } catch (Throwable ignored) {}
    }

    private static void logD(String tag, String msg) {
        try { ExternalLogger.INSTANCE.log(tag, msg); } catch (Throwable ignored) {}
    }

    /**
     * v3.2.31: 每次进入 AI 窗都把焦点对准 Web 端输入框并弹出键盘，
     * 让它像九键一样"呼出即输入"。Actvity 有 IME token + adjustResize，
     * 这里只负责让 WebView 与 #prompt 拿到焦点、再请求软键盘。
     * 用重试等待 #prompt 就绪（后端首次加载可能还没注入 DOM）。
     */
    private void focusPromptAndShowKeyboard(final int attempt) {
        if (web == null || showingConsole) return;
        String js = "(function(){var e=document.getElementById('prompt');"
                + "if(!e)return false;"
                + "try{e.focus();}catch(_){}"
                + "try{e.setSelectionRange(e.value.length,e.value.length);}catch(_){}"
                + "return document.activeElement===e;})()";
        try {
            web.evaluateJavascript(js, value -> {
                boolean focused = "true".equals(value);
                if (focused) {
                    showKeyboardFor(web);
                    // v3.2.32: 键盘弹起后淡入 Web，重排过程不可见。
                    ui.postDelayed(WebConsoleActivity.this::revealWeb, 60);
                } else if (attempt < 24) {
                    ui.postDelayed(() -> focusPromptAndShowKeyboard(attempt + 1), 250);
                } else {
                    // v6.62: 焦点始终拿不到（后端页面未就绪/ROM 拦截 focus）时也必须显示 Web，
                    // 绝不能让可见性依赖焦点成功——那是「打开就一直黑屏」的根因。
                    logD("WebConsole", "focusPrompt exhausted, force reveal (focus-independent)");
                    ui.post(WebConsoleActivity.this::revealWeb);
                }
            });
        } catch (Throwable t) {
            if (attempt < 24) ui.postDelayed(() -> focusPromptAndShowKeyboard(attempt + 1), 250);
            else ui.post(WebConsoleActivity.this::revealWeb);
        }
    }

    /** 让 WebView 持有焦点并显示软键盘；IME token 来自前台 Activity。 */
    private void showKeyboardFor(WebView target) {
        try {
            target.requestFocus();
            target.setFocusable(true);
            target.setFocusableInTouchMode(true);
            showIme(target);
        } catch (Throwable t) {
            logD("WebConsole", "showKeyboardFor failed: " + t.getMessage());
        }
    }

    /** v4.2: 原生输入框（本机搜索）弹键盘。 */
    private void showKeyboardFor(EditText target) {
        try {
            target.requestFocus();
            showIme(target);
        } catch (Throwable t) {
            logD("WebConsole", "showKeyboardFor(edit) failed: " + t.getMessage());
        }
    }

    private void showIme(View target) {
        try {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(target, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
        } catch (Throwable ignored) {}
    }

    /**
     * v6.99: 浮层模式下强制聚焦 + 弹键盘。
     * 根因：浮层 Activity 已 moveTaskToBack 退后台，showIme 用 SHOW_IMPLICIT 在焦点不明确时
     * 会被系统忽略 → 键盘不弹 → 检测不到 kb → 底边不抬。改用 SHOW_FORCED，并先让浮层窗口
     * 自身 requestFocus 拿到 IME token，再让目标输入框聚焦。
     */
    private void focusAndForceImeFloat(EditText target) {
        focusAndForceImeFloat(target, 0);
    }

    /**
     * v7.00: 带重试的强制聚焦。浮层刚复位/窗口焦点未稳时单次 SHOW_FORCED 常被系统忽略，
     * 分多次重试直到反射报告键盘真的弹出（reflect>0）或达上限，确保键盘弹出→触发底边上抬。
     */
    private void focusAndForceImeFloat(EditText target, final int attempt) {
        try {
            if (target == null || !aiFloatShown || isFinishing() || isDestroyed()) return;
            target.requestFocus();
            target.setFocusable(true);
            target.setFocusableInTouchMode(true);
            if (aiFloatRoot != null) aiFloatRoot.requestFocus();
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.showSoftInput(target, android.view.inputmethod.InputMethodManager.SHOW_FORCED);
            }
            logD(TAG_AI_FLOAT, "focusAndForceImeFloat attempt=" + attempt);
            final EditText tgt = target;
            // 键盘还没弹出就再试，最多 5 次（~1.2s）；已弹出则停。
            if (attempt < 5) {
                ui.postDelayed(() -> {
                    if (getImeReflectHeight() <= 0) focusAndForceImeFloat(tgt, attempt + 1);
                }, 240);
            }
        } catch (Throwable t) {
            logD(TAG_AI_FLOAT, "focusAndForceImeFloat err=" + t);
        }
    }

    /**
     * v3.2.36: 离开 AI 窗时清空 #prompt 里残留的拼音匹配字母。
     * 微信输入法九键输入时拼音字母会留在输入框；匹配完点应用切走后仍残留，
     * 下次 singleTask 复用呼出就带着旧内容，很影响体验。这里在失焦/暂停时清空。
     * 仅当内容是纯 ASCII 字母/数字/空格（明显是匹配 token）时清空；
     * 含中文/标点/换行的按对话草稿保留，避免误删用户真正想发给 AI 的内容。
     * 清空同时回传空串让工作台恢复常驻应用列表；幂等，重复调用读到空串即返回。
     */
    private void clearPromptMatchToken() {
        if (web == null) return;
        String js = "(function(){"
                + "var el=document.getElementById('prompt');"
                + "if(!el)return false;"
                + "var v=el.value||'';"
                + "if(!v)return false;"
                + "if(!/^[A-Za-z0-9 ]+$/.test(v))return false;"
                + "try{el.blur();}catch(_){}"
                + "el.value='';"
                + "el.dispatchEvent(new Event('input',{bubbles:true}));"
                + "try{CXNative.aiAppQuery('');}catch(e){}"
                + "return true;})()";
        try {
            web.evaluateJavascript(js, value -> {
                if ("true".equals(value)) logD("WebConsole", "cleared leftover match token from #prompt");
            });
        } catch (Throwable ignored) {}
    }

    /**
     * v3.2.32: 键盘已就位、页面已绘制后，把 WebView 从透明淡入。
     * 这样冷启动的空底 + 键盘 adjustResize 造成的高度重排都发生在透明期，
     * 用户看到的只有一次干净的淡入，不再"闪一下"。幂等，可重复调用。
     */
    private void revealWeb() {
        if (web == null) return;
        try {
            if (Float.compare(web.getAlpha(), 1f) == 0) return;
            web.animate().alpha(1f).setDuration(200)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator())
                    .start();
        } catch (Throwable t) {
            try { web.setAlpha(1f); } catch (Throwable ignored) {}
        }
    }

    /** 是否使用内置后端：默认开，仅当用户显式关闭时走外部地址。 */
    private boolean useLocalBackend() {
        return getSharedPreferences(PREFS_AI, MODE_PRIVATE).getBoolean(KEY_LOCAL_BACKEND, true);
    }

    /**
     * 启动内置后端 → 轮询 state.json 拿 token → 加载 127.0.0.1:8123。
     * 超时则回退到用户配置的外部地址，避免卡死在空白页。
     */
    private void startLocalBackendAndOpen(final int attempt) {
        logD("WebConsole", "startLocal attempt=" + attempt + " waitStarted=" + backendWaitStarted);
        if (!backendWaitStarted) {
            backendWaitStarted = true;
            try {
                BackendService.start(getApplicationContext());
                logD("WebConsole", "BackendService.start() returned OK");
            } catch (Throwable t) {
                // 内置后端无法启动（payload 缺失等），直接走外部地址。
                logD("WebConsole", "FATAL BackendService.start: " + android.util.Log.getStackTraceString(t));
                openConfiguredBackend();
                return;
            }
        }
        try {
            BackendService.readState(BackendService.stateFile(this), state -> {
                String token = BackendService.extract(state, "token");
                logD("WebConsole", "state[" + attempt + "] len=" + (state == null ? -1 : state.length())
                        + " token=" + (token == null ? "null" : "present"));
                // 每 20 次轮询把后端内存日志 dump 到外部，便于无 root 诊断 boot 进度
                if (attempt % 20 == 0) {
                    try { BackendService.dumpTailToExternal(); } catch (Throwable ignored) {}
                }
                if (token != null && !token.isEmpty()) {
                    // v6.21: 主 WebView 首次加载也优先用可复用 cxkey（launch_key）。
                    // 旧版用一次性 token：被消费后一旦 401，前端 api() 会清掉
                    // cx.launchKey 并弹 PIN（用户报"AI对话模式需要 PIN"）。cxkey 不消费、
                    // 可复用、不弹 PIN，本机浮层 AI 窗已验证的通道。
                    String key = BackendService.extract(state, "launch_key");
                    String cred = (key != null && !key.isEmpty())
                            ? ("cxkey=" + key) : ("token=" + token);
                    String url = "http://127.0.0.1:8123/?" + cred;
                    backendHost = "127.0.0.1";
                    backendPort = 8123;
                    // v4.1: 懒加载槽用可复用的 cxkey（token 一次性会被首槽消费），
                    // 没有 key 时回退 token（此时首槽可能已换到 Cookie，同源仍可用）。
                    currentBackendUrl = "http://127.0.0.1:8123/?cxkey="
                            + (key != null && !key.isEmpty() ? key : token);
                    logD("WebConsole", "loadUrl local backend via "
                            + (key != null && !key.isEmpty() ? "cxkey" : "token"));
                    web.loadUrl(url);
                } else if (attempt < LOCAL_BOOT_MAX_ATTEMPTS) {
                    ui.postDelayed(() -> startLocalBackendAndOpen(attempt + 1), 500);
                } else {
                    // 启动超时：回退外部地址（若与默认本机地址相同则给出提示）。
                    logD("WebConsole", "local boot TIMEOUT, fallback external");
                    try { BackendService.dumpTailToExternal(); } catch (Throwable ignored) {}
                    openConfiguredBackend();
                }
            });
        } catch (Throwable t) {
            logD("WebConsole", "FATAL readState: " + android.util.Log.getStackTraceString(t));
            openConfiguredBackend();
        }
    }

    /**
     * v6.86: 主界面窗口悬浮化。
     *
     * 读取「启动器设置 → AI 窗」的那组参数（面板宽/高比例、垂直偏移、圆角、背景暗度），
     * 把本 Activity 的窗口从全屏改为 Gravity 定位的悬浮面板：
     *   - 保持 HOME 语义、launchMode、键盘 adjustResize、全部业务逻辑不变；
     *   - 只改窗口 LayoutParams（宽/高/位置/暗度）与根视图圆角裁剪；
     *   - 关闭开关时恢复全屏；设置改后回到本窗 onResume 即时重算。
     */
    /**
     * v6.93: 把 buildUi 返回的 UI 树挂载到 TYPE_APPLICATION_OVERLAY 系统浮层。
     * Activity 自身窗口做成完全透明空壳（保留 IME token/生命周期/桥接/后端），
     * 浮层盖在前台应用上方、面板外透明直接看到前台应用——这才是「和工作台一样」的属性。
     */
    private boolean setupAiFloat(View ui) {
        try {
            aiWm = (android.view.WindowManager) getSystemService(WINDOW_SERVICE);
            if (aiWm == null) { logD(TAG_AI_FLOAT, "no WindowManager, fallback to Activity UI"); return false; }
            // v6.95: TYPE_APPLICATION_OVERLAY 必须有「显示在其他应用上层」权限。
            // 无权限 addView 必失败——提前判掉，让 onCreate 把 UI 挂回 Activity 窗口，
            // 绝不留一个「透明空壳 Activity + 没挂上的浮层」（那才是真正的全黑/进不去设置）。
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M
                    && !android.provider.Settings.canDrawOverlays(this)) {
                logD(TAG_AI_FLOAT, "no overlay permission, fallback to Activity UI");
                return false;
            }

            // v7.07: 回退 v7.06 的「AI 窗矩形化 + 改 aiFloatLp.y/height 避让」——
            // 国产 ROM 在 updateViewLayout 改窗口矩形时会把整个浮层重算下移。
            // 恢复 v7.01/v7.05 已验证方案：全屏 MATCH_PARENT 根窗恒定，
            // 只改内部 aiFloatPanel 的 height 缩短 + bottomMargin 加大（顶边固定、底边上抬）。
            // 弹窗/新浮窗的层级让出由 SidebarAccessibilityService 的窗口快照差集负责。
            // v7.03: 返回键在根容器直接拦截（浮层窗口独立，返回键不到 onBackPressed）。
            aiFloatRoot = new android.widget.FrameLayout(this) {
                @Override
                public boolean dispatchKeyEvent(android.view.KeyEvent ev) {
                    if (aiFloatShown && ev.getKeyCode() == android.view.KeyEvent.KEYCODE_BACK) {
                        // v7.10: 长按菜单开着时放行返回键，让菜单自身关闭，不连浮层一起收
                        if (isFloatAttachedMenuActive()) return super.dispatchKeyEvent(ev);
                        // v7.11: 返回键走「窗内次级层 → WebView 历史 → 收浮层」逐级消费链
                        if (ev.getAction() == android.view.KeyEvent.ACTION_DOWN) handleFloatBack();
                        return true;
                    }
                    return super.dispatchKeyEvent(ev);
                }
            };
            aiFloatRoot.setBackgroundColor(android.graphics.Color.TRANSPARENT);
            aiFloatRoot.setOnTouchListener((v, ev) -> {
                if (ev.getAction() == android.view.MotionEvent.ACTION_DOWN) {
                    sLastFloatTouchAt = System.currentTimeMillis();
                }
                // v6.98: 除「面板本身」与「键盘」外，任何触摸都收起浮层。
                // 用几何坐标精确判定：DOWN 落在面板矩形之外才算窗外。
                if (consoleTapOutsideHide && ev.getAction() == android.view.MotionEvent.ACTION_DOWN) {
                    // v7.10: 附属菜单弹出期间豁免点窗外收起（点击菜单项/菜单外先关菜单）
                    if (isFloatAttachedMenuActive()) {
                        logD(TAG_AI_FLOAT, "outside tap suppressed (attached menu active)");
                        return false;
                    }
                    boolean insidePanel = false;
                    if (aiFloatPanel != null) {
                        float x = ev.getX();
                        float y = ev.getY();
                        insidePanel = x >= aiFloatPanel.getLeft() && x <= aiFloatPanel.getRight()
                                && y >= aiFloatPanel.getTop() && y <= aiFloatPanel.getBottom();
                    }
                    // v7.50: 横屏右半屏工作台/九键与左半屏 AI 窗同属一个工作区，点右半屏不收浮层
                    if (isAiLandscape()) {
                        int halfW = aiFloatRoot.getWidth() > 0
                                ? aiFloatRoot.getWidth() / 2
                                : getResources().getDisplayMetrics().widthPixels / 2;
                        if (ev.getX() >= halfW) insidePanel = true;
                    }
                    if (!insidePanel) {
                        logD(TAG_AI_FLOAT, "outside tap -> collapse");
                        collapseAiFloat();
                    }
                }
                // 返回 false：事件继续下发到下层前台应用，收起后当次触摸也不浪费
                return false;
            });

            // 面板卡片容器：圆角/尺寸/位置作用于此，承载真正的 UI（ui=buildUi 的 frame）
            aiFloatPanel = new android.widget.FrameLayout(this);
            aiFloatPanel.addView(ui, new android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            // v8.85: 回归最初方案——独立浮窗大按钮覆盖 AI 窗，入口只在侧栏汉堡栏
            attachAiVoiceBubble();
            aiFloatRoot.addView(aiFloatPanel);

            // TYPE_APPLICATION_OVERLAY：系统浮层，盖在前台应用上方、不影响其运行。
            // 不加 FLAG_NOT_FOCUSABLE → WebView 可聚焦、可弹键盘（IME token 来自浮层窗口）。
            int type = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O
                    ? android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : android.view.WindowManager.LayoutParams.TYPE_PHONE;
            aiFloatLp = new android.view.WindowManager.LayoutParams(
                    android.view.WindowManager.LayoutParams.MATCH_PARENT,
                    android.view.WindowManager.LayoutParams.MATCH_PARENT,
                    type,
                    android.view.WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                            | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            // v6.95: 去掉 FLAG_LAYOUT_NO_LIMITS——它让浮层窗口无视系统窗口
                            // 边界，getWindowVisibleDisplayFrame 拿不到键盘高度，键盘避让失效。
                            | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | android.view.WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                    android.graphics.PixelFormat.TRANSLUCENT);
            aiFloatLp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
            aiFloatLp.x = 0; aiFloatLp.y = 0;
            // v6.98: ADJUST_NOTHING——浮层高度保持恒定，键盘避让完全由 installImeAwarePanel
            // 手动上移面板承担。ADJUST_RESIZE 会让浮层 root 随 IME 被压缩，导致基准 height 漂移、
            // 且在部分 ROM 上与手动 bottomMargin 双重叠加；恒高 + 手动避让最可控。
            aiFloatLp.softInputMode = android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;
            aiWm.addView(aiFloatRoot, aiFloatLp);
            // v7.54: 根窗尺寸变化（系统旋转后重排 MATCH_PARENT 根窗）时自动重算布局——
            // 兜住 onConfigurationChanged 与 Display 尺寸更新时机错位导致横竖屏几何失效。
            aiLastFloatRootW = 0;
            aiLastFloatRootH = 0;
            aiFloatRoot.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                int nw = r - l, nh = b - t;
                if (nw <= 0 || nh <= 0) return;
                if (nw == aiLastFloatRootW && nh == aiLastFloatRootH) return;
                aiLastFloatRootW = nw;
                aiLastFloatRootH = nh;
                if (!aiFloatShown || !consoleFloatingApplied) return;
                v.post(() -> {
                    if (!aiFloatShown) return;
                    try { applyFloatingWindow(); } catch (Throwable ignored) {}
                    clampPanelToSafeTop();
                });
            });
            aiFloatShown = true;
            aiImeInsetsGot = false;
            aiImeInsetsInstalled = null;   // v7.52: 新根重新挂 insets 监听
            logD(TAG_AI_FLOAT, "added TYPE_APPLICATION_OVERLAY root");
            installDisplayRotationWatcher();   // v7.55: 全局显示旋转监听（后台也能实时感知横竖屏）
            notifyFloatYieldSnapshot();
            // v8.49 P0-2: 横屏首挂 AI 窗时同步呼出右半屏工作台
            if (isAiLandscape()) {
                try { ru.queuejw.lumetro.components.freeform.WorkbenchManager.showWorkbench(); }
                catch (Throwable ignored) {}
            }

            // Activity 自身窗口彻底透明 + 退到后台，让原来的前台应用回到前台，浮层盖其上
            android.view.Window win = getWindow();
            if (win != null) {
                win.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
                win.setDimAmount(0f);
            }
            return true;
        } catch (Throwable t) {
            logD(TAG_AI_FLOAT, "setupAiFloat err=" + t);
            aiFloatShown = false;
            // 关键：addView 失败时 ui 已被 addView 进 aiFloatPanel，必须摘出来，
            // 否则 onCreate 把 ui set 到 Activity 会抛「已有一个 parent」。
            try { if (aiFloatPanel != null && ui.getParent() == aiFloatPanel) aiFloatPanel.removeView(ui); } catch (Throwable ignored) {}
            return false;
        }
    }

    /** v6.93: 把 AI 窗参数作用到系统浮层的面板容器（而非 Activity 窗口）。 */
    private void applyFloatingWindow() {
        applyFloatingWindow(false);
    }

    private void applyFloatingWindow(boolean force) {
        try {
            android.content.SharedPreferences sp = getSharedPreferences(PREFS_WORKBENCH_F, MODE_PRIVATE);
            // v6.95: 忽略旧的 console_floating_enabled——开关已从设置页移除。浮层恒挂载，
            // 否则历史残留的 false 会走到 removeView 分支把全部 UI（含设置入口）撤掉。
            // v6.98: 点窗外收起改为恒定行为——除浮层面板本身与键盘外，任何触摸/按键都收起浮层。
            // 不再读取旧 console_tap_outside_hide 开关（已移除），避免历史 false 让窗外点击失效。
            consoleTapOutsideHide = true;

            float wRatio = sp.getFloat("app_list_width_ratio", 0.85f);
            float hRatio = sp.getFloat("app_list_height_ratio", 0.9f);
            // v7.49: 一次性迁移上版本遗留的 100% 高度——旧数据不再把汉堡顶进状态栏。
            // 用户之后主动调回 100% 时仍有运行时安全上限兜底。
            if (!sp.getBoolean("ai_height_migrated_v749", false)) {
                android.content.SharedPreferences.Editor ed = sp.edit()
                        .putBoolean("ai_height_migrated_v749", true);
                if (hRatio >= 0.99f) {
                    hRatio = 0.90f;
                    ed.putFloat("app_list_height_ratio", 0.90f);
                    logD(TAG_AI_FLOAT, "migrate legacy 100% height -> 90%");
                }
                ed.apply();
            }
            int vOffset = sp.getInt("app_list_vertical_offset", 0);
            int radius = sp.getInt("app_list_corner_radius", 24);
            float panelAlpha = Math.min(Math.max(sp.getFloat("app_list_panel_alpha", 1.0f), 0.3f), 1.0f);
            float menuAlpha = Math.min(Math.max(sp.getFloat("ai_panel_menu_alpha", 1.0f), 0.3f), 1.0f);
            boolean blurEnabled = sp.getBoolean("ai_panel_background_blur", false);
            aiPanelAlpha = panelAlpha;
            aiPanelMenuAlpha = menuAlpha;
            aiPanelRadius = radius;
            aiPanelBlurEnabled = blurEnabled;

            if (!aiFloatShown || aiFloatPanel == null) {
                // 浮层未就绪（权限不足/异常）：退回 Activity 窗口悬浮，保证可用
                applyFallbackActivityWindow(wRatio, hRatio, vOffset, radius, panelAlpha);
                return;
            }

            int[] real = realDisplaySize();
            int screenW = real[0];
            int screenH = real[1];
            boolean landscape = isAiLandscape();
            boolean dirChanged = consoleFloatingApplied && landscape != aiLastAppliedLandscape;
            if (dirChanged) {
                // v7.54: 旋转后旧方向残留的键盘/可见高度缓存会继续压扁新方向面板
                //（横屏输入过再切竖屏、键盘已收，aiVisibleDiff 仍留着横屏键盘高度），清零重建。
                aiVisibleDiff = 0;
                aiVisibleBaseH = -1;
                aiImeInsetsHeight = 0;
                aiKeyboardHeight = 0;
            }
            aiLastAppliedLandscape = landscape;
            int statusBarH = aiStatusBarHeight();
            // v7.49: 以浮层根实际高度为准（首次未 layout 时退回 screenH）；
            // 若 root 覆盖全屏才需额外扣状态栏，否则 root 本身已在状态栏下沿，避免双重扣减/漏扣。
            int rootW = (aiFloatRoot != null && aiFloatRoot.getWidth() > 0)
                    ? aiFloatRoot.getWidth() : screenW;
            int rootH = (aiFloatRoot != null && aiFloatRoot.getHeight() > 0)
                    ? aiFloatRoot.getHeight() : screenH;
            // v7.52: 旋转瞬间 root 仍是旧方向的尺寸（横屏拿到竖屏 W/H 导致宽度只算 1/4、
            // 高度上限算错并反复校准）——方向与配置不一致时直接回退新屏幕尺寸。
            if ((rootW > rootH) != landscape) {
                rootW = screenW;
                rootH = screenH;
            }
            int safeTop = rootH >= screenH - 2 ? statusBarH : 0;
            int bottomPx = landscape ? 0 : dp(vOffset);
            int maxH = Math.max(1, rootH - safeTop - bottomPx);

            int wPx, hPx, gravity;
            if (landscape) {
                // v7.50: 横屏严格贴左半屏（LEFT 绝对靠左，不受 RTL/START 影响），
                // 右半屏留给工作台与九键，杜绝居中压住顶部标签。
                wPx = Math.max(1, rootW / 2);
                hPx = maxH;
                gravity = android.view.Gravity.BOTTOM | android.view.Gravity.LEFT;
            } else {
                // v7.07: 面板卡片贴底居中，垂直偏移把面板从底部往上顶；
                // 键盘避让只改 aiFloatPanel 的 height + bottomMargin（v7.01/v7.05 已验证）
                wPx = Math.max(1, (int) (screenW * Math.min(Math.max(wRatio, 0.5f), 1.0f)));
                hPx = Math.max(1, (int) (screenH * Math.min(Math.max(hRatio, 0.1f), 1.0f)));
                gravity = android.view.Gravity.BOTTOM | android.view.Gravity.CENTER_HORIZONTAL;
                if (hPx > maxH) {
                    logD(TAG_AI_FLOAT, "height clamped by status bar: " + hPx + " -> " + maxH);
                    hPx = maxH;
                }
            }
            // v7.52: 几何+外观完全一致时跳过重复应用（onWindowFocusChanged/onResume 等回调风暴
            // 会反复全量注入 4 个 WebView CSS + 遍历原生树 + 重建模糊窗，横屏常驻时造成卡顿）。
            String applyKey = wPx + "x" + hPx + "@" + gravity + "/" + bottomPx + "|"
                    + radius + "/" + panelAlpha + "/" + menuAlpha + "/" + blurEnabled + "/"
                    + landscape + "/" + activeSlot + "/" + vOffset;
            if (!force && consoleFloatingApplied && applyKey.equals(lastFloatApplyKey)) return;
            lastFloatApplyKey = applyKey;
            android.widget.FrameLayout.LayoutParams pp =
                    new android.widget.FrameLayout.LayoutParams(wPx, hPx);
            pp.gravity = gravity;
            pp.bottomMargin = bottomPx;
            aiFloatPanel.setLayoutParams(pp);
            // v7.08: 绝不对整个面板容器 setAlpha——那会让文字一起变淡。
            // alpha 只作用于底板背景色与 WebView 页面背景，前景文字/图标保持 100% 不透明。
            aiFloatPanel.setAlpha(1.0f);

            applyRootCorners(radius, panelAlpha);
            applyWebPanelAlpha(panelAlpha, menuAlpha);
            applyNativePanelAlpha(panelAlpha);
            applyNativeMenuAlpha(menuAlpha);
            installNativeAlphaHierarchyWatcher();
            if (searchPanel != null) searchPanel.setPanelAlpha(panelAlpha);
            ensureAiBlurWindow(blurEnabled, wPx, hPx, bottomPx, landscape);
            consoleFloatingApplied = true;
            installImeAwarePanel(wPx, hPx, landscape ? 0 : vOffset);
            if (dirChanged && aiFloatRoot != null) {
                try { aiFloatRoot.requestApplyInsets(); } catch (Throwable ignored) {}
            }
            // 首次调用时 root 可能尚未 layout，布局完成后用真实高度二次校准
            if (aiFloatRoot != null) aiFloatRoot.post(this::clampPanelToSafeTop);
            // v7.51: 老版横屏九键已移除，右半屏只保留顶部工作台条 + 底部手势条
            logD(TAG_AI_FLOAT, "apply w=" + wPx + " h=" + hPx + " bottom=" + bottomPx
                    + " landscape=" + landscape + " r=" + radius + " alpha=" + panelAlpha
                    + " blur=" + blurEnabled);
        } catch (Throwable t) {
            logD(TAG_AI_FLOAT, "applyFloatingWindow err=" + t);
        }
    }

    /** v6.93 兜底：系统浮层不可用时，退回 v6.92 的 Activity 窗口悬浮方案。 */
    private void applyFallbackActivityWindow(float wRatio, float hRatio, int vOffset,
                                             int radius, float panelAlpha) {
        try {
            android.view.Window win = getWindow();
            if (win == null) return;
            android.view.WindowManager.LayoutParams lp = win.getAttributes();
            int[] real = realDisplaySize();
            int screenW = real[0], screenH = real[1];
            boolean landscape = isAiLandscape();
            int bottomPx = landscape ? 0 : dp(vOffset);
            int wPx = landscape ? Math.max(1, screenW / 2)
                    : Math.max(1, (int) (screenW * Math.min(Math.max(wRatio, 0.5f), 1.0f)));
            int hPx = landscape ? screenH
                    : Math.max(1, (int) (screenH * Math.min(Math.max(hRatio, 0.1f), 1.0f)));
            int maxH = Math.max(1, screenH - aiStatusBarHeight() - bottomPx);
            if (hPx > maxH) hPx = maxH;
            lp.width = wPx; lp.height = hPx;
            lp.gravity = landscape
                    ? (android.view.Gravity.BOTTOM | android.view.Gravity.LEFT)
                    : (android.view.Gravity.BOTTOM | android.view.Gravity.CENTER_HORIZONTAL);
            lp.x = 0; lp.y = -bottomPx;
            lp.dimAmount = 0f;
            lp.flags &= ~android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND;
            // v7.08: 回退窗口也不整体 setAlpha，底板颜色由 applyRootCorners 单独 alpha 化
            lp.alpha = 1.0f;
            if (consoleTapOutsideHide) {
                lp.flags |= android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | android.view.WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
            }
            lp.flags |= android.view.WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER;
            win.setAttributes(lp);
            win.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            applyRootCorners(radius, panelAlpha);
            applyWebPanelAlpha(panelAlpha, aiPanelMenuAlpha);
            applyNativePanelAlpha(panelAlpha);
            applyNativeMenuAlpha(aiPanelMenuAlpha);
            installNativeAlphaHierarchyWatcher();
            consoleFloatingApplied = true;
        } catch (Throwable ignored) {}
    }

    /** v7.55: 全局默认显示器——用 DisplayManager 的 display 0，避免 Activity 退后台后
     *  WindowManager 里绑定的 display 信息滞后（横屏被误判成竖屏 → 居中/高度按 0.9 屏算）。 */
    private android.view.Display globalDefaultDisplay() {
        try {
            android.hardware.display.DisplayManager dmgr =
                    (android.hardware.display.DisplayManager) getApplicationContext()
                            .getSystemService(DISPLAY_SERVICE);
            if (dmgr != null) {
                android.view.Display d = dmgr.getDisplay(android.view.Display.DEFAULT_DISPLAY);
                if (d != null) return d;
            }
        } catch (Throwable ignored) {}
        try { if (aiWm != null) return aiWm.getDefaultDisplay(); } catch (Throwable ignored) {}
        return null;
    }

    /** v7.53/v7.55: 真实显示宽高（全局默认显示器优先，旋转后不依赖可能滞后的 Activity resources）。 */
    private int[] realDisplaySize() {
        try {
            android.view.Display d = globalDefaultDisplay();
            if (d != null) {
                android.graphics.Point p = new android.graphics.Point();
                d.getRealSize(p);
                if (p.x > 0 && p.y > 0) return new int[]{p.x, p.y};
            }
        } catch (Throwable ignored) {}
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        return new int[]{dm.widthPixels, dm.heightPixels};
    }

    /** v7.53/v7.55: 横屏判定——全局显示器旋转角优先（90/270 即横屏，系统全局实时，
     *  不依赖后台 Activity 的配置/资源），再看真实尺寸、浮层根尺寸、配置方向。 */
    private boolean isAiLandscape() {
        // 1) 全局默认显示器的旋转角 / 真实尺寸
        try {
            android.view.Display d = globalDefaultDisplay();
            if (d != null) {
                int rot = d.getRotation();
                if (rot == android.view.Surface.ROTATION_90
                        || rot == android.view.Surface.ROTATION_270) return true;
                android.graphics.Point p = new android.graphics.Point();
                d.getRealSize(p);
                if (p.x > 0 && p.y > 0 && p.x != p.y) return p.x > p.y;  // 兼容平板横屏
                if (rot == android.view.Surface.ROTATION_0
                        || rot == android.view.Surface.ROTATION_180) return false;
            }
        } catch (Throwable ignored) {}
        // 2) 浮层根实际宽高
        try {
            if (aiFloatRoot != null) {
                int rw = aiFloatRoot.getWidth();
                int rh = aiFloatRoot.getHeight();
                if (rw > 0 && rh > 0) return rw > rh;
            }
        } catch (Throwable ignored) {}
        // 3) 配置方向
        try {
            android.content.res.Configuration cfg = getResources().getConfiguration();
            if (cfg != null) {
                if (cfg.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) return true;
                if (cfg.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT) return false;
            }
        } catch (Throwable ignored) {}
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        return dm.widthPixels > dm.heightPixels;
    }

    /** v7.55: 监听全局显示旋转——浮层模式下 Activity 已退后台，onConfigurationChanged
     *  可能延迟/不回调，导致横竖屏后浮层保留旧方向几何（横屏仍居中、高度按竖屏算）。
     *  旋转回调后立即与延迟一拍各重算一次（等根窗 relayout 完成）。 */
    private void installDisplayRotationWatcher() {
        if (aiDisplayListener != null) return;
        try {
            android.hardware.display.DisplayManager dmgr =
                    (android.hardware.display.DisplayManager) getApplicationContext()
                            .getSystemService(DISPLAY_SERVICE);
            if (dmgr == null) return;
            try {
                android.view.Display d0 = globalDefaultDisplay();
                if (d0 != null) aiLastDisplayRotation = d0.getRotation();
            } catch (Throwable ignored) {}
            aiDisplayListener = new android.hardware.display.DisplayManager.DisplayListener() {
                @Override public void onDisplayAdded(int displayId) {}
                @Override public void onDisplayRemoved(int displayId) {}
                @Override public void onDisplayChanged(int displayId) {
                    if (displayId != android.view.Display.DEFAULT_DISPLAY) return;
                    int rot = -1;
                    try {
                        android.view.Display d = globalDefaultDisplay();
                        if (d == null) return;
                        rot = d.getRotation();
                    } catch (Throwable ignored) { return; }
                    if (rot == aiLastDisplayRotation) return;
                    aiLastDisplayRotation = rot;
                    ui.post(() -> {
                        if (!aiFloatShown) return;
                        try { applyFloatingWindow(); } catch (Throwable ignored) {}
                        ui.postDelayed(() -> {
                            if (!aiFloatShown) return;
                            try { applyFloatingWindow(); } catch (Throwable ignored) {}
                            clampPanelToSafeTop();
                        }, 160);
                    });
                }
            };
            dmgr.registerDisplayListener(aiDisplayListener, ui);
        } catch (Throwable ignored) {}
    }

    /** v7.49: 状态栏高度多来源取最大值（避免浮层 Context 下 WindowInsets 返回 0 导致漏扣）。 */
    private int aiStatusBarHeight() {
        int h = 0;
        try {
            h = ru.queuejw.lumetro.utils.ScreenUtil.INSTANCE.getStatusBarHeight(this, false);
        } catch (Throwable ignored) {}
        try {
            int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
            if (id > 0) h = Math.max(h, getResources().getDimensionPixelSize(id));
        } catch (Throwable ignored) {}
        return Math.max(0, h);
    }

    /** v7.49/v7.50: 布局完成后用浮层根真实尺寸二次校准安全上限与横屏左半屏几何。 */
    private void clampPanelToSafeTop() {
        try {
            if (aiFloatRoot == null || aiFloatPanel == null) return;
            int rootW = aiFloatRoot.getWidth();
            int rootH = aiFloatRoot.getHeight();
            if (rootH <= 0) return;
            // v7.54: 旋转瞬间 root 可能仍是旧方向尺寸（横屏切竖屏时 rootH 只有竖屏宽度），
            // 拿它当上限会把刚设好的竖屏面板高度直接截半 —— 方向不符时按真实屏幕尺寸校准。
            int[] real = realDisplaySize();
            boolean landscape = isAiLandscape();
            if ((rootW > rootH) != landscape) {
                rootW = real[0];
                rootH = real[1];
            }
            int screenH = real[1];
            int safeTop = rootH >= screenH - 2 ? aiStatusBarHeight() : 0;
            android.widget.FrameLayout.LayoutParams pp =
                    (android.widget.FrameLayout.LayoutParams) aiFloatPanel.getLayoutParams();
            if (pp == null) return;
            boolean changed = false;
            if (landscape) {
                int wantGravity = android.view.Gravity.BOTTOM | android.view.Gravity.LEFT;
                int wantW = Math.max(1, rootW / 2);
                if (pp.gravity != wantGravity) { pp.gravity = wantGravity; changed = true; }
                if (pp.width != wantW) { pp.width = wantW; changed = true; }
                if (aiPanelBaseBottom >= 0 && pp.bottomMargin != aiPanelBaseBottom) {
                    pp.bottomMargin = aiPanelBaseBottom;
                    changed = true;
                }
            }
            int maxH = Math.max(1, rootH - safeTop - pp.bottomMargin);
            if (pp.height > maxH) {
                logD(TAG_AI_FLOAT, "post-layout clamp " + pp.height + " -> " + maxH
                        + " rootH=" + rootH + " safeTop=" + safeTop + " bottom=" + pp.bottomMargin);
                pp.height = maxH;
                aiPanelBaseHeight = maxH;
                changed = true;
            }
            if (!changed) return;
            aiFloatPanel.setLayoutParams(pp);
            if (aiBlurLp != null && aiBlurView != null) {
                aiBlurLp.height = pp.height;
                if (landscape) {
                    aiBlurLp.width = pp.width;
                    aiBlurLp.gravity = pp.gravity;
                }
                try { aiWm.updateViewLayout(aiBlurView, aiBlurLp); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    /**
     * v6.93: 键盘避让。系统浮层不走 Activity 的 adjustResize，
     * 这里监听根容器可视高度变化（=软键盘高度），把面板整体上移，避免输入框被遮。
     */
    private int aiPanelBaseBottom = -1;
    private int aiPanelBaseHeight = -1;   // v6.99: 面板无键盘时的基准高度（顶边固定用）
    private int aiKeyboardHeight = 0;
    private int aiVisibleBaseH = -1;       // v6.99: 浮层可见区域历史最大值（=键盘收起态）
    private int aiImeInsetsHeight = 0;     // v7.01: 原生 WindowInsets.Type.ime() 读到的键盘高度（主来源，含工具栏）
    private int aiVisibleDiff = 0;         // v7.01: visibleFrame 差值（轮询缓存，兜底来源）
    private android.view.View aiImeInsetsInstalled; // v7.01: 已装 insets listener 的 root，防重复安装
    private volatile boolean aiImeInsetsGot = false; // v7.52: 已收到过 insets 回调 → 停掉兜底轮询
    private android.view.ViewTreeObserver.OnGlobalLayoutListener aiImeLayoutListener; // 兼容 onDestroy 清理
    private Runnable aiImePollRunnable;   // 浮层显示期间的键盘高度轮询

    /**
     * v6.99: 读取 IME 窗口高度作为交叉校验。
     * 仅作辅助——部分 ROM 上 hidden API 受限/含导航栏偏差，故主算法用 visibleFrame 差值。
     * @return >=0 键盘高度（0=收起）；-1=不可用。
     */
    private int getImeReflectHeight() {
        try {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm == null) return -1;
            java.lang.reflect.Method m = android.view.inputmethod.InputMethodManager.class
                    .getDeclaredMethod("getInputMethodWindowVisibleHeight");
            m.setAccessible(true);
            int h = (Integer) m.invoke(imm);
            return h > 0 ? h : 0;
        } catch (Throwable t) { return -1; }
    }

    /**
     * v7.01 根治：在浮层 root 上装原生 WindowInsets 监听，直接读系统分发给本窗口的
     * ime().bottom —— 这是含工具栏/候选栏的真实键盘高度，是官方 API，既不依赖反射
     * （getInputMethodWindowVisibleHeight 在高 targetSdk 被隐藏 API 拦截返回 -1），
     * 也不依赖 visibleFrame 差值（浮层 ADJUST_NOTHING 时差值不含键盘）。
     * 回调即时触发 → 不等轮询，避免键盘弹出与面板上抬不同步。
     */
    private void installImeInsetsListener() {
        if (aiFloatRoot == null || aiImeInsetsInstalled == aiFloatRoot) return;
        if (android.os.Build.VERSION.SDK_INT < 30) return;   // Type.ime() 需 API 30+
        try {
            aiFloatRoot.setOnApplyWindowInsetsListener((v, insets) -> {
                try {
                    android.graphics.Insets ime =
                            insets.getInsets(android.view.WindowInsets.Type.ime());
                    aiImeInsetsGot = true;   // v7.52: insets 通道已生效，兜底轮询自动退出
                    int newIme = ime.bottom;
                    boolean changed = newIme != aiImeInsetsHeight;
                    aiImeInsetsHeight = newIme;
                    if (changed) {
                        updateKeyboardLift();
                        logD(TAG_AI_FLOAT, "ime insets=" + aiImeInsetsHeight);
                    }
                } catch (Throwable t) { logD(TAG_AI_FLOAT, "ime insets err=" + t); }
                return insets;   // 不消费，继续分发给子 View
            });
            aiImeInsetsInstalled = aiFloatRoot;
            // 主动请求一次 insets，确保已弹出的键盘也能被立刻读到
            aiFloatRoot.requestApplyInsets();
        } catch (Throwable t) { logD(TAG_AI_FLOAT, "install ime insets err=" + t); }
    }

    /**
     * v7.01: 键盘高度统一合并——insets(主) / 反射 / visibleFrame 差值三来源取最大，
     * 加 45% 屏高上限滤异常、10% 下限滤抖，然后唯一出口 applyKeyboardLift。
     * insets 回调与轮询都走这里，保证同一套判定。
     */
    private void updateKeyboardLift() {
        if (aiFloatPanel == null) return;
        int reflect = getImeReflectHeight();
        int kb = Math.max(aiImeInsetsHeight, Math.max(aiVisibleDiff, reflect > 0 ? reflect : 0));
        int screenH = realDisplaySize()[1];   // v7.54: 用真实屏幕高度，旋转瞬间 resources 尺寸可能滞后
        int maxKb = screenH * 45 / 100;   // 上限：滤异常值/导航栏偏差
        if (kb > maxKb) kb = maxKb;
        int threshold = screenH * 10 / 100;   // 下限：滤状态栏/动画抖动
        if (kb < threshold) kb = 0;
        if (kb != aiKeyboardHeight) {
            aiKeyboardHeight = kb;
            applyKeyboardLift(kb);
        }
    }

    private void installImeAwarePanel(int wPx, int hPx, int vOffset) {
        if (aiFloatRoot == null || aiFloatPanel == null) return;
        aiPanelBaseBottom = dp(vOffset);
        aiPanelBaseHeight = hPx;   // v6.99: 记住无键盘基准高度，顶边固定、底边上抬
        installImeInsetsListener();   // v7.01: 主来源——原生 insets，即时回调
        if (aiImePollRunnable != null) return;   // 去重：onCreate/onNewIntent/focus 不重复轮询
        final int pollMs = android.os.Build.VERSION.SDK_INT >= 30 ? 500 : 250;
        aiImePollRunnable = new Runnable() {
            @Override public void run() {
                if (!aiFloatShown || aiFloatPanel == null || isFinishing() || isDestroyed()) {
                    aiImePollRunnable = null;   // 浮层收起/Activity 结束：停止轮询
                    return;
                }
                // v7.52: API30+ insets 回调已生效时退出兜底轮询（此前每 200ms 反射+读窗口+写日志
                // 常驻主线程，横屏常驻浮层时是持续掉帧来源）；仅在 insets 从未到达时低频兜底。
                if (android.os.Build.VERSION.SDK_INT >= 30 && aiImeInsetsGot) {
                    aiImePollRunnable = null;
                    return;
                }
                try {
                    // 兜底来源：visibleFrame 差值（键盘收起态基准 → 弹出态变小）
                    android.graphics.Rect r = new android.graphics.Rect();
                    aiFloatRoot.getWindowVisibleDisplayFrame(r);
                    int visibleH = r.height();
                    if (visibleH > 0) {
                        if (visibleH > aiVisibleBaseH) aiVisibleBaseH = visibleH;
                        aiVisibleDiff = aiVisibleBaseH - visibleH;
                    }
                    updateKeyboardLift();
                } catch (Throwable t) { logD(TAG_AI_FLOAT, "ime poll err=" + t); }
                ui.postDelayed(this, pollMs);
            }
        };
        ui.postDelayed(aiImePollRunnable, pollMs);
    }

    /**
     * v6.99: 键盘避让改为「顶边固定、底边上抬」——压缩面板高度而非整体上移。
     * 面板 gravity=BOTTOM：仅加大 bottomMargin 会让整个面板（含顶边）上移；
     * 现改为同时缩短 height（顶边不动、底边上抬到键盘之上），输入框随底边抬升露出。
     */
    /**
     * v8.89: 半透明长方形炫酷语音光条覆盖在 AI 窗 #prompt 上层（视觉穿透、右侧热区可点）；
     * 驾驶模式开启时每次打开 AI 窗默认激活语音输入。
     */
    private void attachAiVoiceBubble() {
        try {
            if (ru.queuejw.lumetro.components.core.ai.PendingStickyBar.isShown()) return;
            KeyboardVoiceBubble.prepare(this);
            KeyboardVoiceBubble.setMode(KeyboardVoiceBubble.MODE_STICKY, 0);
            KeyboardVoiceBubble.setHost(activeSlot == 0 ? searchVoiceHost : aiVoiceHost);
            KeyboardVoiceBubble.show(this);
            KeyboardVoiceBubble.bringToFront(true);
            aiVoiceHost.refreshInputRect();
            if (ru.queuejw.lumetro.components.core.ai.DriveModeController.isDriveMode()) {
                KeyboardVoiceBubble.autoStartVoice(this);
            }
        } catch (Throwable t) {
            logD(TAG_AI_FLOAT, "attachAiVoiceBubble err=" + t);
        }
    }

    /**
     * v8.91: 驾驶模式开启时切换页面会更换输入框、IME 重绑导致语音输入终止。
     * 按用户建议「切页时重新弹出键盘顺带触发语音输入」：先复位旧录音态、收掉旧键盘，
     * 再对新输入框强制弹出键盘并自动重新激活语音（幂等、带 IME 就绪重试）。
     */
    private void restartKeyboardAndDriveVoice(String tag) {
        if (!ru.queuejw.lumetro.components.core.ai.DriveModeController.isDriveMode()) return;
        if (!aiFloatShown || ru.queuejw.lumetro.components.core.ai.PendingStickyBar.isShown()) return;
        KeyboardVoiceBubble.resetVoiceForPageSwitch();
        try {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null && aiFloatRoot != null) {
                imm.hideSoftInputFromWindow(aiFloatRoot.getWindowToken(), 0);
            }
        } catch (Throwable ignored) {}
        ui.postDelayed(() -> {
            if (!ru.queuejw.lumetro.components.core.ai.DriveModeController.isDriveMode()
                    || !aiFloatShown) return;
            if (activeSlot == 0) {
                if (searchPanel != null && searchPanel.input() != null) {
                    focusAndForceImeFloat(searchPanel.input());
                }
            } else if (web != null) {
                focusPromptAndShowKeyboard(0);
            }
            attachAiVoiceBubble();
            ui.postDelayed(() -> {
                if (ru.queuejw.lumetro.components.core.ai.DriveModeController.isDriveMode()) {
                    attachAiVoiceBubble();
                    KeyboardVoiceBubble.autoStartVoice(this);
                }
            }, 420L);
            logD(TAG_AI_FLOAT, "drive page-switch IME restart slot=" + activeSlot + " from=" + tag);
        }, 200L);
    }

    private void applyKeyboardLift(int kb) {
        if (aiFloatPanel == null || aiPanelBaseHeight < 0) return;
        android.widget.FrameLayout.LayoutParams pp =
                (android.widget.FrameLayout.LayoutParams) aiFloatPanel.getLayoutParams();
        if (pp == null) return;
        int lift = Math.max(0, kb - aiPanelBaseBottom);
        // v7.07: 只改面板 LayoutParams，绝不动 aiFloatLp.y/height
        //（v7.04/v7.06 实证改窗口矩形会被国产 ROM 重算导致回避后下移）
        int newH = Math.max(1, aiPanelBaseHeight - lift);
        pp.height = newH;
        pp.bottomMargin = aiPanelBaseBottom + lift;
        aiFloatPanel.setLayoutParams(pp);
        // v7.08: 模糊窗口与面板矩形同步上抬（只改模糊窗口，不动 aiFloatLp）
        if (aiBlurView != null && aiBlurLp != null) {
            aiBlurLp.height = newH;
            aiBlurLp.y = -(aiPanelBaseBottom + lift);
            try { aiWm.updateViewLayout(aiBlurView, aiBlurLp); } catch (Throwable ignored) {}
        }
        logD(TAG_AI_FLOAT, "lift kb=" + kb + " h=" + newH
                + " bottom=" + (aiPanelBaseBottom + lift));
        // v8.89: 键盘弹出即对齐 #prompt 覆盖半透明光条；驾驶模式开启时默认激活语音输入。
        if (!ru.queuejw.lumetro.components.core.ai.PendingStickyBar.isShown()) {
            if (kb > 0) {
                attachAiVoiceBubble();
                if (ru.queuejw.lumetro.components.core.ai.DriveModeController.isDriveMode()) {
                    KeyboardVoiceBubble.autoStartVoice(this);
                }
            } else KeyboardVoiceBubble.hideBubbleOnly();
        }
    }

    /** v6.94: 只收起系统浮层本身，绝不触碰 Activity task（下方界面保持原样）。 */
    private void collapseAiFloat() {
        // v7.47: 新闻内嵌阅读器打开时，音量键/HOME/点窗外/外部窗口让出/系统事件等
        // 一律不得收起 AI 浮层——阅读器挂在 aiFloatRoot token 上，浮层一收网页即消失。
        if (NewsArticleReader.isActive()) {
            logD(TAG_AI_FLOAT, "collapse blocked by news reader");
            return;
        }
        if (!aiFloatShown) {
            // 回退 Activity 窗口模式（无系统浮层）：只能靠 task 退后台来收起窗口。
            try { moveTaskToBack(true); } catch (Throwable ignored) {}
            return;
        }
        // v8.97: AI 窗每次真正隐藏后标记「对话」槽下次进入需开新会话；
        // 旧会话不删除，仍在后端历史会话里按原样打开。
        chatNewSessionOnOpen = true;
        // 浮层是独立系统窗口，底下可能是微信/桌面，也可能是刚从浮层里点开的
        // 「启动器设置」等普通 Activity。此处若调 moveTaskToBack，会把整个 task
        // （含这些界面）一起退后台 —— 即「外部操作连设置界面一起隐藏」。
        // 正确语义：只 removeView 浮层，露出下方原界面，task 状态一律不动。
        // v7.03: 收起时主动收键盘——否则安全键盘/输入法窗口可能残留在浮层之下。
        try {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            long _now = android.os.SystemClock.elapsedRealtime();
            if (imm != null && aiFloatRoot != null
                    && _now - sLastHideImeAt >= 400L) {
                sLastHideImeAt = _now;
                imm.hideSoftInputFromWindow(aiFloatRoot.getWindowToken(), 0);
            }
        } catch (Throwable ignored) {}
        // v7.08: 模糊窗口随 AI 窗一起收起，但保留 lp 供 ensureAiFloatShown 原样重挂
        if (aiBlurView != null) {
            try { aiWm.removeView(aiBlurView); } catch (Throwable ignored) {}
        }
        try {
            aiWm.removeView(aiFloatRoot);
        } catch (Throwable t) {
            logD(TAG_AI_FLOAT, "removeView err=" + t);
        }
        aiFloatShown = false;
        // v8.85: 浮层收起时收掉独立浮窗大按钮与朗读面板，停掉正在播报的朗读
        TtsSettingsSheet.close(aiFloatPanel);
        KeyboardVoiceBubble.hide();
        AiSpeaker.stop(this);
        notifyFloatYieldClear();
        // v7.46: 关闭 AI 窗后所有界面状态复位（tab 回「快捷」、新闻回主页、清空输入/抽屉/滚动）
        try { if (searchPanel != null) searchPanel.resetOnCollapse(); } catch (Throwable ignored) {}
        // v6.98: 收起时停键盘轮询、面板复位到基准位置，避免下次呼出残留键盘偏移
        if (aiImePollRunnable != null) {
            ui.removeCallbacks(aiImePollRunnable);
            aiImePollRunnable = null;
        }
        aiKeyboardHeight = 0;
        aiVisibleBaseH = -1;   // v6.99: 下次呼出重新采集可见基准
        aiImeInsetsHeight = 0;  // v7.01: 清 insets 缓存，下次呼出重新读真实键盘高度
        aiImeInsetsGot = false; // v7.52: 重新呼出后重新等待 insets 回调（否则兜底轮询会被误停）
        aiVisibleDiff = 0;      // v7.01: 清差值缓存
        if (aiFloatPanel != null && aiPanelBaseBottom >= 0) {
            try {
                android.widget.FrameLayout.LayoutParams pp =
                        (android.widget.FrameLayout.LayoutParams) aiFloatPanel.getLayoutParams();
                if (pp != null) {
                    pp.bottomMargin = aiPanelBaseBottom;
                    if (aiPanelBaseHeight > 0) pp.height = aiPanelBaseHeight;
                    aiFloatPanel.setLayoutParams(pp);
                }
            } catch (Throwable ignored) {}
        }
        // v8.49 P0-2: 横屏下 AI 窗与右半屏工作台同属一个工作区，同步隐藏。
        // 此时 aiFloatShown 已 false，WorkbenchManager.hideWorkbench() 的回联不会递归。
        if (isAiLandscape()) {
            try { ru.queuejw.lumetro.components.freeform.WorkbenchManager.hideWorkbench(); }
            catch (Throwable ignored) {}
        }
        logD(TAG_AI_FLOAT, "collapsed (float only, task untouched)");
    }

    /** v7.12: 浮层内弹窗不改「收起浮层」，而是提升弹窗自身的窗口属性：
     *  AlertDialog 默认 TYPE_APPLICATION_ATTACHED_DIALOG(1003) 挂在 Activity 窗口下，
     *  z-order 低于 2038 的 AI 浮层；改为同类型 TYPE_APPLICATION_OVERLAY 后，
     *  后 addView 的弹窗天然排在 aiFloatRoot 之上，浮层全程保持不动。
     *  必须在 Dialog.show() 之前调用，否则窗口已 attach 无法改 type。 */
    public static void prepareFloatDialog(android.app.Dialog d) {
        if (d == null) return;
        try {
            android.view.Window w = d.getWindow();
            if (w == null) return;
            w.setType(android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY);
            android.view.WindowManager.LayoutParams lp = w.getAttributes();
            lp.token = null;   // 脱离宿主 Activity 窗口，避免被同 type 2038 浮层盖住
            lp.flags = lp.flags | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
            w.setAttributes(lp);
            logD(TAG_AI_FLOAT, "dialog promoted to 2038 overlay");
        } catch (Throwable t) {
            logD(TAG_AI_FLOAT, "prepareFloatDialog err=" + t);
        }
    }

    /** v7.20: 含输入控件的浮层弹窗（重命名/自定义 Intent/搜索应用）改为
     *  TYPE_APPLICATION_ATTACHED_DIALOG 挂到 aiFloatRoot 的窗口 token 上：
     *  z-order 天然高于 2038 浮层，同时共享 IME token，点输入法唤起键盘时
     *  不会因 token=null 的独立 2038 窗口失焦而被系统 dismiss。 */
    public static void prepareInputDialog(android.app.Dialog d) {
        if (d == null) return;
        try {
            android.view.Window w = d.getWindow();
            if (w == null) return;
            WebConsoleActivity a = sInstance.get();
            android.os.IBinder token = (a != null && a.aiFloatRoot != null)
                    ? a.aiFloatRoot.getWindowToken() : null;
            if (token != null) {
                w.setType(android.view.WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG);
                android.view.WindowManager.LayoutParams lp = w.getAttributes();
                lp.token = token;
                lp.flags = lp.flags | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
                lp.softInputMode = android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE;
                w.setAttributes(lp);
                logD(TAG_AI_FLOAT, "input dialog attached to aiFloatRoot token");
            } else {
                prepareFloatDialog(d);
            }
        } catch (Throwable t) {
            logD(TAG_AI_FLOAT, "prepareInputDialog err=" + t);
            try { prepareFloatDialog(d); } catch (Throwable ignored) {}
        }
    }

    /** v7.18: 把设置类 Activity 窗口统一提升为独立 2038 浮层，彻底消除被 AI 悬浮窗遮挡。 */
    public static void applyFloatCompat(android.app.Activity activity) {
        if (activity == null) return;
        try {
            android.view.Window w = activity.getWindow();
            if (w == null) return;
            w.setType(android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY);
            android.view.WindowManager.LayoutParams lp = w.getAttributes();
            lp.token = null;
            lp.flags = lp.flags | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
            w.setAttributes(lp);
            logD(TAG_AI_FLOAT, "activity promoted to 2038 overlay: " + activity.getClass().getSimpleName());
        } catch (Throwable t) {
            logD(TAG_AI_FLOAT, "applyFloatCompat err=" + t);
        }
    }

    /** v7.12: 浮层内所有 AlertDialog 的统一 show 入口：提升层级 + 应用次级菜单透明度。 */
    public static android.app.AlertDialog showFloatingDialog(android.app.AlertDialog.Builder b) {
        android.app.AlertDialog d = b.create();
        prepareFloatDialog(d);
        d.show();
        applyMenuAlphaToDialog(d);
        return d;
    }

    /** v7.12: AI 浮层自身是否持有焦点——弹窗/其它窗口在上时返回 false，
     *  返回键应交给上层窗口，无障碍服务不越权拦截。 */
    public static boolean isFloatFocused() {
        WebConsoleActivity a = sInstance.get();
        return a != null && a.aiFloatShown && a.aiFloatRoot != null && a.aiFloatRoot.hasFocus();
    }

    /** v7.19: 在 AI 浮层最上层显示提示条；浮层不可用时返回 false 让调用方回退系统 Toast。
     *  不新增 WindowManager 窗口，因此不会触发无障碍窗口快照差集导致浮层自收。 */
    public static boolean showFloatToast(Context ctx, String text) {
        WebConsoleActivity a = sInstance.get();
        if (a == null || !a.aiFloatShown || a.aiFloatRoot == null || a.aiWm == null || text == null) return false;
        try {
            a.ui.post(() -> {
                try {
                    if (a.floatToastView != null && a.floatToastView.getParent() == a.aiFloatRoot) {
                        a.aiFloatRoot.removeView(a.floatToastView);
                    }
                    android.widget.TextView tv = new android.widget.TextView(a);
                    tv.setText(text);
                    tv.setTextColor(0xFFFFFFFF);
                    tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f);
                    tv.setGravity(android.view.Gravity.CENTER);
                    tv.setPadding(a.dp(16), a.dp(9), a.dp(16), a.dp(9));
                    android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
                    gd.setColor(0xEE26262A);
                    gd.setCornerRadius(a.dp(10));
                    gd.setStroke(a.dp(1), 0x44FFFFFF);
                    tv.setBackgroundDrawable(gd);
                    android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT);
                    lp.gravity = android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL;
                    lp.topMargin = a.dp(56);
                    a.aiFloatRoot.addView(tv, lp);
                    a.floatToastView = tv;
                    a.ui.postDelayed(() -> {
                        if (a.floatToastView == tv && tv.getParent() == a.aiFloatRoot) {
                            a.aiFloatRoot.removeView(tv);
                            a.floatToastView = null;
                        }
                    }, 2400L);
                } catch (Throwable ignored) {}
            });
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** v7.17: AI悬浮窗外观设置改动后，从任意 Activity 即时刷新浮层底板与快捷栏/上方对话框。 */
    public static void refreshFloatAppearance() {
        WebConsoleActivity a = sInstance.get();
        if (a == null) return;
        a.applyFloatAppearance();
    }

    private void applyFloatAppearance() {
        try { applyConsoleAlphaFromPrefs(); } catch (Throwable ignored) {}
        try { if (searchPanel != null) searchPanel.applyAppearance(); } catch (Throwable ignored) {}
        try { applySlotBarAppearance(); } catch (Throwable ignored) {}
    }

    /** v7.19: 输入框下方的底部槽切换栏 DIY（显隐/底色/不透明度/圆角/字号/选中色/背景图）。 */
    private void applySlotBarAppearance() {
        if (slotBar == null) return;
        try {
            ru.queuejw.lumetro.components.freeform.WorkbenchStyle style =
                    new ru.queuejw.lumetro.components.freeform.WorkbenchStyle(this);
            float winAlpha = Math.min(Math.max(aiPanelAlpha, 0.3f), 1.0f);
            float eff = winAlpha * (style.getSlotBarAlpha() / 100f);
            slotBar.setVisibility(style.getSlotBarVisible() ? View.VISIBLE : View.GONE);
            int rgb = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                    .colorOf(style.getSlotBarColor()) & 0x00FFFFFF;
            android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
            gd.setColor((Math.round(eff * 255f) << 24) | rgb);
            if (style.getSlotBarCornerDp() > 0) gd.setCornerRadius(dp(style.getSlotBarCornerDp()));
            android.graphics.drawable.Drawable img = ru.queuejw.lumetro.components.freeform.StyleImageStore.INSTANCE
                    .background(this, ru.queuejw.lumetro.components.freeform.StyleImageStore.SLOT_BAR,
                            Math.round(style.getSlotBarAlpha() * winAlpha));
            slotBar.setBackgroundDrawable(img == null ? gd
                    : new android.graphics.drawable.LayerDrawable(
                            new android.graphics.drawable.Drawable[]{gd, img}));
            android.widget.LinearLayout.LayoutParams lp =
                    (android.widget.LinearLayout.LayoutParams) slotBar.getLayoutParams();
            if (lp != null) {
                lp.height = style.getSlotBarHeightDp() > 0 ? dp(style.getSlotBarHeightDp())
                        : ViewGroup.LayoutParams.WRAP_CONTENT;
                slotBar.setLayoutParams(lp);
            }
            updateSlotUi(activeSlot);
        } catch (Throwable ignored) {}
    }

    /** v6.93: 从后台重新呼出时确保浮层已挂载。 */
    private void ensureAiFloatShown() {
        if (aiFloatShown || aiFloatRoot == null || aiWm == null) return;
        try {
            // v7.08: 模糊窗口必须先于 AI 窗挂载（z-order 低于 AI 窗）
            if (aiBlurView != null && aiBlurLp != null) {
                aiWm.addView(aiBlurView, aiBlurLp);
            }
            aiWm.addView(aiFloatRoot, aiFloatLp);
            aiFloatShown = true;
            // v8.97: 若重开时直接停在「对话」槽，同样按隐藏→重开策略开启新会话
            if (chatNewSessionOnOpen && activeSlot == 1) {
                chatNewSessionOnOpen = false;
                ui.postDelayed(() -> rotateChatSlotSession(1), 260);
            }
            // v8.90: 新 AI 窗浮层排在光条之上，先强制提级两层语音浮窗，再挂宿主
            KeyboardVoiceBubble.bringToFront(true);
            attachAiVoiceBubble();
            // v7.52: 重挂后主动请求 insets，确保 insets 通道立即恢复（不依赖回落 500ms 轮询）
            try { aiFloatRoot.requestApplyInsets(); } catch (Throwable ignored) {}
            // v7.27/v7.46: 重挂浮层后整体复位，确保开启 AI 窗固定落在「快捷」界面
            try { if (searchPanel != null) searchPanel.resetOnCollapse(); } catch (Throwable ignored) {}
            logD(TAG_AI_FLOAT, "re-shown on resume");
            notifyFloatYieldSnapshot();
            // v8.49 P0-2: 横屏下 AI 窗与右半屏工作台同步显示；aiFloatShown 已 true，不递归。
            if (isAiLandscape()) {
                try { ru.queuejw.lumetro.components.freeform.WorkbenchManager.showWorkbench(); }
                catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            logD(TAG_AI_FLOAT, "re-show err=" + t);
        }
    }

    /** v7.06: 呼出/收起浮层时同步无障碍窗口快照基线（外部窗口出现即让出层级）。 */
    private void notifyFloatYieldSnapshot() {
        try {
            ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService svc =
                    ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService.getInstance();
            if (svc != null) svc.snapshotWindowsForFloatYield();
        } catch (Throwable ignored) {}
    }

    private void notifyFloatYieldClear() {
        try {
            ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService svc =
                    ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService.getInstance();
            if (svc != null) svc.clearFloatYieldSnapshot();
        } catch (Throwable ignored) {}
    }

    /** 给悬浮面板根视图画圆角背景 + 裁剪子视图溢出（WebView 不会戳出圆角）。
     *  v7.08: alpha 只进入底板背景色的 alpha 通道，文字/图标前景完全不透明。 */
    private void applyRootCorners(int radiusDp, float alpha) {
        if (consoleRootView == null) return;
        try {
            int r = dp(radiusDp);
            float a = Math.min(Math.max(alpha, 0.3f), 1.0f);
            // v7.14: AI 窗即九键面板 —— 套用「九键面板」设置里的底色 / 不透明度 / 背景图片
            int kbAlpha = 100;
            int rgb = 0x151517;
            ru.queuejw.lumetro.components.freeform.WorkbenchStyle wbStyle = null;
            try {
                wbStyle = new ru.queuejw.lumetro.components.freeform.WorkbenchStyle(this);
                kbAlpha = wbStyle.getKeyboardPanelAlpha();
                rgb = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                        .colorOf(wbStyle.getKeyboardPanelColor()) & 0x00FFFFFF;
            } catch (Throwable ignored) {}
            // v7.15: 九键面板底色/不透明度 + 窗口透明度统一为一套有效 alpha，
            // 并同步给 WebView 注入 CSS，避免底板与网页背景各算各的导致"不受控"。
            float eff = Math.min(Math.max(a * (kbAlpha / 100f), 0.0f), 1.0f);
            aiPanelRgb = rgb;
            aiPanelEffectiveAlpha = eff;
            int a255 = Math.round(eff * 255f);
            int bg = (a255 << 24) | rgb;
            int barBg = (a255 << 24) | rgb;

            // v7.52: AI 窗外框键帽——直接画在面板容器 aiFloatPanel 上并给内容留出内边距，
            // 让「键面 + 底唇/窗框」完整露出，不依赖 consoleRootView 的底板颜色。
            if (wbStyle != null && aiFloatPanel != null) {
                int winKeyStyle = wbStyle.getAiWindowKeycapStyle();
                if (winKeyStyle > 0) {
                    int depthDp = wbStyle.getAiWindowKeycapDepthDp();
                    int[] ins = ru.queuejw.lumetro.components.ui.keycap.UiKeycap
                            .windowInsetsPx(this, winKeyStyle, depthDp);
                    aiFloatPanel.setPadding(ins[0], ins[0], ins[0], ins[1]);
                    int kTop = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion.withAlpha(
                            ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                                    .colorOf(wbStyle.getAiWindowKeycapTopColor()), Math.round(eff * 100f));
                    int kBottom = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion.withAlpha(
                            ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                                    .colorOf(wbStyle.getAiWindowKeycapBottomColor()), Math.round(eff * 100f));
                    android.graphics.drawable.Drawable wd = ru.queuejw.lumetro.components.ui.keycap.UiKeycap
                            .windowDrawable(this, winKeyStyle, wbStyle.getAiWindowKeycapCornerDp(),
                                    depthDp, kTop, kBottom, wbStyle.getAiWindowKeycapFrameAlpha());
                    aiFloatPanel.setBackgroundDrawable(wd);
                    // 内容裁剪圆角跟随键帽内面（内缩后的圆角），避免戳出键帽轮廓
                    int innerR = Math.max(0, dp(wbStyle.getAiWindowKeycapCornerDp()) - ins[0]);
                    r = innerR;
                } else {
                    aiFloatPanel.setPadding(0, 0, 0, 0);
                    aiFloatPanel.setBackgroundDrawable(null);
                }
            }

            // v7.23: 对话槽(1)/模式槽(3) 若在各自侧边栏设置了「本槽背景」，
            // 原生底板让出透明，只由当前槽容器提供单层背景，避免与前端设置叠乘/冲突。
            boolean slotOwn = hasSlotOwnBg(activeSlot);
            if (slotOwn) {
                android.content.SharedPreferences sp = getSharedPreferences(PREFS_WORKBENCH_F, MODE_PRIVATE);
                int srgb = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                        .colorOf(sp.getString("slot_web_bg_" + activeSlot, "#151517")) & 0x00FFFFFF;
                int sAlpha = Math.max(0, Math.min(100, sp.getInt("slot_web_bg_alpha_" + activeSlot, 80)));
                int sbg = (Math.round(sAlpha / 100f * 255f) << 24) | srgb;
                consoleRootView.setBackgroundDrawable(null);
                for (int i = 0; i < slotContainers.length; i++) {
                    if (slotContainers[i] != null) {
                        slotContainers[i].setBackgroundColor(i == activeSlot ? sbg : android.graphics.Color.TRANSPARENT);
                    }
                }
            } else {
                android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
                gd.setColor(bg);
                gd.setCornerRadius(r);
                android.graphics.drawable.Drawable panelImg = null;
                try {
                    // 背景图同样受窗口透明度约束，防止调低窗口透明度时图片仍 100% 不透明
                    panelImg = ru.queuejw.lumetro.components.freeform.StyleImageStore.INSTANCE.background(
                            this, ru.queuejw.lumetro.components.freeform.StyleImageStore.KEYBOARD_PANEL,
                            Math.round(kbAlpha * a));
                } catch (Throwable ignored) {}
                if (panelImg != null) {
                    consoleRootView.setBackgroundDrawable(new android.graphics.drawable.LayerDrawable(
                            new android.graphics.drawable.Drawable[]{gd, panelImg}));
                } else {
                    consoleRootView.setBackgroundDrawable(gd);
                }
                // content/stage 原本也是 0xFF151517 实心底色：叠加会成倍加深透明度，
                // 统一改 TRANSPARENT，由 consoleRootView 单独提供一层底板颜色。
                if (aiPanelContent != null) aiPanelContent.setBackgroundColor(android.graphics.Color.TRANSPARENT);
                if (aiPanelStage != null) aiPanelStage.setBackgroundColor(android.graphics.Color.TRANSPARENT);
                // v7.22: 四个槽容器保持透明，背景只由 consoleRootView 单一底板承担，杜绝叠乘/不透明残留
                for (android.widget.FrameLayout sc : slotContainers) {
                    if (sc != null) sc.setBackgroundColor(android.graphics.Color.TRANSPARENT);
                }
            }
            // v7.19: 底部槽切换栏由 DIY 设置统一控制（底色/透明度/圆角/背景图）
            applySlotBarAppearance();
            if (android.os.Build.VERSION.SDK_INT >= 21) {
                final int clipR = r;
                consoleRootView.setClipToOutline(clipR > 0);
                if (clipR > 0) {
                    consoleRootView.setOutlineProvider(new android.view.ViewOutlineProvider() {
                        @Override public void getOutline(android.view.View v, android.graphics.Outline out) {
                            out.setRoundRect(0, 0, v.getWidth(), v.getHeight(), clipR);
                        }
                    });
                } else {
                    consoleRootView.setOutlineProvider(null);
                }
            }
        } catch (Throwable ignored) {}
    }

    /** v7.08: 注入 CSS 让 WebView 前端根节点背景透明，文字与控件前景保持原色。
     *  不改前端 HTML 文件（零缓存/后端红线影响），主题切换由两条 CSS 规则自动适配。 */
    private void applyWebPanelAlpha(float alpha) {
        applyWebPanelAlpha(alpha, aiPanelMenuAlpha);
    }

    /** v7.22: 实时计算有效 alpha（窗口透明度 × 快捷栏底板不透明度），
     *  避免懒加载槽 onPageFinished 早于 applyRootCorners 时拿到旧值。 */
    private String buildWebAlphaJs() {
        try {
            android.content.SharedPreferences sp = getSharedPreferences(PREFS_WORKBENCH_F, MODE_PRIVATE);
            float win = Math.min(Math.max(sp.getFloat("app_list_panel_alpha", 1.0f), 0.3f), 1.0f);
            int kbPct = new ru.queuejw.lumetro.components.freeform.WorkbenchStyle(this).getKeyboardPanelAlpha();
            aiPanelAlpha = win;
            aiPanelEffectiveAlpha = Math.min(Math.max(win * (kbPct / 100f), 0.0f), 1.0f);
            aiPanelRgb = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                    .colorOf(new ru.queuejw.lumetro.components.freeform.WorkbenchStyle(this).getKeyboardPanelColor())
                    & 0x00FFFFFF;
        } catch (Throwable ignored) {}
        int rgb = aiPanelRgb;
        int rr = (rgb >>> 16) & 0xFF, gg = (rgb >>> 8) & 0xFF, bb = rgb & 0xFF;
        float ea = aiPanelEffectiveAlpha;
        float m = Math.min(Math.max(aiPanelMenuAlpha, 0.3f), 1.0f);
        String bg = "rgba(" + rr + "," + gg + "," + bb + "," + ea + ")";
        String menuBg = "rgba(" + rr + "," + gg + "," + bb + "," + m + ")";
        // v7.23: 对话槽(1)/模式槽(3) 的背景改由各自侧边栏「设置 → 本槽背景」独立控制，
        // 原生不再强行注入 !important 背景覆盖，仅清理历史残留样式，避免两套设置打架。
        return "(function(){var st=document.getElementById('lumetro-panel-alpha');"
                + "if(st)st.remove();"
                + "st=document.createElement('style');st.id='lumetro-panel-alpha';document.head.appendChild(st);"
                + "st.textContent='html,body,.frame,.main,.view,.composerWrap,.topBar,#view-boxweb,"
                + "#view-chat,#view-boxchat,.pageView,.toolPage,.toolInner,.guide,.chatWrap,.msgList"
                + "{background:transparent!important;}'"
                + "+'.modalMask.show .modal,.searchPanel.show,#sider,.sider{background:var(--lumetro-menu-bg)!important;}'"
                + "+'.drawerMask{background:rgba(0,0,0," + (0.35f * m) + ")!important;}'"
                + "+':root,body[data-theme=\"dark\"]{"
                + "--bg:" + bg + "!important;--sider-fill:" + bg + "!important;"
                + "--layer2:" + bg + "!important;--layer3:" + bg + "!important;"
                + "--input:" + bg + "!important;--code-bg:" + bg + "!important;"
                + "--bubble:" + bg + "!important;--skeleton:" + bg + "!important;"
                + "--login-input:" + bg + "!important;--code-banner:" + bg + "!important;"
                + "--ghost-active-fill:" + bg + "!important;"
                + "--lumetro-menu-bg:" + menuBg + "!important;}';"
                + "})();";
    }

    /** v7.23: 对话槽/模式槽独立背景模式下，只移除原生历史 CSS，不覆盖前端侧边栏设置。 */
    private String buildSlotOwnBgJs() {
        return "(function(){var st=document.getElementById('lumetro-panel-alpha');if(st)st.remove();})();";
    }

    private boolean hasSlotOwnBg(int slot) {
        if (slot != 1 && slot != 3) return false;
        try {
            String hex = getSharedPreferences(PREFS_WORKBENCH_F, MODE_PRIVATE)
                    .getString("slot_web_bg_" + slot, "");
            return hex != null && hex.trim().length() == 7;
        } catch (Throwable ignored) { return false; }
    }

    /** v7.22: 对单个 WebView 直接注入透明度 CSS（onPageFinished/懒加载后立即生效）。 */
    private void injectWebAlpha(WebView view) {
        if (view == null) return;
        int slot = -1;
        for (int i = 0; i < slotWebs.length; i++) if (slotWebs[i] == view) { slot = i; break; }
        String js = hasSlotOwnBg(slot) ? buildSlotOwnBgJs() : buildWebAlphaJs();
        try { view.evaluateJavascript(js, null); } catch (Throwable ignored) {}
    }

    /** v7.11: 主面板与次级菜单图层分别注入 CSS，文字/图标前景保持不透明。 */
    private void applyWebPanelAlpha(float alpha, float menuAlpha) {
        float a = Math.min(Math.max(alpha, 0.3f), 1.0f);
        aiPanelMenuAlpha = Math.min(Math.max(menuAlpha, 0.3f), 1.0f);
        String globalJs = buildWebAlphaJs(); // 同时刷新 aiPanelAlpha / aiPanelEffectiveAlpha / aiPanelRgb
        String ownJs = buildSlotOwnBgJs();
        for (int i = 0; i < slotWebs.length; i++) {
            WebView w = slotWebs[i];
            if (w == null) continue;
            try { w.evaluateJavascript(hasSlotOwnBg(i) ? ownJs : globalJs, null); } catch (Throwable ignored) {}
        }
    }

    /** v7.11: 浮层内原生 AlertDialog 卡片背景按「窗内次级菜单透明度」缩放，文字不动。 */
    public static void applyMenuAlphaToDialog(android.app.Dialog dialog) {
        WebConsoleActivity a = sInstance.get();
        if (dialog == null || a == null || a.aiPanelMenuAlpha >= 0.999f) return;
        try {
            android.view.Window dw = dialog.getWindow();
            if (dw == null) return;
            scaleDialogBgTree(dw.getDecorView(), a.aiPanelMenuAlpha);
        } catch (Throwable ignored) {}
    }

    private static void scaleDialogBgTree(android.view.View v, float alpha) {
        if (v == null) return;
        try { scaleDialogDrawable(v.getBackground(), alpha); } catch (Throwable ignored) {}
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) scaleDialogBgTree(g.getChildAt(i), alpha);
        }
    }

    private static void scaleDialogDrawable(android.graphics.drawable.Drawable d, float alpha) {
        if (d == null) return;
        try {
            if (d instanceof android.graphics.drawable.ColorDrawable) {
                android.graphics.drawable.ColorDrawable cd = (android.graphics.drawable.ColorDrawable) d;
                int c = cd.getColor();
                cd.setColor((Math.round(((c >>> 24) & 0xFF) * alpha) << 24) | (c & 0x00FFFFFF));
            } else if (d instanceof android.graphics.drawable.GradientDrawable) {
                android.graphics.drawable.GradientDrawable gd = (android.graphics.drawable.GradientDrawable) d;
                android.content.res.ColorStateList csl = gd.getColor();
                if (csl != null) {
                    int c = csl.getDefaultColor();
                    gd.setColor((Math.round(((c >>> 24) & 0xFF) * alpha) << 24) | (c & 0x00FFFFFF));
                }
            } else if (android.os.Build.VERSION.SDK_INT >= 21
                    && d instanceof android.graphics.drawable.InsetDrawable) {
                scaleDialogDrawable(((android.graphics.drawable.InsetDrawable) d).getDrawable(), alpha);
            } else if (d instanceof android.graphics.drawable.LayerDrawable) {
                android.graphics.drawable.LayerDrawable ld = (android.graphics.drawable.LayerDrawable) d;
                for (int i = 0; i < ld.getNumberOfLayers(); i++) scaleDialogDrawable(ld.getDrawable(i), alpha);
            }
        } catch (Throwable ignored) {}
    }

    /** v7.14 / v7.15: 从设置页以普通全屏 Activity 进入控制台时，同步读取并应用
     *  九键面板设置里的底色/不透明度/背景图与窗口透明度。 */
    private void applyConsoleAlphaFromPrefs() {
        try {
            android.content.SharedPreferences sp = getSharedPreferences(PREFS_WORKBENCH_F, MODE_PRIVATE);
            aiPanelAlpha = Math.min(Math.max(sp.getFloat("app_list_panel_alpha", 1.0f), 0.3f), 1.0f);
            aiPanelMenuAlpha = Math.min(Math.max(sp.getFloat("ai_panel_menu_alpha", 1.0f), 0.3f), 1.0f);
            applyRootCorners(sp.getInt("app_list_corner_radius", 24), aiPanelAlpha);
            applyWebPanelAlpha(aiPanelAlpha, aiPanelMenuAlpha);
            applyNativePanelAlpha(aiPanelAlpha);
            applyNativeMenuAlpha(aiPanelMenuAlpha);
        } catch (Throwable ignored) {}
    }

    /** v7.09: 原生界面背景透明化——槽0搜索/槽2任务/抽屉/卡片等所有原生 View 的
     *  background 按 panelAlpha 缩放 alpha 通道，文字/图标前景保持 100% 不透明。
     *  按 Drawable 对象缓存原始色，全量应用时清空缓存，防重复叠乘与内存累积。 */
    private boolean nativeAlphaWatcherInstalled = false;

    private void applyNativePanelAlpha(float alpha) {
        if (consoleRootView == null) return;
        final float a = Math.min(Math.max(alpha, 0.3f), 1.0f);
        aiPanelAlpha = a;
        // v7.15: 原始色缓存绝不 clear——清空后下次会以"已缩放色"为基准再次乘 alpha，
        // 造成每张进控制台叠乘一次，表现为控制台/抽屉透明度不受滑块控制。
        if (!(consoleRootView instanceof ViewGroup)) return;
        try {
            ViewGroup root = (ViewGroup) consoleRootView;
            int n = root.getChildCount();
            for (int i = 0; i < n; i++) scaleNativeBgTree(root.getChildAt(i), a);
        } catch (Throwable ignored) {}
    }

    /** 动态新增的原生子树（切 tab、重建列表、抽屉）自动套用当前透明度。 */
    private void installNativeAlphaHierarchyWatcher() {
        if (nativeAlphaWatcherInstalled || !(consoleRootView instanceof ViewGroup)) return;
        nativeAlphaWatcherInstalled = true;
        ((ViewGroup) consoleRootView).setOnHierarchyChangeListener(
                new ViewGroup.OnHierarchyChangeListener() {
                    @Override public void onChildViewAdded(View parent, View child) {
                        if (isInsideMenuLayer(child)) {
                            scaleNativeMenuBgTree(child, Math.min(Math.max(aiPanelMenuAlpha, 0.3f), 1.0f) * aiPanelAlpha);
                        } else {
                            scaleNativeBgTree(child, aiPanelAlpha);
                        }
                    }
                    @Override public void onChildViewRemoved(View parent, View child) {}
                });
    }

    private boolean isInsideMenuLayer(View v) {
        for (View cur = v; cur != null && cur != consoleRootView; cur = cur.getParent() instanceof View
                ? (View) cur.getParent() : null) {
            if (cur == consoleView || "lumetro_menu_layer".equals(cur.getTag())) return true;
        }
        return false;
    }

    private View findMenuLayer(View v) {
        if (v == null) return null;
        if ("lumetro_menu_layer".equals(v.getTag())) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View found = findMenuLayer(g.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private void scaleNativeBgTree(View v, float alpha) {
        if (v == null) return;
        // v7.13: 次级图层（原生控制台、汉堡抽屉）走 menuAlpha，主底板遍历跳过，避免叠乘
        if (v == consoleView || "lumetro_menu_layer".equals(v.getTag())) return;
        // v7.19: 底部槽切换栏整棵子树由 applySlotBarAppearance 统一控制透明度，避免叠乘
        if (v == slotBar) return;
        scaleNativeBgDrawable(v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            int n = g.getChildCount();
            for (int i = 0; i < n; i++) scaleNativeBgTree(g.getChildAt(i), alpha);
        }
    }

    /** v7.13: 窗内次级图层（原生控制台 + 汉堡侧边栏）背景按「窗内次级菜单透明度」缩放，
     *  与面板主底板 alpha 解耦；文字/图标前景保持 100% 不透明。 */
    private void applyNativeMenuAlpha(float menuAlpha) {
        final float m = Math.min(Math.max(menuAlpha, 0.3f), 1.0f);
        aiPanelMenuAlpha = m;
        // v7.15: 次级图层统一走 menuAlpha×窗口透明度，原始色缓存幂等不清空；
        // 同时覆盖原生控制台与汉堡抽屉（tag=lumetro_menu_layer）整棵子树，
        // 修复"控制台/汉堡侧边栏背景透明度不受控"。
        final float eff = m * aiPanelAlpha;
        if (searchPanel != null) searchPanel.setMenuAlpha(m);
        if (consoleView != null) scaleNativeMenuBgTree(consoleView, eff);
        if (consoleRootView instanceof ViewGroup) {
            View drawerLayer = findMenuLayer((ViewGroup) consoleRootView);
            if (drawerLayer != null) scaleNativeMenuBgTree(drawerLayer, eff);
        }
    }

    private void scaleNativeMenuBgTree(View v, float alpha) {
        if (v == null) return;
        try { scaleNativeMenuDrawable(v.getBackground(), alpha); } catch (Throwable ignored) {}
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) scaleNativeMenuBgTree(g.getChildAt(i), alpha);
        }
    }

    private void scaleNativeMenuDrawable(android.graphics.drawable.Drawable d, float alpha) {
        if (d == null) return;
        try {
            if (d instanceof android.graphics.drawable.ColorDrawable) {
                final android.graphics.drawable.ColorDrawable cd = (android.graphics.drawable.ColorDrawable) d;
                applyMenuAlphaToDrawable(d, cd.getColor(), cd::setColor, alpha);
            } else if (d instanceof android.graphics.drawable.GradientDrawable) {
                final android.graphics.drawable.GradientDrawable gd = (android.graphics.drawable.GradientDrawable) d;
                android.content.res.ColorStateList csl = gd.getColor();
                if (csl != null) applyMenuAlphaToDrawable(d, csl.getDefaultColor(), gd::setColor, alpha);
            } else if (android.os.Build.VERSION.SDK_INT >= 21
                    && d instanceof android.graphics.drawable.InsetDrawable) {
                scaleNativeMenuDrawable(((android.graphics.drawable.InsetDrawable) d).getDrawable(), alpha);
            } else if (d instanceof android.graphics.drawable.LayerDrawable) {
                android.graphics.drawable.LayerDrawable ld = (android.graphics.drawable.LayerDrawable) d;
                for (int i = 0; i < ld.getNumberOfLayers(); i++) scaleNativeMenuDrawable(ld.getDrawable(i), alpha);
            }
        } catch (Throwable ignored) {}
    }

    private void applyMenuAlphaToDrawable(android.graphics.drawable.Drawable d, int orig,
                                          java.util.function.IntConsumer setter, float alpha) {
        Integer cached = nativeMenuOrigColors.get(d);
        int base = cached != null ? cached : orig;
        if (cached == null) nativeMenuOrigColors.put(d, base);
        int a = Math.round(((base >>> 24) & 0xFF) * alpha);
        setter.accept((a << 24) | (base & 0x00FFFFFF));
    }

    private void scaleNativeBgDrawable(View v) {
        android.graphics.drawable.Drawable d = v.getBackground();
        if (d == null) return;
        try {
            if (d instanceof android.graphics.drawable.ColorDrawable) {
                final android.graphics.drawable.ColorDrawable cd =
                        (android.graphics.drawable.ColorDrawable) d;
                applyAlphaToDrawable(d, cd.getColor(), cd::setColor);
            } else if (d instanceof android.graphics.drawable.GradientDrawable) {
                final android.graphics.drawable.GradientDrawable gd =
                        (android.graphics.drawable.GradientDrawable) d;
                android.content.res.ColorStateList csl = gd.getColor();
                if (csl != null) applyAlphaToDrawable(d, csl.getDefaultColor(), gd::setColor);
            }
        } catch (Throwable ignored) {}
    }

    private void applyAlphaToDrawable(android.graphics.drawable.Drawable d, int orig,
                                      java.util.function.IntConsumer setter) {
        Integer cached = nativeBgOrigColors.get(d);
        int base = cached != null ? cached : orig;
        if (cached == null) nativeBgOrigColors.put(d, base);
        int a = Math.round(((base >>> 24) & 0xFF) * aiPanelAlpha);
        setter.accept((a << 24) | (base & 0x00FFFFFF));
    }

    /** v7.08: 独立面板矩形模糊窗口——z-order 低于 AI 窗，只虚化面板背后内容，
     *  绝不改 aiFloatLp（避免 v7.04/v7.06 的键盘回避下移回归）。 */
    private void ensureAiBlurWindow(boolean enabled, int wPx, int hPx, int baseBottom, boolean landscape) {
        if (android.os.Build.VERSION.SDK_INT < 31 || aiWm == null) enabled = false;
        boolean systemBlur = false;
        if (enabled) {
            try { systemBlur = aiWm.isCrossWindowBlurEnabled(); } catch (Throwable ignored) {}
            if (!systemBlur && !aiBlurUnsupportedNotified) {
                aiBlurUnsupportedNotified = true;
                logD(TAG_AI_FLOAT, "cross-window blur disabled by system");
                ui.post(() -> ru.queuejw.lumetro.utils.FloatToast.show(this,
                        "当前设备未启用系统窗口模糊，仅应用背景透明", Toast.LENGTH_SHORT));
            }
        }
        if (!enabled || !systemBlur) {
            if (aiBlurView != null) {
                try { aiWm.removeView(aiBlurView); } catch (Throwable ignored) {}
                aiBlurView = null;
                aiBlurLp = null;
            }
            return;
        }
        installAiBlurListener();
        landscape = isAiLandscape();
        int type = android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        // 用 parent 判断是否真的挂载在 WindowManager 上（collapse 后 View 对象保留但未挂载）
        boolean mounted = aiBlurView != null && aiBlurView.getParent() != null;
        if (aiBlurView == null) {
            aiBlurView = new android.view.View(this);
            aiBlurLp = new android.view.WindowManager.LayoutParams(
                    wPx, hPx, type,
                    android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND,
                    android.graphics.PixelFormat.TRANSLUCENT);
            aiBlurLp.gravity = landscape
                    ? (android.view.Gravity.BOTTOM | android.view.Gravity.LEFT)
                    : (android.view.Gravity.BOTTOM | android.view.Gravity.CENTER_HORIZONTAL);
            aiBlurLp.softInputMode = android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;
        }
        // v7.09: AOSP 要求模糊窗口必须有半透明 background 才绘制模糊；
        // 全透明会被系统跳过，且与面板同圆角决定模糊区域轮廓。
        applyAiBlurBackground();
        aiBlurLp.width = wPx;
        aiBlurLp.height = hPx;
        aiBlurLp.y = -baseBottom;
        aiBlurLp.gravity = landscape
                ? (android.view.Gravity.BOTTOM | android.view.Gravity.LEFT)
                : (android.view.Gravity.BOTTOM | android.view.Gravity.CENTER_HORIZONTAL);
        aiBlurLp.setBlurBehindRadius(72);
        if (mounted) {
            try { aiWm.updateViewLayout(aiBlurView, aiBlurLp); } catch (Throwable ignored) {}
        } else if (aiFloatShown && aiFloatRoot != null) {
            // 必须在 aiFloatRoot 之前 addView，否则模糊会连 AI 窗自身文字一起糊掉
            try {
                aiWm.removeView(aiFloatRoot);
                aiWm.addView(aiBlurView, aiBlurLp);
                aiWm.addView(aiFloatRoot, aiFloatLp);
                notifyFloatYieldSnapshot();   // 刷新基线，避免模糊窗口触发自收
            } catch (Throwable t) {
                logD(TAG_AI_FLOAT, "add blur window err=" + t);
            }
        }
    }

    /** v7.09: 模糊窗口的半透明圆角底板——颜色随面板透明度联动，避免压暗过度。 */
    private void applyAiBlurBackground() {
        if (aiBlurView == null) return;
        try {
            int r = dp(aiPanelRadius);
            int a = Math.round(0x28 * Math.min(Math.max(aiPanelAlpha, 0.3f), 1.0f));
            int scrim = (a << 24) | 0x0C0C0E;
            android.graphics.drawable.GradientDrawable gd =
                    new android.graphics.drawable.GradientDrawable();
            gd.setColor(scrim);
            gd.setCornerRadius(r);
            aiBlurView.setBackgroundDrawable(gd);
        } catch (Throwable ignored) {}
    }

    /** v7.09: 系统省电/开发者选项可能运行时关闭跨窗口模糊，监听后重算底板与模糊窗。 */
    private void installAiBlurListener() {
        if (aiBlurListenerInstalled || android.os.Build.VERSION.SDK_INT < 31) return;
        aiBlurListenerInstalled = true;
        try {
            aiBlurEnabledListener = enabled -> {
                logD(TAG_AI_FLOAT, "cross-window blur enabled=" + enabled);
                if (aiPanelBlurEnabled) ui.post(this::applyFloatingWindow);
            };
            aiWm.addCrossWindowBlurEnabledListener(aiBlurEnabledListener);
        } catch (Throwable ignored) {}
    }

    /**
     * v4.0.0: 四槽容器 —— WebView(weight=1) + 底部四槽切换按钮条
     * （本机搜索 / AI对话 / 手机控制 / 全能模式）。每个槽独立绑定一个 Web 会话+模式，
     * 点按钮经 JS 切槽，互不干扰。控制台仍叠加在上层，默认隐藏。
     */
    private View buildUi() {
        // 根：纵向 = 槽显示区(weight=1) + 底部按钮条；再叠控制台。
        android.widget.LinearLayout content = new android.widget.LinearLayout(this);
        content.setOrientation(android.widget.LinearLayout.VERTICAL);
        content.setBackgroundColor(0xFF151517);
        aiPanelContent = content;

        // 槽显示区：FrameLayout 内叠 4 个 slotContainer，只显示 active。
        android.widget.FrameLayout stage = new android.widget.FrameLayout(this);
        stage.setBackgroundColor(0xFF151517);
        aiPanelStage = stage;
        for (int i = 0; i < SLOT_COUNT; i++) {
            android.widget.FrameLayout c = new android.widget.FrameLayout(this);
            c.setVisibility(i == activeSlot ? View.VISIBLE : View.GONE);
            slotContainers[i] = c;
            // v4.2: 槽0 本机搜索=纯原生面板；槽2 手机控制=上半原生任务面板+下半WebView。
            // 面板在 ensureSlotLoaded 里挂载（懒加载），容器此时先建好。
            stage.addView(c, new android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        content.addView(stage, new android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        content.addView(buildSlotBar(), new android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        android.widget.FrameLayout frame = new android.widget.FrameLayout(this);
        consoleRootView = frame;   // v6.86: 悬浮化圆角裁剪用
        frame.addView(content, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        consoleView = buildConsole();
        consoleView.setVisibility(View.GONE);
        frame.addView(consoleView, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // v4.3: 默认槽改为 0（本机搜索，原生面板无 WebView）。但后端启动链
        // startLocalBackendAndOpen 依赖 web.loadUrl，故预载槽1(AI对话)作为后端载体，
        // 并让 web 指针指向它；可见性不变（槽0 仍显示）。其余槽首次切到时懒加载。
        ensureSlotLoaded(activeSlot);
        if (activeSlot == 0) {
            preloadBackendCarrier();
        }
        return frame;
    }

    /** v4.3: 预载槽1 WebView 作为后端鉴权载体（槽0 原生面板无 WebView），web 指针指向它。 */
    private void preloadBackendCarrier() {
        if (slotWebs[1] == null) ensureSlotLoaded(1);
        web = slotWebs[1];
        if (web != null) sLiveWeb = new WeakReference<>(web);
        logD("WebConsole", "preloadBackendCarrier slot1 web=" + (web != null));
    }

    /** v4.3: 默认槽0 时聚焦原生搜索框；否则聚焦 Web 输入框。 */
    private void focusActiveSlotInput() {
        if (showingConsole) return;
        if (activeSlot == 0) {
            if (searchPanel != null) {
                ui.postDelayed(() -> {
                    EditText e = searchPanel.input();
                    // v6.99: 浮层模式必须强制弹键盘（SHOW_IMPLICIT 在退后台浮层上失效）
                    if (aiFloatShown) focusAndForceImeFloat(e);
                    else { e.requestFocus(); showKeyboardFor(e); }
                }, 80);
            }
        } else if (web != null) {
            focusPromptAndShowKeyboard(0);
        }
    }

    /** v4.2: 懒加载指定槽——槽0纯原生面板；槽2上半原生面板+下半WebView；其余纯WebView。 */
    private void ensureSlotLoaded(int idx) {
        if (idx < 0 || idx >= SLOT_COUNT || slotLoaded[idx]) return;
        slotLoaded[idx] = true;

        // ---- 槽0 本机搜索：纯原生面板，不加载 WebView / 无会话 / 零 token ----
        if (idx == 0) {
            searchPanel = new SlotPanels.SearchPanel(this, slotHost);
            View panel = searchPanel.build();
            slotContainers[idx].addView(panel, new android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            // v4.4: 应用匹配改由输入框 token → 工作台底部浮层实时显示；本面板只渲染快捷界面，
            // 不再喂应用列表。快捷绑定数据在 SearchPanel.build 里从 KeyboardKeyBindings 读取。
            logD("WebConsole", "ensureSlotLoaded[0] native search + shortcuts panel");
            return;
        }

        WebView w = new PasteFriendlyWebView(this);
        w.setAlpha(0f);
        // v7.08: WebView 原生背景透明，配合注入 CSS 让前端底板透出原生圆角底板
        w.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        configureWeb(w, idx);
        slotWebs[idx] = w;

        if (idx == 2) {
            // v4.8: 移除上半部原生任务面板（局促）——手机控制槽改为 WebView 占满，
            // 对话空间不再被收藏/历史/快捷 tab 挤压。原面板数据回调保留但 taskPanel=null，
            // 全部有 null 守卫，不会报错；快捷指令能力已迁至「模块 DIY」与本地搜索「快捷」栏。
            slotContainers[idx].addView(w, new android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            slotContainers[idx].addView(w, new android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        // 默认槽即当前 web 指针；设实时弱引用供紧急刹车。
        if (idx == activeSlot) {
            web = w;
            sLiveWeb = new WeakReference<>(w);
        }
        String url = currentBackendUrl;
        if (url != null && !url.isEmpty()) {
            // 后端已就绪（切到新槽）：直接加载该槽。
            w.loadUrl(url);
            injectWebAlpha(w);   // v7.22: 懒加载槽立即注入，避免首帧不透明
        }
        // url 为 null（首个默认槽）：onCreate 随后走 startLocalBackendAndOpen，
        // 它会 web.loadUrl(web 即本槽)，避免重复启动后端。
        logD("WebConsole", "ensureSlotLoaded[" + idx + "] " + SLOT_LABELS[idx] + " url=" + (url != null ? url : "pending, wait onCreate"));
    }

    /**
     * v4.0.0: 底部四槽按钮条。四个固定槽：搜索/对话/控制/全能。
     * 点击走 CXNative.switchSlot(index) → 原生 evaluateJavascript 调 Web 端切槽。
     * 按钮 tag 为槽索引，选中态由 updateSlotUi(index) 更新。
     */
    // v6.76: 底部三按钮文案统一为等长两字（搜索/对话/模式），风格协调；槽2 手机控制已隐藏。
    private static final String[] SLOT_LABELS = {"搜索", "对话", "手机控制", "模式"};
    // v4.3: 槽3（自定义模式）名称可由用户长按底部按钮修改，存本地。
    private static final String KEY_CUSTOM_SLOT_NAME = "custom_slot_name";
    private String slotLabel(int i) {
        if (i == 3) {
            try {
                String n = getSharedPreferences(PREFS_AI, MODE_PRIVATE).getString(KEY_CUSTOM_SLOT_NAME, "");
                if (n != null && !n.trim().isEmpty()) return n.trim();
            } catch (Throwable ignored) {}
        }
        return SLOT_LABELS[i];
    }
    private android.widget.LinearLayout slotBar;
    private View buildSlotBar() {
        android.widget.LinearLayout bar = new android.widget.LinearLayout(this);
        slotBar = bar;
        bar.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(0xFF1E1E20);
        bar.setPadding(0, dp(6), 0, dp(6) + getNavigationBarSafeBottom());
        // v6.72: 手机控制已完整移植进本地搜索页，底部导航移除「手机控制」槽(2)入口。
        // 槽2 WebView 保留为隐藏桥接载体（SSE/紧急刹车/历史面板仍可靠），仅不再显示按钮。
        int[] visibleSlots = {0, 1, 3};
        for (int i : visibleSlots) {
            TextView b = new TextView(this);
            b.setText(slotLabel(i));
            b.setTag(i);
            b.setGravity(android.view.Gravity.CENTER);
            b.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f);
            b.setPadding(dp(4), dp(9), dp(4), dp(9));
            android.widget.LinearLayout.LayoutParams lp =
                    new android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(dp(3), 0, dp(3), 0);
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> {
                int idx = (Integer) v.getTag();
                try { switchSlot(idx); } catch (Throwable ignored) {}
            });
            // v4.3: 仅槽3（自定义模式）支持长按重命名。
            if (i == 3) b.setOnLongClickListener(v -> { showRenameSlot3Dialog(); return true; });
            bar.addView(b);
        }
        updateSlotUi(activeSlot);
        return bar;
    }

    /** 底部安全区（手势条）高度，避免按钮被系统手势条遮挡。 */
    private int getNavigationBarSafeBottom() {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            try {
                android.view.WindowInsets insets = getWindow().getDecorView().getRootWindowInsets();
                if (insets != null) {
                    android.graphics.Insets nav = insets.getInsets(android.view.WindowInsets.Type.navigationBars());
                    return Math.max(0, nav.bottom);
                }
            } catch (Throwable ignored) {}
        }
        return 0;
    }

    /** 更新四槽按钮选中态（v7.19: 选中/未选中底色、文字色与字号均取自 DIY 设置）。 */
    private void updateSlotUi(final int active) {
        ui.post(() -> {
            if (slotBar == null) return;
            ru.queuejw.lumetro.components.freeform.WorkbenchStyle style =
                    new ru.queuejw.lumetro.components.freeform.WorkbenchStyle(this);
            int winPct = Math.round(Math.min(Math.max(aiPanelAlpha, 0.3f), 1.0f) * 100f);
            int activeBg = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion.withAlpha(
                    ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion.colorOf(style.getSlotBarActiveBgColor()), winPct);
            int inactiveBg = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion.withAlpha(
                    ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion.colorOf(style.getSlotBarInactiveBgColor()), winPct);
            int activeFg = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                    .colorOf(style.getSlotBarActiveColor());
            int inactiveFg = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                    .colorOf(style.getSlotBarTextColor());
            // v7.52: 底部标签按钮键帽（专属 7 种，0=原生）
            int kStyle = style.getSlotTabKeycapStyle();
            int kDepth = style.getSlotTabKeycapDepthDp();
            int kCorner = style.getSlotTabKeycapCornerDp();
            int kActiveTop = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion.withAlpha(
                    ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                            .colorOf(style.getSlotTabKeycapTopColor()), winPct);
            int kActiveBottom = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion.withAlpha(
                    ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                            .colorOf(style.getSlotTabKeycapBottomColor()), winPct);
            int kOffTop = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion.withAlpha(
                    ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                            .colorOf(style.getSlotTabInactiveTopColor()), winPct);
            int kOffBottom = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion.withAlpha(
                    ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                            .colorOf(style.getSlotTabInactiveBottomColor()), winPct);
            int extraBottom = ru.queuejw.lumetro.components.ui.keycap.UiKeycap
                    .tabBottomInsetPx(this, kStyle, kDepth);
            for (int i = 0; i < slotBar.getChildCount(); i++) {
                View c = slotBar.getChildAt(i);
                if (!(c instanceof TextView)) continue;
                TextView b = (TextView) c;
                // v6.72: 用 tag（真实槽索引）匹配，因移除槽2后按钮 index 与槽号不再一致。
                int slotIdx = (b.getTag() instanceof Integer) ? (Integer) b.getTag() : i;
                boolean on = (slotIdx == active);
                b.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, style.getSlotBarTextSizeSp());
                if (kStyle > 0) {
                    b.setBackgroundDrawable(ru.queuejw.lumetro.components.ui.keycap.UiKeycap
                            .tabDrawable(this, kStyle, kCorner, kDepth,
                                    on ? kActiveTop : kOffTop, on ? kActiveBottom : kOffBottom, 100));
                } else {
                    b.setBackgroundColor(on ? activeBg : inactiveBg);
                }
                b.setTextColor(on ? activeFg : inactiveFg);
                b.setTypeface(null, on ? (android.graphics.Typeface.BOLD) : android.graphics.Typeface.NORMAL);
                b.setPadding(dp(4), dp(9), dp(4), dp(9) + extraBottom);
            }
        });
    }

    /** v4.3: 长按槽3按钮重命名自定义模式（本地保存 + 同步 Web 侧 modeDefs.custom.name）。 */
    private void showRenameSlot3Dialog() {
        final EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setHint("自定义模式");
        et.setText(slotLabel(3));
        et.setSelection(et.getText().length());
        showFloatingDialog(new android.app.AlertDialog.Builder(this)
                .setTitle("重命名模式")
                .setMessage("给第 4 个槽的模式起个名字")
                .setView(et)
                .setPositiveButton("保存", (d, w) -> {
                    String name = et.getText().toString().trim();
                    if (name.isEmpty()) name = "自定义模式";
                    try {
                        getSharedPreferences(PREFS_AI, MODE_PRIVATE).edit()
                                .putString(KEY_CUSTOM_SLOT_NAME, name).apply();
                    } catch (Throwable ignored) {}
                    updateSlotUi(activeSlot);
                    applyCustomSlotNameToWeb(name);
                    ru.queuejw.lumetro.utils.FloatToast.show(this, "已重命名为：" + name, Toast.LENGTH_SHORT);
                })
                .setNegativeButton("取消", null));
    }

    /**
     * v4.3: 把自定义模式名同步到 Web 侧 modeDefs.custom.name（不改 index.html）。
     * 槽3 WebView 已加载时立即注入；未加载时也在其 onPageFinished 补注入。
     */
    private void applyCustomSlotNameToWeb(String name) {
        WebView w = slotWebs[3];
        if (w == null) return;
        String js = "(function(){try{if(typeof modeDefs!=='undefined'&&modeDefs.custom){"
                + "modeDefs.custom.name=" + JSONObject.quote(name) + ";"
                + "if(typeof saveModeDefs==='function')saveModeDefs();"
                + "if(typeof renderMode==='function')renderMode();"
                + "if(typeof renderPrompts==='function')renderPrompts();"
                + "}}catch(e){}})()";
        try { w.evaluateJavascript(js, null); } catch (Throwable ignored) {}
        logD("WebConsole", "applyCustomSlotNameToWeb=" + name);
    }

    /**
     * v4.0.0: 切到指定槽。四个槽各自绑定一个 Web 会话 + 模式：
     *   0 本机搜索=原生搜索页（九键/拼音匹配，零 token）
     *   1 AI对话  =chat（锁定纯对话）
     *   2 手机控制=device（锁定手机控制）
     *   3 自定义模式=custom（完整 Web 端，可改名）
     * v4.1: 真隔离——每槽一个独立 WebView，切槽仅可见性切换，不 reload、不中断后台任务。
     * v4.3: 默认槽改为 0（本机搜索）。
     */
    /** v8.97: AI 窗隐藏后，再次打开并进入「对话」槽时需要开启新会话。 */
    private volatile boolean chatNewSessionOnOpen = false;

    private volatile int activeSlot = 0; // v4.3 默认本机搜索槽
    // v4.3: 槽1锁 chat、槽2锁 device、槽3改 custom（完整 Web，名字可自定义）。
    // 槽0 无 WebView（原生面板），mode 占位不生效。
    private static final String[] SLOT_MODES = {"chat", "chat", "device", "custom"};

    /**
     * v8.97: AI 窗隐藏后再次打开并进入「对话」槽时创建新会话。
     * 只调用前端闭包内 newSession()（POST /api/sessions + 清屏 + meta），
     * 旧会话保留在后端历史会话列表中，用户可自行从历史会话打开。
     * 不影响「手机控制」「模式」槽与正在进行中的任务。
     */
    private void rotateChatSlotSession(final int slot) {
        if (slot != 1 || !aiFloatShown) return;
        if (ru.queuejw.lumetro.components.core.ai.PendingStickyBar.isShown()) return;
        if (!AiConsoleClient.INSTANCE.canSubmit()) return;
        WebView w = slotWebs[slot];
        if (w == null) return;
        try {
            w.evaluateJavascript("(async function(){try{"
                    + "if(typeof newSession!=='function')return;"
                    + "await newSession();"
                    + "if(session){"
                    + "localStorage.setItem('cx.slot.sid.1',session);"
                    + "try{CXNative.cxSlotSid(1,session);}catch(e){}"
                    + "}"
                    + "}catch(e){}})()", null);
            logD(TAG_AI_FLOAT, "chat slot new session after AI float reopen");
        } catch (Throwable t) {
            logD(TAG_AI_FLOAT, "rotateChatSlotSession err=" + t.getMessage());
        }
    }

    private void switchSlot(int idx) {
        if (idx < 0 || idx >= SLOT_COUNT || idx == activeSlot) return;
        int prev = activeSlot;
        // v4.7: 本机搜索槽一旦不在前台（被切走）立即清空输入框 + 清工作台匹配。
        if (prev == 0 && searchPanel != null) searchPanel.clearInput();
        activeSlot = idx;
        // v4.1: 真隔离切槽 = 懒加载目标槽 + 可见性切换，不 reload、不 openSession，
        // 原槽的会话/SSE/滚动位置原样保留在它自己的 WebView 里。
        ensureSlotLoaded(idx);
        web = slotWebs[idx];
        if (web != null) sLiveWeb = new WeakReference<>(web);
        applyWebPanelAlpha(aiPanelAlpha, aiPanelMenuAlpha);   // v7.22: 切槽重注入，覆盖对话/模式槽
        try { applyRootCorners(aiPanelRadius, aiPanelAlpha); } catch (Throwable ignored) {} // v7.23: 切槽重算本槽独立背景
        for (int i = 0; i < SLOT_COUNT; i++) {
            if (slotContainers[i] != null) slotContainers[i].setVisibility(i == idx ? View.VISIBLE : View.GONE);
        }
        updateSlotUi(idx);
        try { AiConsoleClient.INSTANCE.submitAppQuery(""); } catch (Throwable ignored) {}
        if (idx == 0) {
            // v4.2: 本机搜索槽——聚焦原生搜索框并弹键盘。
            if (searchPanel != null && !showingConsole) {
                ui.postDelayed(() -> {
                    EditText e = searchPanel.input();
                    e.requestFocus();
                    showKeyboardFor(e);
                }, 80);
            }
        } else if (web != null && !showingConsole) {
            // 切回对话槽时重新聚焦输入并弹键盘（真隔离下各槽 DOM 已就绪）。
            revealWeb();   // v4.3: 后台预载槽 alpha=0，切到即淡入，避免短暂黑屏。
            ui.postDelayed(() -> focusPromptAndShowKeyboard(0), 80);
        }
        // v8.92: 驾驶模式关闭时切页也必须重绑宿主并重新测量输入区，
        // 否则残留旧槽矩形会掉到 fallbackInputRect（截图中光条压到工具行/底栏的错位根因）。
        if (aiFloatShown && !ru.queuejw.lumetro.components.core.ai.PendingStickyBar.isShown()) {
            if (idx == 0) {
                promptRect = null;
                promptHotRect = null;
                promptRectSlot = -1;
                KeyboardVoiceBubble.hideBubbleOnly();
            } else {
                attachAiVoiceBubble();
                aiVoiceHost.refreshInputRect();
            }
            restartKeyboardAndDriveVoice("switchSlot");
        }
        // v8.97: AI 窗隐藏过、本次是重开后第一次切到「对话」槽 → 新会话；旧会话留在历史会话
        if (idx == 1 && chatNewSessionOnOpen) {
            chatNewSessionOnOpen = false;
            ui.postDelayed(() -> rotateChatSlotSession(1), 320);
        }
        logD("WebConsole", "switchSlot " + prev + " -> " + idx + " " + slotLabel(idx)
                + " (visibility swap, no reload)");
    }

    /** 原生服务控制台：两个终端入口 + 服务控制 + 状态 + 运行日志。 */
    private View buildConsole() {
        ScrollView outer = new ScrollView(this);
        outer.setBackgroundColor(0xFF1A1A1A);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, dp(28), pad, dp(24));
        outer.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView brand = new TextView(this);
        brand.setText("Codex Web 控制台");
        brand.setTextSize(23);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        brand.setTextColor(0xFFF2F4F8);
        root.addView(brand);
        TextView sub = new TextView(this);
        sub.setText("本地 AI 工作台 · 选择终端或管理服务");
        sub.setTextSize(13);
        sub.setTextColor(0xFF8A93A6);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(2);
        root.addView(sub, subLp);

        LinearLayout statusCard = consoleCard(0xFF262626);
        consoleStatus = new TextView(this);
        consoleStatus.setTextSize(15);
        consoleStatus.setTextColor(0xFFE6EAF2);
        statusCard.addView(consoleStatus);
        consolePin = new TextView(this);
        consolePin.setTextSize(12);
        consolePin.setTextColor(0xFF9EFFB0);
        LinearLayout.LayoutParams pinLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pinLp.topMargin = dp(4);
        statusCard.addView(consolePin, pinLp);
        root.addView(statusCard, cardLp(dp(18)));

        root.addView(consoleSection("进入终端"), cardLp(dp(20)));
        LinearLayout phoneCard = consoleEntry("📱", "手机 Web 端",
                "本机 proot 运行 · 对话 / 终端 / 文件 / 手机控制");
        phoneCard.setOnClickListener(v -> openBackend());
        root.addView(phoneCard, cardLp(0));
        LinearLayout boxCard = consoleEntry("📺", "远程 Web 前端",
                "电视盒自托管 · 盒子 AI / root / UI 动作（需 BoxAgent v135+）");
        boxCard.setOnClickListener(v -> openRemote());
        root.addView(boxCard, cardLp(dp(10)));

        root.addView(consoleSection("服务"), cardLp(dp(20)));
        LinearLayout svc = new LinearLayout(this);
        svc.setOrientation(LinearLayout.HORIZONTAL);
        Button restart = consoleButton("重启服务");
        restart.setOnClickListener(v -> {
            BackendService.stop(getApplicationContext());
            appendLog("后端已停止，正在重启…");
            ui.postDelayed(() -> {
                BackendService.start(getApplicationContext());
                waitBackendAndOpen(0);
            }, 500);
        });
        Button stop = consoleButton("停止服务");
        stop.setOnClickListener(v -> {
            BackendService.stop(getApplicationContext());
            appendLog("后端已停止");
            ui.postDelayed(this::refreshConsoleStatus, 600);
        });
        svc.addView(restart, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        stopLp.leftMargin = dp(8);
        svc.addView(stop, stopLp);
        root.addView(svc, cardLp(0));

        // v8.53: 高德 Web 服务 Key 应用内配置入口（保存在 files/home/amap_key.txt，
        // 与 proot /root/codex-web bind mount 同源；不硬编码、不进日志与反馈包）。
        LinearLayout amapCard = consoleEntry("🗺️", "高德导航 Key",
                "填 Web 服务 Key，导航走高德输入提示 + navi 一步直达");
        amapCard.setOnClickListener(v -> showAmapKeyDialog());
        root.addView(amapCard, cardLp(dp(10)));

        root.addView(consoleSection("运行日志"), cardLp(dp(20)));
        LinearLayout logCard = consoleCard(0xFF161A22);
        consoleLog = new TextView(this);
        consoleLog.setTextSize(11);
        consoleLog.setTypeface(Typeface.MONOSPACE);
        consoleLog.setTextColor(0xFF9AA6BB);
        logCard.addView(consoleLog);
        root.addView(logCard, cardLp(0));

        TextView back = new TextView(this);
        back.setText("‹ 返回对话");
        back.setTextSize(13);
        back.setTextColor(0xFF88CCFF);
        back.setPadding(0, dp(18), 0, dp(6));
        back.setOnClickListener(v -> showWeb());
        root.addView(back);

        refreshConsoleStatus();
        return outer;
    }

    /** v8.53: 本地配置高德 Web 服务 Key，零 token、不硬编码、不明文进日志。 */
    private void showAmapKeyDialog() {
        try {
            final java.io.File keyFile = new java.io.File(getFilesDir(), "home/amap_key.txt");
            String cur = "";
            if (keyFile.isFile()) {
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                java.io.FileInputStream fis = new java.io.FileInputStream(keyFile);
                byte[] buf = new byte[256];
                int n;
                while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
                fis.close();
                cur = new String(bos.toByteArray(), "UTF-8").trim();
            }
            final android.widget.EditText et = new android.widget.EditText(this);
            et.setSingleLine(true);
            et.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                    | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
            et.setText(cur);
            et.setHint("高德开放平台 Web 服务 Key");
            final String masked = cur.length() >= 8
                    ? (cur.substring(0, 4) + "****" + cur.substring(cur.length() - 4)) : "未配置";
            showFloatingDialog(new android.app.AlertDialog.Builder(this)
                    .setTitle("高德导航 Key（仅本地保存）")
                    .setMessage("当前：" + masked + "\n仅存本机 files/home/amap_key.txt，不上传、不写入日志。")
                    .setView(et)
                    .setPositiveButton("保存", (d, w) -> {
                        String k = et.getText().toString().trim();
                        try {
                            if (k.isEmpty()) {
                                if (keyFile.exists()) keyFile.delete();
                                appendLog("高德导航 Key 已清除");
                            } else if (k.matches("[A-Za-z0-9]{8,64}")) {
                                java.io.File parent = keyFile.getParentFile();
                                if (parent != null && !parent.exists()) parent.mkdirs();
                                java.io.FileOutputStream fos = new java.io.FileOutputStream(keyFile, false);
                                fos.write((k + "\n").getBytes("UTF-8"));
                                fos.close();
                                appendLog("高德导航 Key 已保存（" + k.substring(0, 4) + "****" + "）");
                            } else {
                                ru.queuejw.lumetro.utils.FloatToast.show(this,
                                        "Key 格式不对：需 8-64 位字母或数字", Toast.LENGTH_SHORT);
                            }
                        } catch (Throwable t) {
                            ru.queuejw.lumetro.utils.FloatToast.show(this,
                                    "保存失败：" + t.getMessage(), Toast.LENGTH_SHORT);
                        }
                    })
                    .setNegativeButton("清除", (d, w) -> {
                        try { if (keyFile.exists()) keyFile.delete(); } catch (Throwable ignored) {}
                        appendLog("高德导航 Key 已清除");
                    })
                    .setNeutralButton("取消", null));
        } catch (Throwable t) {
            appendLog("高德 Key 设置失败：" + t.getMessage());
        }
    }

    private LinearLayout consoleCard(int color) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackgroundColor(color);
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        return c;
    }

    private LinearLayout.LayoutParams cardLp(int topMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = topMargin;
        return lp;
    }

    private TextView consoleSection(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(12);
        t.setTextColor(0xFF9AA5A0);
        return t;
    }

    private Button consoleButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(13);
        b.setBackgroundColor(0xFF2E4A42);
        b.setTextColor(0xFFE8E8E8);
        b.setAllCaps(false);
        return b;
    }

    private LinearLayout consoleEntry(String icon, String title, String desc) {
        LinearLayout c = consoleCard(0xFF262626);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView ic = new TextView(this);
        ic.setText(icon);
        ic.setTextSize(24);
        LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        icLp.rightMargin = dp(14);
        row.addView(ic, icLp);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(16);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(0xFFF2F4F8);
        texts.addView(t);
        TextView d = new TextView(this);
        d.setText(desc);
        d.setTextSize(11);
        d.setTextColor(0xFF8A93A6);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dLp.topMargin = dp(3);
        texts.addView(d, dLp);
        row.addView(texts);
        TextView arrow = new TextView(this);
        arrow.setText("›");
        arrow.setTextSize(28);
        arrow.setTextColor(0xFF6F7A90);
        row.addView(arrow);
        c.addView(row);
        return c;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void refreshConsoleStatus() {
        BackendService.readState(BackendService.stateFile(this), state -> ui.post(() -> {
            String token = BackendService.extract(state, "token");
            String pin = BackendService.extract(state, "pin");
            if (consoleStatus != null) consoleStatus.setText(token == null
                    ? "后端未运行" : "运行中 · 端口 8123");
            if (consolePin != null) consolePin.setText(token == null
                    ? "点「重启服务」启动内置后端" : ("PIN " + pin));
        }));
    }

    // v8.42 P0-3: 仅本地 loopback 与用户配置的后端被视为可信 origin。
    private static boolean isLoopbackHost(String host) {
        return "127.0.0.1".equals(host) || "localhost".equals(host) || "::1".equals(host);
    }

    private boolean isTrustedOrigin(Uri u) {
        if (u == null) return false;
        String scheme = u.getScheme();
        if (!"http".equals(scheme) && !"https".equals(scheme)) return false;
        String host = u.getHost();
        if (host == null) return false;
        int port = effectivePort(u);
        if (isLoopbackHost(host)) return true;
        if (host.equals(backendHost) && port == backendPort) return true;
        return boxOrigins.contains(host + ":" + port);
    }

    /** 导航到非可信 origin 时移除全部特权 JS 接口，回到本地 origin 再重新注入。 */
    private void syncJsInterfaces(WebView w, String url) {
        if (w == null || url == null) return;
        try {
            boolean trusted = isTrustedOrigin(Uri.parse(url));
            if (!trusted) {
                w.removeJavascriptInterface("CXNative");
                w.removeJavascriptInterface("CXPhoneBridge");
                jsBridgeAttached.remove(w);
                return;
            }
            if (!Boolean.TRUE.equals(jsBridgeAttached.get(w))) {
                w.addJavascriptInterface(new NativeBridge(), "CXNative");
                w.addJavascriptInterface(
                    new ru.queuejw.lumetro.web.PhoneBridge(getApplicationContext()), "CXPhoneBridge");
                jsBridgeAttached.put(w, Boolean.TRUE);
            }
        } catch (Throwable t) {
            logD("WebConsole", "syncJsInterfaces failed: " + t.getMessage());
        }
    }

    private void configureWeb(final WebView w, final int slotIdx) {
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);      // localStorage (session id)
        s.setDatabaseEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }
        syncJsInterfaces(w, "http://127.0.0.1:8123/");
        // v6.58: 手动编程录制结束回调——刷新快捷栏 + 通知前端同步按钮态。
        try {
            ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService.setGestureRecordCallback(
                (cnt, recTitle) -> ui.post(() -> {
                    try { if (searchPanel != null) searchPanel.renderShortcuts(); } catch (Throwable ignored) {}
                    try { w.evaluateJavascript("window.__cxRecordDone&&window.__cxRecordDone(" + cnt + ")", null); }
                    catch (Throwable ignored) {}
                })
            );
        } catch (Throwable ignored) {}
        // v6.21/v8.42: CXPhoneBridge 由 syncJsInterfaces 统一按可信 origin 注入/移除。
        CookieManager.getInstance().setAcceptCookie(true);
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            CookieManager.getInstance().setAcceptThirdPartyCookies(w, false);
        }
        w.setWebViewClient(new WebViewClient() {
            /**
             * v4.6/v4.8: 物理隔离——槽1/槽2/槽3 的主文档从 assets 里的独立前端提供
             * （chat.html/device.html/normal.html），而非后端 index.html。请求 URL 仍是
             * http://127.0.0.1:8123/?cxkey=...（同源，前端 token/cxkey 鉴权与 /api/ 请求照常），
             * 仅把主 HTML 内容换成对应版本。normal.html 与 index.html 功能一致，仅会话列表/搜索
             * 排除 cx/ 域特殊会话。API 请求一律放行到后端，不碰 codexd.py / RuntimePayload / 缓存逻辑。
             */
            @Override
            public android.webkit.WebResourceResponse shouldInterceptRequest(WebView view,
                    WebResourceRequest req) {
                try {
                    Uri u = req.getUrl();
                    if (u == null || !"GET".equalsIgnoreCase(req.getMethod())) return null;
                    if (!req.isForMainFrame()) return null; // 只拦主文档，iframe 子框架放行
                    String path = u.getPath();
                    if (path == null || !(("/".equals(path)) || ("/index.html".equals(path)))) return null;
                    // 用 configureWeb 捕获的 slotIdx 判断，不依赖 slotWebs 数组赋值时机。
                    // v4.8: 槽3（正常/自定义完整 Web 端）也走派生前端 normal.html——
                    // 与后端 index.html 功能一致，仅会话列表/搜索排除 cx/ 域特殊会话，
                    // 实现"特殊会话不出现在正常会话管理"。红线 index.html 不动。
                    String asset = null;
                    if (slotIdx == 1) asset = "payload/codexweb/ui/chat.html";
                    else if (slotIdx == 2) asset = "payload/codexweb/ui/device.html";
                    else if (slotIdx == 3) asset = "payload/codexweb/ui/normal.html";
                    if (asset == null) return null;
                    java.io.InputStream is = getAssets().open(asset);
                    return new android.webkit.WebResourceResponse("text/html", "UTF-8", is);
                } catch (Throwable t) {
                    logD("WebConsole", "front intercept failed: " + t.getMessage());
                    return null; // 兜底：放行到后端原始页面
                }
            }
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (u != null && ("http".equals(u.getScheme()) || "https".equals(u.getScheme()))) {
                    // The file bridge is only safe on our own local origin.
                    // Send external links to the browser instead of loading
                    // them into a WebView that has a JS interface attached.
                    if ("127.0.0.1".equals(u.getHost()) && u.getPort() == 8123) return false;
                    // 瘦壳版：用户配置的 CodexWeb 后端同样留在 WebView 内。
                    String host = u.getHost();
                    int port = u.getPort();
                    if (host != null && host.equals(backendHost) && effectivePort(u) == backendPort) return false;
                    // v131: the embedded box console iframe navigates here. It is
                    // registered explicitly by the page via CXNative.allowBoxOrigin
                    // and normally loads as a subframe (which skips this callback),
                    // but allow it here too so in-frame links keep working.
                    if (host != null && boxOrigins.contains(host + ":" + effectivePort(u))) return false;
                    try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) {}
                    return true;
                }
                return true;
            }
            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                syncJsInterfaces(view, url);
            }
            @Override
            public void onPageFinished(WebView view, String url) {
                syncJsInterfaces(view, url);
                // The page script removes ?token= from the URL on load; mirror that
                // here so the address never lingers in WebView history either.
                if (url != null && url.contains("token=")) {
                    String clean = url.replaceFirst("([?&])token=[^&]*&?", "$1");
                    clean = clean.replaceAll("[?&]$", "");
                    view.loadUrl("javascript:history.replaceState(null,'','" + clean + "')");
                }
                // v4.2: 槽0 已是原生面板，无 WebView；此处只处理 1/2/3。
                // 每个 WebView 绑定自己的会话+模式（真隔离核心）。
                injectSlotBinding(view, slotIdx, 0);
                injectPrefill(view, 0);
                injectNativeShortcuts(view, 0);
                injectVoiceSubmitHook(view, 0);
                injectAutoSpeakHook(view, 0);
                injectReadAloudButtons(view, 0);
                // v4.3: 槽1锁chat/槽2锁device/槽3锁custom——隐藏模式切换入口 +
                // 精简界面（移除与本槽无关的工具按钮），纯运行时 JS，不改 index.html。
                injectSlotChrome(view, slotIdx, 0);
                // v7.08/v7.22: 页面重载后重新注入底板/页面透明 CSS（不改 HTML 文件），
                // 并对当前 WebView 直接注入一次，保证对话/模式槽首屏即受控
                applyWebPanelAlpha(aiPanelAlpha, aiPanelMenuAlpha);
                injectWebAlpha(view);
                // v4.3: 槽3 恢复用户自定义的显示名到 Web 侧。
                if (slotIdx == 3) applyCustomSlotNameToWeb(slotLabel(3));
                // v4.2: 槽2 页面就绪后，经 WebView api() 拉取收藏/历史/快捷指令数据。
                if (slotIdx == 2) fetchPanelData();
                // v3.2.31: 页面就绪后聚焦输入框并弹键盘（仅活动槽，呼出即可输入）。
                if (slotIdx == activeSlot) focusPromptAndShowKeyboard(0);
                // v3.2.32: 兜底淡入（仅活动槽）。
                if (slotIdx == activeSlot) ui.postDelayed(WebConsoleActivity.this::revealWeb, 500);
            }
        });
        w.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int p) {
                // v2.5: 全屏 WebView，无原生进度条
            }
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                filePathCallback = callback;
                try {
                    Intent intent = params.createIntent();
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    startActivityForResult(Intent.createChooser(intent, "选择文件"), REQ_PICK_FILE);
                } catch (Exception ex) {
                    if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                    filePathCallback = null;
                    appendLog("file chooser failed: " + ex);
                }
                return true;
            }
            // The page uses window.confirm()/alert() for destructive actions and
            // the "API unreachable, still send?" guard. Without these overrides
            // WebView silently dismisses JS dialogs (confirm -> false), so those
            // actions appear to do nothing. Show real native dialogs instead.
            @Override
            public boolean onJsAlert(WebView view, String url, String message, final JsResult result) {
                showFloatingDialog(new AlertDialog.Builder(WebConsoleActivity.this)
                        .setTitle("提示")
                        .setMessage(message)
                        .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int which) { result.confirm(); }
                        })
                        .setOnCancelListener(new DialogInterface.OnCancelListener() {
                            public void onCancel(DialogInterface d) { result.cancel(); }
                        }));
                return true;
            }
            @Override
            public boolean onJsConfirm(WebView view, String url, String message, final JsResult result) {
                showFloatingDialog(new AlertDialog.Builder(WebConsoleActivity.this)
                        .setTitle("确认")
                        .setMessage(message)
                        .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int which) { result.confirm(); }
                        })
                        .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int which) { result.cancel(); }
                        })
                        .setOnCancelListener(new DialogInterface.OnCancelListener() {
                            public void onCancel(DialogInterface d) { result.cancel(); }
                        }));
                return true;
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == NewsTabController.REQ_BACKUP_EXPORT
                || requestCode == NewsTabController.REQ_BACKUP_IMPORT
                || requestCode == NewsTabController.REQ_NOTES_EXPORT) {
            NewsTabController.onActivityResult(this, requestCode, resultCode, data);
            return;
        }
        if (requestCode == REQ_STYLE_IMAGE) {
            final String key = pendingStyleImageKey;
            pendingStyleImageKey = null;
            if (key != null && resultCode == RESULT_OK && data != null && data.getData() != null) {
                final android.net.Uri uri = data.getData();
                new Thread(() -> {
                    boolean isIcon = ru.queuejw.lumetro.components.freeform.StyleImageStore.SEND_ICON.equals(key);
                    int maxEdge = isIcon
                            ? ru.queuejw.lumetro.components.freeform.StyleImageStore.MAX_EDGE_ICON
                            : ru.queuejw.lumetro.components.freeform.StyleImageStore.MAX_EDGE_BACKGROUND;
                    boolean ok = ru.queuejw.lumetro.components.freeform.StyleImageStore.INSTANCE
                            .importSync(WebConsoleActivity.this, key, uri, maxEdge);
                    ui.post(() -> {
                        applyFloatAppearance();
                        if (searchPanel != null) searchPanel.applyAppearance();
                        ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this,
                                ok ? (isIcon ? "发送按钮图标已压缩并应用" : "DIY 图片已应用") : "图片导入失败",
                                android.widget.Toast.LENGTH_SHORT);
                    });
                }).start();
            }
            return;
        }
        if (requestCode != REQ_PICK_FILE) return;
        ValueCallback<Uri[]> callback = filePathCallback;
        filePathCallback = null;
        if (callback == null) return;
        // Cancel WebView's own FileList: the JS side receives staged files via
        // __cxFileReady() and uploads through the normal /api/files/upload API.
        callback.onReceiveValue(null);
        if (resultCode != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        for (Uri u : uris) stageUpload(u);
    }

    private void stageUpload(Uri uri) {
        new Thread(() -> {
            File dst = null;
            try {
                String name = uri.getLastPathSegment();
                if (name == null || name.isEmpty()) name = "file";
                name = safeName(name);
                File dir = new File(getFilesDir(), "uploads");
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("mkdir failed");
                dst = File.createTempFile("cxup-", "-" + name, dir);
                try (InputStream in = getContentResolver().openInputStream(uri);
                     OutputStream out = new FileOutputStream(dst)) {
                    if (in == null) throw new IOException("cannot open " + uri);
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                final String id = UUID.randomUUID().toString().replace("-", "");
                final String fname = name;
                pendingUploads.put(id, dst);
                ui.post(() -> web.evaluateJavascript(
                        "window.__cxFileReady && window.__cxFileReady("
                                + JSONObject.quote(id) + "," + JSONObject.quote(fname) + ")", null));
                appendLog("staged upload " + name + " " + dst.length() + "B");
            } catch (Exception ex) {
                if (dst != null) dst.delete();
                final String msg = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                appendLog("stage upload failed: " + msg);
                ui.post(() -> web.evaluateJavascript(
                        "window.__cxFileError && window.__cxFileError("
                                + JSONObject.quote(msg) + ")", null));
            }
        }).start();
    }

    /** Lets the settings page check / request exemption from Doze on ROMs
     *  that otherwise freeze the background service. */
    public class NativeBridge {
        /**
         * v160: WebView 前端把 /api/chat/stream 的 SSE 事件推给原生日志悬浮层。
         * 纯状态转发（running/step/log），不碰会话/计费；驱动 AiConsoleClient
         * 的 listener，进而让 SidebarAccessibilityService 持有的 AiLogOverlay
         * 显示/更新/收起。前端是运行态的唯一真相来源，原生侧此前无感知。
         */
        @JavascriptInterface
        public void aiLog(String phase, String label, String detail) {
            try {
                AiConsoleClient.INSTANCE.pushWebLog(
                        phase == null ? "" : phase,
                        label == null ? "" : label,
                        detail == null ? "" : detail);
            } catch (Throwable t) {
                try { ExternalLogger.INSTANCE.log("AiLogBridge", "push failed: " + t.getMessage()); }
                catch (Throwable ignored) {}
            }
        }

        /**
         * v164: WebView 前端在 send() 拿到新 job id 后推送，供悬浮层紧急刹车使用。
         * WebView 任务不走原生 sendTask/activeJob，这是原生侧获知当前 job 的唯一通道。
         */
        @JavascriptInterface
        public void aiJob(String job) {
            try {
                AiConsoleClient.INSTANCE.setWebJob(job == null ? "" : job);
            } catch (Throwable t) {
                try { ExternalLogger.INSTANCE.log("AiLogBridge", "aiJob failed: " + t.getMessage()); }
                catch (Throwable ignored) {}
            }
        }

        /** v6.53: 耗电基线——实时读取量化报告（纯本地零 token）。 */
        @JavascriptInterface
        public String getPowerBaseline() {
            try { return PowerBaseline.get().snapshot(WebConsoleActivity.this); }
            catch (Throwable t) { return "读取耗电基线失败：" + safeMsg(t instanceof Exception ? (Exception) t : new Exception(t)); }
        }

        /** v6.53: 耗电基线——重置起点（装上后先调一次，拔电静置一段时间再读）。 */
        @JavascriptInterface
        public void resetPowerBaseline() {
            try { PowerBaseline.get().reset(WebConsoleActivity.this); }
            catch (Throwable ignored) { }
        }

        /** v6.58: 手动编程——显示录制悬浮球并开始录制（纯本地零 token）。 */
        @JavascriptInterface
        public void startGestureRecord() {
            ui.post(() -> {
                try {
                    ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService.startGestureRecord("手动编程");
                    ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "已开始录制：正常操作手机，点悬浮球结束", Toast.LENGTH_SHORT);
                } catch (Throwable t) { ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "无法开始录制：" + t.getMessage(), Toast.LENGTH_SHORT); }
            });
        }

        /** v6.58: 手动编程——再次点击：结束录制并归档，或开始。 */
        @JavascriptInterface
        public void toggleGestureRecord() {
            ui.post(() -> {
                try { ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService.toggleGestureRecord(); }
                catch (Throwable t) { ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "录制操作失败：" + t.getMessage(), Toast.LENGTH_SHORT); }
            });
        }

        /** v6.58: 查询录制状态，供前端按钮态同步。 */
        @JavascriptInterface
        public boolean isGestureRecording() {
            try { return ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService.isGestureRecording(); }
            catch (Throwable t) { return false; }
        }

        /* ===== v6.1.2: 手机控制任务草稿桥——供紧急刹车(native stopWebJob，前端收不到 end)兜底归档失败记录 ===== */
        @JavascriptInterface
        public void cacheFailDraft(String title, String turnsJson, String stepsJson) {
            try { AiConsoleClient.INSTANCE.cacheFailDraft(title, turnsJson, stepsJson); }
            catch (Throwable t) { logD("WebConsole", "cacheFailDraft failed: " + t.getMessage()); }
        }
        @JavascriptInterface
        public void clearFailDraft() {
            try { AiConsoleClient.INSTANCE.clearFailDraft(); }
            catch (Throwable t) { logD("WebConsole", "clearFailDraft failed: " + t.getMessage()); }
        }
        @JavascriptInterface
        public boolean archiveFailDraftNative(String reason) {
            try { return AiConsoleClient.INSTANCE.archiveFailDraftNative(reason); }
            catch (Throwable t) { return false; }
        }

        /** v131/v8.42 P0-3: 仅允许 loopback 或用户配置的后端注册为 box console origin，
         *  拒绝任意公网域名，防止特权 JS 接口外溢到外部页面。 */
        @JavascriptInterface
        public void allowBoxOrigin(String url) {
            try {
                Uri u = Uri.parse(url);
                String scheme = u.getScheme();
                String host = u.getHost();
                if (host == null || (!"https".equals(scheme) && !"http".equals(scheme))) return;
                if (!isLoopbackHost(host) && !host.equals(backendHost)) return;
                int port = u.getPort();
                if (port < 0) port = "https".equals(scheme) ? 443 : 80;
                boxOrigins.add(host + ":" + port);
            } catch (Exception ignored) {}
        }

        /** v134/v8.42: 导航 box console 前强制走可信 origin 白名单。 */
        @JavascriptInterface
        public void openBoxConsole(String url) {
            try {
                Uri u = Uri.parse(url);
                String scheme = u.getScheme();
                String host = u.getHost();
                if (host == null || (!"https".equals(scheme) && !"http".equals(scheme))) return;
                if (!isLoopbackHost(host) && !host.equals(backendHost)) return;
                int port = u.getPort();
                if (port < 0) port = "https".equals(scheme) ? 443 : 80;
                boxOrigins.add(host + ":" + port);
                final String target = url;
                ui.post(() -> {
                    syncJsInterfaces(web, target);
                    web.loadUrl(target);
                });
            } catch (Exception ignored) {}
        }

        /** v134: leave the box console and come back to the phone-side UI. */
        @JavascriptInterface
        public void exitBoxConsole() {
            ui.post(() -> {
                if (web.canGoBack()) web.goBack();
                else openConfiguredBackend();
            });
        }

        /** 侧边栏「退出到控制台」：回到原生服务控制台（重启/停止/远程WEB）。 */
        @JavascriptInterface
        public void exitWeb() {
            ui.post(WebConsoleActivity.this::showConsole);
        }

        /** 控制台「远程 Web 前端」卡片由页面 JS 也可触发。 */
        @JavascriptInterface
        public void openRemote() {
            ui.post(WebConsoleActivity.this::openRemote);
        }

        /** 侧栏「启动器设置」：打开工作台设置页（AI 窗/九键/图标包等）。 */
        @JavascriptInterface
        public void openLauncherSettings() {
            ui.post(() -> {
                try {
                    collapseFloat();   // v7.13: 设置页层级低于 AI 浮层，主动让出
                    Intent i = new Intent(WebConsoleActivity.this,
                            ru.queuejw.lumetro.components.freeform.WorkbenchSettingsActivity.class);
                    startActivity(i);
                } catch (Throwable t) {
                    ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "无法打开设置：" + t.getMessage(),
                            Toast.LENGTH_SHORT);
                }
            });
        }

        /** 侧栏「控制台」：切到原生服务控制台（重启/停止/远程 WEB/显示 PIN）。 */
        @JavascriptInterface
        public void openNativeConsole() {
            ui.post(WebConsoleActivity.this::showConsole);
        }

        /** v8.84: 侧栏「🗣 朗读引擎」：打开系统/轻语 LtVox 离线 TTS 设置面板。 */
        @JavascriptInterface
        public void openTtsSettings() {
            ui.post(() -> {
                try {
                    ViewGroup host = aiFloatShown && aiFloatPanel != null ? aiFloatPanel : (ViewGroup) consoleRootView;
                    if (host != null) TtsSettingsSheet.show(WebConsoleActivity.this, host);
                } catch (Throwable t) {
                    logD(TAG_AI_FLOAT, "openTtsSettings err=" + t);
                }
            });
        }

        /** v8.85: 侧栏「自动朗读」状态与切换。 */
        @JavascriptInterface
        public boolean autoReadState() {
            return DriveModeController.isAutoRead(WebConsoleActivity.this);
        }

        @JavascriptInterface
        public void toggleAutoRead() {
            ui.post(() -> {
                boolean on = !DriveModeController.isAutoRead(WebConsoleActivity.this);
                DriveModeController.setAutoRead(WebConsoleActivity.this, on);
                if (!on) AiSpeaker.stop(null);
                refreshAutoReadShortcut();
                ru.queuejw.lumetro.utils.FloatToast.show(
                        WebConsoleActivity.this, on ? "自动朗读：开" : "自动朗读：关",
                        android.widget.Toast.LENGTH_SHORT);
                logD(TAG_AI_FLOAT, "autoRead toggled=" + on);
            });
        }

        /** v8.85/v8.98: AI 回复完成后由运行时 MutationObserver 回传，受自动朗读开关控制。 */
        @JavascriptInterface
        public void aiAutoSpeak(String text, String key) {
            ui.post(() -> {
                if (text == null || text.trim().isEmpty()) return;
                if (!DriveModeController.isAutoRead(WebConsoleActivity.this)) return;
                logD(TAG_AI_FLOAT, "autoSpeak len=" + text.length() + " key=" + key);
                startAiSpeak(key, text.trim());
            });
        }

        /** v8.98: 会话对话下方「朗读 / 重读 / 停止」，重复点当前条目即停止，停后可随时重读。 */
        @JavascriptInterface
        public void aiSpeakMessage(String key, String text) {
            ui.post(() -> {
                if (text == null || text.trim().isEmpty()) return;
                String k = key == null ? "" : key;
                if (speakingBusy && k.equals(speakingKey)) {
                    AiSpeaker.stop(WebConsoleActivity.this);
                    return;
                }
                startAiSpeak(k, text.trim());
            });
        }

        @JavascriptInterface
        public void aiStopSpeak() {
            ui.post(() -> {
                AiSpeaker.stop(WebConsoleActivity.this);
                speakingBusy = false;
                speakingKey = "";
                refreshReadAloudButtons();
            });
        }

        /** v8.98: 供 Web 侧同步按钮状态：activeMessageKey|busy(0/1)。 */
        @JavascriptInterface
        public String aiSpeakState() {
            return speakingKey + "|" + (speakingBusy ? "1" : "0");
        }

        private void startAiSpeak(String key, String text) {
            speakingKey = key == null ? "" : key;
            speakingBusy = true;
            markSpokeAndRefresh(speakingKey);
            AiSpeaker.speak(WebConsoleActivity.this, WebConsoleActivity.this, text, () -> {
                ui.post(() -> {
                    speakingBusy = false;
                    refreshReadAloudButtons();
                    onAiSpeakFinished();
                });
                return kotlin.Unit.INSTANCE;
            });
        }

        private void markSpokeAndRefresh(String key) {
            if (web == null) return;
            try {
                String k = key == null ? "" : key;
                web.evaluateJavascript("(function(){var k=" + JSONObject.quote(k) + ";"
                    + "if(k){var bs=document.querySelectorAll('[data-cx-read-btn]');"
                    + "for(var i=0;i<bs.length;i++){if(bs[i].getAttribute('data-cx-read-btn')===k){"
                    + "var m=bs[i].closest('.msg');if(m)m.setAttribute('data-cx-spoke','1');break;}}}"
                    + "if(window.__cxReadBtnSync)window.__cxReadBtnSync();})()", null);
            } catch (Throwable ignored) {}
        }

        private void refreshReadAloudButtons() {
            if (web == null) return;
            try {
                web.evaluateJavascript("(function(){if(window.__cxReadBtnSync)window.__cxReadBtnSync();})()", null);
            } catch (Throwable ignored) {}
        }

        /** v8.93: 朗读结束后对焦当前输入栏并呼出键盘；驾驶模式下补一次自动开麦。 */
        private void onAiSpeakFinished() {
            if (isFinishing() || isDestroyed() || !aiFloatShown || showingConsole
                    || ru.queuejw.lumetro.components.core.ai.PendingStickyBar.isShown()) return;
            if (activeSlot == 0) {
                if (searchPanel != null && searchPanel.input() != null) {
                    focusAndForceImeFloat(searchPanel.input());
                }
            } else if (web != null) {
                focusPromptAndShowKeyboard(0);
            }
            attachAiVoiceBubble();
            if (DriveModeController.isDriveMode()) {
                ui.postDelayed(() -> {
                    if (DriveModeController.isDriveMode()) {
                        KeyboardVoiceBubble.autoStartVoice(WebConsoleActivity.this);
                    }
                }, 420L);
            }
            logD(TAG_AI_FLOAT, "autoSpeak done -> refocus input slot=" + activeSlot);
        }

        /** v8.84: 语音浮层文本端点判停用的 #prompt 实时镜像。 */
        @JavascriptInterface
        public void aiPromptText(String s) {
            promptTextMirror = s == null ? "" : s;
        }

        /**
         * v8.90: WebView 前端以 CSS px 上报输入区(.composer)与输入行(#prompt)矩形。
         * 前端 viewport=device-width，1 CSS px = 1 dp，必须乘 density 才是屏幕物理像素；
         * v8.89 漏乘 density 导致光条缩小到 1/density 并严重错位。
         * 仅接受当前活动槽的上报，避免后台槽 WebView 覆盖矩形。
         */
        @JavascriptInterface
        public void aiInputGeometry(int slot, int boxL, int boxT, int boxW, int boxH,
                                    int taL, int taT, int taW, int taH) {
            if (slot != activeSlot || boxW <= 0 || boxH <= 0) return;
            ui.post(() -> {
                WebView w = web;
                if (w == null || slot != activeSlot) return;
                try {
                    float d = w.getResources().getDisplayMetrics().density;
                    int[] loc = new int[2];
                    w.getLocationOnScreen(loc);
                    int bl = loc[0] + Math.round(boxL * d);
                    int bt = loc[1] + Math.round(boxT * d);
                    int br = bl + Math.round(boxW * d);
                    int bb = bt + Math.round(boxH * d);
                    promptRect = new android.graphics.Rect(bl, bt, br, bb);
                    if (taW > 0 && taH > 0) {
                        int tl = loc[0] + Math.round(taL * d);
                        int tt = loc[1] + Math.round(taT * d);
                        int tw = Math.round(taW * d);
                        int th = Math.round(taH * d);
                        int hotW = Math.min((int) (d * 82), Math.max((int) (d * 48), tw / 3));
                        promptHotRect = new android.graphics.Rect(
                                Math.max(bl, tl + tw - hotW), tt,
                                Math.min(br, tl + tw), tt + th);
                    } else {
                        int hotW = Math.min((int) (d * 82), Math.max((int) (d * 48), (br - bl) / 3));
                        promptHotRect = new android.graphics.Rect(br - hotW, bt, br, bb);
                    }
                    promptRectSlot = slot;
                } catch (Throwable ignored) {}
            });
        }

        /** v8.89: 兼容旧调用，#prompt 矩形 → 换算屏幕坐标。 */
        @JavascriptInterface
        public void aiPromptRect(int left, int top, int width, int height) {
            aiInputGeometry(activeSlot, left, top, width, height,
                    left, top, width, height);
        }

        /**
         * v3.2.29: 输入框正在拼的字母 → 转发给工作台做 T9 应用匹配（工作台常驻底部）。
         * 经 AiConsoleClient 单例 sink 跨组件传递，避免 Activity 与浮层相互持有引用。
         */
        @JavascriptInterface
        public void aiAppQuery(String q) {
            // @JavascriptInterface 运行在 WebView 的 JavaBridge 后台线程，
            // 而下游 sink 要操作工作台浮层的 View（removeAllViews/addView），
            // 必须切回主线程，否则 CalledFromWrongThreadException 被 runCatching
            // 吞掉 → 应用槽位被清空且不再重建 → 工作台空白。
            final String query = q == null ? "" : q;
            ui.post(() -> {
                try {
                    AiConsoleClient.INSTANCE.submitAppQuery(query);
                } catch (Throwable ignored) {}
            });
        }

        /** v4.1: 槽绑定脚本回传该槽会话 id，原生持有以便一次性槽离开时销毁。 */
        @JavascriptInterface
        public void cxSlotSid(int idx, String sid) {
            if (idx < 0 || idx >= SLOT_COUNT) return;
            slotSids[idx] = sid;
            logD("WebConsole", "cxSlotSid[" + idx + "]=" + (sid == null ? "" : sid));
        }

        /** v7.43: 新闻「✦ 问 AI」会话 id 回传；离开 AI 窗时原生删除，不留历史。 */
        @JavascriptInterface
        public void cxEphemeralAskSid(String sid) {
            ui.post(() -> {
                newsAskSid = sid == null ? "" : sid;
                logD("WebConsole", "newsAskSid=" + newsAskSid);
            });
        }

        /** v7.23: 对话槽(1)/模式槽(3) 侧边栏设置本槽 Web 背景，同步原生底板；alphaPct<0 表示清除。 */
        @JavascriptInterface
        public void setSlotWebBg(int slot, String hex, int alphaPct) {
            if (slot != 1 && slot != 3) return;
            ui.post(() -> {
                try {
                    android.content.SharedPreferences sp = getSharedPreferences(PREFS_WORKBENCH_F, MODE_PRIVATE);
                    if (alphaPct < 0 || hex == null || !hex.trim().matches("#[0-9a-fA-F]{6}")) {
                        sp.edit().remove("slot_web_bg_" + slot)
                                .remove("slot_web_bg_alpha_" + slot).apply();
                    } else {
                        sp.edit().putString("slot_web_bg_" + slot, hex.trim())
                                .putInt("slot_web_bg_alpha_" + slot, Math.max(0, Math.min(100, alphaPct))).apply();
                    }
                    applyFloatingWindow();
                } catch (Throwable ignored) {}
            });
        }

        // ===== v4.8: 收藏任务（离线完整回放）——由前端整段对话回传，纯本地入库 =====
        @JavascriptInterface
        public void saveTaskReplay(final String title, final String turnsJson) {
            saveTaskReplayFlow(title, turnsJson, "[]");
        }

        /** v5.1: 收藏任务流程——连同编排的确定性步骤一起入库，按指令去重。 */
        @JavascriptInterface
        public void saveTaskReplayFlow(final String title, final String turnsJson, final String stepsJson) {
            ui.post(() -> {
                try {
                    String id = TaskReplayStore.getInstance(WebConsoleActivity.this)
                            .add(title == null ? "任务" : title,
                                 turnsJson == null ? "[]" : turnsJson,
                                 stepsJson == null ? "[]" : stepsJson);
                    if (searchPanel != null) searchPanel.renderShortcuts(
                            activeSlot == 0 ? searchPanel.currentFilter() : "");
                    if (id.isEmpty()) {
                        ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "该任务已收藏，未重复添加", Toast.LENGTH_SHORT);
                    } else {
                        ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this,
                                "已收藏任务流程（" + TaskReplayStore.getInstance(WebConsoleActivity.this).list().size() + "）",
                                Toast.LENGTH_SHORT);
                    }
                    logD("WebConsole", "saveTaskReplayFlow id=" + id);
                } catch (Throwable t) {
                    logD("WebConsole", "saveTaskReplayFlow failed: " + t.getMessage());
                }
            });
        }

        /** v5.2: 任务完成后自动归档——静默入库（去重+上限10 FIFO），刷新快捷栏，无 Toast 打扰。
         *  返回是否真正新增（供前端决定是否提示）。零 token、不联网。 */
        @JavascriptInterface
        public boolean archiveAutoTask(final String title, final String turnsJson, final String stepsJson) {
            final boolean[] added = {false};
            ui.post(() -> {
                try {
                    String id = TaskReplayStore.getInstance(WebConsoleActivity.this)
                            .add(title == null || title.trim().isEmpty() ? "任务" : title,
                                 turnsJson == null ? "[]" : turnsJson,
                                 stepsJson == null ? "[]" : stepsJson);
                    added[0] = !id.isEmpty();
                    // v5.3: 归档任务不再进快捷栏，无需 renderShortcuts；历史面板由前端自行刷新。
                    logD("WebConsole", "archiveAutoTask added=" + added[0]
                            + " total=" + TaskReplayStore.getInstance(WebConsoleActivity.this).list().size());
                } catch (Throwable t) {
                    logD("WebConsole", "archiveAutoTask failed: " + t.getMessage());
                }
            });
            return added[0];
        }

        // ===== v5.3: 手机控制槽「历史记录」面板——归档任务统一管理，纯本地零 token =====
        /** 同步返回归档任务列表 JSON：[{id,title,ts,steps}]，供 device.html 渲染历史面板。 */
        @JavascriptInterface
        public String listArchivedTasks() {
            try {
                org.json.JSONArray arr = new org.json.JSONArray();
                for (ru.queuejw.lumetro.web.TaskReplayStore.TaskReplay tr
                        : ru.queuejw.lumetro.web.TaskReplayStore.getInstance(WebConsoleActivity.this).list()) {
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("id", tr.getId());
                    o.put("title", tr.getTitle());
                    o.put("ts", tr.getTs());
                    int n = 0;
                    try { n = new JSONArray(tr.getStepsJson()).length(); } catch (Throwable ig) {}
                    o.put("steps", n);
                    arr.put(o);
                }
                return arr.toString();
            } catch (Throwable t) { return "[]"; }
        }

        /** 点击归档任务：真实执行其流程（复用 v5.2 的 flow 回放）。 */
        @JavascriptInterface
        public void runArchivedTask(final String id) {
            ui.post(() -> executeTaskFlowById(id));
        }

        /** 长按/更多：流程审查——原生可编辑步骤列表，支持手动调整后保存/执行。 */
        @JavascriptInterface
        public void reviewArchivedTask(final String id) {
            ui.post(() -> showTaskReview(id));
        }

        /** 重命名归档任务：原生输入框，回调写库。 */
        @JavascriptInterface
        public void renameArchivedTask(final String id, final String current) {
            ui.post(() -> showArchiveRename(id, current));
        }

        /** 删除归档任务。 */
        @JavascriptInterface
        public void removeArchivedTask(final String id) {
            ui.post(() -> {
                try {
                    TaskReplayStore.getInstance(WebConsoleActivity.this).remove(id);
                    ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "已删除该历史任务", Toast.LENGTH_SHORT);
                    if (slotWebs[2] != null) slotWebs[2].evaluateJavascript(
                            "window.__cxHistoryDirty && window.__cxHistoryDirty()", null);
                } catch (Throwable t) { logD("WebConsole", "removeArchivedTask failed: " + t.getMessage()); }
            });
        }

        /** v5.6: 收藏归档任务到本地搜索快捷栏——转成 AI_TASK 类型自由快捷，点按直接真实执行流程。 */
        @JavascriptInterface
        public void favoriteArchivedTask(final String id) {
            ui.post(() -> {
                try {
                    ru.queuejw.lumetro.web.TaskReplayStore.TaskReplay tr =
                            TaskReplayStore.getInstance(WebConsoleActivity.this).get(id);
                    if (tr == null) {
                        ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "任务已不存在", Toast.LENGTH_SHORT);
                        return;
                    }
                    String title = tr.getTitle();
                    // v6.7.9: 收藏即烘焙——把标题/步骤/对话数据打包进快捷 value，自包含保存，
                    // 删除归档任务或 FIFO 挤出后快捷仍可执行（不再依赖 TaskReplayStore）。
                    String baked = TaskReplayStore.packForShortcut(tr);
                    // v5.7: 去重——同一历史任务只允许收藏一次。兼容旧 value(纯id)与新 value(SC1:...)，
                    // 统一用 shortcutId 取出任务 id 比较。
                    boolean exists = false;
                    for (ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding fb
                            : ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Companion
                                    .getInstance(WebConsoleActivity.this).listFree()) {
                        if (fb.getType() == ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.AI_TASK
                                && id.equals(TaskReplayStore.shortcutId(fb.getValue()))) { exists = true; break; }
                    }
                    if (exists) {
                        ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "该任务已在快捷栏，请勿重复收藏", Toast.LENGTH_SHORT);
                        return;
                    }
                    ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding binding =
                            new ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding(
                                    ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.AI_TASK,
                                    baked, title, "");
                    ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Companion
                            .getInstance(WebConsoleActivity.this).addFree(binding);
                    String filter = searchPanel == null ? "" : searchPanel.currentFilter();
                    if (searchPanel != null) searchPanel.renderShortcuts(filter);
                    ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "已收藏至快捷栏：" + title, Toast.LENGTH_SHORT);
                } catch (Throwable t) { logD("WebConsole", "favoriteArchivedTask failed: " + t.getMessage()); }
            });
        }

        // ===== v6.0: 失败/未完成任务记录（手机控制槽，纯本地零 token）=====
        /** 失败任务入库（含指令原文、对话轮次、闭环步骤、失败原因），不入成功归档、不可回放。 */
        @JavascriptInterface
        public boolean archiveFailedTask(final String title, final String turnsJson,
                                         final String stepsJson, final String reason) {
            try {
                ru.queuejw.lumetro.web.FailedTaskStore.getInstance(WebConsoleActivity.this).add(
                        title == null || title.trim().isEmpty() ? "任务" : title,
                        turnsJson == null ? "[]" : turnsJson,
                        stepsJson == null ? "[]" : stepsJson,
                        reason == null ? "" : reason);
                logD("WebConsole", "archiveFailedTask reason=" + reason);
                return true;
            } catch (Throwable t) {
                logD("WebConsole", "archiveFailedTask failed: " + t.getMessage());
                return false;
            }
        }

        /** 同步返回失败记录列表 JSON：[{id,title,ts,steps,reason}]，供 device.html 渲染。 */
        @JavascriptInterface
        public String listFailedTasks() {
            try {
                org.json.JSONArray arr = new org.json.JSONArray();
                for (ru.queuejw.lumetro.web.FailedTaskStore.FailedTask f
                        : ru.queuejw.lumetro.web.FailedTaskStore.getInstance(WebConsoleActivity.this).list()) {
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("id", f.getId());
                    o.put("title", f.getTitle());
                    o.put("ts", f.getTs());
                    o.put("reason", f.getReason());
                    int n = 0;
                    try { n = new JSONArray(f.getStepsJson()).length(); } catch (Throwable ig) {}
                    o.put("steps", n);
                    arr.put(o);
                }
                return arr.toString();
            } catch (Throwable t) { return "[]"; }
        }

        /** 查看失败记录详情：原生弹窗展示指令原文+失败原因+对话轮次（只读，可复制）。 */
        @JavascriptInterface
        public void showFailedTask(final String id) {
            ui.post(() -> {
                try {
                    ru.queuejw.lumetro.web.FailedTaskStore.FailedTask f =
                            ru.queuejw.lumetro.web.FailedTaskStore.getInstance(WebConsoleActivity.this)
                                    .list().stream().filter(x -> id.equals(x.getId())).findFirst().orElse(null);
                    if (f == null) {
                        ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "记录已不存在", Toast.LENGTH_SHORT);
                        return;
                    }
                    StringBuilder sb = new StringBuilder();
                    sb.append("失败原因：").append(f.getReason()).append("\n\n");
                    sb.append("指令：").append(f.getTitle()).append("\n\n");
                    int n = 0;
                    try { n = new JSONArray(f.getTurnsJson()).length(); } catch (Throwable ig) {}
                    sb.append("对话轮次：").append(n).append("\n\n");
                    try {
                        org.json.JSONArray turns = new org.json.JSONArray(f.getTurnsJson());
                        for (int i = 0; i < turns.length(); i++) {
                            org.json.JSONObject t = turns.optJSONObject(i);
                            if (t == null) continue;
                            sb.append("【").append(t.optString("role", "?")).append("】")
                              .append(t.optString("text", "")).append("\n\n");
                        }
                    } catch (Throwable ig) { sb.append(f.getTurnsJson()); }
                    ScrollView sv = new ScrollView(WebConsoleActivity.this);
                    TextView tv = new TextView(WebConsoleActivity.this);
                    tv.setText(sb.toString());
                    tv.setTextIsSelectable(true);
                    tv.setTextSize(13);
                    tv.setPadding(28, 20, 28, 20);
                    sv.addView(tv);
                    showFloatingDialog(new AlertDialog.Builder(WebConsoleActivity.this)
                            .setTitle("失败任务详情")
                            .setView(sv)
                            .setPositiveButton("关闭", null));
                } catch (Throwable t) {
                    logD("WebConsole", "showFailedTask failed: " + t.getMessage());
                }
            });
        }

        @JavascriptInterface
        public void removeFailedTask(final String id) {
            ui.post(() -> {
                try {
                    ru.queuejw.lumetro.web.FailedTaskStore.getInstance(WebConsoleActivity.this).remove(id);
                    ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "已删除该失败记录", Toast.LENGTH_SHORT);
                    refreshFailPanel();
                } catch (Throwable t) { logD("WebConsole", "removeFailedTask failed: " + t.getMessage()); }
            });
        }

        @JavascriptInterface
        public void clearFailedTasks() {
            ui.post(() -> {
                try {
                    ru.queuejw.lumetro.web.FailedTaskStore.getInstance(WebConsoleActivity.this).clear();
                    ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "失败记录已清空", Toast.LENGTH_SHORT);
                    refreshFailPanel();
                } catch (Throwable t) { logD("WebConsole", "clearFailedTasks failed: " + t.getMessage()); }
            });
        }

        // ===== v6.9.9: 全局调试记录开关 + 彻底清空调试数据 =====
        /** 读取当前调试记录开关（默认开）。UI 与后端共用此值。 */
        @JavascriptInterface
        public boolean getDebugRecord() {
            try {
                return getSharedPreferences(PREFS_AI, MODE_PRIVATE).getBoolean(KEY_DEBUG_RECORD, true);
            } catch (Throwable t) { return true; }
        }

        /** 切换调试记录开关：写 SharedPreferences（UI 真相源）+ 同步 home/debug_enabled.json 给 proot 后端。 */
        @JavascriptInterface
        public void setDebugRecord(final boolean enabled) {
            try {
                getSharedPreferences(PREFS_AI, MODE_PRIVATE).edit().putBoolean(KEY_DEBUG_RECORD, enabled).apply();
                writeDebugRecordFile(enabled);
                ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, enabled ? "调试记录已开启" : "调试记录已关闭（不再写入往返/备份）", Toast.LENGTH_SHORT);
            } catch (Throwable t) { logD("WebConsole", "setDebugRecord failed: " + t.getMessage()); }
        }

        // ===== v6.34: 诊断完整反馈开关（默认关）——导出时 user 原文不截断 =====
        @JavascriptInterface
        public boolean getDiagFull() {
            try {
                return getSharedPreferences(PREFS_AI, MODE_PRIVATE).getBoolean(KEY_DIAG_FULL, false);
            } catch (Throwable t) { return false; }
        }

        @JavascriptInterface
        public void setDiagFull(final boolean enabled) {
            try {
                getSharedPreferences(PREFS_AI, MODE_PRIVATE).edit().putBoolean(KEY_DIAG_FULL, enabled).apply();
                ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this,
                        enabled ? "诊断完整反馈已开启：导出包将含未截断的对话原文" : "诊断完整反馈已关闭：导出包恢复摘要模式",
                        Toast.LENGTH_SHORT);
            } catch (Throwable t) { logD("WebConsole", "setDiagFull failed: " + t.getMessage()); }
        }

        // ===== v6.41: 搜索经验库查看/清空（Python 后端写 home/search_exp.json，共享目录）=====
        private File searchExpFile() {
            return new File(getFilesDir(), "home/search_exp.json");
        }

        /** 读取搜索经验库原始 JSON 字符串（供前端渲染各应用教训/成功次数）。无则 {}。 */
        @JavascriptInterface
        public String getSearchExp() {
            try {
                File f = searchExpFile();
                if (!f.exists()) return "{}";
                java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r");
                byte[] buf = new byte[(int) raf.length()];
                raf.readFully(buf);
                raf.close();
                return new String(buf, "UTF-8");
            } catch (Throwable t) {
                logD("WebConsole", "getSearchExp failed: " + t.getMessage());
                return "{}";
            }
        }

        /** 清空搜索经验库——删除文件，下次搜索从零重新积累经验。 */
        @JavascriptInterface
        public boolean clearSearchExp() {
            try {
                File f = searchExpFile();
                boolean ok = !f.exists() || f.delete();
                ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this,
                        ok ? "任务经验已清空，下次任务重新开始积累" : "清空失败",
                        Toast.LENGTH_SHORT);
                return ok;
            } catch (Throwable t) {
                logD("WebConsole", "clearSearchExp failed: " + t.getMessage());
                return false;
            }
        }

        /** v6.10: 清空调试数据——删所有会话备份 + 各会话 .cxweb 下的 turn 记录。
         *  【失败记录不再动】——由独立「清空失败记录」按钮控制，失败任务日志正常保留，
         *  不随调试数据一起被清掉。会话本体/meta/topic/compact 保留，不影响对话与归档回放。 */
        @JavascriptInterface
        public void clearDebugData() {
            ui.post(() -> {
                int n = 0;
                // v6.10: 不再清 FailedTaskStore——失败记录属正常日志，需保留。
                // 删所有备份 stamp 目录（home/backups/<sid>/<stamp>）
                try {
                    File bk = new File(getFilesDir(), "home/backups");
                    File[] sids = bk.listFiles(File::isDirectory);
                    if (sids != null) for (File sd : sids) {
                        File[] stamps = sd.listFiles(File::isDirectory);
                        if (stamps != null) for (File st : stamps) { deleteRecursively(st); n++; }
                    }
                } catch (Throwable ignored) {}
                // 删各会话 .cxweb 下的 turn json（排除 meta/topic/compact/inbox 等非诊断文件）
                try {
                    File ss = new File(getFilesDir(), "home/sessions");
                    File[] dirs = ss.listFiles(File::isDirectory);
                    if (dirs != null) for (File sd : dirs) {
                        File cx = new File(sd, ".cxweb");
                        File[] js = cx.listFiles((d, name) -> name != null && name.endsWith(".json")
                                && !name.equals("meta.json") && !name.contains("topic")
                                && !name.contains("compact"));
                        if (js != null) for (File f : js) { if (f.delete()) n++; }
                    }
                } catch (Throwable ignored) {}
                // v8.49 P1-1: 此前只清 backups 与 turn json，反馈包导出器读取的
                // codexweb.log / flow_diag.log / lumetro_crash.log / lumetro_debug.log /
                // ocr_diag.log / exports/debug-*.txt 全部残留，导致「调试日志清不干净」。
                // 一并清空（失败记录仍由独立按钮控制，不随调试数据删除）。
                try {
                    File home = new File(getFilesDir(), "home");
                    for (String fn : new String[]{"codexweb.log", "flow_diag.log"}) {
                        File f = new File(home, fn);
                        if (f.isFile() && f.delete()) n++;
                    }
                } catch (Throwable ignored) {}
                try {
                    File innerLogs = new File(getFilesDir(), "logs");
                    File[] lfs = innerLogs.listFiles();
                    if (lfs != null) for (File f : lfs) {
                        if (f.isFile() && f.delete()) n++;
                    }
                } catch (Throwable ignored) {}
                try {
                    ru.queuejw.lumetro.components.freeform.util.ExternalLogger.clearAll(WebConsoleActivity.this);
                    n++;
                } catch (Throwable ignored) {}
                try {
                    File exports = new File(getFilesDir(), "exports");
                    File[] dfs = exports.listFiles((d, name) -> name != null
                            && name.startsWith("debug-") && name.endsWith(".txt"));
                    if (dfs != null) for (File f : dfs) { if (f.delete()) n++; }
                } catch (Throwable ignored) {}
                try { ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "已清空调试数据（" + n + " 项）", Toast.LENGTH_SHORT); }
                catch (Throwable ignored) {}
                refreshFailPanel();
            });
        }

        private void refreshFailPanel() {
            if (slotWebs[2] != null) slotWebs[2].evaluateJavascript(
                    "window.__cxFailDirty && window.__cxFailDirty()", null);
        }

        /** 同步开关到 home/debug_enabled.json（proot 后端 Python 读取，共享目录映射）。 */
        private void writeDebugRecordFile(boolean enabled) {
            try {
                java.io.File home = new java.io.File(getFilesDir(), "home");
                if (!home.isDirectory()) home.mkdirs();
                String json = "{\"enabled\":" + enabled + "}";
                java.io.FileWriter fw = new java.io.FileWriter(new java.io.File(home, "debug_enabled.json"));
                try { fw.write(json); fw.flush(); } finally { fw.close(); }
            } catch (Throwable t) { logD("WebConsole", "writeDebugRecordFile failed: " + t.getMessage()); }
        }

        /** 递归删除文件/目录（用于清空备份 stamp）。 */
        private void deleteRecursively(java.io.File f) {
            try {
                java.io.File[] ch = f.listFiles();
                if (ch != null) for (java.io.File c : ch) deleteRecursively(c);
            } catch (Throwable ignored) {}
            try { f.delete(); } catch (Throwable ignored) {}
        }

        // ===== v4.2: WebView api() 拉到的面板数据回传原生（JavaBridge 线程 → 主线程）=====
        @JavascriptInterface
        public void panelFavorites(String json) {
            ui.post(() -> { if (taskPanel != null) taskPanel.feedFavorites(json); });
        }
        @JavascriptInterface
        public void panelHistory(String json) {
            ui.post(() -> { if (taskPanel != null) taskPanel.feedHistory(json); });
        }
        @JavascriptInterface
        public void panelShortcuts(String json) {
            ui.post(() -> { if (taskPanel != null) taskPanel.feedShortcuts(json); });
        }

        @JavascriptInterface
        public String batteryState() {
            if (android.os.Build.VERSION.SDK_INT < 23) return "unsupported";
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            return pm.isIgnoringBatteryOptimizations(getPackageName()) ? "ignored" : "optimized";
        }

        /**
         * v5.8: 本地应用名→包名参考。同步返回，运行在 JavaBridge 后台线程；
         * AppNameResolver 只读 PackageManager/SharedPreferences，不碰 View，线程安全。
         * 零 token、不联网、不改后端。前端在手机控制 send 前调用，把真实包名附到指令尾。
         */
        @JavascriptInterface
        public String resolveAppHint(String query) {
            try {
                return ru.queuejw.lumetro.web.AppNameResolver.resolve(
                        WebConsoleActivity.this, query == null ? "" : query);
            } catch (Throwable t) {
                logD("WebConsole", "resolveAppHint failed: " + t.getMessage());
                return "";
            }
        }

        @JavascriptInterface
        public void requestBattery() {
            ui.post(() -> {
                if (android.os.Build.VERSION.SDK_INT < 23) return;
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
                if (pm.isIgnoringBatteryOptimizations(getPackageName())) {
                    ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "已忽略电池优化", Toast.LENGTH_SHORT);
                    return;
                }
                try {
                    Intent i = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    i.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                } catch (Exception e) {
                    ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "无法打开设置，请手动关闭本应用的电池优化", Toast.LENGTH_LONG);
                }
            });
        }

        /** Message action row: short text to the system share sheet. Returns
         *  a real result to the page via window.__cxShareResult so the UI never
         *  claims success before the chooser actually opened. */
        @JavascriptInterface
        public void shareText(final String text) {
            ui.post(() -> {
                try { if (aiFloatShown) collapseAiFloat(); } catch (Throwable ignored) {}
                try {
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("text/plain");
                    send.putExtra(Intent.EXTRA_TEXT, text == null ? "" : text);
                    startActivity(Intent.createChooser(send, "分享到"));
                    shareDone(true, "已调起系统分享");
                } catch (Exception e) {
                    shareDone(false, "无法调起系统分享：" + safeMsg(e));
                }
            });
        }

        /** v91: large payloads (diagnostic export) go through a content:// URI
         *  backed by a file under filesDir/exports. A 150+ KB EXTRA_TEXT rides
         *  the Binder transaction and silently fails in many share targets. */
        @JavascriptInterface
        public void shareBundle(final String text) {
            ui.post(() -> {
                try { if (aiFloatShown) collapseAiFloat(); } catch (Throwable ignored) {}
                OutputStream out = null;
                try {
                    File dir = new File(getFilesDir(), "exports");
                    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("mkdir exports failed");
                    // keep only the newest 3 exports so the dir cannot grow unbounded
                    File[] old = dir.listFiles((d, n) -> n != null && n.startsWith("diag-") && n.endsWith(".json"));
                    if (old != null) {
                        java.util.Arrays.sort(old, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                        for (int i = 3; i < old.length; i++) old[i].delete();
                    }
                    String name = "diag-" + System.currentTimeMillis() + ".json";
                    File f = new File(dir, name);
                    out = new FileOutputStream(f);
                    out.write((text == null ? "" : text).getBytes("UTF-8"));
                    out.close();
                    out = null;

                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("application/json");
                    send.putExtra(Intent.EXTRA_STREAM, ExportFileProvider.uriFor(name));
                    send.putExtra(Intent.EXTRA_SUBJECT, "CodexWeb 实机诊断数据");
                    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(send, "分享诊断数据"));
                    shareDone(true, "已调起系统分享（文件 " + (f.length() / 1024) + " KB）");
                    appendLog("share bundle " + name + " " + f.length() + "B");
                } catch (Exception e) {
                    shareDone(false, "无法调起系统分享：" + safeMsg(e));
                    appendLog("share bundle failed: " + safeMsg(e));
                } finally {
                    if (out != null) try { out.close(); } catch (IOException ignored) {}
                }
            });
        }

        /** v6.9.4: 导出本次会话的用户↔AI 完整往返（含 system 前缀、每轮 token），
         *  本地处理（设备动作/本地判定）显式标注。数据源为后端落盘的 .cxweb/*.json，
         *  Java 与 proot 共享 getFilesDir()/home 映射，可直接读取。纯本地零 token。 */
        private void appendConversationTrace(StringBuilder sb) {
            sb.append("\n===== 本次会话 用户↔AI 完整往返（含前缀/token/本地标注）=====\n");
            boolean diagFullMode = getSharedPreferences(PREFS_AI, MODE_PRIVATE)
                    .getBoolean(KEY_DIAG_FULL, false);
            sb.append("观察模式：").append(diagFullMode ? "【诊断完整·user 原文未截断，可直接复制重放】"
                    : "摘要（观察截到220字；要完整原文请在历史面板开启『诊断完整反馈』后重新导出）").append("\n");
            sb.append("标注约定：[本地]=设备动作/本地判定/降噪/漂移等不耗 token 的原生处理；")
              .append("未标注段=发给 DeepSeek 的模型往返。\n");
            try {
                // v6.9.6 修复：用户要的是【手机控制槽】日志。之前 v6.9.5 用 slotSids[activeSlot]
                // 命中了对话槽(11:59的"今天天气")——取错槽。改为用记录内容特征精确锁定 device 槽：
                // 设备任务 rec 有 mode=="device" 或 va_trace 非空（对话任务两者都没有）。
                // 收集所有候选目录（device槽 sid / 全部 sessions / 全部 backups），
                // 优先选【含 device 特征且 turn 最新】的目录；确无 device 记录才回退最新 turn 目录。
                java.io.FilenameFilter turnFilter = (d, n) -> n != null && n.endsWith(".json")
                        && !n.equals("meta.json") && !n.contains("topic") && !n.contains("compact");
                File sessionsRoot = new File(getFilesDir(), "home/sessions");
                java.util.List<File> candidates = new java.util.ArrayList<>();
                // ① device 槽真实 sid（绑定时 cxSlotSid(2) 回传）
                for (String s : slotSids) {
                    if (s != null && !s.isEmpty()) candidates.add(new File(sessionsRoot, s + "/.cxweb"));
                }
                // ② 全部 session 的 .cxweb
                File[] sds = sessionsRoot.listFiles(File::isDirectory);
                if (sds != null) for (File sd : sds) candidates.add(new File(sd, ".cxweb"));
                // ③ 全部 backup 的 .cxweb（槽2离开触发 clear_session 前会备份再删）
                File bkRoot = new File(getFilesDir(), "home/backups");
                File[] sidDirs = bkRoot.listFiles(File::isDirectory);
                if (sidDirs != null) for (File sd : sidDirs) {
                    File[] stamps = sd.listFiles(File::isDirectory);
                    if (stamps == null) continue;
                    for (File st : stamps) candidates.add(new File(st, ".cxweb"));
                }
                // v6.9.7: 跨所有候选目录聚合 device turn 文件（多次任务可能落在不同 session
                // 或 backup），按 job 文件名去重，取最新的一份，按时间全量导出。
                java.util.LinkedHashMap<String, File> bestByJob = new java.util.LinkedHashMap<>();
                for (File d : candidates) {
                    File[] tf = d.listFiles(turnFilter);
                    if (tf == null) continue;
                    for (File f : tf) {
                        File prev = bestByJob.get(f.getName());
                        if (prev == null || f.lastModified() > prev.lastModified())
                            bestByJob.put(f.getName(), f);
                    }
                }
                // 只保留 device 特征记录（mode=device 或 va_trace 非空）；确无则用全部。
                java.util.List<File> deviceFiles = new java.util.ArrayList<>();
                for (File f : bestByJob.values()) {
                    try {
                        org.json.JSONObject r = new org.json.JSONObject(readTextSafe(f));
                        if ("device".equals(r.optString("mode"))) { deviceFiles.add(f); continue; }
                        org.json.JSONArray va = r.optJSONArray("va_trace");
                        if (va != null && va.length() > 0) deviceFiles.add(f);
                    } catch (Throwable ignored) {}
                }
                boolean deviceFound = !deviceFiles.isEmpty();
                java.util.List<File> files = deviceFound ? deviceFiles
                        : new java.util.ArrayList<>(bestByJob.values());
                if (files.isEmpty()) { sb.append("（未找到含往返记录的会话目录）\n"); return; }
                java.util.Collections.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
                sb.append("数据来源：").append(deviceFound ? "device槽（跨会话聚合 " + files.size() + " 个任务）"
                        : "非device-回退（" + files.size() + " 条）").append("\n");
                boolean prefixPrinted = false;
                for (File jf : files) {
                    try {
                        org.json.JSONObject rec = new org.json.JSONObject(
                                readTextSafe(jf));
                        // 跳过非 turn 记录（如 topic_cards/snapshot 等无对话内容的文件）。
                        boolean hasTurn = rec.has("user_input") || rec.has("prompt_sent")
                                || rec.has("va_trace") || rec.has("assistant_msg");
                        if (!hasTurn) continue;
                        long ts = rec.optLong("ts", jf.lastModified() / 1000L);
                        String tstr = new java.text.SimpleDateFormat("MM-dd HH:mm:ss",
                                java.util.Locale.getDefault()).format(new java.util.Date(ts * 1000L));
                        String mode = rec.optString("mode", "");
                        sb.append("\n------ 轮次 ").append(tstr)
                          .append(mode.isEmpty() ? "" : " [" + mode + "]").append(" ------\n");
                        // 用户原文
                        String userInput = rec.optString("user_input", "");
                        if (userInput.isEmpty()) userInput = rec.optString("effective_prompt", "");
                        sb.append("【用户原始输入】\n").append(userInput.isEmpty() ? "（无）" : userInput).append("\n");
                        // system 前缀：首轮完整打印一次，后续标注命中缓存
                        String sys = rec.optString("system_prompt", "");
                        if (!sys.isEmpty()) {
                            if (!prefixPrinted) {
                                sb.append("【system 前缀（后续轮次命中缓存、字节不变）】\n")
                                  .append(sys).append("\n");
                                prefixPrinted = true;
                            } else {
                                sb.append("【system 前缀】同上（缓存命中，未重发计费）\n");
                            }
                        }
                        // token 汇总——后端 parse_usage 输出 key 为 input/cached/output/hit_rate
                        // v6.11: 提前定义，供下方"主编排阶段 token"补全行计算差额（汇总−逐轮）。
                        org.json.JSONObject usage = rec.optJSONObject("usage");
                        // ===== v6.30: 按发生顺序交织的【执行时间线】=====
                        // 用户反馈：旧版把"模型往返"和"[本地]步骤"分成两段，割裂、看不出真实流程。
                        // 现改为按 events(step) 的发生顺序输出，每遇到该轮的模型决策锚点
                        // (agent_decide/agent_finish，data.turn 由 v6.30 后端写入)时，把该轮
                        // va_trace 的模型往返就地插入——形成"看屏→思考→模型决策→动作→看屏"链条。
                        org.json.JSONArray va = rec.optJSONArray("va_trace");
                        org.json.JSONArray evs = rec.optJSONArray("events");
                        java.util.HashMap<Integer, org.json.JSONObject> vaByTurn = new java.util.HashMap<>();
                        long vaIn = 0, vaCached = 0, vaOut = 0;
                        // v8.34: 本地消化(wait/sense)轮仍付 token，之前被导出器跳过导致
                        // 逐条明细与【本轮 token 汇总】对不上（「重新搜音乐」差 18,675）。
                        long lpIn = 0, lpCached = 0, lpOut = 0;
                        int lpCount = 0;
                        // v8.40 P2-7: 预扫 events 的 decide 锚点，把无锚点的中断轮次
                        // 按 turn 放进 TreeMap，在时间线遍历中就地补插，避免全部堆在末尾
                        // （反馈包 19:37「决策轮 7 出现在 T12 之后」实证）。
                        java.util.HashSet<Integer> decideTurns = new java.util.HashSet<>();
                        if (evs != null) for (int i = 0; i < evs.length(); i++) {
                            org.json.JSONObject e = evs.optJSONObject(i);
                            if (e == null || !"step".equals(e.optString("event"))) continue;
                            org.json.JSONObject ed = e.optJSONObject("data");
                            if (ed == null) continue;
                            String ea = ed.optString("action", "");
                            if (ea.equals("agent_decide") || ea.equals("agent_finish"))
                                decideTurns.add(ed.optInt("turn", -1));
                        }
                        java.util.TreeMap<Integer, org.json.JSONObject> pendingInterrupted =
                                new java.util.TreeMap<>();
                        if (va != null) for (int i = 0; i < va.length(); i++) {
                            org.json.JSONObject v = va.optJSONObject(i);
                            if (v == null) continue;
                            int vt = v.optInt("turn", i + 1);
                            vaByTurn.put(vt, v);
                            if (!v.optBoolean("local_passive", false) && !decideTurns.contains(vt))
                                pendingInterrupted.put(vt, v);
                            org.json.JSONObject tk = v.optJSONObject("tokens");
                            if (tk != null) { vaIn += tk.optInt("input", 0); vaCached += tk.optInt("cached", 0); vaOut += tk.optInt("output", 0); }
                        }
                        boolean hasVa = !vaByTurn.isEmpty();
                        if (hasVa) {
                            sb.append("【执行时间线（按发生顺序：本地步骤与模型往返交织;[本地]=零token原生处理）】\n");
                        }
                        // 每轮模型往返打印一次（由 decide/finish 步骤触发），避免重复打印。
                        java.util.HashSet<Integer> printedVa = new java.util.HashSet<>();
                        if (evs != null && evs.length() > 0) {
                            for (int i = 0; i < evs.length(); i++) {
                                org.json.JSONObject e = evs.optJSONObject(i);
                                if (e == null || !"step".equals(e.optString("event"))) continue;
                                org.json.JSONObject d = e.optJSONObject("data");
                                if (d == null) continue;
                                String action = d.optString("action", "");
                                int turn = d.optInt("turn", -1);
                                boolean stepOk = d.optBoolean("ok", false);
                                // v8.40 P2-7: 编号早于当前步骤的中断轮次就地补插，
                                // 保证「决策轮 N(本轮被中断)」出现在它实际发生的位置附近。
                                if (turn > 0 && !pendingInterrupted.isEmpty()) {
                                    java.util.Iterator<java.util.Map.Entry<Integer, org.json.JSONObject>> it =
                                            pendingInterrupted.entrySet().iterator();
                                    while (it.hasNext()) {
                                        java.util.Map.Entry<Integer, org.json.JSONObject> en = it.next();
                                        if (en.getKey() >= turn) break;
                                        sb.append("  ┌── 决策轮 ").append(en.getKey())
                                          .append(" · 模型往返(本轮被中断) ──\n");
                                        sb.append("  │ 决策: ").append(en.getValue().optString("assistant", ""))
                                          .append("\n");
                                        sb.append("  └──────────────\n");
                                        it.remove();
                                    }
                                }
                                // 决策锚点：在本步骤之前插入该轮模型往返。
                                if ((action.equals("agent_decide") || action.equals("agent_finish"))
                                        && printedVa.add(turn)) {
                                    pendingInterrupted.remove(turn);
                                    org.json.JSONObject v = vaByTurn.get(turn);
                                    if (v != null) {
                                        boolean passive = v.optBoolean("local_passive", false);
                                        sb.append("  ┌── 决策轮 ").append(turn)
                                          .append(passive ? " · 模型往返(本地消化·保缓存) ──\n"
                                                          : " · 模型往返 ──\n");
                                        String u = v.optString("user", "");
                                        if (!u.isEmpty()) {
                                            // v6.34: 诊断完整反馈开关开启时，user 原文不截断，
                                            // 便于离线逐字复制、重放该轮请求测服务端真实耗时。
                                            boolean diagFull = getSharedPreferences(PREFS_AI, MODE_PRIVATE)
                                                    .getBoolean(KEY_DIAG_FULL, false);
                                            if (diagFull) {
                                                sb.append("  │ 观察【完整原文·未截断】:\n");
                                                sb.append(u).append("\n");
                                            } else {
                                                String ub = u.length() > 220 ? u.substring(0, 220) + "…" : u;
                                                sb.append("  │ 观察: ").append(ub.replace('\n', ' ')).append("\n");
                                            }
                                        }
                                        sb.append("  │ 决策: ").append(v.optString("assistant", "")).append("\n");
                                        String rawAsst = v.optString("assistant_raw", "");
                                        if (!rawAsst.isEmpty())
                                            sb.append("  │ 原始(被裁尾部): ").append(rawAsst.replace('\n', ' ')).append("\n");
                                        org.json.JSONObject tk = v.optJSONObject("tokens");
                                        if (tk != null) {
                                            int _ti = tk.optInt("input", 0);
                                            int _tc = tk.optInt("cached", 0);
                                            int _to = tk.optInt("output", 0);
                                            sb.append("  │ token: input=").append(_ti)
                                              .append(" cached=").append(_tc)
                                              .append(" output=").append(_to)
                                              .append(" 全价=").append(Math.max(0, _ti - _tc)).append("\n");
                                            if (passive) {
                                                lpIn += _ti; lpCached += _tc; lpOut += _to; lpCount++;
                                            }
                                        }
                                        sb.append("  └──────────────\n");
                                    }
                                }
                                // 本地步骤行（按发生顺序）
                                sb.append("  [本地 T").append(turn).append("] ").append(d.optString("label", ""))
                                  .append(stepOk ? " ✓" : " ✗");
                                String arg = d.optString("arg", "");
                                if (!arg.isEmpty()) sb.append(" arg=").append(arg);
                                String serr = d.optString("error", "");
                                String sout = d.optString("out", "");
                                if (!stepOk) {
                                    String why = !serr.isEmpty() ? serr : sout;
                                    if (!why.isEmpty()) {
                                        if (why.length() > 160) why = why.substring(0, 160);
                                        sb.append(" 原因=").append(why.replace('\n', ' '));
                                    }
                                } else if (!sout.isEmpty()) {
                                    String brief = sout.length() > 80 ? sout.substring(0, 80) : sout;
                                    sb.append(" out=").append(brief.replace('\n', ' '));
                                }
                                sb.append("\n");
                            }
                        }
                        // 决策偶发"未走完"(如服务端挂起被用户停止)：events 里没有 decide 锚点，
                        // 这部分 va 轮次已在时间线中按 turn 就地补插，此处仅补打尾部残余。
                        for (java.util.Map.Entry<Integer, org.json.JSONObject> en : pendingInterrupted.entrySet()) {
                            int turn = en.getKey();
                            if (!printedVa.add(turn)) continue;
                            sb.append("  ┌── 决策轮 ").append(turn).append(" · 模型往返(本轮被中断) ──\n");
                            sb.append("  │ 决策: ").append(en.getValue().optString("assistant", "")).append("\n");
                            sb.append("  └──────────────\n");
                        }
                        String wire = rec.optString("prompt_sent_wire", "");
                        if (wire.isEmpty()) wire = rec.optString("prompt_sent", "");
                        org.json.JSONObject am = rec.optJSONObject("assistant_msg");
                        if (!hasVa) {
                            // 纯对话/编排：prompt_sent_wire + assistant
                            if (!wire.isEmpty()) sb.append("【实际发送 user 段】\n").append(wire).append("\n");
                            if (am != null && !am.optString("content", "").isEmpty())
                                sb.append("【AI 回复】\n").append(am.optString("content")).append("\n");
                        }
                        // v8.41 P2-8: 空轮（无模型往返/无输入输出）不得复制上一轮 token 汇总，
                        // 反馈包 20:04/20:06 两条空轮复用了上一轮 40290/34176/322 易误读。
                        boolean noModelThisRound = !hasVa && decideTurns.isEmpty()
                                && wire.isEmpty()
                                && (am == null || am.optString("content", "").isEmpty());
                        if (noModelThisRound) {
                            sb.append("【本轮未发起模型请求】不沿用上一轮 token 汇总\n");
                        } else if (usage != null) {
                            sb.append("【本轮 token 汇总】input=")
                                .append(usage.optInt("input", 0))
                                .append(" cached=").append(usage.optInt("cached", 0))
                                .append(" output=").append(usage.optInt("output", 0))
                                .append(" 命中率=").append(usage.optDouble("hit_rate", 0.0)).append("%\n");
                        }
                        // v6.11 token 补全：汇总含主编排 planner 调用，逐轮(va)不含；差额单列使账目对平。
                        if (!noModelThisRound && hasVa && usage != null) {
                            // v7.59: 任务被新输入打断时 usage 汇总与 vaIn 可能跨任务错位，
                            // 差额会出现负数（实测 input=-541），此处钳到 0 避免误导。
                            long planIn = Math.max(0, usage.optLong("input", 0) - vaIn);
                            long planCached = Math.max(0, usage.optLong("cached", 0) - vaCached);
                            long planOut = Math.max(0, usage.optLong("output", 0) - vaOut);
                            if (planIn != 0 || planCached != 0 || planOut != 0)
                                sb.append("  [主编排/规划阶段 token] input=").append(planIn)
                                  .append(" cached=").append(planCached)
                                  .append(" output=").append(planOut).append("\n");
                            // v8.34: 本地消化轮已单列展示，附汇总行让逐条明细与 usage 账目对平。
                            if (lpCount > 0)
                                sb.append("  [本地消化·保缓存轮 token] 轮数=").append(lpCount)
                                  .append(" input=").append(lpIn)
                                  .append(" cached=").append(lpCached)
                                  .append(" output=").append(lpOut).append("\n");
                        }
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable t) { sb.append("（读取往返记录出错：").append(t.getMessage()).append("）\n"); }
        }

        private String readTextSafe(File f) throws IOException {
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader(f));
            StringBuilder b = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) b.append(line);
            br.close();
            return b.toString();
        }

        /** v6.0: 导出调试反馈包——失败任务记录 + 本次会话完整往返，
         *  写成 txt 文件经 ExportFileProvider 走系统分享，供用户反馈粘贴。纯本地零 token。 */
        @JavascriptInterface
        public void exportDebugLog() {
            ui.post(() -> {
                // v7.59: 导出调试反馈会调起系统分享面板；AI 浮层 z-order 高于分享面板，
                // 不先收起会直接遮挡导出界面。仅收浮层本身，不动 Activity task。
                // v7.63: 收浮层放在 try 之外曾可能直接崩进程，包进保护。
                try { if (aiFloatShown) collapseAiFloat(); } catch (Throwable ignored) {}
                OutputStream out = null;
                try {
                    StringBuilder sb = new StringBuilder();
                    sb.append("===== Lumetro 调试反馈包 =====\n");
                    try {
                        android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
                        sb.append("版本：").append(pi.versionName).append(" (")
                          .append(android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P
                                  ? pi.getLongVersionCode() : pi.versionCode).append(")\n");
                    } catch (Exception ignored) {}
                    sb.append("设备：").append(android.os.Build.MANUFACTURER).append(" ")
                      .append(android.os.Build.MODEL).append(" / Android ")
                      .append(android.os.Build.VERSION.RELEASE).append("\n");
                    sb.append("时间：").append(new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                            java.util.Locale.getDefault()).format(new java.util.Date())).append("\n\n");

                    sb.append("===== 失败/未完成任务记录（最近） =====\n");
                    try {
                        java.util.List<ru.queuejw.lumetro.web.FailedTaskStore.FailedTask> fails =
                                ru.queuejw.lumetro.web.FailedTaskStore.getInstance(WebConsoleActivity.this).list();
                        if (fails.isEmpty()) sb.append("（无失败记录）\n");
                        for (ru.queuejw.lumetro.web.FailedTaskStore.FailedTask f : fails) {
                            sb.append("\n[").append(new java.text.SimpleDateFormat("MM-dd HH:mm",
                                    java.util.Locale.getDefault()).format(new java.util.Date(f.getTs())))
                              .append("] ").append(f.getTitle()).append("\n")
                              .append("原因：").append(f.getReason()).append("\n");
                            try {
                                org.json.JSONArray turns = new org.json.JSONArray(f.getTurnsJson());
                                for (int i = 0; i < turns.length(); i++) {
                                    org.json.JSONObject t = turns.optJSONObject(i);
                                    if (t == null) continue;
                                    sb.append("  <").append(t.optString("role", "?")).append("> ")
                                      .append(t.optString("text", "")).append("\n");
                                }
                            } catch (Throwable ignored) {}
                        }
                    } catch (Throwable t) { sb.append("（读取失败记录出错：").append(t.getMessage()).append("）\n"); }

                    // v6.41/v6.51: 任务经验摘要（本地经验库 home/search_exp.json）。
                    // v6.51: 从搜索专属推广到所有任务（search/chat/other），按 tt 字段区分。
                    // 让反馈包能看到"越用越聪明"：各应用成功/失败次数 + 沉淀的教训。
                    sb.append("\n===== 任务经验摘要（本地沉淀·零 token）=====\n");
                    try {
                        File ef = new File(getFilesDir(), "home/search_exp.json");
                        if (!ef.exists()) {
                            sb.append("（暂无任务经验）\n");
                        } else {
                            java.io.RandomAccessFile raf = new java.io.RandomAccessFile(ef, "r");
                            byte[] ebuf = new byte[(int) raf.length()];
                            raf.readFully(ebuf); raf.close();
                            org.json.JSONObject expRoot = new org.json.JSONObject(new String(ebuf, "UTF-8"));
                            org.json.JSONObject apps = expRoot.optJSONObject("apps");
                            if (apps == null || apps.length() == 0) sb.append("（暂无任务经验）\n");
                            else {
                                java.util.Iterator<String> keys = apps.keys();
                                while (keys.hasNext()) {
                                    String key = keys.next();
                                    org.json.JSONObject e = apps.optJSONObject(key);
                                    if (e == null) continue;
                                    String alias = e.optString("alias", key);
                                    int succ = e.optInt("success", 0), fail = e.optInt("fail", 0);
                                    sb.append("\n[").append(alias).append("] 成功 ").append(succ)
                                      .append(" / 失败 ").append(fail).append("\n");
                                    org.json.JSONObject lessons = e.optJSONObject("lessons");
                                    if (lessons != null) {
                                        java.util.Iterator<String> lk = lessons.keys();
                                        while (lk.hasNext()) {
                                            String l = lk.next();
                                            String cn = l.equals("ad_blocked") ? "冷启动广告弹层遮挡卡死"
                                                    : l.equals("model_text_ok") ? "靠模型输入补做成功"
                                                    : l.equals("hint_xy_ok") ? "靠定位坐标成功"
                                                    : l.equals("restart_ok") ? "重启后识屏成功"
                                                    : l.equals("no_inputbox") ? "重启后未识别输入框"
                                                    : l.equals("already_ok") ? "打开即已落地"
                                                    : l.equals("chat_in_thread_ok") ? "已在会话页直接发送成功"
                                                    : l.equals("chat_enter_ok") ? "从列表点进会话后发送成功"
                                                    : l.equals("chat_helper_ok") ? "对话助手本地发送成功"
                                                    : l.equals("chat_no_thread") ? "未定位到目标会话卡住"
                                                    : l.equals("chat_swipe_stall") ? "发送后滑动找回显空转"
                                                    : l.equals("other_fail") ? "未确认完成" : l;
                                            sb.append("  · ").append(cn).append(" ×").append(lessons.optInt(l)).append("\n");
                                        }
                                    }
                                    org.json.JSONArray ats = e.optJSONArray("attempts");
                                    if (ats != null) for (int i = 0; i < ats.length(); i++) {
                                        org.json.JSONObject a = ats.optJSONObject(i);
                                        if (a == null) continue;
                                        String tt = a.optString("tt", "search");
                                        sb.append("  - [").append(tt).append("] kw=").append(a.optString("kw", ""))
                                          .append(" outcome=").append(a.optString("outcome", ""))
                                          .append(" scenario=").append(a.optString("scenario", "")).append("\n");
                                    }
                                }
                            }
                        }
                    } catch (Throwable t) { sb.append("（读取任务经验出错：").append(t.getMessage()).append("）\n"); }

                    // v6.9.4: 不再导出 ExternalLogger 运行日志（已关闭写入）。
                    // 改为导出后端落盘的本次会话完整往返（含前缀/token/本地标注）。
                    appendConversationTrace(sb);

                    // v6.32: 追加输入框 a11y 诊断（PhoneControl 每次 text 动作采集到
                    // filesDir/diag/inputbox_diag.log）。纯本地、零 token、不碰任何发给模型的字节；
                    // 用于定位闲鱼输入框节点形态/键盘窗口焦点/遗留文字三悬案。
                    try {
                        java.io.File diag = new java.io.File(getFilesDir(), "diag/inputbox_diag.log");
                        if (diag.isFile()) {
                            // 逐行读并保留换行（readTextSafe 会吞掉换行，诊断行会糊成一团）。
                            StringBuilder db = new StringBuilder();
                            java.io.BufferedReader dbr = new java.io.BufferedReader(new java.io.FileReader(diag));
                            String dl;
                            while ((dl = dbr.readLine()) != null) db.append(dl).append("\n");
                            dbr.close();
                            if (db.length() > 0) {
                                sb.append("\n===== 输入框 a11y 诊断（本地采集·零 token·最近 7 次输入）=====\n");
                                sb.append(db);
                            }
                        } else {
                            sb.append("\n===== 输入框 a11y 诊断 =====\n（本次会话未执行过 text 动作，无采集）\n");
                        }
                    } catch (Throwable ignored) {}

                    // v6.53: 耗电基线测量（本地采集·零 token）。装上后先 resetPowerBaseline，
                    // 拔电静置一段时间再导出，即可量化 CPU 占用 / 电量下降速率 / 持锁跨度。
                    sb.append("\n===== 耗电基线测量（本地采集·零 token）=====\n");
                    try {
                        sb.append(ru.queuejw.lumetro.web.PowerBaseline.get().snapshot(WebConsoleActivity.this));
                    } catch (Throwable e) {
                        sb.append("（采集失败：").append(e.getMessage()).append("）\n");
                    }

                    // v7.63: 后端 home 目录 bind mount 到 proot /root/codex-web，
                    // codexweb.log 内的 conn_ledger / direct_chat diag 此前不在反馈包里；
                    // CrashLogger 写的 logs/lumetro_crash.log 同样未导出，导致崩溃与通道问题
                    // 无法凭反馈包定位。两段均纯本地读取、零 token、不改任何模型字节。
                    try {
                        java.io.File lg = new java.io.File(getFilesDir(), "home/codexweb.log");
                        java.util.ArrayDeque<String> tail = new java.util.ArrayDeque<>();
                        if (lg.isFile()) {
                            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader(lg));
                            String ln;
                            while ((ln = br.readLine()) != null) {
                                // v7.72: 补收 v7.71 新增的 model_exchange 与 policy_stop，
                                // 否则反馈包只有 conn_ledger/diag，新留痕与策略早停无法验收。
                                // v7.75: 补收槽位闸门与挂起留痕，坐实"零 token 不代猜 + 挂起已发"。
                                if (ln.contains("conn_ledger") || ln.contains("direct_chat diag")
                                        || ln.contains("model_exchange") || ln.contains("policy_stop")
                                        || ln.contains("pending_user") || ln.contains("slot_gate")
                                        || ln.contains("task_completeness") || ln.contains("session await next")
                                        || ln.contains("session end") || ln.contains("search_gate")
                                        || ln.contains("nav_route") || ln.contains("nav_disambig")
                                || ln.contains("amap_navi_direct") || ln.contains("amap_inputtips")
                                        || ln.contains("media_sense") || ln.contains("openapp_block")
                                        || ln.contains("local-normalize") || ln.contains("vision batch")
                                        || ln.contains("tap_node") || ln.contains("sendTask queued")
                                        || ln.contains("plan_parse_fail") || ln.contains("plan_parse_retry")
                                        || ln.contains("plan_parse_drop_unknown_module")
                                        || ln.contains("FlowHit ") || ln.contains("FlowStep ")
                                        || ln.contains("FlowFail ") || ln.contains("FlowDone ")
                                        || ln.contains("FlowPlan ") || ln.contains("FormParse ")
                                        || ln.contains("FormCompile ") || ln.contains("FormAppFix ")
                                        || ln.contains("StageBegin ") || ln.contains("StageArchive ")
                                        || ln.contains("StageContinue ") || ln.contains("StageEnd ")
                                        || ln.contains("DiceRoll ")
                                        || ln.contains("vision passive local")) {
                                    if (tail.size() >= 200) tail.removeFirst();
                                    tail.addLast(ln);
                                }
                            }
                            br.close();
                        }
                        sb.append("\n===== API 连接台账与决策诊断（codexweb.log 最近 ")
                          .append(tail.size()).append(" 行）=====\n");
                        for (String ln : tail) sb.append(ln).append("\n");
                    } catch (Throwable ignored) {}
                    try {
                        java.io.File cf = new java.io.File(getFilesDir(), "logs/lumetro_crash.log");
                        if (cf.isFile()) {
                            byte[] cb = new byte[(int) Math.min(cf.length(), 65536L)];
                            java.io.RandomAccessFile raf = new java.io.RandomAccessFile(cf, "r");
                            if (cf.length() > cb.length) raf.seek(cf.length() - cb.length);
                            raf.readFully(cb); raf.close();
                            sb.append("\n===== 应用崩溃日志（lumetro_crash.log 最近 64KB）=====\n")
                              .append(new String(cb, "UTF-8"));
                        }
                    } catch (Throwable ignored) {}

                    // v7.75/v7.76: 任务日志覆盖层挂起诊断（纯本地零 token）——
                    // 导出 webPending / 持久化挂起态 / 步骤计数与 AiLogLayer/AiLogOverlay/
                    // AiLogBridge/TaskNotice 关键状态行（v7.76 起强制落盘），
                    // 用于定位「挂起已发但常驻入口未出现」卡在 bridge / onState / addView / 通知哪一环。
                    try {
                        String snap = ru.queuejw.lumetro.ai.AiConsoleClient.INSTANCE.logSnapshot();
                        String[] parts = snap.split("\\u0001", -1);
                        String pend = parts.length > 4 ? parts[4] : "";
                        String saved = getSharedPreferences("ai_console", MODE_PRIVATE).getString("pending_q", "");
                        String savedMode = getSharedPreferences("ai_console", MODE_PRIVATE).getString("pending_mode", "slot");
                        sb.append("\n===== 任务日志覆盖层挂起诊断（本地采集·零 token）=====\n");
                        sb.append("webPending=").append(pend.isEmpty() ? "(空)" : pend).append("\n");
                        sb.append("pendingMode=").append(savedMode == null || savedMode.isEmpty() ? "slot" : savedMode).append("\n");
                        sb.append("pendingPersisted=").append(saved == null || saved.isEmpty() ? "(空)" : saved).append("\n");
                        sb.append("webStepCount=").append(ru.queuejw.lumetro.ai.AiConsoleClient.INSTANCE.webStepCount()).append("\n");
                        // v7.78: 修复诊断盲区——ExternalLogger.primaryExternalFile() 实际写
                        // <getExternalFilesDir(null)>/logs/lumetro_debug.log，此前导出器一直读
                        // 根目录同名文件（少了 logs/），导致 v7.75–v7.77 的 force=true 落盘行
                        // 从未进入反馈包，误判为「挂起未置位」。两路径都读，优先 logs/。
                        java.io.File dbg = new java.io.File(new java.io.File(getExternalFilesDir(null), "logs"), "lumetro_debug.log");
                        if (!dbg.isFile()) dbg = new java.io.File(getExternalFilesDir(null), "lumetro_debug.log");
                        sb.append("diagLog=").append(dbg.getAbsolutePath()).append("\n");
                        if (dbg.isFile()) {
                            // v7.83: 同帧重复行去重（去掉时间戳后内容相同只保留最新一条），
                            // 防止 AiLogOverlay 单帧高频重复把 PendingBar / nav_disambig 挤出反馈包。
                            java.util.LinkedHashMap<String, String> hits = new java.util.LinkedHashMap<>();
                            // v8.76: [A11yWake] 每几秒一条、内容各不相同，会把 [WebAI]/[KeyboardVoice]/
                            // [DriveMode]/[FATAL] 慢慢挤出 200 条主窗口；单独限额保留最近 6 条。
                            java.util.ArrayDeque<String> a11yTail = new java.util.ArrayDeque<>();
                            // v8.77: AiLogOverlay/Layer 高频重复刷屏（反馈包 189/200 条），
                            // 且 v8.76 去重正则只认 YYYY-MM-DD，实际日志是 MM-DD HH:mm:ss.SSS，
                            // 导致 diagDedup=0、[WebAI]/[KeyboardVoice] 全被挤出主窗口。
                            // 这两类单独限额保留最近 30 条，主 200 条专留关键链路日志。
                            java.util.ArrayDeque<String> overlayTail = new java.util.ArrayDeque<>();
                            final int[] dup = {0};
                            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader(dbg));
                            String ln;
                            while ((ln = br.readLine()) != null) {
                                if (ln.contains("[A11yWake]")) {
                                    a11yTail.addLast(ln);
                                    if (a11yTail.size() > 6) a11yTail.removeFirst();
                                    continue;
                                }
                                if (ln.contains("[AiLogOverlay]") || ln.contains("[AiLogLayer]")
                                        || ln.contains("[AiLogBridge]") || ln.contains("[TaskNotice]")) {
                                    overlayTail.addLast(ln);
                                    if (overlayTail.size() > 30) overlayTail.removeFirst();
                                    continue;
                                }
                                if (((ln.contains("AiLogLayer") || ln.contains("AiLogOverlay") || ln.contains("AiLogBridge")
                                        || ln.contains("TaskNotice") || ln.contains("PendingBar"))
                                        && (ln.contains("pending") || ln.contains("onState") || ln.contains("addView")
                                            || ln.contains("removeView") || ln.contains("watchdog") || ln.contains("hideActive")
                                            || ln.contains("listener fired") || ln.contains("finish edge")
                                            || ln.contains("buildParams") || ln.contains("progress") || ln.contains("cancel")
                                            || ln.contains("service connected")))
                                        || ln.contains("[LiveMobile]") || ln.contains("[LMLiveBridge]")
                                        || ln.contains("[OcrSkip]") || ln.contains("[OcrCost]")
                                        || ln.contains("[OcrEngineInit]")
                                        || ln.contains("[A11yFirst]") || ln.contains("[A11yFallback]")
                                        || ln.contains("[OcrStructure]")
                                        || ln.contains("[VoiceSelfTest]") || ln.contains("[VoiceLive]")
                                        || ln.contains("[VoiceLiveSvc]") || ln.contains("[PendingBar]")
                                        || ln.contains("[KeyboardVoice]") || ln.contains("[WebAI]")
                                        || ln.contains("[DriveMode]") || ln.contains("[LvdouTTS]")
                                        || ln.contains("[AiSpeaker]") || ln.contains("[TtsSheet]")
                                        || ln.contains("autoSpeak len=") || ln.contains("autoRead toggled=")
                                        || ln.contains("[FATAL]")
                                        || ln.contains("[CrashLogger]") || ln.startsWith("\tat ")
                                        || ln.contains("Caused by:")
                                        || ln.contains("[DeviceCmd]") || ln.contains("ocr_skip batch_pair")
                                        || ln.contains("openapp_launch_fail") || ln.contains("openapp_fail_unverified")) {
                                    String key = ln.replaceFirst("^[\\d-]{8,10}\\s+\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?\\s*", "");
                                    if (hits.containsKey(key)) {
                                        hits.remove(key);
                                        dup[0]++;
                                    }
                                    hits.put(key, ln);
                                    if (hits.size() >= 200) {
                                        java.util.Iterator<String> it = hits.keySet().iterator();
                                        it.next();
                                        it.remove();
                                    }
                                }
                            }
                            br.close();
                            // v8.79: 实时状态自证——每次导出都明确写出 AI 窗与大按钮宿主/几何，
                            // 不再因 200 条日志窗口未覆盖打开 AI 窗时刻而无法证伪。
                            sb.append("[DIAG] webConsole=").append("aiFloatShown=").append(aiFloatShown)
                                    .append(" panel=").append(aiFloatPanel != null ? aiFloatPanel.getHeight() : -1)
                                    .append(" voiceBubble=").append(ru.queuejw.lumetro.components.core.ai.KeyboardVoiceBubble.debugState())
                                    .append(" pendingBar=").append(ru.queuejw.lumetro.components.core.ai.PendingStickyBar.isShown())
                                    .append(" tts=").append(AiSpeaker.debugState())
                                    .append(" autoRead=").append(DriveModeController.isAutoRead(WebConsoleActivity.this))
                                    .append("\n");
                            sb.append("diagHits=").append(hits.size() + a11yTail.size() + overlayTail.size())
                                    .append(" diagDedup=").append(dup[0]).append("\n");
                            for (String h : hits.values()) sb.append(h).append("\n");
                            for (String h : overlayTail) sb.append(h).append("\n");
                            for (String h : a11yTail) sb.append(h).append("\n");
                        } else {
                            sb.append("[DIAG] webConsole=").append("aiFloatShown=").append(aiFloatShown)
                                    .append(" panel=").append(aiFloatPanel != null ? aiFloatPanel.getHeight() : -1)
                                    .append(" voiceBubble=").append(ru.queuejw.lumetro.components.core.ai.KeyboardVoiceBubble.debugState())
                                    .append(" pendingBar=").append(ru.queuejw.lumetro.components.core.ai.PendingStickyBar.isShown())
                                    .append(" tts=").append(AiSpeaker.debugState())
                                    .append(" autoRead=").append(DriveModeController.isAutoRead(WebConsoleActivity.this))
                                    .append("\n");
                            sb.append("diagHits=0 (no debug log file)\n");
                        }
                        // v8.15: OCR 诊断独立限量文件，避免被 2MB 主日志清空冲掉
                        try {
                            java.io.File od = new java.io.File(new java.io.File(getExternalFilesDir(null), "logs"), "ocr_diag.log");
                            if (od.isFile()) {
                                java.util.List<String> tail = new java.util.ArrayList<>();
                                java.io.BufferedReader br2 = new java.io.BufferedReader(new java.io.FileReader(od));
                                String ln2;
                                while ((ln2 = br2.readLine()) != null) {
                                    tail.add(ln2);
                                    if (tail.size() > 80) tail.remove(0);
                                }
                                br2.close();
                                sb.append("===== OCR 局部识别诊断（独立文件·最近 ").append(tail.size()).append(" 行）=====\n");
                                for (String t : tail) sb.append(t).append("\n");
                            }
                        } catch (Throwable ignored2) {}
                        // v8.17: Flow* 诊断独立限量文件（与 codexweb.log 同目录），
                        // 避免被 conn_ledger 冲出 200 行白名单台账。
                        try {
                            java.io.File fd = new java.io.File(getFilesDir(), "home/flow_diag.log");
                            if (fd.isFile()) {
                                java.util.List<String> tail = new java.util.ArrayList<>();
                                java.io.BufferedReader br3 = new java.io.BufferedReader(new java.io.FileReader(fd));
                                String ln3;
                                while ((ln3 = br3.readLine()) != null) {
                                    tail.add(ln3);
                                    if (tail.size() > 80) tail.remove(0);
                                }
                                br3.close();
                                sb.append("===== 流程期待匹配诊断（独立文件·最近 ").append(tail.size()).append(" 行）=====\n");
                                for (String t : tail) sb.append(t).append("\n");
                            }
                        } catch (Throwable ignored3) {}
                    } catch (Throwable ignored) {}

                    File dir = new File(getFilesDir(), "exports");
                    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("mkdir exports failed");
                    File[] old = dir.listFiles((d, n) -> n != null && n.startsWith("debug-") && n.endsWith(".txt"));
                    if (old != null) {
                        java.util.Arrays.sort(old, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                        for (int i = 2; i < old.length; i++) old[i].delete();
                    }
                    String name = "debug-" + System.currentTimeMillis() + ".txt";
                    File f = new File(dir, name);
                    out = new FileOutputStream(f);
                    out.write(sb.toString().getBytes("UTF-8"));
                    out.close();
                    out = null;

                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("text/plain");
                    send.putExtra(Intent.EXTRA_STREAM, ExportFileProvider.uriFor(name));
                    send.putExtra(Intent.EXTRA_SUBJECT, "Lumetro 调试反馈 " + new java.text.SimpleDateFormat(
                            "MMdd-HHmm", java.util.Locale.getDefault()).format(new java.util.Date()));
                    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(send, "导出调试反馈"));
                    shareDone(true, "已导出调试包（" + (f.length() / 1024) + " KB）");
                    appendLog("exportDebugLog " + name + " " + f.length() + "B");
                } catch (Throwable t) {
                    // v7.63: Error(如 OOM)也要转成可见失败提示，不让导出直接崩进程。
                    try {
                        shareDone(false, "导出失败：" + safeMsg(t));
                        appendLog("exportDebugLog failed: " + safeMsg(t));
                    } catch (Throwable ignored) {}
                } finally {
                    if (out != null) try { out.close(); } catch (IOException ignored) {}
                }
            });
        }

        private void shareDone(boolean ok, String msg) {
            // v7.64: 崩溃日志坐实 exportDebugLog/shareText 的 ui.post 回调里
            // web 可能为 null（槽切换/销毁），web.evaluateJavascript 直接 NPE 崩主线程。
            // 判空并兜底吞异常，根治所有分享/导出结果回调。
            try {
                WebView w = web;
                if (w == null) {
                    appendLog("shareDone skipped (web=null): " + msg);
                    return;
                }
                w.evaluateJavascript("window.__cxShareResult && window.__cxShareResult("
                        + ok + "," + JSONObject.quote(msg) + ")", null);
            } catch (Throwable ignored) {}
        }

        private String safeMsg(Throwable e) {
            String m = e.getMessage();
            return (m == null || m.isEmpty()) ? e.toString() : m;
        }
    }

    public class FileBridge {
        @JavascriptInterface
        public long size(String id) {
            File f = pendingUploads.get(id);
            return f == null ? 0 : f.length();
        }

        @JavascriptInterface
        public String read(String id, int offset, int length) {
            File f = pendingUploads.get(id);
            if (f == null || offset < 0 || length <= 0) return "";
            int len = Math.min(length, 1 << 18);
            try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
                raf.seek(offset);
                byte[] buf = new byte[len];
                int n = raf.read(buf, 0, len);
                if (n <= 0) return "";
                return Base64.encodeToString(Arrays.copyOf(buf, n), Base64.NO_WRAP);
            } catch (Exception ex) {
                return "";
            }
        }

        @JavascriptInterface
        public void release(String id) {
            File f = pendingUploads.remove(id);
            if (f != null) f.delete();
        }
    }

    /** 旧 AI 窗的 server_url 配置；没有则用本机 CodexWeb。 */
    private String configuredUrl() {
        String u = getSharedPreferences(PREFS_AI, MODE_PRIVATE).getString(KEY_SERVER, null);
        if (u == null || u.trim().isEmpty()) return DEFAULT_BACKEND;
        return u.trim();
    }

    private static int effectivePort(Uri u) {
        int p = u.getPort();
        if (p > 0) return p;
        return "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
    }

    private void rememberBackend(String url) {
        Uri u = Uri.parse(url);
        String scheme = u.getScheme();
        if ((!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                || u.getHost() == null || u.getHost().isEmpty()) {
            ru.queuejw.lumetro.utils.FloatToast.show(this, "地址无效，需要 http:// 或 https:// 开头", Toast.LENGTH_SHORT);
            return;
        }
        backendHost = u.getHost();
        backendPort = effectivePort(u);
        getSharedPreferences(PREFS_AI, MODE_PRIVATE).edit().putString(KEY_SERVER, url).apply();
        openConfiguredBackend();
    }

    private void showUrlDialog() {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint(DEFAULT_BACKEND + "?cxkey=...");
        input.setText(configuredUrl());
        input.setSelection(input.getText().length());
        showFloatingDialog(new AlertDialog.Builder(this)
                .setTitle("CodexWeb 后端地址")
                .setMessage("填写已运行的 CodexWeb 地址。可带 ?cxkey= 或 ?token= 凭证；不带则在网页里输入 PIN。")
                .setView(input)
                .setPositiveButton("保存并打开", (d, w) -> rememberBackend(input.getText().toString().trim()))
                .setNegativeButton("取消", null));
    }

    /** 隐藏日志里的凭证参数，避免 cxkey/token 落到控制台或截图里。 */
    private static String safeUrl(String url) {
        if (url == null) return "";
        return url.replaceAll("([?&](?:cxkey|token|pin)=)[^&]*", "$1***");
    }

    private void openConfiguredBackend() {
        String url = configuredUrl();
        Uri u = Uri.parse(url);
        if (u.getHost() != null) {
            backendHost = u.getHost();
            backendPort = effectivePort(u);
        }
        currentBackendUrl = url;   // v4.1: 供懒加载槽复用。
        if (web == null) preloadBackendCarrier();   // v4.3: 默认槽0时确保有载体。
        web.loadUrl(url);
        // v6.62: 回退地址也可能加载失败/拿不到焦点，补一次无条件淡入，避免永久黑屏。
        ui.postDelayed(this::revealWeb, 300);
    }

    /** v8.84/v8.90: 语音光条与真机 AI 窗「对话」WebView 的提交/文本镜像/几何桥（纯运行时 JS，不改 HTML）。 */
    private void injectVoiceSubmitHook(final WebView view, final int attempt) {
        int slot = -1;
        for (int i = 0; i < slotWebs.length; i++) if (slotWebs[i] == view) { slot = i; break; }
        final int slotIdx = slot;
        String js = "(function(){"
                + "if(window.__cxVoiceSubmitHook)return true;"
                + "var el=document.getElementById('prompt');"
                + "if(!el)return false;"
                + "window.__cxVoiceSubmitHook=true;"
                // v8.91: 让微信/系统软键盘把换行键显示为「发送」，回车直接发送
                + "el.setAttribute('enterkeyhint','send');"
                + "el.addEventListener('keydown',function(ev){"
                + "try{if(ev.key==='Enter'&&!ev.shiftKey&&!ev.isComposing&&ev.keyCode!==229&&!ev.defaultPrevented){"
                + "ev.preventDefault();var b=document.getElementById('btnSend');"
                + "if(b&&!b.disabled)b.click();else if(typeof send==='function')send();"
                + "}}catch(err){}});"
                + "function push(){try{var e=document.getElementById('prompt');"
                + "if(e&&window.CXNative&&typeof CXNative.aiPromptText==='function')"
                + "CXNative.aiPromptText(e.value||'');}catch(err){}}"
                + "el.addEventListener('input',push);el.addEventListener('compositionupdate',push);"
                + "el.addEventListener('compositionend',function(){setTimeout(push,0);});push();"
                + "window.__cxPromptRect=function(){try{var e=document.getElementById('prompt');"
                + "if(!e||!window.CXNative||typeof CXNative.aiInputGeometry!=='function')return;"
                + "var box=e.closest('.composer')||e.closest('.composerWrap')||e.parentElement||e;"
                + "var r=box.getBoundingClientRect(),t=e.getBoundingClientRect();"
                + "if(r.width>0&&r.height>0)CXNative.aiInputGeometry(" + slotIdx + ","
                + "Math.round(r.left),Math.round(r.top),Math.round(r.width),Math.round(r.height),"
                + "Math.round(t.left),Math.round(t.top),Math.round(t.width),Math.round(t.height));"
                + "}catch(err){}};"
                + "window.addEventListener('resize',window.__cxPromptRect);"
                + "window.addEventListener('scroll',window.__cxPromptRect,true);"
                + "el.addEventListener('focus',window.__cxPromptRect);"
                + "el.addEventListener('input',window.__cxPromptRect);"
                + "if(window.visualViewport)window.visualViewport.addEventListener('resize',window.__cxPromptRect);"
                + "try{if(window.MutationObserver){new MutationObserver(function(){"
                + "setTimeout(window.__cxPromptRect,0);}).observe(el.parentElement,"
                + "{attributes:true,childList:true,subtree:true});}}catch(err){}"
                + "window.__cxPromptRect();"
                + "window.__cxVoiceSubmit=function(t){try{"
                + "var e=document.getElementById('prompt');if(!e)return;"
                + "e.value=t||'';e.dispatchEvent(new Event('input',{bubbles:true}));"
                + "if(window.CXNative&&typeof CXNative.aiPromptText==='function')CXNative.aiPromptText(t||'');"
                + "var b=document.getElementById('btnSend');"
                + "if(b&&!b.disabled)b.click();else if(typeof send==='function')send();"
                + "}catch(err){}};"
                + "return true;})()";
        view.evaluateJavascript(js, value -> {
            if ("true".equals(value)) return;
            if (attempt < 20) ui.postDelayed(() -> injectVoiceSubmitHook(view, attempt + 1), 300);
        });
    }

    /** 把启动器入口带来的文本注入前端输入框；最多重试若干次等待 #prompt 就绪。 */
    /**
     * 在 Web 端侧栏「系统」组注入两个原生入口：控制台 / 启动器设置。
     * Web 端本身只有 Web 设置，没有原生的启动器设置与服务控制台；这两个入口
     * 通过 CXNative 桥接回到原生 Activity。用运行时注入，不改前端文件、不碰 codexd.py。
     */
    private void injectNativeShortcuts(final WebView view, final int attempt) {
        String js = "(function(){"
                + "if(!window.CXNative||typeof CXNative.openLauncherSettings!=='function')return false;"
                + "var sider=document.getElementById('sider');"
                + "if(!sider)return false;"
                + "var groups=sider.querySelectorAll('.navGroup');"
                + "var sys=null;"
                + "for(var i=0;i<groups.length;i++){"
                + "  var lb=groups[i].querySelector('.navLabel');"
                + "  if(lb&&/系统/.test(lb.textContent)){sys=groups[i];break;}"
                + "}"
                + "if(!sys)return false;"
                + "if(sys.querySelector('.cxNativeEntry'))return true;"
                + "function mk(label,fn){"
                + "  var b=document.createElement('button');"
                + "  b.className='navItem cxNativeEntry';"
                + "  b.innerHTML='<svg class=\"ic\"><use href=\"#i-settings\"/></svg>'+label;"
                + "  b.onclick=function(){try{fn();}catch(e){}};"
                + "  return b;"
                + "}"
                + "sys.appendChild(mk('启动器设置',function(){CXNative.openLauncherSettings();}));"
                + "sys.appendChild(mk('控制台',function(){CXNative.openNativeConsole();}));"
                + "sys.appendChild(mk('🗣 朗读引擎',function(){CXNative.openTtsSettings();}));"
                + "var ab=mk('🔊 自动朗读',function(){CXNative.toggleAutoRead();});"
                + "ab.setAttribute('data-cx-auto-read','1');"
                + "ab.textContent=(CXNative.autoReadState()?'🔊 自动朗读：开':'🔊 自动朗读：关');"
                + "sys.appendChild(ab);"
                + "return true;})()";
        view.evaluateJavascript(js, value -> {
            if ("true".equals(value)) return;
            if (attempt < 20) ui.postDelayed(() -> injectNativeShortcuts(view, attempt + 1), 300);
        });
    }

    /** 同步侧栏「自动朗读」按钮文案（不改任何前端 HTML）。 */
    private void refreshAutoReadShortcut() {
        if (web == null) return;
        boolean on = DriveModeController.isAutoRead(this);
        String js = "(function(){var b=document.querySelector('[data-cx-auto-read]');"
                + "if(b)b.textContent=" + JSONObject.quote(on ? "🔊 自动朗读：开" : "🔊 自动朗读：关")
                + ";})()";
        try { web.evaluateJavascript(js, null); } catch (Throwable ignored) {}
    }

    /**
     * v8.85/v8.98: AI 窗自动朗读钩子——运行时 MutationObserver 监听 #chatLog 中最新助手回复，
     * 停止输出 1.2s 后回传原生朗读，并携带该条消息的 key 以联动下方朗读按钮。
     * 仅监听 DOM，不改 2 个红线 HTML，不碰后端。
     */
    private void injectAutoSpeakHook(final WebView view, final int attempt) {
        String js = "(function(){"
                + "if(window.__cxAutoSpeakHook)return true;"
                + "var log=document.getElementById('chatLog');"
                + "if(!log)return false;"
                + "window.__cxAutoSpeakHook=true;"
                + "var timer=null,lastText='',lastKey='';"
                + "function flush(){"
                + "  var el=log.querySelector('.msg.assistant:last-child .md');"
                + "  if(!el)return;"
                + "  var t=(el.innerText||el.textContent||'').trim();"
                + "  var msg=el.closest('.msg.assistant');"
                + "  var k=(msg&&window.__cxReadKey)?window.__cxReadKey(msg):'';"
                + "  if(t.length<2||(t===lastText&&k===lastKey))return;"
                + "  lastText=t;lastKey=k;"
                + "  if(window.CXNative&&typeof CXNative.aiAutoSpeak==='function')"
                + "    CXNative.aiAutoSpeak(t.slice(0,600),k);"
                + "}"
                + "new MutationObserver(function(){clearTimeout(timer);timer=setTimeout(flush,1200);})"
                + "  .observe(log,{childList:true,subtree:true,characterData:true});"
                + "return true;})()";
        view.evaluateJavascript(js, value -> {
            if ("true".equals(value)) return;
            if (attempt < 20) ui.postDelayed(() -> injectAutoSpeakHook(view, attempt + 1), 300);
        });
    }

    /**
     * v8.98: 会话中每条助手回复下方补「🔊 朗读 / ⏹ 停止 / 🔊 重读」按钮。
     * 运行时注入 DOM，不改 2 个红线 HTML；朗读被自动朗读接管、手动停止、
     * 音频焦点抢占或窗口收起打断后，按钮自动回到可重读状态。
     */
    private void injectReadAloudButtons(final WebView view, final int attempt) {
        String js = "(function(){"
                + "if(window.__cxReadBtnHook)return true;"
                + "var log=document.getElementById('chatLog');"
                + "if(!log)return false;"
                + "window.__cxReadBtnHook=true;"
                + "var css=document.createElement('style');"
                + "css.textContent='.cxReadBtn{width:auto!important;height:34px!important;"
                + "padding:0 10px!important;border-radius:9px!important;border:1px solid rgba(110,231,183,.42)!important;"
                + "background:rgba(110,231,183,.14)!important;color:#a6f0d3!important;font-size:11px!important;"
                + "font-weight:600!important;white-space:nowrap!important}"
                + ".cxReadBtn.cxReading{border-color:rgba(255,122,122,.6)!important;"
                + "background:rgba(255,122,122,.2)!important;color:#ffc3c3!important}';"
                + "document.head.appendChild(css);"
                + "window.__cxReadKey=function(el){"
                + "  if(!el.dataset.cxReadKey){"
                + "    var base=el.dataset.msgId||el.dataset.turnId||'m';"
                + "    var n=Array.prototype.indexOf.call(log.querySelectorAll('.msg.assistant'),el);"
                + "    el.dataset.cxReadKey=base+':'+n;"
                + "  }"
                + "  return el.dataset.cxReadKey;"
                + "};"
                + "function state(){"
                + "  var s=(window.CXNative&&CXNative.aiSpeakState)?CXNative.aiSpeakState():'|0';"
                + "  var p=s.indexOf('|');"
                + "  return {key:p>=0?s.slice(0,p):'',busy:p>=0?s.slice(p+1)==='1':false};"
                + "}"
                + "function textOf(el){"
                + "  var md=el.querySelector('.md');"
                + "  return (((md&&(md.innerText||md.textContent))||'')+' ').replace(/\\s+/g,' ').trim().slice(0,2000);"
                + "}"
                + "window.__cxReadBtnSync=function(){"
                + "  var st=state(),msgs=log.querySelectorAll('.msg.assistant');"
                + "  for(var i=0;i<msgs.length;i++){(function(el){"
                + "    var ops=el.querySelector('.msgOps');"
                + "    if(!ops)return;"
                + "    var key=window.__cxReadKey(el),b=ops.querySelector('[data-cx-read-btn]');"
                + "    if(!b){"
                + "      b=document.createElement('button');"
                + "      b.type='button';b.className='msgOp cxReadBtn';"
                + "      b.setAttribute('data-cx-read-btn',key);"
                + "      b.title='朗读这条回复（被打断后可重读）';"
                + "      b.onclick=function(){"
                + "        var cur=state();"
                + "        if(cur.busy&&cur.key===key){"
                + "          if(window.CXNative&&CXNative.aiStopSpeak)CXNative.aiStopSpeak();"
                + "        }else{"
                + "          el.setAttribute('data-cx-spoke','1');"
                + "          if(window.CXNative&&CXNative.aiSpeakMessage)CXNative.aiSpeakMessage(key,textOf(el));"
                + "        }"
                + "        window.__cxReadBtnSync();"
                + "      };"
                + "      ops.insertBefore(b,ops.firstChild);"
                + "    }"
                + "    var active=st.busy&&st.key===key;"
                + "    var label=active?'⏹ 停止':(el.getAttribute('data-cx-spoke')==='1'?'🔊 重读':'🔊 朗读');"
                + "    if(b.textContent!==label)b.textContent=label;"
                + "    if(b.classList.contains('cxReading')!==active)b.classList.toggle('cxReading',active);"
                + "  })(msgs[i]);}"
                + "};"
                + "var lastState='';"
                + "new MutationObserver(function(){window.__cxReadBtnSync();})"
                + "  .observe(log,{childList:true,subtree:true});"
                + "window.setInterval(function(){"
                + "  var s=state();"
                + "  if(s.busy||lastState!==(s.key+'|'+s.busy)){"
                + "    lastState=s.key+'|'+s.busy;window.__cxReadBtnSync();"
                + "  }"
                + "},500);"
                + "window.__cxReadBtnSync();"
                + "return true;})()";
        view.evaluateJavascript(js, value -> {
            if ("true".equals(value)) return;
            if (attempt < 20) ui.postDelayed(() -> injectReadAloudButtons(view, attempt + 1), 300);
        });
    }

    /**
     * v4.1: 槽绑定注入（真隔离核心）。每个 WebView 加载完成后调用一次：
     * 等前端 boot 就绪 → 为该槽绑定会话 + 模式，并把 sid 回传原生持有。
     *   持久槽(1/3)：优先复用 localStorage['cx.slot.sid.i']，否则接管 boot 会话。
     *   一次性槽(0/2)：每次进入新建会话（POST /api/sessions），离开 AI 窗时原生删除。
     * 各 WebView 的 session 变量在各自 JS 堆内存，切槽不 reload → SSE/会话天然隔离。
     * 不修改 index.html / codexd.py，纯运行时注入，缓存红线不碰。
     */
    private void injectSlotBinding(final WebView view, final int slotIdx, final int attempt) {
        String mode = SLOT_MODES[slotIdx];
        boolean ephemeral = SLOT_EPHEMERAL[slotIdx];
        // v6.79: AI 按钮新建会话进行中，槽1旧绑定链直接让路（Java 字段快照，不受页面重载影响）。
        final boolean skipSlot1Bind = (slotIdx == 1 && prefillNewSession);
        String js = "(function(){"
                + "if(window.__cxSlotBound" + slotIdx + ")return true;"
                // v6.79: AI 按钮新建会话链已接管槽1时，旧绑定链让路，不 openSession 旧 sid。
                + (slotIdx == 1
                   ? "if(" + skipSlot1Bind + "||window.__cxPrefillState!==undefined||window.__cxPrefillRunning"
                     + "||window.__cxAIBtnState==='running'){"
                     + "window.__cxSlotBound1=true;return true;}"
                   : "")
                + "if(typeof api!=='function'||typeof openSession!=='function'||typeof setWorkMode!=='function')return false;"
                + "var IDX=" + slotIdx + ";var MODE=" + JSONObject.quote(mode) + ";var EPH=" + ephemeral + ";"
                + "var SIDK='cx.slot.sid.'+IDX;"
                + "window.__cxSlotBound" + slotIdx + "=true;"
                + "(async function(){"
                + "  var sid='';"
                + "  try{"
                + "    if(!EPH){sid=localStorage.getItem(SIDK)||'';}"
                + "    if(!sid){"
                + "      var r=await api('POST','/api/sessions',{});"
                + "      sid=(r&&(r.id||r.session))||'';"
                + "    }"
                + "    if(!sid&&typeof session!=='undefined'&&session){sid=session;}"
                + "    if(sid){"
                + "      if(!EPH)localStorage.setItem(SIDK,sid);"
                + "      try{await openSession(sid,true);}catch(e){}"
                + "    }"
                + "    try{setWorkMode(MODE,true);}catch(e){}"
                + "    try{CXNative.cxSlotSid(IDX,sid||'');}catch(e){}"
                + "  }catch(e){}"
                + "})();"
                + "return true;})()";
        view.evaluateJavascript(js, value -> {
            if ("true".equals(value)) return;
            if (attempt < 30) ui.postDelayed(() -> injectSlotBinding(view, slotIdx, attempt + 1), 250);
        });
    }

    /**
     * v4.3: 槽位界面精简 + 模式锁定。锁定的槽隐藏模式切换入口（modeBtn/modeMenu），
     * 让 setWorkMode 无法被页面 UI 改走；槽3（自定义/完整Web）保留全部能力。
     * 用一次性 <style> + 覆盖 setWorkMode，纯运行时注入，不碰 index.html。
     */
    private void injectSlotChrome(final WebView view, final int slotIdx, final int attempt) {
        // slot1/chat、slot2/device 锁定模式；slot3/custom 完整 Web 不锁。
        boolean locked = (slotIdx == 1 || slotIdx == 2);
        String lockMode = slotIdx == 1 ? "chat" : "device";
        String js = "(function(){"
                + "if(window.__cxChrome" + slotIdx + ")return true;"
                + "var mb=document.getElementById('modeBtn');"
                + "if(!mb)return false;"
                + "window.__cxChrome" + slotIdx + "=true;"
                + (locked
                   ? ("var st=document.createElement('style');st.textContent='"
                      + "#modeBtn,#modeMenu,#promptModeSeg,#customCapsBar{display:none!important}"
                      + "';document.head.appendChild(st);"
                      // 覆盖模式切换：锁定槽只允许本槽模式（不要用 // 行注释，会吞掉同行后续 JS）
                      + "try{var orig=window.setWorkMode;"
                      + "window.setWorkMode=function(m,q){return orig.call(window,"
                      + JSONObject.quote(lockMode) + ",q===undefined?true:q);};}catch(e){}")
                   : "")
                + "return true;})()";
        view.evaluateJavascript(js, value -> {
            if ("true".equals(value)) return;
            if (attempt < 30) ui.postDelayed(() -> injectSlotChrome(view, slotIdx, attempt + 1), 250);
        });
    }

    /**
     * v3.2.35: 监听 #prompt 输入框 composing，把末尾连续 token（字母/数字/汉字）经
     * CXNative.aiAppQuery 回传给工作台做两层匹配（完全命中优先，其余首字母+T9+积分）。
     * v3.2.35: 微信输入法智能联想会自动插入空格（如 "w x" / "微 信"），token 正则改为
     * 允许 token 中间夹空格，并在 JS 去掉所有空白后再回传，避免空格把拼音截断。
     * flag 升 __cxAppQueryHook4，确保 singleTask 复用时重新注入。不改前端、不碰 codexd.py。
     */
    private void injectAppQueryHook(final WebView view, final int attempt) {
        String js = "(function(){"
                + "if(window.__cxAppQueryHook4)return true;"
                + "if(!window.CXNative||typeof CXNative.aiAppQuery!=='function')return false;"
                + "var el=document.getElementById('prompt');if(!el)return false;"
                + "function token(s){var m=(s||'').match(/[A-Za-z0-9\\u4e00-\\u9fff][A-Za-z0-9\\u4e00-\\u9fff\\s]*$/);return m?m[0].replace(/\\s/g,'').toLowerCase():'';}"
                + "function push(e){"
                + "  try{"
                // v4.1: hook 只注入本机搜索槽(0)的 WebView，无需再判 slot。
                + "    var a=token(el.value||'');"
                + "    var b=(e&&e.type==='compositionupdate')?token(e.data):'';"
                + "    CXNative.aiAppQuery(a||b);"
                + "  }catch(err){}"
                + "}"
                + "el.addEventListener('compositionupdate',push);"
                + "el.addEventListener('input',push);"
                + "el.addEventListener('compositionend',function(){setTimeout(function(){push();},0);});"
                + "el.addEventListener('blur',function(){try{CXNative.aiAppQuery('');}catch(e){}});"
                + "window.__cxAppQueryHook4=true;return true;})()";
        view.evaluateJavascript(js, value -> {
            if ("true".equals(value)) return;
            if (attempt < 20) ui.postDelayed(() -> injectAppQueryHook(view, attempt + 1), 300);
        });
    }

    /** v6.84: 轮询闭包内桥接函数 window.__cxAIBtnSend 的发送结果。
     *  放在 Activity 顶层，sendToAiChat（内部宿主类）与 injectPrefill（Activity 方法）均可调用。 */
    private void pollAiBtnState(final String text, final int attempt) {
        WebView w = slotWebs[1];
        if (w == null) { if (attempt < 120) ui.postDelayed(() -> pollAiBtnState(text, attempt + 1), 250); return; }
        String js = "(function(){return (typeof window.__cxAIBtnState!=='undefined')"
                + "?window.__cxAIBtnState:'wait';})()";
        w.evaluateJavascript(js, value -> {
            String v = value == null ? "" : value.replace("\"", "");
            if ("ok".equals(v)) {
                pendingPrefill = null;
                prefillNewSession = false;
                prefillNewsAsk = false;
                logD("WebConsole", "AIbtn bridge sent ok len=" + text.length());
                ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "已在新会话发送", Toast.LENGTH_SHORT);
            } else if ("err".equals(v)) {
                pendingPrefill = null;
                prefillNewSession = false;
                prefillNewsAsk = false;
                logD("WebConsole", "AIbtn bridge send err len=" + text.length());
                ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "发送失败，请在对话页重试", Toast.LENGTH_SHORT);
            } else if (attempt < 120) {
                if (attempt % 12 == 0) logD("WebConsole", "AIbtn bridge poll=" + attempt + " state=" + v);
                ui.postDelayed(() -> pollAiBtnState(text, attempt + 1), 250);
            } else {
                pendingPrefill = null;
                prefillNewSession = false;
                prefillNewsAsk = false;
                ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "对话页处理中，请稍后查看", Toast.LENGTH_LONG);
            }
        });
    }

    /** v6.84: 本地搜索「➤ AI」按钮的 onPageFinished 补注入链——走闭包内桥接函数。
     *  sendToAiChat 遇到桥接函数未就绪时设置 pendingPrefill/prefillNewSession，
     *  由本方法在页面加载完成后补调 window.__cxAIBtnSend。 */
    private void injectPrefill(final WebView view, final int attempt) {
        final String text = pendingPrefill;
        if (text == null || text.isEmpty()) return;

        if (prefillNewSession) {
            // v6.84: onPageFinished 补注入链也改走闭包内桥接函数（旧逻辑直接调闭包内
            // api/openSession/send，因 IIFE 全局不可见而 100% 失败）。
            String js = "(function(){"
                    + "if(typeof window.__cxAIBtnSend!=='function')return 'no-bridge';"
                    + "window.__cxAIBtnState='';"
                    + "window.__cxAIBtnSend(" + jsString(text)
                    + (prefillNewsAsk ? ",{news:true}" : "") + ");"
                    + "return 'called';})()";
            view.evaluateJavascript(js, value -> {
                String v = value == null ? "" : value.replace("\"", "");
                if ("no-bridge".equals(v)) {
                    if (attempt < 80) ui.postDelayed(() -> injectPrefill(view, attempt + 1), 250);
                    return;
                }
                pollAiBtnState(text, 0);
            });
            return;
        }

        // v6.78 兼容链：外部 intent prefill / 非 AI 按钮场景，沿用当前会话，不新建。
        String js = "(function(){"
                + "if(window.__cxPrefillSent)return 'ok';"  // 本轮已真正发送，防止第二链重复
                + "var t=document.getElementById('prompt');"
                + "if(!t||typeof send!=='function'||typeof session==='undefined'||!session"
                + "||(typeof busy!=='undefined'&&busy))return 'wait';"
                + "t.value=" + jsString(text) + ";"
                + "t.dispatchEvent(new Event('input',{bubbles:true}));"
                + "t.focus();"
                + (prefillAutoSend
                   ? "window.__cxPrefillSent=true;try{send();return 'ok';}catch(e){return 'err';}"
                   : "t.setSelectionRange(t.value.length,t.value.length);return 'ok';")
                + "})()";
        view.evaluateJavascript(js, value -> {
            String v = value == null ? "" : value.replace("\"", "");
            if ("ok".equals(v)) {
                pendingPrefill = null;
                logD("WebConsole", "injectPrefill sent len=" + text.length());
            } else if ("err".equals(v)) {
                pendingPrefill = null;
                ui.post(() -> ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this,
                        "发送失败，请在对话页重试", Toast.LENGTH_SHORT));
            } else if (attempt < 80) {
                // 最多 80×250ms=20s，覆盖 proot 后端冷启动 + 会话绑定 + 上一任务收尾
                ui.postDelayed(() -> injectPrefill(view, attempt + 1), 250);
            } else {
                pendingPrefill = null;
                ui.post(() -> ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this,
                        "对话页尚未就绪，已打开 AI 对话，请手动发送", Toast.LENGTH_LONG));
            }
        });
    }

    /** Java 字符串 -> JS 字符串字面量（含转义）。 */
    private static String jsString(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': b.append("\\\\"); break;
                case '"': b.append("\\\""); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\u2028': b.append("\\u2028"); break;
                case '\u2029': b.append("\\u2029"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.append('"').toString();
    }

    // 兼容旧调用点
    private void showLan() { }

    /** v4.7: 本机搜索槽不在前台时清空输入框（切槽/失焦/暂停/进控制台统一入口，幂等）。 */
    private void clearSearchWhenBackground() {
        if (activeSlot == 0 && searchPanel != null) searchPanel.clearInput();
    }

    private void showConsole() {
        showingConsole = true;
        // v4.7: 进控制台→本机搜索不在前台→清空输入框。
        clearSearchWhenBackground();
        if (consoleView != null) {
            consoleView.setVisibility(View.VISIBLE);
            applyNativeMenuAlpha(aiPanelMenuAlpha);   // v7.14: 每次进控制台刷新透明度，防设置页改动后未同步
        }
        if (web != null) web.setVisibility(View.GONE);
        // v6.21: 挂上后端日志 sink —— setLogSink 立即回放已缓存的 tail（boot 进度/
        // proot 输出/各阶段），此后每行后端日志实时追加到"运行日志"区。解决了此前
        // appendLog 只有事件流水、后端真实日志从不进 TextView 导致日志区空白的问题。
        try {
            BackendService.setLogSink(line -> appendLog(line));
        } catch (Throwable t) {
            logD("WebConsole", "setLogSink failed: " + t.getMessage());
        }
        refreshConsoleStatus();
    }

    /**
     * v6.21: 控制台状态持续轮询。旧逻辑在删除 state.json 后只刷 2 次（立即+5s），
     * 而 proot 冷启动 >5s，5s 那次读到的还是空 state → 状态永久停在"后端未运行"。
     * 改为每 1s 刷一次、最多 60 次（60s），读到 token 即停；就绪后低频维持。
     */
    private void pollConsoleStatus(final int attempt) {
        BackendService.readState(BackendService.stateFile(this), state -> {
            String token = BackendService.extract(state, "token");
            ui.post(this::refreshConsoleStatus);
            if ((token == null || token.isEmpty()) && attempt < 60) {
                ui.postDelayed(() -> pollConsoleStatus(attempt + 1), 1000);
            }
        });
    }

    private void showWeb() {
        showingConsole = false;
        if (consoleView != null) consoleView.setVisibility(View.GONE);
        if (web != null) {
            web.setVisibility(View.VISIBLE);
            // v3.2.32: 从控制台返回时页面早已绘制，直接淡入，不重复走首帧透明。
            revealWeb();
            // v3.2.31: 从控制台返回对话时重新聚焦输入框并弹键盘。
            focusPromptAndShowKeyboard(0);
        }
    }

    /** 从控制台「手机 Web 端」进入：确保后端起来后加载本机 Web UI。 */
    private void openBackend() {
        if (useLocalBackend()) {
            showWeb();
            startLocalBackendAndOpen(0);
        } else {
            showWeb();
            openConfiguredBackend();
        }
    }

    /**
     * 只轮询后端 state 等待就绪并打开页面，不负责启动服务。
     * 供控制台「重启服务」用：它已自行 stop + start，这里只等 token。
     */
    private void waitBackendAndOpen(final int attempt) {
        BackendService.readState(BackendService.stateFile(this), state -> {
            String token = BackendService.extract(state, "token");
            if (token != null && !token.isEmpty()) {
                // v6.21: 与启动路径一致，优先可复用 cxkey，避免 401 后弹 PIN。
                String key = BackendService.extract(state, "launch_key");
                String cred = (key != null && !key.isEmpty())
                        ? ("cxkey=" + key) : ("token=" + token);
                ui.post(() -> {
                    showWeb();
                    web.loadUrl("http://127.0.0.1:8123/?" + cred);
                });
            } else if (attempt < LOCAL_BOOT_MAX_ATTEMPTS) {
                ui.postDelayed(() -> waitBackendAndOpen(attempt + 1), 500);
            } else {
                ui.post(() -> appendLog("后端启动超时，请查看日志"));
            }
        });
    }

    /** 从控制台「远程 Web 前端」进入：goto=boxweb，与 CodexWeb 独立版一致。 */
    private void openRemote() {
        if (useLocalBackend()) {
            BackendService.readState(BackendService.stateFile(this), state -> {
                String token = BackendService.extract(state, "token");
                if (token == null || token.isEmpty()) {
                    ui.post(() -> appendLog("后端尚未就绪，请先重启服务"));
                    return;
                }
                // v6.21: 优先可复用 cxkey，避免一次性 token 被消费后 401 弹 PIN。
                String key = BackendService.extract(state, "launch_key");
                String cred = (key != null && !key.isEmpty())
                        ? ("cxkey=" + key) : ("token=" + token);
                ui.post(() -> {
                    showWeb();
                    web.loadUrl("http://127.0.0.1:8123/?" + cred + "&goto=boxweb");
                });
            });
        } else {
            showWeb();
            openConfiguredBackend();
        }
    }

    /** v4.8: 离线回放收藏任务的完整对话——纯本地读 SharedPreferences，弹窗展示，零 token/零网络。 */
    private void showTaskReplay(String id) {
        ru.queuejw.lumetro.web.TaskReplayStore.TaskReplay tr =
                ru.queuejw.lumetro.web.TaskReplayStore.getInstance(this).get(id);
        if (tr == null) {
            ru.queuejw.lumetro.utils.FloatToast.show(this, "收藏任务已不存在", Toast.LENGTH_SHORT);
            return;
        }
        showTaskReplayData(tr.getTitle(), tr.getTurnsJson(), tr.getStepsJson());
    }

    /** v6.7.9: 按数据直接回放（自包含收藏快捷在归档已删时走这里），逻辑与 showTaskReplay 共用。 */
    private void showTaskReplayData(final String title, final String turnsJson, final String stepsJson) {
        int _sc = 0;
        try { _sc = new JSONArray(stepsJson).length(); } catch (Throwable e) { _sc = 0; }
        final int stepCount = _sc;

        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        box.setPadding(pad, pad, pad, pad);
        TextView hint = new TextView(this);
        hint.setText(stepCount > 0
                ? "▶ 已录制 " + stepCount + " 步确定性动作流程，点下方「真实执行」可重放（如打开应用）。"
                : "（本任务未录制动作流程，仅对话文本回放）");
        hint.setTextColor(0xFF4A7DFF);
        hint.setTextSize(12f);
        hint.setPadding(0, 0, 0, dp(8));
        box.addView(hint);
        try {
            JSONArray turns = new JSONArray(turnsJson);
            if (turns.length() == 0) {
                TextView empty = new TextView(this);
                empty.setText("（无对话内容）");
                box.addView(empty);
            }
            for (int i = 0; i < turns.length(); i++) {
                JSONObject t = turns.optJSONObject(i);
                if (t == null) continue;
                String role = t.optString("role", "");
                String text = t.optString("text", "");
                TextView who = new TextView(this);
                who.setText("— " + ("user".equals(role) ? "我" : "AI") + " —");
                who.setTextColor(0xFF5686FE);
                who.setTextSize(12f);
                who.setPadding(0, dp(8), 0, dp(2));
                box.addView(who);
                TextView body = new TextView(this);
                body.setText(text);
                body.setTextColor(0xFFE8E8EC);
                body.setTextSize(14f);
                body.setPadding(dp(8), 0, dp(8), dp(6));
                box.addView(body);
            }
        } catch (Throwable e) {
            TextView err = new TextView(this);
            err.setText("回放数据损坏：" + e.getMessage());
            box.addView(err);
        }
        sv.addView(box);
        AlertDialog.Builder dlg = new AlertDialog.Builder(this)
                .setTitle("任务回放 · " + title)
                .setView(sv)
                .setNegativeButton("关闭", null);
        if (stepCount > 0) {
            dlg.setPositiveButton("▶ 真实执行流程", (d, w) -> executeReplayFlow(stepsJson, title));
        }
        showFloatingDialog(dlg);
    }

    /** v5.1: 真实执行回放流程——把编排的确定性步骤经原生白名单执行器逐步执行。
     *  零 token、不联网、不消耗 API；经 Shizuku。与手机控制真机运行同一套执行器。
     *  v6.57: 复用 AiConsoleClient 状态体系，回放过程在工作台显示指示器、支持点击打断。 */
    private void executeReplayFlow(String stepsJson, String title) {
        // v6.9: 接入 L3 FlowRunner（参数化/识别驱动/断点/失败策略）。
        // FlowCodec 是 stepsJson 的超集：老步骤默认 fail_policy=continue，行为与旧回放器一致（全跑完）。
        final ru.queuejw.lumetro.web.FlowSpec spec =
                ru.queuejw.lumetro.web.FlowCodec.decode(stepsJson);
        if (spec.getSteps().isEmpty()) {
            ru.queuejw.lumetro.utils.FloatToast.show(this, "无可执行步骤", Toast.LENGTH_SHORT);
            return;
        }
        final int totalSteps = spec.getSteps().size();
        ru.queuejw.lumetro.utils.FloatToast.show(this, "开始真实执行 · " + totalSteps + " 步", Toast.LENGTH_SHORT);
        // v6.57: 推送 start 让工作台 AiLogOverlay 显示"运行中"指示器（纯状态，零 token/不碰缓存）。
        AiConsoleClient.INSTANCE.pushWebLog("start", "本地回放", title + " · " + totalSteps + " 步");
        new Thread(() -> {
            ru.queuejw.lumetro.web.FlowRunner runner =
                    new ru.queuejw.lumetro.web.FlowRunner(WebConsoleActivity.this);
            activeReplayRunner = runner; // v6.57: 供紧急打断
            try {
                ru.queuejw.lumetro.web.RunResult result = runner.run(spec,
                        new ru.queuejw.lumetro.web.FlowRunner.Listener() {
                            @Override
                            public void onStep(int index, int total, String label, String status, String msg) {
                                final String line = "replay step [" + (index + 1) + "/" + total + "] "
                                        + status + ": " + label
                                        + (msg == null || msg.isEmpty() ? "" : " · " + msg);
                                ui.post(() -> logD("WebConsole", line));
                                // v6.57: 每步刷新工作台指示器正文（含识屏 OCR 等，纯本地日志）。
                                AiConsoleClient.INSTANCE.pushWebLog("step",
                                        "回放 " + (index + 1) + "/" + total,
                                        status + (label == null || label.isEmpty() ? "" : " · " + label)
                                                + (msg == null || msg.isEmpty() ? "" : " · " + msg));
                            }

                            @Override
                            public void onDone(ru.queuejw.lumetro.web.RunResult r) {
                                // 结果统一在下方 toast，避免重复。
                            }
                        }, 0);
                final int fOk = result.getOk(), fFail = result.getFail(), fBreak = result.getBreakAt();
                final boolean wasCancelled = runner.isCancelled();
                ui.post(() -> {
                    String tail;
                    if (wasCancelled) tail = " · 已由用户打断";
                    else if (fBreak >= 0) tail = " · 断点停在第 " + (fBreak + 1) + " 步（可在微调里改失败策略）";
                    else tail = "";
                    ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this,
                            "流程执行完成 · 成功 " + fOk + " / 失败 " + fFail + tail,
                            Toast.LENGTH_LONG);
                });
            } finally {
                activeReplayRunner = null; // v6.57: 结束清理，避免幽灵引用
                // v6.57: 若非急停闩锁（用户主动打断已由 latchEmergencyStop 处理终态），推 end 收起指示器。
                AiConsoleClient.INSTANCE.pushWebLog("end", "回放结束", "");
            }
        }, "cx-replay-flow").start();
    }

    /** v5.2: 任务条目「点击直接执行」——读归档流程并真实执行；无步骤时退回对话回放弹窗。 */
    private void executeTaskFlowById(String id) {
        ru.queuejw.lumetro.web.TaskReplayStore.TaskReplay tr =
                ru.queuejw.lumetro.web.TaskReplayStore.getInstance(this).get(id);
        if (tr == null) { ru.queuejw.lumetro.utils.FloatToast.show(this, "任务已不存在", Toast.LENGTH_SHORT); return; }
        String steps = tr.getStepsJson();
        int n = 0;
        try { n = new JSONArray(steps).length(); } catch (Throwable ignored) {}
        if (n > 0) executeReplayFlow(steps, tr.getTitle());
        else showTaskReplay(id); // 无录制流程的旧收藏：仍给对话回放
    }

    /** v5.2: 流程审查——可逐条编辑动作/参数/标签/类型/等待，增删步骤，保存后可直接执行。零 token。 */
    private void showTaskReview(final String id) {
        final ru.queuejw.lumetro.web.TaskReplayStore.TaskReplay tr =
                ru.queuejw.lumetro.web.TaskReplayStore.getInstance(this).get(id);
        if (tr == null) { ru.queuejw.lumetro.utils.FloatToast.show(this, "任务已不存在", Toast.LENGTH_SHORT); return; }
        final String finalId = id;
        final ScrollView sv = new ScrollView(this);
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        box.setPadding(pad, pad, pad, pad);
        TextView hint = new TextView(this);
        hint.setText("逐条调整动作流程（打开应用/等待等），保存后点条目即按此执行。零联网、零 token。");
        hint.setTextColor(0xFF4A7DFF);
        hint.setTextSize(12f);
        hint.setPadding(0, 0, 0, dp(10));
        box.addView(hint);

        final LinearLayout stepsBox = new LinearLayout(this);
        stepsBox.setOrientation(LinearLayout.VERTICAL);
        box.addView(stepsBox);

        TextView addBtn = new TextView(this);
        addBtn.setText("＋ 添加步骤");
        addBtn.setTextColor(0xFF4A7DFF);
        addBtn.setTextSize(14f);
        addBtn.setPadding(dp(10), dp(12), dp(10), dp(12));
        addBtn.setOnClickListener(v -> addReviewStepRow(stepsBox, null));
        box.addView(addBtn);

        // 载入现有步骤
        try {
            JSONArray arr = new JSONArray(tr.getStepsJson());
            for (int i = 0; i < arr.length(); i++) addReviewStepRow(stepsBox, arr.optJSONObject(i));
        } catch (Throwable ignored) {}

        sv.addView(box);
        showFloatingDialog(new android.app.AlertDialog.Builder(this)
                .setTitle("流程审查 · " + tr.getTitle())
                .setView(sv)
                .setPositiveButton("保存流程", (d, w) -> {
                    JSONArray out = new JSONArray();
                    for (int i = 0; i < stepsBox.getChildCount(); i++) {
                        View row = stepsBox.getChildAt(i);
                        if (!(row instanceof LinearLayout)) continue;
                        String action = ((android.widget.EditText) row.findViewWithTag("action")).getText().toString().trim();
                        String arg = ((android.widget.EditText) row.findViewWithTag("arg")).getText().toString().trim();
                        String label = ((android.widget.EditText) row.findViewWithTag("label")).getText().toString().trim();
                        String type = ((android.widget.EditText) row.findViewWithTag("type")).getText().toString().trim();
                        String wait = ((android.widget.EditText) row.findViewWithTag("wait")).getText().toString().trim();
                        if (action.isEmpty() && type.isEmpty()) continue;
                        JSONObject s = new JSONObject();
                        try {
                            s.put("action", action); s.put("arg", arg); s.put("label", label);
                            s.put("type", type);
                            long ms = 300L; try { ms = Long.parseLong(wait); } catch (Throwable ignored2) {}
                            s.put("wait_ms", ms);
                        } catch (Throwable ignored2) {}
                        out.put(s);
                    }
                    ru.queuejw.lumetro.web.TaskReplayStore.getInstance(WebConsoleActivity.this)
                            .updateSteps(finalId, out.toString());
                    ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "已保存 " + out.length() + " 步流程", Toast.LENGTH_SHORT);
                })
                .setNeutralButton("▶ 保存并执行", (d, w) -> {
                    // 复用保存逻辑后直接执行最新流程
                    JSONArray out = new JSONArray();
                    for (int i = 0; i < stepsBox.getChildCount(); i++) {
                        View row = stepsBox.getChildAt(i);
                        if (!(row instanceof LinearLayout)) continue;
                        String action = ((android.widget.EditText) row.findViewWithTag("action")).getText().toString().trim();
                        String arg = ((android.widget.EditText) row.findViewWithTag("arg")).getText().toString().trim();
                        String label = ((android.widget.EditText) row.findViewWithTag("label")).getText().toString().trim();
                        String type = ((android.widget.EditText) row.findViewWithTag("type")).getText().toString().trim();
                        String wait = ((android.widget.EditText) row.findViewWithTag("wait")).getText().toString().trim();
                        if (action.isEmpty() && type.isEmpty()) continue;
                        JSONObject s = new JSONObject();
                        try {
                            s.put("action", action); s.put("arg", arg); s.put("label", label); s.put("type", type);
                            long ms = 300L; try { ms = Long.parseLong(wait); } catch (Throwable ignored2) {}
                            s.put("wait_ms", ms);
                        } catch (Throwable ignored2) {}
                        out.put(s);
                    }
                    ru.queuejw.lumetro.web.TaskReplayStore.getInstance(WebConsoleActivity.this)
                            .updateSteps(finalId, out.toString());
                    executeReplayFlow(out.toString(), tr.getTitle());
                })
                .setNegativeButton("取消", null));
    }

    /** v6.8: 快捷任务专属微调——直接编辑快捷自身烘焙的步骤（删步骤/改等待/排序/一键加速）。
     *  保存后重新烘焙 SC1 写回 binding，不依赖归档库；旧纯 id 收藏回退写归档库。纯本地零 token。 */
    private void showShortcutTune(final String key, final boolean free) {
        ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings kb =
                ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Companion.getInstance(this);
        final String value;
        if (free) {
            ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding found = null;
            for (ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding b : kb.listFree()) {
                if (key.equals(b.getId())) { found = b; break; }
            }
            if (found == null) { ru.queuejw.lumetro.utils.FloatToast.show(this, "快捷已不存在", Toast.LENGTH_SHORT); return; }
            value = found.getValue();
        } else {
            value = kb.getBinding(key).getValue();
        }
        // 解包步骤：优先自包含 value（v6.7.9+），回退归档库（旧纯 id 收藏）
        ru.queuejw.lumetro.web.TaskReplayStore.TaskReplay baked =
                ru.queuejw.lumetro.web.TaskReplayStore.unpackShortcut(value);
        String stepsJson;
        if (baked != null) {
            stepsJson = baked.getStepsJson();
        } else {
            ru.queuejw.lumetro.web.TaskReplayStore.TaskReplay tr =
                    ru.queuejw.lumetro.web.TaskReplayStore.getInstance(this).get(value);
            if (tr == null) { ru.queuejw.lumetro.utils.FloatToast.show(this, "任务数据不存在，无法微调", Toast.LENGTH_SHORT); return; }
            stepsJson = tr.getStepsJson();
        }

        final ScrollView sv = new ScrollView(this);
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        box.setPadding(pad, pad, pad, pad);

        TextView hint = new TextView(this);
        hint.setText("⚡ 快捷任务微调 · 纯本地零 token\n"
                + "• 「wait」步骤的「参数」就是等待毫秒，改小或删掉该步即可加速\n"
                + "• ✕ 删掉不必要的步骤　↑↓ 调整顺序\n"
                + "• ⚙ 高级：识别期望(执行前OCR校验)/失败策略(stop或retry:N)/步内参数\n"
                + "• 保存后点此快捷即按新流程执行（不再依赖归档记录）");
        hint.setTextColor(0xFF4A7DFF);
        hint.setTextSize(12f);
        hint.setPadding(0, 0, 0, dp(8));
        box.addView(hint);

        final LinearLayout stepsBox = new LinearLayout(this);
        stepsBox.setOrientation(LinearLayout.VERTICAL);
        box.addView(stepsBox);

        TextView halveBtn = new TextView(this);
        halveBtn.setText("⏩ 一键：所有等待时间减半");
        halveBtn.setTextColor(0xFF00C853);
        halveBtn.setTextSize(14f);
        halveBtn.setPadding(dp(10), dp(10), dp(10), dp(10));
        halveBtn.setOnClickListener(v -> {
            int n = 0;
            for (int i = 0; i < stepsBox.getChildCount(); i++) {
                View rv = stepsBox.getChildAt(i);
                if (!(rv instanceof LinearLayout) || !Boolean.TRUE.equals(rv.getTag())) continue;
                android.widget.EditText a = rv.findViewWithTag("t_action");
                android.widget.EditText g = rv.findViewWithTag("t_arg");
                if (a == null || g == null || !"wait".equals(a.getText().toString().trim())) continue;
                long ms = parseWaitMs(g.getText().toString());
                if (ms > 0) { g.setText(String.valueOf(Math.max(50L, ms / 2))); n++; }
            }
            ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "已将 " + n + " 个等待步骤减半", Toast.LENGTH_SHORT);
        });
        box.addView(halveBtn);

        TextView addBtn = new TextView(this);
        addBtn.setText("＋ 添加步骤");
        addBtn.setTextColor(0xFF4A7DFF);
        addBtn.setTextSize(14f);
        addBtn.setPadding(dp(10), dp(12), dp(10), dp(12));
        addBtn.setOnClickListener(v -> addTuneStepRow(stepsBox, null));
        box.addView(addBtn);

        try {
            JSONArray arr = new JSONArray(stepsJson);
            for (int i = 0; i < arr.length(); i++) addTuneStepRow(stepsBox, arr.optJSONObject(i));
        } catch (Throwable ignored) {}

        sv.addView(box);
        showFloatingDialog(new android.app.AlertDialog.Builder(this)
                .setTitle("⚡ 微调流程 · " + (baked != null ? baked.getTitle() : ""))
                .setView(sv)
                .setPositiveButton("保存流程", (d, w) -> {
                    String steps = collectTuneSteps(stepsBox);
                    if (saveShortcutTuneValue(key, free, steps)) {
                        int cnt = 0;
                        try { cnt = new JSONArray(steps).length(); } catch (Throwable ignored) {}
                        ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "已保存 " + cnt + " 步到快捷", Toast.LENGTH_SHORT);
                    }
                })
                .setNeutralButton("▶ 保存并执行", (d, w) -> {
                    String steps = collectTuneSteps(stepsBox);
                    if (saveShortcutTuneValue(key, free, steps)) executeReplayFlow(steps, baked != null ? baked.getTitle() : "微调流程");
                })
                .setNegativeButton("取消", null));
    }

    /** v6.8: 微调编辑器单行——动作/参数/标签可编辑 + ↑↓ 排序 + ✕ 删除。wait 步骤参数=毫秒。 */
    private void addTuneStepRow(final LinearLayout container, JSONObject step) {
        final LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setBackgroundColor(0xFF1E1E20);
        row.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(8));
        row.setLayoutParams(lp);
        row.setTag(Boolean.TRUE);

        String a = "", g = "", l = "";
        if (step != null) {
            a = step.optString("action", "");
            g = step.optString("arg", "");
            l = step.optString("label", "");
            // 兼容录制数据：action=wait 但等待值在 wait_ms，arg 可能是 "1500ms"
            if ("wait".equals(a)) {
                long wms = step.optLong("wait_ms", 0);
                if (wms <= 0) wms = parseWaitMs(g);
                g = String.valueOf(Math.max(0L, wms));
            }
        }
        String[][] fields = {
                {"t_action", "动作(wait=等待)", a},
                {"t_arg", "参数(wait时为毫秒)", g},
                {"t_label", "标签(显示名)", l}
        };
        for (String[] f : fields) {
            android.widget.EditText et = new android.widget.EditText(this);
            et.setTag(f[0]);
            et.setHint(f[1]);
            et.setText(f[2]);
            et.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
            et.setTextColor(0xFFE8E8EC);
            et.setHintTextColor(0xFF9A9AA2);
            et.setSingleLine(true);
            row.addView(et, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        // v6.9 L3 高级字段：识别期望/失败策略/步内参数，默认折叠，留空不写入 JSON（老格式不变）。
        String ex = "", pol = "", par = "";
        if (step != null) {
            JSONObject eo = step.optJSONObject("expect");
            if (eo != null) ex = eo.optString("text", "");
            String fp = step.optString("fail_policy", "");
            if (!fp.isEmpty() && !"continue".equals(fp)) pol = fp;
            JSONObject po = step.optJSONObject("params");
            if (po != null) {
                StringBuilder sb = new StringBuilder();
                java.util.Iterator<String> it = po.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if (sb.length() > 0) sb.append(",");
                    sb.append(k).append("=").append(po.optString(k, ""));
                }
                par = sb.toString();
            }
        }
        final LinearLayout advBox = new LinearLayout(this);
        advBox.setOrientation(LinearLayout.VERTICAL);
        advBox.setVisibility(View.GONE);
        String[][] advFields = {
                {"t_expect", "识别期望(执行前OCR校验,留空跳过)", ex},
                {"t_policy", "失败策略(stop/retry:2,默认continue)", pol},
                {"t_params", "步内参数(k=v,k2=v2,供{v}替换)", par}
        };
        for (String[] f : advFields) {
            android.widget.EditText et = new android.widget.EditText(this);
            et.setTag(f[0]);
            et.setHint(f[1]);
            et.setText(f[2]);
            et.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12);
            et.setTextColor(0xFFB0B0B8);
            et.setHintTextColor(0xFF7A7A82);
            et.setSingleLine(true);
            advBox.addView(et, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        row.addView(advBox);
        TextView advToggle = new TextView(this);
        advToggle.setText("⚙ 高级(识别/策略/参数)");
        advToggle.setTextColor(0xFF8A90A0);
        advToggle.setTextSize(11f);
        advToggle.setPadding(0, dp(2), 0, dp(4));
        advToggle.setOnClickListener(v -> advBox.setVisibility(
                advBox.getVisibility() == View.GONE ? View.VISIBLE : View.GONE));
        row.addView(advToggle);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        String[][] bs = {{"↑", "上移"}, {"↓", "下移"}, {"✕ 删此步", "删除"}};
        for (String[] b : bs) {
            TextView tv = new TextView(this);
            tv.setText(b[0]);
            tv.setTextColor("删除".equals(b[1]) ? 0xFFFF6B6B : 0xFF4A7DFF);
            tv.setTextSize(12f);
            tv.setPadding(dp(12), dp(8), dp(12), dp(8));
            tv.setOnClickListener(v -> {
                if ("上移".equals(b[1])) {
                    int idx = container.indexOfChild(row);
                    if (idx > 0) { container.removeView(row); container.addView(row, idx - 1); }
                } else if ("下移".equals(b[1])) {
                    int idx = container.indexOfChild(row);
                    if (idx >= 0 && idx < container.getChildCount() - 1) { container.removeView(row); container.addView(row, idx + 1); }
                } else {
                    container.removeView(row);
                }
            });
            btns.addView(tv);
        }
        row.addView(btns);
        container.addView(row);
    }

    /** v6.8: 从微调列表收集步骤 JSON；wait 步骤统一规整 action/type/arg/wait_ms 四字段。 */
    private String collectTuneSteps(LinearLayout stepsBox) {
        JSONArray out = new JSONArray();
        for (int i = 0; i < stepsBox.getChildCount(); i++) {
            View rv = stepsBox.getChildAt(i);
            if (!(rv instanceof LinearLayout) || !Boolean.TRUE.equals(rv.getTag())) continue;
            android.widget.EditText ae = rv.findViewWithTag("t_action");
            android.widget.EditText ge = rv.findViewWithTag("t_arg");
            android.widget.EditText le = rv.findViewWithTag("t_label");
            if (ae == null || ge == null || le == null) continue;
            String action = ae.getText().toString().trim();
            String arg = ge.getText().toString().trim();
            String label = le.getText().toString().trim();
            if (action.isEmpty() && arg.isEmpty() && label.isEmpty()) continue;
            JSONObject s = new JSONObject();
            try {
                s.put("action", action);
                s.put("label", label);
                if ("wait".equals(action)) {
                    long ms = parseWaitMs(arg);
                    s.put("arg", String.valueOf(ms));
                    s.put("type", "wait");
                    s.put("wait_ms", ms);
                } else {
                    s.put("arg", arg);
                    s.put("type", "");
                    s.put("wait_ms", 0);
                }
                // v6.9 L3 高级字段：仅非空时写入，老步骤 JSON 结构零变化。
                android.widget.EditText xe = rv.findViewWithTag("t_expect");
                android.widget.EditText pe = rv.findViewWithTag("t_policy");
                android.widget.EditText pa = rv.findViewWithTag("t_params");
                if (xe != null && !xe.getText().toString().trim().isEmpty()) {
                    JSONObject ex = new JSONObject();
                    ex.put("text", xe.getText().toString().trim());
                    ex.put("mode", "contains");
                    ex.put("on_fail", "skip");
                    s.put("expect", ex);
                }
                if (pe != null && !pe.getText().toString().trim().isEmpty()) {
                    s.put("fail_policy", pe.getText().toString().trim());
                }
                if (pa != null && !pa.getText().toString().trim().isEmpty()) {
                    JSONObject po = new JSONObject();
                    for (String kv : pa.getText().toString().split(",")) {
                        int eq = kv.indexOf('=');
                        if (eq > 0) po.put(kv.substring(0, eq).trim(), kv.substring(eq + 1).trim());
                    }
                    if (po.length() > 0) s.put("params", po);
                }
            } catch (Throwable ignored) {}
            out.put(s);
        }
        return out.toString();
    }

    /** v6.8: 解析等待毫秒——兼容 "1500"、"1500ms"、非数字归零。 */
    private long parseWaitMs(String raw) {
        if (raw == null) return 0L;
        String s = raw.trim().replace("ms", "").replace("MS", "").trim();
        try { return Math.max(0L, Long.parseLong(s)); } catch (Throwable t) { return 0L; }
    }

    /** v6.8: 把微调后的步骤写回快捷自身 value（重新烘焙 SC1）；旧纯 id 回退写归档库。 */
    private boolean saveShortcutTuneValue(String key, boolean free, String stepsJson) {
        try {
            ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings kb =
                    ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Companion.getInstance(this);
            if (free) {
                for (ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding b : kb.listFree()) {
                    if (!key.equals(b.getId())) continue;
                    String nv = ru.queuejw.lumetro.web.TaskReplayStore.repackSteps(b.getValue(), stepsJson);
                    if (nv != null) {
                        kb.updateFree(key, new ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding(
                                ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.AI_TASK,
                                nv, b.getLabel(), b.getId()));
                    } else {
                        ru.queuejw.lumetro.web.TaskReplayStore.getInstance(this)
                                .updateSteps(ru.queuejw.lumetro.web.TaskReplayStore.shortcutId(b.getValue()), stepsJson);
                    }
                    break;
                }
            } else {
                ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding b = kb.getBinding(key);
                String nv = ru.queuejw.lumetro.web.TaskReplayStore.repackSteps(b.getValue(), stepsJson);
                if (nv != null) {
                    kb.setBinding(key, new ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding(
                            ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.AI_TASK,
                            nv, b.getLabel(), b.getId()));
                } else {
                    ru.queuejw.lumetro.web.TaskReplayStore.getInstance(this)
                            .updateSteps(ru.queuejw.lumetro.web.TaskReplayStore.shortcutId(b.getValue()), stepsJson);
                }
            }
            if (searchPanel != null) searchPanel.renderShortcuts();
            return true;
        } catch (Throwable t) {
            ru.queuejw.lumetro.utils.FloatToast.show(this, "保存失败：" + t.getMessage(), Toast.LENGTH_SHORT);
            return false;
        }
    }

    /** v5.3: 手机控制历史面板——重命名归档任务（原生输入框，回调写库）。 */
    private void showArchiveRename(final String id, String current) {
        final android.widget.EditText et = new android.widget.EditText(this);
        et.setText(current == null ? "" : current);
        et.setSelection(et.getText().length());
        et.setSingleLine(true);
        et.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15);
        showFloatingDialog(new android.app.AlertDialog.Builder(this)
                .setTitle("重命名历史任务")
                .setView(et)
                .setPositiveButton("确定", (d, w) -> {
                    String v = et.getText().toString().trim();
                    if (v.isEmpty()) return;
                    try {
                        TaskReplayStore.getInstance(WebConsoleActivity.this).rename(id, v);
                        ru.queuejw.lumetro.utils.FloatToast.show(WebConsoleActivity.this, "已重命名", Toast.LENGTH_SHORT);
                        // 通知前端历史面板刷新（同步桥会重新读取库）
                        if (slotWebs[2] != null) slotWebs[2].evaluateJavascript(
                                "window.__cxHistoryDirty && window.__cxHistoryDirty()", null);
                    } catch (Throwable t) { logD("WebConsole", "showArchiveRename failed: " + t.getMessage()); }
                })
                .setNegativeButton("取消", null));
    }

    /** v5.2: 流程审查的单行——5 个输入框（动作/参数/标签/类型/等待ms）+ 删除本行。 */
    private void addReviewStepRow(final LinearLayout container, JSONObject step) {
        final LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setBackgroundColor(0xFF1E1E20);
        row.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(8));
        row.setLayoutParams(lp);
        String a = "", g = "", l = "", t = "", w = "300";
        if (step != null) {
            a = step.optString("action", ""); g = step.optString("arg", "");
            l = step.optString("label", ""); t = step.optString("type", "");
            long wms = step.optLong("wait_ms", 300); w = String.valueOf(wms);
        }
        String[][] fields = {
                {"action", "动作(如 openapp)", a}, {"arg", "参数(如包名/URL)", g},
                {"label", "标签(显示名)", l}, {"type", "类型(wait 可留空)", t},
                {"wait", "等待ms(wait步)", w}
        };
        for (String[] f : fields) {
            android.widget.EditText et = new android.widget.EditText(this);
            et.setTag(f[0]);
            et.setHint(f[1]);
            et.setText(f[2]);
            et.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
            et.setTextColor(0xFFE8E8EC);
            et.setHintTextColor(0xFF9A9AA2);
            et.setSingleLine(true);
            row.addView(et, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        TextView rm = new TextView(this);
        rm.setText("✕ 删除此步");
        rm.setTextColor(0xFFFF6B6B);
        rm.setTextSize(12f);
        rm.setPadding(0, dp(6), 0, 0);
        rm.setOnClickListener(v -> container.removeView(row));
        row.addView(rm);
        container.addView(row);
    }

    /**
     * v4.2: 经槽2 WebView 的同源 api() 拉取收藏/历史/快捷指令数据，回传原生面板。
     * 原生 HTTP 无凭证会被 401，必须借 WebView 已鉴权的 api()。
     */
    private void fetchPanelData() {
        WebView w = slotWebs[2];
        if (w == null) return;
        String js = "(function(){try{if(typeof api!=='function')return;"
                + "Promise.all(["
                + "  api('GET','/api/config'),"
                + "  api('GET','/api/sessions'),"
                + "  api('GET','/api/skills')"
                + "]).then(function(R){"
                + "  try{CXNative.panelFavorites(JSON.stringify((R[0]&&R[0].config&&R[0].config.favorites)||[]));}catch(e){}"
                + "  try{CXNative.panelHistory(JSON.stringify((R[1]&&R[1].sessions)||[]));}catch(e){}"
                + "  try{CXNative.panelShortcuts(JSON.stringify((R[2]&&R[2].skills)||[]));}catch(e){}"
                + "}).catch(function(e){});"
                + "}catch(e){}})()";
        try { w.evaluateJavascript(js, null); } catch (Throwable ignored) {}
    }

    /** v4.2: 把复用任务文本注入槽2 WebView 的 #prompt（不自动发送，用户确认后回车）。 */
    private void injectPromptText(String text) {
        WebView w = slotWebs[2];
        if (w == null) return;
        String js = "(function(){try{var e=document.getElementById('prompt');"
                + "if(!e)return false;"
                + "e.value=" + JSONObject.quote(text == null ? "" : text) + ";"
                + "e.dispatchEvent(new Event('input',{bubbles:true}));"
                + "e.focus();e.setSelectionRange(e.value.length,e.value.length);"
                + "return true;}catch(e){return false;}})()";
        try {
            w.evaluateJavascript(js, value -> {
                if ("true".equals(value)) showKeyboardFor(w);
            });
        } catch (Throwable ignored) {}
    }

    /** v4.2: 执行快捷指令模块——借槽2 WebView api() 调 /api/skills/test live（零 token）。 */
    private void runShortcutViaWeb(JSONObject skill) {
        WebView w = slotWebs[2];
        if (w == null || skill == null) return;
        String skillJson = skill.toString();
        String js = "(function(){try{if(typeof api!=='function')return;"
                + "var sk=" + skillJson + ";"
                + "try{if(typeof toast==='function')toast('执行快捷指令：'+(sk.name||''));}catch(e){}"
                + "api('POST','/api/skills/test',{skill:sk,live:true,params:{}})"
                + "  .then(function(r){try{if(typeof toast==='function')toast('快捷指令已执行');}catch(e){}}) "
                + "  .catch(function(e){try{if(typeof toast==='function')toast('执行失败：'+(e&&e.message||e));}catch(e){}});"
                + "}catch(e){}})()";
        try { w.evaluateJavascript(js, null); } catch (Throwable ignored) {}
        logD("WebConsole", "runShortcutViaWeb dispatched");
    }

    /**
     * v4.2: 离开 AI 窗时，槽2（手机控制）只清对话内容、保留会话——用 /api/sessions/clear。
     * 槽0 已是原生面板无会话，不再处理。sid 与 localStorage 都保留，下次进入复用同一会话。
     * 这样满足"只销毁对话内容，而不是重建整个会话"。用任一已加载 WebView 调同源 api。
     */
    private void destroyEphemeralSessions() {
        WebView ctx = slotWebs[1] != null ? slotWebs[1] : null;
        if (ctx == null) for (WebView w : slotWebs) { if (w != null) { ctx = w; break; } }
        if (ctx == null) return;
        StringBuilder ids = new StringBuilder();
        for (int i = 0; i < SLOT_COUNT; i++) {
            // v4.2: 仅槽2 需要在离开时清对话内容；不置空 slotSids、不删 localStorage。
            if (i != 2) continue;
            String sid = slotSids[i];
            if (sid != null && !sid.isEmpty()) {
                if (ids.length() > 0) ids.append(',');
                ids.append(JSONObject.quote(sid));
            }
        }
        if (ids.length() > 0) {
            final String listJs = "[" + ids.toString() + "]";
            String js = "(function(){try{if(typeof api!=='function')return;"
                    + "var L=" + listJs + ";"
                    + "for(var i=0;i<L.length;i++){"
                    + "  try{api('POST','/api/sessions/clear',{id:L[i]});}catch(e){}"
                    + "}"
                    + "}catch(e){}})()";
            try { ctx.evaluateJavascript(js, null); } catch (Throwable ignored) {}
            logD("WebConsole", "clearSlot2Conversation (session kept) " + listJs);
        }
        // v7.43: 新闻「✦ 问 AI」一次性会话——离开 AI 窗即删除，不留历史。
        final String ask = newsAskSid;
        newsAskSid = null;
        if (ask != null && !ask.isEmpty()) {
            String delJs = "(function(){try{if(typeof api!=='function')return;"
                    + "api('POST','/api/sessions/delete',{id:" + JSONObject.quote(ask) + "});"
                    + "}catch(e){}})()";
            try { ctx.evaluateJavascript(delJs, null); } catch (Throwable ignored) {}
            logD("WebConsole", "deleteNewsAskSession " + ask);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // v7.16: 「多余的类空白主页」根治——浮层模式的透明空壳 Activity 一旦被系统
        // 带回前台（最近任务 / 显式 MAIN intent / 设置页返回），就会挡住真正的
        // MainActivity 空白主页且吃掉主页手势；这里无条件让它退回后台，只保留
        // 独立 2038 浮层窗口在前台。EXTRA_OPEN_CONSOLE 全屏控制台分支不受影响。
        boolean openConsole = getIntent() != null
                && getIntent().getBooleanExtra(EXTRA_OPEN_CONSOLE, false);
        try {
            if (aiFloatShown && !openConsole) {
                ui.post(this::enterFloatMode);
                ui.post(this::applyFloatAppearance);
            }
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onPause() {
        super.onPause();
        // v6.93 浮层模式：Activity 退后台是常态（浮层仍在前台显示），
        // 此时清空会破坏正在进行的对话。清理交给浮层真正收起时处理。
        if (aiFloatShown) return;
        // v3.2.36: 离开 AI 窗（点应用切走 / 锁屏 / 返回）时清掉输入框里残留的
        // 拼音匹配字母，避免下次呼出时输入框里已有旧内容。纯对话内容不受影响。
        clearPromptMatchToken();
        // v4.7: 本机搜索不在前台→清空输入框。
        clearSearchWhenBackground();
        // v4.2: 槽2（手机控制）离开时只清对话内容、保留会话（clear 而非 delete）。
        destroyEphemeralSessions();
    }

    @Override
    public void finish() {
        super.finish();
        // v3.2.29: 淡出过渡，与.onCreate 淡入对称，返回时不"啪"地消失。
        try { overridePendingTransition(R.anim.ai_fade_in, R.anim.ai_fade_out); } catch (Throwable ignored) {}
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (sInstance.get() == this) sInstance.clear();   // v6.97
        // v6.93: 撤掉系统浮层，避免 Activity 销毁后浮层泄漏
        // v6.98: 停掉键盘轮询，避免 Activity 销毁后 Runnable 持有引用继续跑
        if (aiImePollRunnable != null) {
            ui.removeCallbacks(aiImePollRunnable);
            aiImePollRunnable = null;
        }
        if (aiFloatShown && aiWm != null && aiFloatRoot != null) {
            try {
                if (aiImeLayoutListener != null) {
                    aiFloatRoot.getViewTreeObserver().removeOnGlobalLayoutListener(aiImeLayoutListener);
                    aiImeLayoutListener = null;
                }
                if (aiBlurEnabledListener != null) {
                    try { aiWm.removeCrossWindowBlurEnabledListener(aiBlurEnabledListener); } catch (Throwable ignored) {}
                    aiBlurEnabledListener = null;
                    aiBlurListenerInstalled = false;
                }
                if (aiBlurView != null) aiWm.removeView(aiBlurView);
                aiWm.removeView(aiFloatRoot);
            } catch (Throwable ignored) {}
            aiFloatShown = false;
        }
        // v7.55: 注销全局显示旋转监听
        if (aiDisplayListener != null) {
            try {
                android.hardware.display.DisplayManager dmgr =
                        (android.hardware.display.DisplayManager) getApplicationContext()
                                .getSystemService(DISPLAY_SERVICE);
                if (dmgr != null) dmgr.unregisterDisplayListener(aiDisplayListener);
            } catch (Throwable ignored) {}
            aiDisplayListener = null;
        }
        // v6.21: 解除日志 sink，避免持有本 Activity 引用；tail 仍在 BackendService
        // 内保留，下次进控制台 setLogSink 会回放，日志不丢。
        try { BackendService.setLogSink(null); } catch (Throwable ignored) {}
        // 从浮层跳进来前工作台曾被挂起；v3.2.30 起 AI 栏不再挂起工作台（保持常驻），
        // 但设置页等旧入口仍可能挂起，这里保留恢复以兼容，幂等无副作用。
        try {
            ru.queuejw.lumetro.components.freeform.WorkbenchManager.restoreWorkbenchAfterActivity();
        } catch (Throwable ignored) {}
        // v8.42 P1-1: 彻底销毁 3+ 个槽 WebView，避免 Chromium 渲染进程与 JS 堆泄漏。
        ui.removeCallbacksAndMessages(null);
        if (slotWebs != null) {
            for (int i = 0; i < slotWebs.length; i++) {
                WebView wv = slotWebs[i];
                if (wv == null) continue;
                try {
                    wv.removeJavascriptInterface("CXNative");
                    wv.removeJavascriptInterface("CXPhoneBridge");
                    wv.stopLoading();
                    wv.clearHistory();
                    wv.destroy();
                    android.view.ViewParent p = wv.getParent();
                    if (p instanceof android.view.ViewGroup) ((android.view.ViewGroup) p).removeView(wv);
                } catch (Throwable ignored) {}
                slotWebs[i] = null;
            }
        }
        web = null;
        jsBridgeAttached.clear();
    }

    /**
     * v6.97: 工作台呼出浮层的入口——只重挂浮层+复位槽0，绝不启动 Activity 到前台、
     * 绝不 moveTaskToBack。这样前台应用（微信/桌面等）保持不动，浮层盖在其上。
     * 若 Activity 实例还没创建（冷启动场景）则返回 false，由调用方走一次 startActivity。
     * @return true=已就地呼出；false=需要调用方 startActivity 冷启动
     */
    public static boolean summonFloat(int slot) {
        WebConsoleActivity a = sInstance.get();
        if (a == null || a.isFinishing() || a.isDestroyed()) return false;
        try {
            a.ensureAiFloatShown();
            a.applyFloatingWindow();
            final int target = (slot >= 0 && slot < SLOT_COUNT) ? slot : 0;
            a.ui.post(() -> {
                try {
                    if (a.activeSlot != target) a.switchSlot(target);
                    if (target == 0 && a.searchPanel != null) {
                        a.searchPanel.restoreTab();
                        a.searchPanel.clearInput();
                        // v7.00: 浮层已存在时再次点搜索→复位后必须无条件重新聚焦光标并弹键盘，
                        // 否则键盘不弹→检测不到 kb→底边不上抬（用户实测）。去掉 v6.99 的
                        // showingConsole 门槛；带重试的强制聚焦确保窗口焦点稳定后仍成功。
                        final EditText e = a.searchPanel.input();
                        a.ui.postDelayed(() -> {
                            if (a.aiFloatShown) a.focusAndForceImeFloat(e, 0);
                            else a.focusActiveSlotInput();
                        }, 140);
                    }
                    a.revealWeb();
                    logD(TAG_AI_FLOAT, "summonFloat(slot=" + target + ") done, no task touch");
                } catch (Throwable t) {
                    logD(TAG_AI_FLOAT, "summonFloat inner err=" + t);
                }
            });
            return true;
        } catch (Throwable t) {
            logD(TAG_AI_FLOAT, "summonFloat err=" + t);
            return false;
        }
    }

    /** v8.49: 横屏工作台显示时同步呼出左半屏 AI 窗（已显示则空操作）。 */
    public static void ensureFloatShown() {
        WebConsoleActivity a = sInstance.get();
        if (a == null) return;
        try { a.ensureAiFloatShown(); } catch (Throwable t) { logD(TAG_AI_FLOAT, "ensureFloatShown err=" + t); }
    }

    /** v6.97: Home 键收起浮层——只 removeView，不触碰任何 task / 前台应用。 */
    public static void collapseFloat() {
        WebConsoleActivity a = sInstance.get();
        if (a == null) return;
        try { a.collapseAiFloat(); } catch (Throwable t) { logD(TAG_AI_FLOAT, "collapseFloat err=" + t); }
    }

    /** v7.00: 供无障碍服务判断浮层是否在显示——只在浮层存在时才针对性处理返回/音量键。 */
    public static boolean isFloatShown() {
        WebConsoleActivity a = sInstance.get();
        return a != null && a.aiFloatShown;
    }

    /** v7.10: 浮层内长按菜单/文本选择菜单是否正开着——期间放行返回键与点窗外，
     *  让菜单自己关掉，而不是把整个 AI 浮层连带收起。 */
    public static boolean isFloatAttachedMenuActive() {
        try {
            ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService svc =
                    ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService.getInstance();
            return svc != null && svc.isFloatAttachedMenuActive();
        } catch (Throwable t) { return false; }
    }

    /** v7.04: 仅在浮层显示时收起，绝不触发 moveTaskToBack（供手机控制/新浮窗等动作调用）。 */
    public static void collapseFloatIfShown() {
        WebConsoleActivity a = sInstance.get();
        if (a == null || !a.aiFloatShown) return;
        try { a.collapseAiFloat(); } catch (Throwable t) { logD(TAG_AI_FLOAT, "collapseFloatIfShown err=" + t); }
    }

    /** v7.11: 浮层返回键统一入口（浮层根容器 / Activity / 无障碍服务三处共用，350ms 去重）。
     *  优先级：原生次级层（抽屉/非默认 tab/历史折叠）→ WebView 次级页面与模态 → WebView 历史 → 收浮层。 */
    public static void handleFloatBack() {
        WebConsoleActivity a = sInstance.get();
        if (a == null || !a.aiFloatShown) return;
        long now = System.currentTimeMillis();
        if (now - sLastFloatBackAt < 350L) return;
        sLastFloatBackAt = now;
        try { a.handleFloatBackInternal(); }
        catch (Throwable t) { logD(TAG_AI_FLOAT, "handleFloatBack err=" + t); }
    }

    private void handleFloatBackInternal() {
        // 0) 新闻内嵌阅读器优先消费返回键（网页回退 / 关闭阅读器），不收 AI 浮层
        if (NewsArticleReader.onBack()) {
            logD(TAG_AI_FLOAT, "back consumed by news reader");
            return;
        }
        // 1) 原生面板次级层（抽屉 / 非「快捷」tab / 展开的历史区）逐级返回
        if (searchPanel != null && searchPanel.onBack()) {
            logD(TAG_AI_FLOAT, "back consumed by native panel");
            return;
        }
        // 2) 当前可见的 WebView 次级页面/模态层
        WebView active = null;
        if (web != null && web.getVisibility() == android.view.View.VISIBLE) active = web;
        if (active == null) {
            for (WebView w : slotWebs) {
                if (w != null && w.getVisibility() == android.view.View.VISIBLE) { active = w; break; }
            }
        }
        if (active == null) {
            logD(TAG_AI_FLOAT, "back -> collapse (no active web)");
            collapseAiFloat();
            return;
        }
        final WebView target = active;
        final boolean[] done = {false};
        Runnable doCollapse = () -> {
            if (!aiFloatShown) return;
            try {
                if (target.canGoBack()) { target.goBack(); logD(TAG_AI_FLOAT, "back -> web.goBack"); }
                else { logD(TAG_AI_FLOAT, "back -> collapse (no secondary layer)"); collapseAiFloat(); }
            } catch (Throwable t) { collapseAiFloat(); }
        };
        Runnable fallback = () -> {
            if (done[0]) return;
            done[0] = true;
            doCollapse.run();
        };
        ui.postDelayed(fallback, 350L);
        String js = "(function(){"
                + "var m=document.querySelector('.modalMask.show');"
                + "if(m){var x=m.querySelector('[data-close],.modalHead .iconBtn,#bxCfgX,.modal-head .iconBtn');"
                + "if(x){x.click();}else{m.classList.remove('show');}"
                + "document.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape',code:'Escape',bubbles:true}));return 'closed';}"
                + "var s=document.getElementById('searchOverlay');"
                + "if(s&&s.classList.contains('show')){s.classList.remove('show');return 'closed';}"
                + "var sp=document.querySelector('.searchPanel.show');"
                + "if(sp){sp.classList.remove('show');return 'closed';}"
                + "return 'none';})();";
        try {
            target.evaluateJavascript(js, value -> {
                ui.removeCallbacks(fallback);
                if (done[0]) return;
                done[0] = true;
                String r = value == null ? "" : value.replace("\"", "");
                if ("closed".equals(r)) {
                    logD(TAG_AI_FLOAT, "back consumed by web secondary layer");
                } else {
                    doCollapse.run();
                }
            });
        } catch (Throwable t) {
            ui.removeCallbacks(fallback);
            if (!done[0]) { done[0] = true; collapseAiFloat(); }
        }
    }


    @Override
    public void onBackPressed() {
        // v7.10: 浮层内长按菜单开着时放行，让菜单先关闭
        if (isFloatAttachedMenuActive()) {
            super.onBackPressed();
            return;
        }
        // v7.11: 浮层返回键先消费窗内次级层，无次级层才收浮层
        if (aiFloatShown) {
            handleFloatBack();
            return;
        }
        // 控制台可见时：返回先回对话（WebView 已加载过），否则退出。
        if (showingConsole) {
            if (web != null && web.getUrl() != null && !web.getUrl().equals("about:blank")) {
                showWeb();
            } else {
                super.onBackPressed();
            }
            return;
        }
        if (web != null && web.canGoBack()) web.goBack();
        else {
            // v6.94: 浮层模式按返回只收浮层，不 moveTaskToBack——否则会把下方
            // 「启动器设置」等同 task 界面一起退后台（与点浮层外部语义一致）。
            if (aiFloatShown) {
                collapseAiFloat();
                return;
            }
            // v6.7.1: 本 Activity 现为默认 HOME（主页）。主页按返回键不得 finish 自己，
            // 否则桌面销毁、下次按 HOME 重新走 onCreate 重载后端+WebView（慢且闪）。
            // 退到后台即可：保留后端服务/会话/四槽状态，再按 HOME 秒回。
            // 从设置页 EXTRA_OPEN_CONSOLE 临时进来看控制台的场景仍走上面的 finish 分支。
            try { moveTaskToBack(true); } catch (Throwable t) { super.onBackPressed(); }
        }
    }

    void appendLog(String line) {
        logD("WebConsole", line);
        ui.post(() -> {
            if (consoleLog == null || line == null) return;
            consoleLog.append(line + "\n");
            android.text.Editable text = consoleLog.getEditableText();
            int cut = text.length() - 60000;
            if (cut > 0) text.delete(0, cut);
        });
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // v7.50: 横竖屏切换后重算半屏布局（横屏左半屏 AI 窗 + 右半屏顶部工作台/下部九键）
        try {
            if (aiFloatShown) {
                applyFloatingWindow();
                // v7.54: 旋转瞬间 Display/根窗尺寸可能尚未刷新，延迟一拍重算保证切回竖屏几何正确
                if (aiFloatRoot != null) {
                    aiFloatRoot.postDelayed(() -> {
                        if (!aiFloatShown) return;
                        try { applyFloatingWindow(); } catch (Throwable ignored) {}
                        clampPanelToSafeTop();
                    }, 150);
                }
            }
        } catch (Throwable ignored) {}
        try {
            ru.queuejw.lumetro.components.freeform.WorkbenchManager.Companion.getInstance()
                    .refreshWorkbenchAppearance();
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        pendingPrefill = intent.getStringExtra(EXTRA_PREFILL);
        prefillAutoSend = !intent.getBooleanExtra(EXTRA_PREFILL_ONLY, false);
        // v6.93: 重新呼出时若浮层已被点外收起，先重挂浮层，再重算参数
        ensureAiFloatShown();
        applyFloatingWindow();
        handleIntent(intent);
        // v4.3: 默认槽0（本机搜索）——prefill（工作台拼音/应用 token）导入原生搜索框，
        // 触发本地应用匹配映射；不再切到 AI对话槽，尊重"始终默认本地搜索"。
        if (pendingPrefill != null && activeSlot == 0 && searchPanel != null) {
            searchPanel.setQuery(pendingPrefill);
            pendingPrefill = null;
            focusActiveSlotInput();
        } else {
            if (pendingPrefill != null && web != null) injectPrefill(web, 0);
            if (web != null && !showingConsole) {
                // v4.1: 槽绑定/九键 hook 已在各自 WebView 的 onPageFinished 注入，无需重复。
                injectNativeShortcuts(web, 0);
                injectAutoSpeakHook(web, 0);
                injectReadAloudButtons(web, 0);
                updateSlotUi(activeSlot);
                revealWeb();
                focusPromptAndShowKeyboard(0);
            }
        }
        // v7.16: 显式 MAIN intent 重新拉起本 singleTask 实例时，空壳窗口会短暂回到前台
        // 形成「和空白主页一样的页面」；立刻退回后台，只让独立浮层留在前台。
        if (aiFloatShown && !showingConsole
                && !intent.getBooleanExtra(EXTRA_OPEN_CONSOLE, false)) {
            enterFloatMode();
        }
    }

    /**
     * v6.88: 点 AI 窗外部（桌面区域）自动收起，回空白主页。
     * 依赖 applyFloatingWindow 设置的 FLAG_WATCH_OUTSIDE_TOUCH|FLAG_NOT_TOUCH_MODAL。
     * 键盘是独立 IME 窗口，点键盘不会给本窗发 ACTION_OUTSIDE，故不影响输入。
     * 用 moveTaskToBack 而非 finish：保留后端服务/会话/四槽状态，再呼出秒回。
     */
    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        // v6.93 浮层模式：点面板外由浮层 rootContainer 的 touch 监听处理收起，
        // Activity 窗口已透明且不接收触摸，这里不再重复 ACTION_OUTSIDE 逻辑。
        if (aiFloatShown) return super.dispatchTouchEvent(ev);
        if (ev.getActionMasked() == android.view.MotionEvent.ACTION_OUTSIDE
                && consoleFloatingApplied && consoleTapOutsideHide && !showingConsole) {
            logD("WebConsole", "ACTION_OUTSIDE -> collapse to home");
            try { moveTaskToBack(true); } catch (Throwable t) { finish(); }
            return true;
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // v3.2.31/v4.3: 每次回到 AI 窗都重新聚焦当前活动槽输入并弹键盘。
        if (aiFloatShown) {
            // v6.93 浮层模式：UI 在系统浮层上、Activity 只做逻辑宿主。
            // 重新呼出由 onNewIntent 统一处理焦点；此处只保证浮层在、参数最新。
            if (hasFocus) {
                ensureAiFloatShown();
                applyFloatingWindow();
            }
            // 失焦（Activity 退后台）时不清空会话/输入框——浮层仍在前台显示对话，
            // 清了会破坏正在进行的对话与拼音串。返回 false 分支一律跳过。
            return;
        }
        if (hasFocus && !showingConsole) {
            applyFloatingWindow();
            if (activeSlot == 0) {
                focusActiveSlotInput();
            } else if (web != null && web.getUrl() != null
                    && !"about:blank".equals(web.getUrl())) {
                ui.postDelayed(() -> focusPromptAndShowKeyboard(0), 120);
            }
        } else if (!hasFocus) {
            clearPromptMatchToken();
            clearSearchWhenBackground();
        }
    }

    // v8.42 P0-2: EXTRA_KIND 严格枚举白名单 + canonical path 校验，
    // 杜绝 "../shared_prefs" / ".." 等目录穿越覆盖私有配置与凭据。
    private static final java.util.Set<String> ALLOW_RECEIVE_KINDS =
            new java.util.HashSet<>(java.util.Arrays.asList("put", "upload", "payload", "ocr"));

    private File safePayloadDir(String kind) throws IOException {
        String k = (kind == null || kind.isEmpty()) ? "put" : kind;
        if (!ALLOW_RECEIVE_KINDS.contains(k)) throw new IOException("kind not allowed: " + k);
        File base = getFilesDir().getCanonicalFile();
        File dir = new File(base, "payload/" + k).getCanonicalFile();
        if (!dir.getPath().startsWith(base.getPath() + File.separator)) {
            throw new IOException("path escape: " + k);
        }
        return dir;
    }

    // Trust boundary: a content:// URI is a handle granted by the system for
    // one intent; the file is confined to filesDir/payload/<kind>/<basename>.
    private void handleIntent(Intent intent) {
        if (intent == null) return;
        String kind = intent.getStringExtra(EXTRA_KIND);
        Uri data = intent.getData();
        if (data != null && "content".equals(data.getScheme())) receive(data, kind);
        if (intent.getClipData() != null) {
            for (int i = 0; i < intent.getClipData().getItemCount(); i++) {
                Uri u = intent.getClipData().getItemAt(i).getUri();
                if (u != null && "content".equals(u.getScheme())) receive(u, kind);
            }
        }
        Bundle extras = intent.getExtras();
        if (extras != null) {
            for (String key : extras.keySet()) {
                Object v = extras.get(key);
                if (v instanceof String && ((String) v).startsWith("cxbin:")) {
                    writeInline(key, ((String) v).substring(6));
                }
            }
        }
        // v5.0: 工作台字母匹配命中收藏任务/AI_TASK 快捷 → 切本地搜索槽并离线回放（零 token）。
        final String replayTask = intent.getStringExtra(EXTRA_REPLAY_TASK);
        if (replayTask != null && !replayTask.isEmpty()) {
            intent.removeExtra(EXTRA_REPLAY_TASK);   // 防旋转/重建重复回放
            ui.postDelayed(() -> {
                try {
                    if (activeSlot != 0) switchSlot(0);
                    showTaskReplay(replayTask);
                } catch (Throwable t) {
                    logD("WebConsole", "replay task via intent failed: " + t.getMessage());
                }
            }, 600);
        }
        // v6.63: 工作台主页键前台复用——本机搜索页复位。切到槽0（本机搜索）并清空
        // 上次残留的拼音/筛选 token、聚焦搜索框；用 removeExtra 防旋转/重建重复触发。
        final int gotoSlot = intent.getIntExtra(EXTRA_GOTO_SLOT, -1);
        if (gotoSlot >= 0 && gotoSlot < SLOT_COUNT) {
            intent.removeExtra(EXTRA_GOTO_SLOT);
            ui.postDelayed(() -> {
                try {
                    if (activeSlot != gotoSlot) switchSlot(gotoSlot);
                    if (gotoSlot == 0 && searchPanel != null) {
                        searchPanel.restoreTab();
                        searchPanel.clearInput();
                        // v7.02: 冷启动呼出浮层同样无条件复位搜索页 + 强制聚焦光标弹键盘，
                        // 与就地 summonFloat(0) 语义一致（带重试，防浮层窗口焦点未稳）。
                        final EditText e0 = searchPanel.input();
                        ui.postDelayed(() -> {
                            if (aiFloatShown) focusAndForceImeFloat(e0, 0);
                            else { e0.requestFocus(); showKeyboardFor(e0); }
                        }, 140);
                    }
                    logD("WebConsole", "goto slot via home key -> " + gotoSlot);
                } catch (Throwable t) {
                    logD("WebConsole", "goto slot failed: " + t.getMessage());
                }
            }, 120);
        }
    }

    private void writeInline(String name, String b64) {
        new Thread(() -> {
            try {
                File dst = new File(safePayloadDir("put"), safeName(name));
                dst.getParentFile().mkdirs();
                byte[] b = Base64.decode(b64, Base64.DEFAULT);
                try (OutputStream o = new FileOutputStream(dst)) {
                    o.write(b);
                }
                appendLog("inline " + dst + " " + b.length + "B");
            } catch (Exception ex) {
                appendLog("inline failed: " + ex);
            }
        }).start();
    }

    private void receive(Uri uri, String kind) {
        final String reqKind = kind;
        new Thread(() -> {
            try {
                String name = uri.getLastPathSegment();
                if (uri.getQueryParameter("name") != null) name = uri.getQueryParameter("name");
                File dir = safePayloadDir(reqKind);
                File dst = new File(dir, safeName(name));
                if (!dst.getCanonicalFile().getPath().startsWith(dir.getPath() + File.separator)) {
                    throw new IOException("destination escape");
                }
                dir.mkdirs();
                File tmp = new File(dst.getPath() + ".part");
                long total = 0;
                try (InputStream in = getContentResolver().openInputStream(uri);
                     OutputStream out = new FileOutputStream(tmp)) {
                    if (in == null) throw new IOException("cannot open " + uri);
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        total += n;
                    }
                }
                if (!tmp.renameTo(dst)) throw new IOException("rename failed");
                appendLog("received " + dst + " " + total + "B");
                if (dst.getName().endsWith(".b64")) decodeB64(dst);
            } catch (Exception ex) {
                appendLog("receive failed: " + ex);
            }
        }).start();
    }

    private static void decodeB64(File b64) throws IOException {
        File out = new File(b64.getPath().substring(0, b64.getPath().length() - 4));
        try (InputStream in = new java.io.BufferedInputStream(new java.io.FileInputStream(b64));
             OutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[8192];
            byte[] dec = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                int k = 0;
                for (int i = 0; i < n; i++) {
                    byte c = buf[i];
                    if (c != '\n' && c != '\r' && c != ' ' && c != '\t') dec[k++] = c;
                }
                if (k > 0) os.write(Base64.decode(dec, 0, k, Base64.NO_WRAP));
            }
        }
    }

    private static String safeName(String name) throws IOException {
        if (name == null) throw new IOException("no name");
        name = name.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        if (name.isEmpty() || name.length() > 128 || name.startsWith(".")
                || !name.matches("[A-Za-z0-9._\\-]+")
                || name.equals("..")) throw new IOException("bad name");
        return name;
    }
}
