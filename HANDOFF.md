# 交接文档 · 新会话继续开发必读

> 给**接手的新会话（AI）**看。目标：拉代码后**原封不动**接着当前进度继续。
> 配套：`WORKLOG.md`（逐版本完整改动/诊断/验证/回退记录，仓库根目录，诊断前务必先扫相关版本段）、`README.md`（项目功能全貌）。
> 最后更新：**2026-12-31**，当前版本 **v8.51-default-browser / versionCode 377**（§4 红线基线已对齐 v8.41–v8.51；历史交付流水见 `WORKLOG.md`）。
> ⚠️ 新会话第一件事见 **§0**；**v7.23 后先做过 v7.24 Pinpoint 全局 tab，用户要求回退（已 `git revert` 为 `98e48d1`），改移植 Quick Search（MIT），并在 v7.40–v7.42 移植 DailyHot 到「新闻」tab；v7.43 按用户偏好收敛为「关注 + 跨平台聚合」主线，修复键盘态点击冲突与问 AI 交互/联网裸连一次性会话；v7.44 新闻页改为顶部下拉刷新并移除刷新按钮；v7.45 卡片拖拽切页、筛选保滚动、移除问 AI、状态行整合与聚合修复；v7.46 小选择卡保横向滚动、状态文字弱化、关闭 AI 窗全复位、切换卡片新闻回主页；v7.47 新闻序号/排序对齐原项目、阅读器存活时禁收 AI 浮层、切页去回弹；v7.48 切页 1:1 跟手 + 邻接页预览整页衔接、工作台键帽上下左右四向间距、AI 窗高度上限锁状态栏下沿（含垂直偏移）；v7.49 迁移旧 100% 高度遗留 + 以浮层根真实高度二次校准、横屏左半屏 AI 窗 + 右半屏九键键盘联动；v7.50 横屏 AI 窗强制左半屏（多来源判定 + 布局后二次校准）、底部居中手势条上滑展开悬浮窗、工作台适配到右半屏顶部、修复横屏顶部标签点击无效；v7.51 移除老版横屏九键键盘，右半屏仅保留工作台条 + 底部手势条；v7.52 修复横屏卡顿（无障碍窗口轮询限时/快路径、IME 轮询 insets 生效即停、applyFloatingWindow 去重与旋转尺寸回退）+ AI 窗/顶部标签/底部标签专属键帽；v7.53 横屏按真实 Display 尺寸判定回左半屏、无障碍事件收窄+硬件加速浮层+节流继续降卡、Toast 全改顶部无障碍浮层、键帽设置进汉堡 DIY；v7.54 修复横屏切回竖屏窗口异常（后置校准方向回退、旋转清旧方向 IME 缓存、根窗尺寸变化自动重算）；v7.55 修复页面卡片拖拽抖动（raw 坐标）、切页首尾循环、横屏判定改全局显示旋转角 + DisplayListener（居中/高度异常）**，当前交付 v7.55；**GitHub 远端已推到 `bcfbe85`（v7.31 + 推送补记）**，**已推送 GitHub 远端至 `5e2c4c7`（v7.32–v7.55 共 45 提交 + README 重做与 8 张截图），仓库 About/ topics 已更新；已推送至 `3ab1eff`。**

---

## 0. 一句话现状（接手先看这里）

LumetroLauncher3 是基于无障碍服务的 Android 第三方桌面，内置 CodexWeb AI 对话 sidecar（proot + Alpine + Python 后端 + WebView，直连 DeepSeek）。当前迭代重点已从"视觉闭环/任务记录"转向**浮层交互体验**：把搜索/AI对话/模式做成**真·系统浮层**（TYPE_APPLICATION_OVERLAY），覆盖在任意前台应用上方；HOME 恢复为**纯壁纸空白桌面**；修键盘避让、系统键收浮层。

### 当前交付状态（v7.56，已构建）

| 项 | 值 |
|---|---|
| APK | `/workspace/Lumetro-v7.56-t9-digit-unfreeze-tap.apk` |
| 大小 / MD5 | 190,411,590 字节 / `99b826288ba44151086142ee3a5a66d8` |
| 版本 | versionCode 294 / `7.56-t9-digit-unfreeze-tap` |
| 签名 | SHA-256 前缀 `d1bb29c2`（与 v7.02–v7.23 同签名，可直接覆盖安装；原 `6cf443dc` 的 debug.keystore 随沙箱重置丢失，从 v7.01 及更早升级需先卸载） |
| 后端红线 | `codexd.py` MD5 `a5680a0d9200e7c520fa5cfa95804150`（包内=源码，未动）；`index.html` MD5 `5c02b9015db5e622f9a0fa29aae9084c` 与 v7.01 一致；`chat.html` 仅加新闻问 AI 可选参数，包内=源码 `bf8834de…` |
| 分享卡 | v7.56 14:18 推送成功；v7.55 11:42 推送成功；v7.54 10:45 两次 -32001 超时，已用文件卡片兜底；v7.53 08:46 重推 cancelled/timeout，已用文件卡片兜底；v7.53 12-25 08:38 推送成功；v7.52 12-25 08:07 推送成功；v7.51 23:27 推送成功；v7.50 23:20 推送成功；v7.49 22:21 推送成功；v7.48 22:09 推送成功；v7.47 15:38 重推成功、15:39 用户指定 app 再推成功；v7.46 14:27 重推成功；v7.45 已推送成功；v7.44 13:16 已推送成功；v7.43 推送被用户中断；v7.42 12:26 已推送成功；v7.41 12:13 `-32603 user cancelled`，已用文件卡片兜底；v7.40 12:04 已推送成功；v7.39 22:32 已推送成功（推过两次）；v7.38 21:57 已推送成功；v7.37 21:05 已推送成功；v7.36 20:59 已推送成功；v7.35 19:46 已推送成功；v7.34 19:26 已推送成功；v7.33 19:06 已推送成功；v7.31 16:49 已推成功；v7.32 首次 `-32001` 超时、重试 `-32603 user cancelled`，已用文件卡片兜底 |
| 旧包 | v7.55 及更早 `/workspace/*.apk` 已归档清理，只留 v7.56 |
| WORKLOG | 已记录到 v7.56 |

### v7.56 关键实现要点
- **T9 数字段匹配**：`AppListPanel.matchAppsFromAiQuery` / `AppMatcher.match` / `QuickMatcher.score` 新增 `digitMatchBase`（纯数字 q → 名称数字段 完全/前缀/包含 分级评分，兜底名称包含），并入层2 max 基座；层1 完全命中不变，字母输入零噪音。
- **已冻结首点只解冻**：`WorkbenchOverlay.createAppItem` 冻结分支跳过 `hideFloatForOutsideAction()`，仅解冻并刷新图标（❄ 消失）+ 提示「再次点击启动」，AI 窗与搜索结果保持；隐藏契机仍为「已启动/新窗口」。

### v7.55 关键实现要点
- **拖拽抖动**：`SlotPanels` 切页拖拽位移改用 `getRawX/getRawY`（root 自身 `setTranslationX` 后 `getX()` 会被反变换，`dragOffset` 反复自减振荡）。
- **切页循环**：`next = (activeTab ± 1 + n) % n`；`showNeighborPreview` 的 `neighborSide` 按循环步长判定；末页（新闻）左滑回到「快捷」，首页右滑到「新闻」。
- **横屏又居中/高度异常**：v7.54 根窗监听在 Display 信息未刷新时误判竖屏并写入去重 key。新增 `globalDefaultDisplay()`（应用级 `DisplayManager` display 0）、`isAiLandscape()` 旋转角优先（`ROTATION_90/270`）、`realDisplaySize()` 用全局显示；新增 `installDisplayRotationWatcher()`（`DisplayManager.DisplayListener` 旋转变更时立即 + 160ms 重算），`onDestroy` 注销。

### v7.54 关键实现要点
- **横屏切回竖屏修复**：`clampPanelToSafeTop()` 在 root 宽高方向与 `isAiLandscape()` 不一致时回退 `realDisplaySize()`（原先拿横屏 rootH≈竖屏宽当上限，把竖屏 0.9 屏高面板截半）；`updateKeyboardLift()` 改用真实屏幕高度。
- **清旧方向 IME 缓存**：`aiLastAppliedLandscape` 记录上次方向，`applyFloatingWindow()` 方向变化时清零 `aiVisibleDiff/aiVisibleBaseH/aiImeInsetsHeight/aiKeyboardHeight` 并 `requestApplyInsets()`，避免 v7.52 停掉兜底轮询后旧方向 `aiVisibleDiff` 残留把竖屏面板压扁。
- **旋转兜底重算**：`aiFloatRoot` 挂 `OnLayoutChangeListener`（`aiLastFloatRootW/H` 判重），根窗尺寸变化即 post 重跑 `applyFloatingWindow()` + `clampPanelToSafeTop()`；`onConfigurationChanged` 额外 `postDelayed 150ms` 复算。

### v7.53 关键实现要点
- **横屏回左半屏**：`isAiLandscape()` 改为真实 Display `getRealSize()` 优先（Activity 退后台 resources 配置滞后不再误判）→ root 真实尺寸 → Configuration → DisplayMetrics；新增 `realDisplaySize()` 统一屏幕宽高。
- **持续降卡**：无障碍事件收窄为 3 类（去掉 `TYPES_ALL_MASK` 点击/滚动/焦点/文本变化洪流），`WINDOW_CONTENT_CHANGED` 改 `fullscreenCheckPending` 节流；`aiFloatLp`/工作台/横屏手势条补 `FLAG_HARDWARE_ACCELERATED`（浮层内 WebView 不再软件绘制）；Insets 仅变化时反射/重算。
- **顶部 Toast**：`FloatToast` 优先走无障碍服务 `showTopToastOverlay`（`TYPE_ACCESSIBILITY_OVERLAY` 顶部居中，最顶层且不抢焦点/不拦触摸），其次 AI 窗内顶部条，最后 `Gravity.TOP` 系统 Toast。
- **键帽设置入口**：在 `SlotPanels.buildDiyPanel`（汉堡 → AI窗外观 DIY）新增「AI 窗口键帽」「顶部标签按钮键帽」「底部标签按钮键帽」三个折叠分组；`AiFloatStyleActivity` 内保留同项。

### v7.52 关键实现要点
- **横屏卡顿修复**：① `SidebarAccessibilityService` 浮动窗让出差集轮询由永久 120ms 改为浮层隐藏/超过 2.5s 自动停（250ms），无新窗口时纯内存快路径，`WINDOW_CONTENT_CHANGED` 复用单例 Runnable；② `WebConsoleActivity` IME 兜底轮询在 API30+ insets 回调生效后自行退出、去掉每 tick `logD`；③ `applyFloatingWindow(boolean force)` 用 `applyKey` 去重避免焦点/新 Intent/配置回调反复重建 Drawable/模糊窗/遍历 View 树/注入 CSS；④ `isAiLandscape()` 改为 Configuration 方向优先，root 尺寸与方向不符回退 screen 尺寸；横屏模糊窗 gravity 改 `BOTTOM|LEFT`。
- **专属键帽体系**（默认 0 关闭、旧视觉不变）：新建 `components/ui/keycap/UiKeycap.kt`（`UiKeycap` + `UiKeycapDrawable`，纯 Canvas 在 bounds 内绘制），与九键 `KeycapDrawable` 独立。标签 7 风格：原生/柔和浮雕/立体键帽/胶囊软键/下划线条/描边标签/玻璃标签；窗框 5 风格：原生圆角/立体大键帽/双层窗框/玻璃窗/描边窗。
- **接入点**：`WorkbenchStyle` 新增 `ai_top_tab_keycap_*`、`ai_slot_tab_keycap_*`、`ai_win_keycap_*` 属性；`SlotPanels.refreshTabColors()` 顶部四标签、`WebConsoleActivity.updateSlotUi()` 底部三标签、`applyRootCorners()` 的 `aiFloatPanel` 窗框（含内容 padding 与内缩裁剪圆角）；`AiFloatStyleActivity` 新增三个设置分组即时生效。

### v7.51 关键实现要点
- **移除老版横屏九键**：`LandscapeWorkbenchOverlay` 精简为「底部居中上滑手势条（呼出左半屏 AI 窗）+ 横屏锁屏解锁层」；删除 `showAppList()`/`hideAppList()`/`isKeyboardShowing()`/`isAppListShowing`/`AppListPanel` 九键、背景遮罩及加载逻辑；`WorkbenchOverlay`、`WorkbenchManager` 的 `show/hideLandscapeKeyboard()` 删除，`WebConsoleActivity.applyFloatingWindow()` 不再按横屏展开九键。
- 横屏右半屏只剩顶部工作台条（`WorkbenchOverlay`）+ 底部手势条。

### v7.50 关键实现要点
- **横屏 AI 窗强制左半屏**：`isAiLandscape()` 多来源判定（浮层根真实宽高优先 → `Configuration.orientation` → DisplayMetrics）；横屏 `wPx=rootW/2`、`gravity=BOTTOM|LEFT`（不用 START）；`clampPanelToSafeTop()` 布局后同步强制 gravity/width/bottomMargin/height 与模糊窗；`aiFloatRoot` 点窗外判定、`ensureAiBlurWindow` 统一走 `isAiLandscape()`。
- **横屏底部居中手势条上滑展开悬浮窗**：`LandscapeWorkbenchOverlay` 手势条保持 `BOTTOM|CENTER_HORIZONTAL`，上滑改调 `summonLandscapeFloat()`（`WebConsoleActivity.summonFloat(0)` 就地重挂，冷启动退回 `EXTRA_GOTO_SLOT=0`）。
- **横屏工作台放右半屏顶部**：`WorkbenchOverlay.show()` 横屏不再 return，改为 `barWidth=W/2`、`gravity=TOP|RIGHT`、高 `settings.height`，`createWorkbenchView(barWidth)`；`refreshAppSlots()` 槽宽用 `workbenchParams.width`；`configChangeReceiver` / `restoreWorkbenchOnScreenOn()` 横屏同时恢复工作台条与手势条；`onConfigurationChanged` 额外 `refreshWorkbenchAppearance()`。
- **标签可点修复**：右半屏旧九键/遮罩（`TYPE_ACCESSIBILITY_OVERLAY` 全高）曾盖住居中的 AI 窗右半与顶部标签；v7.50 起 AI 窗严格在 `[0,W/2]`，v7.51 旧九键整体移除，顶部「全局/文件/新闻」恢复可点。

### v7.49 关键实现要点
- **旧 100% 高度迁移**：`ai_height_migrated_v749` 一次性把遗留 `app_list_height_ratio>=0.99` 写回 `0.90`；`aiStatusBarHeight()` 多来源取最大；高度上限改以 `aiFloatRoot.getHeight()` 为基准、`safeTop = rootH>=screenH-2 ? statusBarH : 0`；`clampPanelToSafeTop()` 布局后二次校准并同步 `aiPanelBaseHeight`/模糊窗。
- **横屏半屏**：`screenW>screenH` 时 AI 窗 `w=screenW/2`、gravity `BOTTOM|START`、贴底满高；`LandscapeWorkbenchOverlay` 面板与遮罩均 50% 右半屏，呼出 AI 窗自动展开右半屏九键键盘、竖屏收起；点右半屏不触发收起浮层；`onConfigurationChanged` 重算。

### v7.48 关键实现要点
- **丝滑衔接切页**：`SlotPanels` 新增 `neighborPreview`（同配色 tab 行 + 页状态标题）置于 `drawerRoot` 底层；1:1 跟手 ±整页宽、邻接页紧贴从边缘滑入；松手 20% 宽或 0.35px/ms 触发同步滑至整页，终点预览落到 0 位后 `onTab(target,true)` 换真实页归零，消除旧「滑出 85% → 切页淡入」割裂。
- **工作台键帽四向间距**：`WorkbenchStyle` 新增 `workbenchKeycapGapTop/Bottom/Left/RightDp`（0–30dp，左/右默认沿用旧 `iconSpacing`）；「工作台外观 → 工作台键帽」4 滑块；`WorkbenchOverlay.refreshAppSlots()` 搜索键槽与应用槽同用四向 margin。
- **AI 窗高度上限**：`WebConsoleActivity.aiStatusBarHeight()` + `applyFloatingWindow()`/`applyFallbackActivityWindow()` 将高度锁为 `screenH - statusBarH - dp(vOffset)`，100% 时顶边停在状态栏下沿，汉堡按钮不被遮；不动 `aiFloatLp` flags，键盘避让零回归。

### v7.47 关键实现要点
- **序号/排序对齐原项目**：原项目 `TodayScreen.kt:176` 混合页 `displayRank = index+1`、单源 `item.rank`，`Ranking.kt` 按各源归一化热度排序；`NewsTabController.render()` 传 `displayRank`，`sourceItems()` 单源按 rank 升序、混合页复用 `QuickSearchDailyHot.sortByNormalizedHeat`。真实六源 90 条实证：显示 1..90 连续、归一化严格降序、前 5 覆盖 5 个平台。
- **阅读器保护**：`NewsArticleReader.isActive()/onBack()`；`WebConsoleActivity.collapseAiFloat()` 遇阅读器活跃直接返回（音量键/HOME/点窗外/系统事件/外部让出均不收浮层，网页不丢），返回键优先交阅读器；阅读器「外部浏览器」按钮先 dismiss 再收浮层。
- **切页去回弹**：`SlotPanels` 松手达阈值滑出后 `setTranslationX(0f)` + alpha 淡入，去掉旧的 `-outX*0.55f` 反向跳位再滑回动画；未达阈值 140ms 弹回。

### v7.46 关键实现要点
- **小选择卡保横向滚动**：`NewsTabController.filterBarScrollX` 在 `setFilter()` 重建前记下旧 `HorizontalScrollView.getScrollX()`，新筛选条首次 `onLayout` 恢复；点击「头条/抖音/聚合」小标签不再跳回开头。
- **状态文字弱化**：`updateStatusHeader()` 标题固定「● 今日热榜」，后续时间与「六源正常/失败」用 `RelativeSizeSpan(0.72f)` + `ForegroundColorSpan(0xFF6A6A74)`，覆盖 DIY 外观统一字号/颜色。
- **关闭 AI 窗全复位**：`SearchPanel.resetOnCollapse()` 由 `collapseAiFloat()` 与 `ensureAiFloatShown()` 调用，复位 top tab→「快捷」、新闻→主页、清空输入/抽屉/折叠态/滚动/拖拽偏移；`restoreTab()` 固定回「快捷」。
- **切换卡片新闻回主页**：`onTab()` 离开新闻 tab 调 `newsTab.resetToHome()`，`activate()` 也复位；不再持久化 `PREF_FILTER`。

### v7.45 关键实现要点
- **卡片拖拽切页**：`SlotPanels` 16dp 启动阈值 + 1.8 方向比，跟手 `translationX` 平移、松手按 23% 宽或同向速度 0.45px/ms 切换（滑出→切页→滑入），未达阈值弹回；接管时 `ACTION_CANCEL` 防误触。
- **筛选保滚动**：`NewsTabController.setChatScroll` + `setFilter` 恢复 `scrollY`。
- **移除问 AI + 状态行整合**：新闻行/长按菜单问 AI 入口删除，状态行并入标题行「● 今日热榜 · HH:mm 刷新 · 六源正常」。
- **聚合修复**：`sourceItems()` 仅六源键按来源过滤，`follow/cluster/keywords` 基于全量；真实六源 90 条实证产出 3 组跨平台热点。

### v7.44 关键实现要点
- **顶部下拉刷新**：新增 `NewsPullRefresh.java` 包裹 `chatScroll`，仅新闻 tab 启用；列表在顶部继续下拉（阻尼 0.5、64dp 阈值）显示 `↓ 下拉刷新` / `↑ 释放刷新` / `⟳ 正在刷新…`，松手越阈值调 `newsTab.refresh(true)` 强制抓取，成功/失败均收起提示条；接管时向子 View 发 `ACTION_CANCEL` 防长按误触；横向滑动/上滚透传，上滑可收回未达阈值的提示条。
- **移除刷新按钮**：新闻 tab 的 `globalClearBtn` 设为 GONE，其它 tab 恢复正常；标题栏刷新时间显示不变。

### v7.43 关键实现要点
- **键盘态点击**：`NewsTabController.openItem` 主动 hideSoftInputFromWindow + 700ms 同源防重；内嵌阅读器延迟 120ms 打开，`NewsArticleReader.active` 单例同 URL 不叠开，改 `prepareInputDialog` 挂 `aiFloatRoot` token。
- **问 AI**：「✦ 问 AI」点击即弹输入框；`showFormDialog` 取消/确定均 dismiss 并挂 `aiFloatRoot` token；`SlotPanels.Host.sendNewsAskToAiChat` → `WebConsoleActivity.sendToAiChatInternal(text,true)` → `window.__cxAIBtnSend(text,{news:true})` 自动跳 AR 对话。
- **联网裸连一次性会话**：`chat.html` `opts.news` 设 `quickSearch=true`、`quickThink=false`、`window.__cxNewsBare`（`send()` 中 `sysPrompt=""`），回传 `CXNative.cxEphemeralAskSid(session)`；离开 AI 窗 `destroyEphemeralSessions()` 调 `/api/sessions/delete` 删除该 sid，槽 1/2/3 会话不动；本地搜索「➤ AI」按钮行为不变。
- **刷新时间**：标题栏（刷新按钮同行）与状态行均显示 `HH:mm` 刷新时间。
- **新闻页收敛**：筛选条 `全部/六源/关注/聚合/关键词`，撤下收藏/感想/历史及 v7.42 备份/备注/标签/定时快照/归一化/问豆包入口；`QuickSearchDailyHot*.kt` 数据层与 `onActivityResult` 兼容入口保留不删。

### v7.42 关键实现要点
- **问 AI 接入自有 AR 对话**：`NewsTabController` 新增 `Consumer<String> aiChatSender`（`SlotPanels` 传 `host.sendToAiChat` → `WebConsoleActivity.sendToAiChat` → `switchSlot(1)` + `window.__cxAIBtnSend`，不收浮层、不动红线）。每条新闻下方「✦ 问 AI」点击直接发送「标题/来源/排名/热度/日期/链接」，长按或菜单「✦ 问 AI（发给 AR 对话）」可带自定义问题；保留原「问豆包」。
- **加密 ZIP 备份**：`QuickSearchDailyHotBackup.kt` 移植 `BackupArchive`/`BackupCrypto`（AES-256-GCM + PBKDF2 120000、50MB 上限、manifest schemaVersion=1），导出/导入缓存/14 天快照/收藏含备注/感想含标签/关注词/设置，导入合并不覆盖；通过 `WebConsoleActivity.onActivityResult` 分发文件选择器（4103/4104/4105）。
- **收藏备注与详情**：收藏项加 `note`，收藏筛选点击行打开详情表单，副标题展示备注，搜索覆盖备注。
- **感想标签/随机回顾/导出 MD**：感想升级为对象结构（兼容旧字符串），标签 chips 筛选、随机回顾、导出 Markdown。
- **每日 21:00 快照**：`QuickSearchDailyHotScheduler.kt` + `QuickSearchDailyHotSnapshotReceiver`（AlarmManager + SCHEDULE_EXACT_ALARM，BOOT_COMPLETED/MY_PACKAGE_REPLACED 重排），「关键词」面板底部集中管理密码/导出导入/定时开关。
- **归一化热度排序 + 只看关注**：`sortByNormalizedHeat` / `normalizedHeatScore` / `maxHeatBySource`，搜索覆盖收藏备注与感想正文/标签。

### v7.41 关键实现要点
- **DailyHot 跳转逻辑**：`QuickSearchDailyHotLauncher.kt`（194 行）移植 `ExternalVideoLauncher`（六平台官方 App 深链，启动失败返回 false）、`DoubaoLauncher`/`AskDoubaoDialog`（问题 + 标题/来源/热度/链接 → `com.larus.nova`，失败回退剪贴板）、`ArticleReaderScreen.resolveAppLink`（`intent` fallback + bilibili/douyin scheme 回映射 https）。
- **内嵌 WebView 阅读器**：`NewsArticleReader.java`（340 行）移植 `ArticleReaderScreen`，以 2038 浮层 Dialog 承载（不收 AI 浮层），96%×90% 居中；顶栏/进度条/全屏视频/主帧错误重试/第三方 Cookie/原项目 WebSettings/返回键先 `goBack()` 再关闭；关闭时销毁 WebView。
- **新闻页接线**：`NewsTabController.openItem` 按 `DailyHotNavHost.openArticle` 语义——先 `openExternalApp`（成功收浮层），失败进内嵌 WebView；长按菜单加「用浏览器打开」「问豆包」。六平台深链映射经 release 编译类 JVM 实证。

### v7.40 关键实现要点
- **40dp 卡 140 根因**：`WorkbenchStyle.keyboardHeightDp` setter 仍 `coerceIn(140, 320)`，v7.39 只改了滑块/布局下限；改 `coerceIn(40, 320)` 后 release 编译类实测 0/20/40→40、140→140、320→320、500→320。
- **移植 DailyHot 到「新闻」tab**：上游 `HY-hyden/DailyHot`（88 Kotlin / 5,558 行），移植 2 文件 / 1,340 行（纯原生 HttpURLConnection + org.json + SharedPreferences，零新依赖、零 token）。
  - `QuickSearchDailyHot.kt`：六源（微博/百度/抖音/头条/B站/澎湃）1:1 抓取解析、去重每源 15 条、娱乐/主题分类、6 线程并发（7s 超时）、10min 缓存与失败源保留旧缓存、14 天有界每日快照、历史检索、收藏/感想/关注关键词、跨平台 bigram Jaccard 聚合。
  - `NewsTabController.java`：13 项筛选条、状态行与刷新、热榜行与长按菜单、跨平台聚合详情、历史日期/检索、关键词管理、感想深色表单；`SlotPanels.SearchPanel` 5 处接线（`onTab(3)` / 输入监听 / 刷新按钮 / `onBack()`）。
  - **线上实证**：六源 HTTP 200 各 15 条真实解析；百度新接口置顶条目无 `hotScore`（heat=0），UI 排序按名次补位且展示不伪造热度。

### v7.39 关键实现要点
- **快捷栏高度下限 40dp**：`AiFloatStyleActivity` 与 `SlotPanels` DIY 滑块下限 140→40；快捷区 `Math.max(40, keyboardHeightDp)` 与 `setMinimumHeight(40)`、`applyDiy()` 同步。
- **三个列表快捷键保浮层**：`KeyboardKeyBindings.BuiltinAction.isListAction()` 判定 `frozen_list/unfrozen_list/all_list`，`SlotPanels.runShortcutBinding` / `AppListPanel.executeBindingForShortcut` / `launchBinding` 跳过 `collapseFloat()`，`executeBuiltin` 传 `keepFloat=true`。
- **文件用其他应用打开**：`QuickSearchBridge.execute` 新增 `filechooser:`（`ACTION_VIEW` + `createChooser` + `FLAG_GRANT_READ_URI_PERMISSION`）；FILE 长按菜单加「在其他应用中打开」。
- **中文联系人名**：`QuickSearchSources.scoreChineseContactName()` 精确/前缀/包含/子序列/全字命中，中文放开单字门槛，英文与号码仍走上游 `FuzzyMatcher`。

### v7.38 关键实现要点
- **次级表单美化**：`SlotPanels.SearchPanel.styledFormDialog()` 统一深色圆角卡片 + 圆角输入框 + 胶囊按钮栏，覆盖书签/笔记/提醒/导入 HTML/触发词/别名 6 个弹窗，复用 `prepareInputDialog` 保持浮层层级。
- **中文数字提醒**：`QuickSearchReminders` 新增 `NUM` + `parseNumber()` + `cleanTitle()`，支持「十分钟后提醒我」「两小时后洗衣」「明天下午三点」「半小时 / 一刻钟」，12 例 JVM 实跑通过。
- **通知可见性**：`onListenerConnected()` 补录 `activeNotifications` + `bound` 标记；空输入建议区展示最近 3 条 NOTIF。
- **最佳匹配重塑**：取消默认「最佳匹配」重复卡，仅触发词命中出「快捷直达」并明示绑定目标。

### v7.37 关键修复要点
- **工具条两行真正显示**：`buildSuggestionsHeader()` 的 `bar` 从 `HORIZONTAL` 改 `VERTICAL`（此前两个 `MATCH_PARENT` 的 `line` 横向排列，第二行被挤出容器；也是 v7.33 起「＋书签那一行高度异常」的根源）。
- **HISTORY 行不再误弹失败**：`activateRow()` 改为 `if (!ok)` 才弹「无法打开」，成功时仅非 HISTORY 行记打开。
- **授权历史残留清理**：`QuickSearchHistory` 过滤 `notifperm` / `notifclear` 记录的读写。

### v7.36 关键修复要点
- **通知授权提示条移除**：`QuickSearchBridge.querySuggestions()` 不再生成 PERM 授权行；工具条第 4 项「通知授权」改「清通知史」；通知监听静默保留，不再因 ROM 的 `enabled_notification_listeners` 读数差异误报。
- **外部日志仅留崩溃/错误**：`ExternalLogger.log(tag, msg, force=false)` 新增级别过滤，普通诊断只走 logcat，仅崩溃/error/exception 类落盘；崩溃 handler 与 `flushCrash()` 用 `force=true` 强制落盘。

### v7.35 关键修复要点
- **无冒号动作被误拒**：`QuickSearchBridge.execute()` 原要求 `action.indexOf(':') > 0`，导致 `notifperm` / `notifclear` 在解析阶段就返回「动作格式无效」，v7.34 的四级回退从未执行；现允许无冒号独立动作直接进 `when`。
- **通知使用权判定**：`QuickSearchNotificationHistory.isEnabled()` 改 `Settings.Secure` + `Settings.Global` 双读取 + `ComponentName.unflattenFromString` 精确解析；PERM 行文案明确区分「通知使用权」与普通通知权限；`openSettings()` 全失败时记录首个异常到 `lastOpenError`。

### v7.34 关键修复要点
- **通知授权跳转**：`QuickSearchNotificationHistory.openSettings()` 四级回退（通知使用权 → 别名 Action → 应用通知设置 → 应用详情），新增 `lastOpenHint` / `lastOpenError`，`QuickSearchBridge.execute("notifperm")` 失败回写 `lastError`，工具条「通知授权」按钮给明确引导。
- **建议区工具条行高**：8 个按钮固定 `26dp` 高、`setSingleLine(true)`、`setIncludeFontPadding(false)`，两行 `line` 固定 `26dp` + `2dp` 间距，卡片上下 padding `5dp/5dp`。

### v7.33 关键实现要点
- **移植规模**：66 文件 / 10,512 行（上游 `com.tk.quicksearch` 1,116 文件 / 61,149 行 Kotlin）。
- **提醒**：`NaturalLanguageScheduleParser` / `ReminderNaturalLanguageParser` / `ReminderInfo` 原样移植 + `QuickSearchReminders.kt` 中文时间转换与 SP JSON + `QuickSearchReminderReceiver` AlarmManager 本地通知；中文上下午仅「下午/傍晚」+12（实跑修复）。
- **通知历史**：`QuickSearchNotifListener` + 300 条有界 SP 日志；工具条「通知授权」跳系统设置，用户授权后才能搜历史。
- **即时工具**：`CurrencyConversionIntentParser` / `WeatherIntentParser` + `QuickSearchToolsExtra.kt`（汇率 4h 缓存+断网基准回退、天气 Open-Meteo 10min 缓存、世界时钟 16 城市离线、颜色 HEX/RGB/HSL），全部 `copy:` 零 token。
- **别名/触发器/Top Matches/联系人动作**：`QuickSearchCustomization.kt` 前缀/后缀别名与触发词；`QuickSearchBridge.query()` 前置别名并置顶 `TOP` 最佳匹配；`QuickSearchSources.contactActions` 列已安装 WhatsApp/Telegram/Signal/Meet；`SlotPanels` 分区 15 类、长按菜单动态化并支持「设置触发词」、工具条两行 8 项。
- **未做（用户跳过的「可选」档）**：网页搜索建议、Screen Time、APK 文件图标。

### v7.32 关键实现要点
- **移植规模**：57 文件 / 8,607 行（原仓 1,112 文件 / 234,849 行，约 3.7%）。
- **31 引擎 alias**：上游 `SearchEngine` 全部 30 个有 URL 引擎 + 百度，`%s` 模板支持中间参数；多别名与中文别名按长度降序匹配；命中别名只返该引擎（score 9500），未命中返 Google/Bing/百度 3 个默认引擎。
- **本地笔记**：`QuickSearchNotes.kt` SharedPreferences JSON 替代 Room（100 条上限），标题/正文检索 + 命中行上下文预览；工具条「＋笔记」、点结果编辑、长按编辑/删除/复制正文；NOTE 分区入 `SECTION_KINDS`（现 12 类）。
- **中文匹配精度**：`FuzzyMatcher` 对汉字给 33–50 噪声分，笔记/书签/日历含 CJK 查询收紧为包含匹配，英文保留模糊容错。
- **应用图标修复**：`buildAppGrid` 原 `cell.addView(slot)` 默认 `MATCH_PARENT` 宽导致图标左对齐、与居中名字错位；改显式 `size×size` + 居中 + `FIT_CENTER`，图标 36→26dp、cell 78→64dp。

### v7.31 关键实现要点
- **移植规模**：56 文件 / 8,386 行（原仓 1,112 文件 / 234,849 行，约 3.6%）；上游纯逻辑 5 文件 235 行 + 自研轻量 3 模块。
- **日历**：`QuickSearchCalendar.kt` 用 `Instances.CONTENT_URI` 时间窗查询（今天前 1 天 ~ 未来 1 年，sortOrder 仅 `BEGIN ASC`，绝不带 LIMIT）、全天 UTC 午夜归一、去重、未来优先排序；Manifest 新增 `READ_CALENDAR`，无权限时建议区提供授权入口；`execute("calendar:<id>")` 直达日程。
- **书签**：移植 `BookmarkUrls` / `BookmarkHtmlParser` / `BookmarkHtmlWriter` / `BookmarkInfo`，`QuickSearchBookmarks.kt` 用 SharedPreferences JSON 替代 Room（200 条上限、URL 规范化、dedupeKey 去重、HTML 导入导出）；空输入工具条支持「＋书签 / 导入HTML / 导出HTML」，长按可删除。
- **搜索历史**：`QuickSearchHistory.kt` 复刻 15 条查询历史（去重前置）+ 30 条最近打开；回车提交记查询、点结果记最近打开、长按可单删、工具条可清空；点历史词回填输入框重新检索。
- **分区**：`SECTION_KINDS` 扩至 11 类（历史/工具/应用/快捷/设置/联系人/日历/书签/文件/网页/权限），默认全部折叠到设定条数。

### v7.30 关键实现要点
- **移植规模**：50 文件 / 7,660 行（原仓 `com.tk.quicksearch` 1,112 文件 / 234,849 行，约 3.3%）。
- **日期/时间 + 闹钟/计时器**：移植上游 `shared/time/RelativeTime.kt`、`LocalizedDurationUnits.kt`、`tools/dateCalculator/DateCalculatorUtils.kt`、`tools/setAlarm/SetAlarmHandler.kt`（剥离 reminder 重载）、`StartTimerHandler.kt` 共 5 文件 825 行；新增 `QuickSearchDateTimeTools.kt` 做中文表达转换、结果中文化与 24h 归一，接入 `QuickSearchBridge.query()` 的 TOOL 分区；`execute()` 新增 `alarm:`/`timer:` 走 `AlarmClock` intent（先 `collapseFloat()`）。TOOL 默认折叠上限改为 3。
- **刻意不移植**：`tools/quickAnswer` 的 LLM provider（额外模型请求，违反缓存红线与 DeepSeek 直连架构）、原仓设置页/widget/引导页（与 Lumetro DIY 体系重复）、Compose/Room。

### v7.29 关键实现要点
- **文件检索修复**：`ContentResolver.query` 的 `sortOrder` 严禁带 `LIMIT`（抛 `Invalid token LIMIT`）；`QuickSearchBridge.loadFileCandidates` 与 `QuickSearchSources.searchContacts` 均已移除，上限改在游标循环内控制。LIKE 输入转义 `%/_/\` + `ESCAPE '\'`；补 `RELATIVE_PATH` 列。`queryFiles` 对单字符（如 `1`）与仅 `ext:pdf` 走本地时间排序分支，绕过 Quick Search 原算法 `>=2` 字符门槛。
- **全局结果按类型分化**：`SlotPanels.SearchPanel` 应用 4 列真图标网格（`appIconCache`），工具粗体强调卡，文件扩展名色块，联系人首字母圆形头像，其余分区色块 + 右箭头；分组标题条 C_CARD，默认折叠到默认条数（工具2/应用8/快捷3/设置3/联系人3/文件6/网页2），点击标题或「展开更多/收起」切换；点击/长按抽 `activateRow` / `onRowLongClick` 共用。

### v7.27–v7.28 关键实现要点
- **tab 指示块**：v7.27 的 `LayerDrawable` 第二层会铺满底色导致背景被字体色污染，v7.28 恢复纯色 `activeBg`；保留 `PREF_SEARCH_TAB` 持久化 + `restoreTab()` 在 `summonFloat`/`ensureAiFloatShown`/`gotoSlot` 同步复位；非快捷 tab 空白/滑动不清空输入与结果；结果点击/拨号/短信执行前先 `collapseFloat()`；快捷方式 `shortcut:pkg/id` 三级回退；`QuickSearchBridge.getLastError()` 给出精确失败提示。
- **v7.28 文件独立 tab + 折叠 + 中文工具**：`queryFiles()` 拆出文件检索并接入 `onTab(2)`；结果按 Quick Search 分区顺序（即时工具/应用/快捷/设置/联系人/文件/网页）默认显示前 N 条 + 「展开更多/收起」；`zhMathToAscii` / `zhUnitQueryToEnglish` / `localizeUnitResult` 支持中文算式与中文单位换算，工具行点击复制。

### v7.25–v7.26 关键实现要点
- **Quick Search「全局」tab**：`com.tk.quicksearch` 下移植 41 文件 / 5,876 行 MIT 核心算法（模糊匹配、应用缩写/首字母/容错、文件类型与排序、设备设置搜索与策略、计算器、单位换算），无 Compose/Room 依赖；`QuickSearchBridge.kt` 汇总 + `QuickSearchSources.kt` 本地数据源；`SlotPanels.SearchPanel.onTab(1)` 复用 `chatWrap` 显示结果，120ms 防抖，弹窗走 `showMenuDialog`，未动 `aiFloatLp`。数据源：应用、快捷方式、36 项系统设置、联系人（`READ_CONTACTS`）、文件（MediaStore）、计算器/换算、5 引擎 alias。后续扩日历/笔记/书签/提醒/工具可直接沿用此桥接模式。

### v7.23 关键实现要点
- **两槽各自侧边栏背景 DIY**：`chat.html` / `normal.html` 侧边栏「设置 → 本槽背景」独立颜色 + 不透明度，localStorage `cx.slotBg.chat` / `cx.slotBg.normal`，前端 `<style id="cx-slot-bg">` 单层背景；原生 `NativeBridge.setSlotWebBg` 同步，槽 1/3 有独立设置时原生不再注入 `lumetro-panel-alpha` 且 `consoleRootView` 让出，仅当前 `slotContainers[activeSlot]` 提供单层背景；点「跟随全局」回退 v7.22 逻辑。

### v7.20 关键实现要点
- **输入类浮层弹窗**：`WebConsoleActivity.prepareInputDialog` 用 `TYPE_APPLICATION_ATTACHED_DIALOG`(1003) + `aiFloatRoot.getWindowToken()`，替代 `prepareFloatDialog` 的 2038 + `token=null`；含 EditText 的 Dialog 必须走该入口，否则点输入法唤起 IME 时窗口失焦被 dismiss。`ShortcutBindingEditor.MenuAlphaBuilder` 已全量切换。
- **列表快捷纯工作台**：`AppListPanel.executeBuiltin` 的 `FROZEN_LIST/UNFROZEN_LIST/ALL_LIST` 直接 `WorkbenchManager.showAppsList(keepFloat=true, filterOverride=filter)`；`WorkbenchOverlay.showAppsList` 的 `listShortcut` 分支只刷底部图标并 return，**绝不显示全屏旧九键图层**（`showPreCreatedAppList`/`showAppsListFallback` 会 addView 全屏 `TYPE_ACCESSIBILITY_OVERLAY`，dimAlpha=0 时全透明且拦截触摸）。已不再使用 `pending_filter` 传递。

### v7.19 关键实现要点（便于后续接手）
- **提示通道**：全部 `Toast.makeText` 已替换为 `utils/FloatToast.show`；浮层显示时提示 View 加进 `aiFloatRoot` 顶层（不新增窗口，不触发窗口差集让出），否则回退系统 Toast。新增提示入口直接用 `FloatToast.show`。
- **列表快捷不收浮层**：`executeBuiltin` 的 `FROZEN_LIST/UNFROZEN_LIST/ALL_LIST` → `WorkbenchManager.showAppsList(keepFloat=true)`；`WorkbenchOverlay.showAppsList(keepFloat, filterOverride)` 消费 `pending_filter`、跳过 portraitAiMode 的 startActivity，按 `FreezeManager.isFrozen` 过滤刷到工作台图标列表；`showPreCreatedAppList`/`showAppsListFallback` 在 `preCreatedAppListPanel.refresh()` 后重施过滤。
- **DIY 外观**：`WorkbenchStyle` 新增底部槽栏 11 项与 `sendBtnShape`；`StyleImageStore.SLOT_BAR`；`WebConsoleActivity.applySlotBarAppearance()` 由 `applyRootCorners`/`applyFloatAppearance` 调用，`scaleNativeBgTree` 跳过 slotBar 子树；`SlotPanels.buildDiyPanel` 与 `AiFloatStyleActivity` 双入口同步；调色板为 `SlotPanels.showDiyColorPicker`（25 色块 + HSV 条，保留原 alpha）。
- **构建环境**：需 `ANDROID_HOME=/opt/android-sdk`、`KEYSTORE_FILE=/root/.android/debug.keystore` 等（见 §5），且管道尾部 `tail` 要配合 `set -o pipefail` 否则失败会被掩盖。

**交付规范（用户长期硬性要求）**：构建 → 只留最新裸 APK → 更新 WORKLOG → 核对 `codexd.py` MD5 `a5680a0d` + 签名 `6cf443dc` → 推分享卡 → 文件卡片兜底。**裸 APK 直推，不压缩、不分卷**（旧文档"≤20MB 分卷"已作废）。分享卡工具 = `mcp__workbuddy_device__mobile_share_files`，`files:[{name,uri,source:"local"}]`（详见 §11）。

### 🔴 首要红线：缓存命中率

**任何改动不得抬高 token 成本 / 破坏 DeepSeek 前缀缓存**，除非用户明确授权"彻底修"并接受一次性 cache miss 重算基线。`codexd.py` 的 5 块 Python 符号与 system 前缀逐字节不可动（整体 MD5 恒为 `a5680a0d...`）。**浮层/原生 UI 改动属零 cache miss 安全区**。

---

## 1. 近期演进速览 v6.85 → v7.01（详细见 WORKLOG.md）

| 版本 | vc | 内容 |
|---|---|---|
| v6.85–v6.86 | 215–? | 主界面窗口悬浮化：搜索/对话/模式三槽整体悬浮 |
| v6.87 | ? | 恢复空白主页 + 主界面改由工作台呼出 |
| v6.88–v6.92 | ? | 透明度/窗外暗度多轮试错（自绘暗层→独立浮层→透壁纸），均被否定 |
| **v6.93** | ? | **架构级：AI 对话改成真·系统浮层**，覆盖前台应用（方向正确，沿用至今） |
| v6.94 | ? | 收浮层不连带隐藏设置界面（collapse 只 removeView，不 moveTaskToBack） |
| v6.95 | ? | 删"主界面悬浮模式"有害开关 + 无权限回退 + 键盘避让初修 |
| v6.96–v6.97 | ? | 上滑/搜索键只呼出浮层不回主页；浮层脱离 task，呼出保持前台应用 |
| v6.98 | ? | 键盘高度改反射读 + 窗外恒定收起（ affordance 关不掉）；窗口 ADJUST_NOTHING |
| v6.99 | 237 | 键盘高度重算 + **底边上抬**（顶边固定）/ Home 回空白主页 / 窗外操作收浮层 / 搜索复位对焦 |
| v7.00 | 238 | 反射优先算键盘 + 搜索复位强制聚焦重试 + 返回/音量/HOME/电源/锁屏/关机统一收浮层 |
| **v7.01** | **239** | **键盘高度根治：原生 `WindowInsets.Type.ime()` 直接读**（当前版） |

> 版本号位置：`app/build.gradle.kts` 第 38–39 行。每次改动 +1 并取语义后缀。

---

## 2. 浮层架构（当前核心，务必理解）

### 2.1 真系统浮层
- `WebConsoleActivity.setupAiFloat(View ui)` 返回 boolean：有 `SYSTEM_ALERT_WINDOW` 权限时用 `WindowManager.addView()` + `TYPE_APPLICATION_OVERLAY` + `FLAG_NOT_TOUCH_MODAL|FLAG_WATCH_OUTSIDE_TOUCH` 显示真浮层；无权限回退 `setContentView(ui)`。
- 浮层语义：**覆盖前台应用上方**，窗外透明显示前台应用内容；点窗外/系统操作只隐藏浮层，不隐藏启动器设置等下方界面。
- 静态桥接（全局可调用）：`sInstance`、`summonFloat(slot)`（就地 `ensureAiFloatShown()+switchSlot()`，不启动 Activity、不碰 task）、`collapseFloat()`、`isFloatShown()`。

### 2.2 呼出与收起（v7.02 键位映射）
- **搜索键 / 单纯上滑（phase1）**：统一走 `WorkbenchOverlay.toggleSearchFloat()`——
  - 浮层不存在 → `resetToLocalSearch()`：优先 `WebConsoleActivity.summonFloat(0)`（就地重挂 + 槽0 `clearInput()` + 带重试 `focusAndForceImeFloat()` 聚焦弹键盘），无实例才冷启动 `startActivity(EXTRA_GOTO_SLOT=0)`（同样复位+强制聚焦）；异常**不回主页**。
  - 浮层已存在 → `hideFloatForOutsideAction()` 即 `collapseFloat()` 隐藏悬浮窗。
- **上滑不松手接下滑（phase2）**：= HOME 键，`performHome()` → `GLOBAL_ACTION_HOME` 回只有壁纸和手势区的空白主页，先收浮层。
- **收起**：返回/音量/HOME/电源键、锁屏、关机广播、点窗外、启动应用/快捷/任务流/翻页/最近任务/应用列表/添加移除模式（`hideFloatForOutsideAction()` / `launchBinding()` 开头调 collapseFloat）统一 `collapseFloat()`；**音量键不消费，保留音量调节**。原则：任何非必需在悬浮窗内完成的动作都自动隐藏悬浮窗。
- **返回键三层保障（v7.03）**：浮层是独立 `TYPE_APPLICATION_OVERLAY` 窗口，返回键不进 Activity。`aiFloatRoot.dispatchKeyEvent` 在 ACTION_DOWN 直接 `collapseAiFloat()` 并消费；`onBackPressed()` 顶部 `if (aiFloatShown)` 抢在 `showingConsole`/`web.canGoBack()` 前；`SidebarAccessibilityService.onKeyEvent` 对 BACK 的 DOWN/UP 均消费；`collapseAiFloat()` 在 removeView 前主动 `hideSoftInputFromWindow` 收键盘。
- **API 配置安全键盘粘贴（v7.03）**：前端 `gKey` 等 `type=password` 会让 WebView 上报 `TYPE_TEXT_VARIATION_WEB_PASSWORD` → 输入法切安全键盘并禁剪贴板。`PasteFriendlyWebView.onCreateInputConnection` 把 password 变体改成 `TYPE_TEXT_VARIATION_NORMAL`，输入框仍圆点掩码不回显；不改 HTML / 后端红线。
- **层级让出（v7.07，取代 v7.05 的事件包名判断）**：`TYPE_APPLICATION_OVERLAY`(2038) 高于 IME(2011) 与所有应用弹窗。v7.05 按 `AccessibilityEvent.packageName` 漏判（AI 窗内触发的弹窗/粘贴栏不报非本包新窗口）。现改为 `SidebarAccessibilityService.snapshotWindowsForFloatYield()` 在 AI 浮层 addView 后拍下 `windows` ID 基线，120ms 差集扫描 `maybeYieldFloatForNewWindows()`：出现基线外的新窗口（外部应用、Dialog/Popup、新浮窗、系统弹窗，**含本包的启动器设置 Activity 与二次确认 Dialog**）即 `collapseFloat()`；排除键盘本体(`TYPE_INPUT_METHOD`)、输入法包名窗口（收起会关掉输入框）、呼出后 1s 内本包窗口（避免 addView 未同步时自收）与当前前台应用主窗口、常驻系统栏；判定明细写 `ExternalLogger` tag `FloatYield`（自包窗口标 `SELF=`）。**v7.10 修正"让出过头"**：浮层内长按菜单/文本选择/上下文菜单是挂在 AI 浮层窗口上的子窗口（PANEL 1000 / SUB_PANEL 1002 / ABOVE_SUB_PANEL 1009），z-order 本就在浮层之上、不存在层级不够；旧逻辑把它们当新窗口收浮层导致菜单随父窗一起销毁。现加附属菜单白名单 `isFloatAttachedMenu()`：① `w.parent?.id == findAiFloatWindowId()`；② 本包 <55% 屏的 PANEL/SUB_PANEL/ABOVE_SUB_PANEL；③ 紧随浮层内触摸（`lastFloatTouchAt()`）1.5s 出现的本包 <40% 屏 2038 小浮窗；命中则纳基线、`FloatYield keep=[...]` 记日志、3s 内 `isFloatAttachedMenuActive()` 为真并豁免返回键（`dispatchKeyEvent`/`onBackPressed`/`onKeyEvent`）与点窗外收起。**不**放行 `TYPE_APPLICATION`（启动器设置）与 `ATTACHED_DIALOG`（二次确认弹窗），保住 v7.07。`PhoneControl.execute()` 仅对 `openapp`/`chat`/`appsearch` 动作前主动 `collapseFloatIfShown()`。**v7.12 修订**：浮层内菜单/弹窗不再收浮层，改为 `prepareFloatDialog`/`showFloatingDialog` 提升自身窗口到 `TYPE_APPLICATION_OVERLAY`(2038)，`maybeYieldFloatForNewWindows()` 仅对外部新窗口让出。**v7.13 再修订**：本包 `TYPE_APPLICATION`(1) 且面积 >55% 屏、非 `WebConsoleActivity` 的窗口（启动器设置及子设置页）由 `isSelfSettingsActivity()` 判为需让出（写 `FloatYield SETTINGS=...`），入口（`WebConsoleActivity.openLauncherSettings`、`WorkbenchOverlay.onShowSettings`、`NativeAiChatWindow.hideAllOverlays`）同时主动 `collapseFloat()`；2038 浮层菜单/弹窗仍不收。次级图层透明度：`ai_panel_menu_alpha`（「窗内次级菜单透明度」）现同时控制原生汉堡抽屉（`SlotPanels.SearchPanel.setMenuAlpha`，tag `lumetro_menu_layer`）、原生控制台（`WebConsoleActivity.applyNativeMenuAlpha` + `nativeMenuOrigColors` 缓存）、WebView `#sider`/`.drawerMask`/模态层与原生 AlertDialog；主底板 `app_list_panel_alpha` 控制其余区域，`scaleNativeBgTree` 跳过次级图层防叠乘。**v7.14**：① `applyRootCorners` AI 窗底板改套用 `WorkbenchStyle.keyboardPanelColor` / `keyboardPanelAlpha` 与 `StyleImageStore.background(KEYBOARD_PANEL)`，设置页「AI 窗」更名回「九键面板」并新增「九键面板外观」入口；② 原生控制台背景用 `menuAlpha * aiPanelAlpha` 组合系数、`showConsole()` 每次刷新，新增 `applyConsoleAlphaFromPrefs()` 覆盖从设置页进入的全屏 Activity 控制台；③ `WorkbenchOverlay` 左右翻页不再收浮层（T9 映射选应用）；④ `ShortcutBindingEditor` 修复 ListView 零高度与二级弹窗同 type 2038 z-order 时序（`afterParentDismiss` 90ms），`MenuAlphaBuilder` 覆写 `create()` 提前提升；⑤ 新增 12 个 `BuiltinAction`（已冻结/未冻结/全部列表、节能/锁定模式、7 项系统设置），统一由 `AppListPanel.executeBuiltin()` 执行，列表过滤走 `ninekey_special/pending_filter` 并在 `createView()` 消费，锁定模式由 `hideAppsList()` 拦截。**v7.15 纠偏（用户指出 v7.14 四项未达成）**：① 控制台/汉堡透明度真正根因是 `applyNativePanelAlpha`/`applyNativeMenuAlpha` 每次 `clear()` 原始色缓存导致反复叠乘，改为缓存不清除的幂等缩放；底板与 WebView CSS 统一 `eff = 窗口透明度 × 九键面板不透明度` + `keyboardPanelColor` 底色（不再写死白/黑），次级图层 `menuAlpha × 窗口透明度`；② 不新增设置项，直接复用既有「窗口透明度 / 窗内次级菜单透明度 / 九键面板背景虚化」与「键盘与工作台外观」；③ `ShortcutBindingEditor.MenuAlphaBuilder.create()` 显式 `TYPE_APPLICATION_OVERLAY` + `lp.token = null`，`pickApp()` 容器 70% / ListView 55% 屏高 + `window.setLayout(94%,82%)`，让绑定应用列表真正可见；④ 按 GitHub 历史（`48871b4` 等）还原老版九键语义：短按已冻结/未冻结/全部列表走 `pending_filter`；长按已冻结=一键冻结 `performOneKeyFreeze`、控制/省电=省电暗幕 `showDimOverlay`、隐藏/锁定=隐藏面板+`LockOverlay`；「⚡ 绑定快捷方式」还原 10 项预设 Intent；移除 v7.14 臆造的 7 个系统设置常量与 reduceEffects/lock_mode 开关。**v7.16（用户要求移除多余类空白主页 + 快捷栏改九键）**：① `WebConsoleActivity` 浮层模式空壳 Activity 加透明背景 + `FLAG_NOT_TOUCHABLE` + `dimAmount=0`，新增 `onResume`/`onNewIntent` 的 `enterFloatMode()`，使 singleTask 实例被显式 MAIN intent/最近任务/设置页返回带回前台时立即退后台，只留 2038 浮层，不再出现「和空白主页一样却吃掉主页手势」的多余页面；② `WorkbenchStyle.shortcutKeySizeDp`（36–96dp，默认 48）+ `KeyboardStyleActivity`「快捷栏键位尺寸」滑块；③ `SlotPanels.SearchPanel.renderShortcuts()` 由列表改 `KeycapGridLayout` 九键键帽网格（正方形键帽按宽度自动换行、居中、键位数不限可滚动，底板/键帽/键间距/键盘高度/文字色全部复用 `WorkbenchStyle` 与 `StyleImageStore`；无搜索/排序/过滤，数字键 0→9 + 自由快捷顺序；点按触发、长按弹菜单、末端「＋」键帽直达新增页）；④ `ShortcutBindingEditor` 更名「快捷栏 · 新增与管理」并包进 ScrollView + 94%×86% 窗口。**v7.17（设置迁移 + 快捷栏键位宽高）**：① `WorkbenchSettingsActivity` 主页「九键面板」→「AI悬浮窗」，「子设置」的「键盘与工作台外观」→「工作台外观」，仅保留「工作台」「全局」两组；② 原「九键面板/AI 栏」迁出到 AI 窗汉堡侧边栏 → 新增 `AiFloatStyleActivity`（Manifest 已声明，否则 R8 裁掉 Activity 方法），按「快捷栏（原九键面板）/ 上方对话框（原 AI 栏）」映射，入口经 `EXTRA_SECTION` 自动滚动分组；③ `WorkbenchStyle.shortcutKeyWidthDp`/`shortcutKeyHeightDp`（32–120dp，兼容旧 `shortcutKeySizeDp`）与 `KeycapGridLayout` 宽高独立布局；④ `SlotPanels.applyAppearance()` 将 `aiBarVisible`/`aiBarColor`/`aiBarTextColor`/`AI_BAR` 实时作用于上方对话区，隐藏时快捷栏撑满；`WebConsoleActivity.refreshFloatAppearance()` 供设置改动即时刷新。
- **键盘避让（v7.07 回退 v7.06，恢复 v7.01/v7.05 已验证方案）**：⚠️ **绝不要用 `aiFloatLp.y/height` + `updateViewLayout` 做避让**，v7.04/v7.06 实证国产 ROM 会把整个浮层重算下移。现 `aiFloatLp` 全屏 `MATCH_PARENT` 恒定（`TOP|START`, x=0 y=0, `ADJUST_NOTHING`），不加探针窗口；`applyFloatingWindow` 给 `aiFloatPanel` 设 `BOTTOM|CENTER_HORIZONTAL` + `bottomMargin=dp(vOffset)`；`applyKeyboardLift` 只改 `aiFloatPanel.height` 缩短 / `bottomMargin` 加大（顶边固定、底边上抬）；`installImeInsetsListener` 与 visibleFrame 轮询都装在 `aiFloatRoot`；窗外点击由 `aiFloatRoot.setOnTouchListener` 几何判定。日志 `AiFloat: ime insets=` / `lift kb= h= bottom=`。
- **底板透明化 + 背景虚化（v7.08 → v7.09 修正）**：「窗口透明度」滑块从 `aiFloatPanel.setAlpha` 改为只调背景 alpha 通道，文字/图标前景全程不透明。
  - v7.08：`applyRootCorners` 把底板 `GradientDrawable` 与 `slotBar` 颜色 alpha 化、`content`/`stage` 设 `TRANSPARENT`；`applyWebPanelAlpha` 给 WebView 注入 `<style id="lumetro-panel-alpha">`，`onPageFinished` 补注入；新增 `aiPanelBackgroundBlur` 开关与独立模糊窗 `aiBlurView`。
  - **v7.09 根因修复**：① v7.08 漏掉全部原生 UI（槽0 搜索 `C_BG/C_CARD/C_ELEVATED`、槽2 任务 `0xFF121214`、抽屉、任务卡等均为硬编码不透明色），新增 `applyNativePanelAlpha(alpha)` 递归遍历 `consoleRootView` 视图树，按 Drawable 对象缓存原色并缩放所有 `ColorDrawable`/`GradientDrawable` 的 background alpha 通道（跳过已单独处理的 `slotBar`，不动 textColor/前景），并装 `OnHierarchyChangeListener` 让动态新增原生子视图自动套用；`SlotPanels.SearchPanel.setPanelAlpha` 改为只存值避免二次缩放；`applyWebPanelAlpha` 同时 alpha 化 `--sider-fill/--layer2/--layer3/--input/--code-bg`。② v7.08 模糊窗 `Color.TRANSPARENT` + `PixelFormat.TRANSPARENT` 违反 AOSP「模糊绘制在窗口 Surface 之下，窗口必须半透明」要求；改为 `PixelFormat.TRANSLUCENT` + 面板同圆角半透明 `GradientDrawable` 底板（`0x28 * alpha` 暗底）、半径 72，用 `aiWm.isCrossWindowBlurEnabled()` 与 `addCrossWindowBlurEnabledListener` 检测/跟随系统模糊开关，不支持时提示一次并仅应用透明；仍**绝不动 `aiFloatLp`**，保住键盘回避。
- **主页手势（v7.04）**：`MainActivity.onTouchEvent` ACTION_DOWN 返回 true（rootLayout 保持非 clickable 让事件冒泡到 Activity）；上滑 = `summonFloat(0)` 呼出 AI 窗复位搜索页；下滑 = `collapseFloatIfShown()` + `GLOBAL_ACTION_NOTIFICATIONS` 下拉信息栏。
- **HOME**：`MainActivity` 保持 `CATEGORY_HOME` + `homeToAi=false` 的纯壁纸空白桌面；`onNewIntent` HOME 分支只 `collapseFloat()`，不呼出浮层。

### 2.3 键盘避让（v7.01 根治版）
- 浮层 root 装原生 `setOnApplyWindowInsetsListener`，读 `WindowInsets.Type.ime().bottom`（API 30+）= 含工具栏的真实键盘高度；官方 API，不依赖反射/差值；装完 `requestApplyInsets()` 让已弹键盘立刻被读到。
- `updateKeyboardLift()`：insets(主)/反射/visibleFrame 差值三来源取最大，45% 屏高上限 clamp、10% 下限滤抖。
- **底边上抬**（不是整体上移）：`lift = max(0, kb - aiPanelBaseBottom)`；`pp.height = baseHeight - lift`，`pp.bottomMargin = baseBottom + lift` → 顶边固定、底边抬到键盘之上。
- `collapseAiFloat()` 收起时清 `aiKeyboardHeight/aiVisibleBaseH/aiImeInsetsHeight/aiVisibleDiff` 并复位面板高度。
- **若 vivo 不给浮层分发 IME insets**：抓日志 `AiFloat` 标签的 `ime insets=` 值，若为 0 需改走反射/Activity 探针，以日志为准再定。

---

## 3. 四槽架构（理解缓存的前提）

AI WebView 按用途分槽隔离以省 token。**可见槽只有 {0,1,3}**：

| 槽 | 用途 | 特征 |
|---|---|---|
| 槽0 | 本地搜索 | 纯原生面板，无 WebView / 无会话 / 零 token |
| 槽1 | AI 对话（chat.html） | 新建独立会话发送；Web 端有全局桥 `window.__cxAIBtnSend(text)` |
| 槽2 | 手机控制（device） | **隐藏桥接载体**，SSE/紧急刹车/历史面板仍走它，按钮已隐藏 |
| 槽3 | 模式（normal.html / custom） | 完整 Web，名字可长按重命名 |

- 手机控制链路：`send() → /api/chat → _run_device() → DEVICE_Q → DevicePump → DeviceBridge → PhoneControl.execute() → _vision_agent_loop()`（视觉闭环用 append-only 消息历史保证"屏幕记忆"连续并命中前缀缓存）。
- **AI 按钮新会话**（v6.84 根治）：IIFE 闭包导致普通函数全局不可见 → 用 `window.__cxAIBtnSend`，内部 `await newSession()` → 填 prompt → `await send()`。本地搜索"➤ AI"必须真新建会话并发送。

---

## 4. 缓存红线（最高优先级）

DeepSeek 前缀缓存只命中**从开头连续逐字节稳定**的前缀。动态屏幕数据每轮变化，必须放 append-only 的新 user 段，不能混进 system 前缀。

### 5 块 Python 符号红线（`codexd.py`，AST 行切片 + md5[:8]，2026-12-30 对齐 v8.41/v8.42）

| 符号 | 当前哈希 |
|---|---|
| `CTX_CONTRACT` | `b015910e` |
| `DEVICE_ACTIONS` | `b0b4608f` |
| `device_validate` | `c1b117e9` |
| `AGENT_ACTIONS` | `00e19164` |
| `AGENT_DECIDE_PROMPT` | `add62c4f` |

### 2 份 HTML 前端红线（MD5 全量）

| 文件 | 当前 MD5 |
|---|---|
| `ui/index.html` | `5c02b9015db5e622f9a0fa29aae9084c` |
| `ui/chat.html` | `bf8834ded8bb24136c8e819fae650468` |

> 真正的缓存红线是上述 **5 块符号 + 2 份 HTML 逐字节不变**，以及 append-only 历史奇偶稳定。`codexd.py` 运行态代码（脱敏正则、并发上限、本地策略）可修改，整体 MD5 必然变化，但不得触碰 5 块符号与 system 前缀。CI 门禁：`python3 tools/verify_redline.py`。

校验脚本（每次改后端后必跑，或直接用 `tools/verify_redline.py`）：
```python
import ast, hashlib
p = "app/src/main/assets/payload/codexweb/codexd.py"
src = open(p, encoding="utf-8").read(); tree = ast.parse(src); lines = src.splitlines(keepends=True)
targets = ["CTX_CONTRACT","DEVICE_ACTIONS","device_validate","AGENT_ACTIONS","AGENT_DECIDE_PROMPT"]
found = {}
for node in ast.walk(tree):
    if isinstance(node, ast.Assign):
        for t in node.targets:
            if isinstance(t, ast.Name) and t.id in targets:
                found[t.id] = hashlib.md5("".join(lines[node.lineno-1:node.end_lineno]).encode()).hexdigest()[:8]
    elif isinstance(node, ast.FunctionDef) and node.name in targets:
        found[node.name] = hashlib.md5("".join(lines[node.lineno-1:node.end_lineno]).encode()).hexdigest()[:8]
print(found); print("整体:", hashlib.md5(open(p,'rb').read()).hexdigest())
```

- 改动原则：改 user 段尾部、本地判定逻辑、原生 UI（含浮层）→ 零 cache miss；改 system 前缀 / prompt / 5 块红线 → **必须先问用户**。

---

## 5. 构建流程（照抄即可，含所有坑）

```bash
cd /workspace/LumetroLauncher3
# 坑1：init.gradle 与 FAIL_ON_PROJECT_REPOS 冲突，构建时临时移走，trap 恢复
mv /root/.gradle/init.gradle /root/.gradle/init.gradle.bak 2>/dev/null || true
trap 'mv /root/.gradle/init.gradle.bak /root/.gradle/init.gradle 2>/dev/null || true' EXIT
# 坑2：签名为 debug.keystore 转 PKCS12，别名/密码固定
export KEYSTORE_FILE=/root/.android/debug.keystore
export KEYSTORE_PASSWORD=android
export KEY_ALIAS=androiddebugkey
export KEY_PASSWORD=android
./gradlew :app:assembleRelease --no-daemon
```

- 产物：`app/build/outputs/apk/release/app-release.apk`（约 198MB，因 `rootfs.gztar` 包内 STORED 不压缩）。
- 环境：JDK 17 + Android SDK 34 / build-tools 34.0.0 / NDK 27.0.12077973 / cmake 3.22.1（沙箱已装好）。HTTPS 握手失败用 `GRADLE_USER_HOME=/tmp/gradle-user-home` + 腾讯镜像。
- 校验版本：`aapt2 dump badging <apk> | grep versionCode`（aapt/keytool 对 v2 签名不适用）。
- 校验签名：`apksigner verify --print-certs <apk>`，SHA-256 前缀须为 `6cf443dc`，否则覆盖安装冲突。
- 改完拷到 `/workspace/Lumetro-v<版本>.apk` 再推分享卡。

---

## 6. 关键文件地图

| 文件 | 职责 |
|---|---|
| `app/src/main/assets/payload/codexweb/codexd.py` | 后端主副本，主编排 + 视觉闭环；**红线集中地** |
| `app/src/main/assets/payload/codexweb/ui/{chat,index,normal,device}.html` | 前端；`chat.html` 含 `__cxAIBtnSend` 桥；改动需同步 |
| `app/src/main/java/ru/queuejw/lumetro/web/WebConsoleActivity.java` | **浮层核心**：setupAiFloat/summonFloat/collapseFloat/键盘避让/JS 桥/四槽 |
| `app/src/main/java/ru/queuejw/lumetro/main/MainActivity.kt` | HOME 宿主，空白壁纸桌面，onNewIntent collapseFloat |
| `app/src/main/java/ru/queuejw/lumetro/components/freeform/WorkbenchOverlay.kt` | 工作台覆盖层，上滑呼出浮层、窗外操作收浮层 |
| `app/src/main/java/ru/queuejw/lumetro/components/core/sidebar/AppListPanel.kt` | 侧栏启动应用/快捷/任务，launchBinding 收浮层 |
| `app/src/main/java/ru/queuejw/lumetro/components/core/sidebar/SidebarAccessibilityService.kt` | 无障碍收系统键（返回/音量/HOME/电源/锁屏/关机） |
| `app/src/main/res/xml/accessibility_service_config.xml` | `flagRequestFilterKeyEvents` |
| `app/src/main/java/ru/queuejw/lumetro/web/SlotPanels.java` | 原生槽面板（搜索/任务） |
| `app/src/main/java/ru/queuejw/lumetro/ai/PhoneControl.kt` | 手机控制执行 |
| `app/build.gradle.kts` | 版本号/签名 |
| `WORKLOG.md` | **逐版本完整记录**，诊断前先读相关版本段 |

---

## 7. 用户协作习惯（务必遵守）

- 指令简短直接，默认你已理解上下文并直接执行。
- **术语要对齐**：曾纠正 cheap / dog hole / white frame / "从二轮开始"等理解偏差。不确定就先复述确认。
- **每轮改动都要产出可安装 APK**：构建 → 清理旧包（只留最新）→ 写 WORKLOG → 推分享卡 → 核对 MD5/签名。
- 要求**用代码和真实数据验证结论**，不接受凭空推测（反馈包上传 `/root/uploads/`，用 grep/sed 分段读，看 `命中率=`、`决策失败`、`【往返】` 等，别猜网络故障）。
- 缓存命中率是首要红线，拒绝任何抬高 token 成本的改动。

---

## 8. v7.08 待实机验收（用户正在做）

> 装 **v7.08**：与 v7.02–v7.07 同签名（`d1bb29c2`）可直接覆盖；从 v7.01 及更早升级需先卸载旧版。

0. 启动器设置把「窗口透明度」拖到 30%~60% → 底板透出下方内容，但所有文字/图标仍清晰不透明；打开「AI 窗背景虚化」→ 面板背后内容虚化、面板外清晰、AI 窗文字不被糊；键盘弹出时顶边不动、底边上抬且模糊区域同步。

1. 键盘弹出时面板顶边不动、底边上抬到键盘之上（不再下移）：`AiFloat` 日志 `ime insets=` 与 `lift kb= h= bottom=` 应为 `h` 缩短、`bottom` 等量加大。
2. 呼出 AI 窗后打开「启动器设置」或触发「二次确认弹窗」→ AI 窗立即收起、内容完整可见；`Download/Lumetro/lumetro_debug.log` 中 `FloatYield` 行应见 `new=[SELF=... type=... pkg=...] -> collapseFloat`。若某类浮窗仍被遮挡，把该行与浮窗名称反馈以精确调整规则。
3. 呼出后 1s 内浮层不自收；弹键盘本体不误收浮层；点面板外仍收起。
4. 手机控制任务识屏类指令时浮层不提前消失；`openapp`/`chat`/`appsearch` 拉起新应用前浮层先收起。
5. 主页空白区上滑 → 呼出 AI 窗复位搜索页；下滑 → 拉出下拉通知栏；浮层在时按返回键 → 一次收起浮层（含键盘）。
6. 无浮层时点搜索键 / 单纯上滑（phase1）→ 呼出 AI 窗复位搜索页+聚焦弹键盘；再点/再上滑 → 隐藏；上滑不松手接下滑（phase2）→ 回空白主页。

---

## 9. GitHub 仓库信息

- 远端：`https://github.com/oldhoho/LumetroLauncher3.git`（注意 oldhoho；README 里旧 queuejw 是移植来源）。
- token（skill 脚本，禁止明文）：`source /root/.codebuddy/skills/github-connector/scripts/get_token.sh github`，然后 `git push https://oauth2:${GITHUB_TOKEN}@github.com/oldhoho/LumetroLauncher3.git`。
- **推送状态（2026-12-23 16:49）**：✅ 已推到 `02d0418`（`72b8bc3..02d0418`，含 v7.25–v7.31 共 11 提交：Quick Search 核心算法、本地数据源、文件检索修复与网格布局、日期/闹钟工具、日历/书签/历史）；经典 PAT 经 `GIT_CONFIG_COUNT` 环境变量临时传入 `http.extraheader`，不落 `.git/config`。
- 历史推送：`c4557d2` = v7.02–v7.23（2026-12-23 08:26，后由 `98e48d1` 回退 v7.24 Pinpoint 并延续到 `72b8bc3`）。
- 历史推送：`61911a9` = v6.85–v7.01（`1dfbc51`）；`ce7d9ce` = v6.59–v6.84 + README 重制；`4dc6c14` = v6.10–v6.19。
- 备注：agent-gateway 的 OAuth token（`ghu_`）对 git receive-pack 与 LFS 上传均 403，须用有 repo 写权限的经典 PAT（`ghp_`，临时通过 `git -c http.extraheader` 传入，不写入配置）；克隆用默认 OAuth token（读权限够）。推送前务必核对 `codexd.py` MD5 `a5680a0d` 未变。

---

## 10. 分享卡工具（开新会话常见坑）

- **工具名**：`mcp__workbuddy_device__mobile_share_files`（会话启动时动态注入的主工具，非 deferred；`ToolSearch` 可能搜不到，但主工具列表里有——能直接调就直接调）。
- **参数**（不是 `paths`，是 `files` 数组）：
  ```
  files: [{ name:"<apk名>.apk", uri:"/workspace/<apk名>.apk", source:"local" }]
  title: "<标题>"
  text:  "<文案>"
  ```
- **成功返回**：`shared to user-selected app`。
- **兜底**：分享卡失败（198MB 大文件系统分享面板偶发超时）时用文件卡片交付同一 APK（`present_files`）。
- **握手失败排查**：该工具由宿主会话启动时注入，compact 后尤其易丢。判据：`tools/list` 发出后 `-32001 Request timed out` = 工具不可用（与工具名/参数无关）。沙箱内修不了，须客户端侧重连设备/重启客户端后开新会话让宿主重做握手。
- **快速自检**：让我"试着推一下分享卡"，真调一次——返回 `shared to user-selected app` 即成功。

---

## 11. 版本历史速查（详见 WORKLOG.md）

v6.9(框架) → v6.13(append-only记忆) → v6.14(tailcut) → v6.15(图标语义) → v6.16(ENTER兜底) → v6.17(日志去重+决策重试) → v6.18(日志指示) → v6.19(appHint前移) → v6.20–v6.34(输入/止损/诊断) → v6.53–v6.58(耗电基线/轮询退避/任务UI/手动编程) → v6.59–v6.84(本地搜索整合手机控制+AI双页协作+AI按钮IIFE桥接新会话) → v6.85–v6.92(主界面悬浮化/空白主页/透明度试错) → **v6.93(真系统浮层)** → v6.94–v6.98(收浮层/呼出解耦/键盘/窗外收起) → v6.99(底边上抬) → v7.00(系统键收浮层) → **v7.01(ime insets 根治，当前)**。
