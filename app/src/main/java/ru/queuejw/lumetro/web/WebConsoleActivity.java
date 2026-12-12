package ru.queuejw.lumetro.web;

import ru.queuejw.lumetro.components.freeform.util.ExternalLogger;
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
    // v131: origins the page has explicitly registered for the embedded box
    // console iframe. Only these (plus our own backend) may navigate in-frame.
    private final Set<String> boxOrigins = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private WebView web;
    private final Handler ui = new Handler(Looper.getMainLooper());

    // v165: 悬浮日志层"点击=紧急刹车"用。同进程静态弱引用持有当前 WebView，
    // 让原生侧能直接 evaluateJavascript("doStop()") —— 走前端已验证可用的
    // 停止链路（带 token+launchKey+cookie），彻底绕开原生 HTTP 无凭证被 401 的问题。
    private static WeakReference<WebView> sLiveWeb = new WeakReference<>(null);

    /** 悬浮层点击时调用：让前端执行 doStop()（停 chat + 取消设备 + 关 SSE + 更新 UI）。 */
    public static void emergencyStop() {
        WebView w = sLiveWeb.get();
        if (w == null) {
            ExternalLogger.INSTANCE.log("EmergencyStop", "no live WebView, fallback to native stopWebJob");
            AiConsoleClient.INSTANCE.stopWebJob(null);
            return;
        }
        try {
            w.post(() -> {
                try {
                    w.evaluateJavascript(
                        "(typeof doStop==='function') ? (doStop(),'doStop-ok') : 'no-doStop'", null);
                    ExternalLogger.INSTANCE.log("EmergencyStop", "evaluateJavascript doStop dispatched");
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

    // Android WebView file chooser. We deliberately cancel WebView's own
    // FileList and stage the picked content under filesDir, then expose it to
    // the page in base64 chunks via CXFileBridge. This works on Android 7+
    // without READ_EXTERNAL_STORAGE and avoids content:// fetch failures.
    private static final int REQ_PICK_FILE = 1001;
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
    private String pendingPrefill = null;
    private boolean prefillAutoSend = true;

    // 整合版：本 Activity 启动内置的 proot 后端（CodexWeb 已并入启动器），
    // 加载 127.0.0.1:8123。若内置后端启动失败，回退到用户配置的外部地址。
    private static final String PREFS_AI = "ai_console";
    private static final String KEY_SERVER = "server_url";
    private static final String KEY_LOCAL_BACKEND = "use_local_backend";
    private static final String DEFAULT_BACKEND = "http://127.0.0.1:8123/";
    private String backendHost = "127.0.0.1";
    private int backendPort = 8123;
    private boolean backendWaitStarted = false;
    private static final int LOCAL_BOOT_MAX_ATTEMPTS = 140; // 70s @ 500ms

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        logD("WebConsole", "onCreate enter");
        pendingPrefill = getIntent().getStringExtra(EXTRA_PREFILL);
        prefillAutoSend = !getIntent().getBooleanExtra(EXTRA_PREFILL_ONLY, false);
        try {
            setContentView(buildUi());
            logD("WebConsole", "setContentView done");
            handleIntent(getIntent());
            logD("WebConsole", "handleIntent done");
        } catch (Throwable t) {
            logD("WebConsole", "FATAL ui setup: " + android.util.Log.getStackTraceString(t));
            throw t;
        }
        // 从设置页进入：停留在原生服务控制台，只启动/刷新后端状态，不自动进 WebView。
        boolean openConsole = getIntent() != null
                && getIntent().getBooleanExtra(EXTRA_OPEN_CONSOLE, false);
        if (openConsole) {
            logD("WebConsole", "openConsole requested, show service console");
            showConsole();
            if (useLocalBackend()) {
                try { BackendService.start(getApplicationContext()); } catch (Throwable ignored) {}
            }
            refreshConsoleStatus();
            ui.postDelayed(this::refreshConsoleStatus, 5000);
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
    }

    private static void logD(String tag, String msg) {
        try { ExternalLogger.INSTANCE.log(tag, msg); } catch (Throwable ignored) {}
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
                    String url = "http://127.0.0.1:8123/?token=" + token;
                    backendHost = "127.0.0.1";
                    backendPort = 8123;
                    logD("WebConsole", "loadUrl local backend");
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
     * 全屏 WebView + 叠加的原生服务控制台。控制台默认隐藏，正常从 AI 栏进入时
     * 只看到 WebView；侧边栏「退出到控制台」或设置页入口会把控制台显示出来。
     */
    private View buildUi() {
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        web = new WebView(this);
        sLiveWeb = new WeakReference<>(web);   // v165: 供悬浮层紧急刹车直连前端 doStop
        configureWeb(web);
        root.addView(web, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        consoleView = buildConsole();
        consoleView.setVisibility(View.GONE);
        root.addView(consoleView, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return root;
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

    private void configureWeb(WebView w) {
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
        w.addJavascriptInterface(new NativeBridge(), "CXNative");
        CookieManager.getInstance().setAcceptCookie(true);
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            CookieManager.getInstance().setAcceptThirdPartyCookies(w, false);
        }
        w.setWebViewClient(new WebViewClient() {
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
            public void onPageFinished(WebView view, String url) {
                // The page script removes ?token= from the URL on load; mirror that
                // here so the address never lingers in WebView history either.
                if (url != null && url.contains("token=")) {
                    String clean = url.replaceFirst("([?&])token=[^&]*&?", "$1");
                    clean = clean.replaceAll("[?&]$", "");
                    view.loadUrl("javascript:history.replaceState(null,'','" + clean + "')");
                }
                injectPrefill(view, 0);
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
                new AlertDialog.Builder(WebConsoleActivity.this)
                        .setTitle("提示")
                        .setMessage(message)
                        .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int which) { result.confirm(); }
                        })
                        .setOnCancelListener(new DialogInterface.OnCancelListener() {
                            public void onCancel(DialogInterface d) { result.cancel(); }
                        })
                        .show();
                return true;
            }
            @Override
            public boolean onJsConfirm(WebView view, String url, String message, final JsResult result) {
                new AlertDialog.Builder(WebConsoleActivity.this)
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
                        })
                        .show();
                return true;
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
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

        /** v131: register the box bridge origin so its hosted console iframe can
         *  navigate inside the WebView instead of being sent to the browser. */
        @JavascriptInterface
        public void allowBoxOrigin(String url) {
            try {
                Uri u = Uri.parse(url);
                String host = u.getHost();
                if (host == null) return;
                int port = u.getPort();
                if (port < 0) port = "https".equals(u.getScheme()) ? 443 : 80;
                boxOrigins.add(host + ":" + port);
            } catch (Exception ignored) {}
        }

        /** v134: navigate the main WebView to the box console. A cross-origin
         *  iframe is refused by WebView frame policy on some ROMs; a top-level
         *  document has no framing restriction at all. */
        @JavascriptInterface
        public void openBoxConsole(String url) {
            try {
                Uri u = Uri.parse(url);
                String host = u.getHost();
                if (host == null) return;
                int port = u.getPort();
                if (port < 0) port = "https".equals(u.getScheme()) ? 443 : 80;
                boxOrigins.add(host + ":" + port);
                final String target = url;
                ui.post(() -> web.loadUrl(target));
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

        @JavascriptInterface
        public String batteryState() {
            if (android.os.Build.VERSION.SDK_INT < 23) return "unsupported";
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            return pm.isIgnoringBatteryOptimizations(getPackageName()) ? "ignored" : "optimized";
        }

        @JavascriptInterface
        public void requestBattery() {
            ui.post(() -> {
                if (android.os.Build.VERSION.SDK_INT < 23) return;
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
                if (pm.isIgnoringBatteryOptimizations(getPackageName())) {
                    Toast.makeText(WebConsoleActivity.this, "已忽略电池优化", Toast.LENGTH_SHORT).show();
                    return;
                }
                try {
                    Intent i = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    i.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                } catch (Exception e) {
                    Toast.makeText(WebConsoleActivity.this, "无法打开设置，请手动关闭本应用的电池优化", Toast.LENGTH_LONG).show();
                }
            });
        }

        /** Message action row: short text to the system share sheet. Returns
         *  a real result to the page via window.__cxShareResult so the UI never
         *  claims success before the chooser actually opened. */
        @JavascriptInterface
        public void shareText(final String text) {
            ui.post(() -> {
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

        private void shareDone(boolean ok, String msg) {
            web.evaluateJavascript("window.__cxShareResult && window.__cxShareResult("
                    + ok + "," + JSONObject.quote(msg) + ")", null);
        }

        private String safeMsg(Exception e) {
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
            Toast.makeText(this, "地址无效，需要 http:// 或 https:// 开头", Toast.LENGTH_SHORT).show();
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
        new AlertDialog.Builder(this)
                .setTitle("CodexWeb 后端地址")
                .setMessage("填写已运行的 CodexWeb 地址。可带 ?cxkey= 或 ?token= 凭证；不带则在网页里输入 PIN。")
                .setView(input)
                .setPositiveButton("保存并打开", (d, w) -> rememberBackend(input.getText().toString().trim()))
                .setNegativeButton("取消", null)
                .show();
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
        web.loadUrl(url);
    }

    /** 把启动器入口带来的文本注入前端输入框；最多重试若干次等待 #prompt 就绪。 */
    private void injectPrefill(final WebView view, final int attempt) {
        final String text = pendingPrefill;
        if (text == null || text.isEmpty()) return;
        String js = "(function(){var t=document.getElementById('prompt');"
                + "if(!t)return false;"
                + "t.value=" + jsString(text) + ";"
                + "t.dispatchEvent(new Event('input',{bubbles:true}));"
                + "t.focus();"
                + (prefillAutoSend ? "if(typeof send==='function'){send();}"
                : "t.setSelectionRange(t.value.length,t.value.length);")
                + "return true;})()";
        view.evaluateJavascript(js, value -> {
            boolean done = "true".equals(value);
            if (done) {
                pendingPrefill = null;
            } else if (attempt < 20) {
                ui.postDelayed(() -> injectPrefill(view, attempt + 1), 250);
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

    private void showConsole() {
        showingConsole = true;
        if (consoleView != null) consoleView.setVisibility(View.VISIBLE);
        if (web != null) web.setVisibility(View.GONE);
        refreshConsoleStatus();
    }

    private void showWeb() {
        showingConsole = false;
        if (consoleView != null) consoleView.setVisibility(View.GONE);
        if (web != null) web.setVisibility(View.VISIBLE);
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
                ui.post(() -> {
                    showWeb();
                    web.loadUrl("http://127.0.0.1:8123/?token=" + token);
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
                ui.post(() -> {
                    showWeb();
                    web.loadUrl("http://127.0.0.1:8123/?token=" + token + "&goto=boxweb");
                });
            });
        } else {
            showWeb();
            openConfiguredBackend();
        }
    }

    @Override
    public void onBackPressed() {
        // 控制台可见时：返回先回对话（WebView 已加载过），否则退出。
        if (showingConsole) {
            if (web != null && web.getUrl() != null && !web.getUrl().equals("about:blank")) {
                showWeb();
            } else {
                super.onBackPressed();
            }
            return;
        }
        if (web.canGoBack()) web.goBack();
        else super.onBackPressed();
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
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        pendingPrefill = intent.getStringExtra(EXTRA_PREFILL);
        prefillAutoSend = !intent.getBooleanExtra(EXTRA_PREFILL_ONLY, false);
        handleIntent(intent);
        if (pendingPrefill != null) injectPrefill(web, 0);
    }

    // Trust boundary: a content:// URI is a handle granted by the system for
    // one intent; the file is confined to filesDir/<kind>/<basename>.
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
    }

    private void writeInline(String name, String b64) {
        new Thread(() -> {
            try {
                File dst = new File(getFilesDir(), "payload/put/" + safeName(name));
                dst.getParentFile().mkdirs();
                byte[] b = Base64.decode(b64, Base64.DEFAULT);
                try (OutputStream o = new FileOutputStream(dst)) {
                    o.write(b);
                }
                dst.setExecutable(true, false);
                appendLog("inline " + dst + " " + b.length + "B");
            } catch (Exception ex) {
                appendLog("inline failed: " + ex);
            }
        }).start();
    }

    private void receive(Uri uri, String kind) {
        final String sub = kind == null || kind.isEmpty() ? "put" : kind;
        new Thread(() -> {
            try {
                String name = uri.getLastPathSegment();
                if (uri.getQueryParameter("name") != null) name = uri.getQueryParameter("name");
                File dst = new File(getFilesDir(), sub + "/" + safeName(name));
                dst.getParentFile().mkdirs();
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
                dst.setExecutable(true, false);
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
        out.setExecutable(true, false);
    }

    private static String safeName(String name) throws IOException {
        if (name == null) throw new IOException("no name");
        name = name.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        if (name.isEmpty() || name.equals(".") || name.equals("..")) throw new IOException("bad name");
        return name;
    }
}
