package ru.queuejw.lumetro.web

import android.content.Context
import kotlinx.coroutines.runBlocking
import ru.queuejw.lumetro.ai.PhoneControl

/**
 * 把 Lumetro 已有的原生手机控制能力（基于官方 Shizuku 13.1.5 的白名单执行器）
 * 暴露给移植进来的 CodexWeb DevicePump。DevicePump 本身跑在后台线程，
 * 这里用 runBlocking 把 PhoneControl 的 suspend execute 桥成同步 JSON 字符串，
 * 返回结构与 CodexWeb 原 PhoneControlBridge.execute 完全一致（ok/cmd/exit/out/err）。
 */
object DeviceBridge {
    @JvmStatic
    fun execute(ctx: Context, action: String, arg: String): String {
        // v6.9 L2 感知层扩展点：确定性规则前置评估（广告跳过/等待轮本地化等）。
        // 默认 RuleRegistry 为空 => evaluate 恒 null => 完全走原执行路径，行为零变化。
        // 规则命中且给出非空 action 时，用规则动作替换本次执行（本地直达、零 token）。
        val rule = RuleRegistry.evaluate(ScreenCache.peek())
        val effAction = if (rule != null && rule.action.isNotEmpty()) rule.action else action
        val effArg = if (rule != null && rule.action.isNotEmpty()) rule.arg else arg
        return runBlocking { PhoneControl.execute(effAction, effArg).toString() }
    }
}
