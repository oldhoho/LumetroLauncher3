package ru.queuejw.lumetro.web;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * v4.2: 原生专用槽面板 —— 本机搜索(槽0) 与 手机控制上半部任务复用面板(槽2)。
 * 设计要点：
 *  - 纯原生 View，不加载 WebView、无会话、零 token。
 *  - 数据来自已鉴权的后端，通过 JS Bridge 由 WebView 的 api() 拉取后回传
 *    （原生 HTTP 无凭证会被 401，故所有数据走 WebView，不走原生 HTTP）。
 *  - 匹配算法与 AppListPanel 严格一致（完全命中 + 首字母/T9 + 积分）。
 */
public final class SlotPanels {

    /** 宿主回调：面板把用户动作抛回 Activity，由后者经 WebView 执行（复用/执行/换会话）。 */
    public interface Host {
        Context context();
        /** 启动应用 */
        void launchApp(String pkg, String name);
        /** 复用收藏/历史任务文本：注入手机控制槽 WebView 的 #prompt 并聚焦 */
        void reusePrompt(String text);
        /** 打开历史会话 */
        void openSession(String sid);
        /** 执行快捷指令模块（走 WebView api() 的 /api/skills/test live） */
        void runShortcut(JSONObject skill);
        /** 面板需要数据：通知 Activity 经 WebView api() 拉取 config/sessions/skills 回传 */
        void requestData();
        /** v4.4: 本机搜索框末尾字母 token → 工作台底部浮层实时应用匹配 */
        void submitAppQuery(String token);
        /** v4.5: 打开快捷编辑器（九键长按能力迁移而来） */
        void openShortcutEditor();
        /** v4.8: 离线回放一个收藏任务的完整对话（弹窗、纯本地、零 token） */
        void replayTask(String id);
        /** v5.2: 直接真实执行一个任务的录制流程（不经回放弹窗，零 token） */
        void executeTaskFlow(String id);
        /** v5.2: 流程审查——展示并手动调整任务的步骤（原生可编辑列表，零 token） */
        void reviewTaskFlow(String id);
        /** v6.8: 快捷任务专属微调——直接编辑快捷自身烘焙的步骤（删/改等待/排序），零 token。
         *  key=数字键"0".."9" 或自由快捷 id；free 区分两类绑定。 */
        void tuneShortcutFlow(String key, boolean free);
        /** v5.2: 重命名一个任务/快捷的标题 */
        void renameTask(String id, String newTitle);
        /** v5.2: 重命名一个快捷（数字键或自由快捷），key 形如 "0".."9" 或自由 id */
        void renameShortcut(String key, boolean free, String newTitle);
        /** v6.66: 本地搜索栏回车发送指令给手机控制（device 模式，真实操控手机） */
        void sendDeviceCommand(String text);
        /** v6.74: 输入栏右侧发送按钮——把文字发到「AI对话」槽（chat 纯对话）并切到其界面 */
        void sendToAiChat(String text);
        /** v7.43: 新闻「✦ 问 AI」——联网裸连、一次性会话离开销毁 */
        default void sendNewsAskToAiChat(String text) { sendToAiChat(text); }
        /** v6.66: 侧边汉堡栏——历史记录入口 */
        void openHistoryPanel();
        /** v6.66: 侧边汉堡栏——手动编程入口 */
        void startManualProgramming();
        /** v6.66: 侧边汉堡栏——控制台入口 */
        void openConsole();
        /** v6.72: 侧边汉堡栏——启动器设置入口 */
        void openLauncherSettings();
        /** v6.67: 汉堡栏内嵌历史面板——收藏归档任务到快捷栏 */
        void favoriteHistoryTask(String id);
        /** v6.67: 汉堡栏内嵌历史面板——查看失败任务详情 */
        void showFailedTaskDetail(String id);
        /** v6.69: 任务记录——导出调试反馈 */
        void exportTaskLog();
        /** v6.69: 任务记录——清空失败记录 */
        void clearFailedTasks();
        /** v6.69: 任务记录——清空调试数据 */
        void clearDebugData();
        /** v6.69: 任务记录——读取/切换调试记录开关，返回切换后状态 */
        boolean getDebugRecordState();
        boolean toggleDebugRecord();
        /** v6.69: 任务记录——读取/切换诊断完整反馈，返回切换后状态 */
        boolean getDiagFullState();
        boolean toggleDiagFull();
        /** v7.18: AI窗外观 DIY 背景图选择 / 状态 / 清除（在浮层内直接完成，无需跳 Activity） */
        void pickStyleImage(String key);
        boolean hasStyleImage(String key);
        void clearStyleImage(String key);
        /** v6.69: 任务记录——任务经验 JSON */
        String getSearchExpJson();
        /** v6.69: 任务记录——清空任务经验，返回是否成功 */
        boolean clearSearchExpData();
    }

    private static int dp(Context c, int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics()));
    }

    // v6.85: 暗色精简配色——四级灰度阶梯 + 降级强调蓝，去 emoji 视觉噪音。
    //  工单：简洁明了 / 整体暗色 / 榨干空间 / 与微信输入法深色键盘衔接。
    private static final int C_BG = 0xFF0C0C0E;          // 主背景：近纯黑，更沉浸
    private static final int C_CARD = 0xFF17171A;        // 区块/卡片：比背景高一档
    private static final int C_ELEVATED = 0xFF1E2023;    // 输入栏/ elevated：与微信键盘背景同色，弹键无割裂
    private static final int C_ACCENT = 0xFF5573E8;      // 强调蓝：降饱和，仅关键点点缀
    private static final int C_TEXT = 0xFFECECF0;
    private static final int C_SUB = 0xFF92929B;
    private static final int C_OK = 0xFF4BB58C;          // 成功绿
    // v6.66: 原生对话区配色（v6.85 同步压暗）
    private static final int C_USER_BUBBLE = 0xFF232A44;
    private static final int C_AI_BUBBLE = 0xFF1E1E22;
    private static final int C_DRAWER_BG = 0xFF121215;

    private static TextView label(Context c, String text, int size, int color) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        t.setTextColor(color);
        return t;
    }

    // ====================================================================
    // 槽0：本机搜索面板（原生）
    // 顶部 tab（应用/全局/文件/新闻，后三个占位）+ 中部结果列表 + 底部搜索框
    // ====================================================================
    public static final class SearchPanel {
        private final Context c;
        private final Host host;
        // v4.4: 上方改为「快捷界面」——九键长按绑定的 0-9 快捷键，点击即触发。
        private final LinearLayout shortcutGrid;
        private android.widget.ScrollView shortcutScroll; // v5.6: 倒序渲染后滚动到底，让高匹配贴输入框
        private final EditText input;
        // v6.82: 缓存「最后输入的非空文本」——点 AI 按钮时输入框可能已被触摸清空逻辑
        // （dispatchTouchEvent ACTION_UP 的 post 清屏）或失焦清空抢先清掉，导致 onClick
        // 读到的 text 为空、sendToAiChat("") 只跳转不发送。这里兜底，确保用户输入的文字不丢。
        private String lastTypedText = "";
        private long lastTypedAtMs = 0L;
        private final TextView[] tabs = new TextView[4];
        private final String[] tabNames = {"快捷", "全局", "文件", "新闻"};
        private int activeTab = 0;
        private static final String PREF_SEARCH_TAB = "lumetro_search_active_tab";
        // v5.1.1: 触摸清空标记 —— 非输入框点击/滑动只在抬手后清空，
        // 且清空时不重建快捷列表，避免 ACTION_DOWN 重建打断 onClick/onLongClick。
        private boolean pendingTouchClear = false;
        private boolean suppressShortcutRender = false;

        // ============ v6.66: 原生对话区 + 侧边汉堡栏 ============
        private LinearLayout chatList;                 // 对话气泡容器（user/assistant）
        private android.widget.ScrollView chatScroll;  // 顶部约5行高滚动对话区
        private NewsPullRefresh newsPullRefresh;       // v7.44: 新闻页顶部下拉刷新容器
        private LinearLayout chatWrap;                  // 对话区外层（含分割线），无对话时隐藏
        private final java.util.List<String> renderedChatSignatures = new java.util.ArrayList<>();
        private final java.util.Set<Integer> expandedTaskSeqs = new java.util.HashSet<>(); // 手动展开的旧任务
        private int lastRenderedCurrentSeq = -1;       // 当前任务序号变化 → 自动展开它、折叠旧的
        private android.widget.FrameLayout drawerRoot; // 侧边抽屉根（覆盖整个面板）
        private View drawerMask;                       // 半透明遮罩
        private View drawerPanel;                      // 抽屉面板（从左侧滑入）
        private boolean drawerOpen = false;
        private Runnable chatListener;                 // AiConsoleClient 消息变化回调（Java Runnable 桥接）
        private android.widget.TextView chatStatus;    // 运行态提示（运行中/失败）
        // v6.67: 汉堡栏内嵌历史面板（折叠展开）
        private LinearLayout historySection;           // 历史区容器（标题行+列表）
        private LinearLayout historyListBox;           // 历史任务列表（折叠/展开）
        private android.widget.TextView historyArrow; // 折叠箭头 ▾/▸
        private boolean historyExpanded = false;
        // v6.85: 抽屉「该折叠的折叠」——各分组独立折叠态，默认全部收起。
        //  用 boolean[] 让可折叠卡片在自身生命周期内持有状态（点标题只切显隐、不整体重建）。
        private final boolean[] expandedExp = {false};  // 任务经验
        private final boolean[] expArchive = {false};   // 任务归档
        private final boolean[] expDiag = {false};      // 反馈与诊断
        private final boolean[] expClean = {false};     // 清理数据
        private boolean expMore = false;                // 更多入口（手动编程/控制台/设置）
        private android.widget.ScrollView historyScroll;
        // v7.09: 原生背景透明度由 WebConsoleActivity.applyNativePanelAlpha 统一遍历处理，
        // 此处不再单独缩放 inputBox，避免与统一遍历叠加造成二次透明。
        private FrameLayout inputBox;
        // v7.18: DIY 顶部/底部 UI 引用
        private LinearLayout tabRow;
        private LinearLayout chatHeader;
        private View chatDivider;
        private LinearLayout inputRow;
        private TextView aiSendBtn;
        private float panelAlpha = 1.0f;
        private float menuAlpha = 1.0f;
        // v7.25: Quick Search「全局」/「文件」tab 实时检索（120ms 防抖 + 后台线程，绝不阻塞 UI）
        private final android.os.Handler globalHandler = new android.os.Handler(android.os.Looper.getMainLooper());
        private Runnable globalQueryTask;
        private TextView globalClearBtn;
        private String lastGlobalQuery = "";
        // v7.28: 移植 Quick Search 按类型分组折叠逻辑（原项目 ExpandableResultsCard / SectionRenderingState）
        private final java.util.List<com.tk.quicksearch.QuickSearchBridge.Row> lastResultRows =
                new java.util.ArrayList<>();
        // v7.29: 默认各分区折叠到默认条数（应用 2 行网格 / 其余 2-6 条），点标题或「展开更多」展开全部
        private final java.util.Set<String> collapsedSections =
                new java.util.HashSet<>(java.util.Arrays.asList(SECTION_KINDS));
        private int lastResultTab = -1;
        /** v7.31: 空输入建议区顶部管理条（书签增删导入导出 / 清空历史）。 */
        private View suggestionsHeader = null;
        /** v7.40: 「新闻」tab — DailyHot 六源热榜控制器。 */
        private NewsTabController newsTab;
        /** v7.45: 卡片式拖拽切页根视图与动画。 */
        private View panelRoot;
        private android.animation.ValueAnimator dragAnim;
        /** v7.48: 邻接页预览层（跟手从边缘滑入，松手整页衔接，消除切页割裂）。 */
        private LinearLayout neighborPreview;
        private int neighborSide = 1;

        public void setPanelAlpha(float alpha) {
            panelAlpha = Math.min(Math.max(alpha, 0.3f), 1.0f);
        }

        /** v7.13: 汉堡侧边栏属次级图层，独立受「窗内次级菜单透明度」控制，
         *  与主底板透明度解耦；文字/图标前景不动。 */
        public void setMenuAlpha(float alpha) {
            menuAlpha = Math.min(Math.max(alpha, 0.3f), 1.0f);
            if (drawerPanel != null) {
                int a = Math.round(menuAlpha * ((C_DRAWER_BG >>> 24) & 0xFF));
                drawerPanel.setBackgroundColor((a << 24) | (C_DRAWER_BG & 0x00FFFFFF));
            }
            if (drawerMask != null) {
                int a = Math.round(menuAlpha * 0x99);
                drawerMask.setBackgroundColor(a << 24);
            }
        }

        /** v7.17: 从汉堡栏进入 AI悬浮窗外观设置（快捷栏 / 上方对话框分区）。 */
        private void openFloatStyle(String section) {
            try {
                c.startActivity(new android.content.Intent(c,
                        ru.queuejw.lumetro.components.freeform.AiFloatStyleActivity.class)
                        .putExtra(ru.queuejw.lumetro.components.freeform.AiFloatStyleActivity.EXTRA_SECTION, section));
            } catch (Throwable ignored) {}
        }

        /** 按底色、不透明度与背景图构造 DIY 背景。 */
        private android.graphics.drawable.Drawable diyBg(String colorHex, int alpha, String imageKey) {
            int rgb = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                    .colorOf(colorHex) & 0x00FFFFFF;
            android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
            gd.setColor((Math.round(alpha * 2.55f) << 24) | rgb);
            android.graphics.drawable.Drawable img = ru.queuejw.lumetro.components.freeform.StyleImageStore.INSTANCE
                    .background(c, imageKey, alpha);
            return img == null ? gd : new android.graphics.drawable.LayerDrawable(
                    new android.graphics.drawable.Drawable[]{gd, img});
        }

        private void setDiyBackground(View v, android.graphics.drawable.Drawable bg, int cornerDp) {
            if (v == null) return;
            if (cornerDp > 0 && bg instanceof android.graphics.drawable.GradientDrawable) {
                ((android.graphics.drawable.GradientDrawable) bg).setCornerRadius(dp(c, cornerDp));
            }
            v.setBackgroundDrawable(bg);
        }

        /** v7.18: 应用 AI悬浮窗外观 DIY（上方对话框 / 快捷栏 / 顶部标签栏 / 状态栏 / 底部输入栏）。 */
        public void applyAppearance() {
            if (chatWrap == null || shortcutScroll == null) return;
            final ru.queuejw.lumetro.components.freeform.WorkbenchStyle style =
                    new ru.queuejw.lumetro.components.freeform.WorkbenchStyle(c);
            final ru.queuejw.lumetro.components.freeform.StyleImageStore store =
                    ru.queuejw.lumetro.components.freeform.StyleImageStore.INSTANCE;

            // ① 上方对话框（原「AI 栏」）
            android.graphics.drawable.Drawable chatBg = diyBg(style.getAiBarColor(), 100, store.AI_BAR);
            int chatTextColor = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                    .colorOf(style.getAiBarTextColor());
            chatWrap.setBackgroundDrawable(chatBg);
            chatScroll.setBackgroundDrawable(chatBg);
            if (newsPullRefresh != null) {
                newsPullRefresh.setHeaderBackground(chatBg);
                newsPullRefresh.setHeaderTextColor(chatTextColor);
            }
            applyTextColorTree(chatWrap, chatTextColor);
            chatWrap.setVisibility(style.getAiBarVisible() ? View.VISIBLE : View.GONE);
            // 隐藏上方对话框时，快捷栏自动撑满剩余空间，避免留白
            LinearLayout.LayoutParams slp = (LinearLayout.LayoutParams) shortcutScroll.getLayoutParams();
            if (slp != null) {
                slp.height = style.getAiBarVisible()
                        ? dp(c, Math.max(40, style.getKeyboardHeightDp())) : 0;
                slp.weight = style.getAiBarVisible() ? 0f : 1f;
                shortcutScroll.setLayoutParams(slp);
            }

            // ② 顶部状态栏（chatHeader）
            if (chatHeader != null) {
                chatHeader.setVisibility(style.getChatHeaderVisible() ? View.VISIBLE : View.GONE);
                setDiyBackground(chatHeader, diyBg(style.getChatHeaderColor(), 100, store.CHAT_HEADER), 0);
                int hc = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                        .colorOf(style.getChatHeaderTextColor());
                applyTextColorTree(chatHeader, hc);
                for (int i = 0; i < chatHeader.getChildCount(); i++) {
                    View ch = chatHeader.getChildAt(i);
                    if (ch instanceof TextView) ((TextView) ch).setTextSize(
                            TypedValue.COMPLEX_UNIT_SP, style.getChatHeaderTextSizeSp());
                }
            }
            if (chatDivider != null) {
                chatDivider.setBackgroundColor(ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                        .colorOf(style.getChatHeaderColor()));
            }

            // ③ 顶部标签栏（tabRow）
            if (tabRow != null) {
                tabRow.setVisibility(style.getTopBarVisible() ? View.VISIBLE : View.GONE);
                setDiyBackground(tabRow, diyBg(style.getTopBarColor(), style.getTopBarAlpha(), store.TOP_BAR),
                        style.getTopBarCornerDp());
                LinearLayout.LayoutParams tlp = (LinearLayout.LayoutParams) tabRow.getLayoutParams();
                if (tlp != null) {
                    tlp.height = style.getTopBarHeightDp() > 0 ? dp(c, style.getTopBarHeightDp())
                            : ViewGroup.LayoutParams.WRAP_CONTENT;
                    tabRow.setLayoutParams(tlp);
                }
                for (int i = 0; i < tabRow.getChildCount(); i++) {
                    View tv = tabRow.getChildAt(i);
                    if (tv instanceof TextView) ((TextView) tv).setTextSize(
                            TypedValue.COMPLEX_UNIT_SP, style.getTopBarTextSizeSp());
                }
                refreshTabColors();
            }

            // ④ 底部输入栏与发送按钮
            if (inputBox != null) {
                inputBox.setVisibility(style.getInputBarVisible() ? View.VISIBLE : View.GONE);
                setDiyBackground(inputBox, diyBg(style.getInputBarColor(), style.getInputBarAlpha(), store.INPUT_BAR),
                        style.getInputBarCornerDp());
                LinearLayout.LayoutParams ilp = (LinearLayout.LayoutParams) inputBox.getLayoutParams();
                if (ilp != null) {
                    ilp.height = style.getInputBarHeightDp() > 0 ? dp(c, style.getInputBarHeightDp())
                            : ViewGroup.LayoutParams.WRAP_CONTENT;
                    inputBox.setLayoutParams(ilp);
                }
            }
            if (inputRow != null) inputRow.setGravity(Gravity.CENTER_VERTICAL);
            input.setTextColor(ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                    .colorOf(style.getInputBarTextColor()));
            input.setHintTextColor(ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                    .colorOf(style.getInputBarHintColor()));
            input.setHint(style.getInputBarHint());
            input.setTextSize(TypedValue.COMPLEX_UNIT_SP, style.getInputBarTextSizeSp());
            if (aiSendBtn != null) {
                aiSendBtn.setVisibility(style.getSendBtnVisible() ? View.VISIBLE : View.GONE);
                aiSendBtn.setText(style.getSendBtnText());
                aiSendBtn.setTextColor(ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                        .colorOf(style.getSendBtnTextColor()));
                aiSendBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, style.getSendBtnTextSizeSp());
                // v7.19: 发送键图标（写入 sendBtnText）+ 形状可选
                android.graphics.drawable.GradientDrawable sbg = new android.graphics.drawable.GradientDrawable();
                android.graphics.drawable.Drawable sendBg = sbg;
                int sh = style.getSendBtnShape();
                int bw = ViewGroup.LayoutParams.WRAP_CONTENT, bh = ViewGroup.LayoutParams.WRAP_CONTENT;
                int btnColor = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                        .colorOf(style.getSendBtnColor());
                if (sh == 4) {
                    sbg.setColor(android.graphics.Color.TRANSPARENT);
                } else {
                    sbg.setColor(btnColor);
                    if (sh == 1) { // 圆形
                        sbg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
                        bw = bh = dp(c, 42);
                    } else if (sh == 2) { // 胶囊
                        sbg.setCornerRadius(dp(c, 999));
                        bh = dp(c, 40);
                    } else if (sh == 3) { // 菱形（GradientDrawable 无 DIAMOND 形状，自绘）
                        sendBg = new DiamondDrawable(btnColor);
                        bw = bh = dp(c, 46);
                    } else {
                        sbg.setCornerRadius(dp(c, 10));
                    }
                }
                aiSendBtn.setBackgroundDrawable(sendBg);
                // v7.21: 发送按钮自定义图标（导入时已自动压缩到 ≤128px PNG）
                android.graphics.Bitmap iconBm = store.load(c, store.SEND_ICON);
                if (iconBm != null) {
                    int iconDp = Math.max(18, Math.min(36, style.getSendBtnTextSizeSp() * 2));
                    int sz = dp(c, iconDp);
                    android.graphics.Bitmap scaled = android.graphics.Bitmap.createScaledBitmap(iconBm, sz, sz, true);
                    android.graphics.drawable.BitmapDrawable icon =
                            new android.graphics.drawable.BitmapDrawable(c.getResources(), scaled);
                    icon.setBounds(0, 0, sz, sz);
                    aiSendBtn.setText("");
                    aiSendBtn.setCompoundDrawables(icon, null, null, null);
                    aiSendBtn.setPadding(dp(c, 10), dp(c, 6), dp(c, 10), dp(c, 6));
                } else {
                    aiSendBtn.setText(style.getSendBtnText());
                    aiSendBtn.setCompoundDrawables(null, null, null, null);
                    aiSendBtn.setPadding(dp(c, 13), dp(c, 9), dp(c, 13), dp(c, 9));
                }
                LinearLayout.LayoutParams blp = (LinearLayout.LayoutParams) aiSendBtn.getLayoutParams();
                if (blp != null) {
                    blp.width = bw;
                    blp.height = bh;
                    aiSendBtn.setLayoutParams(blp);
                }
            }
            // v7.25/v7.28: 全局与文件 tab 的结果区复用 chatWrap，即使 DIY 隐藏上方对话框也须显示。
            if ((activeTab == 1 || activeTab == 2) && chatWrap != null) chatWrap.setVisibility(View.VISIBLE);
            renderShortcuts();
        }

        /** v7.18: 标签栏文字/选中底色随 DIY 变化。
         *  v7.28: 回退 v7.27 的 LayerDrawable 方案——其第二层默认铺满 bounds，
         *  把选中底色整块覆盖成了「选中文字颜色」。恢复纯色 activeBg，
         *  错位问题由 PREF_SEARCH_TAB 持久化 + restoreTab() 同步状态解决。 */
        private void refreshTabColors() {
            if (tabs == null || tabs[0] == null) return;
            ru.queuejw.lumetro.components.freeform.WorkbenchStyle style =
                    new ru.queuejw.lumetro.components.freeform.WorkbenchStyle(c);
            int normal = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                    .colorOf(style.getTopBarTextColor());
            int active = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                    .colorOf(style.getTopBarActiveColor());
            int activeBg = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                    .colorOf(style.getTopBarActiveBgColor());
            // v7.52: 顶部标签按钮键帽（专属 7 种，0=原生）
            int kStyle = style.getTopTabKeycapStyle();
            int kDepth = style.getTopTabKeycapDepthDp();
            int kCorner = style.getTopTabKeycapCornerDp();
            int activeTop = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                    .colorOf(style.getTopTabKeycapTopColor());
            int activeBottom = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                    .colorOf(style.getTopTabKeycapBottomColor());
            int offTop = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                    .colorOf(style.getTopTabInactiveTopColor());
            int offBottom = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                    .colorOf(style.getTopTabInactiveBottomColor());
            int extraBottom = ru.queuejw.lumetro.components.ui.keycap.UiKeycap
                    .tabBottomInsetPx(c, kStyle, kDepth);
            for (int i = 0; i < tabs.length; i++) {
                if (tabs[i] == null) continue;
                boolean on = (i == activeTab);
                tabs[i].setTextColor(on ? active : normal);
                if (kStyle > 0) {
                    android.graphics.drawable.Drawable d = ru.queuejw.lumetro.components.ui.keycap.UiKeycap
                            .tabDrawable(c, kStyle, kCorner, kDepth,
                                    on ? activeTop : offTop, on ? activeBottom : offBottom, 100);
                    tabs[i].setBackgroundDrawable(d);
                } else {
                    tabs[i].setBackgroundColor(on ? activeBg : Color.TRANSPARENT);
                }
                tabs[i].setPadding(dp(c, 6), dp(c, 9), dp(c, 6), dp(c, 9) + extraBottom);
            }
        }

        /** v7.27: AI 窗隐藏再呼出时同步选中指示块与内容区。
         *  v7.46: 固定回到「快捷」界面（不再恢复上次的新闻/全局 tab）。 */
        public void restoreTab() {
            try {
                c.getSharedPreferences(PREF_SEARCH_TAB, Context.MODE_PRIVATE)
                        .edit().putInt("tab", 0).apply();
            } catch (Throwable ignored) {}
            onTab(0);
        }

        /** v7.46: 关闭 AI 窗后把所有界面状态复位，下次呼出必在「快捷」界面。 */
        public void resetOnCollapse() {
            if (dragAnim != null) { dragAnim.cancel(); dragAnim = null; }
            if (panelRoot != null) panelRoot.setTranslationX(0f);
            hideNeighborPreview();
            if (drawerOpen) closeDrawer();
            historyExpanded = false;
            if (historyScroll != null) historyScroll.setVisibility(View.GONE);
            if (historyArrow != null) historyArrow.setText("▸  任务记录");
            expandedExp[0] = false;
            expArchive[0] = false;
            expDiag[0] = false;
            expClean[0] = false;
            expMore = false;
            expandedTaskSeqs.clear();
            collapsedSections.clear();
            collapsedSections.addAll(java.util.Arrays.asList(SECTION_KINDS));
            lastGlobalQuery = "";
            lastTypedText = "";
            lastTypedAtMs = 0L;
            if (newsTab != null) newsTab.resetToHome();
            if (chatScroll != null) chatScroll.scrollTo(0, 0);
            if (shortcutScroll != null) shortcutScroll.scrollTo(0, 0);
            if (newsPullRefresh != null) newsPullRefresh.setPullEnabled(false);
            try {
                c.getSharedPreferences(PREF_SEARCH_TAB, Context.MODE_PRIVATE)
                        .edit().putInt("tab", 0).apply();
            } catch (Throwable ignored) {}
            onTab(0);
            try {
                input.setText("");
                input.setSelection(0);
            } catch (Throwable ignored) {}
        }

        private static void applyTextColorTree(View v, int color) {
            if (v instanceof TextView) ((TextView) v).setTextColor(color);
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) applyTextColorTree(g.getChildAt(i), color);
            }
        }

        /** v7.11: 原生搜索面板返回键逐级消费：抽屉 → 非默认 tab → 展开的历史区。 */
        public boolean onBack() {
            if (drawerOpen) { closeDrawer(); return true; }
            if (activeTab == 3 && newsTab != null && newsTab.onBack()) return true;
            if (activeTab != 0) { onTab(0); return true; }
            if (historyExpanded) {
                historyExpanded = false;
                if (historyScroll != null) historyScroll.setVisibility(View.GONE);
                if (historyArrow != null) historyArrow.setText("▸  任务记录");
                return true;
            }
            return false;
        }

        /** v7.12: 窗内次级弹窗统一走这里——提升窗口属性到 AI 浮层之上，不收起浮层。 */
        private void showMenuDialog(android.app.AlertDialog.Builder b) {
            WebConsoleActivity.showFloatingDialog(b);
        }

        /** v7.38: 统一深色圆角输入框（书签/笔记/提醒等次级页面）。 */
        private EditText dialogField(String hint, int size, int minLines, int maxLines, int inputType, String initial) {
            EditText et = new EditText(c);
            et.setHint(hint);
            et.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
            et.setTextColor(C_TEXT);
            et.setHintTextColor(0xFF6C6C76);
            et.setPadding(dp(c, 12), dp(c, 9), dp(c, 12), dp(c, 9));
            android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
            gd.setColor(C_CARD);
            gd.setCornerRadius(dp(c, 8));
            gd.setStroke(dp(c, 1), 0xFF2E2E36);
            et.setBackground(gd);
            if (minLines > 0) et.setMinLines(minLines);
            if (maxLines > 0) et.setMaxLines(maxLines);
            if (inputType != 0) et.setInputType(inputType);
            if (initial != null) et.setText(initial);
            if (minLines > 1) et.setGravity(Gravity.TOP);
            return et;
        }

        private TextView dialogButton(String text, int bg, int fg, Runnable onClick) {
            TextView b = label(c, text, 12, fg);
            b.setGravity(Gravity.CENTER);
            b.setSingleLine(true);
            b.setPadding(dp(c, 14), dp(c, 8), dp(c, 14), dp(c, 8));
            android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
            gd.setColor(bg);
            gd.setCornerRadius(dp(c, 8));
            b.setBackground(gd);
            b.setOnClickListener(v -> onClick.run());
            return b;
        }

        /** v7.38: 深色卡片表单弹窗，复用浮层窗口属性，避免被 AI 浮层遮挡或键盘顶掉。 */
        private android.app.Dialog styledFormDialog(String title, String subtitle, View form,
                                                    String okText, Runnable onOk,
                                                    String cancelText,
                                                    String neutralText, Runnable onNeutral) {
            LinearLayout root = new LinearLayout(c);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackground(cardBg(C_ELEVATED, 14));

            LinearLayout head = new LinearLayout(c);
            head.setOrientation(LinearLayout.VERTICAL);
            head.setPadding(dp(c, 18), dp(c, 14), dp(c, 18), dp(c, 10));
            head.addView(label(c, title, 15, C_TEXT));
            if (subtitle != null && !subtitle.isEmpty()) {
                TextView sub = label(c, subtitle, 11, C_SUB);
                sub.setPadding(0, dp(c, 3), 0, 0);
                head.addView(sub);
            }
            root.addView(head, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            View divider = new View(c);
            divider.setBackgroundColor(0xFF2A2A32);
            root.addView(divider, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 1));

            LinearLayout body = new LinearLayout(c);
            body.setOrientation(LinearLayout.VERTICAL);
            body.setPadding(dp(c, 14), dp(c, 12), dp(c, 14), dp(c, 10));
            body.addView(form, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.addView(body, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            final android.app.Dialog[] holder = new android.app.Dialog[1];
            LinearLayout foot = new LinearLayout(c);
            foot.setOrientation(LinearLayout.HORIZONTAL);
            foot.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            foot.setPadding(dp(c, 12), dp(c, 4), dp(c, 14), dp(c, 12));
            if (neutralText != null && onNeutral != null) {
                foot.addView(dialogButton(neutralText, 0xFF33262A, 0xFFE08A8A, () -> {
                    onNeutral.run();
                    holder[0].dismiss();
                }));
            }
            if (cancelText != null) {
                foot.addView(dialogButton(cancelText, 0xFF2A2A30, C_SUB, () -> holder[0].dismiss()));
            }
            if (okText != null && onOk != null) {
                LinearLayout.LayoutParams okp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                okp.leftMargin = dp(c, 8);
                foot.addView(dialogButton(okText, C_ACCENT, 0xFFFFFFFF, () -> {
                    onOk.run();
                    holder[0].dismiss();
                }), okp);
            }
            root.addView(foot, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            android.app.Dialog d = new android.app.Dialog(c);
            d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
            d.setContentView(root);
            android.view.Window w = d.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
                int maxW = c.getResources().getDisplayMetrics().widthPixels - dp(c, 32);
                android.view.WindowManager.LayoutParams wp = w.getAttributes();
                wp.width = Math.min(dp(c, 340), maxW);
                wp.height = android.view.WindowManager.LayoutParams.WRAP_CONTENT;
                wp.gravity = Gravity.CENTER;
                wp.dimAmount = 0.55f;
                w.setAttributes(wp);
                w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            }
            holder[0] = d;
            WebConsoleActivity.prepareInputDialog(d);
            d.show();
            return d;
        }

        public SearchPanel(Context c, Host host) {
            this.c = c;
            this.host = host;
            this.shortcutGrid = new LinearLayout(c);
            this.shortcutGrid.setOrientation(LinearLayout.VERTICAL);
            this.input = new EditText(c);
        }

        public View build() {
            // v5.0: 自定义容器重写 dispatchTouchEvent —— 原 setOnTouchListener 只在事件
            // 未被子 view 消费时触发，点 tab/快捷格子/滚动列表时子 view 消费了事件，
            // root 的 onTouch 根本不执行，导致"界面本身点击滑动不清空"。dispatchTouchEvent
            // 是分发入口，无论子 view 是否消费都会经过这里，覆盖所有界面点击/滑动。
            android.widget.LinearLayout root = new android.widget.LinearLayout(c) {
                // v7.45: 真实卡片拖拽切页——跟手平移、松手按位移/速度判定切换并带回弹。
                // 启动阈值 16dp 且水平位移须显著大于垂直位移，避免误触、也不干扰新闻下拉刷新。
                // v7.55: 位移一律用 getRawX/Y 计算——root 自身 setTranslationX 后，getX()
                // 会随平移被系统反变换（dx 变成 真实位移 - 已平移量），反复相减导致页面抖动。
                private float dragDownRawX = -1f, dragDownRawY = -1f, dragOffset = 0f;
                private long downTimeMs = 0L;
                private boolean dragging = false;

                private boolean onInputArea(float rawX, float rawY) {
                    android.graphics.Rect ib = new android.graphics.Rect();
                    View ibr = findInputBox();
                    return ibr != null && ibr.getGlobalVisibleRect(ib)
                            && ib.contains((int) rawX, (int) rawY);
                }

                private void cancelChildTouch(android.view.MotionEvent ev) {
                    android.view.MotionEvent cancel = android.view.MotionEvent.obtain(ev);
                    cancel.setAction(android.view.MotionEvent.ACTION_CANCEL);
                    super.dispatchTouchEvent(cancel);
                    cancel.recycle();
                }

                private void animateDragTo(final float target, int duration, Runnable end) {
                    if (dragAnim != null) { dragAnim.cancel(); dragAnim = null; }
                    dragAnim = android.animation.ValueAnimator.ofFloat(getTranslationX(), target);
                    dragAnim.setDuration(duration);
                    dragAnim.setInterpolator(new android.view.animation.DecelerateInterpolator());
                    dragAnim.addUpdateListener(a -> {
                        float v = (Float) a.getAnimatedValue();
                        setTranslationX(v);
                        // v7.48: 邻接页预览与当前页紧贴同步平移，终点恰好落在 0 位
                        if (neighborPreview != null && neighborPreview.getVisibility() == View.VISIBLE) {
                            neighborPreview.setTranslationX(v + neighborSide * getWidth());
                        }
                    });
                    if (end != null) dragAnim.addListener(new android.animation.AnimatorListenerAdapter() {
                        @Override public void onAnimationEnd(android.animation.Animator a) {
                            dragAnim = null;
                            end.run();
                        }
                        @Override public void onAnimationCancel(android.animation.Animator a) {
                            dragAnim = null;
                        }
                    });
                    dragAnim.start();
                }

                @Override
                public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
                    int action = ev.getActionMasked();
                    if (action == android.view.MotionEvent.ACTION_DOWN) {
                        if (dragAnim != null) { dragAnim.cancel(); dragAnim = null; }
                        animate().cancel();
                        hideNeighborPreview();
                        setTranslationX(0f);
                        setAlpha(1f);
                        dragDownRawX = ev.getRawX(); dragDownRawY = ev.getRawY();
                        downTimeMs = ev.getEventTime();
                        dragging = false;
                        dragOffset = 0f;
                        // v5.1.1: 只判断落点，标记意图；绝不在 DOWN 阶段重建列表。
                        // v7.27: 空白/滑动清空只属于「快捷」tab。
                        pendingTouchClear = false;
                        if (activeTab == 0) {
                            android.graphics.Rect box = new android.graphics.Rect();
                            View boxRef = findInputBox();
                            if (boxRef != null && boxRef.getGlobalVisibleRect(box)) {
                                pendingTouchClear = !box.contains((int) ev.getRawX(), (int) ev.getRawY());
                            } else {
                                pendingTouchClear = true;
                            }
                        }
                    } else if (action == android.view.MotionEvent.ACTION_MOVE) {
                        if (!dragging && dragDownRawX >= 0f && !drawerOpen) {
                            float dx = ev.getRawX() - dragDownRawX;
                            float dy = ev.getRawY() - dragDownRawY;
                            int startSlop = dp(c, 12);
                            if (Math.abs(dx) > startSlop
                                    && Math.abs(dx) > Math.abs(dy) * 1.6f
                                    && !onInputArea(ev.getRawX(), ev.getRawY())
                                    && tabNames.length > 1) {
                                // v7.55: 循环切页——首尾相接，最后一页（新闻）左滑回到第一页
                                int n = tabNames.length;
                                int next = (activeTab + (dx < 0 ? 1 : -1) + n) % n;
                                dragging = true;
                                pendingTouchClear = false;
                                cancelChildTouch(ev);
                                showNeighborPreview(next, Math.max(1, getWidth()));
                            }
                        }
                        if (dragging) {
                            float dx = ev.getRawX() - dragDownRawX;
                            float w = Math.max(1f, getWidth());
                            // v7.48: 1:1 跟手（不再 0.6 阻尼 / 45% 截断），邻接页同步从边缘滑入
                            dragOffset = Math.max(-w, Math.min(w, dx));
                            setTranslationX(dragOffset);
                            if (neighborPreview != null && neighborPreview.getVisibility() == View.VISIBLE) {
                                neighborPreview.setTranslationX(dragOffset + neighborSide * w);
                            }
                            return true;
                        }
                    } else if (action == android.view.MotionEvent.ACTION_UP
                            || action == android.view.MotionEvent.ACTION_CANCEL) {
                        if (dragging) {
                            dragging = false;
                            float vx = (ev.getRawX() - dragDownRawX)
                                    / Math.max(1L, ev.getEventTime() - downTimeMs);
                            dragDownRawX = -1f;
                            dragDownRawY = -1f;
                            float w = Math.max(1f, getWidth());
                            int nTabs = tabNames.length;
                            // v7.55: 循环切页（末页左滑 → 第一页，首页右滑 → 末页）
                            int next = (activeTab + (dragOffset < 0 ? 1 : -1) + nTabs) % nTabs;
                            boolean commit = action == android.view.MotionEvent.ACTION_UP
                                    && nTabs > 1
                                    && (Math.abs(dragOffset) >= w * 0.2f
                                        || (Math.abs(vx) > 0.35f && dragOffset * vx > 0));
                            if (commit) {
                                final int target = next;
                                final float outX = dragOffset < 0 ? -w : w;
                                // v7.48: 跟手滑到整页宽，预览页恰好到位后切真实页并归零——无跳位、无淡入
                                animateDragTo(outX, 220, () -> {
                                    onTab(target, true);
                                    setTranslationX(0f);
                                    setAlpha(1f);
                                    hideNeighborPreview();
                                });
                            } else {
                                animateDragTo(0f, 160, () -> hideNeighborPreview());
                            }
                            dragOffset = 0f;
                            return true;
                        }
                        dragDownRawX = -1f;
                        dragDownRawY = -1f;
                        if (pendingTouchClear) {
                            pendingTouchClear = false;
                            post(() -> {
                                if (activeTab != 0) return;
                                suppressShortcutRender = true;
                                try {
                                    input.setText("");
                                    input.setSelection(0);
                                } finally {
                                    suppressShortcutRender = false;
                                }
                                try { host.submitAppQuery(""); } catch (Throwable ignored) {}
                            });
                        }
                    }
                    return super.dispatchTouchEvent(ev);
                }
                private View findInputBox() {
                    // inputBox 是 root 的最后一个子 view（FrameLayout 包着输入框）
                    int n = getChildCount();
                    for (int i = n - 1; i >= 0; i--) {
                        View v = getChildAt(i);
                        if (v instanceof android.widget.FrameLayout) return v;
                    }
                    return null;
                }
            };
            panelRoot = root;
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(C_BG);

            // tab 行（v6.66: 左侧加汉堡按钮；v7.18: 外观由 applyAppearance 统一应用）
            tabRow = new LinearLayout(c);
            tabRow.setOrientation(LinearLayout.HORIZONTAL);
            // v6.85: 汉堡按钮改线性三横线（去 emoji ☰），略收紧点击区。
            TextView burger = label(c, "≡", 22, C_TEXT);
            burger.setGravity(Gravity.CENTER);
            burger.setPadding(dp(c, 14), dp(c, 6), dp(c, 14), dp(c, 6));
            burger.setOnClickListener(v -> openDrawer());
            tabRow.addView(burger, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            for (int i = 0; i < tabNames.length; i++) {
                TextView t = label(c, tabNames[i], 12, i == 0 ? Color.WHITE : C_SUB);
                t.setGravity(Gravity.CENTER);
                t.setPadding(dp(c, 6), dp(c, 9), dp(c, 6), dp(c, 9));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                lp.setMargins(dp(c, 3), 0, dp(c, 3), 0);
                t.setLayoutParams(lp);
                final int idx = i;
                t.setOnClickListener(v -> onTab(idx));
                tabs[i] = t;
                tabRow.addView(t);
            }
            root.addView(tabRow, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            // ===== v6.68: 手机控制主页——日志区占大头（对话+设备步骤时间线），仅在「快捷」tab 显示 =====
            chatWrap = new LinearLayout(c);
            chatWrap.setOrientation(LinearLayout.VERTICAL);
            chatWrap.setBackgroundColor(C_BG);
            chatList = new LinearLayout(c);
            chatList.setOrientation(LinearLayout.VERTICAL);
            chatList.setPadding(dp(c, 10), dp(c, 8), dp(c, 10), dp(c, 8));
            chatScroll = new ScrollView(c);
            chatScroll.setBackgroundColor(C_BG);
            chatScroll.addView(chatList, new ScrollView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            chatScroll.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)); // 占大头，填满分配空间
            // v6.72: 日志区标题栏——右上角清空图标移除、文字视觉弱化；标题栏承载模式/速度/提示词
            chatHeader = new LinearLayout(c);
            chatHeader.setOrientation(LinearLayout.HORIZONTAL);
            chatStatus = label(c, "●  手机控制 · 就绪", 12, C_SUB); // v6.85: 去 📱，改状态点
            chatStatus.setSingleLine(true);
            chatStatus.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            chatStatus.setPadding(dp(c, 10), dp(c, 4), dp(c, 4), dp(c, 4));
            chatHeader.addView(chatStatus, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            globalClearBtn = label(c, "清空", 11, C_SUB); // 移除 🗑 图标、文字视觉弱化
            globalClearBtn.setPadding(dp(c, 10), dp(c, 4), dp(c, 10), dp(c, 4));
            globalClearBtn.setOnClickListener(v -> {
                if (activeTab == 3 && newsTab != null) { newsTab.refresh(true); return; }
                if (activeTab == 1 || activeTab == 2) showGlobalSyntaxDialog();
                else clearTaskRecords();
            });
            TextView clearBtn = globalClearBtn;
            chatHeader.addView(clearBtn);
            chatWrap.addView(chatHeader, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            newsPullRefresh = new NewsPullRefresh(c, chatScroll);
            chatWrap.addView(newsPullRefresh, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            // 底部分割线
            chatDivider = new View(c);
            chatWrap.addView(chatDivider, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 1));
            // weight=1 占大头；无对话时显示引导语而非隐藏，保持手机控制主页形态。
            root.addView(chatWrap, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            // v4.4: 快捷界面压缩到日志下方（约130dp，可滚动），九键长按绑定的 0-9 快捷键。
            // v6.68: 从占满剩余空间改为固定高度，让位给上方日志区。
            shortcutScroll = new ScrollView(c);
            shortcutScroll.setBackgroundColor(C_CARD);
            shortcutScroll.setFillViewport(true);
            shortcutGrid.setGravity(Gravity.TOP);
            shortcutScroll.addView(shortcutGrid, new ScrollView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            // v7.16: 快捷区改九键键帽网格，高度直接跟随九键面板「键盘高度」（renderShortcuts 每次同步）。
            // v7.39: 快捷键区域最小高度与「快捷栏高度」滑块下限统一为 40dp。
            shortcutScroll.setMinimumHeight(dp(c, 40));
            root.addView(shortcutScroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(c, Math.max(40, new ru.queuejw.lumetro.components.freeform.WorkbenchStyle(c).getKeyboardHeightDp()))));

            // 底部搜索框（保持在底部原位）
            input.setHint("输入应用名 / 九键拼音…");
            input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            input.setTextColor(C_TEXT);
            input.setHintTextColor(C_SUB);
            input.setSingleLine(true);
            // v6.67: 让软键盘右下角显示「发送」而不是「完成」（部分中文输入法仍显示完成，故另加发送按钮兜底）。
            input.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEND);
            input.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
            input.setBackgroundColor(Color.TRANSPARENT);
            input.setPadding(dp(c, 12), dp(c, 10), dp(c, 4), dp(c, 10));
            input.setOnFocusChangeListener((v, hasFocus) -> {
                if (!hasFocus) host.submitAppQuery("");   // 失焦清空工作台匹配。
            });
            input.addTextChangedListener(new TextWatcher() {
                public void beforeTextChanged(CharSequence s, int a, int b, int d) {}
                public void onTextChanged(CharSequence s, int a, int b, int d) {}
                public void afterTextChanged(android.text.Editable s) {
                    // v6.82: 缓存最后非空文本，供 AI 按钮在输入框被抢先清空时兜底。
                    String now = s == null ? "" : s.toString();
                    if (!now.trim().isEmpty()) { lastTypedText = now; lastTypedAtMs = System.currentTimeMillis(); }
                    // v4.4: 输入框末尾字母 token → 工作台浮层实时应用匹配。
                    String tok = trailingToken(now);
                    host.submitAppQuery(tok);
                    // v5.1: 同一 token 也驱动「快捷」栏混合列表实时排序（高匹配到起点）。
                    // v5.1.1: 触摸清空期间屏蔽，避免 setText("") 触发重建导致点击失效/列表抖动。
                    if (activeTab == 0 && !suppressShortcutRender) renderShortcuts(tok);
                    else if (activeTab == 1 || activeTab == 2) scheduleGlobalQuery(now);
                    else if (activeTab == 3 && newsTab != null) newsTab.onInput(now);
                }
            });
            // v7.40: 新闻页控制器（在 input / chatList / chatStatus / globalClearBtn 全部就绪后构造）
            newsTab = new NewsTabController(c, chatList, chatStatus, globalClearBtn, input,
                    () -> activeTab == 3);
            newsTab.setChatScroll(chatScroll);
            newsTab.setOnRefreshFinished(() -> {
                if (newsPullRefresh != null) newsPullRefresh.finishRefresh();
            });
            if (newsPullRefresh != null) {
                newsPullRefresh.setOnRefreshListener(() -> newsTab.refresh(true));
                newsPullRefresh.setPullEnabled(activeTab == 3);
            }
            // v6.67: 回车/软键盘动作 = 把整句作为指令发给手机控制（device 模式）。
            // 兼容 DONE（部分中文输入法把 IME_ACTION_SEND 强制显示为「完成」时仍返回 DONE）。
            input.setOnEditorActionListener((v, actionId, event) -> {
                boolean enter = actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND
                        || actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
                        || actionId == android.view.inputmethod.EditorInfo.IME_ACTION_GO
                        || actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                        || (event != null && event.getKeyCode() == android.view.KeyEvent.KEYCODE_ENTER
                            && event.getAction() == android.view.KeyEvent.ACTION_UP);
                if (enter) { submitCommand(); return true; }
                return false;
            });
            // v6.74: 输入栏右侧新增「发送到AI对话」按钮——把文字发到 AI对话槽（chat 纯对话）
            // 并切到其界面。外层保留 FrameLayout（dispatchTouchEvent 的 findInputBox 靠它识别，
            // 按钮落点仍在框内，不会被误判为框外点击而触清空）。
            // v6.85: 输入栏底色改 C_ELEVATED——与微信输入法深色键盘背景同色，键盘弹起无割裂色带；
            //        发送按钮由高饱和蓝文字块收敛为同色系圆角图标键。
            inputBox = new FrameLayout(c);
            setPanelAlpha(panelAlpha);
            inputRow = new LinearLayout(c);
            inputRow.setOrientation(LinearLayout.HORIZONTAL);
            inputRow.setGravity(Gravity.CENTER_VERTICAL);
            inputRow.addView(input, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            aiSendBtn = label(c, "➤", 18, Color.WHITE); // v6.85: 去「AI」文字，图标化
            aiSendBtn.setGravity(Gravity.CENTER);
            aiSendBtn.setPadding(dp(c, 13), dp(c, 9), dp(c, 13), dp(c, 9));
            aiSendBtn.setOnClickListener(v -> {
                if (activeTab == 1 || activeTab == 2) {
                    String t = input.getText() == null ? "" : input.getText().toString().trim();
                    if (!t.isEmpty()) renderGlobalResults(t, activeTab);
                } else submitToAiChat();
            });
            inputRow.addView(aiSendBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            inputBox.addView(inputRow, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.addView(inputBox, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            // v5.0: 触摸清空已上移到 dispatchTouchEvent（见 root 定义），覆盖子 view 消费事件的情况。

            // ===== v6.66: 外层抽屉容器（侧边汉堡栏覆盖整个面板）=====
            drawerRoot = new android.widget.FrameLayout(c);
            // v7.48: 邻接页预览位于 root 下层，拖拽时随手指从边缘滑入，松手后与真实下一页无缝重合
            neighborPreview = new LinearLayout(c);
            neighborPreview.setOrientation(LinearLayout.VERTICAL);
            neighborPreview.setVisibility(View.GONE);
            drawerRoot.addView(neighborPreview, new android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            drawerRoot.addView(root, new android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            buildDrawer();

            applyAppearance();
            registerChatListener();
            refreshChat();
            restoreTab(); // v7.27: 恢复上次选中的 tab（指示块与内容区同步）
            return drawerRoot;
        }

        // ================================================================
        // v6.66: 原生对话区 + 手机控制指令发送 + 侧边汉堡栏
        // ================================================================

        /** 回车发送：取输入框整句作为指令，清空输入并交给宿主（device 模式真实操控手机）。 */
        private void submitCommand() {
            String text = input.getText() == null ? "" : input.getText().toString().trim();
            if (text.isEmpty()) return;
            if (activeTab == 1) {
                com.tk.quicksearch.QuickSearchHistory.recordQuery(c, text);
                renderGlobalResults(text, activeTab);
                return;
            }
            if (activeTab == 2) { renderGlobalResults(text, activeTab); return; }
            input.setText("");
            suppressShortcutRender = true;
            try { host.submitAppQuery(""); } catch (Throwable ignored) {}
            suppressShortcutRender = false;
            chatWrap.setVisibility(View.VISIBLE);
            try { host.sendDeviceCommand(text); }
            catch (Throwable t) { ru.queuejw.lumetro.utils.FloatToast.show(c, "发送失败：" + t.getMessage(), Toast.LENGTH_SHORT); }
        }

        /** v6.74: 右侧「➤ AI」按钮——把整句发到 AI对话槽（chat 纯对话）并切到其界面。
         *  与回车发送（device 模式操控手机）区分：这里走 WebView 的 prefill+send。 */
        private void submitToAiChat() {
            String text = input.getText() == null ? "" : input.getText().toString().trim();
            // v6.82 决定性修复：日志证实点按钮时输入框已被清空逻辑抢先清掉（text 为空 →
            // sendToAiChat("") 只跳转不发送）。用缓存的最后非空文本兜底，从根本上绕开
            // dispatchTouchEvent 清屏 / 失焦清空 / setText("") 与 onClick 的竞争。
            if (text.isEmpty() && lastTypedText != null && !lastTypedText.trim().isEmpty()
                    && System.currentTimeMillis() - lastTypedAtMs < 60000L) {
                text = lastTypedText.trim();
                android.util.Log.i("WebConsole", "AIbtn fallback to lastTypedText len=" + text.length()
                        + " ageMs=" + (System.currentTimeMillis() - lastTypedAtMs));
            }
            android.util.Log.i("WebConsole", "AIbtn submitToAiChat final len=" + text.length()
                    + " inputLen=" + (input.getText() == null ? -1 : input.getText().length())
                    + " cachedLen=" + (lastTypedText == null ? -1 : lastTypedText.length()));
            // 发送后清缓存，避免连续点击误发上一条旧文本。
            lastTypedText = "";
            lastTypedAtMs = 0L;
            if (!text.isEmpty()) {
                suppressShortcutRender = true;
                input.setText("");
                try { host.submitAppQuery(""); } catch (Throwable ignored) {}
                suppressShortcutRender = false;
            }
            try { host.sendToAiChat(text); }
            catch (Throwable t) { ru.queuejw.lumetro.utils.FloatToast.show(c, "发送失败：" + t.getMessage(), Toast.LENGTH_SHORT); }
        }

        /** 订阅 AiConsoleClient 消息变化 → 刷新顶部对话区（主线程）。 */
        private void registerChatListener() {
            chatListener = () -> uiPost(this::refreshChat);
            try { ru.queuejw.lumetro.ai.AiConsoleClient.INSTANCE.addJavaListener(chatListener); }
            catch (Throwable ignored) {}
        }
        private void uiPost(Runnable r) {
            android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
            h.post(r);
        }

        /** v6.72: 标题栏实时展示当前模式 / 携带提示词 / 任务速度 / token 命中率，
         *  对齐手机控制网页端顶部栏（mode + run meter + tbUsage）。纯本地数据、零 token。 */
        private void updateChatStatus() {
            if (chatStatus == null) return;
            try {
                ru.queuejw.lumetro.ai.AiConsoleClient a =
                        ru.queuejw.lumetro.ai.AiConsoleClient.INSTANCE;
                boolean running = a.isRunning();
                StringBuilder sb = new StringBuilder();
                // v6.85: 去 emoji——运行中实心点(强调色语义)、空闲空心点，文案更干净。
                sb.append(running ? "● " : "○ ").append(a.currentModeLabel());
                String prompt = a.carriedPromptName();
                if (prompt != null && !prompt.trim().isEmpty()) {
                    sb.append(" · 提示词:").append(prompt.trim());
                }
                if (running) {
                    String speed = a.taskSpeedText();
                    if (speed != null && !speed.isEmpty()) sb.append(" · ").append(speed);
                }
                if (a.getUsageInput() > 0 || a.getUsageOutput() > 0) {
                    sb.append(" · ").append(a.usageHeaderText());
                }
                chatStatus.setText(sb.toString());
            } catch (Throwable t) {
                chatStatus.setText("○  手机控制");
            }
        }

        /** v6.68: 把消息渲染成「对话气泡 + 设备步骤」混排时间线。
         *  数据源全在 AiConsoleClient.messages（text=对话，process=设备动作/命令/工具步骤），
         *  原生内存数据、零 token、不碰 codexd.py。 */
        private void refreshChat() {
            if (chatList == null || activeTab != 0) return;
            updateChatStatus(); // v6.72: 标题栏实时显示 模式/提示词/速度/命中率
            try {
                java.util.List<ru.queuejw.lumetro.ai.ChatMessage> msgs =
                        ru.queuejw.lumetro.ai.AiConsoleClient.INSTANCE.getMessages();
                if (msgs == null || msgs.isEmpty()) {
                    showChatEmptyHint();
                    return;
                }
                // 签名含 text+process+usage+taskSeq+stepCount+running，任一变化都重建（含流式帧）
                StringBuilder sig = new StringBuilder();
                for (ru.queuejw.lumetro.ai.ChatMessage m : msgs) {
                    sig.append(m.getRole()).append(':').append(m.getText())
                       .append('|').append(m.getTaskSeq()).append('|')
                       .append(m.getStepCount()).append('|')
                       .append(m.getUsage() == null ? "" : m.getUsage()).append('|')
                       .append(m.getProcess() == null ? "" : m.getProcess()).append('\n');
                }
                int curSeq = ru.queuejw.lumetro.ai.AiConsoleClient.INSTANCE.getCurrentTaskSeq();
                boolean running = ru.queuejw.lumetro.ai.AiConsoleClient.INSTANCE.isTaskRunning();
                sig.append("#cur=").append(curSeq).append("#run=").append(running);
                String sigStr = sig.toString();
                String lastSig = renderedChatSignatures.isEmpty() ? null
                        : renderedChatSignatures.get(renderedChatSignatures.size() - 1);
                if (sigStr.equals(lastSig) && chatList.getChildCount() > 0) return;
                renderedChatSignatures.clear();
                renderedChatSignatures.add(sigStr);

                // 当前任务序号变化 → 自动展开新任务（旧任务回到折叠）
                if (curSeq != lastRenderedCurrentSeq) {
                    lastRenderedCurrentSeq = curSeq;
                    expandedTaskSeqs.clear();
                }

                // 按 taskSeq 分组，保序
                java.util.LinkedHashMap<Integer, java.util.List<ru.queuejw.lumetro.ai.ChatMessage>> groups =
                        new java.util.LinkedHashMap<>();
                for (ru.queuejw.lumetro.ai.ChatMessage m : msgs) {
                    String role = m.getRole();
                    if ("suggestion".equals(role) || "drift".equals(role)) continue;
                    int seq = m.getTaskSeq();
                    // v6.72: 无 taskSeq 的遗留消息（历史会话）归入 key=0 的「更早的对话」折叠组，
                    // 不再平铺显示——否则用户发出的旧指令会一直露在外面，与「折叠含指令」相悖。
                    if (seq <= 0) seq = 0;
                    java.util.List<ru.queuejw.lumetro.ai.ChatMessage> g = groups.get(seq);
                    if (g == null) { g = new java.util.ArrayList<>(); groups.put(seq, g); }
                    g.add(m);
                }
                // v6.71: 对话区最多留存最近 10 条任务记录（更早的丢弃，不显示）
                final int MAX_TASKS = 10;
                if (groups.size() > MAX_TASKS) {
                    java.util.LinkedHashMap<Integer, java.util.List<ru.queuejw.lumetro.ai.ChatMessage>> trimmed =
                            new java.util.LinkedHashMap<>();
                    int start = groups.size() - MAX_TASKS;
                    int idx = 0;
                    for (java.util.Map.Entry<Integer, java.util.List<ru.queuejw.lumetro.ai.ChatMessage>> e : groups.entrySet()) {
                        if (idx++ >= start) trimmed.put(e.getKey(), e.getValue());
                    }
                    groups = trimmed;
                }

                chatList.removeAllViews();
                for (java.util.Map.Entry<Integer, java.util.List<ru.queuejw.lumetro.ai.ChatMessage>> e : groups.entrySet()) {
                    int seq = e.getKey();
                    java.util.List<ru.queuejw.lumetro.ai.ChatMessage> g = e.getValue();
                    // v6.71: 只有「当前 seq + 仍在运行」才强制展开；任务一结束就默认折叠，
                    // 用户想回看可手动点开（记入 expandedTaskSeqs）。
                    boolean isLive = (seq > 0 && seq == curSeq && running);
                    boolean expanded = isLive || expandedTaskSeqs.contains(seq);
                    String summary = taskSummary(g);
                    chatList.addView(taskHeader(seq, summary, expanded, isLive));
                    if (expanded) {
                        for (ru.queuejw.lumetro.ai.ChatMessage m : g) appendMessagePair(m, chatList);
                        // token 计数行：优先用任务结束时快照，运行中显示实时值
                        String usage = taskUsageOf(g);
                        if (usage.isEmpty() && isLive) {
                            try { usage = ru.queuejw.lumetro.ai.AiConsoleClient.INSTANCE.taskUsageText(); } catch (Throwable ignored) {}
                        }
                        if (!usage.isEmpty()) chatList.addView(usageLine(usage));
                    }
                }

                chatWrap.setVisibility(View.VISIBLE);
                chatScroll.post(() -> chatScroll.fullScroll(View.FOCUS_DOWN));
            } catch (Throwable ignored) {
                // 渲染失败不影响搜索主功能
            }
        }

        /** 任务摘要：v6.72 起不再回显用户指令——折叠时把「发出的指令」连同日志一起收起，
         *  卡头只留步数/token 等元信息；展开后才显示完整 user 气泡与逐步日志。 */
        private String taskSummary(java.util.List<ru.queuejw.lumetro.ai.ChatMessage> g) {
            int steps = 0;
            String usage = "";
            for (ru.queuejw.lumetro.ai.ChatMessage m : g) {
                if ("assistant".equals(m.getRole())) {
                    // v6.71: 优先用原生采集的真实动作数；老数据（无该字段）回退数 process 行。
                    int sc = m.getStepCount();
                    if (sc > 0) steps = Math.max(steps, sc);
                    else if (m.getProcess() != null && steps == 0) {
                        for (String s : m.getProcess().split("\n")) if (!s.trim().isEmpty()) steps++;
                    }
                    if (m.getUsage() != null && !m.getUsage().isEmpty()) usage = m.getUsage();
                }
            }
            StringBuilder sb = new StringBuilder();
            if (steps > 0) sb.append(steps).append(" 步");
            if (!usage.isEmpty()) {
                if (sb.length() > 0) sb.append(" · ");
                // token 快照可能很长，卡头只留命中率摘要
                sb.append(compactUsage(usage));
            }
            if (sb.length() == 0) sb.append("已完成");
            return sb.toString();
        }

        /** token 快照压缩为卡头短标签：保留命中率，去掉逐项数字。 */
        private String compactUsage(String usage) {
            try {
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("命中\\s*([0-9.]+)%").matcher(usage);
                if (m.find()) return "命中 " + m.group(1) + "%";
            } catch (Throwable ignored) {}
            return "↯ token";
        }

        /** 任务头：点击切换展开/折叠（当前任务不可折叠） */
        private View taskHeader(final int seq, String summary, boolean expanded, boolean isCurrent) {
            TextView h = new TextView(c);
            String title = seq > 0
                    ? "任务 " + seq + (isCurrent ? "（当前）" : "")
                    : "更早的对话"; // v6.72: 无 taskSeq 的历史消息组
            h.setText((expanded ? "▾ " : "▸ ") + title + "  " + summary);
            h.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            h.setTextColor(expanded ? C_ACCENT : C_SUB);
            h.setPadding(dp(c, 8), dp(c, 8), dp(c, 8), dp(c, 6));
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(C_ELEVATED); // v6.85: 任务头背景统一层级色
            bg.setCornerRadius(dp(c, 6));
            h.setBackgroundDrawable(bg);
            final boolean wasExpanded = expanded;
            if (!isCurrent) {
                h.setOnClickListener(v -> {
                    if (wasExpanded) expandedTaskSeqs.remove(seq); else expandedTaskSeqs.add(seq);
                    renderedChatSignatures.clear(); // 强制重建
                    refreshChat();
                });
            }
            return h;
        }

        /** 取任务内 assistant 的 usage 快照 */
        private String taskUsageOf(java.util.List<ru.queuejw.lumetro.ai.ChatMessage> g) {
            for (ru.queuejw.lumetro.ai.ChatMessage m : g) {
                if ("assistant".equals(m.getRole()) && m.getUsage() != null && !m.getUsage().isEmpty()) {
                    return m.getUsage();
                }
            }
            return "";
        }

        /** 追加一条消息（user 气泡 / assistant 气泡 + 详细步骤时间线） */
        private void appendMessagePair(ru.queuejw.lumetro.ai.ChatMessage m, LinearLayout target) {
            String role = m.getRole();
            String text = m.getText() == null ? "" : m.getText();
            if ("user".equals(role)) {
                target.addView(chatBubble(text, true, C_USER_BUBBLE, Gravity.RIGHT));
            } else if ("assistant".equals(role)) {
                if (!text.trim().isEmpty()) {
                    target.addView(chatBubble(text, false, C_AI_BUBBLE, Gravity.LEFT));
                }
                // v6.72: 对齐 device.html handleEvent——深度思考折叠块（原生此前采集了
                // reasoning 却从不渲染）。默认折叠，点标题展开，与网页端 addDetails 一致。
                String reason = m.getReasoning();
                if (reason != null && !reason.trim().isEmpty()) {
                    target.addView(foldableBlock("已深度思考", reason.trim(), 0xFF9A9AA2));
                }
                // v6.72: 联网来源折叠块（可追溯标题，点开看 URL），对齐网页端 addSearchSources。
                java.util.List<kotlin.Pair<String, String>> src = m.getSources();
                if (src != null && !src.isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    for (kotlin.Pair<String, String> p : src) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append("• ").append(p.getFirst()).append("  →  ").append(p.getSecond());
                    }
                    target.addView(foldableBlock("联网来源（" + src.size() + "）", sb.toString(), 0xFF9FC6F5));
                }
                String proc = m.getProcess();
                if (proc != null && !proc.trim().isEmpty()) {
                    for (String rawLine : proc.split("\n")) {
                        String line = rawLine.trim();
                        if (line.isEmpty()) continue;
                        target.addView(stepLine(line));
                    }
                }
                // v6.72: 编排收发详情块（debug_io），仅当前展开任务、有数据时展示。
                try {
                    String dbg = ru.queuejw.lumetro.ai.AiConsoleClient.INSTANCE.taskDebugIoText();
                    if (dbg != null && !dbg.trim().isEmpty()) {
                        target.addView(foldableBlock("编排收发详情", dbg.trim(), 0xFFC792EA));
                    }
                } catch (Throwable ignored) {}
            }
        }

        /** v6.72: 可折叠详情块——标题一行，点按展开/收起正文（长内容限高滚动）。 */
        private View foldableBlock(String title, String body, int color) {
            LinearLayout wrap = new LinearLayout(c);
            wrap.setOrientation(LinearLayout.VERTICAL);
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(C_ELEVATED); // v6.85: 折叠块背景统一层级色
            bg.setCornerRadius(dp(c, 6));
            wrap.setBackgroundDrawable(bg);
            LinearLayout.LayoutParams wp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            wp.setMargins(dp(c, 14), dp(c, 2), dp(c, 8), dp(c, 2));
            wrap.setLayoutParams(wp);

            TextView head = label(c, "▸ " + title, 11, color);
            head.setPadding(dp(c, 8), dp(c, 5), dp(c, 8), dp(c, 5));
            wrap.addView(head);
            final TextView content = label(c, "", 10, 0xFFB8B8BE);
            content.setPadding(dp(c, 12), dp(c, 2), dp(c, 8), dp(c, 6));
            content.setMaxLines(8);
            content.setEllipsize(android.text.TextUtils.TruncateAt.END);
            content.setVisibility(View.GONE);
            wrap.addView(content);
            final String[] state = {"closed"};
            head.setOnClickListener(v -> {
                if ("closed".equals(state[0])) {
                    content.setText(body);
                    content.setVisibility(View.VISIBLE);
                    head.setText("▾ " + title);
                    state[0] = "open";
                } else {
                    content.setVisibility(View.GONE);
                    head.setText("▸ " + title);
                    state[0] = "closed";
                }
            });
            return wrap;
        }

        /** token 计数行 */
        private View usageLine(String usage) {
            TextView t = new TextView(c);
            t.setText("↯ " + usage);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            t.setTextColor(0xFFE5C07B);
            t.setPadding(dp(c, 14), dp(c, 4), dp(c, 8), dp(c, 4));
            return t;
        }

        /** v6.71: 一键清空对话区任务记录（只清本地任务消息，不动归档库）。双击确认防误触。 */
        private long lastClearTap = 0L;
        private void clearTaskRecords() {
            long now = System.currentTimeMillis();
            if (now - lastClearTap > 2500L) {
                lastClearTap = now;
                ru.queuejw.lumetro.utils.FloatToast.show(c, "再点一次「清空」确认删除对话记录", android.widget.Toast.LENGTH_SHORT);
                return;
            }
            lastClearTap = 0L;
            try {
                ru.queuejw.lumetro.ai.AiConsoleClient.INSTANCE.clearLocalTaskMessages();
            } catch (Throwable ignored) {}
            expandedTaskSeqs.clear();
            renderedChatSignatures.clear();
            lastRenderedCurrentSeq = -1;
            showChatEmptyHint();
            ru.queuejw.lumetro.utils.FloatToast.show(c, "对话区任务记录已清空", android.widget.Toast.LENGTH_SHORT);
        }

        /** 无对话时：日志区显示引导语，保持手机控制主页形态。 */
        private void showChatEmptyHint() {
            chatList.removeAllViews();
            // v6.85: 空闲提示精简——去 emoji、去三行说明，改简洁两行（渲染图对齐）。
            TextView hint = label(c, "输入指令，开始操控手机\nAI 会自主识屏、点击并逐步执行",
                    13, C_SUB);
            hint.setGravity(Gravity.CENTER);
            hint.setPadding(dp(c, 16), dp(c, 44), dp(c, 16), dp(c, 44));
            chatList.addView(hint);
            chatWrap.setVisibility(View.VISIBLE);
        }

        /** 对话气泡。 */
        private View chatBubble(String text, boolean isUser, int bgColor, int gravity) {
            TextView bubble = new TextView(c);
            bubble.setText(text);
            bubble.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            bubble.setTextColor(C_TEXT);
            bubble.setPadding(dp(c, 8), dp(c, 5), dp(c, 8), dp(c, 5));
            android.graphics.drawable.GradientDrawable bg =
                    new android.graphics.drawable.GradientDrawable();
            bg.setColor(bgColor);
            bg.setCornerRadius(dp(c, 8));
            bubble.setBackgroundDrawable(bg);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = gravity;
            lp.setMargins(dp(c, isUser ? 24 : 0), dp(c, 2), dp(c, isUser ? 0 : 24), dp(c, 2));
            bubble.setLayoutParams(lp);
            return bubble;
        }

        /** 设备步骤行：等宽小字 + 按语义着色（✅/❌/$命令/[工具]/[错误]/普通）。 */
        private View stepLine(String line) {
            TextView t = new TextView(c);
            String arrow = "› ";
            int color = 0xFF9FC6F5;
            if (line.startsWith("$")) { arrow = "$ "; color = 0xFFE5C07B; }
            else if (line.startsWith("[工具]")) { arrow = "⚙ "; color = 0xFFC792EA; } // v6.85: 去 🔧
            else if (line.startsWith("[错误]") || line.contains("FAIL")) { arrow = "✗ "; color = 0xFFF07178; }
            else if (line.contains("OK") || line.contains("✔") || line.contains("完成")) { color = C_OK; }
            else if (line.contains("observe") || line.contains("识屏")) { arrow = "◉ "; } // v6.85: 去 👁
            t.setText(arrow + line);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            t.setTextColor(color);
            t.setPadding(dp(c, 14), dp(c, 2), dp(c, 8), dp(c, 2));
            return t;
        }

        /** 侧边汉堡抽屉：内嵌历史面板（折叠展开）/ 手动编程 / 控制台。 */
        private void buildDrawer() {
            drawerRoot.setTag("lumetro_menu_layer");   // v7.13: 次级图层，主底板遍历跳过
            drawerMask = new View(c);
            drawerMask.setBackgroundColor(0x99000000);
            drawerMask.setVisibility(View.GONE);
            drawerMask.setOnClickListener(v -> closeDrawer());
            drawerRoot.addView(drawerMask, new android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            // 抽屉主体：上部固定入口 + 可滚动的历史面板
            LinearLayout panel = new LinearLayout(c);
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setBackgroundColor(C_DRAWER_BG);
            panel.setPadding(dp(c, 12), dp(c, 12), dp(c, 12), dp(c, 12));
            TextView title = label(c, "快捷入口", 15, C_TEXT); // v6.85: 去 ☰
            title.setPadding(dp(c, 4), dp(c, 4), dp(c, 4), dp(c, 10));
            panel.addView(title);

            // v7.18: AI悬浮窗外观 DIY 直接以折叠分组内嵌汉堡侧边栏（不再跳转 Activity，彻底规避遮挡）
            final TextView diyArrow = label(c, "▸  AI窗外观 DIY", 14, C_TEXT);
            diyArrow.setPadding(dp(c, 10), dp(c, 12), dp(c, 10), dp(c, 12));
            final android.widget.ScrollView diyScroll = new android.widget.ScrollView(c);
            final LinearLayout diyBox = new LinearLayout(c);
            diyBox.setOrientation(LinearLayout.VERTICAL);
            diyScroll.addView(diyBox, new android.widget.ScrollView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            diyScroll.setVisibility(View.GONE);
            diyArrow.setOnClickListener(v -> {
                boolean open = diyScroll.getVisibility() != View.VISIBLE;
                diyScroll.setVisibility(open ? View.VISIBLE : View.GONE);
                diyArrow.setText((open ? "▾  " : "▸  ") + "AI窗外观 DIY");
            });
            panel.addView(diyArrow);
            panel.addView(diyScroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            buildDiyPanel(diyBox);

            // v6.67: 历史面板直接内嵌在汉堡栏——点击标题折叠/展开，不再跳到手机控制槽。
            historySection = new LinearLayout(c);
            historySection.setOrientation(LinearLayout.VERTICAL);
            historyArrow = label(c, "▸  任务记录", 14, C_TEXT); // v6.85: 去 🗂
            historyArrow.setPadding(dp(c, 10), dp(c, 12), dp(c, 10), dp(c, 12));
            historyArrow.setOnClickListener(v -> toggleHistory());
            historySection.addView(historyArrow);

            historyScroll = new android.widget.ScrollView(c);
            historyListBox = new LinearLayout(c);
            historyListBox.setOrientation(LinearLayout.VERTICAL);
            historyScroll.addView(historyListBox, new android.widget.ScrollView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            historyScroll.setVisibility(View.GONE);
            historySection.addView(historyScroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 360)));
            panel.addView(historySection, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            // v6.85: 「该折叠的折叠」——手动编程/控制台/启动器设置收进「更多」折叠组，默认收起。
            final TextView moreArrow = label(c, (expMore ? "▾" : "▸") + "  更多", 14, C_TEXT);
            moreArrow.setPadding(dp(c, 10), dp(c, 12), dp(c, 10), dp(c, 12));
            final LinearLayout moreBox = new LinearLayout(c);
            moreBox.setOrientation(LinearLayout.VERTICAL);
            moreBox.setVisibility(expMore ? View.VISIBLE : View.GONE);
            moreBox.addView(drawerItem("手动编程", () -> { closeDrawer(); host.startManualProgramming(); }));
            moreBox.addView(drawerItem("控制台", () -> { closeDrawer(); host.openConsole(); }));
            moreBox.addView(drawerItem("启动器设置", () -> { closeDrawer(); host.openLauncherSettings(); })); // v6.72
            moreArrow.setOnClickListener(v -> {
                expMore = !expMore;
                moreBox.setVisibility(expMore ? View.VISIBLE : View.GONE);
                moreArrow.setText((expMore ? "▾" : "▸") + "  更多");
            });
            panel.addView(moreArrow);
            panel.addView(moreBox);
            panel.addView(drawerItem("关闭菜单", this::closeDrawer)); // v6.85: 去 ✕
            drawerPanel = panel;
            android.widget.FrameLayout.LayoutParams dp_ = new android.widget.FrameLayout.LayoutParams(
                    dp(c, 260), ViewGroup.LayoutParams.MATCH_PARENT);
            dp_.gravity = Gravity.START;
            panel.setLayoutParams(dp_);
            panel.setTranslationX(-dp(c, 260));
            drawerRoot.addView(panel, dp_);
            setMenuAlpha(menuAlpha);   // v7.13: 懒加载抽屉立即套用当前次级透明度
        }

        // ================================================================
        // v7.18: AI窗外观 DIY（全内嵌汉堡栏，零 Activity 跳转、零遮挡）
        // ================================================================
        private void applyDiy() {
            try { applyAppearance(); } catch (Throwable ignored) {}
            try { WebConsoleActivity.refreshFloatAppearance(); } catch (Throwable ignored) {}
        }

        /** 可折叠 DIY 小节，默认收起。 */
        private LinearLayout diySection(LinearLayout parent, String title) {
            LinearLayout card = new LinearLayout(c);
            card.setOrientation(LinearLayout.VERTICAL);
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(C_ELEVATED);
            bg.setCornerRadius(dp(c, 8));
            card.setBackgroundDrawable(bg);
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cp.setMargins(0, 0, 0, dp(c, 6));
            card.setLayoutParams(cp);
            final TextView head = label(c, "▸  " + title, 12, C_ACCENT);
            head.setPadding(dp(c, 10), dp(c, 10), dp(c, 10), dp(c, 10));
            final LinearLayout body = new LinearLayout(c);
            body.setOrientation(LinearLayout.VERTICAL);
            body.setVisibility(View.GONE);
            body.setPadding(dp(c, 6), 0, dp(c, 6), dp(c, 6));
            head.setOnClickListener(v -> {
                boolean open = body.getVisibility() != View.VISIBLE;
                body.setVisibility(open ? View.VISIBLE : View.GONE);
                head.setText((open ? "▾  " : "▸  ") + title);
            });
            card.addView(head);
            card.addView(body);
            parent.addView(card);
            return body;
        }

        private void diySwitch(LinearLayout p, String title, boolean get,
                               java.util.function.Consumer<Boolean> set) {
            final android.widget.Switch sw = new android.widget.Switch(c);
            sw.setChecked(get);
            sw.setText(title);
            sw.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            sw.setTextColor(C_TEXT);
            sw.setPadding(dp(c, 6), dp(c, 6), dp(c, 6), dp(c, 6));
            sw.setOnCheckedChangeListener((btn, checked) -> { set.accept(checked); applyDiy(); });
            p.addView(sw, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        private void diySlider(LinearLayout p, String title, int min, int max, int get,
                               String unit, java.util.function.Consumer<Integer> set) {
            LinearLayout row = new LinearLayout(c);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(c, 6), dp(c, 4), dp(c, 6), 0);
            TextView t = label(c, title, 11, C_TEXT);
            t.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            final TextView val = label(c, get + unit, 11, C_ACCENT);
            val.setPadding(dp(c, 6), 0, 0, 0);
            row.addView(t);
            row.addView(val);
            p.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            android.widget.SeekBar sb = new android.widget.SeekBar(c);
            sb.setMax(max - min);
            sb.setProgress(get - min);
            sb.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(android.widget.SeekBar s, int prog, boolean fromUser) {
                    if (!fromUser) return;
                    int v = min + prog;
                    val.setText(v + unit);
                    set.accept(v);
                    applyDiy();
                }
                @Override public void onStartTrackingTouch(android.widget.SeekBar s) {}
                @Override public void onStopTrackingTouch(android.widget.SeekBar s) {}
            });
            p.addView(sb, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        /** v7.19: 发送键菱形底板（Android GradientDrawable 无 DIAMOND 常量） */
        private static final class DiamondDrawable extends android.graphics.drawable.Drawable {
            private final android.graphics.Paint paint =
                    new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            private final android.graphics.Path path = new android.graphics.Path();
            DiamondDrawable(int color) { paint.setColor(color); }
            @Override public void draw(android.graphics.Canvas canvas) {
                android.graphics.Rect b = getBounds();
                if (b.isEmpty()) return;
                int cx = b.centerX(), cy = b.centerY();
                path.reset();
                path.moveTo(cx, b.top);
                path.lineTo(b.right, cy);
                path.lineTo(cx, b.bottom);
                path.lineTo(b.left, cy);
                path.close();
                canvas.drawPath(path, paint);
            }
            @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
            @Override public void setColorFilter(android.graphics.ColorFilter cf) { paint.setColorFilter(cf); }
            @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
        }

        /** v7.19: 预设色板（调色板选择颜色） */
        private static final int[] DIY_PALETTE = {
                0xFFF44336, 0xFFE91E63, 0xFF9C27B0, 0xFF673AB7, 0xFF3F51B5,
                0xFF2196F3, 0xFF03A9F4, 0xFF00BCD4, 0xFF009688, 0xFF4CAF50,
                0xFF8BC34A, 0xFFCDDC39, 0xFFFFEB3B, 0xFFFFC107, 0xFFFF9800,
                0xFFFF5722, 0xFF795548, 0xFF9E9E9E, 0xFF607D8B, 0xFFFFFFFF,
                0xFF141414, 0xFF1E2023, 0xFF2E2E2E, 0xFF5573E8, 0xFF4A7DFF
        };

        /** v7.19: 汉堡栏内颜色设置改用调色板（预设色块 + HSV 取色 + 手动 hex），保留原色 alpha。 */
        private void diyColor(LinearLayout p, String title, java.util.function.Supplier<String> get,
                              java.util.function.Consumer<String> set) {
            final TextView[] item = new TextView[1];
            item[0] = drawerItem(title + "：" + get.get(), () -> showDiyColorPicker(title, get.get(), set, item[0]));
            p.addView(item[0]);
        }

        private void showDiyColorPicker(String title, String initialHex,
                                        java.util.function.Consumer<String> set, TextView item) {
            final String baseHex = initialHex == null ? "#FFFFFFFF" : initialHex;
            final int baseColor = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion.colorOf(baseHex);
            final float[] hsv = new float[3];
            android.graphics.Color.colorToHSV(baseColor, hsv);
            final int baseAlpha = (baseColor >>> 24) & 0xFF;

            LinearLayout box = new LinearLayout(c);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(c, 12), dp(c, 10), dp(c, 12), dp(c, 10));

            final View preview = new View(c);
            preview.setBackgroundColor(baseColor);
            android.graphics.drawable.GradientDrawable pbg = new android.graphics.drawable.GradientDrawable();
            pbg.setColor(baseColor);
            pbg.setCornerRadius(dp(c, 6));
            pbg.setStroke(dp(c, 1), 0x66FFFFFF);
            preview.setBackgroundDrawable(pbg);
            final android.widget.EditText et = new android.widget.EditText(c);
            et.setText(baseHex);
            et.setTextColor(C_TEXT);
            et.setSingleLine(true);
            et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            LinearLayout top = new LinearLayout(c);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            top.addView(preview, new LinearLayout.LayoutParams(dp(c, 34), dp(c, 34)));
            LinearLayout.LayoutParams etlp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            etlp.leftMargin = dp(c, 8);
            top.addView(et, etlp);
            box.addView(top);

            // 预设色板网格
            LinearLayout palette = new LinearLayout(c);
            palette.setOrientation(LinearLayout.HORIZONTAL);
            palette.setGravity(Gravity.CENTER);
            int col = 0;
            final java.util.function.Consumer<Integer>[] updateColor = new java.util.function.Consumer[1];
            for (int color : DIY_PALETTE) {
                View sw = new View(c);
                android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
                gd.setColor(color);
                gd.setCornerRadius(dp(c, 4));
                gd.setStroke(dp(c, 1), 0x55FFFFFF);
                sw.setBackgroundDrawable(gd);
                palette.addView(sw, new LinearLayout.LayoutParams(dp(c, 28), dp(c, 28)));
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) sw.getLayoutParams();
                lp.setMargins(dp(c, 2), dp(c, 4), dp(c, 2), dp(c, 4));
                final int c2 = color;
                sw.setOnClickListener(v -> updateColor[0].accept(c2));
                if (++col == 5) {
                    box.addView(palette);
                    palette = new LinearLayout(c);
                    palette.setOrientation(LinearLayout.HORIZONTAL);
                    palette.setGravity(Gravity.CENTER);
                    col = 0;
                }
            }
            if (col > 0) box.addView(palette);

            // HSV 取色条：色相 / 饱和度 / 明度
            final android.widget.SeekBar sbH = new android.widget.SeekBar(c);
            final android.widget.SeekBar sbS = new android.widget.SeekBar(c);
            final android.widget.SeekBar sbV = new android.widget.SeekBar(c);
            sbH.setMax(359); sbS.setMax(100); sbV.setMax(100);
            sbH.setProgress(Math.round(hsv[0]));
            sbS.setProgress(Math.round(hsv[1] * 100));
            sbV.setProgress(Math.round(hsv[2] * 100));
            TextView hLab = label(c, "色相", 11, C_SUB);
            TextView sLab = label(c, "饱和度", 11, C_SUB);
            TextView vLab = label(c, "明度", 11, C_SUB);
            box.addView(hLab); box.addView(sbH);
            box.addView(sLab); box.addView(sbS);
            box.addView(vLab); box.addView(sbV);

            final android.widget.SeekBar[] bars = {sbH, sbS, sbV};
            updateColor[0] = color -> {
                android.graphics.Color.colorToHSV(color, hsv);
                sbH.setProgress(Math.round(hsv[0]));
                sbS.setProgress(Math.round(hsv[1] * 100));
                sbV.setProgress(Math.round(hsv[2] * 100));
                String hex = String.format("#%02X%02X%02X",
                        (color >>> 16) & 0xFF, (color >>> 8) & 0xFF, color & 0xFF);
                et.setText(hex);
                pbg.setColor(color);
                preview.setBackgroundDrawable(pbg);
            };
            android.widget.SeekBar.OnSeekBarChangeListener l =
                    new android.widget.SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(android.widget.SeekBar s, int prog, boolean fromUser) {
                    if (!fromUser) return;
                    hsv[0] = sbH.getProgress();
                    hsv[1] = sbS.getProgress() / 100f;
                    hsv[2] = sbV.getProgress() / 100f;
                    int rgb = android.graphics.Color.HSVToColor(hsv);
                    String hex = String.format("#%02X%02X%02X",
                            (rgb >>> 16) & 0xFF, (rgb >>> 8) & 0xFF, rgb & 0xFF);
                    et.setText(hex);
                    pbg.setColor(rgb);
                    preview.setBackgroundDrawable(pbg);
                }
                @Override public void onStartTrackingTouch(android.widget.SeekBar s) {}
                @Override public void onStopTrackingTouch(android.widget.SeekBar s) {}
            };
            for (android.widget.SeekBar sb : bars) sb.setOnSeekBarChangeListener(l);

            showMenuDialog(new android.app.AlertDialog.Builder(c)
                    .setTitle(title + "（调色板）")
                    .setView(box)
                    .setPositiveButton("确定", (d, w) -> {
                        String hex = et.getText().toString().trim();
                        try {
                            int parsed = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion.colorOf(hex);
                            // 保留原色 alpha，让"不透明度"独立设置继续生效
                            String merged = String.format("#%02X%02X%02X%02X",
                                    baseAlpha, (parsed >>> 16) & 0xFF, (parsed >>> 8) & 0xFF, parsed & 0xFF);
                            set.accept(merged);
                            if (item != null) item.setText(title + "：" + merged);
                            applyDiy();
                        } catch (Throwable ignored) {}
                    })
                    .setNegativeButton("取消", null));
        }

        private void diyText(LinearLayout p, String title, java.util.function.Supplier<String> get,
                             java.util.function.Consumer<String> set) {
            p.addView(drawerItem(title + "：" + get.get(), () -> {
                final android.widget.EditText et = new android.widget.EditText(c);
                et.setText(get.get());
                et.setTextColor(C_TEXT);
                et.setSingleLine(true);
                showMenuDialog(new android.app.AlertDialog.Builder(c)
                        .setTitle(title)
                        .setView(et)
                        .setPositiveButton("确定", (d, w) -> {
                            set.accept(et.getText().toString().trim());
                            applyDiy();
                        })
                        .setNegativeButton("取消", null));
            }));
        }

        /** v7.19: 选择后即时刷新设置项上显示的风格名（原实现只改样式、不更新文字）。 */
        private void diyOption(LinearLayout p, String title, int get, String[] names,
                               java.util.function.Consumer<Integer> set) {
            final TextView[] item = new TextView[1];
            item[0] = drawerItem(title + "：" + (names[get] == null ? "" : names[get]), () ->
                    showMenuDialog(new android.app.AlertDialog.Builder(c)
                            .setTitle(title)
                            .setSingleChoiceItems(names, get, (d, which) -> {
                                set.accept(which);
                                d.dismiss();
                                if (item[0] != null) {
                                    item[0].setText(title + "：" + (names[which] == null ? "" : names[which]));
                                }
                                applyDiy();
                            })
                            .setNegativeButton("取消", null)));
            p.addView(item[0]);
        }

        private void diyImage(LinearLayout p, String title, String key) {
            LinearLayout row = new LinearLayout(c);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(c, 10), dp(c, 6), dp(c, 10), dp(c, 6));
            TextView t = label(c, title, 11, C_TEXT);
            t.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(t);
            TextView pick = label(c, "选择", 11, C_ACCENT);
            pick.setPadding(dp(c, 8), dp(c, 4), dp(c, 8), dp(c, 4));
            pick.setOnClickListener(v -> { try { host.pickStyleImage(key); } catch (Throwable ignored) {} });
            row.addView(pick);
            TextView clr = label(c, "清除", 11, C_SUB);
            clr.setPadding(dp(c, 8), dp(c, 4), dp(c, 4), dp(c, 4));
            clr.setOnClickListener(v -> {
                try { host.clearStyleImage(key); } catch (Throwable ignored) {}
                applyDiy();
            });
            row.addView(clr);
            p.addView(row);
        }

        private void buildDiyPanel(LinearLayout box) {
            final ru.queuejw.lumetro.components.freeform.WorkbenchStyle style =
                    new ru.queuejw.lumetro.components.freeform.WorkbenchStyle(c);
            final ru.queuejw.lumetro.components.freeform.StyleImageStore store =
                    ru.queuejw.lumetro.components.freeform.StyleImageStore.INSTANCE;

            // 1. 快捷栏底板
            LinearLayout s1 = diySection(box, "快捷栏底板");
            diySlider(s1, "快捷栏高度", 40, 320, style.getKeyboardHeightDp(), "dp", style::setKeyboardHeightDp);
            diyColor(s1, "快捷栏底色", style::getKeyboardPanelColor, style::setKeyboardPanelColor);
            diySlider(s1, "快捷栏不透明度", 0, 100, style.getKeyboardPanelAlpha(), "%", style::setKeyboardPanelAlpha);
            diyImage(s1, "快捷栏背景图片", store.KEYBOARD_PANEL);

            // 2. 快捷栏键帽（含宽高独立）
            LinearLayout s2 = diySection(box, "快捷栏键帽");
            diyOption(s2, "键帽风格", style.getKeycapStyle(),
                    ru.queuejw.lumetro.components.ui.keycap.KeycapDrawable.STYLE_NAMES,
                    style::setKeycapStyle);
            diySlider(s2, "键帽圆角", 0, 20, style.getKeycapCornerDp(), "dp", style::setKeycapCornerDp);
            diySlider(s2, "键帽厚度", 0, 8, style.getKeycapDepthDp(), "dp", style::setKeycapDepthDp);
            diySlider(s2, "键间距", 0, 10, style.getKeyGapDp(), "dp", style::setKeyGapDp);
            diySlider(s2, "键位宽度", 32, 120, style.getShortcutKeyWidthDp(), "dp", style::setShortcutKeyWidthDp);
            diySlider(s2, "键位高度", 32, 120, style.getShortcutKeyHeightDp(), "dp", style::setShortcutKeyHeightDp);
            diyColor(s2, "按键顶部色", style::getKeyTopColor, style::setKeyTopColor);
            diyColor(s2, "按键底部色", style::getKeyBottomColor, style::setKeyBottomColor);
            diyColor(s2, "按下顶部色", style::getKeyPressedTopColor, style::setKeyPressedTopColor);
            diyColor(s2, "按下底部色", style::getKeyPressedBottomColor, style::setKeyPressedBottomColor);
            diySwitch(s2, "金属边框贴图", style.getKeycapFrameEnabled(), style::setKeycapFrameEnabled);
            diySlider(s2, "边框不透明度", 0, 100, style.getKeycapFrameAlpha(), "%", style::setKeycapFrameAlpha);
            diyImage(s2, "边框图片", store.KEYCAP_FRAME);
            diyImage(s2, "键帽贴图", store.KEYCAP);

            // 3. 快捷栏文字
            LinearLayout s3 = diySection(box, "快捷栏文字");
            diySlider(s3, "数字键字号", 10, 24, style.getDigitTextSizeSp(), "sp", style::setDigitTextSizeSp);
            diySlider(s3, "功能键字号", 8, 20, style.getFunctionTextSizeSp(), "sp", style::setFunctionTextSizeSp);
            diySlider(s3, "副文字字号", 6, 14, style.getSubTextSizeSp(), "sp", style::setSubTextSizeSp);
            diyColor(s3, "主文字颜色", style::getPrimaryTextColor, style::setPrimaryTextColor);
            diyColor(s3, "副文字颜色", style::getSubTextColor, style::setSubTextColor);

            // 4. 上方对话框（原 AI 栏）
            LinearLayout s4 = diySection(box, "上方对话框");
            diySwitch(s4, "显示上方对话框", style.getAiBarVisible(), style::setAiBarVisible);
            diyColor(s4, "上方对话框底色", style::getAiBarColor, style::setAiBarColor);
            diyColor(s4, "上方对话框文字色", style::getAiBarTextColor, style::setAiBarTextColor);
            diyImage(s4, "上方对话框背景图片", store.AI_BAR);

            // 5. 顶部标签栏（AI窗顶部）
            LinearLayout s5 = diySection(box, "顶部标签栏");
            diySwitch(s5, "显示顶部标签栏", style.getTopBarVisible(), style::setTopBarVisible);
            diySlider(s5, "顶部栏高度(0自适应)", 0, 64, style.getTopBarHeightDp(), "dp", style::setTopBarHeightDp);
            diyColor(s5, "顶部栏底色", style::getTopBarColor, style::setTopBarColor);
            diySlider(s5, "顶部栏不透明度", 0, 100, style.getTopBarAlpha(), "%", style::setTopBarAlpha);
            diySlider(s5, "顶部栏圆角", 0, 24, style.getTopBarCornerDp(), "dp", style::setTopBarCornerDp);
            diySlider(s5, "顶部栏字号", 8, 22, style.getTopBarTextSizeSp(), "sp", style::setTopBarTextSizeSp);
            diyColor(s5, "未选中文字色", style::getTopBarTextColor, style::setTopBarTextColor);
            diyColor(s5, "选中文字色", style::getTopBarActiveColor, style::setTopBarActiveColor);
            diyColor(s5, "选中底色", style::getTopBarActiveBgColor, style::setTopBarActiveBgColor);
            diyImage(s5, "顶部栏背景图片", store.TOP_BAR);

            // 6. 顶部状态栏（对话区标题栏）
            LinearLayout s6 = diySection(box, "顶部状态栏");
            diySwitch(s6, "显示顶部状态栏", style.getChatHeaderVisible(), style::setChatHeaderVisible);
            diyColor(s6, "状态栏底色", style::getChatHeaderColor, style::setChatHeaderColor);
            diyColor(s6, "状态栏文字色", style::getChatHeaderTextColor, style::setChatHeaderTextColor);
            diySlider(s6, "状态栏字号", 8, 20, style.getChatHeaderTextSizeSp(), "sp", style::setChatHeaderTextSizeSp);
            diyImage(s6, "状态栏背景图片", store.CHAT_HEADER);

            // 7. 底部输入栏与发送按钮
            LinearLayout s7 = diySection(box, "底部输入栏");
            diySwitch(s7, "显示底部输入栏", style.getInputBarVisible(), style::setInputBarVisible);
            diySlider(s7, "输入栏高度(0自适应)", 0, 96, style.getInputBarHeightDp(), "dp", style::setInputBarHeightDp);
            diyColor(s7, "输入栏底色", style::getInputBarColor, style::setInputBarColor);
            diySlider(s7, "输入栏不透明度", 0, 100, style.getInputBarAlpha(), "%", style::setInputBarAlpha);
            diySlider(s7, "输入栏圆角", 0, 24, style.getInputBarCornerDp(), "dp", style::setInputBarCornerDp);
            diyColor(s7, "输入文字色", style::getInputBarTextColor, style::setInputBarTextColor);
            diyColor(s7, "提示文字色", style::getInputBarHintColor, style::setInputBarHintColor);
            diySlider(s7, "输入字号", 9, 24, style.getInputBarTextSizeSp(), "sp", style::setInputBarTextSizeSp);
            diyText(s7, "输入框提示", style::getInputBarHint, style::setInputBarHint);
            diyImage(s7, "输入栏背景图片", store.INPUT_BAR);
            diySwitch(s7, "显示发送按钮", style.getSendBtnVisible(), style::setSendBtnVisible);
            diyOption(s7, "发送按钮图标",
                    Math.max(0, java.util.Arrays.asList(ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                            .getSEND_ICON_OPTIONS()).indexOf(style.getSendBtnText())),
                    ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion.getSEND_ICON_OPTIONS(),
                    which -> style.setSendBtnText(ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                            .getSEND_ICON_OPTIONS()[which]));
            diyOption(s7, "发送按钮形状", style.getSendBtnShape(),
                    ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion.getSEND_SHAPE_OPTIONS(),
                    style::setSendBtnShape);
            diyImage(s7, "发送按钮自定义图标（自动压缩）", store.SEND_ICON);
            diyText(s7, "发送按钮文字", style::getSendBtnText, style::setSendBtnText);
            diyColor(s7, "发送按钮底色", style::getSendBtnColor, style::setSendBtnColor);
            diyColor(s7, "发送按钮文字色", style::getSendBtnTextColor, style::setSendBtnTextColor);
            diySlider(s7, "发送按钮字号", 9, 24, style.getSendBtnTextSizeSp(), "sp", style::setSendBtnTextSizeSp);

            // 8. 输入框下方的底部槽切换栏（v7.19）
            LinearLayout s8 = diySection(box, "底部槽切换栏");
            diySwitch(s8, "显示底部槽切换栏", style.getSlotBarVisible(), style::setSlotBarVisible);
            diySlider(s8, "底部栏高度(0自适应)", 0, 64, style.getSlotBarHeightDp(), "dp", style::setSlotBarHeightDp);
            diyColor(s8, "底部栏底色", style::getSlotBarColor, style::setSlotBarColor);
            diySlider(s8, "底部栏不透明度", 0, 100, style.getSlotBarAlpha(), "%", style::setSlotBarAlpha);
            diySlider(s8, "底部栏圆角", 0, 24, style.getSlotBarCornerDp(), "dp", style::setSlotBarCornerDp);
            diySlider(s8, "底部栏字号", 8, 20, style.getSlotBarTextSizeSp(), "sp", style::setSlotBarTextSizeSp);
            diyColor(s8, "未选中文字色", style::getSlotBarTextColor, style::setSlotBarTextColor);
            diyColor(s8, "选中文字色", style::getSlotBarActiveColor, style::setSlotBarActiveColor);
            diyColor(s8, "选中底色", style::getSlotBarActiveBgColor, style::setSlotBarActiveBgColor);
            diyColor(s8, "未选中底色", style::getSlotBarInactiveBgColor, style::setSlotBarInactiveBgColor);
            diyImage(s8, "底部栏背景图片", store.SLOT_BAR);

            // 9. v7.52: AI 窗口键帽（专属窗框风格，0=原生圆角）
            LinearLayout s9 = diySection(box, "AI 窗口键帽");
            diyOption(s9, "窗框键帽风格", style.getAiWindowKeycapStyle(),
                    ru.queuejw.lumetro.components.ui.keycap.UiKeycap.WIN_STYLE_NAMES,
                    style::setAiWindowKeycapStyle);
            diySlider(s9, "窗框圆角", 0, 48, style.getAiWindowKeycapCornerDp(), "dp", style::setAiWindowKeycapCornerDp);
            diySlider(s9, "键帽厚度", 0, 20, style.getAiWindowKeycapDepthDp(), "dp", style::setAiWindowKeycapDepthDp);
            diyColor(s9, "键面顶部色", style::getAiWindowKeycapTopColor, style::setAiWindowKeycapTopColor);
            diyColor(s9, "底座/底唇色", style::getAiWindowKeycapBottomColor, style::setAiWindowKeycapBottomColor);
            diySlider(s9, "边框不透明度", 0, 100, style.getAiWindowKeycapFrameAlpha(), "%", style::setAiWindowKeycapFrameAlpha);

            // 10. v7.52: 顶部标签按钮键帽（快捷/全局/文件/新闻）
            LinearLayout s10 = diySection(box, "顶部标签按钮键帽");
            diyOption(s10, "标签键帽风格", style.getTopTabKeycapStyle(),
                    ru.queuejw.lumetro.components.ui.keycap.UiKeycap.TAB_STYLE_NAMES,
                    style::setTopTabKeycapStyle);
            diySlider(s10, "键帽圆角", 0, 24, style.getTopTabKeycapCornerDp(), "dp", style::setTopTabKeycapCornerDp);
            diySlider(s10, "键帽厚度", 0, 8, style.getTopTabKeycapDepthDp(), "dp", style::setTopTabKeycapDepthDp);
            diyColor(s10, "选中键面顶部色", style::getTopTabKeycapTopColor, style::setTopTabKeycapTopColor);
            diyColor(s10, "选中底座/下划线色", style::getTopTabKeycapBottomColor, style::setTopTabKeycapBottomColor);
            diyColor(s10, "未选中顶部色", style::getTopTabInactiveTopColor, style::setTopTabInactiveTopColor);
            diyColor(s10, "未选中底座色", style::getTopTabInactiveBottomColor, style::setTopTabInactiveBottomColor);

            // 11. v7.52: 底部标签按钮键帽（搜索/对话/自定义模式）
            LinearLayout s11 = diySection(box, "底部标签按钮键帽");
            diyOption(s11, "标签键帽风格", style.getSlotTabKeycapStyle(),
                    ru.queuejw.lumetro.components.ui.keycap.UiKeycap.TAB_STYLE_NAMES,
                    style::setSlotTabKeycapStyle);
            diySlider(s11, "键帽圆角", 0, 24, style.getSlotTabKeycapCornerDp(), "dp", style::setSlotTabKeycapCornerDp);
            diySlider(s11, "键帽厚度", 0, 8, style.getSlotTabKeycapDepthDp(), "dp", style::setSlotTabKeycapDepthDp);
            diyColor(s11, "选中键面顶部色", style::getSlotTabKeycapTopColor, style::setSlotTabKeycapTopColor);
            diyColor(s11, "选中底座/下划线色", style::getSlotTabKeycapBottomColor, style::setSlotTabKeycapBottomColor);
            diyColor(s11, "未选中顶部色", style::getSlotTabInactiveTopColor, style::setSlotTabInactiveTopColor);
            diyColor(s11, "未选中底座色", style::getSlotTabInactiveBottomColor, style::setSlotTabInactiveBottomColor);

            box.addView(drawerItem("恢复外观默认", () ->
                    confirmAction("恢复 AI 窗外观默认？", "将清空所有 DIY 外观与导入的图片。", () -> {
                        style.reset();
                        for (String k : new String[]{
                                store.KEYBOARD_PANEL, store.AI_BAR, store.WORKBENCH,
                                store.KEYCAP, store.KEYCAP_FRAME,
                                store.TOP_BAR, store.CHAT_HEADER, store.INPUT_BAR, store.SLOT_BAR,
                                store.SEND_ICON}) {
                            try { host.clearStyleImage(k); } catch (Throwable ignored) {}
                        }
                        applyDiy();
                        ru.queuejw.lumetro.utils.FloatToast.show(c, "已恢复默认外观", Toast.LENGTH_SHORT);
                    })));
        }

        /** v6.67: 折叠/展开内嵌任务记录面板；展开时读取最新 Store/经验/开关重建。 */
        private void toggleHistory() {
            historyExpanded = !historyExpanded;
            historyScroll.setVisibility(historyExpanded ? View.VISIBLE : View.GONE);
            historyArrow.setText(historyExpanded ? "▾  任务记录" : "▸  任务记录"); // v6.85: 去 🗂
            if (historyExpanded) refreshHistoryList();
        }

        /** v6.69: 用原生 Store/经验/开关重建任务记录面板（4 组，纯本地零 token）。
         *  v6.85: 每组改为可折叠卡片，默认全收起——「该折叠的折叠」，只展示分组名。 */
        private void refreshHistoryList() {
            if (historyListBox == null) return;
            historyListBox.removeAllViews();

            // ===== 卡片1: 任务归档（成功 + 失败）=====
            LinearLayout archiveBody = collapsibleCard("任务归档", expArchive);
            try {
                java.util.List<ru.queuejw.lumetro.web.TaskReplayStore.TaskReplay> done =
                        ru.queuejw.lumetro.web.TaskReplayStore.getInstance(c).list();
                java.util.List<ru.queuejw.lumetro.web.FailedTaskStore.FailedTask> failed =
                        ru.queuejw.lumetro.web.FailedTaskStore.getInstance(c).list();
                TextView h = label(c, "已归档 (" + done.size() + ")", 12, C_SUB);
                h.setPadding(dp(c, 10), dp(c, 8), dp(c, 10), dp(c, 4));
                archiveBody.addView(h);
                if (done.isEmpty()) {
                    archiveBody.addView(hintLine("完成一次控制任务后自动归档"));
                }
                for (ru.queuejw.lumetro.web.TaskReplayStore.TaskReplay tr : done) {
                    int steps = 0;
                    try { steps = new org.json.JSONArray(tr.getStepsJson()).length(); } catch (Throwable ig) {}
                    archiveBody.addView(historyRow(tr.getId(), tr.getTitle(),
                            steps + " 步 · 收藏后从快捷栏回放", false));
                }
                TextView fh = label(c, "失败记录 (" + failed.size() + ")", 12, C_SUB);
                fh.setPadding(dp(c, 10), dp(c, 10), dp(c, 10), dp(c, 4));
                archiveBody.addView(fh);
                if (failed.isEmpty()) {
                    archiveBody.addView(hintLine("暂无失败记录"));
                }
                for (ru.queuejw.lumetro.web.FailedTaskStore.FailedTask ft : failed) {
                    archiveBody.addView(historyRow(ft.getId(), ft.getTitle(),
                            "失败：" + ft.getReason(), true));
                }
            } catch (Throwable t) {
                archiveBody.addView(hintLine("归档读取失败：" + t.getMessage()));
            }

            // ===== 卡片2: 任务经验 =====
            LinearLayout expBody = collapsibleCard("任务经验", expandedExp);
            // v6.85: 始终填充内容（body 默认 GONE），确保点击展开即有数据；避免首次展开空面板。
            addExpViews(expBody);
            expBody.addView(drawerMiniBtn("清空经验", () ->
                    confirmAction("清空任务经验？", "下次任务将从零重新积累，不可撤销。", () -> {
                        try { host.clearSearchExpData(); } catch (Throwable ignored) {}
                        refreshHistoryList();
                    })));

            // ===== 卡片3: 反馈与诊断 =====
            LinearLayout diagBody = collapsibleCard("反馈与诊断", expDiag);
            diagBody.addView(drawerMiniBtn("导出调试反馈", () -> {
                try { host.exportTaskLog(); } catch (Throwable ignored) {}
            }));
            diagBody.addView(drawerMiniBtn("调试记录：" + (safeDebug() ? "开" : "关") + "（点按切换）",
                    () -> {
                        try { host.toggleDebugRecord(); } catch (Throwable ignored) {}
                        refreshHistoryList();
                    }));
            diagBody.addView(drawerMiniBtn("诊断完整反馈：" + (safeDiag() ? "开" : "关") + "（点按切换）",
                    () -> {
                        try { host.toggleDiagFull(); } catch (Throwable ignored) {}
                        refreshHistoryList();
                    }));

            // ===== 卡片4: 清理数据 =====
            LinearLayout cleanBody = collapsibleCard("清理数据", expClean);
            cleanBody.addView(drawerMiniBtn("清空失败记录", () ->
                    confirmAction("清空全部失败记录？", "成功归档不受影响，不可撤销。", () -> {
                        try { host.clearFailedTasks(); } catch (Throwable ignored) {}
                        refreshHistoryList();
                    })));
            cleanBody.addView(drawerMiniBtn("清空调试数据", () ->
                    confirmAction("清空调试数据？", "删除会话备份与 AI 往返记录，失败记录保留，不可撤销。", () -> {
                        try { host.clearDebugData(); } catch (Throwable ignored) {}
                        refreshHistoryList();
                    })));
        }

        /** v6.85: 可折叠卡片——标题行点击展开/收起，返回内容容器供填充。
         *  state[0] 在卡片重建时作为初始展开态；toggleExp 不再需要（整卡即折叠单元）。 */
        private LinearLayout collapsibleCard(String title, final boolean[] state) {
            LinearLayout card = new LinearLayout(c);
            card.setOrientation(LinearLayout.VERTICAL);
            android.graphics.drawable.GradientDrawable bg =
                    new android.graphics.drawable.GradientDrawable();
            bg.setColor(C_ELEVATED);
            bg.setCornerRadius(dp(c, 8));
            card.setBackgroundDrawable(bg);
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cp.setMargins(0, 0, 0, dp(c, 6));
            card.setLayoutParams(cp);

            final TextView head = label(c, (state[0] ? "▾  " : "▸  ") + title, 12, C_ACCENT);
            head.setPadding(dp(c, 10), dp(c, 11), dp(c, 10), dp(c, 11));
            card.addView(head);

            final LinearLayout body = new LinearLayout(c);
            body.setOrientation(LinearLayout.VERTICAL);
            body.setVisibility(state[0] ? View.VISIBLE : View.GONE);
            card.addView(body);

            head.setOnClickListener(v -> {
                state[0] = !state[0];
                head.setText((state[0] ? "▾  " : "▸  ") + title);
                body.setVisibility(state[0] ? View.VISIBLE : View.GONE);
            });
            historyListBox.addView(card);
            return body;
        }

        /** 解析 getSearchExpJson 并渲染经验条目（v6.85: 渲染到指定容器，去 🧠 emoji） */
        private void addExpViews(LinearLayout target) {
            try {
                String raw = host.getSearchExpJson();
                org.json.JSONObject apps = new org.json.JSONObject(
                        raw == null ? "{}" : raw).optJSONObject("apps");
                if (apps == null || apps.length() == 0) {
                    target.addView(hintLine("暂无任务经验，跑几次任务后自动沉淀"));
                    return;
                }
                java.util.Iterator<String> keys = apps.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    org.json.JSONObject e = apps.getJSONObject(k);
                    String alias = e.optString("alias", k);
                    int succ = e.optInt("success", 0), fail = e.optInt("fail", 0);
                    target.addView(hintLine(alias + "  成功 " + succ + " / 失败 " + fail));
                    org.json.JSONObject lessons = e.optJSONObject("lessons");
                    if (lessons != null) {
                        java.util.Iterator<String> lk = lessons.keys();
                        while (lk.hasNext()) {
                            String l = lk.next();
                            target.addView(hintLine("· " + l + " ×" + lessons.optInt(l)));
                        }
                    }
                }
            } catch (Throwable t) {
                target.addView(hintLine("经验读取失败：" + t.getMessage()));
            }
        }

        /** 二次确认弹窗（复用宿主 Context，通常是 Activity） */
        private void confirmAction(String title, String msg, Runnable onYes) {
            try {
                showMenuDialog(new android.app.AlertDialog.Builder(c)
                        .setTitle(title).setMessage(msg)
                        .setNegativeButton("取消", null)
                        .setPositiveButton("确定", (d, w) -> onYes.run()));
            } catch (Throwable t) {
                // Context 非 Activity 时降级：直接执行
                onYes.run();
            }
        }

        private TextView hintLine(String text) {
            TextView e = label(c, text, 11, C_SUB);
            e.setPadding(dp(c, 10), dp(c, 2), dp(c, 10), dp(c, 6));
            return e;
        }

        /** 开关状态读取的异常兜底辅助（避免局部变量 final 赋值歧义） */
        private boolean safeDebug() { try { return host.getDebugRecordState(); } catch (Throwable t) { return true; } }
        private boolean safeDiag() { try { return host.getDiagFullState(); } catch (Throwable t) { return false; } }

        /** v6.67: 单条历史记录行：标题 + meta + 收藏/详情/删除（v6.85 去 emoji）。 */
        private View historyRow(final String id, String title, String meta, final boolean isFail) {
            LinearLayout row = new LinearLayout(c);
            row.setOrientation(LinearLayout.VERTICAL);
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(C_AI_BUBBLE);
            bg.setCornerRadius(dp(c, 7));
            row.setBackgroundDrawable(bg);
            row.setPadding(dp(c, 9), dp(c, 8), dp(c, 9), dp(c, 8));
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.setMargins(0, 0, 0, dp(c, 6));
            row.setLayoutParams(rlp);

            TextView t = label(c, title, 12, C_TEXT);
            t.setMaxLines(2);
            t.setEllipsize(android.text.TextUtils.TruncateAt.END);
            row.addView(t);
            TextView m = label(c, meta, 10, C_SUB);
            m.setPadding(0, dp(c, 2), 0, dp(c, 6));
            row.addView(m);

            LinearLayout ops = new LinearLayout(c);
            ops.setOrientation(LinearLayout.HORIZONTAL);
            if (isFail) {
                ops.addView(drawerMiniBtn("详情", () -> host.showFailedTaskDetail(id))); // v6.85: 去 👁
            } else {
                ops.addView(drawerMiniBtn("收藏", () -> host.favoriteHistoryTask(id))); // v6.85: 去 ⭐
            }
            ops.addView(drawerMiniBtn("删除", () -> { // v6.85: 去 🗑
                try {
                    if (isFail) ru.queuejw.lumetro.web.FailedTaskStore.getInstance(c).remove(id);
                    else ru.queuejw.lumetro.web.TaskReplayStore.getInstance(c).remove(id);
                    refreshHistoryList();
                    ru.queuejw.lumetro.utils.FloatToast.show(c, "已删除", Toast.LENGTH_SHORT);
                } catch (Throwable ignored) {}
            }));
            row.addView(ops);
            return row;
        }

        /** v6.67: 历史行内的小型操作按钮。 */
        private TextView drawerMiniBtn(String text, Runnable onClick) {
            TextView t = label(c, text, 11, C_ACCENT);
            t.setPadding(dp(c, 8), dp(c, 3), dp(c, 8), dp(c, 3));
            t.setOnClickListener(v -> onClick.run());
            return t;
        }

        private TextView drawerItem(String text, Runnable onClick) {
            TextView t = label(c, text, 14, C_TEXT);
            t.setPadding(dp(c, 10), dp(c, 13), dp(c, 10), dp(c, 13));
            t.setOnClickListener(v -> onClick.run());
            return t;
        }

        private void openDrawer() {
            if (drawerPanel == null) return;
            drawerMask.setVisibility(View.VISIBLE);
            drawerPanel.animate().cancel();
            drawerPanel.animate().translationX(0f).setDuration(180)
                    .withEndAction(() -> drawerPanel.setTranslationX(0f)).start();
            drawerOpen = true;
        }

        private void closeDrawer() {
            if (drawerPanel == null) return;
            final float hidden = -dp(c, 260); // 与抽屉宽度一致，避免露出一半卡住
            drawerMask.setVisibility(View.GONE);
            drawerPanel.animate().cancel();
            drawerPanel.animate().translationX(hidden).setDuration(180)
                    .withEndAction(() -> drawerPanel.setTranslationX(hidden)).start();
            drawerOpen = false;
        }

        /** 面板离开前台时注销对话监听，避免内存泄漏/重复回调。 */
        public void onDetach() {
            try {
                if (chatListener != null) {
                    ru.queuejw.lumetro.ai.AiConsoleClient.INSTANCE.removeJavaListener(chatListener);
                    chatListener = null;
                }
            } catch (Throwable ignored) {}
        }

        public EditText input() { return input; }

        /** 当前输入框末尾 token（供外部回写收藏后保留筛选）。 */
        public String currentFilter() {
            try { return trailingToken(input.getText().toString()); } catch (Throwable e) { return ""; }
        }

        /**
         * v4.7: 本机搜索槽不在前台时清空输入框 + 清除工作台应用匹配浮层。
         * 只在离前台（切槽/失焦/暂停/进控制台）时调用，回到槽0 保持干净。
         */
        public void clearInput() {
            try { host.submitAppQuery(""); } catch (Throwable ignored) {}
            // v7.27: 非「快捷」tab 时保留全局检索输入与结果，避免隐藏/重开 AI 窗误清空。
            if (activeTab != 0) return;
            try {
                input.setText("");
                input.setSelection(0);   // v5.0: 光标复位到起点
            } catch (Throwable ignored) {}
            try { renderShortcuts(); } catch (Throwable ignored) {}
        }

        /** v4.3/v4.4: 导入工作台预填 token → 灌进搜索框并驱动工作台实时应用匹配。 */
        public void setQuery(String q) {
            input.setText(q == null ? "" : q);
            input.setSelection(input.getText().length());
            host.submitAppQuery(trailingToken(input.getText().toString()));
        }

        /**
         * v4.4: 提取输入框末尾连续字母/数字/汉字 token（去所有空白），与 Web hook
         * 一致——避免把整句中文对话传给工作台匹配，只取正在拼的那一段。
         */
        private static String trailingToken(String s) {
            if (s == null || s.isEmpty()) return "";
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("[A-Za-z0-9\\u4e00-\\u9fff][A-Za-z0-9\\u4e00-\\u9fff\\s]*$")
                    .matcher(s);
            if (!m.find()) return "";
            return m.group().replaceAll("\\s", "").toLowerCase();
        }

        /** v7.48: 构造下一页轻量预览（同配色 tab 行 + 页标题），贴在当前页侧边跟手滑入。 */
        private void showNeighborPreview(int next, int width) {
            if (neighborPreview == null) return;
            // v7.55: 循环切页后 next 可能小于 activeTab（末页 → 首页），方向按循环步长判定
            int nTabs = Math.max(1, tabNames.length);
            neighborSide = ((next - activeTab + nTabs) % nTabs == 1) ? 1 : -1;
            neighborPreview.removeAllViews();
            neighborPreview.setBackgroundColor(C_BG);
            LinearLayout bar = new LinearLayout(c);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setBackgroundColor(C_BG);
            TextView burger = label(c, "≡", 22, C_TEXT);
            burger.setGravity(Gravity.CENTER);
            burger.setPadding(dp(c, 14), dp(c, 6), dp(c, 14), dp(c, 6));
            bar.addView(burger, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            for (int i = 0; i < tabNames.length; i++) {
                TextView t = label(c, tabNames[i], 12, i == next ? Color.WHITE : C_SUB);
                t.setGravity(Gravity.CENTER);
                t.setPadding(dp(c, 6), dp(c, 9), dp(c, 6), dp(c, 9));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                lp.setMargins(dp(c, 3), 0, dp(c, 3), 0);
                t.setLayoutParams(lp);
                bar.addView(t);
            }
            neighborPreview.addView(bar, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            TextView hint = label(c, tabStatusHint(next), 12, C_SUB);
            hint.setPadding(dp(c, 10), dp(c, 4), dp(c, 4), dp(c, 4));
            neighborPreview.addView(hint, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            neighborPreview.setVisibility(View.VISIBLE);
            neighborPreview.setAlpha(1f);
            neighborPreview.setTranslationX(neighborSide * width);
        }

        private String tabStatusHint(int idx) {
            switch (idx) {
                case 1: return "●  Quick Search · 全局检索";
                case 2: return "●  Quick Search · 文件检索";
                case 3: return "● 今日热榜";
                default: return "●  手机控制 · 就绪";
            }
        }

        private void hideNeighborPreview() {
            if (neighborPreview == null) return;
            neighborPreview.setVisibility(View.GONE);
            neighborPreview.setTranslationX(0f);
        }

        private void onTab(int idx) { onTab(idx, false); }

        private void onTab(int idx, boolean fromDrag) {
            if (!fromDrag && panelRoot != null) {
                if (dragAnim != null) { dragAnim.cancel(); dragAnim = null; }
                panelRoot.setTranslationX(0f);
                hideNeighborPreview();
            }
            int prev = activeTab;
            activeTab = idx;
            // v7.46: 离开新闻卡片后复位到新闻主页（全部筛选、清空搜索、回滚到顶部）
            if (prev == 3 && idx != 3 && newsTab != null) newsTab.resetToHome();
            if (chatScroll != null) chatScroll.scrollTo(0, 0);
            try {
                c.getSharedPreferences(PREF_SEARCH_TAB, Context.MODE_PRIVATE).edit()
                        .putInt("tab", idx).apply();
            } catch (Throwable ignored) {}
            refreshTabColors();
            if (globalQueryTask != null) {
                globalHandler.removeCallbacks(globalQueryTask);
                globalQueryTask = null;
            }
            if (idx == 0) {
                if (prev != 0) {
                    suppressShortcutRender = true;
                    try { input.setText(""); input.setSelection(0); } catch (Throwable ignored) {}
                    finally { suppressShortcutRender = false; }
                    try { host.submitAppQuery(""); } catch (Throwable ignored) {}
                }
                shortcutScroll.setVisibility(View.VISIBLE);
                if (chatStatus != null) chatStatus.setText("●  手机控制 · 就绪");
                if (globalClearBtn != null) {
                    globalClearBtn.setText("清空");
                    globalClearBtn.setVisibility(View.VISIBLE);
                }
                if (newsPullRefresh != null) newsPullRefresh.setPullEnabled(false);
                renderedChatSignatures.clear();
                renderShortcuts();
                refreshChat();
            } else if (idx == 1 || idx == 2) {
                // v7.25: Quick Search 统一检索；v7.28: 文件检索独立到「文件」tab
                shortcutScroll.setVisibility(View.GONE);
                chatWrap.setVisibility(View.VISIBLE);
                if (chatStatus != null) chatStatus.setText(idx == 1
                        ? "●  Quick Search · 全局检索" : "●  Quick Search · 文件检索");
                if (globalClearBtn != null) {
                    globalClearBtn.setText("语法");
                    globalClearBtn.setVisibility(View.VISIBLE);
                }
                if (newsPullRefresh != null) newsPullRefresh.setPullEnabled(false);
                renderedChatSignatures.clear();
                String q = input.getText() == null ? "" : input.getText().toString().trim();
                renderGlobalResults(q, idx);
            } else if (idx == 3) {
                // v7.40: DailyHot 六源热榜「新闻」页；v7.44: 移除顶部刷新按钮，改顶部下拉刷新
                shortcutScroll.setVisibility(View.GONE);
                chatList.removeAllViews();
                chatWrap.setVisibility(View.VISIBLE);
                if (globalClearBtn != null) globalClearBtn.setVisibility(View.GONE);
                if (newsPullRefresh != null) newsPullRefresh.setPullEnabled(true);
                renderedChatSignatures.clear();
                if (newsTab != null) newsTab.activate();
                else chatList.addView(label(c, "新闻页初始化中…", 13, C_SUB));
            } else {
                shortcutScroll.setVisibility(View.GONE);
                chatList.removeAllViews();
                if (globalClearBtn != null) globalClearBtn.setVisibility(View.VISIBLE);
                if (newsPullRefresh != null) newsPullRefresh.setPullEnabled(false);
                TextView hint = label(c, tabNames[idx] + "搜索即将支持\n切回「快捷」页使用手机控制",
                        13, C_SUB);
                hint.setGravity(Gravity.CENTER);
                hint.setPadding(dp(c, 12), dp(c, 40), dp(c, 12), dp(c, 40));
                chatList.addView(hint);
                chatWrap.setVisibility(View.VISIBLE);
                renderedChatSignatures.clear(); // 切回 tab0 时强制重建日志
            }
        }

        /** v7.25: 120ms 防抖，后台线程执行 Quick Search 模糊检索，不阻塞 UI/IME。 */
        private void scheduleGlobalQuery(String q) {
            if (globalQueryTask != null) globalHandler.removeCallbacks(globalQueryTask);
            final int tab = activeTab;
            globalQueryTask = () -> {
                globalQueryTask = null;
                if (activeTab == tab) renderGlobalResults(q, tab);
            };
            globalHandler.postDelayed(globalQueryTask, 120L);
        }

        /** 按 Quick Search 原项目的结果分区顺序与默认可见条数（ExpandableResultsCard 语义）。 */
        private static final String[] SECTION_KINDS = {
                "TOP", "HISTORY", "TOOL", "APP", "SHORTCUT", "SETTING", "CONTACT",
                "EVENT", "REMINDER", "NOTE", "BOOKMARK", "NOTIF", "FILE", "WEB", "PERM"
        };
        private static final String[] SECTION_TITLES = {
                "快捷直达", "搜索历史", "即时工具", "应用", "应用快捷方式", "系统设置", "联系人",
                "日历", "提醒", "笔记", "书签", "通知历史", "文件", "网页搜索", "权限"
        };
        private static final int[] SECTION_COLLAPSED_LIMIT = {1, 5, 3, 8, 3, 3, 3, 4, 4, 4, 4, 4, 6, 2, 2};

        /** v7.28: 渲染「全局」/「文件」tab 检索结果，按类型分组并支持折叠/展开。 */
        private void renderGlobalResults(String q, int tab) {
            if (chatList == null || (tab != 1 && tab != 2)) return;
            if (q == null || q.trim().isEmpty()) {
                chatList.removeAllViews();
                lastResultRows.clear();
                lastGlobalQuery = "";
                suggestionsHeader = null;
                if (tab == 1) {
                    suggestionsHeader = buildSuggestionsHeader();
                    java.util.List<com.tk.quicksearch.QuickSearchBridge.Row> sug =
                            com.tk.quicksearch.QuickSearchBridge.querySuggestions(c, 12);
                    lastResultRows.addAll(sug);
                    if (!sug.isEmpty()) {
                        renderGroupedRows();
                        return;
                    }
                    if (suggestionsHeader != null) chatList.addView(suggestionsHeader);
                }
                TextView hint = label(c, tab == 1
                                ? "Quick Search 统一检索\n应用 · 快捷 · 设置 · 联系人 · 日历 · 提醒 · 笔记 · 书签 · 通知 · 工具 · 网页\n文件请切到「文件」标签"
                                : "Quick Search 文件检索\n输入文件名关键词，或 ext:pdf 按扩展名过滤",
                        13, C_SUB);
                hint.setGravity(Gravity.CENTER);
                hint.setPadding(dp(c, 12), dp(c, 36), dp(c, 12), dp(c, 36));
                chatList.addView(hint);
                return;
            }
            final String query = q.trim();
            lastGlobalQuery = query;
            suggestionsHeader = null;
            chatList.removeAllViews();
            TextView loading = label(c, "检索中…", 12, C_SUB);
            loading.setPadding(dp(c, 10), dp(c, 8), dp(c, 10), dp(c, 8));
            chatList.addView(loading);
            new Thread(() -> {
                final java.util.List<com.tk.quicksearch.QuickSearchBridge.Row> rows;
                try {
                    rows = tab == 2
                            ? com.tk.quicksearch.QuickSearchBridge.queryFiles(c, query, 40)
                            : com.tk.quicksearch.QuickSearchBridge.query(c, query, 24);
                } catch (Throwable t) {
                    uiPost(() -> {
                        if (activeTab != tab || !query.equals(lastGlobalQuery)) return;
                        chatList.removeAllViews();
                        chatList.addView(label(c, "检索失败：" + t.getMessage(), 12, C_SUB));
                    });
                    return;
                }
                uiPost(() -> {
                    if (activeTab != tab || !query.equals(lastGlobalQuery)) return;
                    lastResultRows.clear();
                    lastResultRows.addAll(rows);
                    lastResultTab = tab;
                    if (chatStatus != null) chatStatus.setText("●  Quick Search · " + rows.size() + " 条结果");
                    renderGroupedRows();
                });
            }, "qs-global-search").start();
        }

        /** v7.29: 按分区渲染，应用用 4 列图标网格，工具强调卡片，其余按类型图标列表。 */
        private android.graphics.drawable.GradientDrawable cardBg(int color, int radiusDp) {
            android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
            gd.setColor(color);
            gd.setCornerRadius(dp(c, radiusDp));
            return gd;
        }

        private static int sectionColor(String kind) {
            switch (kind) {
                case "TOP": return 0xFFE0A13A;
                case "TOOL": return 0xFF4BB58C;
                case "APP": return 0xFF5573E8;
                case "SHORTCUT": return 0xFF4FA3A5;
                case "SETTING": return 0xFF7C8BA1;
                case "CONTACT": return 0xFF9B7BD4;
                case "FILE": return 0xFFD08A4A;
                case "EVENT": return 0xFF4C9A76;
                case "REMINDER": return 0xFFD4735A;
                case "NOTE": return 0xFFC9935B;
                case "BOOKMARK": return 0xFFD49A3A;
                case "NOTIF": return 0xFF6E86C9;
                case "HISTORY": return 0xFF6E8FA8;
                case "PERM": return 0xFFC95858;
                default: return 0xFFB56A8C;
            }
        }

        private static String sectionGlyph(String kind, String title) {
            switch (kind) {
                case "TOP": return "达";
                case "TOOL": return "=";
                case "APP": return "应";
                case "SHORTCUT": return "捷";
                case "SETTING": return "设";
                case "CONTACT": return title == null || title.isEmpty() ? "人" : title.substring(0, 1);
                case "FILE": return "档";
                case "EVENT": return "历";
                case "REMINDER": return "醒";
                case "NOTE": return "记";
                case "BOOKMARK": return "藏";
                case "NOTIF": return "通";
                case "HISTORY": return "史";
                case "PERM": return "权";
                default: return "搜";
            }
        }

        private static String fileExtLabel(String name) {
            int dot = name == null ? -1 : name.lastIndexOf('.');
            if (dot < 0 || dot >= name.length() - 1) return "FILE";
            String e = name.substring(dot + 1).toUpperCase(java.util.Locale.ROOT);
            return e.length() > 4 ? e.substring(0, 4) : e;
        }

        private final java.util.Map<String, android.graphics.drawable.Drawable> appIconCache =
                new java.util.concurrent.ConcurrentHashMap<>();

        private android.graphics.drawable.Drawable appIcon(String pkg) {
            if (pkg == null || pkg.isEmpty()) return null;
            if (appIconCache.containsKey(pkg)) return appIconCache.get(pkg);
            try {
                android.graphics.drawable.Drawable d = c.getPackageManager().getApplicationIcon(pkg);
                appIconCache.put(pkg, d);
                return d;
            } catch (Throwable t) {
                appIconCache.put(pkg, null);
                return null;
            }
        }

        /** v7.29: 应用分区 4 列图标网格。 */
        private LinearLayout buildAppGrid(java.util.List<com.tk.quicksearch.QuickSearchBridge.Row> group, int limit) {
            LinearLayout grid = new LinearLayout(c);
            grid.setOrientation(LinearLayout.VERTICAL);
            int n = Math.min(limit, group.size());
            for (int i = 0; i < n; i += 4) {
                LinearLayout line = new LinearLayout(c);
                line.setOrientation(LinearLayout.HORIZONTAL);
                line.setGravity(Gravity.CENTER_VERTICAL);
                for (int j = i; j < Math.min(i + 4, n); j++) {
                    final com.tk.quicksearch.QuickSearchBridge.Row r = group.get(j);
                    LinearLayout cell = new LinearLayout(c);
                    cell.setOrientation(LinearLayout.VERTICAL);
                    cell.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.CENTER_VERTICAL);
                    cell.setPadding(dp(c, 3), dp(c, 6), dp(c, 3), dp(c, 5));
                    cell.setBackground(cardBg(C_CARD, 9));
                    // v7.32: 图标 36→26dp、cell 78→64dp；slot 显式 size×size 居中，
                    // 修复旧版 cell.addView(slot) 默认 MATCH_PARENT 宽度导致图标左对齐、与居中名字错位。
                    int size = dp(c, 26);
                    android.widget.FrameLayout slot = new android.widget.FrameLayout(c);
                    String pkg = r.getAction().startsWith("app:") ? r.getAction().substring(4) : "";
                    android.graphics.drawable.Drawable icon = appIcon(pkg);
                    if (icon != null) {
                        android.widget.ImageView iv = new android.widget.ImageView(c);
                        iv.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
                        iv.setImageDrawable(icon);
                        slot.addView(iv, new android.widget.FrameLayout.LayoutParams(size, size, Gravity.CENTER));
                    } else {
                        TextView ph = label(c, r.getTitle().isEmpty() ? "应" : r.getTitle().substring(0, 1),
                                12, C_TEXT);
                        ph.setGravity(Gravity.CENTER);
                        ph.setBackground(cardBg(sectionColor("APP"), 7));
                        slot.addView(ph, new android.widget.FrameLayout.LayoutParams(size, size, Gravity.CENTER));
                    }
                    LinearLayout.LayoutParams slotLp = new LinearLayout.LayoutParams(size, size);
                    slotLp.gravity = Gravity.CENTER_HORIZONTAL;
                    cell.addView(slot, slotLp);
                    TextView name = label(c, r.getTitle(), 11, C_TEXT);
                    name.setSingleLine(true);
                    name.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    name.setGravity(Gravity.CENTER);
                    name.setPadding(0, dp(c, 5), 0, 0);
                    cell.addView(name);
                    cell.setOnClickListener(v -> activateRow(r));
                    cell.setOnLongClickListener(v -> onRowLongClick(r));
                    line.addView(cell, new LinearLayout.LayoutParams(0, dp(c, 64), 1f));
                    if (j < Math.min(i + 4, n) - 1) {
                        line.addView(new View(c), new LinearLayout.LayoutParams(dp(c, 4), 1));
                    }
                }
                LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                glp.topMargin = dp(c, 3);
                grid.addView(line, glp);
            }
            return grid;
        }

        private void renderGroupedRows() {
            if (chatList == null) return;
            chatList.removeAllViews();
            if (suggestionsHeader != null) chatList.addView(suggestionsHeader);
            if (lastResultRows.isEmpty()) {
                TextView none = label(c, "无匹配结果", 13, C_SUB);
                none.setGravity(Gravity.CENTER);
                none.setPadding(dp(c, 12), dp(c, 36), dp(c, 12), dp(c, 36));
                chatList.addView(none);
                return;
            }
            for (int s = 0; s < SECTION_KINDS.length; s++) {
                final String kind = SECTION_KINDS[s];
                final java.util.List<com.tk.quicksearch.QuickSearchBridge.Row> group =
                        new java.util.ArrayList<>();
                for (com.tk.quicksearch.QuickSearchBridge.Row r : lastResultRows) {
                    if (kind.equals(r.getKind())) group.add(r);
                }
                if (group.isEmpty()) continue;
                final boolean collapsed = collapsedSections.contains(kind);
                final int limit = collapsed ? SECTION_COLLAPSED_LIMIT[s] : group.size();
                TextView header = label(c, (collapsed ? "▸  " : "▾  ")
                        + SECTION_TITLES[s] + " · " + group.size(), 11, C_TEXT);
                header.setPadding(dp(c, 8), dp(c, 7), dp(c, 8), dp(c, 5));
                header.setBackground(cardBg(C_CARD, 7));
                header.setOnClickListener(v -> {
                    if (collapsed) collapsedSections.remove(kind);
                    else collapsedSections.add(kind);
                    renderGroupedRows();
                });
                LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                hp.topMargin = dp(c, 6);
                chatList.addView(header, hp);
                if ("APP".equals(kind)) {
                    chatList.addView(buildAppGrid(group, limit));
                } else {
                    for (int i = 0; i < Math.min(limit, group.size()); i++) {
                        chatList.addView(buildGlobalRow(group.get(i)));
                    }
                }
                if (group.size() > limit) {
                    TextView more = label(c, "展开更多（还有 " + (group.size() - limit) + " 条） ▾", 11, C_SUB);
                    more.setPadding(dp(c, 12), dp(c, 5), dp(c, 10), dp(c, 5));
                    more.setOnClickListener(v -> {
                        collapsedSections.remove(kind);
                        renderGroupedRows();
                    });
                    chatList.addView(more);
                } else if (!collapsed && group.size() > SECTION_COLLAPSED_LIMIT[s]) {
                    TextView less = label(c, "收起 ▴", 11, C_SUB);
                    less.setPadding(dp(c, 12), dp(c, 5), dp(c, 10), dp(c, 5));
                    less.setOnClickListener(v -> {
                        collapsedSections.add(kind);
                        renderGroupedRows();
                    });
                    chatList.addView(less);
                }
            }
        }

        private View buildGlobalRow(com.tk.quicksearch.QuickSearchBridge.Row r) {
            final String kind = r.getKind();
            LinearLayout row = new LinearLayout(c);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(c, 8), dp(c, 8), dp(c, 10), dp(c, 8));
            row.setBackground(cardBg(C_CARD, 8));
            LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rp.topMargin = dp(c, 3);
            row.setLayoutParams(rp);

            int glyphSize = dp(c, 34);
            TextView glyph = label(c, "FILE".equals(kind)
                    ? fileExtLabel(r.getTitle()) : sectionGlyph(kind, r.getTitle()),
                    "FILE".equals(kind) ? 9 : 13, Color.WHITE);
            glyph.setGravity(Gravity.CENTER);
            glyph.setSingleLine(true);
            glyph.setEllipsize(android.text.TextUtils.TruncateAt.END);
            glyph.setBackground(cardBg(sectionColor(kind),
                    "CONTACT".equals(kind) ? 18 : 8));
            row.addView(glyph, new LinearLayout.LayoutParams(glyphSize, glyphSize));

            LinearLayout text = new LinearLayout(c);
            text.setOrientation(LinearLayout.VERTICAL);
            text.setPadding(dp(c, 10), 0, dp(c, 4), 0);
            boolean isTool = "TOOL".equals(kind);
            TextView title = label(c, r.getTitle(), isTool ? 15 : 13, C_TEXT);
            if (isTool) title.setTypeface(null, android.graphics.Typeface.BOLD);
            title.setSingleLine(true);
            title.setEllipsize(android.text.TextUtils.TruncateAt.END);
            text.addView(title);
            if (r.getSubtitle() != null && !r.getSubtitle().isEmpty()) {
                TextView sub = label(c, r.getSubtitle(), 10, C_SUB);
                sub.setSingleLine(true);
                sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
                text.addView(sub);
            }
            row.addView(text, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if (!isTool) {
                TextView arrow = label(c, "›", 16, C_SUB);
                arrow.setPadding(dp(c, 4), 0, 0, 0);
                row.addView(arrow);
            }
            row.setOnClickListener(v -> activateRow(r));
            row.setOnLongClickListener(v -> onRowLongClick(r));
            return row;
        }

        private void activateRow(com.tk.quicksearch.QuickSearchBridge.Row r) {
            String action = r.getAction();
            // v7.31: 历史查询词回填输入框并重新检索，不收浮层
            if (action.startsWith("history:")) {
                String h = action.substring(8);
                suppressShortcutRender = true;
                try { input.setText(h); input.setSelection(h.length()); }
                finally { suppressShortcutRender = false; }
                renderGlobalResults(h, activeTab);
                return;
            }
            // v7.32: 笔记结果点按打开编辑弹窗，不收浮层
            if (action.startsWith("note:")) {
                long id = 0L;
                try { id = Long.parseLong(action.substring(5)); } catch (Throwable ignored) {}
                showAddNoteDialog(id);
                return;
            }
            // v7.33: 提醒结果点按标记完成/恢复，纯本地不收浮层
            if (action.startsWith("reminder:") && !action.startsWith("reminder:add:")) {
                long id = 0L;
                try { id = Long.parseLong(action.substring(9)); } catch (Throwable ignored) {}
                if (id > 0 && com.tk.quicksearch.QuickSearchReminders.toggleDone(c, id)) {
                    renderGlobalResults(lastGlobalQuery, activeTab);
                    ru.queuejw.lumetro.utils.FloatToast.show(c, "已更新提醒状态", Toast.LENGTH_SHORT);
                }
                return;
            }
            // v7.28: 即时工具结果（计算/换算）点击直接复制，不收浮层
            if (action.startsWith("copy:")) {
                String val = action.substring(5);
                android.content.ClipboardManager cm = (android.content.ClipboardManager)
                        c.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("QuickSearch", val));
                ru.queuejw.lumetro.utils.FloatToast.show(c, "已复制：" + val, Toast.LENGTH_SHORT);
                return;
            }
            // v7.27: 跳转外部应用/设置/网页前先收起 AI 浮层（2038），
            // 否则新开的界面会被常驻浮层盖住；与快捷键点击行为一致。
            try { WebConsoleActivity.collapseFloat(); } catch (Throwable ignored) {}
            boolean ok = com.tk.quicksearch.QuickSearchBridge.execute(c, action);
            // v7.37: HISTORY 行执行成功不记打开，但也绝不能落进 else 误弹「无法打开」
            if (!ok) {
                String err = com.tk.quicksearch.QuickSearchBridge.getLastError();
                ru.queuejw.lumetro.utils.FloatToast.show(c,
                        "无法打开：" + r.getTitle()
                                + (err == null || err.isEmpty() ? "" : "（" + err + "）"),
                        Toast.LENGTH_SHORT);
            } else if (!"HISTORY".equals(r.getKind())) {
                com.tk.quicksearch.QuickSearchHistory.recordOpened(
                        c, r.getTitle(), r.getSubtitle(), action, r.getKind());
            }
        }

        /** v7.33: 动态长按菜单——联系人多动作、提醒/通知管理、触发词绑定。 */
        private boolean onRowLongClick(final com.tk.quicksearch.QuickSearchBridge.Row r) {
            final String kind = r.getKind();
            final String action = r.getAction();
            final ArrayList<String> items = new ArrayList<>();
            final ArrayList<Runnable> handlers = new ArrayList<>();
            final Runnable copyTitle = () -> copyText(r.getTitle(), "已复制标题");
            final Runnable copyAction = () -> copyText(action, "已复制动作/路径");

            if ("CONTACT".equals(kind) && action.startsWith("contact:tel:")) {
                final String num = action.substring("contact:tel:".length());
                items.add("拨号");
                handlers.add(() -> { try { WebConsoleActivity.collapseFloat(); } catch (Throwable ignored) {} com.tk.quicksearch.QuickSearchBridge.execute(c, action); });
                items.add("发短信");
                handlers.add(() -> {
                    try { WebConsoleActivity.collapseFloat(); } catch (Throwable ignored) {}
                    android.content.Intent sms = new android.content.Intent(
                            android.content.Intent.ACTION_SENDTO, android.net.Uri.parse("smsto:" + num));
                    sms.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    try { c.startActivity(sms); }
                    catch (Throwable t) { ru.queuejw.lumetro.utils.FloatToast.show(c, "无法打开短信", Toast.LENGTH_SHORT); }
                });
                items.add("复制号码");
                handlers.add(() -> copyText(num, "已复制号码"));
                items.add("复制姓名");
                handlers.add(copyTitle);
                // v7.33: 上游 WhatsApp / Telegram / Signal / Google Meet 联系人动作
                for (final kotlin.Pair<String, String> ca : com.tk.quicksearch.QuickSearchSources.contactActions(c, num)) {
                    items.add(ca.getFirst());
                    handlers.add(() -> {
                        try { WebConsoleActivity.collapseFloat(); } catch (Throwable ignored) {}
                        boolean ok = com.tk.quicksearch.QuickSearchBridge.execute(c, ca.getSecond());
                        if (!ok) ru.queuejw.lumetro.utils.FloatToast.show(c,
                                "无法打开：" + com.tk.quicksearch.QuickSearchBridge.getLastError(), Toast.LENGTH_SHORT);
                    });
                }
            } else if ("HISTORY".equals(kind) && action.startsWith("history:")) {
                final String q = action.substring(8);
                items.add("重新检索");
                handlers.add(() -> activateRow(r));
                items.add("删除记录");
                handlers.add(() -> {
                    com.tk.quicksearch.QuickSearchHistory.deleteQuery(c, q);
                    renderGlobalResults(lastGlobalQuery, activeTab);
                    ru.queuejw.lumetro.utils.FloatToast.show(c, "已删除历史", Toast.LENGTH_SHORT);
                });
                items.add("复制关键词");
                handlers.add(() -> copyText(q, "已复制"));
            } else if ("HISTORY".equals(kind)) {
                items.add("重新打开");
                handlers.add(() -> activateRow(r));
                items.add("删除记录");
                handlers.add(() -> {
                    com.tk.quicksearch.QuickSearchHistory.deleteOpened(c, action);
                    renderGlobalResults(lastGlobalQuery, activeTab);
                    ru.queuejw.lumetro.utils.FloatToast.show(c, "已删除记录", Toast.LENGTH_SHORT);
                });
                items.add("复制标题");
                handlers.add(copyTitle);
            } else if ("BOOKMARK".equals(kind)) {
                final String url = action.startsWith("bookmark:") ? action.substring(9) : action;
                items.add("打开书签");
                handlers.add(() -> activateRow(r));
                items.add("删除书签");
                handlers.add(() -> {
                    long bid = com.tk.quicksearch.QuickSearchBookmarks.findIdByUrl(c, url);
                    if (bid > 0) com.tk.quicksearch.QuickSearchBookmarks.remove(c, bid);
                    renderGlobalResults(lastGlobalQuery, activeTab);
                    ru.queuejw.lumetro.utils.FloatToast.show(c, "已删除书签", Toast.LENGTH_SHORT);
                });
                items.add("复制网址");
                handlers.add(() -> copyText(url, "已复制"));
                items.add("设置触发词");
                handlers.add(() -> showTriggerDialog(action, r.getTitle()));
            } else if ("NOTE".equals(kind) && action.startsWith("note:")) {
                final long nid = parseLongOrZero(action.substring(5));
                items.add("编辑笔记");
                handlers.add(() -> showAddNoteDialog(nid));
                items.add("删除笔记");
                handlers.add(() -> {
                    com.tk.quicksearch.QuickSearchNotes.remove(c, nid);
                    renderGlobalResults(lastGlobalQuery, activeTab);
                    ru.queuejw.lumetro.utils.FloatToast.show(c, "已删除笔记", Toast.LENGTH_SHORT);
                });
                items.add("复制正文");
                handlers.add(() -> {
                    com.tk.quicksearch.QuickSearchNotes.Note n = com.tk.quicksearch.QuickSearchNotes.get(c, nid);
                    copyText(n == null ? r.getTitle() : n.getContent(), "已复制");
                });
                items.add("设置触发词");
                handlers.add(() -> showTriggerDialog(action, r.getTitle()));
            } else if ("REMINDER".equals(kind) && action.startsWith("reminder:")) {
                final long rid = parseLongOrZero(action.substring(9));
                items.add("标记完成/恢复");
                handlers.add(() -> { activateRow(r); });
                items.add("删除提醒");
                handlers.add(() -> {
                    com.tk.quicksearch.QuickSearchReminders.remove(c, rid);
                    renderGlobalResults(lastGlobalQuery, activeTab);
                    ru.queuejw.lumetro.utils.FloatToast.show(c, "已删除提醒", Toast.LENGTH_SHORT);
                });
                items.add("复制标题");
                handlers.add(copyTitle);
                items.add("设置触发词");
                handlers.add(() -> showTriggerDialog(action, r.getTitle()));
            } else if ("NOTIF".equals(kind) && action.startsWith("notif:")) {
                items.add("打开来源应用");
                handlers.add(() -> activateRow(r));
                items.add("清空通知历史");
                handlers.add(() -> {
                    com.tk.quicksearch.QuickSearchNotificationHistory.clearAll(c);
                    renderGlobalResults(lastGlobalQuery, activeTab);
                    ru.queuejw.lumetro.utils.FloatToast.show(c, "已清空通知历史", Toast.LENGTH_SHORT);
                });
                items.add("复制通知正文");
                handlers.add(() -> copyText(r.getSubtitle(), "已复制"));
            } else if ("FILE".equals(kind) && action.startsWith("file:")) {
                final String uri = action.substring(5);
                items.add("打开文件");
                handlers.add(() -> activateRow(r));
                items.add("在其他应用中打开");
                handlers.add(() -> {
                    try { WebConsoleActivity.collapseFloat(); } catch (Throwable ignored) {}
                    boolean ok = com.tk.quicksearch.QuickSearchBridge.execute(c, "filechooser:" + uri);
                    if (!ok) ru.queuejw.lumetro.utils.FloatToast.show(c,
                            "无法打开：" + com.tk.quicksearch.QuickSearchBridge.getLastError(), Toast.LENGTH_SHORT);
                });
                items.add("复制文件名");
                handlers.add(copyTitle);
                items.add("复制路径/URI");
                handlers.add(() -> copyText(uri, "已复制路径"));
                items.add("设置触发词");
                handlers.add(() -> showTriggerDialog(action, r.getTitle()));
            } else {
                items.add("复制标题");
                handlers.add(copyTitle);
                items.add("复制动作/路径");
                handlers.add(copyAction);
                if (!"TOP".equals(kind) && !action.startsWith("copy:") && !action.startsWith("perm:")) {
                    items.add("设置触发词");
                    handlers.add(() -> showTriggerDialog(action, r.getTitle()));
                }
            }
            showMenuDialog(new android.app.AlertDialog.Builder(c)
                    .setTitle(r.getTitle())
                    .setItems(items.toArray(new String[0]), (d, which) -> {
                        if (which >= 0 && which < handlers.size()) handlers.get(which).run();
                    }));
            return true;
        }

        private long parseLongOrZero(String s) {
            try { return Long.parseLong(s); } catch (Throwable t) { return 0L; }
        }

        private void copyText(String val, String toast) {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    c.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("QuickSearch", val == null ? "" : val));
            ru.queuejw.lumetro.utils.FloatToast.show(c, toast, Toast.LENGTH_SHORT);
        }

        /** v7.33: 为任意结果绑定触发词（逗号分隔，输入即置顶可达）。 */
        private void showTriggerDialog(final String action, final String title) {
            final EditText input = dialogField("触发词，逗号分隔，如：wx,微信", 13, 1, 1, 0, null);
            styledFormDialog("设置触发词", title + " · 输入触发词后置顶「快捷直达」",
                    input, "保存", () -> {
                        com.tk.quicksearch.QuickSearchCustomization.setTrigger(
                                c, action, title, input.getText().toString());
                        ru.queuejw.lumetro.utils.FloatToast.show(c, "已保存触发词", Toast.LENGTH_SHORT);
                    }, "取消", null, null);
        }

        /** v7.31: 空输入建议区顶部工具条：书签管理、历史清空、日历授权提示。 */
        private View buildSuggestionsHeader() {
            LinearLayout wrap = new LinearLayout(c);
            wrap.setOrientation(LinearLayout.VERTICAL);
            LinearLayout bar = new LinearLayout(c);
            bar.setOrientation(LinearLayout.VERTICAL); // v7.37: 两行必须纵向排列，HORIZONTAL 会把第二行挤出容器
            bar.setGravity(Gravity.CENTER_HORIZONTAL);
            bar.setPadding(dp(c, 8), dp(c, 5), dp(c, 8), dp(c, 5));
            bar.setBackground(cardBg(C_CARD, 8));
            LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            bp.topMargin = dp(c, 4);
            wrap.addView(bar, bp);
            // v7.33: 扩展为两行 8 项，新增提醒 / 别名触发器 / 通知授权
            String[][] actionRows = {
                    {"＋书签", "＋笔记", "＋提醒", "导入HTML"},
                    {"导出HTML", "清空历史", "别名/触发", "清通知史"}
            };
            for (int row = 0; row < actionRows.length; row++) {
                LinearLayout line = new LinearLayout(c);
                line.setOrientation(LinearLayout.HORIZONTAL);
                line.setGravity(Gravity.CENTER_VERTICAL);
                for (int col = 0; col < actionRows[row].length; col++) {
                    final int idx = row * 4 + col;
                    TextView btn = label(c, actionRows[row][col], 10, idx <= 2 ? C_TEXT : C_SUB);
                    btn.setGravity(Gravity.CENTER);
                    btn.setSingleLine(true);
                    btn.setIncludeFontPadding(false); // v7.34: 去掉全角「＋」与「HTML」混排的额外行高
                    btn.setPadding(dp(c, 2), 0, dp(c, 2), 0);
                    btn.setOnClickListener(v -> {
                        if (idx == 0) showAddBookmarkDialog();
                        else if (idx == 1) showAddNoteDialog(-1L);
                        else if (idx == 2) showAddReminderDialog();
                        else if (idx == 3) showImportBookmarksDialog();
                        else if (idx == 4) {
                            String html = com.tk.quicksearch.QuickSearchBookmarks.exportHtml(c);
                            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                                    c.getSystemService(Context.CLIPBOARD_SERVICE);
                            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("QuickSearchBookmarks", html));
                            ru.queuejw.lumetro.utils.FloatToast.show(c, "已复制书签 HTML", Toast.LENGTH_SHORT);
                        } else if (idx == 5) {
                            com.tk.quicksearch.QuickSearchHistory.clearAll(c);
                            renderGlobalResults("", activeTab);
                            ru.queuejw.lumetro.utils.FloatToast.show(c, "已清空搜索历史", Toast.LENGTH_SHORT);
                        } else if (idx == 6) showCustomizationDialog();
                        else {
                            com.tk.quicksearch.QuickSearchBridge.execute(c, "notifclear");
                            renderGlobalResults("", activeTab);
                            ru.queuejw.lumetro.utils.FloatToast.show(c, "已清空通知历史", Toast.LENGTH_SHORT);
                        }
                    });
                    line.addView(btn, new LinearLayout.LayoutParams(0,
                            dp(c, 26), 1f));
                }
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 26));
                if (row > 0) lp.topMargin = dp(c, 2);
                bar.addView(line, lp);
            }
            if (!com.tk.quicksearch.QuickSearchCalendar.hasPermission(c)) {
                TextView perm = label(c, "日历权限未开启 · 点此前往授权", 11, C_SUB);
                perm.setPadding(dp(c, 10), dp(c, 7), dp(c, 10), dp(c, 5));
                perm.setBackground(cardBg(C_CARD, 8));
                LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                pp.topMargin = dp(c, 4);
                perm.setOnClickListener(v -> {
                    try { WebConsoleActivity.collapseFloat(); } catch (Throwable ignored) {}
                    android.content.Intent it = new android.content.Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                    it.setData(android.net.Uri.parse("package:" + c.getPackageName()));
                    it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    try { c.startActivity(it); }
                    catch (Throwable t) { ru.queuejw.lumetro.utils.FloatToast.show(c, "无法打开权限设置", Toast.LENGTH_SHORT); }
                });
                wrap.addView(perm, pp);
            }
            return wrap;
        }

        /** v7.38: 自然语言新增提醒（支持中文数字与「提醒我」口语）。 */
        private void showAddReminderDialog() {
            final EditText input = dialogField("如：十分钟后提醒我 / 明天下午三点 开会", 13, 1, 1, 0, null);
            styledFormDialog("新增本地提醒", "到点后由系统时钟发本地通知，零模型请求",
                    input, "保存", () -> {
                        com.tk.quicksearch.QuickSearchReminders.Reminder r =
                                com.tk.quicksearch.QuickSearchReminders.add(c, input.getText().toString());
                        renderGlobalResults("", activeTab);
                        ru.queuejw.lumetro.utils.FloatToast.show(c,
                                r == null ? "未识别时间，请试试「十分钟后提醒我」"
                                        : "已设提醒：" + r.getTitle() + " · " + com.tk.quicksearch.QuickSearchReminders.formatSubtitle(r),
                                Toast.LENGTH_SHORT);
                    }, "取消", null, null);
        }

        /** v7.33: 自定义别名（前缀/后缀）与触发词管理。 */
        private void showCustomizationDialog() {
            showMenuDialog(new android.app.AlertDialog.Builder(c)
                    .setTitle("自定义别名 / 触发词")
                    .setItems(new String[]{"＋前缀别名（如 ggl → ENGINE:Google）",
                            "＋后缀别名（如 app → SECTION:APP）", "查看 / 删除已配置项"},
                            (dlg, which) -> {
                                if (which == 0) promptAlias(false);
                                else if (which == 1) promptAlias(true);
                                else showCustomizationList();
                            }));
        }

        private void promptAlias(final boolean suffix) {
            final EditText input = dialogField("代码|目标，如 " + (suffix ? "app|SECTION:APP" : "ggl|ENGINE:Google"),
                    13, 1, 1, 0, null);
            styledFormDialog(suffix ? "新增后缀别名" : "新增前缀别名",
                    "目标可填 SECTION:APP/NOTE/REMINDER 等，或 ENGINE:引擎名",
                    input, "保存", () -> {
                        String[] parts = input.getText().toString().split("\\|", 2);
                        boolean ok = parts.length == 2 && com.tk.quicksearch.QuickSearchCustomization
                                .addAlias(c, parts[0], parts[1], suffix);
                        ru.queuejw.lumetro.utils.FloatToast.show(c, ok ? "已保存别名" : "格式应为：代码|目标", Toast.LENGTH_SHORT);
                    }, "取消", null, null);
        }

        private void showCustomizationList() {
            final ArrayList<String> labels = new ArrayList<>();
            final ArrayList<Runnable> removes = new ArrayList<>();
            for (final com.tk.quicksearch.QuickSearchCustomization.Alias a :
                    com.tk.quicksearch.QuickSearchCustomization.listAliases(c)) {
                labels.add("别名 " + (a.getSuffix() ? "[后缀] " : "[前缀] ") + a.getCode() + " → " + a.getTarget());
                removes.add(() -> com.tk.quicksearch.QuickSearchCustomization.removeAlias(c, a.getCode(), a.getSuffix()));
            }
            for (final com.tk.quicksearch.QuickSearchCustomization.Trigger t :
                    com.tk.quicksearch.QuickSearchCustomization.listTriggers(c)) {
                labels.add("触发词 " + t.getTitle() + " · " + t.getWords());
                removes.add(() -> com.tk.quicksearch.QuickSearchCustomization.setTrigger(c, t.getAction(), t.getTitle(), ""));
            }
            if (labels.isEmpty()) {
                ru.queuejw.lumetro.utils.FloatToast.show(c, "暂无自定义别名或触发词", Toast.LENGTH_SHORT);
                return;
            }
            showMenuDialog(new android.app.AlertDialog.Builder(c)
                    .setTitle("点按删除配置项")
                    .setItems(labels.toArray(new String[0]), (dlg, which) -> {
                        if (which >= 0 && which < removes.size()) {
                            removes.get(which).run();
                            ru.queuejw.lumetro.utils.FloatToast.show(c, "已删除", Toast.LENGTH_SHORT);
                        }
                    }));
        }

        /** v7.38: 新建（noteId<0）或编辑（noteId>=0）本地笔记，统一深色卡片样式。 */
        private void showAddNoteDialog(final long noteId) {
            final com.tk.quicksearch.QuickSearchNotes.Note existing =
                    noteId >= 0 ? com.tk.quicksearch.QuickSearchNotes.get(c, noteId) : null;
            if (noteId >= 0 && existing == null) return;
            LinearLayout form = new LinearLayout(c);
            form.setOrientation(LinearLayout.VERTICAL);
            final EditText titleInput = dialogField("标题", 14, 1, 1, 0,
                    existing == null ? null : existing.getTitle());
            final EditText bodyInput = dialogField("笔记内容…", 13, 5, 10, 0,
                    existing == null ? null : existing.getContent());
            LinearLayout.LayoutParams fp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            fp.topMargin = dp(c, 8);
            form.addView(titleInput);
            form.addView(bodyInput, fp);
            styledFormDialog(existing == null ? "新增笔记" : "编辑笔记",
                    "保存在本机，搜标题或正文即可找到",
                    form, "保存", () -> {
                        String t = titleInput.getText().toString();
                        String body = bodyInput.getText().toString();
                        if (existing == null) com.tk.quicksearch.QuickSearchNotes.add(c, t, body);
                        else com.tk.quicksearch.QuickSearchNotes.update(c, noteId, t, body);
                        renderGlobalResults(lastGlobalQuery, activeTab);
                        ru.queuejw.lumetro.utils.FloatToast.show(c, "已保存笔记", Toast.LENGTH_SHORT);
                    }, "取消",
                    existing == null ? null : "删除", existing == null ? null : () -> {
                        com.tk.quicksearch.QuickSearchNotes.remove(c, noteId);
                        renderGlobalResults(lastGlobalQuery, activeTab);
                        ru.queuejw.lumetro.utils.FloatToast.show(c, "已删除笔记", Toast.LENGTH_SHORT);
                    });
        }

        private void showAddBookmarkDialog() {
            LinearLayout form = new LinearLayout(c);
            form.setOrientation(LinearLayout.VERTICAL);
            final EditText nameInput = dialogField("名称（留空取域名）", 13, 1, 1, 0, null);
            final EditText urlInput = dialogField("网址，如 https://example.com", 13, 1, 1,
                    android.text.InputType.TYPE_TEXT_VARIATION_URI, null);
            LinearLayout.LayoutParams fp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            fp.topMargin = dp(c, 8);
            form.addView(nameInput);
            form.addView(urlInput, fp);
            styledFormDialog("新增书签", "收藏常用网页，全局检索直达",
                    form, "保存", () -> {
                        if (com.tk.quicksearch.QuickSearchBookmarks.add(c,
                                nameInput.getText().toString(), urlInput.getText().toString())) {
                            renderGlobalResults("", activeTab);
                            ru.queuejw.lumetro.utils.FloatToast.show(c, "已保存书签", Toast.LENGTH_SHORT);
                        } else {
                            ru.queuejw.lumetro.utils.FloatToast.show(c, "网址无效", Toast.LENGTH_SHORT);
                        }
                    }, "取消", null, null);
        }

        private void showImportBookmarksDialog() {
            LinearLayout form = new LinearLayout(c);
            form.setOrientation(LinearLayout.VERTICAL);
            TextView tip = label(c, "粘贴浏览器导出的书签 HTML（Netscape 格式），自动去重", 11, C_SUB);
            form.addView(tip);
            final EditText htmlInput = dialogField("<DT><A HREF=\"https://...\">标题</A>", 12, 4, 8, 0, null);
            LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hp.topMargin = dp(c, 8);
            form.addView(htmlInput, hp);
            styledFormDialog("导入书签 HTML", "支持 Chrome / Edge / Firefox 导出的书签文件",
                    form, "导入", () -> {
                        int n = com.tk.quicksearch.QuickSearchBookmarks.importHtml(c,
                                htmlInput.getText().toString());
                        renderGlobalResults("", activeTab);
                        ru.queuejw.lumetro.utils.FloatToast.show(c, n > 0 ? "已解析 " + n + " 条书签" : "未解析到有效书签",
                                Toast.LENGTH_SHORT);
                    }, "取消", null, null);
        }

        private void showGlobalSyntaxDialog() {
            showMenuDialog(new android.app.AlertDialog.Builder(c)
                    .setTitle(activeTab == 2 ? "文件检索语法" : "Quick Search 语法")
                    .setMessage(activeTab == 2
                            ? "文件单独在「文件」标签检索：\n"
                            + "文件名关键词：合同 / IMG_2026 / 1（单字符可用）\n"
                            + "扩展名过滤：ext:pdf / ext:jpg 合同\n"
                            + "点结果打开文件，长按复制路径；点分类标题可折叠/展开"
                            : "全局检索：应用/快捷/设置/联系人/日历/提醒/笔记/书签/通知/工具/网页\n"
                            + "应用以 4 列图标网格展示；缩写：yt → YouTube\n"
                            + "31 引擎别名：g/ggl 谷歌 · yt/ytb · b/bng 必应 · ddg · bd 百度 · cgpt · gmi · ppx · gpl · mps · wki 维基 · tr 翻译 等\n"
                            + "中文计算：100乘25加30 / 80的20% / 80打8折\n"
                            + "中文换算：10公里换算英里 / 100摄氏度转华氏度 / 100美元兑人民币\n"
                            + "日期时间：3天前 / 2025年3月2日到2026年1月1日 / 9点到17点30\n"
                            + "闹钟计时：7:30 / 25分钟（点按打开系统时钟）\n"
                            + "天气/世界时钟/颜色：北京天气 / 东京时间 / #4BB58C\n"
                            + "自然语言提醒：十分钟后提醒我 / 明天下午三点 开会 / 洗衣 两小时后\n"
                            + "通知历史：授权后搜已收通知正文，空输入可见最近通知；长按联系人可用通讯应用\n"
                            + "别名与触发词：前缀 app/note/remind；长按结果设触发词，输入即「快捷直达」\n"
                            + "空输入工具条：＋书签 / ＋笔记 / ＋提醒 / 导入导出HTML / 清空历史 / 别名触发 / 清通知史\n"
                            + "文件请切到「文件」标签；点分类标题可折叠/展开")
                    .setPositiveButton("知道了", null));
        }

        /** v5.1: 快捷界面——收藏任务与普通快捷合并成单一列表，从输入框往上按名称排列；
         *  输入字母时用「完全命中/首字母/T9 + 积分」实时把高匹配项挪到起点（列表顶部）。
         *  快捷支持无限新增（自由快捷），不占数字键。 */
        public void renderShortcuts() { renderShortcuts(""); }

        public void renderShortcuts(String filter) {
            shortcutGrid.removeAllViews();

            // v7.16: 快捷栏由列表改为「之前的九键」键帽网格——不再具备搜索/筛选能力，
            // 仅放置快捷键；键帽皮肤、底板、键间距、键盘高度、键位尺寸全部复用
            // 启动器设置里的九键面板 UI 设置（WorkbenchStyle / StyleImageStore）。
            final ru.queuejw.lumetro.components.freeform.WorkbenchStyle style =
                    new ru.queuejw.lumetro.components.freeform.WorkbenchStyle(c);
            final int keyWidthPx = dp(c, style.getShortcutKeyWidthDp());
            final int keyHeightPx = dp(c, style.getShortcutKeyHeightDp());
            final int gapPx = dp(c, style.getKeyGapDp());

            // 快捷区高度跟随「快捷栏高度」，最小 40dp；内部网格超出可纵向滚动，键位数不限。
            if (shortcutScroll != null) {
                shortcutScroll.setMinimumHeight(dp(c, 40));
                LinearLayout.LayoutParams slp = (LinearLayout.LayoutParams) shortcutScroll.getLayoutParams();
                if (slp != null) {
                    slp.height = dp(c, Math.max(40, style.getKeyboardHeightDp()));
                    slp.weight = 0f;
                    shortcutScroll.setLayoutParams(slp);
                }
                int kbA = style.getKeyboardPanelAlpha();
                int kbRgb = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                        .colorOf(style.getKeyboardPanelColor()) & 0x00FFFFFF;
                android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
                gd.setColor((Math.round(kbA * 2.55f) << 24) | kbRgb);
                android.graphics.drawable.Drawable bgImg = ru.queuejw.lumetro.components.freeform.StyleImageStore.INSTANCE
                        .background(c, ru.queuejw.lumetro.components.freeform.StyleImageStore.KEYBOARD_PANEL, kbA);
                shortcutScroll.setBackgroundDrawable(bgImg == null ? gd
                        : new android.graphics.drawable.LayerDrawable(
                                new android.graphics.drawable.Drawable[]{gd, bgImg}));
            }

            // 顶部标题 + 「新增」入口（快捷键增删编辑统一在新增页面进行）
            LinearLayout headRow = new LinearLayout(c);
            headRow.setOrientation(LinearLayout.HORIZONTAL);
            headRow.setGravity(Gravity.CENTER_VERTICAL);
            headRow.setPadding(dp(c, 10), dp(c, 4), dp(c, 10), dp(c, 2));
            TextView head = label(c, "快捷键 · 点按 / 长按双快捷", style.getSubTextSizeSp(),
                    ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                            .colorOf(style.getSubTextColor()));
            head.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            headRow.addView(head);
            TextView setup = label(c, "＋新增", style.getFunctionTextSizeSp(),
                    ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                            .colorOf(style.getPrimaryTextColor()));
            setup.setPadding(dp(c, 10), dp(c, 4), dp(c, 4), dp(c, 4));
            setup.setOnClickListener(v -> host.openShortcutEditor());
            headRow.addView(setup);
            shortcutGrid.addView(headRow);

            final KeycapGridLayout keyGrid = new KeycapGridLayout(c, keyWidthPx, keyHeightPx, gapPx);

            // ---- 构建统一条目：数字快捷 + 自由快捷 ----
            // v5.3: 归档任务已从快捷栏移除，改由手机控制槽「历史记录」面板管理。
            // 每个快捷条目携带长按菜单（重命名/编辑/删除），原右侧 × 按钮隐藏。
            // v7.18: 老版九键「点击 / 长按」双快捷——每个键帽两套独立绑定；
            // 原长按编辑菜单（重命名/编辑/删除）全部迁至「新增」页面的次级列表。
            final class Item {
                String name;
                String longLabel;
                String key;
                TextView view;
                Runnable click;
                Runnable longClick;
                Item(String n, String lng, String key) { name = n; longLabel = lng; this.key = key; }
            }
            final java.util.List<Item> items = new java.util.ArrayList<>();
            final android.content.SharedPreferences sp =
                    c.getSharedPreferences("quick_click_history", android.content.Context.MODE_PRIVATE);
            final ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings kb =
                    ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Companion.getInstance(c);

            // 数字键快捷（固定 0→9 顺序，保证九键网格位置稳定）
            for (int d = 0; d <= 9; d++) {
                final String digit = String.valueOf(d);
                final ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding b =
                        kb.getBinding(digit, false);
                final ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding lb =
                        kb.getBinding(digit, true);
                if (b.getType() == ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.NONE
                        && lb.getType() == ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.NONE)
                    continue;
                String nm = b.getType() == ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.NONE
                        ? ("长按:" + labelOf(lb)) : labelOf(b);
                String lng = lb.getType() == ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.NONE
                        ? "" : labelOf(lb);
                Item it = new Item(nm, lng, "sc:key_" + digit);
                it.click = () -> {
                    if (b.getType() == ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.NONE) return;
                    bumpClick(sp, it.key);
                    runShortcutBinding(b);
                };
                it.longClick = () -> {
                    if (lb.getType() == ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.NONE) {
                        ru.queuejw.lumetro.utils.FloatToast.show(c, digit + " 键未设置长按快捷，可在「新增」中配置", Toast.LENGTH_SHORT);
                        return;
                    }
                    bumpClick(sp, it.key);
                    runShortcutBinding(lb);
                };
                items.add(it);
            }
            // v8.87: 「驾驶模式」开关固定在「快捷」tab 快捷键首位，点按即切，不收起 AI 悬浮窗
            final Item[] driveItem = new Item[1];
            final String driveLabelOn = "🚗 驾驶模式：开";
            final String driveLabelOff = "🚗 驾驶模式";
            driveItem[0] = new Item(
                    ru.queuejw.lumetro.components.core.ai.DriveModeController.isDriveMode()
                            ? driveLabelOn : driveLabelOff,
                    "", "sc:builtin_drive_mode");
            driveItem[0].click = () -> {
                bumpClick(sp, "sc:builtin_drive_mode");
                ru.queuejw.lumetro.components.core.sidebar.AppListPanel.executeBuiltin(c,
                        ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BuiltinAction.DRIVE_MODE);
                boolean now = ru.queuejw.lumetro.components.core.ai.DriveModeController.isDriveMode();
                if (driveItem[0].view != null) driveItem[0].view.setText(now ? driveLabelOn : driveLabelOff);
            };
            driveItem[0].longClick = driveItem[0].click;
            items.add(driveItem[0]);

            // 自由快捷（无限）
            for (final ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding b : kb.listFree()) {
                final ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding lb = b.getLongBinding();
                final String fid = b.getId();
                Item it = new Item(labelOf(b), lb == null ? "" : labelOf(lb), "sc:" + fid);
                it.click = () -> {
                    bumpClick(sp, it.key);
                    runShortcutBinding(b);
                };
                it.longClick = () -> {
                    if (lb == null) {
                        ru.queuejw.lumetro.utils.FloatToast.show(c, "未设置长按快捷，可在「新增」中配置", Toast.LENGTH_SHORT);
                        return;
                    }
                    bumpClick(sp, it.key);
                    runShortcutBinding(lb);
                };
                items.add(it);
            }

            // v7.18: 快捷栏不搜索、不排序、不按输入过滤——数字键 0-9 在前，自由快捷按添加顺序排列。

            // 键帽背景完全复用九键面板外观设置（风格/圆角/厚度/配色/边框/贴图）
            final android.graphics.drawable.Drawable keycapBg =
                    ru.queuejw.lumetro.components.ui.keycap.KeycapHelper.INSTANCE.create(
                            c,
                            style.getKeycapCornerDp(),
                            style.getKeycapDepthDp(),
                            null,
                            ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                                    .colorOf(style.getKeyPressedTopColor()),
                            ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                                    .colorOf(style.getKeyTopColor()),
                            ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                                    .colorOf(style.getKeyBottomColor()),
                            ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                                    .colorOf(style.getKeyPressedTopColor()),
                            ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                                    .colorOf(style.getKeyPressedBottomColor()),
                            0x18FFFFFF,
                            true,
                            style.getKeycapFrameEnabled(),
                            ru.queuejw.lumetro.components.freeform.StyleImageStore.INSTANCE
                                    .load(c, ru.queuejw.lumetro.components.freeform.StyleImageStore.KEYCAP),
                            ru.queuejw.lumetro.components.freeform.StyleImageStore.INSTANCE
                                    .load(c, ru.queuejw.lumetro.components.freeform.StyleImageStore.KEYCAP_FRAME),
                            style.getKeycapFrameAlpha() * 255 / 100,
                            style.getKeycapStyle()
                    );
            final int textColor = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                    .colorOf(style.getPrimaryTextColor());

            final int longColor = ru.queuejw.lumetro.components.freeform.WorkbenchStyle.Companion
                    .colorOf(style.getSubTextColor());
            for (final Item it : items) {
                LinearLayout key = new LinearLayout(c);
                key.setOrientation(LinearLayout.VERTICAL);
                key.setGravity(Gravity.CENTER);
                key.setPadding(dp(c, 2), dp(c, 2), dp(c, 2), dp(c, 2));
                key.setBackground(keycapBg.getConstantState() != null
                        ? keycapBg.getConstantState().newDrawable().mutate() : keycapBg);
                TextView main = label(c, it.name, style.getFunctionTextSizeSp(), textColor);
                it.view = main;
                main.setGravity(Gravity.CENTER);
                main.setMaxLines(2);
                main.setEllipsize(android.text.TextUtils.TruncateAt.END);
                key.addView(main, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                if (!it.longLabel.isEmpty()) {
                    TextView sub = label(c, "长按:" + it.longLabel, style.getSubTextSizeSp(), longColor);
                    sub.setGravity(Gravity.CENTER);
                    sub.setSingleLine(true);
                    sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    key.addView(sub, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                }
                key.setOnClickListener(v -> it.click.run());
                key.setOnLongClickListener(v -> { it.longClick.run(); return true; });
                keyGrid.addView(key);
            }
            shortcutGrid.addView(keyGrid, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        /** v7.18: 绑定显示名——AI_TASK 用 ★ 标记，其它用绑定标签/类型名。 */
        private static String labelOf(ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding b) {
            if (b == null || b.getType() == ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.NONE)
                return "";
            String nm = b.getLabel().isEmpty() ? b.getType().name() : b.getLabel();
            return b.getType() == ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.AI_TASK
                    ? "★ " + nm : nm;
        }

        /** v7.18: 执行一个点按或长按绑定（AI_TASK 直接跑烘焙流程）。 */
        private void runShortcutBinding(ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding b) {
            // v7.39: 「已冻结 / 未冻结 / 全部列表」是悬浮窗内动作，保持 AI 悬浮窗常驻；
            // v7.21: 其余快捷键先同步收起 AI 悬浮窗，再执行绑定动作。
            final boolean keepFloat = b.getType()
                    == ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.BUILTIN
                    && ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BuiltinAction
                            .isKeepFloatAction(b.getValue());
            if (!keepFloat) {
                try { WebConsoleActivity.collapseFloat(); } catch (Throwable ignored) {}
            }
            if (b.getType() == ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.AI_TASK)
                host.executeTaskFlow(b.getValue());
            else executeBinding(b);
        }

        /** v5.2: 重命名输入框（AlertDialog + EditText），回调新标题。 */
        private void showRenameDialog(String title, String current, final java.util.function.Consumer<String> onOk) {
            final android.widget.EditText et = new android.widget.EditText(c);
            et.setText(current == null ? "" : current);
            et.setSelection(et.getText().length());
            et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            et.setTextColor(C_TEXT);
            et.setSingleLine(true);
            showMenuDialog(new android.app.AlertDialog.Builder(c)
                    .setTitle(title)
                    .setView(et)
                    .setPositiveButton("确定", (d, w) -> {
                        String v = et.getText().toString().trim();
                        if (!v.isEmpty()) onOk.accept(v);
                    })
                    .setNegativeButton("取消", null));
        }

        private void bumpClick(android.content.SharedPreferences sp, String key) {
            try { sp.edit().putInt(key, sp.getInt(key, 0) + 1).apply(); } catch (Throwable ignored) {}
        }

        private View shortcutCell(String digit,
                ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding b) {
            LinearLayout cell = new LinearLayout(c);
            cell.setOrientation(LinearLayout.HORIZONTAL);
            cell.setBackgroundColor(C_CARD);
            cell.setPadding(dp(c, 12), dp(c, 14), dp(c, 12), dp(c, 14));
            TextView key = label(c, digit, 18, C_ACCENT);
            key.setPadding(0, 0, dp(c, 10), 0);
            String nmText = b.getLabel().isEmpty() ? b.getType().name() : b.getLabel();
            TextView nm = label(c, nmText, 13, C_TEXT);
            nm.setSingleLine(true);
            nm.setEllipsize(android.text.TextUtils.TruncateAt.END);
            cell.addView(key);
            cell.addView(nm, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            return cell;
        }

        /** v4.4: 执行一个九键绑定——委托 Kotlin 侧静态工具（复用 launchBinding 全部分支）。 */
        private void executeBinding(ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding b) {
            ru.queuejw.lumetro.components.core.sidebar.AppListPanel.Companion
                    .executeBindingForShortcut(c, b);
        }

        /** v4.8: 把一个收藏任务绑定到数字键（AI_TASK 类型）。v6.7.9: value 改为自包含烘焙数据。 */
        private void bindTaskToDigit(final ru.queuejw.lumetro.web.TaskReplayStore.TaskReplay tr) {
            final String[] digits = {"0", "1", "2", "3", "4", "5", "6", "7", "8", "9"};
            showMenuDialog(new android.app.AlertDialog.Builder(c)
                    .setTitle("绑定收藏任务到数字键")
                    .setItems(digits, (d, which) -> {
                        String digit = digits[which];
                        ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Companion
                                .getInstance(c)
                                .setBinding(digit, new ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding(
                                        ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.AI_TASK,
                                        ru.queuejw.lumetro.web.TaskReplayStore.packForShortcut(tr), tr.getTitle(), ""));
                        ru.queuejw.lumetro.utils.FloatToast.show(c, digit + " 键已绑定：" + tr.getTitle(), Toast.LENGTH_SHORT);
                        renderShortcuts();
                    })
                    .setNegativeButton("取消", null));
        }
    }

    // ====================================================================
    // 槽2 上半部：任务复用面板（三 tab：收藏任务 / 历史任务 / 快捷指令）
    // 数据由宿主经 WebView api() 拉取后回调 feed()/feedShortcuts()。
    // ====================================================================
    public static final class TaskPanel {
        private final Context c;
        private final Host host;
        private final LinearLayout list;
        private final TextView[] tabs = new TextView[3];
        private final String[] tabNames = {"收藏任务", "历史任务", "快捷指令"};
        private int activeTab = 0;

        private final List<TaskItem> favItems = new ArrayList<>();
        private final List<TaskItem> histItems = new ArrayList<>();
        private final List<ShortcutItem> shortcutItems = new ArrayList<>();

        public TaskPanel(Context c, Host host) {
            this.c = c;
            this.host = host;
            this.list = new LinearLayout(c);
            this.list.setOrientation(LinearLayout.VERTICAL);
        }

        public View build() {
            LinearLayout root = new LinearLayout(c);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(0xFF121214);

            LinearLayout tabRow = new LinearLayout(c);
            tabRow.setOrientation(LinearLayout.HORIZONTAL);
            tabRow.setBackgroundColor(C_CARD);
            for (int i = 0; i < tabNames.length; i++) {
                TextView t = label(c, tabNames[i], 11, Color.WHITE);
                t.setGravity(Gravity.CENTER);
                t.setPadding(dp(c, 6), dp(c, 7), dp(c, 6), dp(c, 7));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                lp.setMargins(dp(c, 3), dp(c, 4), dp(c, 3), dp(c, 4));
                t.setLayoutParams(lp);
                final int idx = i;
                t.setOnClickListener(v -> onTab(idx));
                tabs[i] = t;
                tabRow.addView(t);
            }
            root.addView(tabRow, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            ScrollView scroll = new ScrollView(c);
            scroll.addView(list, new ScrollView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.addView(scroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            onTab(0);
            // 请求宿主拉数据（等 WebView 就绪后；这里先发一次，Activity 也会在 pagefinished 再发）
            host.requestData();
            return root;
        }

        private void onTab(int idx) {
            activeTab = idx;
            for (int i = 0; i < tabs.length; i++) {
                tabs[i].setBackgroundColor(i == idx ? C_ACCENT : C_CARD);
            }
            render();
        }

        /** 宿主回调：收藏任务（来自 config.favorites, role=user） */
        public void feedFavorites(String json) {
            favItems.clear();
            try {
                JSONArray arr = new JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String role = o.optString("role", "");
                    if (!"user".equals(role)) continue;
                    String text = o.optString("text", "").trim();
                    if (text.isEmpty()) continue;
                    favItems.add(new TaskItem(text, "", "复用"));
                }
            } catch (Throwable ignored) {}
            if (activeTab == 0) render();
        }

        /** 宿主回调：历史任务（来自 sessions，标题即总结） */
        public void feedHistory(String json) {
            histItems.clear();
            try {
                JSONArray arr = new JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String title = o.optString("title", "").trim();
                    String sid = o.optString("id", "").trim();
                    if (sid.isEmpty()) continue;
                    if (title.isEmpty()) title = sid;
                    histItems.add(new TaskItem(title, sid, "续开"));
                }
            } catch (Throwable ignored) {}
            if (activeTab == 1) render();
        }

        /** 宿主回调：快捷指令（来自 skills，kind=module） */
        public void feedShortcuts(String json) {
            shortcutItems.clear();
            try {
                JSONArray arr = new JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String kind = o.optString("kind", "");
                    if (!"module".equals(kind)) continue;
                    String name = o.optString("name", "").trim();
                    if (name.isEmpty()) continue;
                    shortcutItems.add(new ShortcutItem(name, o));
                }
            } catch (Throwable ignored) {}
            if (activeTab == 2) render();
        }

        private void render() {
            list.removeAllViews();
            if (activeTab == 0) {
                if (favItems.isEmpty()) returnHint("暂无收藏任务（在对话里收藏一条用户消息即可）");
                else for (TaskItem it : favItems) addTaskRow(it, false);
            } else if (activeTab == 1) {
                if (histItems.isEmpty()) returnHint("暂无历史任务");
                else for (TaskItem it : histItems) addTaskRow(it, true);
            } else {
                if (shortcutItems.isEmpty()) returnHint("暂无快捷指令（在 Web 端「模块 DIY」创建基础模块）");
                else for (ShortcutItem it : shortcutItems) addShortcutRow(it);
            }
        }

        private void returnHint(String s) {
            TextView t = label(c, s, 12, C_SUB);
            t.setGravity(Gravity.CENTER);
            t.setPadding(dp(c, 12), dp(c, 22), dp(c, 12), dp(c, 22));
            list.addView(t);
        }

        private void addTaskRow(TaskItem it, boolean isHist) {
            LinearLayout row = new LinearLayout(c);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBackgroundColor(C_CARD);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(c, 10), dp(c, 8), dp(c, 10), dp(c, 8));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(dp(c, 6), dp(c, 3), dp(c, 6), 3);
            row.setLayoutParams(lp);

            TextView txt = label(c, it.title, 12, C_TEXT);
            txt.setSingleLine(true);
            txt.setEllipsize(android.text.TextUtils.TruncateAt.END);
            txt.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(txt);

            TextView btn = label(c, it.action, 11, C_ACCENT);
            btn.setPadding(dp(c, 8), dp(c, 4), dp(c, 8), dp(c, 4));
            String payload = isHist ? it.sid : it.title;
            btn.setOnClickListener(v -> {
                if (isHist) host.openSession(payload);
                else host.reusePrompt(payload);
            });
            row.addView(btn);
            list.addView(row);
        }

        private void addShortcutRow(ShortcutItem it) {
            LinearLayout row = new LinearLayout(c);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBackgroundColor(C_CARD);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(c, 10), dp(c, 8), dp(c, 10), dp(c, 8));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(dp(c, 6), dp(c, 3), dp(c, 6), 3);
            row.setLayoutParams(lp);

            TextView txt = label(c, it.name, 12, C_TEXT);
            txt.setSingleLine(true);
            txt.setEllipsize(android.text.TextUtils.TruncateAt.END);
            txt.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(txt);

            TextView btn = label(c, "执行", 11, C_ACCENT);
            btn.setPadding(dp(c, 8), dp(c, 4), dp(c, 8), dp(c, 4));
            btn.setOnClickListener(v -> host.runShortcut(it.skill));
            row.addView(btn);
            list.addView(row);
        }

        private static final class TaskItem {
            final String title;   // 收藏=文本，历史=标题
            final String sid;     // 历史会话 id
            final String action;  // 复用 / 续开
            TaskItem(String title, String sid, String action) {
                this.title = title; this.sid = sid; this.action = action;
            }
        }

        private static final class ShortcutItem {
            final String name;
            final JSONObject skill;
            ShortcutItem(String name, JSONObject skill) { this.name = name; this.skill = skill; }
        }
    }

    /**
     * v7.17: 快捷栏键帽网格——按「键位宽度 / 键位高度 / 键间距」自动按宽度换行，
     * 宽高独立可调，键位数不受限制，超出部分由外层 ScrollView 滚动。
     */
    private static final class KeycapGridLayout extends ViewGroup {
        private final int keyWidth;
        private final int keyHeight;
        private final int gap;
        private int columns = 1;

        KeycapGridLayout(Context c, int keyWidthPx, int keyHeightPx, int gapPx) {
            super(c);
            this.keyWidth = keyWidthPx;
            this.keyHeight = keyHeightPx;
            this.gap = gapPx;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            int avail = Math.max(keyWidth, width - getPaddingLeft() - getPaddingRight());
            columns = Math.max(1, (avail + gap) / (keyWidth + gap));
            int count = getChildCount();
            for (int i = 0; i < count; i++) {
                getChildAt(i).measure(MeasureSpec.makeMeasureSpec(keyWidth, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(keyHeight, MeasureSpec.EXACTLY));
            }
            int rows = (count + columns - 1) / columns;
            int height = getPaddingTop() + rows * keyHeight + Math.max(0, rows - 1) * gap + getPaddingBottom();
            setMeasuredDimension(width, height);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int count = getChildCount();
            int used = columns * keyWidth + Math.max(0, columns - 1) * gap;
            int offsetX = Math.max(0, ((r - l) - used) / 2);
            for (int i = 0; i < count; i++) {
                int col = i % columns;
                int row = i / columns;
                int x = offsetX + col * (keyWidth + gap);
                int y = getPaddingTop() + row * (keyHeight + gap);
                getChildAt(i).layout(x, y, x + keyWidth, y + keyHeight);
            }
        }
    }
}
