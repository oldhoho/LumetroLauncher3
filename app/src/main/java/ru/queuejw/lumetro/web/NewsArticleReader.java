package ru.queuejw.lumetro.web;

import android.annotation.SuppressLint;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import com.tk.quicksearch.QuickSearchDailyHotLauncher;

import java.util.Locale;

/**
 * v7.41: 移植 DailyHot 的 ArticleReaderScreen 为原生 WebView 阅读器。
 * 以 2038 浮层 Dialog 承载（位于 AI 浮层之上，不收起主浮层）；
 * 顶部栏 / 进度条 / 全屏视频 / scheme 回映射 / 错误重试 / 返回键逐级消费。
 */
public final class NewsArticleReader {

    /** v7.43: 单例防重——键盘收起态下避免一次点击被系统吞、二次点击叠开两个相同网页。 */
    private static ReaderDialog active = null;

    private static final int C_BG = 0xFF0C0C0E;
    private static final int C_CARD = 0xFF17171A;
    private static final int C_TEXT = 0xFFECECF0;
    private static final int C_SUB = 0xFF92929B;

    private NewsArticleReader() {}

    /** v7.47: 阅读器还开着时，AI 浮层不得被收起（阅读器挂在 aiFloatRoot token 上，
     *  浮层一收，网页会随之消失）。 */
    public static synchronized boolean isActive() {
        return active != null && active.isShowing();
    }

    /** v7.47: 返回键优先交给阅读器：网页可回退则 goBack，否则关闭阅读器。 */
    public static synchronized boolean onBack() {
        ReaderDialog d = active;
        if (d == null || !d.isShowing()) return false;
        d.onBackPressed();
        return true;
    }

    private static int dp(Context c, int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics()));
    }

    private static TextView label(Context c, String text, int size, int color) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        t.setTextColor(color);
        return t;
    }

    private static GradientDrawable cardBg(Context c, int color, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(dp(c, radiusDp));
        return gd;
    }

    private static void toast(Context c, String msg) {
        try { ru.queuejw.lumetro.utils.FloatToast.show(c, msg, Toast.LENGTH_SHORT); }
        catch (Throwable ignored) {}
    }

    @SuppressLint("SetJavaScriptEnabled")
    public static synchronized void show(Context c, final String url, final String title) {
        if (url == null || url.trim().isEmpty()) return;
        final String targetUrl = url.trim();
        // 已有阅读器：同 URL 直接复用，不再叠开；不同 URL 先关旧的。
        if (active != null) {
            if (active.isShowing() && targetUrl.equals(active.currentUrl)) {
                try { active.getWindow().getDecorView().bringToFront(); } catch (Throwable ignored) {}
                return;
            }
            try { active.dismiss(); } catch (Throwable ignored) {}
            active = null;
        }
        final Handler ui = new Handler(Looper.getMainLooper());
        final Runnable[] dismissRef = new Runnable[1];

        LinearLayout root = new LinearLayout(c);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);

        // 顶部栏：返回 / 内容阅读 + URL / 刷新 / 外部浏览器
        LinearLayout bar = new LinearLayout(c);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(c, 6), dp(c, 6), dp(c, 6), dp(c, 6));
        bar.setBackgroundColor(C_CARD);
        TextView back = label(c, "‹", 24, C_TEXT);
        back.setGravity(Gravity.CENTER);
        back.setPadding(dp(c, 10), dp(c, 4), dp(c, 10), dp(c, 4));
        bar.addView(back, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout titleBox = new LinearLayout(c);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        titleBox.setPadding(dp(c, 4), 0, dp(c, 4), 0);
        TextView head = label(c, "内容阅读", 15, C_TEXT);
        head.setSingleLine(true);
        head.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleBox.addView(head);
        Uri parsed = Uri.parse(targetUrl);
        String display = parsed.getHost() == null ? "应用内页面" : parsed.getHost();
        if (parsed.getPath() != null && !parsed.getPath().isEmpty()) display += parsed.getPath();
        TextView sub = label(c, display, 10, C_SUB);
        sub.setSingleLine(true);
        sub.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        titleBox.addView(sub);
        bar.addView(titleBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView reload = label(c, "⟳", 18, C_TEXT);
        reload.setGravity(Gravity.CENTER);
        reload.setPadding(dp(c, 10), dp(c, 4), dp(c, 10), dp(c, 4));
        bar.addView(reload);
        TextView external = label(c, "外部", 11, C_SUB);
        external.setGravity(Gravity.CENTER);
        external.setPadding(dp(c, 8), dp(c, 6), dp(c, 8), dp(c, 6));
        bar.addView(external);
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final ProgressBar progress = new ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setProgress(0);
        root.addView(progress, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 2)));

        final FrameLayout stage = new FrameLayout(c);
        stage.setBackgroundColor(C_BG);
        root.addView(stage, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        final WebView web = new WebView(c);
        web.setBackgroundColor(Color.TRANSPARENT);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setLoadsImagesAutomatically(true);
        settings.setMediaPlaybackRequiresUserGesture(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            cm.setAcceptThirdPartyCookies(web, true);
        } catch (Throwable ignored) {}

        final View[] errorBox = new View[1];
        final View[] customView = new View[1];
        final WebChromeClient.CustomViewCallback[] customCb = new WebChromeClient.CustomViewCallback[1];

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView v, int newProgress) {
                progress.setProgress(newProgress);
                progress.setVisibility(newProgress >= 100 ? View.GONE : View.VISIBLE);
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (customView[0] != null || view == null) {
                    callback.onCustomViewHidden();
                    return;
                }
                customView[0] = view;
                customCb[0] = callback;
                stage.addView(view, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            }

            @Override
            public void onHideCustomView() {
                exitFullscreen();
            }

            private void exitFullscreen() {
                if (customView[0] == null) return;
                stage.removeView(customView[0]);
                customView[0] = null;
                if (customCb[0] != null) customCb[0].onCustomViewHidden();
                customCb[0] = null;
            }
        });

        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView v, String u, Bitmap favicon) {
                hideError();
                progress.setProgress(0);
                progress.setVisibility(View.VISIBLE);
            }

            @Override
            public void onPageFinished(WebView v, String u) {
                progress.setVisibility(View.GONE);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                Uri target = request.getUrl();
                String scheme = target.getScheme() == null ? "" : target.getScheme().toLowerCase(Locale.ROOT);
                if ("http".equals(scheme) || "https".equals(scheme) || "about".equals(scheme)) return false;
                String mapped = QuickSearchDailyHotLauncher.resolveAppLink(target);
                if (mapped != null) v.loadUrl(mapped);
                return true;
            }

            @Override
            public void onReceivedError(WebView v, WebResourceRequest request, WebResourceError error) {
                if (request != null && request.isForMainFrame()) {
                    String msg = error == null ? "页面加载失败" : String.valueOf(error.getDescription());
                    showError(msg);
                }
            }

            private void showError(String msg) {
                ui.post(() -> {
                    if (errorBox[0] != null) stage.removeView(errorBox[0]);
                    LinearLayout card = new LinearLayout(c);
                    card.setOrientation(LinearLayout.VERTICAL);
                    card.setGravity(Gravity.CENTER);
                    card.setPadding(dp(c, 18), dp(c, 18), dp(c, 18), dp(c, 16));
                    card.setBackground(cardBg(c, C_CARD, 12));
                    card.addView(label(c, "页面无法完整加载", 14, C_TEXT));
                    TextView detail = label(c, msg, 11, C_SUB);
                    detail.setPadding(0, dp(c, 8), 0, dp(c, 12));
                    card.addView(detail);
                    LinearLayout actions = new LinearLayout(c);
                    actions.setOrientation(LinearLayout.HORIZONTAL);
                    TextView retry = label(c, "重试", 12, Color.WHITE);
                    retry.setGravity(Gravity.CENTER);
                    retry.setPadding(dp(c, 16), dp(c, 7), dp(c, 16), dp(c, 7));
                    retry.setBackground(cardBg(c, 0xFF5573E8, 8));
                    retry.setOnClickListener(v -> { hideError(); web.reload(); });
                    actions.addView(retry);
                    TextView close = label(c, "返回", 12, C_SUB);
                    close.setGravity(Gravity.CENTER);
                    close.setPadding(dp(c, 16), dp(c, 7), dp(c, 16), dp(c, 7));
                    close.setOnClickListener(v -> { if (dismissRef[0] != null) dismissRef[0].run(); });
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    lp.leftMargin = dp(c, 8);
                    close.setLayoutParams(lp);
                    actions.addView(close);
                    card.addView(actions);
                    FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    cp.gravity = Gravity.CENTER;
                    stage.addView(card, cp);
                    errorBox[0] = card;
                });
            }

            private void hideError() {
                ui.post(() -> {
                    if (errorBox[0] != null) {
                        stage.removeView(errorBox[0]);
                        errorBox[0] = null;
                    }
                });
            }
        });

        stage.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        back.setOnClickListener(v -> { if (dismissRef[0] != null) dismissRef[0].run(); });
        reload.setOnClickListener(v -> web.reload());
        external.setOnClickListener(v -> {
            // 主动跳外部浏览器时先关阅读器，再放行浮层收起
            if (dismissRef[0] != null) dismissRef[0].run();
            try { WebConsoleActivity.collapseFloat(); } catch (Throwable ignored) {}
            if (!QuickSearchDailyHotLauncher.openBrowser(c, targetUrl)) toast(c, "无法打开外部浏览器");
        });

        final ReaderDialog dialog = new ReaderDialog(c, web, () -> {
            if (dismissRef[0] != null) dismissRef[0].run();
        }, targetUrl);
        dialog.setContentView(root);
        // v7.43: 挂 aiFloatRoot token（与 IME 同 token），键盘收起不会误关阅读器，
        // 且 z-order 天然高于 2038 浮层；token 不可用时回退独立 2038 浮层。
        WebConsoleActivity.prepareInputDialog(dialog);
        Window w = dialog.getWindow();
        if (w != null) {
            WindowManager.LayoutParams lp = w.getAttributes();
            android.util.DisplayMetrics dm = c.getResources().getDisplayMetrics();
            lp.width = Math.round(dm.widthPixels * 0.96f);
            lp.height = Math.round(dm.heightPixels * 0.90f);
            lp.gravity = Gravity.CENTER;
            lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE;
            w.setAttributes(lp);
        }
        active = dialog;
        dismissRef[0] = dialog::dismiss;
        dialog.setOnDismissListener(d -> {
            destroyWeb(web);
            if (active == dialog) active = null;
        });
        dialog.show();
        web.loadUrl(targetUrl);
    }

    private static void destroyWeb(WebView web) {
        try {
            web.stopLoading();
            web.loadUrl("about:blank");
            web.destroy();
        } catch (Throwable ignored) {}
    }

    private static final class ReaderDialog extends Dialog {
        private final WebView web;
        private final Runnable onClose;
        final String currentUrl;

        ReaderDialog(Context c, WebView web, Runnable onClose, String currentUrl) {
            super(c, android.R.style.Theme_NoTitleBar);
            this.web = web;
            this.onClose = onClose;
            this.currentUrl = currentUrl;
        }

        @Override
        public void onBackPressed() {
            if (web.canGoBack()) web.goBack();
            else onClose.run();
        }

        @Override
        public boolean onKeyDown(int keyCode, KeyEvent event) {
            if (keyCode == KeyEvent.KEYCODE_BACK && event.getRepeatCount() == 0) {
                onBackPressed();
                return true;
            }
            return super.onKeyDown(keyCode, event);
        }
    }
}
