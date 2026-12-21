# LumetroLauncher

<p align="center">
  <img src="github/banner.jpg" alt="LumetroLauncher" width="720"/>
</p>

<p align="center">
  一款基于无障碍服务的 Android 第三方桌面（Launcher）：<b>底部悬浮工作台 + 本地搜索原生前端 + AI 对话 Web 会话页</b>。<br/>
  交互风格偏 Windows 11 / 锤子科技，AI 后端单 APK 内置，开箱即用。
</p>

<p align="center">
  <img src="https://img.shields.io/badge/version-6.84-blue" alt="version"/>
  <img src="https://img.shields.io/badge/minSdk-24%20%28Android%207%29-green" alt="minsdk"/>
  <img src="https://img.shields.io/badge/targetSdk-34-green" alt="targetsdk"/>
  <img src="https://img.shields.io/badge/license-GPL--3.0-orange" alt="license"/>
</p>

> 由 [queuejw](https://github.com/queuejw) 移植而来，[oldhoho](https://github.com/oldhoho) 持续维护增强。

---

## 🧭 核心架构：本地搜索 + AI 对话双页协作（v6.66+）

启动器把「本地搜索」当作**原生前端**，把「AI 对话」当作**完整的 Web 会话页**，两者各司其职、协同工作：

| 页面 | 角色 | 职责 |
|------|------|------|
| **本地搜索**（槽 0，原生） | 前端入口 | 输入指令、快捷区、任务日志、手机控制、启动器设置——所有操作从这里发起 |
| **AI 对话**（槽 1，WebView） | 会话主体 | 新建/切换会话、SSE 流式显示、继续对话、消息气泡操作——会话只存在于这一页 |

**关键链路**：在本地搜索输入框输入内容 → 点右侧 **➤ AI** 按钮 → 自动跳转到 AI 对话页 → **在该页新建会话** → 用 Web 自己的 `send()` 发出消息并显示回复。整条链路在 Web 会话页内闭环完成，原生侧只负责发起与跳转，不重复消费 SSE。

<p align="center">
  <img src="github/start_1.png" alt="本地搜索" width="360"/>
  <img src="github/settings.png" alt="设置" width="360"/>
</p>

---

## ✨ 主要功能

### 🔍 本地搜索（原生前端 · 主页核心）
- **T9 九键搜索**：拼音首字母 / 全拼 / 英文 / 中文模糊匹配，字母索引分组跳转
- **➤ AI 按钮**：一键把输入内容发到 AI 对话页的新会话，同步跳转并流式显示
- **快捷区 + 任务日志**：常用入口与最近任务时间线同屏，任务结束自动折叠、留存 10 条
- **侧边汉堡栏**：历史/任务记录、启动器设置、诊断反馈统一入口
- **左右滑切标签**：在搜索与工具页间快速切换
- 数字键长按绑定：应用 / 快捷方式 / 自定义 Intent / 内置动作（屏幕取字、剪贴板取字、📌 Pin 池）
- 冻结 / 隐藏 / 黑名单管理

<p align="center">
  <img src="github/app_list.png" alt="应用列表" width="360"/>
  <img src="github/start_icons.png" alt="图标" width="360"/>
</p>

### 🤖 AI 对话（Web 会话页 · 内置 CodexWeb 后端）
> 默认使用**单 APK 内置的 CodexWeb 后端**：proot + Alpine + Python 标准库服务跑在 `127.0.0.1:8123`，直连本地 DeepSeek，无需另装 App 或搭服务器；也可切到外部 CodexWeb 服务。

- 会话历史以 CodexWeb 服务端为唯一真相：新建 / 切换 / 搜索会话，多端一致
- 消息气泡操作：复制、转发、收藏、删除、朗读、翻译、搜一搜；用户消息可「修改」重发，助手消息可「引用」回填
- 设置与 Web 端同步：自动朗读、联网搜索、深度思考、工作模式、能力开关与 MEMORY.md
- 工具箱按工作区 / 工具箱 / 系统分组，含终端、文件、抓包、提示词、全局搜索、上下文、诊断等
- 流式输出、后台朗读、Token 用量与命中率显示；任务记录可回放

### 📱 手机控制（已整合进本地搜索）
- 视觉闭环：AI 通过无障碍识屏 + `input tap` 自主完成「搜索 → 点结果 → 看屏确认」多步操作，识屏结果携带中心像素坐标
- Shizuku 在本机执行命令，设备动作不依赖外部服务在线
- 悬浮日志层：运行时浮出步骤，点击可紧急刹车中断任务
- 任务归档 / 收藏回放 / 任务经验库（区分搜索、对话、其他任务），回放过程可打断

### 🎬 手动编程（录制悬浮球）
- 历史记录旁的「手动编程」按钮开启录制悬浮球，可拖动、点击开停、长按插入文字
- 基于 Shizuku `getevent` 采集触摸轨迹，识别点击/滑动/长按/拖动/多指等手势
- 录制流程归档到快捷列表，支持快捷内微调；多指回放降级为单指

### 👁 系统感知与稳定性
- **系统感知 `sense`**：直接读取媒体播放态、时间、亮度、电量、音量、Wi-Fi、前台应用——零 token 成本
- **无障碍保活**：修复自毁式 force-stop 导致的权限丢失；来电/通话挤掉工作台后自动恢复
- **工作台主页键两用**：后台点击回主页，前台点击复位到本地搜索页
- **省电优化**：device/poll 自适应退避（空闲 250→1000ms，省约 75%）
- 外部日志落 `Download/Lumetro/lumetro_debug.log`，便于实机问题回传

### 其他
- ❄️ 应用冻结（Shizuku，带 ❄ 角标）· 🌑 OLED 省电暗幕（框选挖洞）· 👆 手势导航
- 系统壁纸背景 · 图标包适配（ADW / GO / Nova）· 面板背景自定义
- 屏幕取字 / 剪贴板取字 / OCR / 分词气泡 / 链接雷达 / 图片编辑 / Pin 池 / 多搜索引擎

<p align="center">
  <img src="github/welcome.png" alt="欢迎页" width="360"/>
  <img src="github/Lumetro.jpg" alt="Lumetro" width="360"/>
</p>

---

## 🤝 AI 与 CodexWeb 的协作方式

本项目**不内置模型权重，也不裸露厂商 API 密钥**：AI 能力来自 CodexWeb 后端，默认以**内置 proot 运行时**随 APK 安装，首次启动解包到应用私有目录后于 `127.0.0.1:8123` 提供本地 HTTP/SSE 服务。

- **本地内置（默认）**：`assets/payload/` 含 Alpine rootfs + Python 后端（`codexd.py`）、WebView 前端、启动脚本。首次解包约 160MB（1–3 分钟），之后按 VERSION 标记复用。
- **外部服务（可选）**：在设置中填入形如 `http://<IP>:8123/?cxkey=<凭证>` 的地址，凭证经 `X-CX-Key` / `X-CX-Token` 请求头发送，不写入日志 URL。

| 能力 | 依赖接口 | 说明 |
|------|----------|------|
| 会话管理 | `/api/sessions*` | 建会话、搜索、标题与元信息 |
| 历史与增量 | `/api/history*` | 服务端 history 唯一真相，sig 轮询避免重复拉取 |
| 发送消息 | `/api/chat` + `/api/chat/stream` | SSE 推送 message/stream/reasoning/tool/usage |
| 修改与删除 | `/api/context/delete*` | 修改＝删除本轮及之后重发；删除两端同步 |
| 偏好与收藏 | `/api/config`/`capabilities`/`memory`/`skills/*` | 乐观锁冲突重试，与 Web 设置共用 |
| 工具与文件 | `/api/exec`/`files/*`/`device/*` | 终端长任务、文件管理、设备能力探测 |

**职责边界**：CodexWeb 负责推理、落库、工具编排；启动器负责 Android 交互、识屏/触控闭环、系统感知、后台朗读与本机设备执行。后台小文件支持 zip 增量更新（约几百 KB），无需重装全量 APK；改 Kotlin/Java 仍需全量包。

详细改造记录见 [WORKLOG.md](WORKLOG.md) 与 [docs/AI_CHAT_REDESIGN.md](docs/AI_CHAT_REDESIGN.md)。

---

## 📋 权限说明

| 权限 | 用途 | 是否必须 |
|------|------|----------|
| 无障碍服务 | 工作台、手势控制、识屏闭环 | ✅ 核心依赖 |
| 悬浮窗 (SYSTEM_ALERT_WINDOW) | 工作台 / 浮层 / 录制悬浮球 | ✅ 必须 |
| 使用情况访问 (PACKAGE_USAGE_STATS) | 读取应用使用情况 | ✅ 必须 |
| 应用列表 (QUERY_ALL_PACKAGES) | 枚举已安装应用 | ✅ 必须 |
| 通知权限 (POST_NOTIFICATIONS) | Pin 池定时提醒、图片通知 | ⚠️ 提醒功能需要 |
| 精确闹钟 (SCHEDULE_EXACT_ALARM) | Pin 池提醒准时触发 | ⚠️ 可选 |
| 管理所有文件 (MANAGE_EXTERNAL_STORAGE) | 壁纸/图标包读写、外部日志 | ⚠️ Android 11+ 需要 |
| Shizuku | 应用冻结、手机控制、手势录制 | ⚠️ 对应功能需要 |

## 📦 安装

1. 从 [Releases](https://github.com/oldhoho/LumetroLauncher3/releases) 下载 APK，或从 Actions 的 Artifacts 下载最新构建
2. 安装后授予全部权限，**务必开启无障碍服务**
3. 需要冻结 / 手机控制 / 手动编程，请安装 Shizuku
4. 首次启动等待内置后端解包（1–3 分钟）即可使用 AI 对话

> 签名与旧版不同，升级时需**先卸载旧版**再安装。

## 🔧 开发环境
- Kotlin + Gradle（AGP 8.5 / Gradle 8.7 / JDK 17）
- minSdk 24，targetSdk / compileSdk 34
- `.github/workflows/build.yml`：push 到 `main` 或手动触发即构建 APK

## 📄 许可证
GNU General Public License v3.0，完整文本见 [LICENSE.txt](LICENSE.txt)。

- 原始 LumetroLauncher © queuejw，以 MIT 许可发布；
- 屏幕内容子系统派生自 [GestureEVO](https://github.com/lumiagg/GestureEVO)（GPL-3.0），故本项目整体以 GPL-3.0 发布。

---
**⚠️ 风险提示**：本应用需要较高权限（无障碍、悬浮窗、Shizuku），仅建议信任的用户使用。
