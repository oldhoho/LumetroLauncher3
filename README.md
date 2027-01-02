# LumetroLauncher

<p align="center">
  <img src="github/banner.jpg" alt="LumetroLauncher" width="720"/>
</p>

<p align="center">
  一款以 <b>「AI 悬浮窗」</b> 为核心的 Android 第三方桌面（Launcher）：<br/>
  在任何应用之上呼出 <b>快捷 / 全局 / 文件 / 新闻</b> 四标签面板，底部一键切换 <b>搜索 · 对话 · 模式</b>，<br/>
  内置本地 AI 后端（CodexWeb）与无障碍视觉闭环，开箱即用。
</p>

<p align="center">
  <img src="https://img.shields.io/badge/version-8.111-blue" alt="version"/>
  <img src="https://img.shields.io/badge/minSdk-24%20%28Android%207%29-green" alt="minsdk"/>
  <img src="https://img.shields.io/badge/targetSdk-34-green" alt="targetsdk"/>
  <img src="https://img.shields.io/badge/license-GPL--3.0-orange" alt="license"/>
</p>

> 由 [queuejw](https://github.com/queuejw) 移植而来，[oldhoho](https://github.com/oldhoho) 持续维护增强。

---

## 📸 界面预览

<p align="center">
  <img src="github/screens/home.jpg" alt="主屏" width="23%"/>
  <img src="github/screens/quick.jpg" alt="快捷" width="23%"/>
  <img src="github/screens/global.jpg" alt="全局" width="23%"/>
  <img src="github/screens/files.jpg" alt="文件" width="23%"/>
</p>
<p align="center">
  <img src="github/screens/news.jpg" alt="新闻" width="23%"/>
  <img src="github/screens/chat.jpg" alt="对话" width="23%"/>
  <img src="github/screens/mode.jpg" alt="模式" width="23%"/>
  <img src="github/screens/running.jpg" alt="运行中" width="23%"/>
</p>

---

## ✨ 核心特性

### 🪟 AI 悬浮窗（系统级浮层）
- 基于 `TYPE_APPLICATION_OVERLAY` 的真·系统浮层，覆盖任意前台应用，点窗外或返回键即收，不打断当前任务
- **顶部四标签**：`快捷`（应用 / 九键拼音 / 快捷指令）· `全局`（书签 / 笔记 / 提醒 / 通知历史 / 应用）· `文件`（本地文件检索）· `新闻`（DailyHot 六源热榜）
- **底部三槽**：`搜索` / `对话` / `模式`，与输入框一体联动
- **卡片拖拽切页**：1:1 跟手 + 邻接页预览，首尾**循环翻页**（新闻左滑回到快捷，快捷右滑进入新闻）
- **键盘避让 / 横屏适配**：IME insets 驱动上抬；横屏严格贴左半屏全高，右半屏留给工作台条与底部上滑手势条
- **外观 DIY**：窗框 5 种专属键帽（原生圆角 / 立体大键帽 / 双层窗框 / 玻璃窗 / 描边窗），顶部与底部标签各 7 种（原生 / 柔和浮雕 / 立体键帽 / 胶囊软键 / 下划线条 / 描边标签 / 玻璃标签）；圆角、厚度、配色、透明度、磨砂模糊实时生效
- **提示不遮挡**：Toast 统一走无障碍顶部浮层，盖在浮窗与键盘之上

### 🤖 AI 对话（内置 CodexWeb 后端）
> 默认使用**单 APK 内置的 CodexWeb 后端**：proot + Alpine + Python 标准库服务跑在 `127.0.0.1:8123`，直连 DeepSeek，无需另装 App 或搭服务器；也可切到外部 CodexWeb 服务。

- **对话页**：SSE 流式输出、深度思考、联网搜索、附件；消息气泡支持复制 / 转发 / 收藏 / 删除 / 朗读 / 翻译 / 修改重发 / 引用回填
- **模式页**：写代码、跑命令、管文件、控设备——终端、文件管理、设备能力代理在同一会话内编排
- **会话多端一致**：新建 / 切换 / 搜索会话以服务端 history 为唯一真相，Token 用量与缓存命中率可见
- **本地搜索 ➤ 直达**：输入框内容一键送入当前对话并流式显示

### 📱 手机控制（视觉闭环）
- 无障碍识屏 + `input tap` 自主完成「搜索 → 点结果 → 看屏确认」多步操作，识屏结果携带中心像素坐标
- Shizuku 在本机执行命令；运行时浮出步骤日志层，点击可中断任务
- 任务归档 / 收藏回放 / 任务经验库，录制悬浮球可把多指手势录成快捷指令

### 📰 新闻热榜
- 微博 / 百度 / 抖音 / 头条 / B站 / 澎湃六源并发抓取，跨平台**聚合**与关键词关注
- 顶部下拉刷新、卡片拖拽切页保留滚动位置、内嵌 WebView 阅读器（返回键先网页后退）
- 标题栏统一显示刷新时间与「六源正常/失败」状态

### ⚡ 系统与性能
- **系统感知**：媒体播放态、时间、亮度、电量、音量、Wi-Fi、前台应用直接读取，零 token 成本
- **无障碍保活**：来电 / 通话挤掉浮层后自动恢复；窗口让出轮询限时 + 纯内存快路径
- **省电**：device/poll 自适应退避（空闲 250→1000ms）
- 应用冻结 / 隐藏（Shizuku，❄ 角标）· OLED 省电暗幕（框选挖洞）· 手势导航
- 系统壁纸背景 · 图标包适配（ADW / GO / Nova）· 面板背景自定义
- 屏幕取字 / 剪贴板取字 / OCR / 分词气泡 / 链接雷达 / Pin 池 / 多搜索引擎
- 外部日志仅落崩溃与错误：`Download/Lumetro/lumetro_debug.log`，落盘前二次脱敏 `cxkey`/`X-CX-Key`/`cx_lan`/PIN/`launch_key`
- 屏幕识屏 IPC 桥接采用每安装随机 Token + 调用方签名/包名校验 + 用户显式配对，开源仓库不含固定共享密钥

---

## 🤝 AI 与 CodexWeb 的协作方式

本项目**不内置模型权重，也不裸露厂商 API 密钥**：AI 能力来自 CodexWeb 后端，默认以**内置 proot 运行时**随 APK 安装，首次启动解包到应用私有目录后于 `127.0.0.1:8123` 提供本地 HTTP/SSE 服务。

- **本地内置（默认）**：`assets/payload/` 含 Alpine rootfs + Python 后端（`codexd.py`）、WebView 前端、启动脚本。首次解包约 160MB（1–3 分钟），之后按 VERSION 标记复用。
- **外部服务（可选）**：在设置中填入形如 `http://<IP>:8123/?cxkey=<凭证>` 的地址，凭证经 `X-CX-Key` / `X-CX-Token` 请求头发送，不写入日志 URL。

| 能力 | 依赖接口 | 说明 |
|------|----------|------|
| 会话管理 | `/api/sessions*` | 建会话、搜索、标题与元信息 |
| 历史与增量 | `/api/history*` | 服务端 history 唯一真相，sig 轮询避免重复拉取 |
| 发送消息 | `/api/chat` + `/api/chat/stream` | SSE 推送 message / stream / reasoning / tool / usage |
| 修改与删除 | `/api/context/delete*` | 修改＝删除本轮及之后重发；删除两端同步 |
| 偏好与收藏 | `/api/config` / `capabilities` / `memory` / `skills/*` | 乐观锁冲突重试，与 Web 设置共用 |
| 工具与文件 | `/api/exec` / `files/*` / `device/*` | 终端长任务、文件管理、设备能力探测 |

**职责边界**：CodexWeb 负责推理、落库、工具编排；启动器负责 Android 交互、识屏/触控闭环、系统感知、后台朗读与本机设备执行。后台小文件支持 zip 增量更新（约几百 KB），无需重装全量 APK；改 Kotlin/Java 仍需全量包。

详细改造记录见 [WORKLOG.md](WORKLOG.md) 与 [HANDOFF.md](HANDOFF.md)。

---

## 📋 权限说明

| 权限 | 用途 | 是否必须 |
|------|------|----------|
| 无障碍服务 | 工作台、手势控制、识屏闭环、顶部 Toast 浮层 | ✅ 核心依赖 |
| 悬浮窗 (SYSTEM_ALERT_WINDOW) | AI 悬浮窗 / 工作台 / 录制悬浮球 | ✅ 必须 |
| 使用情况访问 (PACKAGE_USAGE_STATS) | 读取应用使用情况 | ✅ 必须 |
| 应用列表 (QUERY_ALL_PACKAGES) | 枚举已安装应用 | ✅ 必须 |
| 通知权限 (POST_NOTIFICATIONS) | Pin 池定时提醒、图片通知 | ⚠️ 提醒功能需要 |
| 精确闹钟 (SCHEDULE_EXACT_ALARM) | Pin 池提醒准时触发 | ⚠️ 可选 |
| 管理所有文件 (MANAGE_EXTERNAL_STORAGE) | 壁纸/图标包读写、外部日志 | ⚠️ Android 11+ 需要 |
| 电话状态 (READ_PHONE_STATE) / 联系人 (READ_CONTACTS) / 日历 (READ_CALENDAR) | 快捷搜索本机联系人与日历事件 | ⚠️ 对应功能需要 |
| 修改系统设置 (WRITE_SETTINGS) / 重排任务 (REORDER_TASKS) | 系统设置快捷开关与任务栈管理 | ⚠️ 对应功能需要 |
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
