package ru.queuejw.lumetro.components.core.receivers

import android.app.Activity
import android.os.Bundle

/**
 * v6.61.0-a11yfix2：无障碍服务重绑用的透明拉活 Activity。
 *
 * 背景（v6.59 致命 bug 的修复）：
 * 旧版 AccessibilityRecovery.restoreNow 在写 settings 后执行 `am force-stop <pkg>`，
 * 意图让系统重新绑定无障碍服务。但被 force-stop 的 App 会进入 STOPPED 状态：
 *   - 系统不会再 bind 它的无障碍服务（与预期完全相反）；
 *   - 静态广播（BOOT_COMPLETED / USER_PRESENT 等）全部失效；
 *   - 本 App 是默认桌面(HOME)，进程被杀后用户连图标都点不到 → 桌面彻底消失且无法自恢复。
 *
 * 正确做法：写完 settings 后，用 am start 拉起一个透明 Activity，把进程带回前台。
 * 前台进程存在时，AccessibilityManagerService 会按 settings 里的声明重新 bind 无障碍服务，
 * onServiceConnected 触发 → 桌面 overlay 重建。本 Activity 瞬间 finish，用户无感。
 */
class A11yRebindActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 无 UI、纯拉活：进程回到前台即给系统一次重新 bind 无障碍服务的机会。
        finish()
    }
}
