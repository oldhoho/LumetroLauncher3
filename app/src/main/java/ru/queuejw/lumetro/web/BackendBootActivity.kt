package ru.queuejw.lumetro.web

import android.app.Activity
import android.os.Bundle

/**
 * 后端启动中转 Activity（透明、瞬间结束，用户无感）。
 *
 * 背景（历史踩坑铁律，见 BackendService.start 注释）：
 * Android 8+ 对后台应用调用 startService() 有限制。无障碍 Service 不是前台服务、
 * 也没有可见 Activity，属于后台，直接从它的 applicationContext 调 startService
 * 会被系统拦截（IllegalStateException: Not allowed to start service Intent），
 * 后端因此永远起不来 —— WebView 浮窗就一直白屏 / 卡在“启动中”。
 *
 * 而前台 Activity 调用 startService 不受该限制。本 Activity 只做一件事：
 * 在可见的前台 context 里启动内置后端，然后立即 finish。
 * 浮窗 AI 窗在需要启动后端时先拉起本 Activity，即可复用这条已验证的前台路径。
 */
class BackendBootActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching { BackendService.start(applicationContext) }
        finish()
    }
}
