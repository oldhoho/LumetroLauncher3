package ru.queuejw.lumetro.web;

import ru.queuejw.lumetro.components.freeform.util.ExternalLogger;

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
     * v2.5: AI 窗只承载全屏 WebView —— 顶部的状态/控制台按钮、进度条与原生
     * 控制台页全部移除。所有设置仍由 Web 前端侧边栏完成，不再有原生控件。
     */
    private View buildUi() {
        web = new WebView(this);
        configureWeb(web);
        return web;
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

    // v2.5: 全屏 WebView，控制台切换方法保留为空操作兼容旧调用点。
    private void showWeb() { }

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

    // v2.5: 全屏 WebView，以下原生状态/控制台/日志方法保留为空操作兼容旧调用点。
    private void showLan() { }

    private void openBackend() {
        openConfiguredBackend();
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    void appendLog(String line) { }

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

    int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
