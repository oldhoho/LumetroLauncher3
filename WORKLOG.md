# LumetroLauncher3 工作日志

## v3.2.24-embedded-webview-ai (versionCode 49)

- 竖屏 AI 窗从原生一比一复刻（NativeAiChatWindow，约 1600 行）切换为 **WebView 镶嵌**。
  新建 `web/WebAiChatWindow.kt`：TYPE_APPLICATION_OVERLAY 浮窗骨架照搬已验证方案，
  内部 WebView 加载 `http://127.0.0.1:8123/?token=...`，对话体验天然一比一
  （汉堡抽屉/搜索图标/会话管理/日夜间/模式均为 Web 端原生实现，不再复刻）。
- `CXNative` 精简桥接复用 `AiConsoleClient`：aiLog/aiJob 驱动悬浮日志层；
  新增 aiAppQuery 把输入框 composing 拼音字母回传原生做 T9 应用匹配；
  doStop 紧急刹车；exitWeb 收起。confirm/文件上传在 Service context 下安全降级。
- 拼音回传用 WebView 注入脚本实现（onPageFinished 注入 #prompt 的 composition/input 监听），
  **不改 index.html、不碰 codexd.py**，缓存红线 MD5 `0f041c32c65d64e7f7a58dc899384a62` 未变。
- AppListPanel 竖屏实例切到 WebAiChatWindow；NativeAiChatWindow 保留不删（避免回归）。
  WorkbenchOverlay 外部触摸同时收起新窗。
- 横屏九键面板不变；全屏 WebConsoleActivity（局域网/控制台入口）不变。
- RuntimePayload.VERSION 保持 173（payload 资产未变，避免无谓重新解压 rootfs）。

## v3.2.25-webview-ai-fix (versionCode 50)
- 修复"点工作台搜索键没反应"：
  - WebView 浮窗 context 由纯 applicationContext 改为 ContextThemeWrapper(application, Theme_Material_Light)，
    规避部分 ROM 上纯 Application context 创建 WebView 渲染/输入法异常（最可能导致面板预创建失败→panel=null→点搜索空操作）。
  - 加"AI 对话启动中…"可见遮罩，后端冷启动不再白屏；页面 onPageFinished 后收起。
  - 重复 show 时若页面空白（evaluateJavascript 探测 #prompt 不存在）自动重载，避免超时后永久白屏。
  - 关键路径写 ExternalLogger [WebAI] 日志：show/addView/token 轮询/onPageFinished，便于实机定位。

## v3.2.26-backend-boot-fix (versionCode 51)
- 修复"点工作台搜索键没反应/AI 窗白屏"的真正根因：后端没启动。
- 根因：Android 8+ 禁止后台应用 startService。无障碍 Service 无可见 Activity、非前台服务，
  新窗 WebAiChatWindow 用 ctx.applicationContext 直接 BackendService.start() 被系统拦截，
  异常被 runCatching 吞掉 → 后端永远起不来 → 轮询 token 超时白屏。
  历史铁律（BackendService.start 注释）：只有前台 Activity 调用 startService 才不受后台限制。
- 修复：新增透明中转 Activity `BackendBootActivity`（Theme.Translucent + noHistory + 瞬间 finish），
  浮窗先 startActivity 拉起它、借前台 context 启动后端；失败再兜底直接启动。
- 之前原生窗能用的原因：它自己不启动后端（走 AiConsoleClient HTTP），后端靠用户先开一次 Web 端常驻。

## v3.2.27-webview-lazy-init (versionCode 52)
- 用真实日志定位：v3.2.26 装上后外部日志只有启动4行、无任何 [WebAI]，
  证明 show() 从未被调用 → 根因不在后端启动，而在面板预创建阶段。
- 真正根因：preCreateAppListPanel 在 Dispatchers.IO 后台线程构造 AppListPanel，
  createView() 里 new WebAiChatWindow → init{} 立即 WebView(applicationContext)。
  后台线程 + 纯 Application context 构造 WebView 在 vivo A16 抛异常 →
  整个面板构造失败被吞 → preCreatedAppListPanel=null → 点搜索键 panel?.showAiWindow 空操作。
  原生窗不建 WebView 所以之前能用。
- 修复：
  - WebAiChatWindow 构造期只建轻量壳（loadingView），WebView 延迟到 show() 主线程 ensureWeb() 创建；
    ctx 改用 service context 包 ContextThemeWrapper；失败可见提示不再静默。
  - AppListPanel 构造 AI 窗加 try-catch + ExternalLogger 日志，构造失败不拖垮面板。
  - perfLog 临时改为写 ExternalLogger，showAppsList AI 分支加 panelNull/ready 打点，便于实机追踪。
- 保留 v3.2.26 的 BackendBootActivity 后端前台启动修复（仍是必要的独立问题）。

## v3.2.28-cxkey-private-channel (versionCode 53)
- 需求：浮窗 AI 窗启动弹 PIN 且用户看不到 PIN；问本机是否有私有通道，若必须输则 PIN 界面加控制台入口。
- 代码核实：后端(codexd.py)有三种本机凭证——token(一次性)、launch_key/cxkey(可复用强凭证，
  注释明说专为"无法输入 PIN 的启动器"设计)、pin(4位局域网用)。全屏 Web 端用 token→Cookie 私有通道不弹 PIN；
  浮窗只用一次性 token，被消费后 401 → showPin()。
- 修复1(主)：浮窗 URL 从 ?token= 改为 ?cxkey=<launch_key>（state.json 的 launch_key，重启间不变），
  前端第1391行会把 cxkey 存入 localStorage，之后每请求带 X-CX-Key，永不弹 PIN。
  startBackendAndLoad + reloadCurrentBackend 两处均改：优先 cxkey，回退 token。零 token 成本。
- 修复2(兜底)：WebBridge 新增 openConsole()（收起浮窗+前台 Activity 打开全屏 Web 端）；
  注入脚本用 MutationObserver 监听 #pinBox.show，出现时插入"打开控制台查看 PIN"按钮（仅 CXNative 环境）。
  不改前端文件(index.html)、不碰 codexd.py，缓存红线不动。

## v3.2.29-activity-container-adjustresize (versionCode 54)
- 需求：浮窗 AI 窗看不到控制台/启动器设置入口；评估"AI 窗容器改为窗口属性+键盘回避"是否更好。
- 决策（用户选 Activity 方案）：竖屏 AI 栏不再用 WebAiChatWindow 浮窗，改为直接启动
  成熟的 WebConsoleActivity（Activity 窗口天然有 IME token）。避免新建 Activity 造成双端维护。
- 历史依据：v2.3 之前 AI 窗就是 Activity + windowSoftInputMode=adjustResize，键盘系统顶起；
  改浮窗(TYPE_APPLICATION_OVERLAY)后没有 IME token，adjustResize 无效，才被迫写 ImeWatcher
  手动压缩高度（抢焦点/手势条/多版本返工）。回 Activity 即用回系统方案。
- 改动：
  - manifest: WebConsoleActivity 加 android:windowSoftInputMode="adjustResize"。
  - WorkbenchOverlay.showAppsList 竖屏分支：从 panel.showAiWindow() 改为
    suspend 工作台+收日志层后 startActivity(WebConsoleActivity)，失败兜底 restore。
  - WebConsoleActivity.NativeBridge 新增 openLauncherSettings()/openNativeConsole()。
  - onPageFinished + onNewIntent 注入脚本：在 Web 端侧栏"系统"组追加"控制台""启动器设置"
    两个原生入口（幂等、MutationObserver 风格重试；不改 index.html、不碰 codexd.py）。
  - WebAiChatWindow 浮窗类保留不删（避免回归），仅不再作为竖屏主窗。
- 代价（已与用户确认）：Activity 覆盖式打开，工作台不再常驻下方，拼音 T9 匹配应用显示随之失去。

## v3.2.30-workbench-pinyin-fade (versionCode 55)
- 需求：Activity 前台时工作台不该隐藏（TYPE_ACCESSIBILITY_OVERLAY 底部一条与 Activity 不冲突）；
  恢复拼音映射；解决呼出 AI 窗闪一下。
- 分析：v3.2.29 照搬原生窗 hideAllOverlays 逻辑主动 suspend/hide 了工作台，属过度保守——
  工作台 Gravity.BOTTOM 一条 + FLAG_NOT_FOCUSABLE + NOT_TOUCH_MODAL，不抢焦点不挡对话区。
- 改动：
  - WorkbenchOverlay.showAppsList AI 分支：去掉 suspendWorkbenchForActivity/hide，工作台常驻；
    注册 AiConsoleClient.appQuerySink = { q -> isSearchMode=...; panel.matchAppsFromAiQuery(q) }。
  - AiConsoleClient 新增 @Volatile appQuerySink + submitAppQuery()（跨组件单例通道）。
  - WebConsoleActivity.NativeBridge 新增 aiAppQuery(q) → AiConsoleClient.submitAppQuery()；
    onPageFinished/onNewIntent 注入 injectAppQueryHook（#prompt composition 监听 → CXNative.aiAppQuery，
    独立 __cxAppQueryHook flag 幂等，不改前端文件）。
  - 闪屏：新增 res/anim/ai_fade_in.xml(220ms 淡入)/ai_fade_out.xml(180ms 淡出)；
    WebConsoleActivity.onCreate 与 finish() 各 overridePendingTransition，掩盖冷启动第一帧白屏。
  - onDestroy 保留 restoreWorkbenchAfterActivity 兼容旧入口（幂等无副作用）。
- 保留：v3.2.29 的 adjustResize、控制台/启动器设置入口注入。
- 红线：codexd.py MD5 未变、index.html 未改，缓存命中不动。

## v3.2.31-pinyin-mainthread-autofocus (versionCode 56)
- 需求：①拼音字母匹配无效——无论输入什么工作台都空白；②呼出 AI 窗默认对准输入焦点，
  每次重新进入都弹键盘。
- 根因①（关键）：`@JavascriptInterface` 方法 aiAppQuery 运行在 WebView 的 JavaBridge 后台线程，
  其下游链路 submitAppQuery → appQuerySink → matchAppsFromAiQuery → filterAppsByT9 →
  onAppsChanged → updateSearchSlots → refreshAppSlots → appContainer.removeAllViews() 是
  **在非主线程操作浮层 View**。子 View 被 removeAllViews 清空后 checkThread 抛
  CalledFromWrongThreadException，被 AiConsoleClient.submitAppQuery 的 runCatching 吞掉，
  应用槽位不再重建 → 工作台常年空白。实机旧日志停在 v3.2.26、无 [AppQuery]/[AppListPanel]
  打点，佐证匹配链路从未在 UI 线程落地。
- 改动①：
  - WebConsoleActivity.NativeBridge.aiAppQuery 改为 ui.post(...) 切回主线程再调 submitAppQuery。
  - injectAppQueryHook 的 push() 改为优先取 el.value 末尾字母、为空再回退
    compositionupdate 的 e.data（兼容微信输入法下划线拼音），更稳。
  - AiConsoleClient.submitAppQuery 加 [AppQuery] submit q/sink 打点，实机可一眼定位断链点。
- 改动②（自动聚焦+键盘）：
  - WebConsoleActivity 新增 focusPromptAndShowKeyboard()：evaluateJavascript 聚焦 #prompt、
    光标移到末尾，成功后 showKeyboardFor()（WebView.requestFocus + setFocusable(InTouchMode)
    + InputMethodManager.showSoftInput(SHOW_IMPLICIT)），带 24×250ms 重试等待 DOM 就绪。
  - 触发点：onPageFinished（首次加载）、onNewIntent（singleTask 复用重新呼出）、
    onWindowFocusChanged(true)（回到前台，120ms 延迟）、showWeb()（从控制台返回对话）。
- 版本：versionCode 55→56，versionName 3.2.31-pinyin-mainthread-autofocus。
- 红线：codexd.py MD5 未变（0f041c32c65d64e7f7a58dc899384a62）、NUL=0；index.html 未改；
  RuntimePayload.VERSION 保持 173（未改 payload 资产，避免无谓解压）；缓存命中不动。

**验证**：assembleDebug BUILD SUCCESSFUL（35s，JDK17，仅 deprecation 警告）；
aapt versionCode=56/versionName=3.2.31-pinyin-mainthread-autofocus；
包内 codexd.py MD5=0f041c32c65d64e7f7a58dc899384a62、NUL=0（缓存红线未动）；
classes4.dex 含 focusPromptAndShowKeyboard/showKeyboardFor/lambda$aiAppQuery$3（主线程 post）
与新 injectAppQueryHook JS；classes6.dex 含 [AppQuery] submit 打点；init.gradle 已恢复。

**产物**：LumetroLauncher3-v3.2.31-pinyin-mainthread-autofocus-20261213.apk
（197527398 字节，MD5 6ff78130bb0ae761f1fbba1b9b7b98b4）；旧 v3.2.30 apk/zip 已清理。

**待实机验证**：①输入拼音字母工作台实时显示匹配应用（不再空白）；日志应见
[AppQuery] submit q='xz' sink=true → [AppListPanel] AI窗拼音匹配 → → T9='99'；
②呼出 AI 窗自动聚焦输入框并弹键盘，从控制台返回/后台切回也重新聚焦；
③adjustResize 键盘顶起输入框、手势条正常；④侧栏控制台/启动器设置入口仍可用。

## v3.2.32-letter-match-fadein (versionCode 57)
- 需求：①呼出 AI 窗闪一下，疑似键盘弹出所致——能优化则优化，否则加过渡动画；
  ②原九键字库不适用当前输入方式（微信输入法带智能联想，同一个 WXYZ 键两次可能出 XX 也可能 WW），
  要求重做匹配库。
- 研究与改动①（闪烁，双管齐下）：
  - 根因：冷启动第一帧 WebView 以 MATCH_PARENT 全高渲染空底/白帧；后端轮询 state.json 期间空白；
    键盘弹起后 adjustResize 又把 WebView 高度切掉一截触发页面重排。这段"全高空底→键盘挤压重排"
    即肉眼所见闪烁。原 onCreate 里 overridePendingTransition 对"进入"无效（只对 finish 有效），
    故此前并无真正的进入动画。
  - 窗口级：新增 styles.xml 的 AiWindowAnim（windowEnter/ExitAnimation=ai_fade_in/out）与
    AiWindowTheme（parent DeviceDefault.NoActionBar + windowAnimationStyle + 深色 windowBackground
    @color/ai_window_bg=#151517），manifest 中 WebConsoleActivity 换用该主题。冷启动/退出由系统
    窗口动画淡入淡出，第一帧深色底不再闪白。
  - 内容级：buildUi() 里 web.setAlpha(0f)，新增 revealWeb()（200ms decelerate 淡入，幂等）。
    触发：focusPromptAndShowKeyboard 聚焦成功→60ms 后 reveal（键盘弹起重排发生在透明期）；
    onPageFinished 500ms 兜底 reveal（聚焦/键盘失败也不空白）；showWeb 从控制台返回、onNewIntent
    复用重入均 reveal。
- 研究与改动②（匹配库，核心）：
  - 根因：旧链路 matchAppsFromAiQuery 把真实字母 encodeToT9 成数字再查 T9 索引；t9ReverseMap
    把 w/x/y/z 全压成 '9'。微信等输入法九键带智能联想，一次 WXYZ 键吐出的字母串（wx/xx/ww）
    会被压成同一个 '99'，既丢失真实字母区分度，又让 '99' 命中一大堆无关应用。
  - 改法：matchAppsFromAiQuery 彻底跳过 T9 中转，用真实字母直配 PinyinCache 的 firstLetters/
    fullPinyin + 英文名/应用名，打分：首字母精确 1000 > 首字母前缀 900+ > 英文名精确 950 >
    全拼前缀 800+ > 英文名前缀 750+ > 全拼包含 600+ > 英文名包含 500 > 应用名包含 300，
    叠加点击历史加成，取前 50 回送。输入 ü 归一为 v。空结果恢复全部应用。
  - 保留 filterAppsByT9/handleT9Input 不动——横屏物理九键仍用数字匹配。
  - JS hook 取值 a||b（el.value 末尾字母 回退 compositionupdate.data）与本改法兼容，前端未改。
- 版本：versionCode 56→57，versionName 3.2.32-letter-match-fadein。
- 红线：codexd.py MD5 未变（0f041c32c65d64e7f7a58dc899384a62）、NUL=0；index.html 未改；
  RuntimePayload.VERSION 保持 173；缓存命中不动。

**验证**：assembleDebug BUILD SUCCESSFUL（38s，JDK17，仅 deprecation 警告；首轮因 colors.xml
注释含 "--" 下划线被 AAPT 拒绝，改成"夜间背景色"后通过）；aapt versionCode=57/versionName=
3.2.32-letter-match-fadein；包内 codexd.py MD5=0f041c32c65d64e7f7a58dc899384a62、NUL=0（缓存
红线未动）；resources.arsc 含 AiWindowTheme/AiWindowAnim/ai_window_bg；dex 含新版
matchAppsFromAiQuery（协程重载+排序）与 revealWeb；init.gradle 已恢复。

**产物**：LumetroLauncher3-v3.2.32-letter-match-fadein-20261213.apk（197530470 字节，
MD5 cf4e3bafa63dcffb516f63b228d090f8）；旧 v3.2.31 apk/zip 已清理。

**待实机验证**：①呼出 AI 窗不再闪一下——冷启动先深色底淡入、页面就绪+键盘弹起后 Web 淡入；
②微信输入法九键输入 wx/xx/ww 等真实字母时，工作台按真实拼音首字母/全拼精确匹配（日志见
[AppListPanel] AI窗字母匹配 q='wx' → 命中=N），不再因 T9 压成 99 而串味；③横屏九键（数字）匹配
不受影响；④键盘顶起输入框、手势条、侧栏入口正常。

## v3.2.33-dualtrack-t9-fallback (versionCode 58)
- 需求：用户反馈首字快速匹配失败——以前物理九键按 99 靠积分命中微信；换成真实输入法后，
  按 WXYZ 两次输入法联想吐出的字母可能是 xz/xx/ww/xz 等不稳定值，v3.2.32 纯真实字母直配
  时 xz 对不上微信真实首字母 wx，匹配不到微信。
- 根因：v3.2.32 矫枉过正，把 T9 中转完全删除，只剩真实字母直配，丢失了 T9 的模糊容错能力。
- 数学验证：encodeToT9(wx)=encodeToT9(xz)=encodeToT9(xx)=encodeToT9(ww)=encodeToT9(zx)='99'
  =微信首字母 T9 码。故输入法吐任意 WXYZ 组合变体，T9 码恒为 99，可兜底命中微信。
- 改动：matchAppsFromAiQuery 改为双轨融合：
  - 轨道A 真实字母直配（保持 v3.2.32 打分：首字母精确1000/前缀900/全拼前缀800/全拼包含600/
    英文名950/750/500/应用名300）——最可信。
  - 轨道B T9 兜底：encodeToT9(q) 与 firstEncoded/fullEncoded 比对，首字母精确620/前缀560/
    全拼前缀460/全拼包含380——分数刻意低于轨道A，避免模糊结果压过精确匹配。
  - 两轨取 maxOf(letterScore,t9Score) 再叠加点击积分（0~1500），恢复"按 99 靠积分命中微信"。
  - 日志增加 字母命中/T9兜底 计数，实机可确认哪条轨道生效。
  - 横屏物理九键 filterAppsByT9/handleT9Input 未动。
- 版本：versionCode 57→58，versionName 3.2.33-dualtrack-t9-fallback。
- 红线：codexd.py MD5 未变（0f041c32c65d64e7f7a58dc899384a62）、NUL=0；index.html 未改；
  RuntimePayload.VERSION 保持 173；缓存命中不动。

**验证**：assembleDebug BUILD SUCCESSFUL（27s，JDK17，仅 deprecation 警告）；aapt versionCode=58/
versionName=3.2.33-dualtrack-t9-fallback；包内 codexd.py MD5=0f041c32c65d64e7f7a58dc899384a62、
NUL=0（缓存红线未动）；dex 含"字母命中"/"T9兜底"/"AI窗字母匹配"新日志；init.gradle 已恢复。

**产物**：LumetroLauncher3-v3.2.33-dualtrack-t9-fallback-20261213.apk（197530650 字节，
MD5 3644010df691b47cac390074a32f2553）；旧 v3.2.32 包已清理。

**待实机验证**：按 WXYZ 两次（输入法吐 xz/xx/ww 等）应能命中微信——日志见
[AppListPanel] AI窗字母匹配 q='xz' t9='99' 字母命中=N T9兜底=N；若微信因积分靠前即为成功。

## v3.2.34-exact-then-initial (versionCode 59)
- 需求：用户反馈 v3.2.33 体验不好，定调匹配规则——「精确匹配只认英文、汉字或数字完全命中，
  其余还是首字母+积分」。意图是去掉全拼前缀/包含、英文名前缀/包含、应用名包含这些噪音层
  （输入单字母跳出一堆无关应用）。
- 关键前置问题：v3.2.29 的 hook 只回传输入框末尾**英文字母**，汉字/数字上屏后根本传不到原生，
  「汉字/数字完全命中」无从谈起。必须先扩展 hook。
- 改动①（hook，WebConsoleActivity.injectAppQueryHook）：
  - token 正则从 /[A-Za-z]+$/ 扩为 /[A-Za-z0-9\u4e00-\u9fff]+$/（Java 字符串里写成 \\u 避免
    编译期提前转义），compositionupdate 取 e.data、input 取 el.value，回传完整 token。
  - flag __cxAppQueryHook → __cxAppQueryHook2，确保加载新 hook 不被旧 flag 挡住。
- 改动②（匹配，AppListPanel.matchAppsFromAiQuery）严格两层：
  - 层1「完全命中」：nameLow==q 或 英文名 extractEnglishParts.any{lowercase==q}，tier 100000+积分，
    压倒性优先（英文名/中文名/数字名完全相等均覆盖）。
  - 层2「首字母+积分」：tier 10000 + base + 积分；真实首字母 fl==q→900 / startsWith→700+len*10；
    T9 兜底 firstEncoded==t9→600 / startsWith(t9)→450；取 max。保留 T9 是因输入法联想吐字母
    不稳定(xz/xx/ww)但 T9 码恒为 99，与微信首字母 wx 码一致，靠积分命中微信。
  - 删除全拼前缀/包含、英文名前缀/包含、应用名包含等模糊命中。
  - 日志打点：AI窗输入 q / → 命中=N t9 完全=X 首字母=Y T9=Z。
  - 横屏物理九键 filterAppsByT9/handleT9Input 未动。
- 数学模拟验证：wx→首字母、微信/wechat→完全命中、xz/xx/ww/99→T9兜底命中微信、wh/123→无匹配，
  均符合用户定义。
- 版本：versionCode 58→59，versionName 3.2.34-exact-then-initial。
- 红线：codexd.py MD5 未变（0f041c32c65d64e7f7a58dc899384a62）、NUL=0；index.html 未改；
  RuntimePayload.VERSION 保持 173；缓存命中不动。

**验证**：assembleDebug BUILD SUCCESSFUL（33s，JDK17，仅 deprecation 警告）；aapt versionCode=59/
versionName=3.2.34-exact-then-initial；包内 codexd.py MD5=0f041c32c65d64e7f7a58dc899384a62、
NUL=0（缓存红线未动）；dex 含新 hook 正则 u4e00/u9fff、新 flag __cxAppQueryHook2、新日志
"AI窗输入"/"完全命中"；init.gradle 已恢复。

**产物**：LumetroLauncher3-v3.2.34-exact-then-initial-20261213.apk（197530618 字节，
MD5 602e74a7d293cd602d059162a6468b6a）；旧 v3.2.33 包已清理。

**待实机验证**：①输入"微信"/"wechat"应完全命中置顶（日志 完全=1）；②输入法九键按 WXYZ 两次
吐 xz/xx/ww 时靠 T9=99 命中微信（日志 T9=1）；③wx 走首字母命中；④输入 wh/123 等不全等的
不再瞎匹配；⑤汉字/数字上屏能真正传入（hook 已扩展 token 正则）。

## v3.2.35-ignore-spaces (versionCode 60)
- 需求：匹配忽略所有空格——微信输入法智能联想会自动预测并插入空格（如 "w x"、"微 信"），
  导致匹配失败。
- 根因（两处）：
  - hook 层 token 正则 /[A-Za-z0-9\u4e00-\u9fff]+$/ 遇空格截断，"w x" 只取到末尾 "x"，"w" 丢失。
  - 匹配层 letters.trim() 只去首尾，中间空格留在 q 里，nameLow==q 等完全命中失效。
- 改动①（hook，WebConsoleActivity.injectAppQueryHook）：
  - token 正则改为 /[A-Za-z0-9\u4e00-\u9fff][A-Za-z0-9\u4e00-\u9fff\s]*$/，允许 token 中间夹空格，
    并 .replace(/\s/g,'') 去掉全部空白后再回传；flag __cxAppQueryHook2→__cxAppQueryHook3
    确保 singleTask 复用时重新注入。
  - node 验证：w x→wx、微 信→微信、we chat→wechat、wx →wx、w  x z→wxz，全部正确。
- 改动②（匹配，AppListPanel.matchAppsFromAiQuery）：
  - raw 由 letters.trim().lowercase() 改为 letters.lowercase().filter{!isWhitespace && !=U+3000/U+00A0}，
    去掉所有 Unicode 空白（含全角空格）再匹配；日志同时打印原始串便于实机核对。
- 版本：versionCode 59→60，versionName 3.2.35-ignore-spaces。
- 红线：codexd.py MD5 未变（0f041c32c65d64e7f7a58dc899384a62）、NUL=0；index.html 未改；
  RuntimePayload.VERSION 保持 173；缓存命中不动。

**验证**：assembleDebug BUILD SUCCESSFUL（32s，JDK17，仅 deprecation 警告）；aapt versionCode=60/
versionName=3.2.35-ignore-spaces；包内 codexd.py MD5=0f041c32c65d64e7f7a58dc899384a62、NUL=0
（缓存红线未动）；dex 含 __cxAppQueryHook3、AI窗输入/原始= 日志、hook 去空格正则
[A-Za-z0-9\u4e00-\u9fff\s]*$ + replace(/\s/g,；init.gradle 已恢复。

**产物**：LumetroLauncher3-v3.2.35-ignore-spaces-20261213.apk（197530930 字节，
MD5 0a834f3dfee06a3c63c1b0923a177981）；旧 v3.2.34 包已清理。

**待实机验证**：微信输入法加空格（如 w x / 微 信 / we chat）仍能匹配——日志见
AI窗输入 q='wx'(原始='w x')，q 为去空格后的串；完全命中/首字母/T9 各层行为不变。

## v3.2.36-clear-residue (versionCode 61)
- 需求：微信输入法九键输入拼音字母匹配后，点应用切走，字母残留在 #prompt；
  下次 singleTask 复用呼出 AI 窗时输入框已有旧内容，影响体验。
- 方案：离开 AI 窗时清空残留匹配字母，但不能误删真正的对话草稿。
- 改动（WebConsoleActivity）：
  - 新增 clearPromptMatchToken()：evaluateJavascript 读 #prompt，正则 /^[A-Za-z0-9 ]+$/
    仅当内容是纯 ASCII 字母/数字/空格（明显是拼音匹配 token）才 blur+清空+dispatch input+
    回传空串（恢复工作台常驻应用）；含中文/标点/换行的按对话草稿保留。幂等。
  - 触发点：onPause()（点应用切走/锁屏/返回），onWindowFocusChanged(false) 兜底双保险。
  - 未动 focusPromptAndShowKeyboard 的进入聚焦行为，进入时仍对准输入框弹键盘。
- 验证：node 模拟 —— wx/w x/weixin/123 清空，微信/我想发消息/hello, world 保留，符合预期。
- 版本：versionCode 60→61，versionName 3.2.36-clear-residue。
- 红线：codexd.py MD5 未变（0f041c32c65d64e7f7a58dc899384a62）、NUL=0；index.html 未改；
  RuntimePayload.VERSION 保持 173；缓存命中不动。

**验证**：assembleDebug BUILD SUCCESSFUL（28s，JDK17，仅 deprecation 警告）；aapt versionCode=61/
versionName=3.2.36-clear-residue；包内 codexd.py MD5=0f041c32c65d64e7f7a58dc899384a62、NUL=0
（缓存红线未动）；dex 含 clearPromptMatchToken 与日志 "cleared leftover match token"；
init.gradle 已恢复。

**产物**：LumetroLauncher3-v3.2.36-clear-residue-20261213.apk（197531262 字节，
MD5 a6af02611218d09a27c6776b7cb70b9e）；旧 v3.2.35 包已清理。

**待实机验证**：九键输入拼音匹配→点应用切走→下次呼出 AI 窗，输入框应为空（日志见
cleared leftover match token from #prompt）；若输入框是中文/带标点对话则保留不清。

## v4.0.0-four-slots (versionCode 62)
- 需求：AI 窗改为四开——输入框下方放四个按钮对应四个固定会话槽（本机搜索/AI对话/
  手机控制/全能模式），每槽独立界面、多窗口同时处理；九键匹配固定在本机搜索槽。
- 决策（用户确认）：四标签快速切换（非同屏四分屏）；本机搜索先搬九键匹配+留入口；
  四槽先固定不自定义。
- 研究结论：Web 端已有四种 mode（full/chat/device/custom）但单会话（cx.session 单例）；
  index.html 是经典 script（非 module），顶层函数 api/openSession/setWorkMode/switchTool
  自动挂 window，可被运行时注入直接调用；index.html 为红线不改。
- 改动（WebConsoleActivity）：
  - buildUi 从单 WebView 全屏改为 LinearLayout vertical：WebView(weight=1) + 底部四按钮条
    （slotBar，API30+ 守卫手势条安全区），再用 FrameLayout 覆盖控制台。
  - 新增 SLOT_LABELS/SLOT_MODES={chat,chat,device,full}、activeSlot(默认1 AI对话)、
    switchSlot(i)/updateSlotUi(i)。点按钮切槽：记录 activeSlot、清工作台匹配、调注入的
    window.cxSwitchSlot(i)。
  - 新增 injectSlotManager()：注入槽管理器，每槽 sid 存 localStorage['cx.slot.sid.i']，
    cxSwitchSlot(i) 用 api POST /api/sessions 建会话（缓存复用）→openSession→setWorkMode→
    switchTool('chat')；首次 setTimeout1200 复用 boot 已建会话登记为当前槽，避免与前端
    boot 的 newSession() 竞争建重复会话。onPageFinished/onNewIntent 均注入。
  - injectAppQueryHook push() 加 if(window.__cxActiveSlot!==0)return——九键应用匹配仅本机
    搜索槽启用，其余三槽输入是干净 AI 对话；flag __cxAppQueryHook3→4。
- 验证：抽取注入 JS 经 node --check 语法通过；端到端模拟切槽（建会话/复用 sid/模式切换/
  九键槽判断）全通过——槽2=device、槽0=本机搜索启用匹配、切回槽2复用 sid、共只建2会话。
- 版本：versionCode 61→62，versionName 4.0.0-four-slots。
- 红线：codexd.py MD5 未变（0f041c32c65d64e7f7a58dc899384a62）、NUL=0；index.html 未改；
  RuntimePayload.VERSION 保持 173；缓存命中不动。

**验证**：assembleDebug BUILD SUCCESSFUL（33s，JDK17，仅 deprecation 警告）；aapt versionCode=62/
versionName=4.0.0-four-slots；包内 codexd.py MD5=0f041c32c65d64e7f7a58dc899384a62、NUL=0
（缓存红线未动）；dex 含 cxSwitchSlot/injectSlotManager/switchSlot/cx.slot.sid/__cxAppQueryHook4
与本机搜索/手机控制/全能模式标签；init.gradle 已恢复。

**产物**：LumetroLauncher3-v4.0.0-four-slots-20261213.apk（197533622 字节，
MD5 dba2ff43830183a034b3d19332f65bbe）；旧 v3.2.36 包已清理。

**待实机验证**：①呼出 AI 窗底部出现四按钮（本机搜索/AI对话/手机控制/全能模式），默认选中
AI对话；②点各槽切到独立会话+模式（手机控制=device、全能=full），切回保留各自会话与历史；
③只有本机搜索槽输入拼音字母才触发工作台应用匹配，其余三槽是干净 AI 对话；④手势条不被
按钮遮挡、键盘仍顶起输入框；⑤首次进入不与前端 boot 重复建会话。

## v4.1.0-multiview-isolation (versionCode 63)
- 需求：①改多 WebView 真隔离（切槽不中断后台任务）；②本机搜索、手机控制为一次性会话，
  任务完成离开即销毁不保留记忆；③修 v4.0.0「只有按钮没实际切换」。
- 根因③（日志实证）：switchSlot 原生打点在，但 loadUrl 到 12:40:52 才出现、用户 12:40:48
  就点——那时光滑 WebView 空白、cxSwitchSlot 未注入，指令丢弃；且搜索/对话同为 chat 模式
  切过去界面一样，观感像没切。单 WebView 还会 openSession 打断原槽 SSE，做不到真并行。
- 架构改动（WebConsoleActivity）：
  - slotWebs[4] 独立 WebView，web 字段=当前活动槽指针；懒加载：首槽 onCreate 加载，
    其余槽首次切到时 ensureSlotLoaded(idx) 才 new+configure+loadUrl（避免同时 boot 压垮 proot）。
  - buildUi 改为 FrameLayout stage 叠 4 个 slotContainer + 底部按钮条 + 控制台顶层。
  - configureWeb(w,slotIdx) 感知槽；onPageFinished 调 injectSlotBinding(view,slotIdx) 绑定会话+模式。
  - switchSlot 改为纯可见性切换（懒加载目标槽+setVisibility），不 reload、不 openSession，
    原槽会话/SSE/滚动原样保留 → 真隔离。
  - 会话策略：持久槽(1对话/3全能) sid 存 localStorage['cx.slot.sid.i']复用；一次性槽(0搜索/2控制)
    每次进入 POST /api/sessions 新建、cxSlotSid 回传原生持有，onPause 时 destroyEphemeralSessions
    调 POST /api/sessions/delete 销毁并清 localStorage key，下次进入全新会话。
  - 九键 hook 只注入槽0 WebView（去掉旧 __cxActiveSlot 判断）；切槽不再走 JS cxSwitchSlot。
  - 懒加载槽 URL 用可复用 cxkey（token 一次性会被首槽消费），无 key 回退 token+同源 Cookie。
- 验证：injectSlotBinding JS 经 node --check + 端到端模拟（一次性槽建会话/设模式/回传sid/
  localStorage 无残留）通过；v4.0.0 的 injectAppQueryHook/injectNativeShortcuts/injectPrefill
  保持不动。
- 版本：versionCode 62→63，versionName 4.1.0-multiview-isolation。
- 红线：codexd.py MD5 未变（0f041c32c65d64e7f7a58dc899384a62）、NUL=0；index.html 未改；
  RuntimePayload.VERSION 保持 173；缓存命中不动。

**验证**：assembleDebug BUILD SUCCESSFUL（31s，JDK17，仅 deprecation 警告）；aapt versionCode=63/
versionName=4.1.0-multiview-isolation；包内 codexd.py MD5=0f041c32c65d64e7f7a58dc899384a62、
NUL=0（缓存红线未动）；dex 含 injectSlotBinding/ensureSlotLoaded/cxSlotSid/
destroyEphemeralSessions/slotWebs/cx.slot.sid/cxkey；init.gradle 已恢复。

**产物**：LumetroLauncher3-v4.1.0-multiview-isolation-20261213.apk（197535114 字节，
MD5 9914c743dd032d10a69264e87048a158）；旧 v4.0.0 包已清理。

**待实机验证**：①切槽立即生效（可见性切换，日志 switchSlot N -> M visibility swap）；
②切走再切回，原槽对话/SSE/滚动位置保留不中断（真隔离）；③本机搜索、手机控制为一次性会话，
离开 AI 窗即删（日志 destroyEphemeralSessions），下次进入全新；④AI对话/全能会话持久；
⑤九键匹配仍只在本机搜索槽生效；⑥首次切到未加载槽有约百毫秒懒加载，其余瞬时。

---

## v4.2.0-native-tool-slots（2026-12-13 13:54）

**需求**：①手机控制/本机搜索的"销毁"改为只清对话内容、不重建整个会话；②既然两槽用途与正常对话不同，按各自用途重新设计界面——输入框保持底部原位；手机控制上半部=收藏任务+总结的历史任务（点击复用），不需要 AI 的任务流可直接固化为"快捷指令"（零 token 直跑）；本机搜索改原生搜索页。

**根因**：v4.1 把四槽都做成 WebView，槽0/2 走 /api/sessions/delete + 清 sid + 下次重建，既不符合"只清对话内容"，又让工具槽套进完整 Web 对话界面、白耗 token。

**改动**：
- 新增 `SlotPanels.java`（原生专用面板，纯 View、无 WebView、零 token）：
  - `SearchPanel`（槽0）：顶部 tab（应用/全局/文件/新闻，后三个占位）+ 中部结果列表 + 底部搜索框（原位）；TextWatcher 实时匹配、点击启动应用。
  - `TaskPanel`（槽2 上半部）：三 tab「收藏任务/历史任务/快捷指令」，列表项带「复用/续开/执行」按钮；数据经 Host 回调由 WebView api() 拉取后 feed。
- 新增 `AppMatcher.java`：把 AppListPanel 两层匹配（完全命中 + 首字母/T9 兜底 + 点击积分、忽略所有空白、ü→v）抽成独立实现，本机搜索匹配质量与九键一致；横屏物理九键 AppListPanel.filterAppsByT9 不动。
- `WebConsoleActivity.java`：
  - 槽0：ensureSlotLoaded 不再 new WebView，改挂原生 SearchPanel，应用数据来自 WorkbenchManager.getCachedAppsSync()。
  - 槽2：垂直布局 = 上半 TaskPanel(0.42) + 下半 WebView 对话(0.58)，输入框仍是 Web #prompt 保持底部原位。
  - `fetchPanelData()`：借槽2 WebView 同源 api() 拉 /api/config(favorites)、/api/sessions、/api/skills，CXNative.panelFavorites/panelHistory/panelShortcuts 回传原生（原生 HTTP 无凭证会 401，必走 WebView）。
  - `reusePrompt`→injectPromptText（注入 #prompt 不自动发送）；`openSession` 续开历史；`runShortcutViaWeb` 调 /api/skills/test live 零 token 直跑。
  - 销毁：`destroyEphemeralSessions` 从 /api/sessions/delete 改 /api/sessions/clear，**保留 sid + localStorage**，只清对话内容 → 满足"不重建会话"。SLOT_EPHEMERAL 全 false（各槽会话都复用）。
  - 空指针加固：切到槽0 时 web=null，onBackPressed/onNewIntent/switchSlot 均加守卫。
- 版本：versionCode 63→64，versionName 4.2.0-native-tool-slots。

**数据契约（真实接口核对）**：收藏=config.favorites(role=user,text≤240)；历史=sessions(id,title_auto)，title 即总结；快捷=skills 中 kind=module；执行=/api/skills/test(skill,live:true,params:{})；清对话=/api/sessions/clear(保留 id)。

**红线**：codexd.py MD5 未变（0f041c32c65d64e7f7a58dc899384a62）、NUL=0（512650=512650）；index.html MD5 未变（5db54b7b5c302912f9a35d5d3764c13f）；RuntimePayload.VERSION 保持 173；缓存命中不动（本机搜索/快捷指令零 token）。

**验证**：assembleDebug BUILD SUCCESSFUL（仅 deprecation 警告）；aapt versionCode=64/versionName=4.2.0-native-tool-slots；包内 codexd.py/index.html MD5 与基线一致；dex 含 SlotPanels/SearchPanel/TaskPanel/AppMatcher/fetchPanelData/panelFavorites/panelShortcuts/runShortcutViaWeb//api/sessions/clear；init.gradle 已恢复。

**产物**：LumetroLauncher3-v4.2.0-native-tool-slots-20261213.apk（197549786 字节，MD5 05e5983de0e2f83f19fe21f1848823e2）；旧 v4.1.0 包已清理。

**待实机验证**：①本机搜索槽输入拼音/九键实时出应用、点击启动、输入框在底部且弹键盘；②手机控制上半部三 tab 能拉到收藏/历史/快捷数据（依赖 WebView api() 已鉴权）、复用填输入框/续开会话/执行快捷指令；③下半部任务对话与输入框位置正常；④离开再进手机控制会话不重建但对话已清空；⑤快捷指令执行零 token。

---

## v4.3.0-slot-lock-custom（2026-12-13 14:19）

**需求**：①始终默认进入本地搜索，且该模式支持工作台应用匹配映射；②AI对话锁纯对话、手机控制锁 device，两槽单独精简界面（移除不必要按钮/设置项）；③全能模式改为自定义模式（真正完整 WEB 端），模式名支持自定义；④四槽完全隔离（会话管理等），API 尽量独立做到真多开。

**关键决策（用户拍板）**：API 独立选「通道隔离即可」（后端凭据是全局单例 auth.json 的 OPENAI_API_KEY + config.toml 的 base_url，/api/chat 请求体不含 key/url，无法按会话隔离；强行 per-session 需改 codexd.py 红线，否决）；模式名自定义选「底部按钮长按弹输入框」；本轮立即实施构建。

**改动**：
- `WebConsoleActivity.java`：
  - 默认槽 `activeSlot 1→0`（本机搜索）。新增 `preloadBackendCarrier()`：槽0是原生面板无 WebView，但后端启动链 startLocalBackendAndOpen/openConfiguredBackend 依赖 `web.loadUrl`，故预载槽1(AI对话)作鉴权载体并令 web 指向它，可见性仍停在槽0；两处启动入口加 web==null 兜底。
  - `SLOT_MODES` 槽3 `full→custom`；`SLOT_LABELS` 槽3 改「自定义模式」，`slotLabel(i)` 从 SharedPreferences(`custom_slot_name`) 读自定义名。
  - `showRenameSlot3Dialog()`：长按槽3按钮弹输入框改名，本地保存 + `applyCustomSlotNameToWeb()` 同步 modeDefs.custom.name（onPageFinished 槽3 也补注入）。
  - `injectSlotChrome()`：槽1锁 chat、槽2锁 device——注入 <style> 隐藏 #modeBtn/#modeMenu/#promptModeSeg/#customCapsBar，覆盖 window.setWorkMode 强制本槽模式（忽略页面切模式请求）；槽3 custom 完整 Web 不锁。修掉一个 JS 行注释 `//` 吞掉同行后续代码导致锁定失效的 bug（改 Java 侧注释）。
  - prefill 流向：onCreate/onNewIntent 里默认槽0时把工作台 prefill（拼音/应用 token）导入 `searchPanel.setQuery()` 触发本地应用匹配映射，不切槽1、不灌 Web；onWindowFocusChanged/switchSlot 按活动槽聚焦（槽0聚焦原生搜索框）。
  - switchSlot 切到 Web 槽加 revealWeb()（后台预载槽 alpha=0，避免切到短暂黑屏）。
  - `SlotPanels.SearchPanel.setQuery()`：导入预填 token 并即时匹配。
- 版本：versionCode 64→65，versionName 4.3.0-slot-lock-custom。

**红线**：codexd.py MD5 未变（0f041c32c65d64e7f7a58dc899384a62）、512650 字节无 NUL；index.html MD5 未变（5db54b7b5c302912f9a35d5d3764c13f）；RuntimePayload.VERSION=173；缓存命中不动（新增均为运行时 JS 注入/原生面板，零 token）。

**验证**：assembleDebug BUILD SUCCESSFUL（仅 deprecation 警告）；aapt 版本 65/4.3.0-slot-lock-custom；包内 codexd.py/index.html MD5 与基线一致；dex 含 injectSlotChrome/preloadBackendCarrier/focusActiveSlotInput/showRenameSlot3Dialog/applyCustomSlotNameToWeb/setQuery/custom_slot_name；init.gradle 已恢复。

**产物**：LumetroLauncher3-v4.3.0-slot-lock-custom-20261213.apk（197552142 字节，MD5 2af39c35bd5d6416f539faebba9c41e6）；旧 v4.2.0 包已清理。

**待实机验证**：①默认进本机搜索、键盘弹在原生搜索框、工作台拼音 prefill 能触发应用匹配；②槽1切模式按钮消失且模式锁 chat、槽2锁 device、侧栏无关入口精简；③槽3长按改名即时生效且 Web 侧模式名同步；④四槽切回不丢会话/滚动；⑤后端启动无 NPE（web 载体兜底）。

**未做（如实记录）**：API 按槽独立凭据未实现（后端单例限制，用户选通道隔离）；「对话后一键固化为快捷指令」气泡按钮未做（需改 index.html 红线，沿用 v4.2 的模块 DIY 来源）。

---

## v4.4.0-search-shortcuts-bench（2026-12-13 14:50）

**需求**：①手机控制锁定在手机控制模式（复核保持）；②本机搜索模式监控输入框字母，在**底部工作台浮层**实时应用匹配，而不是在槽0面板上方显示；③移除槽0上方应用结果界面，改为快捷界面——对应九键面板的「长按快捷键」绑定。

**根因**：v4.2/v4.3 把应用匹配结果画在本机搜索原生面板内（SearchPanel.renderResults），与历史工作台浮层匹配（AiConsoleClient.appQuerySink → matchAppsFromAiQuery）割裂；且面板上方被应用列表占满，没有承载九键长按快捷绑定的快捷界面。

**改动**：
- `SlotPanels.SearchPanel`：移除应用结果列表（resultList/ScrollView/AppMatcher 渲染/ apps 字段），上方改为「快捷界面」——两列网格展示 0-9 中已绑定按键（`KeyboardKeyBindings.Companion.getInstance(c).getAllBindings()`），点击触发；tab 首项「应用」改「快捷」。
- 输入框 TextWatcher：`afterTextChanged` 提取末尾 token（`trailingToken`：末尾连续字母/数字/汉字、去所有空白、小写）→ `host.submitAppQuery(token)`；失焦/onNewIntent prefill 同样回传。应用匹配结果不再在面板内显示，改由工作台底部浮层显示。
- `WebConsoleActivity.slotHost` 新增 `submitAppQuery(String)` → `AiConsoleClient.submitAppQuery`，与 Web 槽共用同一条 appQuerySink 通道。槽0 不再喂应用列表（删 setApps 调用）；setQuery 导入 prefill 后驱动工作台匹配。
- `AppListPanel`（Kotlin）新增 `@JvmStatic executeBindingForShortcut(ctx, binding)`：复用 launchBinding 全部分支（APP/SHORTCUT/CUSTOM/BUILTIN），放在 Kotlin 侧规避 BUILTIN 里 PinPoolFloating 默认参数 / TriggerSide object 的 Java 互操作坑。SlotPanels 点击格子调用它。
- 手机控制锁 device：injectSlotChrome slot2→device 保持不变（本轮未触碰）。
- 版本：versionCode 65→66，versionName 4.4.0-search-shortcuts-bench。

**红线**：codexd.py MD5 未变（0f041c32c65d64e7f7a58dc899384a62）、512650 字节无 NUL；index.html MD5 未变（5db54b7b5c302912f9a35d5d3764c13f）；RuntimePayload.VERSION=173；缓存命中不动（纯原生/运行时，零 token）。

**验证**：assembleDebug BUILD SUCCESSFUL（修了 2 处 Kotlin/Java 互操作编译错：KeyboardKeyBindings.Companion.getInstance、Binding.getLabel/getType）；aapt 版本 66/4.4.0-search-shortcuts-bench；包内 codexd.py/index.html MD5 与基线一致；dex 含 executeBindingForShortcut/renderShortcuts/trailingToken/submitAppQuery；init.gradle 已恢复。

**产物**：LumetroLauncher3-v4.4.0-search-shortcuts-bench-20261213.apk（197554006 字节，MD5 36eee4aa8ecc5d963f44972923e65aaf）；旧 v4.3.0/v4.2.0 包已清理。

**待实机验证**：①本机搜索输入拼音/九键字母，工作台底部浮层实时出应用匹配（面板上方不再显示应用列表）；②上方快捷界面显示 0-9 已绑定长按快捷键、点击正确触发（含内置动作）；③失焦/切槽工作台匹配清空；④手机控制模式仍锁 device、切模式按钮消失；⑤槽0 prefill 导入后工作台立即匹配。

---

## v4.5.0-shortcut-migration（2026-12-13 15:14）

**需求澄清+决定**：用户澄清上轮「快捷对应九键长按」的本意是「快捷键**设置方式共用**」（同一份数据/机制），而非把九键绑定直接搬来显示。最终决定：**整个移除九键长按快捷功能**，把设置+触发能力整体迁到本地搜索「快捷」栏；具体设置交互由助手决定。

**根因**：v4.4 把快捷栏做成「展示九键已绑定项」，入口仍在九键长按（AppListPanel 设置键长按管理浮层 + 数字键长按执行 + WorkbenchOverlay 单键设置），两套入口并存、职责不清；用户要单一入口——快捷栏本身即可设置。

**改动**：
- 新增 `ShortcutBindingEditor.kt`（Kotlin 自包含 Dialog 编辑器）：0-9 槽位列，每键可设「应用（PackageManager 真实查询，带搜索过滤）/ 快捷方式（action|extra）/ 内置动作（屏幕取字·剪贴板取字·Pin池）/ 自定义 Intent（action/data/package/category）/ 清除」。读写共用 `KeyboardKeyBindings` 单例，写后回调刷新。执行仍走 `AppListPanel.executeBindingForShortcut`（含 BUILTIN 的 PinPoolFloating/TriggerSide，Kotlin 侧规避互操作坑）。
- `SlotPanels.SearchPanel`：快捷栏加「⚙ 设置」按钮 + 格子长按进入编辑器；`renderShortcuts()` 改 public 供保存后刷新；提示语改「点右上⚙ 设置」；Host 新增 `openShortcutEditor()`。
- `WebConsoleActivity.slotHost`：实现 openShortcutEditor → ui.post 打开编辑器（回调 searchPanel.renderShortcuts）。
- 九键长按快捷功能移除：
  - `AppListPanel.createDigitKey`：`isLongClickable=false`，去掉长按执行 launchBinding/onKeyLongPress 与键帽绑定 label，回归纯 T9 输入。
  - `AppListPanel.createSettingsKey`：去掉长按 showManageBindingsDialog。
  - `LandscapeWorkbenchOverlay` / `WorkbenchOverlay`（两处）：`onKeyLongPress` 置 null，断开外部绑定设置入口。
  - showManageBindingsDialog/launchBinding/showDigitBindingDialog 等成为无调用者的死代码（保留定义，未删大片 UI 以免引入风险；用户不可达即功能已移除）。
- 版本：versionCode 66→67，versionName 4.5.0-shortcut-migration。

**红线**：codexd.py MD5 未变（0f041c32c65d64e7f7a58dc899384a62）、512650 字节无 NUL；index.html MD5 未变（5db54b7b5c302912f9a35d5d3764c13f）；RuntimePayload.VERSION=173；缓存命中不动（纯原生/运行时，零 token）。

**验证**：assembleDebug BUILD SUCCESSFUL（仅 deprecation 警告）；版本 67/4.5.0-shortcut-migration；包内 codexd.py/index.html MD5 与基线一致；dex 含 ShortcutBindingEditor 全套方法（pickApp/queryApps/pickBuiltin/inputCustom/inputShortcut/clearBinding）；init.gradle 已恢复。

**产物**：LumetroLauncher3-v4.5.0-shortcut-migration-20261213.apk（197562586 字节，MD5 2c6a74508ecb1b7522fd1139878d2c26）；旧 v4.4.0 包已清理。

**待实机验证**：①本地搜索「快捷」栏点⚙能打开编辑器，绑定应用后快捷栏立即出现该项、点击启动；②应用搜索过滤、内置动作、自定义 Intent、清除均正常；③九键数字键长按不再触发任何快捷、键帽无绑定文字、⚙键长按不再弹绑定管理；④设置既能从「⚙设置」进入也能长按格子进入；⑤红线资产与零 token。

---

## v4.6.0-physical-frontends（2026-12-13 15:49）

**需求**：纯对话（槽1）、手机控制（槽2）彻底锁死模式，目前仍受新建会话影响；用户拍板「物理隔离·两份独立 HTML」，立即构建。

**根因（关键）**：v4.3 只覆盖 `window.setWorkMode`，但有四条路径绕过——① `newSession()`→setWorkMode("chat")；② `openSession()`→setWorkMode(s.mode)；③ **`applyRemoteMeta()` 第2580行 `workMode=wantMode` 直接给变量赋值**（任何函数覆盖都拦不住）；④ 启动恢复 setWorkMode(s.mode)。且 workMode 写进后端会话 meta + localStorage(cx.workMode) 共享，新建/切会话后轮询把 mode 推回来。表面覆盖治标不治本。

**改动（物理隔离，用户选 B）**：
- 从 index.html 派生两份自包含独立前端（370KB，无外链）：
  - `assets/payload/codexweb/ui/chat.html`：4 处 workMode 赋值全部焊死为 "chat"（1531 初值/1532 兜底/2583 applyRemoteMeta 忽略远端 mode/2833 setWorkMode 连参数 mode 一起覆盖，使写进会话 meta 的也是 chat）；首段 `</style>` 后注入 CSS 隐藏模式切换 UI（#modeBtn/#modeMenu/#promptModeSeg/#customCapsBar 等）。
  - `assets/payload/codexweb/ui/device.html`：同上焊死为 "device"。
  - 鉴权段（token/cxkey→localStorage→X-CX-Key header）、api()、全部业务代码原样保留 —— 一比一复刻能力不丢。
  - 修复首版 bug：曾误对 `const wantMode` 赋值会抛 TypeError，改为直接写 workMode；去掉 IIFE 外无效的 JS 补丁（IIFE 内函数外部访问不到），UI 隐藏改 CSS。node --check 语法校验通过。
- `WebConsoleActivity.configureWeb` 的 WebViewClient 新增 `shouldInterceptRequest`：只拦主文档（isForMainFrame + path=/ 或 /index.html + GET），用捕获的 `slotIdx` 判断——槽1→assets chat.html、槽2→assets device.html、槽3→放行后端 index.html；iframe/API 请求一律放行。请求 URL 仍是 `http://127.0.0.1:8123/?token|cxkey=...`（同源，鉴权与 /api/ 全正常），仅替换主 HTML 内容。
- 未改任何 loadUrl（URL 与原来一致）；v4.3 的 injectSlotChrome 运行时锁保留作双保险（无害）。
- 版本：versionCode 67→68，versionName 4.6.0-physical-frontends。

**为何不碰 codexd.py / RuntimePayload**：采用 assets 拦截方案，无需给后端 STATIC 加路由；新前端从 APK assets 直接读（getAssets().open），不依赖 payload 数据目录解压，故 VERSION 保持 173 也生效。

**红线**：codexd.py MD5 未变（0f041c32c65d64e7f7a58dc899384a62）、512650 字节；index.html MD5 未变（5db54b7b5c302912f9a35d5d3764c13f）；RuntimePayload.VERSION=173；缓存命中逻辑零改动（未碰 codexd.py 任何行）；新增前端零 token 结构变化。

**验证**：assembleDebug BUILD SUCCESSFUL；版本 68/4.6.0-physical-frontends；包内 codexd.py/index.html MD5 与基线一致；包内含 chat.html(1bbd15ed...)/device.html(8b868919...)；node --check 两份前端 JS 语法通过；dex 含 shouldInterceptRequest/isForMainFrame/两前端路径字符串；init.gradle 已恢复。

**产物**：LumetroLauncher3-v4.6.0-physical-frontends-20261213.apk（197836004 字节，MD5 dea189cb2fcb5fee9a9bb8041846935c）；旧 v4.5.0/v4.4.0 包已清理。

**待实机验证**：①槽1 UI 无模式切换入口、任意路径（新建/打开/切会话、后端 meta 变化、重启）后恒为纯对话；②槽2 恒为手机控制；③槽3 自定义完整 Web 可自由切模式；④三槽鉴权正常（token/cxkey 未被拦截破坏）、/api/ 请求正常；⑤切槽不串模式。

**若需进一步**：真物理隔离下两前端仍共享 localStorage(cx.workMode)——但各前端已把 workMode 焊死并每次写回锁定值，互相覆盖无效；如需连会话 meta.mode 也按槽隔离（避免槽3 改 mode 影响槽1/2 会话记录），可在 openSession/newSession 层做 meta.mode 清洗（本轮未做，因焊死已满足"锁死模式"诉求）。
