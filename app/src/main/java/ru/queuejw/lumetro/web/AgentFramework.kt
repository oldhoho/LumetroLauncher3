package ru.queuejw.lumetro.web

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * v6.9: Lumetro 设备自动化增强框架（native 侧，纯本地、零 token）。
 *
 * 设计原则（对齐项目红线）：
 * - 全部逻辑在 native 层，不碰 codexd.py 的 system/缓存前缀、DEVICE_ACTIONS/device_validate、
 *   AGENT_DECIDE_PROMPT，也不碰 index.html。
 * - L2 感知层（ScreenCache/RuleRegistry）只做零成本本地计算，不主动触发 OCR（避免额外开销）。
 * - L3 流程层（FlowCodec/FlowRunner）是 stepsJson 结构的超集，老数据原样可读、行为零变化。
 *
 * 分层：
 * - L2 感知：ScreenSnapshot / ScreenProvider / ScreenCache（签名去重） / DeterministicRule / RuleRegistry
 * - L3 流程：Recognize / FlowStep / FlowSpec / FlowCodec / FlowRunner / RunResult
 */

// ==================== L2 感知层 ====================

/** 一帧屏幕的轻量摘要：签名（去坐标/空白后的稳定哈希）+ 原文 + 时间戳。 */
data class ScreenSnapshot(
    val signature: String = "",
    val text: String = "",
    val ts: Long = 0L
)

/** 屏幕来源契约——预取/降维实现可插拔替换，当前默认实现为 ScreenCache。 */
interface ScreenProvider {
    fun peek(): ScreenSnapshot
    fun signature(raw: String): String
    fun put(raw: String)
}

/** 内存屏幕缓存：仅做签名与去重统计，零 token、不主动采集。 */
object ScreenCache : ScreenProvider {
    private val sigRef = AtomicReference("")
    private val textRef = AtomicReference("")
    private val tsRef = AtomicLong(0L)
    private val coordRe = Regex("@\\d+,\\d+")
    private val spaceRe = Regex("\\s+")
    private val hitCount = AtomicLong(0)

    override fun signature(raw: String): String {
        val cleaned = spaceRe.replace(coordRe.replace(raw, ""), "").trim()
        return cleaned.hashCode().toString()
    }

    override fun put(raw: String) {
        sigRef.set(signature(raw))
        textRef.set(raw)
        tsRef.set(System.currentTimeMillis())
        hitCount.incrementAndGet()
    }

    override fun peek(): ScreenSnapshot = ScreenSnapshot(sigRef.get(), textRef.get(), tsRef.get())

    /** 与上一帧签名是否一致（停滞判定用，纯本地）。 */
    fun isDuplicate(raw: String): Boolean = signature(raw) == sigRef.get()

    fun putCount(): Long = hitCount.get()

    fun clear() {
        sigRef.set(""); textRef.set(""); tsRef.set(0L)
    }
}

/** 确定性规则动作：命中后本地直达，不进模型、零 token。 */
data class RuleAction(val action: String, val arg: String = "")

/** 确定性守卫契约（广告跳过 / 等待轮本地化等）——默认不注册改变行为的规则。 */
interface DeterministicRule {
    val name: String
    val enabled: Boolean
    fun matches(snap: ScreenSnapshot): Boolean
    fun action(): RuleAction
}

/**
 * 示例规则（默认 disabled，不注册）：等待轮本地化守卫。
 * 社区 KYRIE mobile-agent 的「逻辑前置」借鉴——屏幕处于"思考中/输出中/加载中"
 * 且无新变化时，本地短路等待，不产生模型决策。启用需显式 register()，默认零影响。
 */
class WaitScreenGuardRule(override val enabled: Boolean = false) : DeterministicRule {
    override val name: String = "wait-screen-guard"
    private val waitMarks = listOf("正在思考", "输出中", "生成中", "加载中", "请稍候", "thinking")
    private var lastSig = ""

    override fun matches(snap: ScreenSnapshot): Boolean {
        if (!enabled || snap.text.isEmpty()) return false
        val hit = waitMarks.any { snap.text.contains(it) }
        val stable = snap.signature.isNotEmpty() && snap.signature == lastSig
        lastSig = snap.signature
        return hit && stable
    }

    override fun action(): RuleAction = RuleAction("wait", "600")
}

/** 规则注册表：扩展点。默认空注册表 => evaluate 恒返回 null，现有行为零变化。 */
object RuleRegistry {
    private val rules = ArrayList<DeterministicRule>()

    fun register(rule: DeterministicRule) {
        synchronized(rules) { rules.add(rule) }
    }

    fun evaluate(snap: ScreenSnapshot): RuleAction? = synchronized(rules) {
        rules.firstOrNull { it.enabled && it.matches(snap) }?.action()
    }

    fun names(): List<String> = synchronized(rules) { rules.map { it.name } }

    fun unregisterAll() = synchronized(rules) { rules.clear() }
}

// ==================== L3 流程层 ====================

/**
 * 识别前置条件：执行某步前先 OCR 校验屏幕文字。
 * - mode: contains / equals / regex
 * - onFail: skip（跳过本步） / stop（断点停止） / continue（仍执行本步）
 */
data class Recognize(
    val text: String = "",
    val mode: String = "contains",
    val onFail: String = "skip"
) {
    fun matches(screen: String): Boolean {
        if (text.isEmpty()) return false
        return when (mode) {
            "equals" -> screen.trim() == text.trim()
            "regex" -> try { Regex(text).containsMatchIn(screen) } catch (t: Throwable) { false }
            else -> screen.contains(text)
        }
    }
}

/**
 * 流程步骤——现有 stepsJson 字段（action/arg/label/type/wait_ms）的超集：
 * - params: 参数占位符表，arg 中的 {key} 运行时替换
 * - expect: 识别前置条件（可为 null，老步骤无此字段）
 * - failPolicy: stop（断点停止） / continue / retry:N（失败重试 N 次，0-3）
 */
data class FlowStep(
    val action: String = "",
    val arg: String = "",
    val label: String = "",
    val type: String = "",
    val waitMs: Long = 0L,
    val params: Map<String, String> = emptyMap(),
    val expect: Recognize? = null,
    // 默认 continue：老步骤无 fail_policy 字段时保持旧的"全跑完"行为，零变化。
    val failPolicy: String = "continue"
) {
    val isWait: Boolean get() = "wait".equals(type, true) || "wait".equals(action, true)

    /** 依次用全局参数、步内参数替换 {key} 占位符。 */
    fun resolvedArg(global: Map<String, String>): String {
        var out = arg
        for ((k, v) in global) out = out.replace("{$k}", v)
        for ((k, v) in params) out = out.replace("{$k}", v)
        return out
    }
}

data class FlowSpec(
    val steps: List<FlowStep> = emptyList(),
    val params: Map<String, String> = emptyMap()
)

/** 执行结果：breakAt 为首个 stop 失败步序号（0-based），-1 表示未中断；供断点续跑。 */
data class RunResult(
    val ok: Int = 0,
    val fail: Int = 0,
    val breakAt: Int = -1,
    val skipped: Int = 0
)

/** stepsJson <-> FlowSpec 双向编解码，完全兼容老格式 [{action,arg,label,type,wait_ms}]。 */
object FlowCodec {
    @JvmStatic
    fun decode(stepsJson: String?): FlowSpec {
        if (stepsJson.isNullOrBlank()) return FlowSpec()
        val steps = ArrayList<FlowStep>()
        try {
            val arr = JSONArray(stepsJson)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val params = LinkedHashMap<String, String>()
                o.optJSONObject("params")?.let { p ->
                    val keys = p.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        params[k] = p.optString(k, "")
                    }
                }
                val expect = o.optJSONObject("expect")?.let { e ->
                    Recognize(
                        e.optString("text", ""),
                        e.optString("mode", "contains"),
                        e.optString("on_fail", "skip")
                    )
                }
                steps.add(
                    FlowStep(
                        action = o.optString("action", ""),
                        arg = o.optString("arg", ""),
                        label = o.optString("label", ""),
                        type = o.optString("type", ""),
                        waitMs = o.optLong("wait_ms", 0L),
                        params = params,
                        expect = expect,
                        failPolicy = o.optString("fail_policy", "continue")
                    )
                )
            }
        } catch (t: Throwable) {
        }
        return FlowSpec(steps = steps)
    }

    @JvmStatic
    fun encode(spec: FlowSpec): String {
        val arr = JSONArray()
        for (s in spec.steps) {
            val o = JSONObject()
            o.put("action", s.action)
            o.put("arg", s.arg)
            o.put("label", s.label)
            o.put("type", s.type)
            o.put("wait_ms", s.waitMs)
            o.put("fail_policy", s.failPolicy)
            if (s.params.isNotEmpty()) {
                val p = JSONObject()
                for ((k, v) in s.params) p.put(k, v)
                o.put("params", p)
            }
            s.expect?.let { e ->
                val x = JSONObject()
                x.put("text", e.text)
                x.put("mode", e.mode)
                x.put("on_fail", e.onFail)
                o.put("expect", x)
            }
            arr.put(o)
        }
        return arr.toString()
    }

    @JvmStatic
    fun parseWaitMs(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val cleaned = raw.trim().replace("ms", "", ignoreCase = true).trim()
        return try {
            cleaned.toLong().coerceAtLeast(0L)
        } catch (t: Throwable) {
            0L
        }
    }
}

/**
 * 流程执行器：参数化 + 识别驱动 + 断点续跑 + 失败策略。
 * 通过 DeviceBridge 走既有 Shizuku 白名单执行器，不新增任何动作类型。
 */
class FlowRunner(private val ctx: Context) {
    interface Listener {
        fun onStep(index: Int, total: Int, label: String, status: String, msg: String)
        fun onDone(result: RunResult)
    }

    /** v6.57: 用户点工作台指示器打断回放时置位；每步开头检查，当前步跑完后停。 */
    @Volatile
    private var cancelled = false
    fun cancel() { cancelled = true }
    fun isCancelled(): Boolean = cancelled

    fun run(spec: FlowSpec, listener: Listener?, fromIndex: Int = 0): RunResult {
        var ok = 0
        var fail = 0
        var skipped = 0
        val total = spec.steps.size
        for (idx in fromIndex until total) {
            // v6.57: 回放可打断——每步检查取消标志（与正常任务"当前步跑完再停"语义一致）。
            if (cancelled) {
                listener?.onStep(idx, total, "", "BREAK", "用户停止回放")
                return done(ok, fail, skipped, idx, listener)
            }
            val s = spec.steps[idx]
            val label = s.label.ifEmpty { "${s.action} ${s.arg}".trim() }
            try {
                // wait 步骤：本地 sleep，零 token（兼容录制 arg="1500" 与微调 wait_ms）。
                if (s.isWait) {
                    val ms = if (s.waitMs > 0) s.waitMs else FlowCodec.parseWaitMs(s.arg)
                    Thread.sleep(ms.coerceIn(0L, 10000L))
                    ok++
                    listener?.onStep(idx, total, label, "OK", "wait ${ms}ms")
                    continue
                }

                // 识别驱动：执行前 OCR 校验期望文字（命中静默继续；不命中按 onFail 处理）。
                // 用普通 if 而非 let，避免内联 lambda 里 continue/return 的实验性限制。
                val ex = s.expect
                if (ex != null && ex.text.isNotEmpty()) {
                    val ocr = DeviceBridge.execute(ctx, "ocr", "")
                    val screen = try {
                        JSONObject(ocr).optString("out", "")
                    } catch (t: Throwable) {
                        ""
                    }
                    ScreenCache.put(screen) // 顺带喂给 L2 感知缓存（零 token）
                    if (!ex.matches(screen)) {
                        when (ex.onFail) {
                            "stop" -> {
                                fail++
                                listener?.onStep(idx, total, label, "BREAK", "未命中:${ex.text}")
                                return done(ok, fail, skipped, idx, listener)
                            }
                            "continue" -> { /* 继续执行本步 */ }
                            else -> {
                                skipped++
                                listener?.onStep(idx, total, label, "SKIP", "未命中:${ex.text}")
                                continue
                            }
                        }
                    }
                }

                val action = s.action
                if (action.isEmpty()) continue
                val arg = s.resolvedArg(spec.params)
                val result = DeviceBridge.execute(ctx, action, arg)
                val stepOk = try {
                    JSONObject(result).optBoolean("ok", false)
                } catch (t: Throwable) {
                    false
                }
                if (stepOk) {
                    ok++
                    listener?.onStep(idx, total, label, "OK", "")
                } else {
                    fail++
                    listener?.onStep(idx, total, label, "FAIL", "")
                    when {
                        s.failPolicy.startsWith("retry") -> {
                            val times = s.failPolicy.substringAfter(":", "1")
                                .toIntOrNull()?.coerceIn(0, 3) ?: 1
                            var r = 0
                            while (r < times) {
                                val rr = DeviceBridge.execute(ctx, action, arg)
                                val rok = try {
                                    JSONObject(rr).optBoolean("ok", false)
                                } catch (t: Throwable) {
                                    false
                                }
                                r++
                                if (rok) {
                                    fail--
                                    ok++
                                    break
                                }
                            }
                        }
                        s.failPolicy == "stop" -> return done(ok, fail, skipped, idx, listener)
                    }
                }
            } catch (t: Throwable) {
                fail++
                listener?.onStep(idx, total, label, "FAIL", t.message ?: "")
            }
        }
        return done(ok, fail, skipped, -1, listener)
    }

    /** 断点续跑：从 RunResult.breakAt 继续（调用方决定是否续）。 */
    fun resume(spec: FlowSpec, breakAt: Int, listener: Listener?): RunResult =
        if (breakAt < 0) RunResult() else run(spec, listener, breakAt + 1)

    private fun done(ok: Int, fail: Int, skipped: Int, breakAt: Int, l: Listener?): RunResult {
        val r = RunResult(ok, fail, breakAt, skipped)
        l?.onDone(r)
        return r
    }
}
