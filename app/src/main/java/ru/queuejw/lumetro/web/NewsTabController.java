package ru.queuejw.lumetro.web;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.tk.quicksearch.QuickSearchDailyHot;
import com.tk.quicksearch.QuickSearchDailyHotBackup;
import com.tk.quicksearch.QuickSearchDailyHotLauncher;
import com.tk.quicksearch.QuickSearchDailyHotScheduler;

import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;

/**
 * v7.43: 「新闻」tab — 移植 DailyHot（HY-hyden/DailyHot）六大平台热榜。
 * 按用户偏好收敛为「关注 + 跨平台聚合」两条特色主线（保留六源浏览与关注词管理），
 * 其余 v7.42 追加的备份/备注/标签/定时快照等入口从 UI 撤下，数据层保留不删。
 * 纯原生 View，零 Compose/Room、零模型 token。
 */
public final class NewsTabController {

    private static final int C_BG = 0xFF0C0C0E;
    private static final int C_CARD = 0xFF17171A;
    private static final int C_ELEVATED = 0xFF1E2023;
    private static final int C_ACCENT = 0xFF5573E8;
    private static final int C_TEXT = 0xFFECECF0;
    private static final int C_SUB = 0xFF92929B;
    private static final int C_OK = 0xFF4BB58C;

    private static final String[] FILTERS = {
            "全部", "微博", "百度", "抖音", "头条", "B站", "澎湃",
            "关注", "聚合", "关键词",
    };
    private static final String[] FILTER_KEYS = {
            "all", "weibo", "baidu", "douyin", "toutiao", "bilibili", "thepaper",
            "follow", "cluster", "keywords",
    };
    private static final String PREF_FILTER = "lumetro_news_filter";
    /** 与原项目 HotSource.entries 顺序一致，用于同分时的稳定排序。 */
    private static final List<String> SOURCE_ORDER = Arrays.asList(
            "weibo", "baidu", "douyin", "toutiao", "bilibili", "thepaper");

    /** 兼容 v7.42 文件选择器回调（UI 入口已撤下，数据层保留）。 */
    public static final int REQ_BACKUP_EXPORT = 4103;
    public static final int REQ_BACKUP_IMPORT = 4104;
    public static final int REQ_NOTES_EXPORT = 4105;
    private static NewsTabController lastInstance;

    private final Context c;
    private final LinearLayout chatList;
    private ScrollView chatScroll;
    private final TextView chatStatus;
    private final TextView clearBtn;
    private final EditText input;
    private final BooleanSupplier isActive;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private String filter = "全部";
    private String query = "";
    /** v7.46: 筛选小选择卡的横向滚动位置，点击小标签重建后保持不回滚到开头。 */
    private int filterBarScrollX = 0;
    private boolean loading = false;
    private QuickSearchDailyHot.Outcome outcome;
    private Runnable fetchTask;
    private long lastOpenAt = 0L;
    private String lastOpenKey = "";
    private Runnable onRefreshFinished;

    public NewsTabController(Context c, LinearLayout chatList, TextView chatStatus,
                             TextView clearBtn, EditText input, BooleanSupplier isActive) {
        this.c = c;
        this.chatList = chatList;
        this.chatStatus = chatStatus;
        this.clearBtn = clearBtn;
        this.input = input;
        this.isActive = isActive;
        lastInstance = this;
        // v7.46: 新闻页每次进入都从「全部」主页开始，不再持久化上次筛选小标签
        filter = "全部";
        try {
            c.getSharedPreferences(PREF_FILTER, Context.MODE_PRIVATE).edit().remove("filter").apply();
        } catch (Throwable ignored) {}
    }

    /** v7.42 文件选择器结果转发，保留兼容（UI 入口已撤下）。 */
    public static void onActivityResult(Context c, int requestCode, int resultCode, Intent data) {
        NewsTabController self = lastInstance;
        if (self == null || resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (requestCode == REQ_BACKUP_EXPORT) {
            new Thread(() -> {
                boolean ok = false;
                try (OutputStream os = c.getContentResolver().openOutputStream(uri, "wt")) {
                    if (os != null) {
                        QuickSearchDailyHotBackup.exportBackup(c, os,
                                QuickSearchDailyHot.settings(c).optString("backupPassword", ""));
                        ok = true;
                    }
                } catch (Throwable ignored) {}
                final boolean done = ok;
                self.ui.post(() -> self.toast(done ? "备份已导出" : "备份导出失败"));
            }, "dailyhot-backup").start();
        } else if (requestCode == REQ_BACKUP_IMPORT) {
            new Thread(() -> {
                QuickSearchDailyHotBackup.ImportResult r;
                try {
                    r = QuickSearchDailyHotBackup.importBackup(c, c.getContentResolver().openInputStream(uri),
                            QuickSearchDailyHot.settings(c).optString("backupPassword", ""));
                } catch (Throwable t) {
                    r = new QuickSearchDailyHotBackup.ImportResult(false, "导入失败：" + t.getMessage());
                }
                final QuickSearchDailyHotBackup.ImportResult res = r;
                self.ui.post(() -> {
                    self.toast(res.getMessage());
                    self.render();
                });
            }, "dailyhot-backup").start();
        } else if (requestCode == REQ_NOTES_EXPORT) {
            new Thread(() -> {
                boolean ok = false;
                try (OutputStream os = c.getContentResolver().openOutputStream(uri, "wt")) {
                    if (os != null) {
                        os.write(QuickSearchDailyHot.buildNotesMarkdown(c).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        ok = true;
                    }
                } catch (Throwable ignored) {}
                final boolean done = ok;
                self.ui.post(() -> self.toast(done ? "感想已导出为 Markdown" : "导出失败"));
            }, "dailyhot-notes").start();
        }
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

    private GradientDrawable cardBg(int color, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(dp(c, radiusDp));
        return gd;
    }

    private void toast(String msg) {
        try { ru.queuejw.lumetro.utils.FloatToast.show(c, msg, Toast.LENGTH_SHORT); }
        catch (Throwable ignored) {}
    }

    private void copyText(String text, String okMsg) {
        try {
            ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Lumetro", text));
            toast(okMsg);
        } catch (Throwable t) { toast("复制失败"); }
    }

    /** 标题栏实时显示最近刷新时间；时间与「六源正常」弱化缩小，不抢「今日热榜」标题。 */
    private void updateStatusHeader() {
        if (chatStatus == null) return;
        String when = outcome != null && outcome.getFetchedAt() > 0
                ? new SimpleDateFormat("HH:mm", Locale.ROOT).format(new Date(outcome.getFetchedAt()))
                : "未刷新";
        StringBuilder sb = new StringBuilder(" · ").append(when);
        if (loading) {
            sb.append(" · 抓取中…");
        } else if (outcome != null) {
            StringBuilder fail = new StringBuilder();
            for (QuickSearchDailyHot.SourceStatus s : outcome.getStatuses()) {
                if (!s.getOk()) fail.append(QuickSearchDailyHot.sourceDisplayName(s.getSource())).append(" ");
            }
            sb.append(fail.length() > 0
                    ? " · 失败：" + fail.toString().trim()
                    : " · 六源正常");
        }
        String title = "● 今日热榜";
        SpannableString ss = new SpannableString(title + sb);
        int tailStart = title.length();
        // v7.46: DIY 外观会统一改 chatHeader 字号/颜色，这里用 Span 覆盖后半段，保证始终弱化
        ss.setSpan(new RelativeSizeSpan(0.72f), tailStart, ss.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        ss.setSpan(new ForegroundColorSpan(0xFF6A6A74), tailStart, ss.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        chatStatus.setText(ss);
    }

    /** v7.45: 传入外层 ScrollView，用于筛选切换时保持滚动位置。 */
    public void setChatScroll(ScrollView scroll) { chatScroll = scroll; }

    /** v7.44: 下拉刷新提示条收起回调。 */
    public void setOnRefreshFinished(Runnable r) { onRefreshFinished = r; }

    private void notifyRefreshFinished() {
        if (onRefreshFinished != null) onRefreshFinished.run();
    }

    /** 切到新闻 tab 时调用：复位到新闻主页，显示缓存并按需后台刷新。 */
    public void activate() {
        resetToHome(false);
        // v7.44: 刷新按钮已移除，改为列表顶部下拉刷新
        if (clearBtn != null) clearBtn.setVisibility(View.GONE);
        try { QuickSearchDailyHotScheduler.ensureScheduled(c); } catch (Throwable ignored) {}
        outcome = QuickSearchDailyHot.cached(c);
        render();
        if (outcome.getItems().isEmpty()
                || QuickSearchDailyHot.cacheAgeMs(c) >= QuickSearchDailyHot.CACHE_TTL_MS) {
            refresh(false);
        }
    }

    /** v7.46: 新闻页复位到主页（「全部」筛选 + 清空搜索 + 列表/小选择卡回到起点）。 */
    public void resetToHome() { resetToHome(true); }

    private void resetToHome(boolean renderNow) {
        filter = "全部";
        query = "";
        filterBarScrollX = 0;
        try {
            c.getSharedPreferences(PREF_FILTER, Context.MODE_PRIVATE).edit().remove("filter").apply();
        } catch (Throwable ignored) {}
        if (input != null && input.length() > 0) {
            try { input.setText(""); } catch (Throwable ignored) {}
        }
        if (chatScroll != null) chatScroll.scrollTo(0, 0);
        if (renderNow && isActive.getAsBoolean()) render();
    }

    /** 输入框变化（非空的标题/来源过滤）。 */
    public void onInput(String q) {
        query = q == null ? "" : q.trim();
        render();
    }

    /** 返回键：若筛选或输入非默认，先复位，返回 true 表示已消费。 */
    public boolean onBack() {
        if (!query.isEmpty() && input != null) {
            input.setText("");
            query = "";
            render();
            return true;
        }
        if (!"全部".equals(filter)) {
            setFilter("全部");
            return true;
        }
        return false;
    }

    private void setFilter(String f) {
        // v7.45: 点击筛选小标签后保持当前滚动位置，不自动回滚到顶部
        final int savedY = chatScroll != null ? chatScroll.getScrollY() : 0;
        // v7.46: 同时保持「今日热榜」下方小选择卡自身的横向滚动位置（重建前记下）
        View first = chatList != null && chatList.getChildCount() > 0 ? chatList.getChildAt(0) : null;
        if (first instanceof HorizontalScrollView) {
            filterBarScrollX = ((HorizontalScrollView) first).getScrollX();
        }
        filter = f;
        // v7.46: 筛选小标签只在当前会话生效，不持久化（关闭 AI 窗/切换卡片后回新闻主页）
        render();
        if (chatScroll != null && savedY > 0) {
            final int y = savedY;
            chatScroll.post(() -> chatScroll.scrollTo(0, y));
        }
    }

    /** 后台抓取六大热榜；单源失败不影响其它源，失败源保留缓存。 */
    public void refresh(boolean force) {
        if (fetchTask != null) ui.removeCallbacks(fetchTask);
        loading = true;
        render();
        fetchTask = () -> {
            fetchTask = null;
            final QuickSearchDailyHot.Outcome res;
            try {
                res = QuickSearchDailyHot.fetch(c, force);
            } catch (Throwable t) {
                ui.post(() -> {
                    if (!isActive.getAsBoolean()) return;
                    loading = false;
                    notifyRefreshFinished();
                    render();
                    toast("热榜抓取失败：" + t.getMessage());
                });
                return;
            }
            ui.post(() -> {
                if (!isActive.getAsBoolean()) return;
                loading = false;
                notifyRefreshFinished();
                outcome = res;
                render();
                int ok = 0, fail = 0;
                for (QuickSearchDailyHot.SourceStatus s : res.getStatuses()) {
                    if (s.getOk()) ok++; else fail++;
                }
                if (force) toast(res.getFromCache()
                        ? "无可用网络，已展示本地缓存"
                        : "热榜已更新：" + ok + " 源成功" + (fail > 0 ? " · " + fail + " 源失败" : ""));
            });
        };
        new Thread(fetchTask, "dailyhot-fetch").start();
    }

    private int filterIndex() {
        int i = java.util.Arrays.asList(FILTERS).indexOf(filter);
        return i < 0 ? 0 : i;
    }

    private void render() {
        if (chatList == null || !isActive.getAsBoolean()) return;
        updateStatusHeader();
        chatList.removeAllViews();
        chatList.addView(buildFilterBar());

        if (loading && (outcome == null || outcome.getItems().isEmpty())) {
            TextView tv = label(c, "正在抓取六大热榜…\n微博 · 百度 · 抖音 · 头条 · B站 · 澎湃", 12, C_SUB);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(c, 12), dp(c, 32), dp(c, 12), dp(c, 32));
            chatList.addView(tv);
            return;
        }
        if ("关键词".equals(filter)) {
            chatList.addView(buildKeywordPanel());
            return;
        }
        List<QuickSearchDailyHot.HotItem> base = sourceItems();
        String q = query.toLowerCase(Locale.ROOT);
        List<String> keywords = QuickSearchDailyHot.followKeywords(c);

        if ("聚合".equals(filter)) {
            List<QuickSearchDailyHot.Cluster> clusters = QuickSearchDailyHot.cluster(base, 40);
            if (!q.isEmpty()) {
                List<QuickSearchDailyHot.Cluster> filtered = new ArrayList<>();
                for (QuickSearchDailyHot.Cluster cl : clusters) {
                    if (cl.getTitle().toLowerCase(Locale.ROOT).contains(q)
                            || cl.getSourceNames().toString().toLowerCase(Locale.ROOT).contains(q)) filtered.add(cl);
                }
                clusters = filtered;
            }
            if (clusters.isEmpty()) { addEmpty("暂无跨平台热点" + (q.isEmpty() ? "" : "（" + query + "）")); return; }
            for (QuickSearchDailyHot.Cluster cl : clusters) chatList.addView(buildClusterRow(cl));
            return;
        }

        List<QuickSearchDailyHot.HotItem> rows = new ArrayList<>();
        for (QuickSearchDailyHot.HotItem it : base) {
            if ("关注".equals(filter) && !QuickSearchDailyHot.matchesFollow(it.getTitle(), keywords)) continue;
            rows.add(it);
        }
        if (!q.isEmpty()) {
            List<QuickSearchDailyHot.HotItem> filtered = new ArrayList<>();
            for (QuickSearchDailyHot.HotItem it : rows) {
                if (it.getTitle().toLowerCase(Locale.ROOT).contains(q)
                        || it.getSourceName().contains(q)
                        || (it.getTags() != null && it.getTags().toLowerCase(Locale.ROOT).contains(q))) filtered.add(it);
            }
            rows = filtered;
        }
        if (rows.isEmpty()) {
            addEmpty("暂无热榜内容" + (q.isEmpty() ? "\n在列表顶部下拉刷新" : "（" + query + "）"));
            return;
        }
        boolean sourceFilter = isSourceFilter();
        // v7.47: 对齐原项目 TodayScreen —— 混合列表显示连续序号 1..N，单源列表显示原始 rank
        for (int i = 0; i < rows.size(); i++) {
            QuickSearchDailyHot.HotItem it = rows.get(i);
            chatList.addView(buildHotRow(it, keywords,
                    sourceFilter ? it.getRank() : i + 1, !sourceFilter));
        }
    }

    private boolean isSourceFilter() {
        return SOURCE_ORDER.contains(FILTER_KEYS[filterIndex()]);
    }

    /** 按当前筛选返回原始热榜列表；排序对齐原项目 Ranking.kt。 */
    private List<QuickSearchDailyHot.HotItem> sourceItems() {
        List<QuickSearchDailyHot.HotItem> base = outcome == null ? new ArrayList<>() : outcome.getItems();
        String fk = FILTER_KEYS[filterIndex()];
        // v7.45 修复：只有六源键才按来源过滤；all/follow/cluster/keywords 都须基于全量条目，
        // 否则「关注」「聚合」从空列表计算，永远显示无结果。
        boolean sourceFilter = isSourceFilter();
        List<QuickSearchDailyHot.HotItem> out = new ArrayList<>();
        for (QuickSearchDailyHot.HotItem it : base) {
            if (!sourceFilter || fk.equals(it.getSource())) out.add(it);
        }
        if (sourceFilter) {
            // 原项目 TodayViewModel：单源按原始 rank 升序
            out.sort((a, b) -> Integer.compare(a.getRank(), b.getRank()));
            return out;
        }
        // 原项目 Ranking.kt 的 1:1 移植：各源归一化热度 → 原始热度 → 来源序 → rank
        return QuickSearchDailyHot.sortByNormalizedHeat(out);
    }

    private void addEmpty(String msg) {
        TextView tv = label(c, msg, 12, C_SUB);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(c, 12), dp(c, 30), dp(c, 12), dp(c, 30));
        chatList.addView(tv);
    }

    private View buildFilterBar() {
        LinearLayout bar = new LinearLayout(c);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(dp(c, 4), dp(c, 6), dp(c, 4), dp(c, 6));
        int idx = filterIndex();
        for (int i = 0; i < FILTERS.length; i++) {
            final String f = FILTERS[i];
            TextView chip = label(c, f, 11, i == idx ? 0xFFFFFFFF : C_SUB);
            chip.setGravity(Gravity.CENTER);
            chip.setSingleLine(true);
            chip.setPadding(dp(c, 9), dp(c, 5), dp(c, 9), dp(c, 5));
            chip.setBackground(cardBg(i == idx ? C_ACCENT : C_CARD, 7));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(c, 3);
            lp.rightMargin = dp(c, 3);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(v -> setFilter(f));
            bar.addView(chip);
        }
        // v7.46: 重建筛选条后恢复原来的横向滚动位置，点击小标签不再跳回开头
        final int sx = filterBarScrollX;
        HorizontalScrollView hs = new HorizontalScrollView(c) {
            private boolean restored = false;
            @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
                super.onLayout(changed, l, t, r, b);
                if (!restored && sx > 0) { restored = true; scrollTo(sx, 0); }
            }
        };
        hs.setHorizontalScrollBarEnabled(false);
        hs.addView(bar);
        return hs;
    }

    private View buildHotRow(final QuickSearchDailyHot.HotItem it, List<String> keywords,
                             int displayRank, boolean showSource) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(c, 8), dp(c, 8), dp(c, 10), dp(c, 8));
        row.setBackground(cardBg(C_CARD, 8));
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rp.topMargin = dp(c, 3);
        row.setLayoutParams(rp);

        int badgeSize = dp(c, 34);
        TextView badge = label(c, it.getSourceName().substring(0, 1), 13, 0xFFFFFFFF);
        badge.setGravity(Gravity.CENTER);
        badge.setBackground(cardBg(QuickSearchDailyHot.sourceColor(it.getSource()), 8));
        row.addView(badge, new LinearLayout.LayoutParams(badgeSize, badgeSize));

        LinearLayout text = new LinearLayout(c);
        text.setOrientation(LinearLayout.VERTICAL);
        text.setPadding(dp(c, 9), 0, dp(c, 4), 0);
        boolean followed = QuickSearchDailyHot.matchesFollow(it.getTitle(), keywords);
        StringBuilder title = new StringBuilder();
        if (followed) title.append("★ ");
        title.append(displayRank).append(". ").append(it.getTitle());
        TextView t = label(c, title.toString(), 13, C_TEXT);
        t.setMaxLines(2);
        t.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(t);

        StringBuilder sub = new StringBuilder();
        if (showSource) sub.append(it.getSourceName());
        String heat = QuickSearchDailyHot.formatHeat(it.getHeat());
        if (!heat.isEmpty()) sub.append(" · 热度 ").append(heat);
        String tags = it.getTags() == null ? "" : it.getTags().replace('|', '·');
        if (!tags.isEmpty()) sub.append(" · ").append(tags);
        if (it.getEntertainment()) sub.append(" · 娱乐");
        TextView s = label(c, sub.toString(), 10, C_SUB);
        s.setSingleLine(true);
        s.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(s);

        row.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView arrow = label(c, "›", 16, C_SUB);
        arrow.setPadding(dp(c, 4), 0, 0, 0);
        row.addView(arrow);

        row.setOnClickListener(v -> openItem(it));
        row.setOnLongClickListener(v -> onItemLongClick(it));
        return row;
    }

    private View buildClusterRow(final QuickSearchDailyHot.Cluster cl) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(c, 8), dp(c, 9), dp(c, 10), dp(c, 9));
        row.setBackground(cardBg(C_CARD, 8));
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rp.topMargin = dp(c, 3);
        row.setLayoutParams(rp);
        TextView badge = label(c, "聚", 13, 0xFFFFFFFF);
        badge.setGravity(Gravity.CENTER);
        badge.setBackground(cardBg(0xFF9B7BD4, 8));
        row.addView(badge, new LinearLayout.LayoutParams(dp(c, 34), dp(c, 34)));
        LinearLayout text = new LinearLayout(c);
        text.setOrientation(LinearLayout.VERTICAL);
        text.setPadding(dp(c, 9), 0, dp(c, 4), 0);
        TextView t = label(c, cl.getTitle(), 13, C_TEXT);
        t.setMaxLines(2);
        t.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(t);
        TextView s = label(c, String.join(" · ", cl.getSourceNames()) + " · 综合热度 " + cl.getScore(), 10, C_SUB);
        s.setSingleLine(true);
        s.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(s);
        row.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.setOnClickListener(v -> {
            String[] titles = new String[cl.getItems().size()];
            for (int i = 0; i < titles.length; i++) {
                QuickSearchDailyHot.HotItem it = cl.getItems().get(i);
                titles[i] = it.getSourceName() + " · " + it.getTitle();
            }
            showMenu("跨平台热点", titles, which -> {
                if (which >= 0 && which < cl.getItems().size()) openItem(cl.getItems().get(which));
            });
        });
        return row;
    }

    private View buildKeywordPanel() {
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(c, 8), dp(c, 8), dp(c, 8), dp(c, 8));
        List<String> kws = QuickSearchDailyHot.followKeywords(c);
        TextView tip = label(c, "关注关键词（命中热榜标 ★，可在「关注」筛选中只看命中）", 11, C_SUB);
        tip.setPadding(dp(c, 4), 0, dp(c, 4), dp(c, 8));
        box.addView(tip);
        if (kws.isEmpty()) {
            TextView empty = label(c, "尚未添加关键词", 12, C_SUB);
            empty.setPadding(dp(c, 4), dp(c, 8), dp(c, 4), dp(c, 8));
            box.addView(empty);
        }
        for (final String kw : kws) {
            LinearLayout row = new LinearLayout(c);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(c, 10), dp(c, 8), dp(c, 10), dp(c, 8));
            row.setBackground(cardBg(C_CARD, 8));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(c, 3);
            row.setLayoutParams(lp);
            TextView t = label(c, kw, 13, C_TEXT);
            row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView del = label(c, "删除", 11, 0xFFD4735A);
            del.setPadding(dp(c, 8), dp(c, 2), dp(c, 2), dp(c, 2));
            del.setOnClickListener(v -> {
                QuickSearchDailyHot.removeFollowKeyword(c, kw);
                render();
                toast("已删除关键词");
            });
            row.addView(del);
            box.addView(row);
        }
        TextView add = label(c, "＋ 添加关键词", 13, 0xFFFFFFFF);
        add.setGravity(Gravity.CENTER);
        add.setPadding(dp(c, 10), dp(c, 10), dp(c, 10), dp(c, 10));
        add.setBackground(cardBg(C_ACCENT, 8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(c, 8);
        add.setLayoutParams(lp);
        add.setOnClickListener(v -> showKeywordDialog());
        box.addView(add);
        return box;
    }

    /** 隐藏新闻页输入框的软键盘，避免键盘存在时首次点击被 IME 吞掉。 */
    private void hideKeyboard() {
        try {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) c.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null && input != null && input.getWindowToken() != null) {
                imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
            }
        } catch (Throwable ignored) {}
    }

    /** 对应 DailyHotNavHost.openArticle：先拉起该平台官方 App，失败则打开内嵌 WebView 阅读器。 */
    private void openItem(final QuickSearchDailyHot.HotItem it) {
        if (it == null) return;
        long now = System.currentTimeMillis();
        if (now - lastOpenAt < 700L && it.getKey().equals(lastOpenKey)) return;
        lastOpenAt = now;
        lastOpenKey = it.getKey();
        hideKeyboard();
        if (QuickSearchDailyHotLauncher.openExternalApp(c, it.getUrl(), it.getTitle())) {
            try { WebConsoleActivity.collapseFloat(); } catch (Throwable ignored) {}
            return;
        }
        // 键盘收起与窗口重排同帧发生时，立即 addView 的 2038 阅读器会被系统吞掉；
        // 延后一帧再展示，NewsArticleReader 内部另有同 URL 单例防重。
        ui.postDelayed(() -> {
            if (!isActive.getAsBoolean()) return;
            NewsArticleReader.show(c, it.getUrl(), it.getTitle());
        }, 120);
    }

    private boolean onItemLongClick(final QuickSearchDailyHot.HotItem it) {
        List<String> items = new ArrayList<>();
        List<Runnable> handlers = new ArrayList<>();
        items.add("打开原链接");
        handlers.add(() -> openItem(it));
        items.add("用浏览器打开");
        handlers.add(() -> {
            try { WebConsoleActivity.collapseFloat(); } catch (Throwable ignored) {}
            if (!QuickSearchDailyHotLauncher.openBrowser(c, it.getUrl())) toast("无法打开浏览器");
        });
        items.add("复制标题");
        handlers.add(() -> copyText(it.getTitle(), "已复制标题"));
        items.add("复制链接");
        handlers.add(() -> copyText(it.getUrl(), "已复制链接"));
        items.add("关注此关键词…");
        handlers.add(this::showKeywordDialog);
        showMenu(it.getTitle(), items.toArray(new String[0]), which -> {
            if (which >= 0 && which < handlers.size()) handlers.get(which).run();
        });
        return true;
    }

    private void showMenu(String title, String[] items, java.util.function.IntConsumer onPick) {
        WebConsoleActivity.showFloatingDialog(new AlertDialog.Builder(c)
                .setTitle(title)
                .setItems(items, (d, which) -> onPick.accept(which)));
    }

    private EditText formField(String hint, int lines, String initial) {
        EditText et = new EditText(c);
        et.setHint(hint);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        et.setTextColor(C_TEXT);
        et.setHintTextColor(0xFF6C6C76);
        et.setPadding(dp(c, 12), dp(c, 9), dp(c, 12), dp(c, 9));
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(C_CARD);
        gd.setCornerRadius(dp(c, 8));
        gd.setStroke(dp(c, 1), 0xFF2E2E36);
        et.setBackground(gd);
        et.setMinLines(lines);
        if (lines > 1) et.setGravity(Gravity.TOP);
        if (initial != null) et.setText(initial);
        return et;
    }

    private TextView formButton(String text, int bg, int fg, Runnable onClick) {
        TextView b = label(c, text, 12, fg);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(c, 14), dp(c, 8), dp(c, 14), dp(c, 8));
        b.setBackground(cardBg(bg, 8));
        b.setOnClickListener(v -> onClick.run());
        return b;
    }

    private void showFormDialog(String title, String subtitle, View form, String okText, Runnable onOk) {
        LinearLayout root = new LinearLayout(c);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(cardBg(C_ELEVATED, 14));
        LinearLayout head = new LinearLayout(c);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setPadding(dp(c, 16), dp(c, 12), dp(c, 16), dp(c, 8));
        head.addView(label(c, title, 15, C_TEXT));
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = label(c, subtitle, 11, C_SUB);
            sub.setPadding(0, dp(c, 3), 0, 0);
            head.addView(sub);
        }
        root.addView(head);
        View div = new View(c);
        div.setBackgroundColor(0xFF2A2A32);
        root.addView(div, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        LinearLayout body = new LinearLayout(c);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(c, 14), dp(c, 10), dp(c, 14), dp(c, 10));
        body.addView(form, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(body);
        LinearLayout actions = new LinearLayout(c);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END);
        actions.setPadding(dp(c, 14), 0, dp(c, 14), dp(c, 12));
        // v7.43: 取消/确定都必须真正关闭弹窗；含输入框时挂 aiFloatRoot token，
        // 避免键盘唤起导致独立 2038 窗口失焦被系统 dismiss。
        final AlertDialog[] ref = new AlertDialog[1];
        TextView cancel = formButton("取消", C_CARD, C_SUB, () -> {
            if (ref[0] != null) ref[0].dismiss();
        });
        actions.addView(cancel);
        TextView ok = formButton(okText, C_ACCENT, 0xFFFFFFFF, () -> {
            if (ref[0] != null) ref[0].dismiss();
            onOk.run();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(c, 8);
        ok.setLayoutParams(lp);
        actions.addView(ok);
        root.addView(actions);
        AlertDialog d = new AlertDialog.Builder(c).setView(root).create();
        ref[0] = d;
        WebConsoleActivity.prepareInputDialog(d);
        d.show();
        WebConsoleActivity.applyMenuAlphaToDialog(d);
    }

    private void showKeywordDialog() {
        EditText et = formField("输入关键词，如：AI / 政策 / 高考", 1, "");
        et.setInputType(InputType.TYPE_CLASS_TEXT);
        List<String> cur = QuickSearchDailyHot.followKeywords(c);
        LinearLayout form = new LinearLayout(c);
        form.setOrientation(LinearLayout.VERTICAL);
        form.addView(et);
        if (!cur.isEmpty()) {
            TextView exist = label(c, "已有：" + String.join("、", cur), 11, C_SUB);
            exist.setPadding(dp(c, 2), dp(c, 8), dp(c, 2), 0);
            form.addView(exist);
        }
        showFormDialog("添加关注关键词", "命中热榜标 ★，可在「关注」中只看命中内容", form, "添加", () -> {
            String kw = et.getText().toString().trim();
            if (kw.isEmpty()) { toast("请输入关键词"); return; }
            QuickSearchDailyHot.addFollowKeyword(c, kw);
            toast("已添加：" + kw);
            render();
        });
    }
}
