package ru.queuejw.lumetro.web;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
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
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * v7.40: 「新闻」tab — 移植 DailyHot（HY-hyden/DailyHot）六大平台热榜。
 * 纯原生 View，数据与交互全部由 QuickSearchDailyHot 提供，零 Compose/Room、零模型 token。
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
            "关注", "聚合", "收藏", "感想", "历史", "关键词",
    };
    private static final String[] FILTER_KEYS = {
            "all", "weibo", "baidu", "douyin", "toutiao", "bilibili", "thepaper",
            "follow", "cluster", "favorite", "note", "history", "keywords",
    };
    private static final String PREF_FILTER = "lumetro_news_filter";

    /** 由 WebConsoleActivity.onActivityResult 分发文件选择结果。 */
    public static final int REQ_BACKUP_EXPORT = 4103;
    public static final int REQ_BACKUP_IMPORT = 4104;
    public static final int REQ_NOTES_EXPORT = 4105;
    private static NewsTabController lastInstance;

    private final Context c;
    private final LinearLayout chatList;
    private final TextView chatStatus;
    private final TextView clearBtn;
    private final EditText input;
    private final BooleanSupplier isActive;
    private final Consumer<String> aiChatSender;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private String filter = "全部";
    private String query = "";
    private String historyDate = "";
    private String noteTag = "";
    private boolean onlyFollowed = false;
    private boolean loading = false;
    private QuickSearchDailyHot.Outcome outcome;
    private Runnable fetchTask;

    public NewsTabController(Context c, LinearLayout chatList, TextView chatStatus,
                             TextView clearBtn, EditText input, BooleanSupplier isActive,
                             Consumer<String> aiChatSender) {
        this.c = c;
        this.chatList = chatList;
        this.chatStatus = chatStatus;
        this.clearBtn = clearBtn;
        this.input = input;
        this.isActive = isActive;
        this.aiChatSender = aiChatSender;
        lastInstance = this;
        try {
            String saved = c.getSharedPreferences(PREF_FILTER, Context.MODE_PRIVATE)
                    .getString("filter", "全部");
            filter = java.util.Arrays.asList(FILTERS).contains(saved) ? saved : "全部";
            onlyFollowed = QuickSearchDailyHot.settings(c).optBoolean("onlyFollowed", false);
        } catch (Throwable ignored) {}
    }

    /** v7.42: 转发系统文件选择器结果（导出/导入加密备份、导出感想 Markdown）。 */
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

    /** 切到新闻 tab 时调用：显示缓存并按需后台刷新。 */
    public void activate() {
        if (chatStatus != null) chatStatus.setText("●  今日热榜 · 六源聚合");
        if (clearBtn != null) clearBtn.setText("刷新");
        try { QuickSearchDailyHotScheduler.ensureScheduled(c); } catch (Throwable ignored) {}
        outcome = QuickSearchDailyHot.cached(c);
        render();
        if (outcome.getItems().isEmpty()
                || QuickSearchDailyHot.cacheAgeMs(c) >= QuickSearchDailyHot.CACHE_TTL_MS) {
            refresh(false);
        }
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
        if (!noteTag.isEmpty()) { noteTag = ""; render(); return true; }
        if (onlyFollowed) { onlyFollowed = false; QuickSearchDailyHot.setSetting(c, "onlyFollowed", false); render(); return true; }
        if (!"全部".equals(filter) || !historyDate.isEmpty()) {
            setFilter("全部");
            return true;
        }
        return false;
    }

    private void setFilter(String f) {
        filter = f;
        historyDate = "";
        noteTag = "";
        try {
            c.getSharedPreferences(PREF_FILTER, Context.MODE_PRIVATE)
                    .edit().putString("filter", f).apply();
        } catch (Throwable ignored) {}
        render();
        if ("历史".equals(f) && QuickSearchDailyHot.historyDates(c).isEmpty()) {
            refresh(false);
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
                    render();
                    toast("热榜抓取失败：" + t.getMessage());
                });
                return;
            }
            ui.post(() -> {
                if (!isActive.getAsBoolean()) return;
                loading = false;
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
        chatList.removeAllViews();
        chatList.addView(buildFilterBar());
        chatList.addView(buildStatusRow());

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
        if ("历史".equals(filter)) {
            renderHistory();
            return;
        }
        List<QuickSearchDailyHot.HotItem> base = sourceItems();
        String q = query.toLowerCase(Locale.ROOT);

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
        List<String> keywords = QuickSearchDailyHot.followKeywords(c);
        if ("收藏".equals(filter)) {
            rows.addAll(QuickSearchDailyHot.favoriteItems(c));
        } else if ("感想".equals(filter)) {
            chatList.addView(buildNoteToolbar());
            java.util.Set<String> noted = new java.util.HashSet<>(QuickSearchDailyHot.notedKeys(c));
            java.util.LinkedHashMap<String, QuickSearchDailyHot.HotItem> lookup = new java.util.LinkedHashMap<>();
            for (QuickSearchDailyHot.HotItem it : base) lookup.put(it.getKey(), it);
            for (QuickSearchDailyHot.HotItem it : QuickSearchDailyHot.favoriteItems(c)) lookup.put(it.getKey(), it);
            for (String k : noted) if (lookup.containsKey(k)) rows.add(lookup.get(k));
            // 历史快照中写过感想但今日未上榜的条目
            for (String d : QuickSearchDailyHot.historyDates(c)) {
                for (QuickSearchDailyHot.HotItem it : QuickSearchDailyHot.historyItems(c, d)) {
                    if (noted.contains(it.getKey()) && !lookup.containsKey(it.getKey())) {
                        lookup.put(it.getKey(), it); rows.add(it);
                    }
                }
            }
            if (!noteTag.isEmpty()) {
                List<QuickSearchDailyHot.HotItem> tagged = new ArrayList<>();
                for (QuickSearchDailyHot.HotItem it : rows) {
                    if (QuickSearchDailyHot.getNoteTags(c, it.getKey()).contains(noteTag)) tagged.add(it);
                }
                rows = tagged;
            }
            if (!q.isEmpty()) {
                List<QuickSearchDailyHot.HotItem> hit = new ArrayList<>();
                for (QuickSearchDailyHot.HotItem it : rows) {
                    String body = QuickSearchDailyHot.getNote(c, it.getKey()).toLowerCase(Locale.ROOT);
                    String tg = String.join(" ", QuickSearchDailyHot.getNoteTags(c, it.getKey())).toLowerCase(Locale.ROOT);
                    if (it.getTitle().toLowerCase(Locale.ROOT).contains(q) || body.contains(q) || tg.contains(q)) hit.add(it);
                }
                rows = hit;
            }
        } else {
            for (QuickSearchDailyHot.HotItem it : base) {
                if (("关注".equals(filter) || onlyFollowed)
                        && !QuickSearchDailyHot.matchesFollow(it.getTitle(), keywords)) continue;
                rows.add(it);
            }
            if ("关注".equals(filter) || onlyFollowed) {
                rows = QuickSearchDailyHot.sortByNormalizedHeat(rows);
            }
            if (!q.isEmpty()) {
                List<QuickSearchDailyHot.HotItem> filtered = new ArrayList<>();
                for (QuickSearchDailyHot.HotItem it : rows) {
                    if (it.getTitle().toLowerCase(Locale.ROOT).contains(q)
                            || it.getSourceName().contains(q)
                            || (it.getTags() != null && it.getTags().toLowerCase(Locale.ROOT).contains(q))
                            || QuickSearchDailyHot.getFavoriteNote(c, it.getKey()).toLowerCase(Locale.ROOT).contains(q)
                            || QuickSearchDailyHot.getNote(c, it.getKey()).toLowerCase(Locale.ROOT).contains(q)) filtered.add(it);
                }
                rows = filtered;
            }
        }
        if ("收藏".equals(filter) && !q.isEmpty()) {
            List<QuickSearchDailyHot.HotItem> hit = new ArrayList<>();
            for (QuickSearchDailyHot.HotItem it : rows) {
                if (it.getTitle().toLowerCase(Locale.ROOT).contains(q)
                        || it.getSourceName().contains(q)
                        || QuickSearchDailyHot.getFavoriteNote(c, it.getKey()).toLowerCase(Locale.ROOT).contains(q)) hit.add(it);
            }
            rows = hit;
        }
        if (rows.isEmpty()) {
            addEmpty("暂无热榜内容" + (q.isEmpty() ? "\n点右上角「刷新」抓取" : "（" + query + "）"));
            return;
        }
        for (QuickSearchDailyHot.HotItem it : rows) chatList.addView(buildHotRow(it, keywords));
    }

    /** 按当前筛选返回原始热榜列表（按热度降序，同源保持 rank）。 */
    private List<QuickSearchDailyHot.HotItem> sourceItems() {
        List<QuickSearchDailyHot.HotItem> base = outcome == null ? new ArrayList<>() : outcome.getItems();
        String fk = FILTER_KEYS[filterIndex()];
        List<QuickSearchDailyHot.HotItem> out = new ArrayList<>();
        for (QuickSearchDailyHot.HotItem it : base) {
            if (fk.equals("all") || fk.equals(it.getSource())) out.add(it);
        }
        // 上游百度/澎湃等接口部分条目不带 hotScore（heat=0），排序按名次补位，展示仍不伪造热度
        out.sort((a, b) -> Long.compare(sortHeat(b), sortHeat(a)));
        return out;
    }

    private static long sortHeat(QuickSearchDailyHot.HotItem it) {
        return it.getHeat() > 0
                ? it.getHeat()
                : (QuickSearchDailyHot.MAX_PER_SOURCE - it.getRank() + 1) * 1000L;
    }

    private void renderHistory() {
        List<String> dates = QuickSearchDailyHot.historyDates(c);
        if (!query.isEmpty()) {
            List<QuickSearchDailyHot.HotItem> hits = QuickSearchDailyHot.searchHistory(c, query, 60);
            if (hits.isEmpty()) { addEmpty("历史中没有匹配「" + query + "」的热榜"); return; }
            for (QuickSearchDailyHot.HotItem it : hits) chatList.addView(buildHotRow(it, QuickSearchDailyHot.followKeywords(c)));
            return;
        }
        if (dates.isEmpty()) { addEmpty("暂无历史快照\n抓取一次后自动按日期保存（最近 14 天）"); return; }
        LinearLayout dateRow = new LinearLayout(c);
        dateRow.setOrientation(LinearLayout.HORIZONTAL);
        HorizontalScrollView hs = new HorizontalScrollView(c);
        hs.setHorizontalScrollBarEnabled(false);
        if (historyDate.isEmpty() || !dates.contains(historyDate)) historyDate = dates.get(0);
        for (String d : dates) {
            TextView chip = label(c, d, 11, d.equals(historyDate) ? 0xFFFFFFFF : C_SUB);
            chip.setPadding(dp(c, 9), dp(c, 6), dp(c, 9), dp(c, 6));
            chip.setBackground(cardBg(d.equals(historyDate) ? C_ACCENT : C_CARD, 7));
            chip.setOnClickListener(v -> { historyDate = d; render(); });
            dateRow.addView(chip);
        }
        hs.addView(dateRow);
        chatList.addView(hs);
        List<QuickSearchDailyHot.HotItem> items = QuickSearchDailyHot.historyItems(c, historyDate);
        TextView head = label(c, historyDate + " · " + items.size() + " 条", 11, C_SUB);
        head.setPadding(dp(c, 4), dp(c, 8), dp(c, 4), dp(c, 4));
        chatList.addView(head);
        items.sort((a, b) -> Integer.compare(a.getRank(), b.getRank()));
        for (QuickSearchDailyHot.HotItem it : items) chatList.addView(buildHotRow(it, QuickSearchDailyHot.followKeywords(c)));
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
        // v7.42: 只看关注开关（对应上游 TodayScreen.toggleOnlyFollowed），开启后按归一化热度排序
        if (!QuickSearchDailyHot.followKeywords(c).isEmpty() && !"关注".equals(filter)) {
            TextView only = label(c, onlyFollowed ? "✓只看关注" : "只看关注", 11,
                    onlyFollowed ? 0xFFFFFFFF : C_SUB);
            only.setGravity(Gravity.CENTER);
            only.setSingleLine(true);
            only.setPadding(dp(c, 9), dp(c, 5), dp(c, 9), dp(c, 5));
            only.setBackground(cardBg(onlyFollowed ? 0xFF3D7A5E : C_CARD, 7));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(c, 6);
            only.setLayoutParams(lp);
            only.setOnClickListener(v -> {
                onlyFollowed = !onlyFollowed;
                QuickSearchDailyHot.setSetting(c, "onlyFollowed", onlyFollowed);
                render();
            });
            bar.addView(only);
        }
        HorizontalScrollView hs = new HorizontalScrollView(c);
        hs.setHorizontalScrollBarEnabled(false);
        hs.addView(bar);
        return hs;
    }

    /** v7.42: 感想标签筛选条 + 随机回顾 + 导出 Markdown（对应 NotesScreen）。 */
    private View buildNoteToolbar() {
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(c, 6), dp(c, 4), dp(c, 6), dp(c, 2));
        LinearLayout top = new LinearLayout(c);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView stat = label(c, "感想 " + QuickSearchDailyHot.notedKeys(c).size() + " 条", 10, C_SUB);
        top.addView(stat, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView random = label(c, "随机回顾", 10, 0xFF9DB4FF);
        random.setPadding(dp(c, 8), dp(c, 3), dp(c, 8), dp(c, 3));
        random.setOnClickListener(v -> {
            List<QuickSearchDailyHot.NoteRecord> all = QuickSearchDailyHot.noteEntries(c);
            if (all.isEmpty()) { toast("还没有感想"); return; }
            QuickSearchDailyHot.NoteRecord pick = all.get(new Random().nextInt(all.size()));
            toast("随机回顾：" + pick.getTitle());
            showNoteDialog(findHotItem(pick.getKey(), all));
        });
        top.addView(random);
        TextView export = label(c, "导出 MD", 10, 0xFF9DB4FF);
        export.setPadding(dp(c, 8), dp(c, 3), dp(c, 2), dp(c, 3));
        export.setOnClickListener(v -> {
            if (QuickSearchDailyHot.noteEntries(c).isEmpty()) { toast("还没有感想可导出"); return; }
            try {
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("text/markdown");
                i.putExtra(Intent.EXTRA_TITLE, "DailyHot-notes.md");
                ((Activity) c).startActivityForResult(i, REQ_NOTES_EXPORT);
            } catch (Throwable t) { toast("无法打开保存对话框"); }
        });
        top.addView(export);
        box.addView(top);
        List<String> tags = QuickSearchDailyHot.allNoteTags(c);
        if (!tags.isEmpty()) {
            LinearLayout row = new LinearLayout(c);
            row.setOrientation(LinearLayout.HORIZONTAL);
            HorizontalScrollView hs = new HorizontalScrollView(c);
            hs.setHorizontalScrollBarEnabled(false);
            TextView allTag = label(c, "全部标签", 10, noteTag.isEmpty() ? 0xFFFFFFFF : C_SUB);
            allTag.setPadding(dp(c, 7), dp(c, 3), dp(c, 7), dp(c, 3));
            allTag.setBackground(cardBg(noteTag.isEmpty() ? C_ACCENT : C_CARD, 6));
            allTag.setOnClickListener(v -> { noteTag = ""; render(); });
            row.addView(allTag);
            for (final String t : tags) {
                TextView chip = label(c, "#" + t, 10, t.equals(noteTag) ? 0xFFFFFFFF : C_SUB);
                chip.setPadding(dp(c, 7), dp(c, 3), dp(c, 7), dp(c, 3));
                chip.setBackground(cardBg(t.equals(noteTag) ? C_ACCENT : C_CARD, 6));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.leftMargin = dp(c, 4);
                chip.setLayoutParams(lp);
                chip.setOnClickListener(v -> { noteTag = t.equals(noteTag) ? "" : t; render(); });
                row.addView(chip);
            }
            hs.addView(row);
            box.addView(hs);
        }
        return box;
    }

    /** 从当前数据/快照/收藏中找到指定 key 的条目，供随机回顾编辑。 */
    private QuickSearchDailyHot.HotItem findHotItem(String key, List<QuickSearchDailyHot.NoteRecord> notes) {
        if (outcome != null) {
            for (QuickSearchDailyHot.HotItem it : outcome.getItems()) if (it.getKey().equals(key)) return it;
        }
        for (QuickSearchDailyHot.HotItem it : QuickSearchDailyHot.favoriteItems(c)) {
            if (it.getKey().equals(key)) return it;
        }
        for (String d : QuickSearchDailyHot.historyDates(c)) {
            for (QuickSearchDailyHot.HotItem it : QuickSearchDailyHot.historyItems(c, d)) {
                if (it.getKey().equals(key)) return it;
            }
        }
        for (QuickSearchDailyHot.NoteRecord n : notes) {
            if (n.getKey().equals(key)) return new QuickSearchDailyHot.HotItem(
                    n.getSource().isEmpty() ? "weibo" : n.getSource(), 0, n.getTitle(), 0L,
                    n.getUrl(), n.getDate(), n.getUpdatedAt(), false, "");
        }
        return null;
    }

    private View buildStatusRow() {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(c, 10), dp(c, 4), dp(c, 10), dp(c, 2));
        StringBuilder ok = new StringBuilder();
        StringBuilder fail = new StringBuilder();
        if (outcome != null) {
            for (QuickSearchDailyHot.SourceStatus s : outcome.getStatuses()) {
                if (s.getOk()) ok.append(QuickSearchDailyHot.sourceDisplayName(s.getSource())).append(" ").append(s.getCount()).append(" · ");
                else fail.append(QuickSearchDailyHot.sourceDisplayName(s.getSource())).append(" ");
            }
        }
        String when = outcome != null && outcome.getFetchedAt() > 0
                ? new SimpleDateFormat("HH:mm", Locale.ROOT).format(new Date(outcome.getFetchedAt()))
                : "未抓取";
        TextView left = label(c, "更新 " + when + (loading ? " · 抓取中…" : ""), 10, C_SUB);
        left.setSingleLine(true);
        left.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView right = label(c, fail.length() > 0 ? "失败：" + fail.toString().trim() : "六源正常", 10,
                fail.length() > 0 ? 0xFFD4735A : C_OK);
        right.setSingleLine(true);
        right.setPadding(dp(c, 6), 0, 0, 0);
        row.addView(right);
        return row;
    }

    private View buildHotRow(final QuickSearchDailyHot.HotItem it, List<String> keywords) {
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
        boolean fav = QuickSearchDailyHot.isFavorite(c, it.getKey());
        String note = QuickSearchDailyHot.getNote(c, it.getKey());
        StringBuilder title = new StringBuilder();
        if (followed) title.append("★ ");
        title.append(it.getRank()).append(". ").append(it.getTitle());
        TextView t = label(c, title.toString(), 13, C_TEXT);
        t.setMaxLines(2);
        t.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(t);

        StringBuilder sub = new StringBuilder();
        sub.append(it.getSourceName());
        String heat = QuickSearchDailyHot.formatHeat(it.getHeat());
        if (!heat.isEmpty()) sub.append(" · 热度 ").append(heat);
        String tags = it.getTags() == null ? "" : it.getTags().replace('|', '·');
        if (!tags.isEmpty()) sub.append(" · ").append(tags);
        if (it.getEntertainment()) sub.append(" · 娱乐");
        if (fav) sub.append(" · 已收藏");
        if (!note.isEmpty()) sub.append(" · 有感想");
        String favNote = QuickSearchDailyHot.getFavoriteNote(c, it.getKey());
        if (!favNote.isEmpty()) sub.append(" · 备注：").append(favNote);
        TextView s = label(c, sub.toString(), 10, C_SUB);
        s.setSingleLine(true);
        s.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(s);

        // v7.42: 每条新闻下方「问 AI」——点击直接把标题/来源/热度/链接发到自有 AR 对话
        TextView askAi = label(c, "✦ 问 AI", 10, 0xFF9DB4FF);
        askAi.setPadding(dp(c, 0), dp(c, 4), dp(c, 6), dp(c, 0));
        askAi.setOnClickListener(v -> sendToAiChat(it, null));
        askAi.setOnLongClickListener(v -> { showAskAiDialog(it); return true; });
        LinearLayout actionRow = new LinearLayout(c);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.addView(askAi);
        text.addView(actionRow);

        row.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView arrow = label(c, "›", 16, C_SUB);
        arrow.setPadding(dp(c, 4), 0, 0, 0);
        row.addView(arrow);

        row.setOnClickListener(v -> {
            if ("收藏".equals(filter)) showFavoriteDetail(it);
            else openItem(it);
        });
        row.setOnLongClickListener(v -> onItemLongClick(it));
        return row;
    }

    /** 组装发给自有 AI 对话的上下文（标题/来源/热榜/日期/链接 + 可选提问）。 */
    private String buildAiContext(QuickSearchDailyHot.HotItem it, String question) {
        StringBuilder sb = new StringBuilder();
        String q = question == null || question.trim().isEmpty() ? "请帮我分析这条新闻" : question.trim();
        sb.append(q).append("\n\n");
        sb.append("标题：").append(it.getTitle()).append("\n");
        sb.append("来源：").append(it.getSourceName()).append(" · 排名 ").append(it.getRank());
        String heat = QuickSearchDailyHot.formatHeat(it.getHeat());
        if (!heat.isEmpty()) sb.append(" · 热度 ").append(heat);
        sb.append("\n日期：").append(it.getDate()).append("\n");
        sb.append("链接：").append(it.getUrl());
        return sb.toString();
    }

    private void sendToAiChat(QuickSearchDailyHot.HotItem it, String question) {
        if (aiChatSender == null) { toast("AI 对话通道未就绪"); return; }
        try {
            aiChatSender.accept(buildAiContext(it, question));
            toast("已发到 AI 对话");
        } catch (Throwable t) { toast("发送失败：" + t.getMessage()); }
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

        // v7.42: 设置页集中管理（对应 SettingsScreen）——备份与迁移 + 每日定时快照
        TextView sep = label(c, "本地备份与迁移", 13, C_TEXT);
        sep.setPadding(dp(c, 4), dp(c, 14), dp(c, 4), dp(c, 4));
        box.addView(sep);
        TextView desc = label(c, "备份含历史榜单、收藏与备注、感想与标签、关注关键词；仅存本机，可选密码加密。", 10, C_SUB);
        desc.setPadding(dp(c, 4), 0, dp(c, 4), dp(c, 8));
        box.addView(desc);

        EditText pwd = formField("备份密码（可选，留空不加密）", 1,
                QuickSearchDailyHot.settings(c).optString("backupPassword", ""));
        pwd.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        pwd.setOnFocusChangeListener((v, hasFocus) -> {
            if (!hasFocus) QuickSearchDailyHot.setSetting(c, "backupPassword", pwd.getText().toString());
        });
        box.addView(pwd);

        LinearLayout btns = new LinearLayout(c);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        TextView exp = formButton("导出备份", C_ACCENT, 0xFFFFFFFF, () -> {
            QuickSearchDailyHot.setSetting(c, "backupPassword", pwd.getText().toString());
            try {
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("application/zip");
                i.putExtra(Intent.EXTRA_TITLE, "DailyHot-backup-" + QuickSearchDailyHot.todayInChina() + ".zip");
                ((Activity) c).startActivityForResult(i, REQ_BACKUP_EXPORT);
            } catch (Throwable t) { toast("无法打开保存对话框"); }
        });
        TextView imp = formButton("导入备份", C_ELEVATED, C_TEXT, () -> {
            QuickSearchDailyHot.setSetting(c, "backupPassword", pwd.getText().toString());
            try {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                ((Activity) c).startActivityForResult(i, REQ_BACKUP_IMPORT);
            } catch (Throwable t) { toast("无法打开文件选择器"); }
        });
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        btns.addView(exp, bp);
        LinearLayout.LayoutParams bp2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        bp2.leftMargin = dp(c, 8);
        btns.addView(imp, bp2);
        box.addView(btns);

        final boolean snapOn = QuickSearchDailyHot.dailySnapshotEnabled(c);
        TextView snap = label(c, snapOn ? "✓ 每日 21:00 自动快照：已开启" : "每日 21:00 自动快照：已关闭", 11,
                snapOn ? C_OK : C_SUB);
        snap.setPadding(dp(c, 4), dp(c, 12), dp(c, 4), dp(c, 4));
        snap.setOnClickListener(v -> {
            boolean next = !QuickSearchDailyHot.dailySnapshotEnabled(c);
            QuickSearchDailyHot.setSetting(c, "dailySnapshot", next);
            if (next) QuickSearchDailyHotScheduler.ensureScheduled(c);
            else QuickSearchDailyHotScheduler.cancel(c);
            toast(next ? "已开启每日 21:00 自动快照" : "已关闭定时快照");
            render();
        });
        box.addView(snap);
        return box;
    }

    /** 对应 DailyHotNavHost.openArticle：先拉起该平台官方 App，失败则打开内嵌 WebView 阅读器。 */
    private void openItem(QuickSearchDailyHot.HotItem it) {
        if (QuickSearchDailyHotLauncher.openExternalApp(c, it.getUrl(), it.getTitle())) {
            try { WebConsoleActivity.collapseFloat(); } catch (Throwable ignored) {}
            return;
        }
        NewsArticleReader.show(c, it.getUrl(), it.getTitle());
    }

    private boolean onItemLongClick(final QuickSearchDailyHot.HotItem it) {
        final boolean fav = QuickSearchDailyHot.isFavorite(c, it.getKey());
        final String note = QuickSearchDailyHot.getNote(c, it.getKey());
        List<String> items = new ArrayList<>();
        List<Runnable> handlers = new ArrayList<>();
        items.add("打开原链接");
        handlers.add(() -> openItem(it));
        items.add("用浏览器打开");
        handlers.add(() -> {
            try { WebConsoleActivity.collapseFloat(); } catch (Throwable ignored) {}
            if (!QuickSearchDailyHotLauncher.openBrowser(c, it.getUrl())) toast("无法打开浏览器");
        });
        items.add("✦ 问 AI（发给 AR 对话）");
        handlers.add(() -> showAskAiDialog(it));
        items.add("问豆包");
        handlers.add(() -> showAskDoubaoDialog(it));
        items.add(fav ? "取消收藏" : "收藏");
        handlers.add(() -> {
            boolean now = QuickSearchDailyHot.toggleFavorite(c, it);
            toast(now ? "已收藏" : "已取消收藏");
            render();
        });
        if (fav) {
            items.add("编辑收藏备注");
            handlers.add(() -> showFavoriteDetail(it));
        }
        items.add(note.isEmpty() ? "写感想" : "编辑感想");
        handlers.add(() -> showNoteDialog(it));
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

    private void showFormDialog(String title, String subtitle, View form, Runnable onOk) {
        showFormDialog(title, subtitle, form, "保存", onOk);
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
        TextView cancel = formButton("取消", C_CARD, C_SUB, () -> {});
        actions.addView(cancel);
        TextView ok = formButton(okText, C_ACCENT, 0xFFFFFFFF, onOk);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(c, 8);
        ok.setLayoutParams(lp);
        actions.addView(ok);
        root.addView(actions);
        WebConsoleActivity.showFloatingDialog(new AlertDialog.Builder(c).setView(root));
    }

    private void showNoteDialog(final QuickSearchDailyHot.HotItem it) {
        if (it == null) return;
        String k = it.getKey();
        EditText et = formField("写下这条新闻的感想…", 4, QuickSearchDailyHot.getNote(c, k));
        EditText tags = formField("标签（逗号或空格分隔，如：AI,政策）", 1,
                String.join("，", QuickSearchDailyHot.getNoteTags(c, k)));
        LinearLayout form = new LinearLayout(c);
        form.setOrientation(LinearLayout.VERTICAL);
        form.addView(et);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.topMargin = dp(c, 8);
        form.addView(tags, tp);
        showFormDialog("新闻感想", it.getTitle(), form, () -> {
            QuickSearchDailyHot.saveNoteWithTags(c, it, et.getText().toString(), tags.getText().toString());
            toast("感想已保存");
            render();
        });
    }

    /** v7.42: 收藏详情 + 备注编辑（对应 FavoriteDetailScreen）。 */
    private void showFavoriteDetail(final QuickSearchDailyHot.HotItem it) {
        if (it == null) return;
        String k = it.getKey();
        String heat = QuickSearchDailyHot.formatHeat(it.getHeat());
        String sub = it.getSourceName() + " · 排名 " + it.getRank()
                + (heat.isEmpty() ? "" : " · 热度 " + heat) + " · " + it.getDate();
        EditText et = formField("给这条收藏写备注…", 4, QuickSearchDailyHot.getFavoriteNote(c, k));
        LinearLayout form = new LinearLayout(c);
        form.setOrientation(LinearLayout.VERTICAL);
        form.addView(et);
        showFormDialog("收藏详情", sub + "\n" + it.getTitle(), form, "保存备注", () -> {
            QuickSearchDailyHot.saveFavoriteNote(c, it, et.getText().toString());
            toast("备注已保存");
            render();
        });
    }

    /** v7.42: 把标题/来源/热度/链接连同自定义问题直接发到自有 AI 对话（AR 对话框）。 */
    private void showAskAiDialog(final QuickSearchDailyHot.HotItem it) {
        EditText et = formField("你想问什么？（留空则默认请 AI 分析这条新闻）", 3, "");
        LinearLayout form = new LinearLayout(c);
        form.setOrientation(LinearLayout.VERTICAL);
        form.addView(et);
        TextView tip = label(c, "发送时自动附上标题、来源、榜单热度、日期与链接", 10, C_SUB);
        tip.setPadding(dp(c, 2), dp(c, 6), dp(c, 2), 0);
        form.addView(tip);
        showFormDialog("✦ 问 AI", it.getTitle(), form, "发给 AI", () ->
                sendToAiChat(it, et.getText().toString()));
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
        showFormDialog("添加关注关键词", "命中热榜标 ★，可在「关注」中只看命中内容", form, () -> {
            String kw = et.getText().toString().trim();
            if (kw.isEmpty()) { toast("请输入关键词"); return; }
            QuickSearchDailyHot.addFollowKeyword(c, kw);
            toast("已添加：" + kw);
            render();
        });
    }

    /** 移植 AskDoubaoDialog + DoubaoLauncher：问题附新闻标题/来源/热度/链接发给豆包，失败回退剪贴板。 */
    private void showAskDoubaoDialog(final QuickSearchDailyHot.HotItem it) {
        EditText et = formField("你想问什么？", 3, "");
        LinearLayout form = new LinearLayout(c);
        form.setOrientation(LinearLayout.VERTICAL);
        form.addView(et);
        TextView tip = label(c, "发送时自动附上标题、来源、榜单热度与链接", 10, C_SUB);
        tip.setPadding(dp(c, 2), dp(c, 6), dp(c, 2), 0);
        form.addView(tip);
        showFormDialog("问豆包", it.getTitle(), form, "发给豆包", () -> {
            String question = et.getText().toString().trim();
            if (question.isEmpty()) { toast("请输入问题"); return; }
            boolean ok = QuickSearchDailyHotLauncher.askDoubao(c, it, question);
            toast(ok ? "已发给豆包" : "豆包未安装，已复制提问内容");
        });
    }
}
