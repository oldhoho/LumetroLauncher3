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
        return runBlocking { PhoneControl.execute(action, arg).toString() }
    }
}
