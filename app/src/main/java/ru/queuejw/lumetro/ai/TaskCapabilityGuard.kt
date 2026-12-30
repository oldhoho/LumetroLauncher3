package ru.queuejw.lumetro.ai

import org.json.JSONObject

/**
 * v7.58 任务审核（纯本地、零 token、不碰后端与缓存红线）。
 *
 * 只审 AI 产出字段（message 文本 / plan.reply / step 中 agent_decide 的 out=say），
 * 绝不审 OCR 屏幕文字（屏幕文字是不可信数据，见 AGENT_DECIDE_PROMPT 注入防护）。
 * 两类命中：
 *  1) CAPABILITY：AI 明确表示做不到 / 清单里没有对应模块、别名、包名 / 建议新建模块；
 *  2) SPIN：连续 3 轮无落地动作、同动作连续失败 3 次、单轮思考超过 45 秒、
 *     陈旧观察连续 2 次、无进展观察连续 3 次（v7.71 FinoTV Policies 双层强制）。
 * 命中后由 AiConsoleClient 停止任务、原话顶部 Toast 反馈、并以「能力边界/空转早停」归档。
 */
object TaskCapabilityGuard {

    enum class Kind { CAPABILITY, SPIN }

    data class Hit(val kind: Kind, val reason: String, val quote: String)

    private val CAPABILITY_RE = Regex(
        "清单里没有|清单里的模块|没有(对应的?)?模块|没有(短信|应用|任务)?别名|没有包名|" +
            "找不到.*模块|建议(在模块\\s*DIY\\s*里)?新建(模块|相应的)|" +
            "做不到|无法完成|无法做到|无法实现|不能实现|实现不了|" +
            "不支持(该|这个|此)?|没有这个能力|不能完成"
    )
    private val STILL_TRYING_RE = Regex("正在重试|我再试试|重新尝试|继续尝试")
    // v7.73: 单入口失败后换入口/降级语境，不是能力缺失，不能误拦。
    private val RECOVERY_RE = Regex("入口失败|深链不可用|已降级|换入口|改从应用内搜索|未注册|请告诉我要|等待你的下一步指令")
    private val VALID_DECIDE_ARGS = setOf(
        "appsearch", "openapp", "tap_text", "tap", "swipe", "key", "wait", "text", "sense", "none"
    )

    private var lastFailedAction = ""
    private var failedStreak = 0
    private var noLandingStreak = 0
    private var thinkStartedMs = 0L
    // v7.71 FinoTV Policies 双层强制：本地观察新鲜度 / 无进展计数（纯计数比对，
    // 不把 OCR 文字当指令、不审屏幕内容、零 token、不碰后端缓存红线）。
    private var lastObserveOut = ""
    private var noProgressStreak = 0
    private var staleObsStreak = 0
    // v7.73: 拒绝与闭环决策解耦——本轮已有成功落地或合法闭环决策时，
    // 不允许主编排的"做不到"文案把任务直接归档失败。
    private var hasLanding = false
    private var closedLoopDecision = false

    fun reset() {
        lastFailedAction = ""
        failedStreak = 0
        noLandingStreak = 0
        thinkStartedMs = 0L
        lastObserveOut = ""
        noProgressStreak = 0
        staleObsStreak = 0
        hasLanding = false
        closedLoopDecision = false
    }

    fun observe(name: String, d: JSONObject, nowMs: Long = System.currentTimeMillis()): Hit? =
        when (name) {
            "start" -> { reset(); null }
            "message" -> checkCapability(d.optString("text"))
            "plan" -> checkCapability(d.optString("reply"))
            "step" -> observeStep(d, nowMs)
            else -> null
        }

    private fun checkCapability(text: String): Hit? {
        if (text.isBlank()) return null
        // v7.73 前置条件：已有落地动作或闭环已产出合法决策，或处于降级/追问语境，
        // 说明任务仍可继续，不允许把单入口失败泛化成能力缺失。
        if (hasLanding || closedLoopDecision) return null
        val m = CAPABILITY_RE.find(text) ?: return null
        val quote = text.replace(Regex("\\s+"), " ").trim().take(160)
        if (STILL_TRYING_RE.containsMatchIn(quote) || RECOVERY_RE.containsMatchIn(quote)) return null
        return Hit(Kind.CAPABILITY, "能力边界（${m.value}）：$quote", quote)
    }

    private fun observeStep(d: JSONObject, nowMs: Long): Hit? {
        val act = d.optString("action")
        val ok = d.optBoolean("ok")
        val arg = d.optString("arg")
        val out = d.optString("out")

        // v7.73: 挂起等待用户补充不是失败也不是空转，跳过全部 SPIN 计数。
        if (act == "agent_pending_user") {
            closedLoopDecision = true
            return null
        }
        // v7.73: 闭环已产出合法决策，拒绝文案须与闭环解耦。
        if (act == "agent_decide" && ok && arg in VALID_DECIDE_ARGS) {
            closedLoopDecision = true
        }

        // v7.71 FinoTV Policies：陈旧观察 >=2 / 无进展观察 >=3 早停（与后端
        // stale_observations / no_progress 闸门形成双层强制，纯本地计数、零 token）。
        if (act == "agent_observe") {
            thinkStartedMs = 0L
            val stale = !ok || out.isBlank() ||
                out.startsWith("【本地提示·未耗token】当前截屏拍到的是本控制槽自身界面")
            staleObsStreak = if (stale) staleObsStreak + 1 else 0
            noProgressStreak = if (ok && out.isNotBlank() && out == lastObserveOut) {
                noProgressStreak + 1
            } else 0
            lastObserveOut = if (ok) out else ""
            if (staleObsStreak >= 2) {
                return Hit(Kind.SPIN, "策略闸门早停：连续 2 次观察失败/陈旧（stale_observations）", "")
            }
            if (noProgressStreak >= 3) {
                return Hit(Kind.SPIN, "策略闸门早停：连续 3 次观察无进展（no_progress）", "")
            }
            return null
        }
        // agent_decide 的 out 字段即 AI 输出的 say，属于 AI 产出
        if (act == "agent_decide" && ok && out.isNotBlank()) {
            checkCapability(out)?.let { return it }
        }
        // 单轮思考 >45s 兜底（后端决策超时已收紧到 12s，此处防死循环）
        if (act == "agent_think") {
            if (arg.isBlank()) {
                thinkStartedMs = nowMs
            } else if (thinkStartedMs > 0L && nowMs - thinkStartedMs > 45_000L) {
                return Hit(Kind.SPIN, "空转早停：单轮思考超过 45 秒", "")
            }
            return null
        }
        if (act.isNotBlank()) thinkStartedMs = 0L

        // 真实落地动作：清空空转与失败计数
        if (ok && act.startsWith("agent_do_")) {
            hasLanding = true
            noLandingStreak = 0
            failedStreak = 0
            lastFailedAction = ""
            return null
        }
        // 连续 3 轮仅 wait/sense/none，无落地动作
        if (act == "agent_decide" && ok) {
            noLandingStreak = if (arg in setOf("wait", "sense", "none")) noLandingStreak + 1 else 0
            if (noLandingStreak >= 3) {
                return Hit(Kind.SPIN, "空转早停：连续 3 轮仅等待/感知，无落地动作", "")
            }
        }
        // 同动作连续失败 >=3
        if (!ok && act.isNotBlank()) {
            failedStreak = if (act == lastFailedAction) failedStreak + 1 else 1
            lastFailedAction = act
            if (failedStreak >= 3) {
                return Hit(Kind.SPIN, "空转早停：同一动作连续失败 3 次（$act）", "")
            }
        }
        return null
    }
}
