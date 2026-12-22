# 交接文档 · 新会话继续开发必读

> 给**接手的新会话（AI）**看。目标：拉代码后**原封不动**接着当前进度继续。
> 配套：`WORKLOG.md`（逐版本完整改动/诊断/验证/回退记录，仓库根目录，诊断前务必先扫相关版本段）、`README.md`（项目功能全貌）。
> 最后更新：**2026-12-22 11:22**，当前版本 **v7.01-ime-insets-root-fix / versionCode 239**。
> ⚠️ 新会话第一件事见 **§0**；**v7.01 分享卡已推送成功并补记 WORKLOG**，无待推事项。

---

## 0. 一句话现状（接手先看这里）

LumetroLauncher3 是基于无障碍服务的 Android 第三方桌面，内置 CodexWeb AI 对话 sidecar（proot + Alpine + Python 后端 + WebView，直连 DeepSeek）。当前迭代重点已从"视觉闭环/任务记录"转向**浮层交互体验**：把搜索/AI对话/模式做成**真·系统浮层**（TYPE_APPLICATION_OVERLAY），覆盖在任意前台应用上方；HOME 恢复为**纯壁纸空白桌面**；修键盘避让、系统键收浮层。

### 当前交付状态（v7.01，已交付完毕）

| 项 | 值 |
|---|---|
| APK | `/workspace/Lumetro-v7.01-ime-insets-root-fix.apk` |
| 大小 / MD5 | 198,239,696 字节 / `7949baff39a46a2e82f83e5644a6f9b6` |
| 版本 | versionCode 239 / `7.01-ime-insets-root-fix` |
| 签名 | SHA-256 前缀 `6cf443dc`，**可覆盖安装**（无需卸载旧版） |
| 后端红线 | `codexd.py` MD5 `a5680a0d9200e7c520fa5cfa95804150`（包内=源码，未动） |
| 分享卡 | 2026-12-22 11:22 系统分享面板推送成功（`shared to user-selected app`），文件卡片兜底 |
| 旧包 | v7.00 及更早 `/workspace/*.apk` 已清理，只留 v7.01 |
| WORKLOG | 已记录到 v7.01（含本次推送补记） |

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

### 2.2 呼出与收起
- **呼出**：上滑工作台 / 点搜索键 → `WorkbenchOverlay.resetToLocalSearch()` → 优先 `WebConsoleActivity.summonFloat(0)`，无实例才冷启动 `startActivity`；异常**不回主页**。
- **复位**：浮层已存在时再点搜索键 → 槽0 去 `showingConsole` 门槛，强制 `searchPanel.clearInput()` + `focusAndForceImeFloat()`（SHOW_FORCED + 最多 5 次重试），重焦光标弹键盘 → 触发底边上抬。
- **收起**：返回/音量/HOME/电源键、锁屏、关机广播、点窗外、启动应用/快捷/任务流（`hideFloatForOutsideAction()` / `launchBinding()` 开头调 collapseFloat）统一 `collapseFloat()`；**音量键不消费，保留音量调节**。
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

### 5 块 Python 符号红线（`codexd.py`，AST 行切片 + md5[:8]，2026-12-22 实测）

| 符号 | 当前哈希 |
|---|---|
| `CTX_CONTRACT` | `b015910e` |
| `DEVICE_ACTIONS` | `1bc5cb5d` |
| `device_validate` | `c1b117e9` |
| `AGENT_ACTIONS` | `e0ef5eda` |
| `AGENT_DECIDE_PROMPT` | `a37c9d07` |

> 以**整体 `codexd.py` MD5 = `a5680a0d...` 为最高红线**；只要整体 MD5 不变即视为未破红线。（旧文档里 `28c7ce1d`/`a77883b5` 是历史基线，已过时；改动后以实测为准并核对整体 MD5。）

校验脚本（每次改后端后必跑）：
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

## 8. v7.01 待实机验收（用户正在做）

> 务必装 **v7.01** 再测，用户此前截图中状态栏 10:58 早于 v7.00 构建 11:09，测的是旧包。

1. 点搜索框弹键盘，「搜索/对话/模式」底边抬到键盘之上不被工具栏压住、顶边不动。
2. 浮层在时再点搜索 → 光标自动聚焦、键盘弹出、底边上抬。
3. 返回/音量/HOME/电源键、锁屏、关机均收浮层；音量调节照常不被吞。
4. HOME 回壁纸空白桌面无浮层。
5. 上滑工作台只呼出浮层不回主页。
6. 若 ① 仍不避让：抓 `AiFloat` 日志 `ime insets=` 值，为 0 则该 ROM 不给浮层分发 IME insets，需改走反射/Activity 探针，以日志为准再定。

---

## 9. GitHub 仓库信息

- 远端：`https://github.com/oldhoho/LumetroLauncher3.git`（注意 oldhoho；README 里旧 queuejw 是移植来源）。
- token（skill 脚本，禁止明文）：`source /root/.codebuddy/skills/github-connector/scripts/get_token.sh github`，然后 `git push https://oauth2:${GITHUB_TOKEN}@github.com/oldhoho/LumetroLauncher3.git`。
- **推送状态（2026-12-21 19:58）**：✅ 已推到 `ce7d9ce`（v6.59–v6.84 + README 重制 + PAT 推送补记）。
- ⚠️ **v6.85–v7.01 的改动当前仍在工作区未提交**（`git status` 可见 AndroidManifest / WebConsoleActivity / MainActivity / WorkbenchOverlay / AppListPanel / SidebarAccessibilityService / accessibility_service_config.xml / build.gradle.kts / WORKLOG.md 等 M 状态）。新会话如需入库，先 `git add -A && git commit -m "v6.85-v7.01: 真系统浮层+空白主页+键盘避让根治+系统键收浮层"` 再推。
- 备注：agent-gateway 的 OAuth token（`ghu_`）对 git receive-pack 与 LFS 上传均 403，须用有 repo 写权限的经典 PAT（`ghp_`）；克隆用默认 OAuth token（读权限够）。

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
