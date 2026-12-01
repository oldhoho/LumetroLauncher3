package ru.queuejw.lumetro.ai.pages

import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import ru.queuejw.lumetro.ai.AiConsoleClient
import ru.queuejw.lumetro.ai.CodexUi
import ru.queuejw.lumetro.ai.CodexUi.actionCard
import ru.queuejw.lumetro.ai.CodexUi.button
import ru.queuejw.lumetro.ai.CodexUi.checkRow
import ru.queuejw.lumetro.ai.CodexUi.divider
import ru.queuejw.lumetro.ai.CodexUi.edit
import ru.queuejw.lumetro.ai.CodexUi.hint
import ru.queuejw.lumetro.ai.CodexUi.label
import ru.queuejw.lumetro.ai.CodexUi.mono
import ru.queuejw.lumetro.ai.CodexUi.row
import ru.queuejw.lumetro.ai.CodexUi.root
import ru.queuejw.lumetro.ai.CodexUi.section
import ru.queuejw.lumetro.ai.CodexUi.segment
import ru.queuejw.lumetro.ai.CodexUi.status
import ru.queuejw.lumetro.ai.CodexUi.tinyButton
import ru.queuejw.lumetro.ai.CodexUi.title
import ru.queuejw.lumetro.ai.CodexUi.toggleButton
import ru.queuejw.lumetro.ai.PhoneControl

private fun showJson(ctx: Context, toast: ToastFn, r: JSONObject?) {
    if (r == null) { toast(AiConsoleClient.apiError()); return }
    androidx.appcompat.app.AlertDialog.Builder(ctx)
        .setTitle("结果")
        .setMessage(r.toString(2).take(4000))
        .setPositiveButton("关闭", null)
        .show()
}

private fun join(base: String, name: String) = if (base.isBlank()) name else "$base/$name"

/** 设备动作共用一个作用域，避免每次点击都创建无生命周期的 CoroutineScope */
private val deviceActionScope = kotlinx.coroutines.MainScope()

/** 终端 / 工具环境共用：异步执行并存 pcap/安装包这类长任务，输出实时刷新 */
private fun runLong(
    ctx: Context,
    cmd: String,
    outBox: TextView,
    onDone: (String) -> Unit = {}
) {
    val body = JSONObject()
        .put("cmd", cmd)
        .put("session", AiConsoleClient.currentSessionId().orEmpty())
        .put("timeout", 600)
        .put("async", true).toString()
    AiConsoleClient.api("POST", "/api/exec", body) { r ->
        val job = r?.optString("job").orEmpty()
        if (job.isBlank()) {
            outBox.text = "启动失败：${AiConsoleClient.apiError()}"
            return@api
        }
        fun tick(tries: Int) {
            // 页面销毁或轮询超过 5 分钟后停止，避免脱离窗口的 View 继续发请求
            if (!outBox.isAttachedToWindow) return
            if (tries > 600) {
                outBox.text = "查询超时（已等待约 5 分钟），任务可能仍在运行"
                return
            }
            AiConsoleClient.api("GET", "/api/exec/state?job=$job", null) { st ->
                if (!outBox.isAttachedToWindow) return@api
                if (st == null) { outBox.text = "查询失败：${AiConsoleClient.apiError()}"; return@api }
                val text = (st.optString("out") + st.optString("err")).trim()
                outBox.text = if (st.optBoolean("done"))
                    "[完成 · 退出码 ${st.optInt("code")} · ${st.optLong("ms")}ms]\n${text.take(6000)}"
                else "[执行中… ${st.optLong("ms")}ms]\n${text.take(6000)}"
                if (st.optBoolean("done")) onDone(st.optString("out")) else outBox.postDelayed({ tick(tries + 1) }, 500)
            }
        }
        outBox.text = "任务已提交，等待输出…"
        tick(0)
    }
}

// ------------------------------------------------------------------ 设置

fun settingsPage(ctx: Context, toast: ToastFn): View = root(ctx) {
    title("设置", "Web 端共享配置（收藏/能力/记忆）+ 启动器性能选项")

    val pollStatus = TextView(ctx).apply {
        textSize = 11f; setTextColor(CodexUi.color("#FF9EFFB0"))
    }
    section("Web 消息同步（性能）") {
        hint("先用轻量签名判断历史/会话状态是否变化，变化才拉全量；同时跟随网页端改的模式与快速开关。本地任务运行时自动跳过。")
        val opts = listOf(
            "" to "关闭", "1500" to "1.5 秒", "3000" to "3 秒",
            "5000" to "5 秒", "10000" to "10 秒"
        )
        val selected = if (AiConsoleClient.historyPollingEnabled())
            AiConsoleClient.historyPollInterval().toString() else ""
        fun refreshStatus() {
            pollStatus.text = if (!AiConsoleClient.historyPollingEnabled())
                "当前：已关闭（不会自动同步 Web 新消息）"
            else "当前：每 ${AiConsoleClient.historyPollInterval() / 1000} 秒检查一次历史；无新消息时只有一次轻量 GET"
        }
        segment(opts, selected) { value ->
            if (value.isEmpty()) AiConsoleClient.setHistoryPolling(false)
            else AiConsoleClient.setHistoryPolling(true, value.toLong())
            refreshStatus()
            toast(if (value.isEmpty()) "已关闭 Web 同步轮询" else "轮询间隔已更新")
        }
        addView(pollStatus)
        refreshStatus()
    }

    section("上下文审查记录") {
        hint("关闭后不再保存每次对话的 prompt / 用量；已有记录仍可在审查页查看。")
        val box = TextView(ctx).apply { textSize = 11f; setTextColor(CodexUi.color("#FF9EFFB0")) }
        fun refresh() {
            box.text = if (AiConsoleClient.contextRecordEnabled()) "当前：正在记录" else "当前：已暂停记录"
        }
        row {
            toggleButton("审查记录", AiConsoleClient.contextRecordEnabled()) {
                AiConsoleClient.setContextRecord(!AiConsoleClient.contextRecordEnabled())
                refresh()
            }
        }
        addView(box); refresh()
    }

    section("CodexWeb 服务器") {
        hint("带凭证的完整地址：http://<IP>:8123/?cxkey=<凭证>")
        val urlEdit = edit("http://127.0.0.1:8123/?cxkey=...", AiConsoleClient.currentInputUrl())
        row {
            button("保存并重连") {
                val raw = urlEdit.text.toString().trim()
                if (AiConsoleClient.setServer(ctx, raw) == null) toast("地址无效")
                else {
                    toast("已保存，正在连接…")
                    AiConsoleClient.checkServer { ok, msg -> toast(msg) }
                }
            }
            button("测试连接") { AiConsoleClient.checkServer { ok, msg -> toast(msg) } }
        }
        status("当前：" + try { AiConsoleClient.serverLabel() } catch (e: Exception) { "地址解析失败：${e.message}" })
    }

    section("模型与 API（写后端 config）") {
        hint("API Key 与 Base URL 写在设备端 CodexWeb 后端，Key 不会被回显")
        val urlEdit2 = edit("https://api.deepseek.com", "https://api.deepseek.com")
        val modelEdit = edit("模型名", "deepseek-flash")
        val keyEdit = edit("API Key（sk-...）", "")
        row {
            button("DeepSeek") { urlEdit2.setText("https://api.deepseek.com"); modelEdit.setText("deepseek-flash") }
            button("OpenAI") { urlEdit2.setText("https://api.openai.com/v1"); modelEdit.setText("gpt-4o-mini") }
        }
        row {
            button("保存配置") {
                val body = JSONObject()
                    .put("key", keyEdit.text.toString().trim())
                    .put("url", urlEdit2.text.toString().trim())
                    .put("model", modelEdit.text.toString().trim()).toString()
                AiConsoleClient.api("POST", "/api/setup", body) {
                    toast(if (it != null) "配置已保存" else AiConsoleClient.apiError())
                }
            }
            button("查看状态") { AiConsoleClient.api("GET", "/api/api-status") { showJson(ctx, toast, it) } }
        }
    }

    // 与 Web 设置页「完全体能力」对齐：记忆 / 上下文压缩 / 自动标题 / 智能模式提醒
    section("完全体能力（与 Web 端共享）") {
        hint("与网页端设置页同一份 caps.json；关闭某项即回到极简直连。改动立即生效于两端下一次对话。")
        val capBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        addView(capBox)
        val capsInfo = listOf(
            "memory" to "长期记忆 · 把本会话 MEMORY.md 注入请求",
            "compact" to "上下文压缩 · 历史过长时压成摘要",
            "auto_title" to "自动标题 · 首轮后自动命名会话"
        )
        fun reload() {
            AiConsoleClient.api("GET", "/api/capabilities") { resp ->
                // 后端返回 {"caps": {...}, "defaults": {...}}，不是平铺在顶层。
                // Web 端 loadCaps() 同样读 r.caps；缺失时回落到后端 defaults。
                val caps = resp?.optJSONObject("caps") ?: JSONObject()
                val defaults = resp?.optJSONObject("defaults") ?: JSONObject()
                capBox.removeAllViews()
                capsInfo.forEach { (key, label) ->
                    val on = if (caps.has(key)) caps.optBoolean(key) else defaults.optBoolean(key, true)
                    capBox.row {
                        toggleButton(label, on) {
                            val patch = JSONObject().put(key, !on)
                            AiConsoleClient.api("POST", "/api/capabilities", patch.toString()) { r ->
                                toast(if (r != null) "能力已更新，Web 端同步" else AiConsoleClient.apiError())
                                reload()
                            }
                        }
                    }
                }
            }
        }
        reload()
        // 智能模式提醒策略：两端共用同一份共享配置，按模式真实能力判断
        hint("智能模式提醒：按每个模式的真实能力判断；模式改名或改开关后两端立即跟着变。")
        segment(
            listOf("off" to "关闭", "cautious" to "仅能力不足", "eager" to "主动识别"),
            AiConsoleClient.suggestCfg().policy
        ) { p ->
            val cur = AiConsoleClient.suggestCfg()
            AiConsoleClient.saveSuggestCfg(cur.copy(policy = p)) { ok, msg ->
                toast(if (ok) "提醒策略已更新，Web 端同步" else msg)
            }
        }
        hint("优先建议模式：缺能力时优先推荐；「自动」按能力顺序挑。")
        segment(
            listOf("auto" to "自动") +
                AiConsoleClient.MODE_DEFAULTS.keys.map { it to AiConsoleClient.modeLabel(it) },
            AiConsoleClient.suggestCfg().preferred
        ) { pref ->
            val cur = AiConsoleClient.suggestCfg()
            AiConsoleClient.saveSuggestCfg(cur.copy(preferred = pref)) { ok, msg ->
                toast(if (ok) "优先建议模式已更新，Web 端同步" else msg)
            }
        }
        // MEMORY.md 编辑器（与 Web 设置页同一份文件）
        val memEdit = edit("每行一条长期记忆…", "", singleLine = false)
        row {
            button("读取记忆") {
                val sid = AiConsoleClient.currentSessionId()
                if (sid.isNullOrBlank()) toast("请先建立会话")
                else AiConsoleClient.api("GET", "/api/memory?s=${AiConsoleClient.urlEncode(sid)}") { r ->
                    memEdit.setText(r?.optString("text").orEmpty())
                    toast(if (r != null) "已读取 MEMORY.md" else AiConsoleClient.apiError())
                }
            }
            button("保存记忆") {
                val sid = AiConsoleClient.currentSessionId()
                if (sid.isNullOrBlank()) toast("请先建立会话")
                else AiConsoleClient.api(
                    "POST", "/api/memory?s=${AiConsoleClient.urlEncode(sid)}",
                    JSONObject().put("text", memEdit.text.toString()).toString()
                ) { toast(if (it != null) "记忆已保存，下次对话生效" else AiConsoleClient.apiError()) }
            }
        }
        // edit() 扩展函数内部已 addView，不能重复添加，否则
        // IllegalStateException: The specified child already has a parent
    }

    section("启动凭证 / 原生能力") {
        row {
            button("启动 URL") { AiConsoleClient.api("GET", "/api/launch-url") { showJson(ctx, toast, it) } }
            button("能力配置") { AiConsoleClient.api("GET", "/api/capabilities") { showJson(ctx, toast, it) } }
            button("存储限制") { AiConsoleClient.api("GET", "/api/guide") { showJson(ctx, toast, it) } }
        }
    }
}

// ------------------------------------------------------------------ 文件

fun filesPage(ctx: Context, toast: ToastFn, onPick: () -> Unit): View = root(ctx) {
    title("文件管理", "浏览会话工作区；支持打开、编辑、删除与上传")

    var path = ""
    val crumbs = TextView(ctx).apply {
        textSize = 11f; setTextColor(CodexUi.color("#FF88CCFF"))
        setPadding(0, 0, 0, CodexUi.dp(ctx, 6))
    }
    addView(crumbs)
    val listBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    addView(listBox)

    // 提前创建编辑器对象：列表点击回调里也要填入路径，不能等到声明之后才可见
    fun styledEdit(hintText: String, singleLine: Boolean) = EditText(ctx).apply {
        hint = hintText
        setTextColor(Color.WHITE)
        setHintTextColor(CodexUi.color("#AA9AA0A8"))
        textSize = 13f
        isSingleLine = singleLine
        minHeight = if (singleLine) 0 else CodexUi.dp(ctx, 90)
        background = CodexUi.roundedBg(ctx, "#FF1B1B1B", 7)
        setPadding(CodexUi.dp(ctx, 9), CodexUi.dp(ctx, 8), CodexUi.dp(ctx, 9), CodexUi.dp(ctx, 8))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = CodexUi.dp(ctx, 5) }
    }
    val fileEdit = styledEdit("文件路径（点上方文件名自动填入）", true)
    val fileText = styledEdit("文件内容", false)

    fun reload() {
        crumbs.text = "工作区：/" + path.ifBlank { "" }
        AiConsoleClient.api("GET",
            "/api/files/list?s=${AiConsoleClient.currentSessionId().orEmpty()}&p=${AiConsoleClient.urlEncode(path)}"
        ) { r ->
            listBox.removeAllViews()
            val arr = r?.optJSONArray("entries") ?: JSONArray()
            if (arr.length() == 0) listBox.hint("空目录")
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                val name = e.optString("name")
                val dir = e.optBoolean("dir")
                val card = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(CodexUi.dp(ctx, 9), CodexUi.dp(ctx, 6),
                        CodexUi.dp(ctx, 9), CodexUi.dp(ctx, 6))
                    background = CodexUi.roundedBg(ctx, "#FF242424", 8)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = CodexUi.dp(ctx, 5) }
                }
                card.addView(TextView(ctx).apply {
                    text = (if (dir) "目录  " else "文件  ") + name +
                        if (dir) "" else "  · ${e.optLong("size")} B"
                    textSize = 12f; setTextColor(Color.WHITE)
                    maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE
                    setOnClickListener {
                        if (dir) { path = join(path, name); reload() }
                        else fileEdit.setText(join(path, name)); fileText.setText("")
                    }
                })
                card.row {
                    if (!dir) tinyButton("打开") {
                        AiConsoleClient.api("GET",
                            "/api/files/read?s=${AiConsoleClient.currentSessionId().orEmpty()}&p=${AiConsoleClient.urlEncode(join(path, name))}"
                        ) { rr ->
                            fileEdit.setText(join(path, name))
                            fileText.setText(rr?.optString("text").orEmpty())
                            if (rr?.optBoolean("binary") == true) toast("二进制文件，请在网页端下载")
                        }
                    }
                    tinyButton("删除") {
                        val target = join(path, name)
                        CodexUi.confirm(ctx, "删除文件？", "将永久删除会话工作区里的 $target，无法撤销。") {
                            AiConsoleClient.api("POST", "/api/files/delete",
                                JSONObject().put("s", AiConsoleClient.currentSessionId().orEmpty())
                                    .put("p", target).toString()) {
                                toast(if (it != null) "已删除" else AiConsoleClient.apiError()); reload()
                            }
                        }
                    }
                }
                listBox.addView(card)
            }
        }
    }

    section("目录操作") {
        row {
            button("上级") {
                path = path.split("/").dropLast(1).joinToString("/")
                reload()
            }
            button("刷新") { reload() }
            button("新建目录") {
                androidx.appcompat.app.AlertDialog.Builder(ctx).apply {
                    setTitle("目录名")
                    val input = EditText(ctx)
                    setView(input)
                    setPositiveButton("创建") { _, _ ->
                        val name = input.text.toString().trim().trim('/')
                        if (name.isNotBlank()) AiConsoleClient.api("POST", "/api/files/mkdir",
                            JSONObject().put("s", AiConsoleClient.currentSessionId().orEmpty())
                                .put("p", join(path, name)).toString()) { reload() }
                    }
                    setNegativeButton("取消", null)
                    show()
                }
            }
            button("上传") { onPick() }
        }
    }

    section("文本编辑器") {
        addView(fileEdit)
        addView(fileText)
        row {
            button("读取") {
                AiConsoleClient.api("GET",
                    "/api/files/read?s=${AiConsoleClient.currentSessionId().orEmpty()}&p=${AiConsoleClient.urlEncode(fileEdit.text.toString().trim())}"
                ) { r -> fileText.setText(r?.optString("text").orEmpty()) }
            }
            button("保存") {
                AiConsoleClient.api("POST", "/api/files/write",
                    JSONObject().put("s", AiConsoleClient.currentSessionId().orEmpty())
                        .put("p", fileEdit.text.toString().trim())
                        .put("text", fileText.text.toString()).toString()) {
                    toast(if (it != null) "已保存" else AiConsoleClient.apiError())
                }
            }
            button("删除") {
                val target = fileEdit.text.toString().trim()
                if (target.isBlank()) { toast("请先填写文件路径"); return@button }
                CodexUi.confirm(ctx, "删除文件？", "将永久删除会话工作区里的 $target，无法撤销。") {
                    AiConsoleClient.api("POST", "/api/files/delete",
                        JSONObject().put("s", AiConsoleClient.currentSessionId().orEmpty())
                            .put("p", target).toString()) {
                        toast("已删除"); reload()
                    }
                }
            }
        }
    }
    reload()
}

// ------------------------------------------------------------ 抓包 / APK

private const val ENSURE_JAVA =
    "command -v java >/dev/null 2>&1 || apk add --no-cache openjdk17-jre-headless >/dev/null 2>&1 || true"
private const val APKTOOL_INSTALL = ENSURE_JAVA +
    "; mkdir -p /opt/apktool && cp /codexweb/tools/apktool.jar /opt/apktool/apktool.jar" +
    " && echo '#!/bin/sh' > /usr/local/bin/apktool" +
    " && echo 'exec java -jar /opt/apktool/apktool.jar \"\$@\"' >> /usr/local/bin/apktool" +
    " && chmod +x /usr/local/bin/apktool && echo '--- apktool ---' && apktool --version"
private const val JADX_INSTALL = ENSURE_JAVA +
    "; mkdir -p /opt/jadx && cp /codexweb/tools/jadx.jar /opt/jadx/jadx.jar" +
    " && echo '#!/bin/sh' > /usr/local/bin/jadx" +
    " && echo 'exec java -cp /opt/jadx/jadx.jar jadx.cli.JadxCLI \"\$@\"' >> /usr/local/bin/jadx" +
    " && chmod +x /usr/local/bin/jadx && echo '--- jadx ---' && jadx --version"
private const val PROBE_CMD = "for c in tcpdump dig java apktool jadx; do printf \"%-10s \" \"\$c\";" +
    " command -v \"\$c\" 2>/dev/null || echo \"-\"; done"

private data class ToolDef(val id: String, val name: String, val desc: String,
                           val install: String, val uninstall: String)

private val CAPTURE_TOOLS = listOf(
    ToolDef("tcpdump", "tcpdump", "命令行抓包，导出 pcap", "apk add --no-cache tcpdump", "apk del tcpdump"),
    ToolDef("dig", "dig", "DNS 查询与诊断", "apk add --no-cache bind-tools", "apk del bind-tools")
)
private val APK_TOOLS = listOf(
    ToolDef("java", "java (JRE)", "apktool / jadx 的运行依赖",
        "apk add --no-cache openjdk17-jre-headless", "apk del openjdk17-jre-headless"),
    ToolDef("apktool", "apktool", "APK 反编译 / 回编译（内置 jar，离线可装）",
        APKTOOL_INSTALL, "rm -f /usr/local/bin/apktool /opt/apktool/apktool.jar"),
    ToolDef("jadx", "jadx", "DEX 反编译成 Java 源码（内置 jar，离线可装）",
        JADX_INSTALL, "rm -f /usr/local/bin/jadx /opt/jadx/jadx.jar")
)

private fun toolPage(
    ctx: Context, toast: ToastFn,
    titleText: String, desc: String, tools: List<ToolDef>,
    promptCards: List<Triple<String, String, String>>,
    onPrompt: (String) -> Unit
): View = root(ctx) {
    title(titleText, desc)
    val statusBox = TextView(ctx).apply {
        textSize = 11f; setTextColor(CodexUi.color("#FFD0D8D0"))
    }
    val summaryBox = TextView(ctx).apply {
        textSize = 11.5f; setTextColor(CodexUi.color("#FF9EFFB0"))
    }
    // checks = 勾选状态（缺失项默认勾选）；states = 探测结果，null 表示尚未探测
    val checks = tools.map { it.id to true }.toMap().toMutableMap()
    val states = mutableMapOf<String, Boolean>()
    val listBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    fun renderChecks() {
        listBox.removeAllViews()
        tools.forEach { t ->
            val have = states[t.id]
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(CodexUi.dp(ctx, 6), CodexUi.dp(ctx, 5), CodexUi.dp(ctx, 6), CodexUi.dp(ctx, 5))
                background = CodexUi.roundedBg(ctx, "#FF1E1E1E", 8)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = CodexUi.dp(ctx, 5) }
            }
            val box = android.widget.CheckBox(ctx).apply {
                isChecked = checks[t.id] == true
                setOnCheckedChangeListener { _, v -> checks[t.id] = v }
            }
            row.addView(box, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            row.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(ctx).apply {
                    text = t.name; textSize = 12f; setTextColor(Color.WHITE)
                })
                addView(TextView(ctx).apply {
                    text = t.desc; textSize = 10.5f; setTextColor(CodexUi.color("#AA9AA0A8"))
                })
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(TextView(ctx).apply {
                text = when (have) {
                    null -> "？ 未探测"
                    true -> "✓ 可用"
                    false -> "✗ 缺失"
                }
                textSize = 11f
                setTextColor(CodexUi.color(when (have) {
                    null -> "#AA9AA0A8"
                    true -> "#FF9EFFB0"
                    false -> "#FFFF9A9A"
                }))
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            listBox.addView(row)
        }
        if (states.isEmpty()) {
            summaryBox.text = "尚未探测"
        } else {
            val have = tools.filter { states[it.id] == true }.map { it.name }
            val miss = tools.filter { states[it.id] == false }.map { it.name }
            summaryBox.text = "可用：${have.joinToString("、").ifBlank { "无" }} · " +
                "缺失：${miss.joinToString("、").ifBlank { "无" }}"
        }
    }

    fun doProbe() {
        statusBox.text = "探测中…"
        runLong(ctx, PROBE_CMD, statusBox) { out ->
            tools.forEach { t ->
                val m = Regex("^${t.id}\\s+(\\S+)", RegexOption.MULTILINE).find(out)
                val ok = m != null && m.groupValues[1] != "-"
                states[t.id] = ok
                checks[t.id] = !ok  // 缺失项默认勾选
            }
            renderChecks()
        }
    }

    fun applyTools(install: Boolean) {
        val selected = tools.filter { checks[it.id] == true }
        if (selected.isEmpty()) { toast("请先勾选工具"); return }
        val parts = mutableListOf<String>()
        selected.forEach { t ->
            parts.add("echo '=== ${if (install) "安装" else "卸载"} ${t.name} ==='")
            parts.add(if (install) t.install else t.uninstall)
        }
        parts.add("echo '=== FINAL PROBE ==='")
        parts.add(PROBE_CMD)
        runLong(ctx, parts.joinToString("\n"), statusBox) { out ->
            val tail = out.lastIndexOf("=== FINAL PROBE ===")
            val probe = if (tail >= 0) out.substring(tail) else out
            tools.forEach { t ->
                val m = Regex("^${t.id}\\s+(\\S+)", RegexOption.MULTILINE).find(probe)
                val ok = m != null && m.groupValues[1] != "-"
                states[t.id] = ok
                checks[t.id] = !ok
            }
            renderChecks()
        }
    }

    section("工具环境") {
        hint("探测后缺失项默认勾选；安装/卸载在 proot 沙箱执行，输出实时刷新。")
        addView(listBox)
        addView(summaryBox)
        row {
            button("探测环境") { doProbe() }
            button("安装勾选") { applyTools(true) }
            button("卸载勾选") {
                CodexUi.confirm(ctx, "卸载勾选的工具？",
                    "将从 proot 沙箱中移除已勾选的工具，之后需要重新安装才能使用。",
                    positive = "确认卸载") { applyTools(false) }
            }
        }
        addView(statusBox)
    }
    renderChecks()
    doProbe()  // 进入页面自动探测，用户无需先手点即可看到可用/缺失

    section("通过对话使用") {
        promptCards.forEach { (t, d, p) -> actionCard(t, d, "填入对话") { onPrompt(p) } }
    }
    hint("仅用于分析你自己的设备或已获授权的目标。")
}

fun capturePage(ctx: Context, toast: ToastFn, onPrompt: (String) -> Unit): View = toolPage(
    ctx, toast,
    "网络抓包", "在 proot/Alpine 里按需安装抓包工具，或把分析任务交给 Codex。",
    CAPTURE_TOOLS,
    listOf(
        Triple("抓包命令", "安装 tcpdump 后抓包并存到工作区，交给 Codex 解析。",
            "请给出在 proot/Alpine 里用 tcpdump 对默认网卡抓包、保存 pcap 到当前工作区的完整命令，并说明各参数含义。"),
        Triple("HTTP(S) 分析", "解析自有应用的 HTTP 日志，定位接口与异常状态。",
            "请写一个纯 Python 标准库的脚本，解析工作区里的 HTTP 请求日志，统计状态码与耗时分布，并输出便于阅读的表格。"),
        Triple("证书与 HTTPS", "理解证书校验与本地调试代理的风险边界。",
            "请解释 HTTPS 证书校验原理，以及本地调试代理为什么需要安装根证书；说明其中的安全风险与适用边界。"),
        Triple("pcap 解析", "把 pcap 放进工作区，让 Codex 写离线解析器。",
            "工作区里如果放了 pcap 文件，请用 Python 写一个最小解析器，读出数据链路层类型与前面若干数据包的协议摘要。")
    ), onPrompt
)

fun apkPage(ctx: Context, toast: ToastFn, onPrompt: (String) -> Unit): View = toolPage(
    ctx, toast,
    "APK 工具", "探测 Java / apktool / jadx；缺失工具可在 guest 内离线安装。",
    APK_TOOLS,
    listOf(
        Triple("工具链探测", "检查当前可用工具并给出安装方案。",
            "请根据终端探测结果，说明当前环境可用的 APK 工具，并为缺失工具给出 Alpine apk 的安装命令。"),
        Triple("反编译", "解包、Manifest、资源、dex 的静态分析步骤。",
            "请把工作区里的 APK 当作待分析样本，给出一套完整的静态分析步骤：解包、看 AndroidManifest、反编译 dex、定位敏感权限与组件，并写出对应命令。"),
        Triple("构建与签名", "生成 keystore、对齐、签名与验证。",
            "请写一个脚本，用 keytool 生成调试 keystore，再用 zipalign -p 4 和 apksigner 完成 APK 对齐、签名与验证；说明每一步的作用。"),
        Triple("清单分析", "解析包名、权限、组件与 SDK 版本。",
            "请写一个 Python 脚本，从工作区的 APK 中解析 AndroidManifest，列出包名、版本、权限、Activity/Service/Receiver 与最低 SDK 版本。")
    ), onPrompt
)

// ------------------------------------------------------------------ 终端

fun terminalPage(ctx: Context, toast: ToastFn, onPrompt: (String) -> Unit): View = root(ctx) {
    title("终端", "在 proot 沙箱内执行命令；长任务后台运行，输出实时刷新")
    val outBox = TextView(ctx).apply {
        textSize = 11f; setTextColor(CodexUi.color("#FFD0D8D0"))
        setPadding(CodexUi.dp(ctx, 8), CodexUi.dp(ctx, 6),
            CodexUi.dp(ctx, 8), CodexUi.dp(ctx, 6))
        background = CodexUi.roundedBg(ctx, "#FF141414", 6)
    }
    val cmdEdit = edit("命令，如：uname -a", "")
    section("执行") {
        row {
            button("运行") {
                val cmd = cmdEdit.text.toString().trim()
                if (cmd.isBlank()) return@button
                if (cmd == "clear") { outBox.text = ""; return@button }
                outBox.text = "$ $cmd\n"
                runLong(ctx, cmd, outBox)
            }
            button("交给 AI") {
                val cmd = cmdEdit.text.toString().trim()
                if (cmd.isNotBlank()) onPrompt("解释这条命令并给出更安全/更完整的写法：$cmd")
            }
            button("清空") { outBox.text = "" }
        }
        addView(outBox)
    }
    section("快捷命令") {
        val chips = listOf(
            "系统信息" to "uname -a && cat /etc/os-release | head -3",
            "磁盘/文件" to "ls -la && df -h .",
            "已装工具" to "for c in apk busybox wget python3 tcpdump dig apktool jadx java; do printf '%-10s ' \"\$c\"; command -v \$c || echo '-'; done",
            "装 tcpdump" to "apk add --no-cache tcpdump",
            "装 apktool" to APKTOOL_INSTALL,
            "装 jadx" to JADX_INSTALL
        )
        chips.forEach { (label, cmd) ->
            row {
                button(label) { cmdEdit.setText(cmd); outBox.text = "$ $cmd\n"; runLong(ctx, cmd, outBox) }
            }
        }
    }
    hint("命令只运行在 App 自带的 proot 沙箱内，不会获得设备真实 root 权限。")
}

// ------------------------------------------------------------------ 技能

fun skillsPage(ctx: Context, toast: ToastFn): View = root(ctx) {
    title("模块 DIY", "自然语言生成手机技能草稿，检查后保存为白名单动作")
    val listBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    addView(listBox)

    var draft: JSONObject? = null
    fun reload() {
        AiConsoleClient.api("GET", "/api/skills") { r ->
            listBox.removeAllViews()
            val arr = r?.optJSONArray("skills") ?: JSONArray()
            if (arr.length() == 0) listBox.hint("还没有技能模块")
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val card = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(CodexUi.dp(ctx, 9), CodexUi.dp(ctx, 7),
                        CodexUi.dp(ctx, 9), CodexUi.dp(ctx, 7))
                    background = CodexUi.roundedBg(ctx, "#FF262626", 9)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = CodexUi.dp(ctx, 5) }
                }
                card.addView(TextView(ctx).apply {
                    text = (if (s.optBoolean("enabled")) "[已启用] " else "[已停用] ") + s.optString("name")
                    textSize = 12f; setTextColor(Color.WHITE)
                })
                card.addView(TextView(ctx).apply {
                    text = s.optString("desc").take(180)
                    textSize = 10.5f; setTextColor(CodexUi.color("#FFCCCCCC"))
                })
                card.row {
                    tinyButton(if (s.optBoolean("enabled")) "停用" else "启用") {
                        AiConsoleClient.api("POST", "/api/skills/toggle",
                            JSONObject().put("id", s.optString("id"))
                                .put("enabled", !s.optBoolean("enabled")).toString()) { reload() }
                    }
                    tinyButton("删除") {
                        CodexUi.confirm(ctx, "删除技能模块？",
                            "模块「${s.optString("name")}」将被删除，手机控制模式不能再调用它。") {
                            AiConsoleClient.api("POST", "/api/skills/delete",
                                JSONObject().put("id", s.optString("id")).toString()) {
                                toast("已删除"); reload()
                            }
                        }
                    }
                }
                listBox.addView(card)
            }
        }
    }

    // 草稿编辑器：生成后把 name/desc/steps 填进输入框，用户能直观检查并修改，
    // 保存时从输入框读回，而不是保存内存里那份看不到的草稿。
    val draftBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    var nameEdit: EditText? = null
    var descEdit: EditText? = null
    val stepRows = mutableListOf<Triple<EditText, EditText, EditText>>()

    fun addStep(step: JSONObject?) {
        val rowView = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, CodexUi.dp(ctx, 3), 0, CodexUi.dp(ctx, 3))
        }
        fun field(hintText: String, value: String): EditText = EditText(ctx).apply {
            hint = hintText
            setText(value)
            setTextColor(Color.WHITE)
            setHintTextColor(CodexUi.color("#AA9AA0A8"))
            textSize = 10.5f
            background = CodexUi.roundedBg(ctx, "#FF1B1B1B", 6)
            layoutParams = LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = CodexUi.dp(ctx, 3) }
        }
        val actionEdit = field("动作", step?.optString("action") ?: "tap")
        val argEdit = field("参数", step?.optString("arg") ?: "")
        val labelEdit = field("说明", step?.optString("label") ?: "")
        rowView.addView(actionEdit)
        rowView.addView(argEdit)
        rowView.addView(labelEdit)
        draftBox.addView(rowView)
        stepRows.add(Triple(actionEdit, argEdit, labelEdit))
    }

    fun renderEditor(skill: JSONObject?) {
        draftBox.removeAllViews()
        stepRows.clear()
        if (skill == null) {
            draftBox.hint("尚未生成草稿。点上方「AI 生成」后，草稿会显示在这里供检查修改。")
            return
        }
        nameEdit = draftBox.edit("模块名称", skill.optString("name"))
        descEdit = draftBox.edit("用途说明", skill.optString("desc"))
        draftBox.label("步骤（动作 / 参数 / 说明）")
        val arr = skill.optJSONArray("steps") ?: JSONArray()
        if (arr.length() == 0) addStep(null) else
            for (i in 0 until arr.length()) addStep(arr.optJSONObject(i))
        draftBox.hint("参数里的 {关键词} 会在执行时由 AI 填入；动作只能用白名单里的值。")
    }

    section("生成草稿") {
        val specEdit = edit("描述模块，可用 {关键词} 表示运行时参数", "", singleLine = false)
        row {
            button("AI 生成") {
                val spec = specEdit.text.toString().trim()
                if (spec.isBlank()) { toast("请先描述"); return@button }
                toast("正在生成…")
                AiConsoleClient.api("POST", "/api/skills/draft",
                    JSONObject().put("spec", spec).toString()) { r ->
                    val skill = r?.optJSONObject("skill")
                    draft = skill
                    if (skill != null) {
                        renderEditor(skill)
                        toast("草稿已生成，请检查步骤和参数后保存")
                    } else toast(AiConsoleClient.apiError())
                }
            }
            button("加一步") { addStep(null) }
        }
        addView(draftBox)
        renderEditor(null)
        row {
            button("保存草稿") {
                val name = nameEdit?.text?.toString()?.trim().orEmpty()
                if (name.isBlank()) { toast("请先生成草稿"); return@button }
                val steps = JSONArray()
                stepRows.forEach { (a, g, l) ->
                    steps.put(JSONObject()
                        .put("action", a.text.toString().trim())
                        .put("arg", g.text.toString().trim())
                        .put("label", l.text.toString().trim()))
                }
                val skill = JSONObject()
                    .put("name", name)
                    .put("desc", descEdit?.text?.toString()?.trim().orEmpty())
                    .put("steps", steps)
                AiConsoleClient.api("POST", "/api/skills/save",
                    JSONObject().put("skill", skill).toString()) {
                    toast(if (it != null) "已保存模块" else AiConsoleClient.apiError()); reload()
                }
            }
            button("刷新列表") { reload() }
        }
    }
    reload()
}

// ------------------------------------------------------------------ 手机控制

fun devicePage(ctx: Context, toast: ToastFn): View = root(ctx) {
    title("手机控制", "Shizuku 授权 + 白名单动作手动执行；与 Web 端同一套动作")
    val statusBox = TextView(ctx).apply { textSize = 11f; setTextColor(CodexUi.color("#FFD0D8D0")) }
    val outBox = TextView(ctx).apply {
        text = "（尚无输出）"
        textSize = 11f
        setTextColor(CodexUi.color("#FFD0D8D0"))
    }
    section("授权状态") {
        fun refresh() {
            val s = PhoneControl.status(ctx)
            statusBox.text = when {
                s.optBoolean("ok") -> "已就绪 · Shizuku 已授权（API ${s.optInt("serverVersion")}）"
                !s.optBoolean("installed") -> "未检测到 Shizuku，请先安装并启动 Shizuku App"
                !s.optBoolean("binder") -> "Shizuku 服务未连接，请在 Shizuku App 中启动服务"
                !s.optBoolean("attached") -> "握手未完成，请彻底退出本 App 再重开"
                else -> "尚未授权，点下方「请求授权」并在系统弹窗中允许"
            } + if (s.has("error")) "\n诊断：${s.optString("error")}" else ""
        }
        row {
            button("刷新状态") { refresh() }
            button("打开 Shizuku") {
                val r = PhoneControl.openShizuku(ctx)
                if (!r.optBoolean("ok")) toast(r.optString("error"))
            }
            button("请求授权") {
                val r = PhoneControl.request()
                toast(if (r.optBoolean("sent")) "授权请求已送达" else r.optString("error"))
                outBox.postDelayed({ refresh() }, 1200)
            }
        }
        addView(statusBox); refresh()
    }

    val prefs = ctx.getSharedPreferences("ai_console", Context.MODE_PRIVATE)
    var caps = try {
        JSONArray(prefs.getString("phone_caps", """["input"]"""))
    } catch (e: Exception) { JSONArray().put("input") }
    fun saveCaps() { prefs.edit().putString("phone_caps", caps.toString()).apply() }
    fun has(cap: String) = (0 until caps.length()).any { caps.optString(it) == cap }

    section("允许的能力") {
        listOf("input" to "输入手势（点击/滑动/输入/按键）",
            "apps" to "应用与网址（打开应用、网址、拨号盘）",
            "system" to "系统开关（Wi-Fi/蓝牙/飞行模式/亮度/熄屏）",
            "screen" to "截图").forEach { (id, label) ->
            checkRow(label, "", has(id)) { on ->
                val next = JSONArray()
                for (i in 0 until caps.length()) if (caps.optString(i) != id) next.put(caps.optString(i))
                if (on) next.put(id)
                caps = next; saveCaps()
            }
        }
    }

    section("执行动作") {
        // 结果框放在动作列表上方，点完立刻能看到反馈（之前在列表底部，视觉上像点击无效）
        addView(outBox)
        val groups = mapOf(
            "input" to listOf("tap" to "x y", "swipe" to "x1 y1 x2 y2 [ms]",
                "text" to "文本", "key" to "HOME/BACK/ENTER/..."),
            "apps" to listOf("openapp" to "包名", "appsearch" to "B站 周杰伦",
                "openurl" to "https://...", "dial" to "号码"),
            "system" to listOf("wifi" to "on/off", "bluetooth" to "on/off",
                "airplane" to "on/off", "brightness" to "1-255", "timeout" to "never/毫秒"),
            "screen" to listOf("screenshot" to "")
        )
        groups.forEach { (cap, actions) ->
            if (!has(cap)) return@forEach
            actions.forEach { (action, placeholder) ->
                val argEdit = edit("$action · $placeholder", "")
                row {
                    button("执行 $action") {
                        val arg = argEdit.text.toString()
                        val cmd = PhoneControl.validate(action, arg)
                        if (cmd == null) {
                            outBox.text = "动作或参数不合法：$action $arg"
                            toast("动作或参数不合法：$action $arg")
                            return@button
                        }
                        if (outBox.text.toString().startsWith("执行中")) {
                            toast("上一条命令仍在执行，请稍候")
                            return@button
                        }
                        outBox.text = "执行中：$cmd …"
                        deviceActionScope.launch {
                            val r = PhoneControl.execute(action, arg)
                            if (!outBox.isAttachedToWindow) return@launch
                            outBox.text = if (r.optBoolean("ok")) {
                                "完成：$cmd\n退出码 ${r.optInt("exit")}\n" +
                                    (r.optString("out").ifBlank { "（无标准输出）" }) +
                                    (r.optString("err").takeIf { it.isNotBlank() }?.let { "\n错误输出：$it" } ?: "")
                            } else "失败：${r.optString("error")}"
                            toast(if (r.optBoolean("ok")) "执行完成（退出码 ${r.optInt("exit")}）"
                                  else "执行失败：${r.optString("error")}")
                        }
                    }
                }
            }
        }
    }
    hint("只控制你自己的设备。点击、输入与系统开关会真实作用于当前手机。")
}

// ------------------------------------------------------------------ 诊断

fun diagPage(ctx: Context, toast: ToastFn): View = root(ctx) {
    title("诊断与说明", "后端运行状态、连接健康与使用说明")
    val box = TextView(ctx).apply { textSize = 11f; setTextColor(CodexUi.color("#FFD0D8D0")) }
    section("运行诊断") {
        row {
            button("加载诊断") {
                AiConsoleClient.api("GET", "/api/diag") {
                    box.text = it?.toString(2)?.take(5000) ?: AiConsoleClient.apiError()
                }
            }
            button("健康检查") { AiConsoleClient.checkServer { ok, msg -> toast(msg) } }
            button("API 状态") { AiConsoleClient.api("GET", "/api/api-status") { showJson(ctx, toast, it) } }
            button("使用说明") {
                AiConsoleClient.api("GET", "/api/guide") { r ->
                    // 后端 /api/guide 返回结构化诊断 JSON，没有 text 字段；
                    // optString 对缺失键返回 ""，会让原来的兜底分支永远不触发。
                    val text = r?.toString(2)?.take(8000) ?: AiConsoleClient.apiError()
                    androidx.appcompat.app.AlertDialog.Builder(ctx)
                        .setTitle("使用说明").setMessage(text)
                        .setPositiveButton("关闭", null).show()
                }
            }
        }
        addView(box)
    }
}

// ------------------------------------------------------------------ 搜索

fun searchPage(ctx: Context, toast: ToastFn, onOpen: (String, String) -> Unit): View = root(ctx) {
    title("全局搜索", "搜索标题、分组与历史消息；与 Web 端同一接口")
    val query = edit("输入关键词（标题 / 分组 / 消息内容）", "")
    val listBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    addView(listBox)
    section("搜索") {
        row {
            button("搜索") {
                val q = query.text.toString().trim()
                if (q.isBlank()) { toast("请输入关键词"); return@button }
                AiConsoleClient.api("GET", "/api/sessions/search?q=${AiConsoleClient.urlEncode(q)}") { r ->
                    listBox.removeAllViews()
                    val arr = r?.optJSONArray("results") ?: JSONArray()
                    if (arr.length() == 0) listBox.hint("没有匹配的会话")
                    for (i in 0 until arr.length()) {
                        val s = arr.optJSONObject(i) ?: continue
                        val sid = s.optString("id")
                        val snippet = s.optString("snippet")
                        val card = LinearLayout(ctx).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(CodexUi.dp(ctx, 9), CodexUi.dp(ctx, 7),
                                CodexUi.dp(ctx, 9), CodexUi.dp(ctx, 7))
                            background = CodexUi.roundedBg(ctx, "#FF262626", 9)
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = CodexUi.dp(ctx, 5) }
                        }
                        card.addView(TextView(ctx).apply {
                            text = s.optString("title").ifBlank { sid }
                            textSize = 12.5f; setTextColor(Color.WHITE)
                        })
                        card.addView(TextView(ctx).apply {
                            text = "命中：${s.optJSONArray("matched_in")?.let { (0 until it.length()).joinToString("、") { i2 -> it.optString(i2) } }} · 分数 ${s.optInt("score")}"
                            textSize = 10.5f; setTextColor(CodexUi.color("#FF9EFFB0"))
                        })
                        if (snippet.isNotBlank()) card.addView(TextView(ctx).apply {
                            text = snippet.take(220)
                            textSize = 11f; setTextColor(CodexUi.color("#FFCCCCCC"))
                            maxLines = 3; ellipsize = TextUtils.TruncateAt.END
                        })
                        card.row {
                            // 带搜索词进入对话页，由对话页滚动定位并高亮命中的消息
                            tinyButton("定位命中") { onOpen(sid, q) }
                            tinyButton("仅打开会话") { onOpen(sid, "") }
                        }
                        listBox.addView(card)
                    }
                }
            }
            button("清空") { listBox.removeAllViews() }
        }
    }
}

// ------------------------------------------------------------------ 我的助手

/**
 * 跨会话私人助手：与 Web 端「我的助手」页共用 /api/secretary 系列接口。
 * 助手画像与用户档案由「编译画像」生成，也可手动改；用户笔记在对话中说
 * 「记住……」时自动追加；工作日志只增不改。四份数据都落在后端同一批文件，
 * 两端读写即时互通。助手聊天请用工作模式条里的「助手」模式。
 */
fun secretaryPage(ctx: Context, toast: ToastFn): View {
    // 视图引用与刷新函数前置声明：编辑框在各 section 内创建（保证位置正确），
    // 按钮点击时再通过持有者调用 reload/loadLog，避免局部函数前向引用。
    var pendingBox: TextView? = null
    var logBox: TextView? = null
    var personaEdit: EditText? = null
    var humanEdit: EditText? = null
    var notesEdit: EditText? = null
    var thresholdEdit: EditText? = null
    var reload: () -> Unit = {}
    var loadLog: () -> Unit = {}

    val view = root(ctx) {
        title("我的助手", "跨会话长期记忆与稳定人格 · 与 Web 端共享同一份数据")

        section("状态") {
            pendingBox = TextView(context).apply {
                textSize = 11.5f; setTextColor(CodexUi.color("#FFFFD479"))
            }
            addView(pendingBox)
            hint("助手在完成任务时自动记工作日志、在你明确要求时记笔记；点「编译画像」把素材整理成两份常驻文档。切到「助手」模式对话才会触发记录。")
            row {
                button("编译画像") {
                    CodexUi.confirm(
                        context, "编译画像",
                        "会读取工作日志与用户笔记，生成新的助手画像和用户档案。新会话将使用新画像；当前会话保持原有前缀不变，缓存不受影响。确定编译吗？",
                        "确定编译"
                    ) {
                        toast("编译中…")
                        AiConsoleClient.api("POST", "/api/secretary/compile", "{}") { r ->
                            if (r != null) {
                                toast("编译完成：画像 ${r.optInt("persona_chars")} 字 · 档案 ${r.optInt("human_chars")} 字")
                                reload()
                            } else toast("编译失败：${AiConsoleClient.apiError()}")
                        }
                    }
                }
                button("刷新") { reload() }
            }
        }

        section("助手画像 · persona") {
            hint("助手自己的人设：语气、详略、主动性、称呼、禁忌。由编译生成，也可手动改。")
            personaEdit = edit("还没有画像，聊几轮后点「编译画像」", "", singleLine = false)
            row { button("保存画像") {
                AiConsoleClient.api(
                    "POST", "/api/secretary/artefact",
                    JSONObject().put("which", "persona").put("text", personaEdit?.text.toString()).toString()
                ) { toast(if (it != null) "画像已保存，下一轮生效" else AiConsoleClient.apiError()) }
            } }
        }
        section("用户档案 · human") {
            hint("关于你的记录：背景、偏好、在意与避开的事。由编译生成，也可手动改。")
            humanEdit = edit("还没有档案，聊几轮后点「编译画像」", "", singleLine = false)
            row { button("保存档案") {
                AiConsoleClient.api(
                    "POST", "/api/secretary/artefact",
                    JSONObject().put("which", "human").put("text", humanEdit?.text.toString()).toString()
                ) { toast(if (it != null) "档案已保存，下一轮生效" else AiConsoleClient.apiError()) }
            } }
        }
        section("用户笔记") {
            hint("你说「记住……」时助手自动记下，也可在这里手动编辑；保存时后端会去重。")
            notesEdit = edit("例如：不吃辣，汇报先说结论", "", singleLine = false)
            row { button("保存笔记") {
                AiConsoleClient.api(
                    "POST", "/api/secretary/notes",
                    JSONObject().put("text", notesEdit?.text.toString()).toString()
                ) { r ->
                    if (r != null) { notesEdit?.setText(r.optString("notes")); toast("用户笔记已保存") }
                    else toast(AiConsoleClient.apiError())
                }
            } }
        }

        section("工作日志（只增不改）") {
            hint("助手完成任务时自动精简记录，编译读取最近 30 天。")
            logBox = TextView(context).apply {
                text = "加载中…"; textSize = 11.5f; setTextColor(CodexUi.color("#FFD0D8D0"))
            }
            addView(logBox)
            thresholdEdit = edit("提醒阈值（1-100）", "8", singleLine = true)
            row {
                button("保存阈值") {
                    val n = thresholdEdit?.text.toString().toIntOrNull() ?: 8
                    AiConsoleClient.api(
                        "POST", "/api/secretary/threshold", JSONObject().put("value", n).toString()
                    ) { toast(if (it != null) "提醒阈值已保存" else AiConsoleClient.apiError()) }
                }
                button("刷新日志") { loadLog() }
            }
        }
    }

    loadLog = {
        AiConsoleClient.api("GET", "/api/secretary/worklog") { r ->
            logBox?.text = if (r != null && r.optString("text").isNotBlank())
                r.optString("text")
            else "（还没有工作日志。切到「助手」模式聊几轮，完成明确任务后会自动记录。）"
        }
    }
    reload = {
        AiConsoleClient.api("GET", "/api/secretary") { r ->
            if (r == null) {
                pendingBox?.text = "加载失败：${AiConsoleClient.apiError()}"
                return@api
            }
            val persona = r.optString("persona")
            val human = r.optString("human")
            val notes = r.optString("notes")
            val pending = r.optInt("pending")
            val threshold = r.optInt("threshold", 8)
            val budget = r.optJSONObject("budget")
            val pBudget = budget?.optInt("persona", 1200) ?: 1200
            val hBudget = budget?.optInt("human", 1200) ?: 1200
            personaEdit?.hint = "还没有画像，聊几轮后点「编译画像」（$persona / $pBudget 字）"
            humanEdit?.hint = "还没有档案，聊几轮后点「编译画像」（$human / $hBudget 字）"
            notesEdit?.hint = "例如：不吃辣，汇报先说结论（当前 ${notes.length} 字）"
            personaEdit?.setText(persona)
            humanEdit?.setText(human)
            notesEdit?.setText(notes)
            thresholdEdit?.setText(threshold.toString())
            var stat = if (pending > 0)
                "${if (pending >= threshold) "建议编译 · " else ""}距上次编译新增 $pending 条素材"
            else "无待编译素材"
            if (!r.optBoolean("configured")) stat += " · 未配置 API，无法编译"
            pendingBox?.text = stat
            loadLog()
        }
    }
    reload()
    return view
}

// ------------------------------------------------------------------ 说明

fun guidePage(ctx: Context, toast: ToastFn): View = root(ctx) {
    title("使用说明", "来自 CodexWeb 后端的内置指南")
    val box = TextView(ctx).apply { textSize = 11.5f; setTextColor(CodexUi.color("#FFD8DEE0")) }
    section("指南") {
        AiConsoleClient.api("GET", "/api/guide") { r ->
            // 与诊断页一致：后端无 text 字段，直接渲染结构化 JSON。
            box.text = r?.toString(2)?.take(12000) ?: AiConsoleClient.apiError()
        }
        addView(box)
    }
}

// ------------------------------------------------------------------ 提示词库

fun promptsPage(ctx: Context, toast: ToastFn): View {
    var remoteConfigListener: (() -> Unit)? = null
    var flushNamesHook: (() -> Unit)? = null
    val page = root(ctx) {
    title("提示词与工作模式", "四种模式全部可自定义；系统词由模式自己携带")

    // 对齐 Web 端 renderMode()：选中哪个模式就编辑哪个，四种模式的名称/说明/
    // 推理强度/开关/携带系统词都可改，改动立即生效并保存在本机。
    val cfgBox = TextView(ctx).apply { textSize = 11f; setTextColor(CodexUi.color("#FF9EFFB0")) }
    val cfgArea = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    var presets = AiConsoleClient.promptPresets().toMutableList()

    // 模式名称/说明与 Web 端 cfgName 的 oninput 对齐：边输入边保存（防抖），
    // 失焦/离开页面立即补提交。旧版只在失焦时保存，用户改完名直接切到 Web
    // 查看时启动器根本没写服务端，这就是跨端改名看不到效果的根因。
    var modeNameEdit: EditText? = null
    var modeDescEdit: EditText? = null
    var editingMode = AiConsoleClient.currentMode()
    var pendingModeSave: Runnable? = null
    val modeSaveHandler = android.os.Handler(android.os.Looper.getMainLooper())
    var rebuildingCfg = false

    fun refreshCfgText() {
        val mode = AiConsoleClient.currentMode()
        val c = AiConsoleClient.modeCfg()
        val carried = if (c.prompt && c.promptId.isNotBlank())
            presets.firstOrNull { it.id == c.promptId }?.name ?: "（预设已删除）"
            else "（不注入）"
        cfgBox.text = "正在编辑「${AiConsoleClient.modeLabel(mode)}」：${c.desc}\n" +
            "推理 ${c.effort} · 思考 ${c.think} · 联网 ${c.search} · 系统词 $carried"
    }

    /** 把当前输入框里的名称/说明落盘。无变化时直接返回，避免无意义的 rev 竞争。 */
    fun flushModeNameDesc() {
        pendingModeSave?.let { modeSaveHandler.removeCallbacks(it) }
        pendingModeSave = null
        val ne = modeNameEdit ?: return
        val de = modeDescEdit ?: return
        val mode = editingMode
        val cur = AiConsoleClient.modeCfg(mode)
        val newName = ne.text.toString().trim()
            .ifBlank { AiConsoleClient.MODE_DEFAULTS[mode]?.name ?: "自定义" }
        val newDesc = de.text.toString().trim()
        if (newName == cur.name && newDesc == cur.desc) return
        AiConsoleClient.saveModeCfg(mode, cur.copy(name = newName, desc = newDesc))
        refreshCfgText()
    }
    flushNamesHook = { flushModeNameDesc() }

    fun rebuildCfgArea() {
        if (rebuildingCfg) return
        rebuildingCfg = true
        try {
        // 重建前先把旧输入框内容写出去，避免远端刷新/切模式时把未提交的改名丢掉。
        flushModeNameDesc()
        cfgArea.removeAllViews()
        val mode = AiConsoleClient.currentMode()
        editingMode = mode
        val c = AiConsoleClient.modeCfg(mode)
        fun editField(key: String, value: String, labelText: String, maxLen: Int): EditText {
            cfgArea.label(labelText)
            return cfgArea.edit("", value).apply {
                filters = arrayOf(android.text.InputFilter.LengthFilter(maxLen))
            }
        }
        val nameEdit = editField("name", c.name, "模式名称（显示在工作模式条上）", 12)
        val descEdit = editField("desc", c.desc, "模式说明", 60)
        modeNameEdit = nameEdit
        modeDescEdit = descEdit

        // 与 Web 的 oninput + 500ms 防抖一致：输入即保存，不等失焦。
        var suppressWatcher = true
        val saveWatcher = object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (suppressWatcher) return
                pendingModeSave?.let { modeSaveHandler.removeCallbacks(it) }
                val runnable = Runnable { flushModeNameDesc() }
                pendingModeSave = runnable
                modeSaveHandler.postDelayed(runnable, 450L)
            }
        }
        nameEdit.addTextChangedListener(saveWatcher)
        descEdit.addTextChangedListener(saveWatcher)
        suppressWatcher = false
        nameEdit.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) flushModeNameDesc() }
        descEdit.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) flushModeNameDesc() }

        cfgArea.label("推理强度")
        cfgArea.segment(listOf("minimal" to "极简", "low" to "低", "medium" to "中", "high" to "高"),
            c.effort) { effort ->
            AiConsoleClient.saveModeCfg(mode, AiConsoleClient.modeCfg(mode).copy(effort = effort))
            refreshCfgText()
        }
        cfgArea.row {
            toggleButton("深度思考", c.think) {
                val cur = AiConsoleClient.modeCfg(mode)
                AiConsoleClient.saveModeCfg(mode, cur.copy(think = !cur.think)); refreshCfgText()
            }
            toggleButton("联网检索", c.search) {
                val cur = AiConsoleClient.modeCfg(mode)
                AiConsoleClient.saveModeCfg(mode, cur.copy(search = !cur.search)); refreshCfgText()
            }
            toggleButton("注入系统词", c.prompt) {
                val cur = AiConsoleClient.modeCfg(mode)
                AiConsoleClient.saveModeCfg(mode, cur.copy(prompt = !cur.prompt)); rebuildCfgArea()
            }
        }
        if (c.prompt) {
            cfgArea.label("携带系统词（该模式发送时注入）")
            val opts = listOf("" to "（不注入）") + presets.map { it.id to it.name }
            cfgArea.segment(opts, c.promptId) { pid ->
                AiConsoleClient.saveModeCfg(mode, AiConsoleClient.modeCfg(mode).copy(promptId = pid))
                refreshCfgText()
            }
        }
        // v106: 自定义模式专属——会话管理/助手记忆/直连API 三项能力开关
        if (mode == "custom") {
            cfgArea.label("能力开关（自定义模式专属）")
            cfgArea.row {
                toggleButton("会话管理", c.ctx) {
                    val cur = AiConsoleClient.modeCfg(mode)
                    AiConsoleClient.saveModeCfg(mode, cur.copy(ctx = !cur.ctx)); refreshCfgText()
                }
                toggleButton("助手记忆", c.memory) {
                    val cur = AiConsoleClient.modeCfg(mode)
                    AiConsoleClient.saveModeCfg(mode, cur.copy(memory = !cur.memory)); refreshCfgText()
                }
                toggleButton("直连 API", c.direct) {
                    val cur = AiConsoleClient.modeCfg(mode)
                    AiConsoleClient.saveModeCfg(mode, cur.copy(direct = !cur.direct)); refreshCfgText()
                }
            }
        }
        cfgArea.row {
            button("恢复默认模式") {
                CodexUi.confirm(ctx, "恢复默认模式？",
                    "四种模式的名称、说明、推理强度、开关与系统词绑定都会还原为出厂默认；提示词预设不受影响。") {
                    // 先断开旧输入框引用，避免 rebuild 时把旧值重新写回服务端
                    modeNameEdit = null
                    modeDescEdit = null
                    AiConsoleClient.resetModeDefs(); toast("已恢复默认模式")
                    cfgBox.text = ""
                    rebuildCfgArea()
                }
            }
        }
        refreshCfgText()
        } finally {
            rebuildingCfg = false
        }
    }

    section("工作模式") {
        val keys = AiConsoleClient.MODE_DEFAULTS.keys.toList()
        val modes = keys.map { it to AiConsoleClient.modeLabel(it) }
        segment(modes, AiConsoleClient.currentMode()) { mode ->
            AiConsoleClient.setMode(mode) { ok, msg ->
                toast(if (ok) "已切换：$msg" else msg)
                if (ok) rebuildCfgArea()
            }
        }
        hint("内部标识固定（后端按它区分直连/技能编排/Codex）；名称、说明与全部配置都可自定义，改动立即生效。")
    }

    section("模式配置") {
        addView(cfgArea)
        addView(cfgBox)
    }
    rebuildCfgArea()

    var active = AiConsoleClient.activePromptId()
    val listBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    val nameEdit = EditText(ctx)
    val textEdit = EditText(ctx)

    // 预设增删改后要刷新模式配置区，否则「携带系统词」列表是旧的
    fun syncCfgAfterPresets() { rebuildCfgArea() }

    fun renderEditor() {
        val p = presets.firstOrNull { it.id == active } ?: presets.firstOrNull() ?: return
        nameEdit.setText(p.name)
        textEdit.setText(p.text)
    }
    fun renderList() {
        listBox.removeAllViews()
        presets.forEach { p ->
            val tv = TextView(ctx).apply {
                text = (if (p.id == active) "● " else "  ") + p.name
                textSize = 11.5f
                setTextColor(CodexUi.color(if (p.id == active) "#FF88CCFF" else "#FFDDDDDD"))
                setPadding(CodexUi.dp(ctx, 7), CodexUi.dp(ctx, 5),
                    CodexUi.dp(ctx, 7), CodexUi.dp(ctx, 5))
                setOnClickListener { active = p.id; AiConsoleClient.setActivePromptId(p.id); renderList(); renderEditor() }
            }
            listBox.addView(tv)
        }
    }
    renderList(); renderEditor()

    section("系统词预设") {
        addView(listBox)
        row {
            button("新建") {
                val id = "p" + System.currentTimeMillis().toString(36)
                presets.add(AiConsoleClient.PromptPreset(id, "未命名预设", ""))
                active = id
                AiConsoleClient.savePromptPresets(presets)
                AiConsoleClient.setActivePromptId(id)
                renderList(); renderEditor(); syncCfgAfterPresets()
            }
            button("保存") {
                val p = presets.firstOrNull { it.id == active } ?: return@button
                val updated = p.copy(name = nameEdit.text.toString().trim().ifBlank { "未命名预设" },
                    text = textEdit.text.toString())
                presets = presets.map { if (it.id == active) updated else it }.toMutableList()
                AiConsoleClient.savePromptPresets(presets)
                renderList(); syncCfgAfterPresets(); toast("预设已保存")
            }
            button("删除") {
                if (presets.size <= 1) { toast("至少保留一个预设"); return@button }
                val name = presets.firstOrNull { it.id == active }?.name ?: "当前预设"
                CodexUi.confirm(ctx, "删除预设？", "预设「$name」及其系统词将被删除，无法撤销。") {
                    presets = presets.filter { it.id != active }.toMutableList()
                    active = presets.first().id
                    AiConsoleClient.savePromptPresets(presets)
                    AiConsoleClient.setActivePromptId(active)
                    renderList(); renderEditor(); syncCfgAfterPresets()
                }
            }
        }
        nameEdit.hint = "预设名称"
        nameEdit.setTextColor(Color.WHITE)
        nameEdit.setBackgroundColor(CodexUi.color("#FF1B1B1B"))
        textEdit.hint = "系统词 / 角色设定"
        textEdit.setTextColor(Color.WHITE)
        textEdit.setBackgroundColor(CodexUi.color("#FF1B1B1B"))
        textEdit.isSingleLine = false
        textEdit.minHeight = CodexUi.dp(ctx, 90)
        addView(nameEdit); addView(textEdit)
    }

    section("注入说明") {
        val hintBox = TextView(ctx).apply { textSize = 11f; setTextColor(CodexUi.color("#FF9EFFB0")) }
        fun refreshHint() {
            val c = AiConsoleClient.modeCfg()
            val name = AiConsoleClient.modeLabel(AiConsoleClient.currentMode())
            hintBox.text = if (!c.prompt)
                "当前模式「$name」未开启系统词注入（纯对话默认如此，最省 token）。在上方模式配置里勾选「注入系统词」即可开启。"
            else if (c.promptId.isBlank())
                "当前模式「$name」已开启注入但还没选系统词，请在上方「携带系统词」里选一份预设。"
            else "当前模式「$name」发送时会注入系统词：${AiConsoleClient.carriedPromptName()}。同一份预设可被多个模式共用，改一处全部生效。"
        }
        hint("系统词由当前工作模式直接携带，取消了旧版的全局/本会话两级注入。所有模式（含纯对话）都支持，只有显式勾选才注入。")
        row {
            button("复制当前系统词") {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("系统词", textEdit.text.toString()))
                toast("已复制")
            }
        }
        addView(hintBox); refreshHint()
    }

    // 远端（Web 端）改了模式/预设后，服务端 rev 变化会触发这里，页面即时重绘。
    // 正在编辑名称/系统词时不立即重建（避免冲掉输入），但要记住有待套用的更新，
    // 等焦点离开后补一次重绘——否则 rev 已被消费，UI 会永久停在旧值。
    var remoteRefreshPending = false
    fun applyRemoteRefresh() {
        presets = AiConsoleClient.promptPresets().toMutableList()
        rebuildCfgArea()
        renderList()
        renderEditor()
        remoteRefreshPending = false
    }
    remoteConfigListener = {
        val editing = nameEdit.hasFocus() || textEdit.hasFocus() ||
            modeNameEdit?.hasFocus() == true || modeDescEdit?.hasFocus() == true
        if (editing) {
            remoteRefreshPending = true
        } else {
            applyRemoteRefresh()
        }
        Unit
    }
    // 焦点离开预设编辑框时，如果有未套用的远端更新，延迟到下一帧补绘，
    // 确保 EditText 已经真正失焦、不会被随后的重建再次抢焦点。
    val focusRestore = View.OnFocusChangeListener { _, hasFocus ->
        if (!hasFocus && remoteRefreshPending &&
            !nameEdit.hasFocus() && !textEdit.hasFocus()) {
            nameEdit.post { if (remoteRefreshPending) applyRemoteRefresh() }
        }
    }
    nameEdit.onFocusChangeListener = focusRestore
    textEdit.onFocusChangeListener = focusRestore
    }
    val listener = remoteConfigListener
    if (listener != null) {
        AiConsoleClient.addConfigListener(listener)
        page.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                AiConsoleClient.addConfigListener(listener)
            }
            override fun onViewDetachedFromWindow(v: View) {
                // 切到 Web/其他页面时把防抖中的改名立即写出去，不让它在队列里丢失
                flushNamesHook?.invoke()
                AiConsoleClient.removeConfigListener(listener)
            }
        })
    }
    return page
}
