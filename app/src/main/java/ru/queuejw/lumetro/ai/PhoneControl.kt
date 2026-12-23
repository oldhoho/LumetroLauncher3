package ru.queuejw.lumetro.ai

import android.view.accessibility.AccessibilityWindowInfo
import android.view.accessibility.AccessibilityNodeInfo
import android.os.Bundle
import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import rikka.shizuku.Shizuku
import ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService
import ru.queuejw.lumetro.inspire.ManagedBitmap
import ru.queuejw.lumetro.inspire.collectClickableHints
import ru.queuejw.lumetro.inspire.findClickableNodeByLabel
import ru.queuejw.lumetro.inspire.withAccessibilityNodes
import ru.queuejw.lumetro.utils.MlKitOcr
import java.net.URLEncoder
import java.util.Calendar
import kotlin.random.Random

/**
 * 手机控制页的 Shizuku 状态与本地执行。
 *
 * 启动器依赖的 Shizuku API 13.1.5 把 newProcess() 标成了 private（CodexWeb 用的
 * 是公开版本）。这里用反射调用同一个方法拿到 ShizukuRemoteProcess，从而像
 * CodexWeb 那样在启动器内直接执行白名单命令，不再依赖 CodexWeb App 在后台轮询
 * /api/device/poll 队列——那条链路在对方 App 没运行时会表现为「点了没反应」。
 */
object PhoneControl {

    // v6.6: OCR 结果复用缓存——executeOcr(withCoord=true)（视觉闭环每步 observe）
    // 识别后写入，executeTapText 在缓存新鲜时直接复用节点坐标，省掉一次截屏+全屏识别，
    // 缩短"决定点击→真正点击"的延迟。纯本地，零 token，不碰任何 system 前缀/缓存。
    @Volatile
    private var lastOcrNodes: ArrayList<ru.queuejw.lumetro.inspire.ScreenContentNode>? = null
    @Volatile
    private var lastOcrAt = 0L
    private val OCR_CACHE_TTL_MS = 4000L

    // v6.9.1（方案A）：底部 AI 运行提示浮层过滤阈值。
    // 反馈包 FILE_1797328011782 实证：CodexWeb 自身的运行提示浮层固定在屏幕底部
    // (y≈2280–2337)，其回显文字("决定下一步…/长按已弹出菜单，点删除确…")会被 OCR
    // 识别进屏幕文字，AI 据此 tap_text "删除" 时命中浮层里的回显 @720,2320，而非真实
    // 删除按钮 @540,1887。纯本地按纵坐标比例过滤，零 token、不碰任何 system 前缀/缓存。
    // 阈值 0.93：约 2400 高的屏幕 cutoff≈2232，保留真实项(1873/1887)，滤掉浮层(2287/2320)。
    private const val BOTTOM_OVERLAY_RATIO = 0.93f
    // v6.9.2（优化②）：顶部状态栏降噪阈值。反馈包 1797333687048 每屏都有
    // "18:51 / bibt / Q / 0.00 / KB/s / 5ミ" 等状态栏噪声(@y=45~70)，对 AI 决策零价值，
    // 却每轮全价重发进 user 段。2400 高屏 cutoff≈84，覆盖状态栏且不伤标题栏(y≈197)。
    private const val TOP_STATUS_BAR_RATIO = 0.035f
    @Volatile
    private var lastOcrH = 0

    /**
     * v6.9.1（方案A）+ v6.9.2（优化②）：剔除底部 AI 提示浮层 + 顶部状态栏的 OCR 节点，
     * 避免其文字污染给 AI 的屏幕文本、也避免 tap_text 命中浮层回显。原始 nodes 不变，
     * 返回过滤后的新列表。纯本地按 centerY 比例判断、零 token。
     */
    private fun filterBottomOverlay(
        nodes: ArrayList<ru.queuejw.lumetro.inspire.ScreenContentNode>,
        screenH: Int
    ): ArrayList<ru.queuejw.lumetro.inspire.ScreenContentNode> {
        if (screenH <= 0) return nodes
        val bottomCutoff = screenH * BOTTOM_OVERLAY_RATIO
        val topCutoff = screenH * TOP_STATUS_BAR_RATIO
        val kept = ArrayList<ru.queuejw.lumetro.inspire.ScreenContentNode>(nodes.size)
        var droppedBottom = 0
        var droppedTop = 0
        for (n in nodes) {
            val cy = n.bound.centerY()
            if (cy > bottomCutoff) droppedBottom++
            else if (cy < topCutoff) droppedTop++
            else kept.add(n)
        }
        if (droppedBottom > 0 || droppedTop > 0) {
            try {
                ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                    "DeviceCmd", "OCR降噪: 底部浮层 $droppedBottom 项 / 顶部状态栏 $droppedTop 项 " +
                        "(屏高=$screenH, 顶<$topCutoff.toInt() 底>$bottomCutoff.toInt())")
            } catch (_: Throwable) {}
        }
        return kept
    }

    fun status(ctx: Context): JSONObject = JSONObject().apply {
        val installed = try {
            ctx.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        } catch (e: PackageManager.NameNotFoundException) { false }
        val binder = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        put("installed", installed)
        put("binder", binder)
        put("granted", granted)
        put("serverVersion", runCatching { Shizuku.getVersion() }.getOrDefault(-1))
        put("ok", installed && binder && granted)
    }

    fun request(): JSONObject = JSONObject().apply {
        val binder = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (binder) runCatching { Shizuku.requestPermission(1) }
        put("sent", binder)
        if (!binder) put("error", "Shizuku 服务未连接，请先启动 Shizuku")
    }

    fun openShizuku(ctx: Context): JSONObject = JSONObject().apply {
        val intent = ctx.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (intent == null) {
            put("ok", false); put("error", "未安装 Shizuku")
        } else {
            runCatching {
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(intent)
                put("ok", true)
            }.onFailure { put("ok", false); put("error", it.toString()) }
        }
    }

    fun actions(): List<Pair<String, String>> = listOf(
        "tap" to "点击坐标", "swipe" to "滑动", "text" to "输入文本",
        "key" to "按键", "openapp" to "打开应用", "appsearch" to "应用内搜索",
        "chat" to "对话输入",
        "openurl" to "打开网址", "dial" to "拨号盘", "wifi" to "Wi-Fi", "bluetooth" to "蓝牙",
        "airplane" to "飞行模式", "brightness" to "亮度",
        "timeout" to "熄屏时间", "screenshot" to "截图",
        "ocr" to "识屏(返回屏幕文字)",
        "ocr_xy" to "识屏(文字带坐标)", "tap_text" to "点击屏幕上的文字",
        "sense" to "系统感知(媒体/时间/亮度/电量/音量/Wi-Fi/前台应用)",
        "alarm" to "设闹钟/计时器(标准intent直达)"
    )

    /**
     * 在启动器进程内通过 Shizuku 执行白名单动作。必须在 IO 线程调用。
     * 返回与 CodexWeb PhoneControlBridge.execute 相同结构：ok/cmd/exit/out/err。
     */
    suspend fun execute(action: String, arg: String): JSONObject = withContext(Dispatchers.IO) {
        // v7.06: 只在「启动/切换新应用」类动作执行前主动收浮层——避免 AI 窗遮挡
        // 新应用窗口并进入随后的屏幕识别；识屏/点击/滑动类动作不收，浮层保持可用。
        if (action == "openapp" || action == "chat" || action == "appsearch") {
            try { ru.queuejw.lumetro.web.WebConsoleActivity.collapseFloatIfShown() } catch (e: Exception) {}
        }
        val o = JSONObject()
        // v141: 识屏不走 Shizuku shell，而是无障碍截屏 + 内置 OCR。
        // 结果以纯文本回传 AI；"重要信息"的筛选/格式化集中在 formatOcrText，
        // 后续要调整给 AI 的信息密度只改那一处。
        if (action == "ocr") {
            return@withContext executeOcr(withCoord = false)
        }
        // v150: 带坐标识屏（给"眼睛"空间感）与运行时"点文字"。两者都走
        // 无障碍截屏 + 内置 OCR，不经 shell；tap_text 的点击经 Shizuku。
        if (action == "ocr_xy") {
            return@withContext executeOcr(withCoord = true)
        }
        if (action == "tap_text") {
            return@withContext executeTapText(arg)
        }
        // v166: 系统感知模块——读时间/亮度/电量/音量/Wi-Fi/前台应用/媒体播放态。
        // 不经 Shizuku、不调用模型，零 token。
        if (action == "sense") {
            return@withContext SystemSense.snapshot(arg)
        }
        // v6.4: 系统意图直达——设闹钟/计时器走 Android 标准 intent，绕开 GUI 盲点滚轮。
        // 复用 systemIntent 里已验证的 SET_ALARM/SET_TIMER 构造（去掉 SKIP_UI：
        // vivo ROM 不接受静默 extra 写入，只落到预填好的系统界面，由用户/闭环确认）。
        // 不经 device_validate 白名单（独立 submit 路径），不改任何 AI/缓存前缀。
        if (action == "alarm") {
            return@withContext executeAlarm(arg)
        }
        // v6.4 P1-2: 中文输入修复。`input text` 不支持非 ASCII（反馈包 exit=255
        // NullPointerException）。含中文时改用"App 进程写剪贴板 + Shizuku 发 PASTE 键"，
        // 只对非 ASCII 生效；纯 ASCII 仍走原来的 input text（不改行为、零风险）。
        if (action == "text" && arg.any { it.code > 127 }) {
            return@withContext executeUnicodeText(arg)
        }
        var cmd = validate(action, arg)
        if (cmd == null) {
            o.put("ok", false); o.put("error", "动作或参数不合法：$action $arg")
            // v6.1.6: 非法动作也记一条，反馈包能看到 AI 到底下了什么、被拒原因。
            try { ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                "DeviceCmd", "REJECT action=$action arg=${arg.take(120)}") } catch (ignored: Throwable) {}
            return@withContext o
        }
        // v6.7.7: swipe 起点避让按钮——若 AI 给的起点压在明确的按钮类控件上（手势会被
        // 按钮吞掉、滑动不生效），纯本地把起点挪到按钮边界外、重建命令。终点/方向/时长不变。
        // 只对 swipe 生效，其它动作零开销；幂等，起点不在按钮上时原样返回。
        if (action == "swipe") {
            val adjusted = sanitizeSwipeStart(action, arg)
            if (adjusted != arg) {
                validate(action, adjusted)?.let { cmd = it }
            }
        }
        // v6.1.6: 原生实际执行的命令写入公共日志——反馈包能直接看到每个动作
        // 翻译成什么 shell 命令（如 openapp/appsearch 到底走 monkey 还是 intent），
        // 彻底消除「只记 step 名不记命令行」的诊断盲区。截断防刷屏。
        try { ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
            "DeviceCmd", "$action arg=${arg.take(80)} => ${(cmd ?: "").take(300)}") } catch (ignored: Throwable) {}
        // v164: 拉起应用前先解冻目标（若被冻结），再跑 monkey/am start。
        ensureUnfrozen(action, arg)
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) {
            o.put("ok", false)
            o.put("error", "Shizuku 尚未授权，请先在上方「请求授权」并在系统弹窗中允许")
            return@withContext o
        }
        try {
            // 13.1.5 里 newProcess 是 private static；反射拿到后强制可访问。
            val m = Shizuku::class.java.getDeclaredMethod(
                "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java
            )
            m.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val proc = m.invoke(null, arrayOf("/system/bin/sh", "-c", cmd), null, null) as Process
            runCatching { proc.outputStream?.close() }
            val out = proc.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val err = proc.errorStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val code = proc.waitFor()
            // v6.2.0: 失败必须如实上报。旧代码只要命令跑起来就 ok=true，
            // 导致 exit=252(No activities found)/exit=1 被当成功，主编排不 fail-fast、
            // 闭环也看不到负反馈（"失败后才求助"永远不触发）。现在 exit!=0 即失败。
            o.put("ok", code == 0)
            o.put("cmd", cmd)
            o.put("exit", code)
            o.put("out", out.trim().take(4000))
            o.put("err", err.trim().take(4000))
            try { ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                "DeviceCmd", "  -> exit=$code out=${out.trim().take(160).replace("\n", " ")}" +
                    (if (err.isNotBlank()) " err=${err.trim().take(120).replace("\n", " ")}" else "")) } catch (ignored: Throwable) {}
        } catch (t: Throwable) {
            o.put("ok", false)
            o.put("error", "${t.javaClass.simpleName}: ${t.message}" +
                "（若反复失败，请确认 Shizuku 服务已启动并彻底重开本 App）")
        }
        o
    }

    /** 与 Web 端一致的白名单校验：非法动作不提交给后端 */
    fun validate(action: String, arg: String): String? = build(action, arg.trim())

    // v6.9.3: 初始坐标轻微漂移——模拟真实手指接触面，而非精确单点。
    // 反馈包 1797335752044 实证：AI 对闹钟 `13:00 @211,1997` 原地长按 3 次
    // (211,1997 / 214,1997 / 214,1943) 全不弹删除菜单，用户手指长按却正常——
    // 文字中心这个精确像素点落在不可长按的行间/文字边缘，真实手指是一个接触区域。
    // 漂移量 ±DRIFT_PX，随机取，重试时会落到不同点，提高命中可长按区域概率。
    // 纯本地零 token、不碰 system 前缀/缓存。
    private const val DRIFT_PX = 12
    // 用宽松上限兜底（常见 1080x2400 / 1200x2667），不依赖服务实例；漂移仅 ±12px，
    // 正常坐标远不会触及上限，仅防 AI 给了边界坐标时漂移越界被 input 拒绝。
    private fun drift(x: Int, y: Int): Pair<Int, Int> {
        val nx = (x + Random.nextInt(-DRIFT_PX, DRIFT_PX + 1)).coerceIn(0, 1439)
        val ny = (y + Random.nextInt(-DRIFT_PX, DRIFT_PX + 1)).coerceIn(0, 3199)
        return nx to ny
    }

    /**
     * v164: 解析"拉起应用"动作的目标包名，用于启动前自动解冻。
     * 与 build() 里的别名映射保持一致；非拉起动作返回 null。
     */
    private fun launchTargetPkg(action: String, arg: String): String? = when (action) {
        "openapp" -> arg.trim().takeIf { Regex("^[A-Za-z0-9_.]+$").matches(it) }
        "chat", "appsearch" -> {
            val v = arg.trim().split(Regex("\\s+"), 2)
            if (v.size != 2 || v[1].isBlank()) null else when (v[0].lowercase()) {
                "bili", "bilibili", "b站", "哔哩哔哩" -> "tv.danmaku.bili"
                "douyin", "抖音" -> "com.ss.android.ugc.aweme"
                "taobao", "淘宝" -> "com.taobao.taobao"
                "zhihu", "知乎" -> "com.zhihu.android"
                "weibo", "微博" -> "com.sina.weibo"
                "netease", "网易云音乐" -> "com.netease.cloudmusic"
                "jd", "京东" -> "com.jingdong.app.mall"
                "baidu", "百度" -> "com.baidu.searchbox"
                "蓝心小v", "小v" -> "com.vivo.ai.copilot"
                "元宝" -> "com.tencent.yuanbao"
                "豆包" -> "com.doubao.chat"
                "通义" -> "com.aliyun.tongyi"
                "文心一言" -> "com.baidu.wenxin"
                else -> v[0].takeIf { Regex("^[A-Za-z0-9_.]{1,120}$").matches(it) }
            }
        }
        else -> null
    }

    /** v164: 启动前解冻目标应用。失败不阻断原命令（可能本来就没冻结）。 */
    private fun ensureUnfrozen(action: String, arg: String) {
        val pkg = launchTargetPkg(action, arg) ?: return
        try {
            val sh = ru.queuejw.lumetro.components.freeze.ShizukuHelper.getInstance()
            if (!sh.isReady()) return
            // 用系统真实状态判断（组件禁用或 FLAG_SUSPENDED），只解冻真正被冻的，
            // 避免对正常运行的应用做无谓的 setApplicationEnabledSetting。
            val ctx = SidebarAccessibilityService.getInstance() ?: return
            val frozen = ru.queuejw.lumetro.components.freeze.FreezeManager.isActuallyFrozen(ctx, pkg)
            if (frozen) {
                val ok = sh.unfreezeApp(pkg)
                ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                    "PhoneControl", "unfreeze $pkg before $action -> $ok")
                if (ok) ru.queuejw.lumetro.components.freeze.FreezeManager.setFrozen(ctx, pkg, false)
            }
        } catch (t: Throwable) {
            try {
                ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                    "PhoneControl", "unfreeze $action skip: ${t.message}")
            } catch (ignored: Throwable) {}
        }
    }

    private fun isInt(s: String) = s.toIntOrNull() != null

    /** shell 单引号转义：中文、空格、英文引号都能安全传给 input/am */
    private fun q(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /**
     * v6.1.0 通用能力·系统意图直连层。
     *
     * 背景：视觉闭环面对「系统设置类」界面（时钟滚轮、日历、拨号等）时，OCR 只能读到
     * 零散文字，AI 不知道点哪里，于是退化成反复 openapp/appsearch 空转。这类界面的
     * 共同点是：Android 早已提供标准 intent 直达，无需靠坐标去点。
     *
     * 本函数只识别动作参数里【明确出现的意图词】，命中即返回一条标准 am start 命令；
     * 不命中返回 null，普通应用打开/应用内搜索逻辑原样不变（缓存前缀零影响）。
     * 这是一组通用规则，不针对任何单个应用或单条任务。
     */
    /** v6.1.6 起停用：此前把 openapp/appsearch 翻译成 SET_ALARM 等标准 intent，
     *  但 vivo 不接受静默 extra 写入、且改写了 AI 的意图，导致设闹钟空转假成功。
     *  函数体保留备查，openapp/appsearch 分支已不再调用。 */
    @Suppress("UNUSED_PRIVATE_MEMBER")
    private fun systemIntent(a: String): String? {
        val s = a.trim()
        if (s.isEmpty()) return null

        // —— 闹钟：SET_ALARM，尽量带上用户说的时间 ——
        if (Regex("闹钟|闹铃|起床|叫醒|alarm", RegexOption.IGNORE_CASE).containsMatchIn(s)) {
            val cal = parseClockTime(s)
            return if (cal != null) {
                "am start -a android.intent.action.SET_ALARM " +
                    "--ei android.intent.extra.alarm.HOUR ${cal.first} " +
                    "--ei android.intent.extra.alarm.MINUTES ${cal.second} " +
                    "--ez android.intent.extra.alarm.SKIP_UI true"
            } else {
                "am start -a android.intent.action.SET_ALARM"
            }
        }
        // —— 计时器/倒计时：SET_TIMER（秒） ——
        if (Regex("计时器|倒计时|定时器|timer", RegexOption.IGNORE_CASE).containsMatchIn(s)) {
            val secs = parseDurationSeconds(s)
            return if (secs != null) {
                "am start -a android.intent.action.SET_TIMER " +
                    "--ei android.intent.extra.alarm.LENGTH $secs"
            } else {
                "am start -a android.intent.action.SET_TIMER"
            }
        }
        // —— 秒表：STOPWATCH ——
        if (Regex("秒表|stopwatch", RegexOption.IGNORE_CASE).containsMatchIn(s))
            return "am start -a android.intent.action.STOPWATCH"
        // —— 日历/新建日程：INSERT event ——
        if (Regex("日历|日程|行程|calendar", RegexOption.IGNORE_CASE).containsMatchIn(s))
            return "am start -a android.intent.action.INSERT -t vnd.android.cursor.item/event"
        // —— 拨号/打电话：DIAL ——
        if (Regex("拨号|打电话|拨打电话|dial", RegexOption.IGNORE_CASE).containsMatchIn(s)) {
            val num = Regex("[0-9+*#\\- ]{3,}").find(s)?.value?.replace(" ", "")
            return if (num != null) "am start -a android.intent.action.DIAL -d ${q("tel:$num")}"
                   else "am start -a android.intent.action.DIAL"
        }
        // —— 发短信：SENDTO ——
        if (Regex("短信|发信息|发消息|sms", RegexOption.IGNORE_CASE).containsMatchIn(s)) {
            val num = Regex("[0-9+*#\\- ]{3,}").find(s)?.value?.replace(" ", "")
            return if (num != null) "am start -a android.intent.action.SENDTO -d ${q("sms:$num")}"
                   else "am start -a android.intent.action.SENDTO"
        }
        return null
    }

    /**
     * v6.4: 系统意图直达执行器。由 codexd.py 入口层正则命中"设闹钟/计时器"后经
     * 独立 submit 路径下发（不进 device_validate 白名单、不改 AI/缓存前缀）。
     * 复用 systemIntent()/parseClockTime()/parseDurationSeconds() 的成熟构造，
     * 唯一区别：不带 SKIP_UI——v6.1.0 实测 vivo 不接受静默 extra 写入，改为落到
     * 预填好时间的系统闹钟界面，由用户或视觉闭环确认保存。
     */
    private suspend fun executeAlarm(arg: String): JSONObject = withContext(Dispatchers.IO) {
        val o = JSONObject()
        val s = arg.trim()
        val isTimer = Regex("倒计时|计时器|定时器|timer", RegexOption.IGNORE_CASE).containsMatchIn(s)
        val cmd = if (isTimer) {
            val secs = parseDurationSeconds(s)
            if (secs != null) "am start -a android.intent.action.SET_TIMER " +
                    "--ei android.intent.extra.alarm.LENGTH $secs"
            else "am start -a android.intent.action.SET_TIMER"
        } else {
            // 闹钟（默认 SET_ALARM）；带解析出的 HOUR/MINUTES，但不带 SKIP_UI。
            val cal = parseClockTime(s)
            if (cal != null) "am start -a android.intent.action.SET_ALARM " +
                    "--ei android.intent.extra.alarm.HOUR ${cal.first} " +
                    "--ei android.intent.extra.alarm.MINUTES ${cal.second}"
            else "am start -a android.intent.action.SET_ALARM"
        }
        try { ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
            "DeviceCmd", "alarm arg=${s.take(80)} => $cmd") } catch (ignored: Throwable) {}
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) {
            o.put("ok", false)
            o.put("error", "Shizuku 尚未授权，无法打开系统闹钟界面")
            return@withContext o
        }
        try {
            val m = Shizuku::class.java.getDeclaredMethod(
                "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
            m.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val proc = m.invoke(null, arrayOf("/system/bin/sh", "-c", cmd), null, null) as Process
            runCatching { proc.outputStream?.close() }
            val out = proc.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val err = proc.errorStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val code = proc.waitFor()
            o.put("ok", code == 0)
            o.put("cmd", cmd)
            o.put("exit", code)
            o.put("out", out.trim().take(2000))
            o.put("err", err.trim().take(2000))
            // v6.6: 闹钟 SET_ALARM 不带 SKIP_UI（vivo 不接受静默写入），只打开预填界面。
            // 等界面起来后按无障碍标签找"完成/保存/确定"按钮并点击，真正落库；
            // 找不到按钮就如实记录未点保存（不假装成功）。纯本地读屏，零 token。
            // 计时器(isTimer)界面行为不同，不做此收尾。
            if (code == 0 && !isTimer) {
                kotlinx.coroutines.delay(1200)
                val svc = SidebarAccessibilityService.getInstance()
                if (svc != null) {
                    val saveLabels = listOf("完成", "保存", "确定", "设定", "Done", "Save", "OK")
                    val pt = runCatching { findClickableNodeByLabel(svc, saveLabels) }.getOrNull()
                    if (pt != null) {
                        val tapped = tapAtWithShizuku(pt.first, pt.second)
                        o.put("saved", tapped)
                        o.put("save_at", "${pt.first},${pt.second}")
                        try { ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                            "DeviceCmd", "alarm auto-save @${pt.first},${pt.second} tapped=$tapped") } catch (ignored: Throwable) {}
                    } else {
                        o.put("saved", false)
                        o.put("save_hint", "未找到可点击的完成/保存按钮，请在弹出的界面手动确认")
                    }
                }
            }
        } catch (t: Throwable) {
            o.put("ok", false)
            o.put("error", "${t.javaClass.simpleName}: ${t.message}")
        }
        o
    }

    /**
     * v6.28: 回到 v6.24 稳定基线——剪贴板 + Ctrl+A 全选 + PASTE 替换（一个 text 动作，无 tap、
     * 无 commitText）。v6.27 的 commitText"真键盘通道"在本机反馈包 FILE_1797517402286 里
     * 0 次触发（do_text/action=text/commitText/键盘 全为 0，失败全卡在 appsearch/vivo弹窗/网络），
     * 价值未被验证且引入复杂度与 flag 改动，按用户要求回退，完全以 v6.24 为基础。
     *
     * v6.28 新增读回校验止损（针对 v6.24 的 phantom success）：PASTE 后短轮询可编辑框的
     * 原始文本（node.info.text，不含 hint/描述，只读不改焦点/键盘）：
     *  - 读到含目标 → 成功
     *  - 读到非空但不含目标 → 真失败（如残留旧词没被替换），ok=false + error 让 AI 停手
     *  - 读不到（自绘控件/a11y 不暴露文本）→ 信任 PASTE 已提交，按成功计（不误伤标准框）
     * 纯 ASCII 不进这里（仍走 input text，零风险）。
     */
    /**
     * v6.31: 无障碍 ACTION_SET_TEXT 主通道。对当前聚焦（或首个可见）的可编辑节点直接写文本，
     * 不依赖软键盘/焦点会话/剪贴板 PASTE。社区已验证（LastPass 自动填充、
     * flutter_accessibility_service 的 actionSetText 均走此路），对 Flutter/自绘控件的
     * semantics 节点同样有效。
     *
     * 返回 null 表示"未命中/不支持/读回未通过"，调用方应回退到 v6.24 剪贴板通道；
     * 返回非 null 的 JSONObject（ok=true, method=a11y-set-text）表示输入已落地。
     * 只读回校验文本，不改焦点、不弹键盘；纯本地、零 token、不碰任何 system 前缀。
     */
    private suspend fun trySetTextViaAccessibility(
        svc: ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService,
        text: String,
    ): JSONObject? = withContext(Dispatchers.IO) {
        try {
            // v6.33 修复（反馈包 1797568717547 诊断实证）：旧代码在 performAction 后【复用同一个
            // AccessibilityNodeInfo】读 text，拿到的是写入前的旧值（"手机"/"安德森插头"）→
            // landed=false → 误判回退 input keyevent 279（硬件键盘 PASTE）→ 系统判定有物理键盘、
            // 收起软键盘，用户再点输入框无法弹出。诊断同时证实输入框是标准 EditText
            // (editable=true, focused=true, 有 SET_TEXT action)，通道本应命中。
            // 修法：performAction 后【重新扫描节点树】读回真实 text（全新快照），而非复用旧 node。
            fun isEditableNode(n: ru.queuejw.lumetro.inspire.AccessibilityNodeSnapshot): Boolean {
                if (!n.info.isVisibleToUser) return false
                val cls = n.info.className?.toString() ?: ""
                return n.info.isEditable || cls.contains("EditText") ||
                    (n.info.actionList?.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT } == true)
            }
            // 第一次扫描：定位输入框 + 记下中心坐标。
            var targetX = -1
            var targetY = -1
            var performed = false
            var focusRetried = false
            withAccessibilityNodes(svc, readText = false, nodeLimit = 400, depthLimit = 24) { nodes ->
                val target = nodes.firstOrNull { isEditableNode(it) && it.info.isFocused }
                    ?: nodes.firstOrNull { isEditableNode(it) }
                if (target == null) return@withAccessibilityNodes
                // v6.43 修复（反馈包 1797640979461 节点快照坐实）：闲鱼搜索页态输入框常处于
                // focused=false / actions 仅 [CLICK|0x40]，直接 performAction(SET_TEXT) 返回
                // false → 回退硬件 Ctrl+A+PASTE → Android 判定有物理键盘、收起软键盘，之后用户
                // 点输入框再也弹不出。同应用聚焦态（08:33）却 SET_TEXT 命中、键盘保持，故关键
                // 变量是"是否聚焦"。先用 FOCUS/CLICK 聚焦（触屏语义、零硬件 keyevent），聚焦后
                // 节点会暴露 SET_TEXT action，再写文本即可，全程不回退 PASTE、不收键盘。
                if (!target.info.isFocused) {
                    val acts = target.info.actionList
                    val focusOk = when {
                        acts?.any { it.id == AccessibilityNodeInfo.ACTION_FOCUS } == true ->
                            target.info.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                        acts?.any { it.id == AccessibilityNodeInfo.ACTION_CLICK } == true ->
                            target.info.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        else -> target.info.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    }
                    focusRetried = focusOk
                    try { ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                        "DeviceCmd", "text pre-focus focusOk=$focusOk acts=${acts?.size} arg=${text.take(40)}")
                    } catch (ignored: Throwable) {}
                }
                targetX = target.bounds.centerX()
                targetY = target.bounds.centerY()
            }
            // 聚焦后等 UI 刷新，重新扫描拿聚焦/同坐标节点再 SET_TEXT（全新快照）。
            if (focusRetried) Thread.sleep(300)
            withAccessibilityNodes(svc, readText = false, nodeLimit = 400, depthLimit = 24) { nodes ->
                val target = nodes.firstOrNull { isEditableNode(it) && it.info.isFocused }
                    ?: nodes.firstOrNull {
                        isEditableNode(it) &&
                        kotlin.math.abs(it.bounds.centerX() - targetX) <= 28 &&
                        kotlin.math.abs(it.bounds.centerY() - targetY) <= 28
                    }
                if (target == null) return@withAccessibilityNodes
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                performed = target.info.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }
            if (!performed) {
                try { ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                    "DeviceCmd", "text ACTION_SET_TEXT performed=false，无可写输入框，回退PASTE") } catch (ignored: Throwable) {}
                return@withContext null
            }
            // 第二次扫描（全新快照）读回真实文本：优先聚焦可编辑框，兜底按中心坐标匹配同一输入框。
            // 轮询少量次数等待 UI 刷新；命中即停，不阻塞业务。
            var landed = false
            var rb = ""
            for (attempt in 0 until 4) {
                withAccessibilityNodes(svc, readText = false, nodeLimit = 400, depthLimit = 24) { nodes ->
                    val target = nodes.firstOrNull { isEditableNode(it) && it.info.isFocused }
                        ?: nodes.firstOrNull {
                            isEditableNode(it) &&
                            kotlin.math.abs(it.bounds.centerX() - targetX) <= 28 &&
                            kotlin.math.abs(it.bounds.centerY() - targetY) <= 28
                        }
                    rb = target?.info?.text?.toString() ?: ""
                    if (rb.contains(text)) landed = true
                }
                if (landed) break
                Thread.sleep(100)
            }
            if (landed) {
                val o = JSONObject()
                o.put("ok", true)
                o.put("method", "a11y-set-text")
                o.put("readback", "verified")
                o.put("out", "已通过无障碍 ACTION_SET_TEXT 输入：" + text.take(80))
                try { ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                    "DeviceCmd", "text ACTION_SET_TEXT 命中，重新扫描读回通过 arg=${text.take(60)}") } catch (ignored: Throwable) {}
                o
            } else {
                // performAction 返回 true 但读回仍未落地：真实失败，如实回退 PASTE 兜底。
                try { ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                    "DeviceCmd", "text ACTION_SET_TEXT performed=true 但重扫读回未落地(rb=${rb.take(40)})，回退PASTE") } catch (ignored: Throwable) {}
                null
            }
        } catch (t: Throwable) {
            try { ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                "DeviceCmd", "text ACTION_SET_TEXT 异常 ${t.javaClass.simpleName}: ${t.message}") } catch (ignored: Throwable) {}
            null
        }
    }

    /**
     * v6.32 纯诊断（零 token / 不碰 system 前缀 / 不改输入行为 / 不碰红线符号）：
     * 每次 text 动作把"输入前"的 a11y 窗口与节点形态写入本地文件，反馈包导出时单独
     * 读取追加。用于回答三个悬案：①闲鱼输入框节点为何不满足 ACTION_SET_TEXT 判定
     * （className/isEditable/actionList 实测值）②软键盘窗口是否存在（键盘被抢走？）
     * ③当前焦点落在哪个节点、输入框里遗留的原始文字是什么。
     * 只写本地文件、不进 out/error/任何发给模型的字节；采集失败也绝不影响输入业务。
     */
    private suspend fun dumpInputDiag(
        svc: SidebarAccessibilityService,
        target: String,
    ) = withContext(Dispatchers.IO) {
        val sb = StringBuilder()
        try {
            val ts = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.getDefault())
                .format(java.util.Date())
            sb.append("=== $ts text=<${target.take(60)}> ===\n")
            // 窗口列表：INPUT_METHOD 是否存在/聚焦，直接回答"键盘被抢走没有"。
            val windows = svc.windows
            try {
                for (w in windows) {
                    val t = when (w.type) {
                        AccessibilityWindowInfo.TYPE_APPLICATION -> "APPLICATION"
                        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "INPUT_METHOD"
                        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "A11Y_OVERLAY"
                        AccessibilityWindowInfo.TYPE_SYSTEM -> "SYSTEM"
                        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "SPLIT"
                        else -> "TYPE_${w.type}"
                    }
                    sb.append("窗口: $t focused=${w.isFocused} active=${w.isActive}\n")
                }
            } finally { windows.forEach { it.recycle() } }
            // 疑似输入框节点形态：editable / 有 SET_TEXT action / 聚焦 / 类名含 EditText|Input。
            withAccessibilityNodes(svc, readText = false, nodeLimit = 500, depthLimit = 30) { nodes ->
                sb.append("节点总数=${nodes.size}\n")
                nodes.forEachIndexed { idx, n ->
                    val info = n.info
                    val cls = info.className?.toString()?.substringAfterLast('.') ?: "?"
                    val editable = info.isEditable
                    val focused = info.isFocused
                    val visible = info.isVisibleToUser
                    val hasSetText = info.actionList?.any {
                        it.id == AccessibilityNodeInfo.ACTION_SET_TEXT
                    } == true
                    val raw = info.text?.toString() ?: ""
                    val suspicious = editable || hasSetText || focused ||
                        cls.contains("EditText", true) || cls.contains("Input", true)
                    if (suspicious) {
                        val acts = (info.actionList ?: emptyList()).joinToString("|") { a ->
                            when (a.id) {
                                AccessibilityNodeInfo.ACTION_SET_TEXT -> "SET_TEXT"
                                AccessibilityNodeInfo.ACTION_FOCUS -> "FOCUS"
                                AccessibilityNodeInfo.ACTION_CLEAR_FOCUS -> "CLEAR_FOCUS"
                                AccessibilityNodeInfo.ACTION_PASTE -> "PASTE"
                                AccessibilityNodeInfo.ACTION_COPY -> "COPY"
                                AccessibilityNodeInfo.ACTION_CUT -> "CUT"
                                AccessibilityNodeInfo.ACTION_CLICK -> "CLICK"
                                else -> "0x${Integer.toHexString(a.id)}"
                            }
                        }
                        sb.append("节点[$idx] cls=$cls editable=$editable focused=$focused visible=$visible setTextAction=$hasSetText")
                        sb.append(" acts=[$acts] text=<${raw.take(50)}> @${n.bounds.centerX()},${n.bounds.centerY()}\n")
                    }
                }
            }
        } catch (t: Throwable) {
            sb.append("采集异常 ${t.javaClass.simpleName}: ${t.message}\n")
        }
        try {
            val dir = java.io.File(svc.filesDir, "diag")
            if (!dir.exists()) dir.mkdirs()
            val f = java.io.File(dir, "inputbox_diag.log")
            val prev = if (f.exists()) runCatching { f.readText() }.getOrDefault("") else ""
            // 按 "=== " 分段，只留最近 7 次 text 动作，且有界（20KB），不滚雪球。
            val parts = prev.split(Regex("(?===== )")).filter { it.startsWith("=== ") }
            var all = (parts.takeLast(7) + sb.toString()).joinToString("")
            if (all.length > 20000) all = all.takeLast(20000)
            f.writeText(all)
        } catch (_: Throwable) {}
    }

    private suspend fun executeUnicodeText(text: String): JSONObject = withContext(Dispatchers.IO) {
        val o = JSONObject()
        val svc = SidebarAccessibilityService.getInstance()
        if (svc == null) {
            o.put("ok", false)
            o.put("error", "无障碍服务未开启，无法输入中文")
            return@withContext o
        }
        // v6.32 纯诊断：输入前采集 a11y 节点形态（只写本地文件，零 token）。
        dumpInputDiag(svc, text)
        // App 进程写系统剪贴板（ClipboardManager 内部切主线程，IO 线程调用安全）。
        val written = runCatching {
            val cm = svc.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("cx_text", text))
            true
        }.getOrDefault(false)
        if (!written) {
            o.put("ok", false); o.put("error", "写入剪贴板失败，无法输入中文")
            return@withContext o
        }
        // v6.31 主通道（社区验证：LastPass / flutter_accessibility_service 同款）：
        // AccessibilityNodeInfo.ACTION_SET_TEXT 直接对可编辑节点写文本，不依赖软键盘是否弹起、
        // 不依赖 Ctrl+A 全选/PASTE 键事件、不受自绘控件(闲鱼/Flutter)影响。反馈包
        // 1797552386738 实证：闲鱼搜索框点了但键盘没弹、Ctrl+A+PASTE 打空 → 屏幕一直是
        // 占位符「搜索宝贝/帖子/用户」，本地读回 unavailable 却按成功计 → AI 空转 16 步。
        // ACTION_SET_TEXT 命中 focused 可编辑节点后 performAction，读回校验含目标才算成功；
        // 命中失败/不支持（返回 false 或读不到目标）再回退 v6.24 剪贴板通道。
        val setTextResult = trySetTextViaAccessibility(svc, text)
        if (setTextResult != null) {
            // 命中且读回验证通过：直接用无障碍结果，跳过剪贴板/PASTE。
            return@withContext setTextResult
        }
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) {
            o.put("ok", false); o.put("error", "Shizuku 尚未授权，无法粘贴中文")
            return@withContext o
        }
        // v6.24 基线：Ctrl+A(KEYCODE_CTRL_LEFT=113 + KEYCODE_A=29) 全选后 PASTE 覆盖残留，
        // 一个 text 动作完成"清空+输入"，不额外 input tap（v6.25 实证会点掉焦点、收起键盘）。
        // 用 ';' 而非 '&&'：即便某些 ROM 不支持 keycombination，仍执行 PASTE 退化旧行为。
        val cmd = "input keycombination 113 29; input keyevent 279"
        o.put("method", "clipboard-ctrlA-paste")
        try { ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
            "DeviceCmd", "text(unicode) arg=${text.take(60)} => 剪贴板+Ctrl+A全选+PASTE替换(v6.24基线)") } catch (ignored: Throwable) {}
        try {
            val m = Shizuku::class.java.getDeclaredMethod(
                "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
            m.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val proc = m.invoke(null, arrayOf("/system/bin/sh", "-c", cmd), null, null) as Process
            runCatching { proc.outputStream?.close() }
            val out = proc.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val err = proc.errorStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val code = proc.waitFor()
            o.put("cmd", cmd)
            o.put("exit", code)
            o.put("out", ("已通过剪贴板输入（全选替换）：" + text.take(80) + " | " + out.trim()).take(2000))
            o.put("err", err.trim().take(1000))
            if (code != 0) {
                o.put("ok", false)
                o.put("error", "粘贴命令执行失败(exit=$code)：${err.trim().take(120)}")
                return@withContext o
            }
        } catch (t: Throwable) {
            o.put("ok", false)
            o.put("error", "${t.javaClass.simpleName}: ${t.message}")
            return@withContext o
        }

        // v6.28 读回校验止损：只读扫描当前聚焦的可编辑框原始文本，600ms/60ms 轮询。
        var rb = ""
        var landed = false
        var readNonEmpty = false
        val deadline = System.currentTimeMillis() + 600
        while (System.currentTimeMillis() < deadline) {
            rb = runCatching {
                withAccessibilityNodes(svc, readText = false, nodeLimit = 300, depthLimit = 20) { nodes ->
                    fun editable(n: ru.queuejw.lumetro.inspire.AccessibilityNodeSnapshot) =
                        n.readable && (n.info.isEditable ||
                            (n.info.className?.toString()?.contains("EditText") == true))
                    // 优先当前聚焦输入框，避免多个编辑框时读到地址栏等别的框。
                    (nodes.firstOrNull { editable(it) && it.info.isFocused }
                        ?: nodes.firstOrNull { editable(it) })?.info?.text?.toString() ?: ""
                }
            }.getOrDefault("")
            if (rb.contains(text)) { landed = true; break }
            if (rb.isNotEmpty()) { readNonEmpty = true; break } // 读到非空但不含目标 → 无需再等
            Thread.sleep(60)
        }
        when {
            landed -> o.put("ok", true).put("readback", "verified")
            readNonEmpty -> {
                // 读到非空但不含目标 = 静默失败（残留旧词没被替换），明确报错让 AI 停手。
                o.put("ok", false).put("readback", "mismatch")
                o.put("error", "输入未落地：粘贴后输入框为「${rb.take(60)}」，不含目标「${text.take(60)}」")
                try { ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                    "DeviceCmd", "text PASTE readback mismatch arg=${text.take(60)} rb=${rb.take(60)}") } catch (ignored: Throwable) {}
            }
            else -> o.put("ok", true).put("readback", "unavailable") // 自绘控件读不到 → 信任已提交
        }
        o
    }

    /**
     * 从意图短语里解析时钟时间，返回 (小时, 分钟)。支持：
     *  - 「10分钟后 / 十分钟后 / 半小时后 / 1小时后」→ 相对当前时间
     *  - 「7点半 / 早上7:30 / 晚上8点 / 20:15」→ 绝对时间
     * 解析不到返回 null（直连层仍会打开正确的系统界面）。
     */
    private fun parseClockTime(s: String): Pair<Int, Int>? {
        val now = Calendar.getInstance()
        // 相对：N 分钟后（含中文数字、半小时）
        Regex("(半|[一二三四五六七八九十\\d]+)\\s*分钟?后").find(s)?.let { m ->
            val mins = when (m.groupValues[1]) {
                "半" -> 30 else -> cnNumToInt(m.groupValues[1])
            }
            if (mins in 1..600) {
                val t = Calendar.getInstance().apply { add(Calendar.MINUTE, mins) }
                return t.get(Calendar.HOUR_OF_DAY) to t.get(Calendar.MINUTE)
            }
        }
        // 相对：N 小时后
        Regex("([一二三四五六七八九十\\d]+)\\s*小时后").find(s)?.let { m ->
            val hrs = cnNumToInt(m.groupValues[1])
            if (hrs in 1..23) {
                val t = Calendar.getInstance().apply { add(Calendar.HOUR_OF_DAY, hrs) }
                return t.get(Calendar.HOUR_OF_DAY) to t.get(Calendar.MINUTE)
            }
        }
        // 绝对：H点M分 / H:M（24h）
        Regex("(\\d{1,2})\\s*[:：]\\s*(\\d{2})").find(s)?.let { m ->
            val h = m.groupValues[1].toInt(); val mi = m.groupValues[2].toInt()
            if (h in 0..23 && mi in 0..59) return h to mi
        }
        Regex("(\\d{1,2}|[一二三四五六七八九十]+)\\s*点(半|(\\d{1,2})\\s*分?)?").find(s)?.let { m ->
            var h = cnNumToInt(m.groupValues[1])
            if (Regex("晚上|下午|夜里").containsMatchIn(s) && h < 12) h += 12
            val mi = when (m.groupValues[2]) {
                "半" -> 30
                else -> m.groupValues[3].toIntOrNull() ?: 0
            }
            if (h in 0..23 && mi in 0..59) return h to mi
        }
        return null
    }

    /** 解析「N分钟/N小时」为秒，供 SET_TIMER 使用。 */
    private fun parseDurationSeconds(s: String): Int? {
        Regex("(半|[一二三四五六七八九十\\d]+)\\s*小时").find(s)?.let { m ->
            val hrs = if (m.groupValues[1] == "半") 0.5 else cnNumToInt(m.groupValues[1]).toDouble()
            return (hrs * 3600).toInt().takeIf { it in 1..86400 }
        }
        Regex("(半|[一二三四五六七八九十\\d]+)\\s*分钟").find(s)?.let { m ->
            val mins = if (m.groupValues[1] == "半") 30 else cnNumToInt(m.groupValues[1])
            return (mins * 60).takeIf { it in 1..86400 }
        }
        return null
    }

    /**
     * 与 CodexWeb PhoneControlBridge.build 完全同构的白名单命令。
     * 之前这里用了 `monkey -p pkg`（缺事件数）、`am start url`（缺 -d）、
     * `input keyevent HOME`（缺数字码）等无效命令，表现为「点了执行但手机没反应」。
     */
    private fun build(action: String, a: String): String? = when (action) {
        "tap" -> {
            val v = a.split(Regex("\\s+"))
            if (v.size == 2 && v.all { isInt(it) }) {
                // v6.9.3: 坐标轻微漂移，模拟真实手指接触面（非精确单点）。
                val (dx, dy) = drift(v[0].toInt(), v[1].toInt())
                "input tap $dx $dy"
            } else null
        }
        "swipe" -> {
            val v = a.split(Regex("\\s+"))
            if (v.size in 4..5 && v.all { isInt(it) }) {
                val x1 = v[0].toInt(); val y1 = v[1].toInt()
                val x2 = v[2].toInt(); val y2 = v[3].toInt()
                // v6.1.3: 未给 duration 时补 700ms 慢速拖动。瞬时 swipe 会触发
                // 惯性甩动，滚轮/时间选择器一次跳很多格、无法精确对准（用户反馈
                // 「滑动幅度太大」）；慢速拖动时控件跟随手指位移，可逐格微调。
                // AI 显式给出第 5 个数时尊重原值，不改其意图。
                val samePoint = x1 == x2 && y1 == y2
                val dur = if (v.size == 4) 700 else (v[4].toIntOrNull() ?: 0)
                // v6.6.6: 原地长按兜底最小 2000ms（vivo 长按阈值高，1200ms 常不触发）。
                val safeDur = if (samePoint && dur in 1..1999) 2000 else dur
                // v6.9.3: 初始坐标轻微漂移。原地长按起终点【同步漂相同量】——必须保持仍是
                // 同一个点，否则会被系统识别成拖动而非长按（长按彻底失效）。普通滑动只漂
                // 起点、终点原样，保证滑动幅度/方向不变（不伤滚轮精度）。
                if (samePoint) {
                    val (dx, dy) = drift(x1, y1)
                    "input swipe $dx $dy $dx $dy $safeDur"
                } else {
                    val (dx, dy) = drift(x1, y1)
                    "input swipe $dx $dy $x2 $y2 $safeDur"
                }
            } else null
        }
        "text" -> if (a.isNotBlank()) "input text ${q(a)}" else null
        "key" -> {
            val codes = mapOf(
                "HOME" to 3, "BACK" to 4, "RECENTS" to 187, "POWER" to 26,
                "VOLUP" to 24, "VOLDOWN" to 25, "MUTE" to 0, "ENTER" to 66,
                "DEL" to 67, "CAMERA" to 27, "PLAY" to 85, "PAUSE" to 85
            )
            codes[a.uppercase()]?.let { "input keyevent $it" } ?: if (isInt(a)) "input keyevent $a" else null
        }
        // v6.1.0 通用能力·系统意图直连层：AI 的 openapp/appsearch 若命中「系统设置类意图」，
        // 直接翻译成 Android 标准 intent 落到正确的系统界面，绕开滚轮/多级菜单这类
        // OCR 永远点不明白的 GUI。与闹钟/日历等单个应用无关，是一组通用规则。
        // 只识别用户动作里明确出现的意图词，绝不改变普通第三方应用的打开/搜索行为。
        // v6.1.6: 撤掉 systemIntent 改写层——不再把 AI 的 openapp 意图偷换成 SET_ALARM/
        // SET_TIMER 等标准 intent。那层在 vivo 上不生效，且违背「相信 AI、不改写意图」。
        // openapp 就是如实拉起指定包名，交给上层视觉闭环/看+点去完成后续操作。
        "openapp" ->
            if (Regex("^[A-Za-z0-9_.]+$").matches(a))
                "monkey -p ${q(a)} -c android.intent.category.LAUNCHER 1" else null
        // v6.46: 对话输入 chat 的 native 兜底——正常由本地 chat helper 全流程接管，
        // 这里只在主编排 deterministic 阶段被 submit 时兜底为"拉起应用"（解析第一段
        // 别名/包名），后续点框/输入/发送仍由视觉闭环入口 hook 的本地链完成。
        "chat" -> launchTargetPkg("chat", a)?.let { pkg ->
            "monkey -p ${q(pkg)} -c android.intent.category.LAUNCHER 1"
        }
        // 「B站 周杰伦」这类应用内搜索：别名走官方 deep link，未知包名走 ACTION_SEARCH。
        "appsearch" -> {
            val v = a.split(Regex("\\s+"), 2)
            if (v.size != 2 || v[1].isBlank() || v[1].length > 200) null
            else {
                // v6.1.6: 撤掉 systemIntent 改写层——AI 说 appsearch 就是要在应用内搜索，
                // 不再被底层偷偷改写成 SET_ALARM（vivo 不生效、且改写 AI 意图导致空转）。
                run {
                val app = v[0]
                val kw = v[1]
                var tpl: String? = null
                val pkg = when (app.lowercase()) {
                    "bili", "bilibili", "b站", "哔哩哔哩" -> {
                        tpl = "bilibili://search?keyword=%s"; "tv.danmaku.bili"
                    }
                    "douyin", "抖音" -> {
                        tpl = "snssdk1128://search?keyword=%s"; "com.ss.android.ugc.aweme"
                    }
                    "taobao", "淘宝" -> {
                        tpl = "taobao://s?keyword=%s"; "com.taobao.taobao"
                    }
                    "zhihu", "知乎" -> {
                        tpl = "zhihu://search?q=%s"; "com.zhihu.android"
                    }
                    "weibo", "微博" -> {
                        tpl = "sinaweibo://searchall?q=%s"; "com.sina.weibo"
                    }
                    "netease", "网易云音乐" -> {
                        tpl = "orpheus://search?keyword=%s"; "com.netease.cloudmusic"
                    }
                    "jd", "京东" -> "com.jingdong.app.mall"
                    "baidu", "百度" -> "com.baidu.searchbox"
                    else -> if (Regex("^[A-Za-z0-9_.]{1,120}$").matches(app)) app else return null
                }
                val enc = runCatching { URLEncoder.encode(kw, "UTF-8") }.getOrNull() ?: return null
                if (tpl != null) {
                    val uri = tpl.format(enc)
                    "am start -a android.intent.action.VIEW -d ${q(uri)} -p ${q(pkg)}"
                } else {
                    // v6.28 根因修复（反馈包 FILE_1797517402286）：未知包名（如闲鱼
                    // com.taobao.idlefish）此前拼 "https://www.baidu.com/s?wd=词" 却带
                    // -p 闲鱼包名 → ACTION_VIEW 让闲鱼去打开 baidu 网页 URL，闲鱼无此
                    // Activity → "Activity not started, unable to resolve Intent"，appsearch
                    // 假失败、主编排反复重试烧 token。关键词无法在无 deep link 的第三方 App
                    // 里一步填入，改为只 MONKEY 拉起应用到前台，交给视觉闭环点搜索框+text 搜索。
                    // 浏览器类（com.android.browser 等）本就应走 openurl，不在此列。
                    "monkey -p ${q(pkg)} -c android.intent.category.LAUNCHER 1"
                }
                }
            }
        }
        "openurl" ->
            if (Regex("^https?://[^\\s]+$").matches(a))
                "am start -a android.intent.action.VIEW -d ${q(a)}" else null
        "dial" ->
            if (Regex("^[0-9+*#\\- ]+$").matches(a))
                "am start -a android.intent.action.DIAL -d ${q("tel:" + a.replace(" ", ""))}" else null
        "wifi", "bluetooth" -> if (a == "on" || a == "off") "svc $action $a" else null
        "airplane" -> if (a == "on" || a == "off") {
            val v = if (a == "on") "1" else "0"
            val b = if (a == "on") "true" else "false"
            "settings put global airplane_mode_on $v; " +
                "am broadcast -a android.intent.action.AIRPLANE_MODE --ez state $b"
        } else null
        "brightness" -> if (a.toIntOrNull() in 1..255) "settings put system screen_brightness $a" else null
        "timeout" -> if (a == "never") "settings put system screen_off_timeout 2147483647"
                     else if (isInt(a)) "settings put system screen_off_timeout $a" else null
        "screenshot" -> "screencap -p /sdcard/Pictures/cxweb-shot-${System.currentTimeMillis()}.png"
        // ocr 不是 shell 命令，在 execute() 里单独处理，这里只放行校验。
        "ocr", "ocr_xy", "tap_text" -> ""
        else -> null
    }

    /**
     * v141 识屏：无障碍截屏 -> 内置 PaddleOCR -> 文本回传。
     * 与灵感识屏共用同一套引擎(MlKitOcr)和截屏(SidebarAccessibilityService)，
     * 但不需要用户手势/浮窗会话，供 AI 主动调用。
     */
    private suspend fun executeOcr(withCoord: Boolean = false): JSONObject {
        val o = JSONObject()
        val svc = SidebarAccessibilityService.getInstance()
        if (svc == null) {
            o.put("ok", false)
            o.put("error", "无障碍服务未开启：请到系统设置启用本启动器的无障碍服务后重试")
            return o
        }
        var shot: ManagedBitmap? = null
        try {
            shot = svc.takeManagedScreenshot()
            if (shot == null) {
                o.put("ok", false)
                o.put("error", "截屏失败：系统未授予截屏权限，或当前界面不允许截屏")
                return o
            }
            val bitmap = shot.requireBitmap()
            // v6.9.1（方案A）：先剔除底部 AI 提示浮层，缓存与文本都基于过滤后的节点。
            val rawNodes = MlKitOcr.detect(bitmap)
            val nodes = filterBottomOverlay(rawNodes, bitmap.height)
            lastOcrH = bitmap.height
            // v6.6: 缓存带坐标识别结果供紧随其后的 tap_text 复用（省一次全屏识别）。
            if (withCoord && nodes.isNotEmpty()) {
                lastOcrNodes = nodes
                lastOcrAt = System.currentTimeMillis()
            }
            var text = formatOcrText(nodes, withCoord, bitmap.width, bitmap.height)
            // v6.1.0: 带坐标识屏（视觉闭环每轮 observe 走这条）附带可交互控件语义，
            // 让 AI 面对滚轮/自定义控件时也能"看清"可点的按钮/开关/输入框。
            // 纯环境信息、限量 24 条，不改任何 system prompt / 缓存前缀。
            if (withCoord) {
                val hints = runCatching { collectClickableHints(svc) }.getOrDefault("")
                if (hints.isNotEmpty()) text += "\n\n" + hints
                // v6.7.7: 软键盘弹出时给一条"发送键"提示——反馈包实证 AI 会把
                // Gboard 字母键（如 @978,1797 的键盘按键）误当"发送按钮"去点，
                // 实际既不发送也不收键盘。这里只报"键盘已弹出"这一客观环境事实
                // + 两种正确的发送方式，不指挥具体动作、不进 system 前缀/缓存。
                // 用 IME 窗口存在性判断，比在 OCR 文本里猜"换行/符号/中英"可靠。
                val imeVisible = runCatching {
                    svc.windows?.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } == true
                }.getOrDefault(false)
                if (imeVisible) {
                    text += "\n\n【软键盘已弹出】键盘区字母/符号键不是发送键，点它只会输入字符。" +
                        "发送已输入的文字：优先直接 tap 上方【可交互控件】里标「疑似发送键·输入行最右」的项" +
                        "（按输入框同一行右侧位置推断，键盘区已排除，这是最可靠的发送方式）；" +
                        "只有当该发送键项确实不存在时，才退而用 key ENTER。切勿点键盘字母键。"
                }
            }
            o.put("ok", true)
            o.put("cmd", if (withCoord) "ocr_xy" else "ocr")
            o.put("exit", 0)
            o.put("out", text)
            o.put("count", nodes.size)
        } catch (t: Throwable) {
            o.put("ok", false)
            o.put("error", "识屏失败：${t.javaClass.simpleName}: ${t.message}")
        } finally {
            runCatching { shot?.close() }
        }
        return o
    }

    /**
     * 把 OCR 节点格式化成给 AI 的文本。当前按屏幕从上到下、从左到右读取顺序输出；
     * 这是"重要信息"定义的唯一入口，后续要去掉状态栏噪音/按语义聚合只改这里。
     */
    private fun formatOcrText(
        nodes: ArrayList<ru.queuejw.lumetro.inspire.ScreenContentNode>,
        withCoord: Boolean = false,
        imgW: Int = 0,
        imgH: Int = 0
    ): String {
        val items = nodes.mapNotNull { node ->
            val content = node.content?.trim()?.replace('\n', ' ')?.replace('\r', ' ')
            if (content.isNullOrEmpty()) null else Pair(content, node.bound)
        }
        if (items.isEmpty()) return "（屏幕上未识别到文字）"
        return buildString {
            if (withCoord) {
                append("屏幕尺寸 ${imgW}x${imgH}（左上角为原点）：\n")
                items.forEach { (s, b) ->
                    // v6.10.1: 坐标锚点从"文字框中心"改为"文字框左上角"。
                    // 反馈包 FILE_1797350061505 实证：AI 抄中心坐标 13:00@211,1532
                    // 去长按，落在文字正中却弹不出删除菜单（vivo 列表项的长按热区
                    // 更靠条目左侧/整体行区，文字正中常命中不可长按的子区域）。
                    // 改用左上角 b.left,b.top 作为统一锚点，AI 抄它 tap/swipe 时
                    // 落在条目起始侧，更贴近真实列表项热区。system 前缀说的是
                    // "中心像素坐标"属缓存红线不能改，故 user 段标题同步声明为左上角。
                    append(s).append(" @").append(b.left).append(',').append(b.top).append('\n')
                }
            } else {
                append("屏幕文字识别结果：\n")
                items.forEachIndexed { i, pair -> append("${i + 1}. ").append(pair.first).append('\n') }
            }
        }.trim()
    }

    /**
     * v6.7.7: 滑动起点避让明显的按钮控件——纯本地纠偏，零 token、不碰提示词/缓存前缀。
     * 反馈包实证：AI 连续 7 次下 `swipe 540 1800 540 800`，起点 (540,1800) 正好压在
     * "新建闹钟 @540,1875 (Button)" 上，手势被按钮吞掉、列表纹丝不动（每轮 OCR 完全相同）。
     * 这里在原生执行前扫一遍无障碍节点：若起点落在【明确的按钮类控件】bounds 内，
     * 把起点沿滑动反方向挪到该按钮边界外，终点保持不变（滑动方向/幅度大体不变）。
     * 只纠偏 Button/Image/Check/Switch 等明确按钮，不动 Scrollable 容器与 EditText，
     * 也不动原地长按（起终点相同）——避免误伤列表项滑动与删除长按。
     */
    private suspend fun sanitizeSwipeStart(action: String, arg: String): String {
        if (action != "swipe") return arg
        val v = arg.trim().split(Regex("\\s+"))
        if (v.size !in 4..5 || !v.all { it.toIntOrNull() != null }) return arg
        val x1 = v[0].toInt(); val y1 = v[1].toInt()
        val x2 = v[2].toInt(); val y2 = v[3].toInt()
        if (x1 == x2 && y1 == y2) return arg // 原地长按：不动
        val svc = SidebarAccessibilityService.getInstance() ?: return arg
        val dm = runCatching { svc.resources.displayMetrics }.getOrNull() ?: return arg
        val sw = dm.widthPixels; val sh = dm.heightPixels
        return withAccessibilityNodes(svc, readText = false, nodeLimit = 400, depthLimit = 24) { nodes ->
            val hitRect = nodes.firstOrNull { n ->
                if (!n.readable) return@firstOrNull false
                val info = n.info
                val clickable = info.isClickable || info.isLongClickable || info.isCheckable
                if (!clickable || info.isScrollable) return@firstOrNull false
                val cls = info.className?.toString()?.substringAfterLast('.') ?: ""
                val buttonLike = cls.contains("Button", true) || cls.contains("Image", true) ||
                        cls.contains("Check", true) || cls.contains("Switch", true) ||
                        cls.contains("Radio", true) || cls.contains("Toggle", true)
                buttonLike && x1 in n.bounds.left..n.bounds.right && y1 in n.bounds.top..n.bounds.bottom
            }?.bounds?.let { android.graphics.Rect(it) }
            if (hitRect == null) return@withAccessibilityNodes arg
            val b = hitRect
            val pad = 14
            var nx = x1; var ny = y1
            when {
                y2 > y1 -> ny = b.top - pad      // 下滑：起点上移出按钮
                y2 < y1 -> ny = b.bottom + pad  // 上滑：起点下移出按钮
                x2 > x1 -> nx = b.left - pad    // 右滑：起点左移
                x2 < x1 -> nx = b.right + pad   // 左滑：起点右移
            }
            nx = nx.coerceIn(0, sw - 1)
            ny = ny.coerceIn(0, sh - 1)
            val adjusted = listOf(nx, ny, x2, y2).joinToString(" ") +
                    (if (v.size == 5) " " + v[4] else "")
            try { ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                "DeviceCmd", "swipe起点避让按钮 @${b.centerX()},${b.centerY()} -> $nx,$ny") } catch (_: Throwable) {}
            adjusted
        }
    }

    /** v6.6: 经 Shizuku 反射通道执行 `input tap x y`，返回是否正常下发。供 tap_text 两路径复用。 */
    private fun tapAtWithShizuku(x: Int, y: Int): Boolean {
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) return false
        val cmd = "input tap $x $y"
        val mm = Shizuku::class.java.getDeclaredMethod(
            "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
        mm.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val proc = mm.invoke(null, arrayOf("/system/bin/sh", "-c", cmd), null, null) as Process
        runCatching { proc.outputStream?.close() }
        runCatching { proc.inputStream.use { it.readBytes() } }
        return proc.waitFor() == 0
    }

    /**
     * v150: 运行时"点击屏幕文字"——截图 -> OCR -> 用 target 匹配文本块 ->
     * 取匹配框中心 -> Shizuku `input tap`。匹配不到绝不乱点（返回 ok=false + 候选列表）。
     * target 支持 "第一个xxx" / "含xxx" 语义：去掉序数/前缀后做包含匹配，
     * 多个命中时按屏幕从上到下取第一个（或按显式第N个）。
     */
    private suspend fun executeTapText(rawTarget: String): JSONObject {
        val o = JSONObject()
        val svc = SidebarAccessibilityService.getInstance()
        if (svc == null) {
            o.put("ok", false)
            o.put("error", "无障碍服务未开启：请到系统设置启用本启动器的无障碍服务后重试")
            return o
        }
        var shot: ManagedBitmap? = null
        try {
            // 解析序数："第一个xxx" / "第2个xxx" / "第2 xxx"
            var ordinal = 1
            var target = rawTarget.trim()
            val m = Regex("^第\\s*([一二三四五六七八九十\\d]+)\\s*个?").find(target)
            if (m != null) {
                ordinal = cnNumToInt(m.groupValues[1])
                target = target.substring(m.range.last + 1).trim()
            }
            var keyword = target.replace(Regex("^含|['\"]$"), "").trim()
            if (keyword.isEmpty()) keyword = target

            // v6.6.10: tap_text 命中歧义修复。反馈包 FILE_1797293202575 逐帧坐实：
            // 删除确认框上"删除此闹钟？"(标题 @529,1687) 与 "删除"(按钮 @540,1887)
            // 都含关键词"删除"，旧逻辑按 y 排序取第一个 → 点到标题(无效)，AI 反复点
            // 4 次都删不掉。改为"纯按钮词优先"评分，越像按钮越靠前：
            //   0=完全等于关键词(纯按钮)  1=短前缀+关键词  2=普通  3=疑问句/长叙述/浮层乱码
            // 浮层自身文字("决定下一步…、长按后点删除"等长句)天然落到 3、排最后，
            // 避免点到覆盖在屏幕底部的日志浮层(悬浮窗)而触发急停。Ordinal 仍在同层内按 y 取。
            fun matchRank(c: String): Int {
                val s = c.trim()
                if (s.equals(keyword, ignoreCase = true)) return 0
                if (s.length <= keyword.length + 2 && s.endsWith(keyword, ignoreCase = true)) return 1
                if (s.any { it in "？?…。，,." } || s.length > keyword.length + 4) return 3
                return 2
            }
            fun compareMatch(a: ru.queuejw.lumetro.inspire.ScreenContentNode,
                              b: ru.queuejw.lumetro.inspire.ScreenContentNode): Int {
                val r = matchRank(a.content ?: "").compareTo(matchRank(b.content ?: ""))
                if (r != 0) return r
                val y = (a.bound.top / 40).compareTo(b.bound.top / 40)
                if (y != 0) return y
                return a.bound.left.compareTo(b.bound.left)
            }

            // v6.6: 优先复用 observe 刚做的带坐标 OCR（4s 内），省掉一次截屏+全屏识别。
            // 只有缓存里命中目标文字才用（screenshot/OCR 都省了）；没命中仍走实时识别，
            // 保证新弹出的界面/变化后的屏幕不会被旧缓存带偏。
            val cachedRaw = if (System.currentTimeMillis() - lastOcrAt <= OCR_CACHE_TTL_MS) lastOcrNodes else null
            // v6.9.1（方案A）：缓存路径同样过滤底部浮层，杜绝命中浮层回显文字。
            val cached = cachedRaw?.let { filterBottomOverlay(it, lastOcrH) }
            val cachedSorted = cached?.filter { !it.content.isNullOrBlank() }
                ?.sortedWith(::compareMatch)
            val cachedMatch = cachedSorted?.filter { (it.content ?: "").contains(keyword, ignoreCase = true) }
            if (!cachedMatch.isNullOrEmpty()) {
                val pick = cachedMatch[(ordinal - 1).coerceIn(0, cachedMatch.size - 1)]
                o.put("ok", true)
                o.put("reused_ocr", true)
                o.put("x", pick.bound.centerX())
                o.put("y", pick.bound.centerY())
                o.put("matched", pick.content)
                val tapped = tapAtWithShizuku(pick.bound.centerX(), pick.bound.centerY())
                o.put("exit", if (tapped) 0 else -1)
                return o
            }
            shot = svc.takeManagedScreenshot()
            if (shot == null) {
                o.put("ok", false)
                o.put("error", "截屏失败：系统未授予截屏权限，或当前界面不允许截屏")
                return o
            }
            val bitmap = shot.requireBitmap()
            // v6.9.1（方案A）：实时识别同样剔除底部浮层，两路径行为一致。
            val rawNodes = MlKitOcr.detect(bitmap)
            val nodes = filterBottomOverlay(rawNodes, bitmap.height)
            // v6.6.10: 按"纯按钮词优先"排序（见 matchRank），"第一个"才是真按钮而非标题/浮层文字
            val sorted = nodes.filter { !it.content.isNullOrBlank() }
                .sortedWith(::compareMatch)
            val matched = if (keyword.isEmpty()) sorted else
                sorted.filter { (it.content ?: "").contains(keyword, ignoreCase = true) }
            if (matched.isEmpty()) {
                o.put("ok", false)
                o.put("error", "屏幕上没找到文字「$keyword」，未执行点击")
                o.put("out", formatOcrText(nodes, true, bitmap.width, bitmap.height))
                o.put("count", 0)
                return o
            }
            val pick = matched[(ordinal - 1).coerceIn(0, matched.size - 1)]
            val x = pick.bound.centerX()
            val y = pick.bound.centerY()
            val tapped = tapAtWithShizuku(x, y)
            o.put("ok", true)
            o.put("cmd", "input tap $x $y")
            o.put("exit", if (tapped) 0 else -1)
            o.put("out", "已点击「${pick.content}」@$x,$y")
            o.put("count", matched.size)
        } catch (t: Throwable) {
            o.put("ok", false)
            o.put("error", "点击文字失败：${t.javaClass.simpleName}: ${t.message}")
        } finally {
            runCatching { shot?.close() }
        }
        return o
    }

    private fun cnNumToInt(s: String): Int {
        val t = s.trim()
        t.toIntOrNull()?.let { return it }
        val map = mapOf("一" to 1, "二" to 2, "三" to 3, "四" to 4, "五" to 5,
                        "六" to 6, "七" to 7, "八" to 8, "九" to 9, "十" to 10)
        if (t in map) return map[t]!!
        if (t.startsWith("十") && t.length == 2) return 10 + (map[t[1].toString()] ?: 0)
        return 1
    }
}
