package ru.queuejw.lumetro.components.core.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import ru.queuejw.lumetro.components.core.sidebar.AccessibilityRecovery

/**
 * v6.59.0-a11yrecover：开机 / 应用更新 / 解锁后触发无障碍权限自愈。
 *
 * 场景：
 * - BOOT_COMPLETED / LOCKED_BOOT_COMPLETED：开机后无障碍服务常未自动绑定（国产 ROM 尤甚）；
 * - MY_PACKAGE_REPLACED：覆盖安装（含换签名后重装）导致权限被清空；
 * - USER_PRESENT：解锁回到桌面时兜底复查。
 *
 * 具体恢复动作、节流与 Shizuku 授权检查都在 AccessibilityRecovery 内，这里只做入口转发。
 */
class A11yRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val tag = when (action) {
            Intent.ACTION_BOOT_COMPLETED, "android.intent.action.LOCKED_BOOT_COMPLETED" -> "boot"
            Intent.ACTION_MY_PACKAGE_REPLACED -> "package-replaced"
            Intent.ACTION_USER_PRESENT -> "user-present"
            else -> return
        }
        AccessibilityRecovery.scheduleIfNeeded(context.applicationContext, tag)
    }
}
