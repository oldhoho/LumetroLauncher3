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
        // v5.1.1: 触摸清空标记 —— 非输入框点击/滑动只在抬手后清空，
        // 且清空时不重建快捷列表，避免 ACTION_DOWN 重建打断 onClick/onLongClick。
        private boolean pendingTouchClear = false;
        private boolean suppressShortcutRender = false;

        // ============ v6.66: 原生对话区 + 侧边汉堡栏 ============
        private LinearLayout chatList;                 // 对话气泡容器（user/assistant）
        private android.widget.ScrollView chatScroll;  // 顶部约5行高滚动对话区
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
                // v6.72: 左右滑动切换 快捷/全局/文件/新闻 标签。只在水平位移显著大于
                // 垂直位移时触发，避免与日志/快捷 ScrollView 的纵向滚动冲突。
                private float swipeDownX = -1f, swipeDownY = -1f;
                private boolean swipeHandled = false;
                @Override
                public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
                    int action = ev.getActionMasked();
                    if (action == android.view.MotionEvent.ACTION_DOWN) {
                        swipeDownX = ev.getX(); swipeDownY = ev.getY();
                        swipeHandled = false;
                        // v5.1.1: 只判断落点，标记意图；绝不在 DOWN 阶段重建列表——
                        // 否则手指正按着的条目被 removeAllViews 销毁，onClick/onLongClick
                        // 的 touch target 丢失，表现为「快捷点不到、整个界面无法操作」。
                        android.graphics.Rect box = new android.graphics.Rect();
                        View boxRef = findInputBox();
                        if (boxRef != null && boxRef.getGlobalVisibleRect(box)) {
                            pendingTouchClear = !box.contains((int) ev.getRawX(), (int) ev.getRawY());
                        } else {
                            pendingTouchClear = true;
                        }
                    } else if (action == android.view.MotionEvent.ACTION_MOVE) {
                        if (!swipeHandled && swipeDownX >= 0f && !drawerOpen) {
                            float dx = ev.getX() - swipeDownX;
                            float dy = ev.getY() - swipeDownY;
                            int threshold = dp(c, 56);
                            // 输入框上不触发滑动（保留文本选择/光标操作）
                            android.graphics.Rect ib = new android.graphics.Rect();
                            View ibr = findInputBox();
                            boolean onInput = ibr != null && ibr.getGlobalVisibleRect(ib)
                                    && ib.contains((int) ev.getRawX(), (int) ev.getRawY());
                            if (!onInput && Math.abs(dx) > threshold
                                    && Math.abs(dx) > Math.abs(dy) * 1.6f) {
                                int next = activeTab + (dx < 0 ? 1 : -1); // 左滑看右边tab
                                if (next >= 0 && next < tabNames.length) {
                                    onTab(next);
                                    swipeHandled = true;
                                    pendingTouchClear = false; // 滑动不算点击，不清空输入
                                }
                            }
                        }
                    } else if (action == android.view.MotionEvent.ACTION_UP
                            || action == android.view.MotionEvent.ACTION_CANCEL) {
                        if (swipeHandled) {
                            swipeDownX = -1f; swipeDownY = -1f;
                            return true; // 吞掉滑动的抬手，防止误触列表项
                        }
                        if (pendingTouchClear) {
                            pendingTouchClear = false;
                            // 抬手后 post 到队列尾，让本轮事件的 onClick/onLongClick
                            // 先执行完（子 view 正常响应），再清空输入框。
                            post(() -> {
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
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(C_BG);

            // tab 行（v6.66: 左侧加汉堡按钮）
            LinearLayout tabRow = new LinearLayout(c);
            tabRow.setOrientation(LinearLayout.HORIZONTAL);
            tabRow.setBackgroundColor(C_CARD);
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
            LinearLayout chatHeader = new LinearLayout(c);
            chatHeader.setOrientation(LinearLayout.HORIZONTAL);
            chatHeader.setBackgroundColor(C_ELEVATED); // v6.85: 与输入栏/键盘同色系
            chatStatus = label(c, "●  手机控制 · 就绪", 12, C_SUB); // v6.85: 去 📱，改状态点
            chatStatus.setSingleLine(true);
            chatStatus.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            chatStatus.setPadding(dp(c, 10), dp(c, 4), dp(c, 4), dp(c, 4));
            chatHeader.addView(chatStatus, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView clearBtn = label(c, "清空", 11, C_SUB); // 移除 🗑 图标、文字视觉弱化
            clearBtn.setPadding(dp(c, 10), dp(c, 4), dp(c, 10), dp(c, 4));
            clearBtn.setOnClickListener(v -> clearTaskRecords());
            chatHeader.addView(clearBtn);
            chatWrap.addView(chatHeader, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            chatWrap.addView(chatScroll);
            // 底部分割线
            View chatDivider = new View(c);
            chatDivider.setBackgroundColor(0xFF2A2A30);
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
            // v6.85: 快捷区从固定 132dp 压到 86dp（约两行紧凑条目），把空间让给上方日志区。
            root.addView(shortcutScroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 86)));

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
                }
            });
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
            FrameLayout inputBox = new FrameLayout(c);
            inputBox.setBackgroundColor(C_ELEVATED);
            LinearLayout inputRow = new LinearLayout(c);
            inputRow.setOrientation(LinearLayout.HORIZONTAL);
            inputRow.setGravity(Gravity.CENTER_VERTICAL);
            inputRow.addView(input, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView aiSendBtn = label(c, "➤", 18, Color.WHITE); // v6.85: 去「AI」文字，图标化
            aiSendBtn.setGravity(Gravity.CENTER);
            android.graphics.drawable.GradientDrawable sendBg =
                    new android.graphics.drawable.GradientDrawable();
            sendBg.setColor(C_ACCENT);
            sendBg.setCornerRadius(dp(c, 10));
            aiSendBtn.setBackgroundDrawable(sendBg);
            aiSendBtn.setPadding(dp(c, 13), dp(c, 9), dp(c, 13), dp(c, 9));
            aiSendBtn.setOnClickListener(v -> submitToAiChat());
            inputRow.addView(aiSendBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            inputBox.addView(inputRow, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.addView(inputBox, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            // v5.0: 触摸清空已上移到 dispatchTouchEvent（见 root 定义），覆盖子 view 消费事件的情况。

            // ===== v6.66: 外层抽屉容器（侧边汉堡栏覆盖整个面板）=====
            drawerRoot = new android.widget.FrameLayout(c);
            drawerRoot.addView(root, new android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            buildDrawer();

            renderShortcuts();
            registerChatListener();
            refreshChat();
            return drawerRoot;
        }

        // ================================================================
        // v6.66: 原生对话区 + 手机控制指令发送 + 侧边汉堡栏
        // ================================================================

        /** 回车发送：取输入框整句作为指令，清空输入并交给宿主（device 模式真实操控手机）。 */
        private void submitCommand() {
            String text = input.getText() == null ? "" : input.getText().toString().trim();
            if (text.isEmpty()) return;
            input.setText("");
            suppressShortcutRender = true;
            try { host.submitAppQuery(""); } catch (Throwable ignored) {}
            suppressShortcutRender = false;
            chatWrap.setVisibility(View.VISIBLE);
            try { host.sendDeviceCommand(text); }
            catch (Throwable t) { Toast.makeText(c, "发送失败：" + t.getMessage(), Toast.LENGTH_SHORT).show(); }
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
            catch (Throwable t) { Toast.makeText(c, "发送失败：" + t.getMessage(), Toast.LENGTH_SHORT).show(); }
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
                android.widget.Toast.makeText(c, "再点一次「清空」确认删除对话记录", android.widget.Toast.LENGTH_SHORT).show();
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
            android.widget.Toast.makeText(c, "对话区任务记录已清空", android.widget.Toast.LENGTH_SHORT).show();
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
                new android.app.AlertDialog.Builder(c)
                        .setTitle(title).setMessage(msg)
                        .setNegativeButton("取消", null)
                        .setPositiveButton("确定", (d, w) -> onYes.run())
                        .show();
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
                    Toast.makeText(c, "已删除", Toast.LENGTH_SHORT).show();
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
            try {
                input.setText("");
                input.setSelection(0);   // v5.0: 光标复位到起点
            } catch (Throwable ignored) {}
            try { host.submitAppQuery(""); } catch (Throwable ignored) {}
            try { if (activeTab == 0) renderShortcuts(); } catch (Throwable ignored) {}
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

        private void onTab(int idx) {
            activeTab = idx;
            for (int i = 0; i < tabs.length; i++) {
                tabs[i].setTextColor(i == idx ? Color.WHITE : C_SUB);
                tabs[i].setBackgroundColor(i == idx ? C_ACCENT : C_CARD);
            }
            // v6.68: 手机控制主页只在「快捷」tab；其余 tab 用提示占位，隐藏压缩快捷栏。
            if (idx == 0) {
                shortcutScroll.setVisibility(View.VISIBLE);
                renderShortcuts();
                refreshChat();
            } else {
                shortcutScroll.setVisibility(View.GONE);
                chatList.removeAllViews();
                TextView hint = label(c, tabNames[idx] + "搜索即将支持\n切回「快捷」页使用手机控制",
                        13, C_SUB);
                hint.setGravity(Gravity.CENTER);
                hint.setPadding(dp(c, 12), dp(c, 40), dp(c, 12), dp(c, 40));
                chatList.addView(hint);
                chatWrap.setVisibility(View.VISIBLE);
                renderedChatSignatures.clear(); // 切回 tab0 时强制重建日志
            }
        }

        /** v5.1: 快捷界面——收藏任务与普通快捷合并成单一列表，从输入框往上按名称排列；
         *  输入字母时用「完全命中/首字母/T9 + 积分」实时把高匹配项挪到起点（列表顶部）。
         *  快捷支持无限新增（自由快捷），不占数字键。 */
        public void renderShortcuts() { renderShortcuts(""); }

        public void renderShortcuts(String filter) {
            shortcutGrid.removeAllViews();

            // 顶部标题 + 设置入口（新增/编辑无限快捷、收藏任务管理）
            LinearLayout headRow = new LinearLayout(c);
            headRow.setOrientation(LinearLayout.HORIZONTAL);
            headRow.setGravity(Gravity.CENTER_VERTICAL);
            headRow.setPadding(dp(c, 12), dp(c, 6), dp(c, 12), dp(c, 4));
            TextView head = label(c, filter == null || filter.isEmpty()
                    ? "快捷（点触发 · 长按管理）" : "匹配结果 · " + filter, 12, C_SUB);
            head.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            headRow.addView(head);
            TextView setup = label(c, "＋新增", 11, C_SUB); // v6.72: 视觉弱化，不喧宾夺主
            setup.setPadding(dp(c, 10), dp(c, 4), dp(c, 4), dp(c, 4));
            setup.setOnClickListener(v -> host.openShortcutEditor());
            headRow.addView(setup);
            shortcutGrid.addView(headRow);

            // ---- 构建统一条目：数字快捷 + 自由快捷 ----
            // v5.3: 归档任务已从快捷栏移除，改由手机控制槽「历史记录」面板管理。
            // 每个快捷条目携带长按菜单（重命名/编辑/删除），原右侧 × 按钮隐藏。
            final class Item {
                String name; String kind;   // "任务" | "快捷"
                String matchName;           // v5.6: 纯名称（去「快捷·」前缀），供九键/首字母匹配打分
                String key;                 // 积分 key（稳定）
                Runnable click;             // 点击：任务=直接执行流程；快捷=触发绑定
                Runnable rename;            // 长按-重命名
                Runnable edit;              // 长按-编辑
                Runnable review;            // 长按-流程审查（仅任务，可为 null）
                Runnable del;               // 长按-删除
                Item(String n, String m, String k, String key) { name = n; matchName = m; kind = k; this.key = key; }
            }
            final java.util.List<Item> items = new java.util.ArrayList<>();
            final android.content.SharedPreferences sp =
                    c.getSharedPreferences("quick_click_history", android.content.Context.MODE_PRIVATE);

            // v5.3: 归档/收藏任务不再进快捷栏——统一在手机控制槽「历史记录」面板管理。
            // 数字键快捷
            for (final java.util.Map.Entry<String, ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding> e
                    : ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Companion
                            .getInstance(c).getAllBindings().entrySet()) {
                final String digit = e.getKey();
                final ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding b = e.getValue();
                String nm = b.getLabel().isEmpty() ? b.getType().name() : b.getLabel();
                // v5.7: 去「快捷·」前缀，纯名称显示；AI_TASK 类型用★标为任务、其余⚡常规快捷。
                String kind = b.getType() == ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.AI_TASK ? "任务" : "快捷";
                Item it = new Item(nm, nm, kind, "sc:key_" + digit);
                it.click = () -> {
                    bumpClick(sp, it.key);
                    // v5.6: AI_TASK 快捷点击直接真实执行流程（与历史面板点条目一致），
                    // 不再走对话回放弹窗；收藏至快捷的历史任务因此可一点即跑。
                    if (b.getType() == ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.AI_TASK)
                        host.executeTaskFlow(b.getValue());
                    else executeBinding(b);
                };
                it.rename = () -> showRenameDialog("重命名快捷", nm, newTitle -> {
                    host.renameShortcut(digit, false, newTitle);
                    renderShortcuts(filter);
                });
                it.edit = () -> host.openShortcutEditor(); // 快捷「编辑」= 打开快捷设置
                it.del = () -> {
                    ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Companion
                            .getInstance(c).clearBinding(digit);
                    renderShortcuts(filter);
                };
                // v6.8: 快捷任务专属微调——数字键绑定的 AI_TASK 直接编辑自身烘焙的步骤。
                if (b.getType() == ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.AI_TASK)
                    it.review = () -> host.tuneShortcutFlow(digit, false);
                items.add(it);
            }
            // 自由快捷（无限）
            for (final ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding b
                    : ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Companion
                            .getInstance(c).listFree()) {
                String nm = b.getLabel().isEmpty() ? b.getType().name() : b.getLabel();
                // v5.7: 去「快捷·」前缀，纯名称显示；收藏的历史任务(AI_TASK)标★，常规快捷标⚡。
                String kind = b.getType() == ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.AI_TASK ? "任务" : "快捷";
                final String fid = b.getId();
                final String curLabel = nm;
                Item it = new Item(nm, nm, kind, "sc:" + fid);
                it.click = () -> {
                    bumpClick(sp, it.key);
                    // v5.6: AI_TASK 快捷点击直接真实执行流程（与历史面板点条目一致），
                    // 不再走对话回放弹窗；收藏至快捷的历史任务因此可一点即跑。
                    if (b.getType() == ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.AI_TASK)
                        host.executeTaskFlow(b.getValue());
                    else executeBinding(b);
                };
                it.rename = () -> showRenameDialog("重命名快捷", curLabel, newTitle -> {
                    host.renameShortcut(fid, true, newTitle);
                    renderShortcuts(filter);
                });
                it.edit = () -> host.openShortcutEditor();
                it.del = () -> {
                    ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Companion
                            .getInstance(c).removeFree(fid);
                    renderShortcuts(filter);
                };
                // v6.8: 快捷任务专属微调——自由快捷的 AI_TASK 直接编辑自身烘焙的步骤。
                if (b.getType() == ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.AI_TASK)
                    it.review = () -> host.tuneShortcutFlow(fid, true);
                items.add(it);
            }

            // ---- 排序：无 filter 按名称升序；有 filter 用分支匹配分（含积分）降序 ----
            final String q = filter == null ? "" : filter;
            final android.content.SharedPreferences qsp = sp;
            java.util.Collections.sort(items, (x, y) -> {
                if (!q.isEmpty()) {
                    // v5.6: 用纯名称打分——此前用带「快捷·」前缀的 name，首字母变 kj·wx，
                    // 输 wx/99 恒为 0 分，九键/首字母匹配形同虚设。
                    int sx = ru.queuejw.lumetro.web.QuickMatcher.INSTANCE.score(x.matchName, q, qsp.getInt(x.key, 0));
                    int sy = ru.queuejw.lumetro.web.QuickMatcher.INSTANCE.score(y.matchName, q, qsp.getInt(y.key, 0));
                    if (sx != sy) return Integer.compare(sy, sx);
                }
                return x.name.compareTo(y.name);
            });

            if (items.isEmpty()) {
                TextView hint = label(c, q.isEmpty()
                        ? "尚无快捷\n点右上「＋新增」添加快捷"
                        : "无匹配项", 13, C_SUB);
                hint.setGravity(Gravity.CENTER);
                hint.setPadding(dp(c, 12), dp(c, 36), dp(c, 12), dp(c, 36));
                shortcutGrid.addView(hint);
                return;
            }

            // v5.6: 从下往上排列——输入框在界面底部，最高匹配/名称最前的条目必须贴着输入框。
            // items 已按「高分在前、名称升序」排好（items[0]=最高），倒序渲染使其落在列表最底部。
            for (int idx = items.size() - 1; idx >= 0; idx--) {
                final Item it = items.get(idx);
                LinearLayout row = new LinearLayout(c);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setBackgroundColor(C_CARD);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(c, 12), dp(c, 8), dp(c, 8), dp(c, 8)); // v6.85: 行高压紧
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.setMargins(dp(c, 6), dp(c, 3), dp(c, 6), 0);
                row.setLayoutParams(rlp);

                TextView tag = label(c, "任务".equals(it.kind) ? "★" : "⚡", 13, C_ACCENT);
                tag.setPadding(0, 0, dp(c, 8), 0);
                row.addView(tag);

                TextView name = label(c, it.name, 13, C_TEXT);
                name.setSingleLine(true);
                name.setEllipsize(android.text.TextUtils.TruncateAt.END);
                name.setLayoutParams(new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                name.setOnClickListener(v -> it.click.run());
                // v5.2: 长按弹菜单（任务：流程审查/编辑标题/删除；快捷：重命名/编辑/删除）。
                name.setOnLongClickListener(v -> {
                    final boolean isTask = "任务".equals(it.kind);
                    java.util.List<String> acts = new java.util.ArrayList<>();
                    java.util.List<Runnable> runs = new java.util.ArrayList<>();
                    // v6.85: 去 emoji，纯文字菜单
                    if (isTask && it.review != null) { acts.add("微调流程（删步骤/减等待/加速）"); runs.add(it.review); }
                    if (it.rename != null) { acts.add("重命名"); runs.add(it.rename); }
                    if (it.edit != null) { acts.add("编辑"); runs.add(it.edit); }
                    if (it.del != null) { acts.add("删除"); runs.add(it.del); }
                    final Runnable[] runArr = runs.toArray(new Runnable[0]);
                    new android.app.AlertDialog.Builder(c)
                            .setTitle(it.name)
                            .setItems(acts.toArray(new String[0]), (d, which) -> {
                                if (which >= 0 && which < runArr.length) runArr[which].run();
                            })
                            .setNegativeButton("取消", null)
                            .show();
                    return true;
                });
                row.addView(name);
                // v5.2: 原右侧 × 删除按钮隐藏，删除统一走长按菜单。

                shortcutGrid.addView(row);
            }

            // v5.6: 倒序后最高匹配在底部——滚动到底让它贴着输入框可见。
            if (shortcutScroll != null) {
                shortcutScroll.post(() -> shortcutScroll.fullScroll(android.view.View.FOCUS_DOWN));
            }
        }

        /** v5.2: 重命名输入框（AlertDialog + EditText），回调新标题。 */
        private void showRenameDialog(String title, String current, final java.util.function.Consumer<String> onOk) {
            final android.widget.EditText et = new android.widget.EditText(c);
            et.setText(current == null ? "" : current);
            et.setSelection(et.getText().length());
            et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            et.setTextColor(C_TEXT);
            et.setSingleLine(true);
            new android.app.AlertDialog.Builder(c)
                    .setTitle(title)
                    .setView(et)
                    .setPositiveButton("确定", (d, w) -> {
                        String v = et.getText().toString().trim();
                        if (!v.isEmpty()) onOk.accept(v);
                    })
                    .setNegativeButton("取消", null)
                    .show();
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
            new android.app.AlertDialog.Builder(c)
                    .setTitle("绑定收藏任务到数字键")
                    .setItems(digits, (d, which) -> {
                        String digit = digits[which];
                        ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Companion
                                .getInstance(c)
                                .setBinding(digit, new ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.Binding(
                                        ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings.BindingType.AI_TASK,
                                        ru.queuejw.lumetro.web.TaskReplayStore.packForShortcut(tr), tr.getTitle(), ""));
                        Toast.makeText(c, digit + " 键已绑定：" + tr.getTitle(), Toast.LENGTH_SHORT).show();
                        renderShortcuts();
                    })
                    .setNegativeButton("取消", null)
                    .show();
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
}
