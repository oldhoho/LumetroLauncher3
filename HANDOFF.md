# 交接文档 · 新会话继续开发必读

> 这份文档是给**接手的新会话（AI）**看的。目标是：拉取代码后**原封不动**接着当前进度继续。
> 配套：`WORKLOG.md`（逐版本完整改动/诊断/验证/回退记录，仓库根目录，务必先扫一遍）、`README.md`（项目功能全貌）。
> 最后更新：**2026-12-19 22:52**，当前版本 **v6.58.0-manualrec / versionCode 196**。
> ⚠️ 新会话第一件事见 **§0 的「新会话立刻要做」**：推 v6.58.0 分享卡（旧 §8 里 v6.19 的信息已过时）。

---

## 0. 一句话现状（接手先看这里）

LumetroLauncher3 是一款基于无障碍服务的 Android 第三方桌面，内置 CodexWeb AI 对话 sidecar（proot + Alpine + Python 后端 + WebView，直连 DeepSeek）。当前正在迭代**手机控制（device 槽）+ 任务记录/回放 UI + 手动编程录制**。

### 🔴 新会话立刻要做：推送 v6.58.0 分享卡

上一会话因为 **compact 后 device 工具未重新注入**，分享卡一直推不出去（详见 §8）。用户已开新会话。**新会话请按下面原样推**：

```
# 工具（会话启动时动态注入的主工具，非 deferred，ToolSearch 可能搜不到但主工具列表里有）：
mcp__workbuddy_device__mobile.share_files
# 若主工具名不同，先 ToolSearch "mobile share files" 找准确名

files: [{ isBinary:true, name:"Lumetro-v6.58.0-manualrec.apk", source:"sandbox", uri:"/workspace/Lumetro-v6.58.0-manualrec.apk" }]
title: "Lumetro v6.58.0-manualrec 安装包（apk，直接安装）"
text:  "v6.58.0-manualrec (196) 手动编程版：任务记录页移除流程审查与日期；历史记录旁新增「手动编程」按钮，点出录制悬浮球，可录制启动应用/点击/输入/滑动/长按/长按拖动/双指/三指，再点悬浮球结束即归档到快捷列表并支持微调。红线五符号与 system 前缀零改动，缓存零归零。debug签名(10f78c03)，装前卸载旧版。整包 MD5 13bfec708b8699afdb7befc1cb35679f。"
```

- **APK 已就绪**：`/workspace/Lumetro-v6.58.0-manualrec.apk`，190M，真实 APK，MD5 `13bfec708b8699afdb7befc1cb35679f`，versionCode 196 / `6.58.0-manualrec`，debug 签名 `10f78c03...`（需卸载旧版再装）。**交付方式是裸 apk 直推，不套 zip、不分卷**（用户已明确，见 WORKLOG 顶部）。
- 推成功标志：返回 `shared to user-selected app`。若返回 `not found in deferred tools index`，见 §8 排查法（新会话握手可能又超时）。
- 若仍推不出去：用文件卡片交付同一 APK（`/workspace/Lumetro-v6.58.0-manualrec.apk`），内容一致。

### v6.53–v6.58 演进速览（详细见 WORKLOG.md）

| 版本 | versionCode | 内容 |
|---|---|---|
| v6.53 | 191 | 耗电基线测量（PowerBaseline）+ 桥接导出，只采集不改行为 |
| v6.54 | 192 | device/poll 自适应退避省电约 75%（空闲 14400/h→3646/h），任务期仍 250ms |
| v6.55 | 193 | 任务记录界面主题统一 + 「搜索经验」改名「任务经验」 |
| v6.56 | 194 | 任务记录改左侧汉堡抽屉 + 启动器设置风格 |
| v6.57 | 195 | 归档收紧为收藏回放 + 回放指示器可打断 + 经验折叠 + 清空二次确认 |
| **v6.58** | **196** | 移除流程审查与日期 + 新增「手动编程」录制悬浮球（getevent 采手势归档快捷列表） |

- **首要红线**：缓存命中率（见 §3）。**任何改动都不得抬高 token 成本 / 破坏前缀缓存**，除非用户明确授权"彻底修"并接受一次性 cache miss 重算基线。codexd.py 五符号与 4599 字节 system 前缀逐字节不可动（MD5 恒为 `a5680a0d...`）。

### v6.58 待实机验收（用户正在做）
1. 点「历史记录」旁「手动编程」出录制悬浮球、开始录制；
2. 正常操作手机（启动应用/点击/输入(长按球插入)/滑动/长按/拖动/多指）后点悬浮球结束，流程归档到快捷列表；
3. 快捷列表点按可回放、长按可微调步骤；
4. 任务归档无「流程审查」、条目无日期时间；
5. 搜索/发送/回放既有功能零回归；
6. **重点**：确认 Shizuku `getevent` 在本机（vivo）能读到触摸、坐标正确、多指识别生效（无障碍服务无 onTouchEvent、全屏浮层会吞触摸，故走 getevent 读 /dev/input；个别机型无 BTN_TOUCH 或不给读权限则手势记录不到，但悬浮球开停/文字/包名步骤仍可用、既有功能不受影响）。

---

## 1. 四槽架构（理解缓存的前提）

AI WebView 里按用途分 4 个槽，槽位隔离以省 token：

| 槽 | 用途 | 特征 |
|---|---|---|
| 槽0 | 本地搜索 | 不联网 |
| 槽1 | 纯对话 | 普通问答 |
| 槽2 | **手机控制（device）** | 视觉闭环，当前迭代重点 |
| 槽3 | 完整 Web | 通用浏览 |

手机控制链路（务必记住，诊断问题沿这条线走）：
```
send() → /api/chat → _run_device() → DEVICE_Q → DevicePump → DeviceBridge → PhoneControl.execute() → _vision_agent_loop()
```
主编排（产出 steps）+ 视觉闭环（看一步→做一步→反馈一步）两段式。视觉闭环用 append-only 消息历史保证 AI"屏幕记忆"连续并命中 DeepSeek 前缀缓存。

---

## 2. 构建流程（照抄即可，含所有坑）

```bash
cd /workspace/LumetroLauncher3
# 坑1：init.gradle 与 FAIL_ON_PROJECT_REPOS 冲突，构建时必须临时移走，trap 恢复
mv /root/.gradle/init.gradle /root/.gradle/init.gradle.bak 2>/dev/null || true
trap 'mv /root/.gradle/init.gradle.bak /root/.gradle/init.gradle 2>/dev/null || true' EXIT
# 坑2：签名为 debug.keystore 转 PKCS12，别名/密码固定
export KEYSTORE_FILE=/root/.android/debug.keystore
export KEYSTORE_PASSWORD=android
export KEY_ALIAS=androiddebugkey
export KEY_PASSWORD=android
./gradlew :app:assembleRelease --no-daemon
```

- 产物：`app/build/outputs/apk/release/app-release.apk`（约 190MB，因 `rootfs.gztar` 在包内 STORED 不压缩）。
- 环境：JDK 17 + Android SDK 34 / build-tools 34.0.0 / NDK 27.0.12077973 / cmake 3.22.1（沙箱已装好）。代理 CA 已导入 JDK 信任库；如 HTTPS 握手失败，用 `GRADLE_USER_HOME=/tmp/gradle-user-home` + 腾讯镜像。
- 校验版本：用 `aapt2 dump badging <apk> | grep versionCode`（`aapt`/`keytool` 对 v2 签名不适用）。
- 校验签名：`apksigner verify --print-certs <apk>`，SHA-256 前缀必须是 `3d92012d...`，否则覆盖安装会因签名冲突失败。

### 产物交付红线（用户长期硬性要求）
- **单个交付文件 ≤ 20MB**。APK 181~190MB 必须裸字节分卷：`split -b 18m <apk> <prefix>.part.`，合并 `cat prefix.part.* > out.apk`，并在 WORKLOG 记录每片大小、顺序、合并后 MD5。
- 历史分卷目录：`/workspace/split_v619/`（v6.19，11 片，合并 MD5 与整包一致）。

---

## 3. 缓存红线（最高优先级，别踩）

DeepSeek 前缀缓存只命中**从开头连续逐字节稳定**的前缀。动态屏幕数据每轮变化，必须放在 append-only 的新 user 段，不能混进 system 前缀。

### 5 块 Python 符号红线（AST 节点行切片 + 末尾换行 + md5[:8]）
文件：`app/src/main/assets/payload/codexweb/codexd.py`

| 符号 | 必须哈希 |
|---|---|
| `CTX_CONTRACT` | `b015910e` |
| `DEVICE_ACTIONS` | `28c7ce1d` |
| `device_validate`（函数定义） | `c1b117e9` |
| `AGENT_ACTIONS` | `e0ef5eda` |
| `AGENT_DECIDE_PROMPT` | `a77883b5`（v6.14 从 `e2e12ebd` 一次性更新，用户已授权） |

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
print(found)  # 必须与上表逐个相等
```
- 另：`ui/index.html` 当前 md5 前缀 `5c02b901`（v6.17 改过日志去重，早期基线 `5db54b7b` 已失效）；v6.18 只复核了 5 块 Python 符号，未单独报 index.html 新基线，如需确认以当前值为准。
- 改动原则：改 user 段尾部、本地判定逻辑、原生 UI → 零 cache miss；改 system 前缀 / prompt / 5 块红线 → 必须先问用户。

---

## 4. 关键文件地图

| 文件 | 职责 |
|---|---|
| `app/src/main/assets/payload/codexweb/codexd.py` | 后端主副本，主编排 + 视觉闭环 + 反馈包导出全在这里；红线集中地 |
| `app/src/main/assets/payload/codexweb/ui/{chat,index,normal,device}.html` | 4 个前端，SSE step 日志结构一致，改动必须 4 个同步 |
| `app/src/main/java/ru/queuejw/lumetro/web/WebConsoleActivity.java` | WebView 宿主、反馈包导出、JS 桥 |
| `app/src/main/java/ru/queuejw/lumetro/web/AppNameResolver.kt` | 应用名→包名解析（含蓝心小V口语意图映射） |
| `app/src/main/java/ru/queuejw/lumetro/ai/PhoneControl.kt` | 手机控制执行 + 软键盘/发送键提示 |
| `app/src/main/java/ru/queuejw/lumetro/inspire/AccessibilityNodeManager.kt` | a11y 树采集 + 无文字图标位置语义推断 |
| `app/src/main/java/ru/queuejw/lumetro/components/core/ai/AiLogOverlay.kt` | 悬浮日志层，`phaseIcon()` 做阶段指示（左侧图标） |
| `app/src/main/java/ru/queuejw/lumetro/ai/AiConsoleClient.kt` | `pushWebLog` 把 Web 日志推到悬浮层 |
| `app/build.gradle.kts` | 版本号/签名 |
| `WORKLOG.md` | **逐版本完整记录**，诊断前先读相关版本段 |

---

## 5. 视觉闭环最新机制（v6.13–v6.19 演进）

- **v6.13 append-only**：`agent_messages = [{"role":"system","content":AGENT_DECIDE_PROMPT}]`，每轮只 append"上一步反馈 + 当前屏"，历史前缀稳定 → 命中率从 ~60% 跃到 ~80%。`hist_cursor` 指向已消费位置。
- **v6.14 tailcut**：源头提示词禁止 JSON 后输出尾巴；本地 `json.JSONDecoder().raw_decode` 取首个 JSON；trace 记 `assistant_raw`。修尾部"等等…"污染历史导致的复读死循环。
- **v6.15 iconhint**：a11y 位置语义推断无文字图标——"输入行同排最靠右者"标"疑似发送键·输入行最右，发消息优先 tap 它"。
- **v6.16 enternudge**：反转优先级——发消息优先 tap 疑似发送键，仅当该项不存在才用 `key ENTER`；ENTER 后注入条件式本地提示防假成功。
- **v6.17 livesync**：SSE step 序号去重（`__logLastI` + job 变化重置 `window.__logCurJob`，注意不能在 `start` 分支重置，会被重放触发）；decide 改将来时预告；决策异常最多 3 次重试（退避 0.6/1.2s，复用同一 `agent_messages`）；反馈包导出 error/out。
- **v6.18 logsync**：每个动作原来连发 3 条 step（decide 预告→do 动作→observe 整屏 OCR），observe 最后发且覆盖左侧指示 → 长期卡"查看中"。修法：①决策前 emit 一条 `think`（"🧠思考下一步"）消除思考空白；②observe 的 out 从 `screen[:4500]` 砍成一行概览（完整屏仍在 user 段和 va_trace）；③前端按 `data.action`（`agent_think`/`agent_decide`/`agent_do_*`/`agent_observe`）分派，observe 不覆盖左侧指示；④`phaseIcon()` 预告显示"🤔准备中"、新增"↕️滑动中"。
- **v6.19 firsthint**（当前）：主编排首轮 user_prompt 追加 appHint（本机真实包名，来自 `ctx.injections` 里 kind 含"本机应用参考"的项）+ "只选标注有桌面启动入口的包/别用印象默认包名"；retry 分支保留强提示但删去重复 appHint。system 前缀零改动。

### 反馈包诊断法（用户每次上传都要求用真实数据说话）
反馈包是**文本格式**（不是纯 JSON），上传在 `/root/uploads/`。用 grep/sed 分段读，重点看：
- `=====` 段落标题、`------ 轮次` 时间戳、`-- 决策轮` 数、命中率 `命中率=xx%`、`主编排/规划阶段` token 条数、`【往返】`/`【本地处理记录】` 段、是否出现 `决策失败✗ 原因=` / `首次执行失败`。
- 判断"是否网络故障"：看任务成败、有无 `attempt`/超时/空返回、输出 token 是否正常。**别猜，用数据。**

---

## 6. 用户协作习惯（务必遵守）

- 指令简短直接，默认你已理解上下文并直接执行。
- **术语要对齐**：曾纠正过 cheap / dog hole / white frame / "从二轮开始"等理解偏差。不确定就先复述确认。
- **每轮改动都要产出可安装 APK**：构建 → 清理旧安装包（`/workspace/LumetroLauncher3-v6.*.apk` 只留最新）→ 写 WORKLOG → 推送分享卡 → MD5/分卷。
- 要求**用代码和真实数据验证结论**，不接受凭空推测。
- 缓存命中率是首要红线，拒绝任何抬高 token 成本的改动。

---

## 7. 版本历史速查（详见 WORKLOG.md）

v6.9.0(框架骨架) → v6.10.x(解析守卫/提示词瘦身/图标进视野/蓝心小V包名映射) → v6.11/12(flood 防呆，先救后用) → **v6.13(append-only 记忆)** → v6.14(tailcut) → v6.15(图标语义) → v6.16(ENTER 兜底) → v6.17(实时日志去重+决策重试) → v6.18(日志指示匹配动作) → **v6.19(appHint 前移首轮，当前)**。

版本号位置：`app/build.gradle.kts` 第 38–39 行 `versionCode` / `versionName`。每次改动 +1 并取语义后缀。

---

## 8. 分享卡工具问题（开新窗口的直接原因）

> 🔴 **2026-12-19 22:52 更新**：上一会话（本会话）compact 后分享卡工具无法调用，用户开新会话。**新会话直接按 §0 的推送块操作**——那里有 v6.58 的正确工具名和参数。

- **⚠️ 正确的工具名与参数（2026-12-19 日志实证，旧文档的 v6.19 写法已过时）**：
  - 主工具名：`mcp__workbuddy_device__mobile.share_files`（underlay server）；webhook/协议侧记为 `mcp__workbuddy-device__mobile.share.files`。它是**会话启动时动态注入的主工具**，不是 deferred 工具——`ToolSearch` 经常搜不到、放进 `DeferExecuteTool` 会报 `not found in deferred tools index`，但**主工具列表里可能有**。能直接调就直接调，别被"搜不到"误导。
  - 参数（**不是** `paths`，是 `files` 数组，2026-12-19 21:44 成功推送 v6.57 就是用的这个格式）：
    ```
    files: [{ isBinary:true, name:"<apk名>.apk", source:"sandbox", uri:"/workspace/<apk名>.apk" }]
    title: "<标题>"
    text:  "<文案>"
    ```
  - 成功返回：`[{"type":"text","text":"shared to user-selected app"}]`。
  - 交付规范：**裸 apk 直推**（不套 zip、不分卷），`/workspace` 绝对路径，`source:"sandbox"`。

- **现象**：某些会话分享卡工具不可用。设备服务显示就绪，但工具集检索不到；直调/延迟调用/命名变体全部返回"工具不存在 / not found in deferred tools index"。compact 之后尤其容易丢（本会话即如此：`WaitForMcpServers` 全部 ready，但 share 工具始终不在工具集）。

### 根因与排查法（日志实证，务必按此查，别猜"没注入"）
分享卡由宿主在**会话启动时动态注入**的 `workbuddy-device` MCP 服务提供（`.mcp.json` 里没有它，不归该文件管）。可用与否取决于启动握手是否成功，**不是看日志里有没有 `SetServers`**。

完整排查（在沙箱内 `grep`/`python` 日志即可），日志在 `/root/proxy/data/logs/service.2026-12-17*.log`（注意：**要 glob 所有 user/system 日志，只看 system.log 会漏**）：
1. **看注入**：`grep 'SetServers.*device' 日志*` → 会话启动时应有 `servers=[]` 紧接 `servers=[workbuddy-device]`。**有注入不代表可用**。
2. **看握手时序**：grep `workbuddy-device`，跟 `initialize` → `NeedConnect` → `SetConnected` → `tools/list` → `HandleResponse`。
   - ✅ 成功（凌晨 00:02）：`tools/list` 后很快有 `HandleResponse`，随后再无超时。
   - ❌ 失败（本会话 06:39）：`06:39:18 tools/list` 发出 → **`06:40:16 -32001 Request timed out`**（initialize 也超时），直到 `06:45:21` 才有延迟 `HandleResponse`，为时已晚 → 工具没注册进会话 → 检索不到、调用报"不在索引"。
3. **判定**：`tools/list` 超时 = device 工具不可用，与工具名/参数无关（历史成功调用参数就是 paths/text/title）。
4. **沙箱内修不了**：握手由宿主侧 mcpbridge 控制（`control_request`/`NeedConnect`/`SetServers` 都是宿主行为），沙箱内无法让宿主重做握手。唯一办法是**客户端侧重连设备/重启客户端后开新会话**，让宿主重新注入并完成握手。

快速自检一句话：让我"**试着推一下分享卡**"，我真调一次——返回 `shared to user-selected app` 即成功；返回"not found in index"即握手失败（按上面排查）。

- **新会话要做的**：**按 §0 的「新会话立刻要做」块推 v6.58.0**（本节的 v6.19 参数已作废）。先确认工具可用——直接调一次，返回 `shared to user-selected app` 即成功；若返回 not found，再按上面排查法查握手。
- **兜底交付**：APK 可通过产物卡片直接下载安装（内容与分享卡一致）。

---

## 9. 待实机验证（v6.19）

1. 打开蓝心小V首轮直接 `openapp com.vivo.ai.copilot`，不再出现 `✗ com.vivo.agent/assistant`。
2. 主编排 token 因少一步下降，命中率维持 ~80%（5 块红线本版零改动）。
3. 其它任务不退化（appHint 来自本机真实列表、AI 仍自主选择，仅作参考）。
4. 分享卡能成功推送（见 §8）。

**若冷门应用 resolver 没命中**：retry 分支强提示保留，会自动兜底。

---

## 10. GitHub 仓库信息

- 远端：`https://github.com/oldhoho/LumetroLauncher3.git`（注意 oldhoho，README 里旧文写的是 queuejw 移植来源）。
- 推送前需获取 token（skill 脚本，禁止明文）：`source /root/.codebuddy/skills/github-connector/scripts/get_token.sh github`，然后用 `git push https://oauth2:${GITHUB_TOKEN}@github.com/oldhoho/LumetroLauncher3.git`。
- **推送状态（2026-12-19 22:52）**：✅ 已推送到 `7d7dee1`（v6.53–v6.57）。**本次 v6.58 改动刚提交推送**（commit message `v6.58: 手动编程录制悬浮球+getevent手势采集+任务记录页精简`），含 GestureRecorder.kt / TouchTraceReader.kt 新增 + device.html / SidebarAccessibilityService / WebConsoleActivity / build.gradle.kts / WORKLOG.md / HANDOFF.md 更新。新窗口直接 `git clone https://github.com/oldhoho/LumetroLauncher3.git` 即为当前进度。
- **历史推送**：2026-12-19 早些时候 `7d7dee1` = v6.53–v6.57；更早 `4dc6c14` = v6.10–v6.19。
- 备注：agent-gateway 的 OAuth token（`ghu_`）无写权限，本次用的是用户此前提供的经典 PAT（`ghp_`）推送成功；后续若再遇 403，改用有 repo 写权限的 PAT。克隆用默认 OAuth token 即可（读权限够）。

---

## 11. 恢复推送（用户重新授权后执行）

```bash
cd /workspace/LumetroLauncher3
source /root/.codebuddy/skills/github-connector/scripts/get_token.sh github
git push https://oauth2:${GITHUB_TOKEN}@github.com/oldhoho/LumetroLauncher3.git fix-ocr-bridge:main
```
若授权后仍 403，在 CodeBuddy 设置页「连接器」处重新授权 GitHub，确认授予 `oldhoho/LumetroLauncher3` 写权限。
