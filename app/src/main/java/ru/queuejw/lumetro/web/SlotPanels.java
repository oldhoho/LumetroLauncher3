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
    }

    private static int dp(Context c, int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics()));
    }

    private static final int C_BG = 0xFF151517;
    private static final int C_CARD = 0xFF1E1E20;
    private static final int C_ACCENT = 0xFF4A7DFF;
    private static final int C_TEXT = 0xFFE8E8EC;
    private static final int C_SUB = 0xFF9A9AA2;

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
        private final TextView[] tabs = new TextView[4];
        private final String[] tabNames = {"快捷", "全局", "文件", "新闻"};
        private int activeTab = 0;
        // v5.1.1: 触摸清空标记 —— 非输入框点击/滑动只在抬手后清空，
        // 且清空时不重建快捷列表，避免 ACTION_DOWN 重建打断 onClick/onLongClick。
        private boolean pendingTouchClear = false;
        private boolean suppressShortcutRender = false;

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
                @Override
                public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
                    int action = ev.getActionMasked();
                    if (action == android.view.MotionEvent.ACTION_DOWN) {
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
                    } else if (action == android.view.MotionEvent.ACTION_UP
                            || action == android.view.MotionEvent.ACTION_CANCEL) {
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

            // tab 行
            LinearLayout tabRow = new LinearLayout(c);
            tabRow.setOrientation(LinearLayout.HORIZONTAL);
            tabRow.setBackgroundColor(C_CARD);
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

            // v4.4: 上方=快捷界面（九键长按绑定的 0-9 快捷键），不再是应用结果列表。
            // 应用匹配改由输入框 token → 工作台底部浮层实时显示。
            shortcutScroll = new ScrollView(c);
            shortcutScroll.setBackgroundColor(C_BG);
            // v5.7: 关键修复——旧版仅倒序+fullScroll，但 grid 为 wrap_content 且 ScrollView
            // 未开 fillViewport，条目不足一屏时无滚动空间，fullScroll 完全无效，列表仍从顶部堆。
            // 开启 fillViewport 让内容撑满视口，配合 grid 的 Gravity.BOTTOM 使条目始终贴底（输入框）。
            shortcutScroll.setFillViewport(true);
            shortcutGrid.setGravity(Gravity.BOTTOM);
            shortcutScroll.addView(shortcutGrid, new ScrollView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            root.addView(shortcutScroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            // 底部搜索框（保持在底部原位）
            input.setHint("输入应用名 / 九键拼音…");
            input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            input.setTextColor(C_TEXT);
            input.setHintTextColor(C_SUB);
            input.setSingleLine(true);
            input.setBackgroundColor(Color.TRANSPARENT);
            input.setPadding(dp(c, 12), dp(c, 10), dp(c, 12), dp(c, 10));
            input.setOnFocusChangeListener((v, hasFocus) -> {
                if (!hasFocus) host.submitAppQuery("");   // 失焦清空工作台匹配。
            });
            input.addTextChangedListener(new TextWatcher() {
                public void beforeTextChanged(CharSequence s, int a, int b, int d) {}
                public void onTextChanged(CharSequence s, int a, int b, int d) {}
                public void afterTextChanged(android.text.Editable s) {
                    // v4.4: 输入框末尾字母 token → 工作台浮层实时应用匹配。
                    String tok = trailingToken(s.toString());
                    host.submitAppQuery(tok);
                    // v5.1: 同一 token 也驱动「快捷」栏混合列表实时排序（高匹配到起点）。
                    // v5.1.1: 触摸清空期间屏蔽，避免 setText("") 触发重建导致点击失效/列表抖动。
                    if (activeTab == 0 && !suppressShortcutRender) renderShortcuts(tok);
                }
            });
            FrameLayout inputBox = new FrameLayout(c);
            inputBox.setBackgroundColor(C_CARD);
            inputBox.addView(input, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.addView(inputBox, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            // v5.0: 触摸清空已上移到 dispatchTouchEvent（见 root 定义），覆盖子 view 消费事件的情况。

            renderShortcuts();
            return root;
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
            if (idx == 0) renderShortcuts();
            else {
                shortcutGrid.removeAllViews();
                TextView hint = label(c, tabNames[idx] + "搜索即将支持，当前请使用「快捷」栏",
                        13, C_SUB);
                hint.setGravity(Gravity.CENTER);
                hint.setPadding(dp(c, 12), dp(c, 40), dp(c, 12), dp(c, 40));
                shortcutGrid.addView(hint);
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
            TextView setup = label(c, "＋新增", 13, C_ACCENT);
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
                row.setPadding(dp(c, 12), dp(c, 11), dp(c, 8), dp(c, 11));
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
                    if (isTask && it.review != null) { acts.add("⚡ 微调流程（删步骤/减等待/加速）"); runs.add(it.review); }
                    if (it.rename != null) { acts.add("✏ 重命名"); runs.add(it.rename); }
                    if (it.edit != null) { acts.add("🛠 编辑"); runs.add(it.edit); }
                    if (it.del != null) { acts.add("🗑 删除"); runs.add(it.del); }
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
