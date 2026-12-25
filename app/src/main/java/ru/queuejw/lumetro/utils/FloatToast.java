package ru.queuejw.lumetro.utils;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.Toast;

import ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService;
import ru.queuejw.lumetro.web.WebConsoleActivity;

/**
 * v7.19: 系统 Toast 默认贴底，会被输入法/浮层/工作台遮挡。
 * v7.53: 统一改为「顶部居中、层级最高」提示：
 *   1) 无障碍浮层顶部 Toast（TYPE_ACCESSIBILITY_OVERLAY，盖在 AI 窗/工作台/键盘之上）；
 *   2) 无障碍服务不可用时，浮层显示中复用 AI 窗内顶部提示条；
 *   3) 最后回退系统 Toast（强制 Gravity.TOP）。
 */
public final class FloatToast {

    private static final Handler HANDLER = new Handler(Looper.getMainLooper());

    private FloatToast() {}

    public static void show(Context context, CharSequence text, int duration) {
        if (context == null || text == null) return;
        final long ms = duration == Toast.LENGTH_LONG ? 3200L : 2000L;
        HANDLER.post(() -> {
            // 1) 系统级顶部浮层提示（不受 AI 窗/工作台/键盘遮挡）
            try {
                SidebarAccessibilityService svc = SidebarAccessibilityService.getInstance();
                if (svc != null && svc.showTopToastOverlay(text.toString(), ms)) return;
            } catch (Throwable ignored) {}
            // 2) 无障碍服务未连接时，若 AI 浮层在场则用浮层内顶部提示条
            if (WebConsoleActivity.showFloatToast(context, text.toString())) return;
            // 3) 最后回退系统 Toast：仍强制顶部居中，避免默认底部被键盘遮住
            try {
                Toast t = Toast.makeText(context, text,
                        duration <= 0 ? Toast.LENGTH_SHORT : duration);
                t.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL, 0, dp(context, 64));
                t.show();
            } catch (Throwable ignored) {}
        });
    }

    public static void show(Context context, int resId, int duration) {
        if (context == null) return;
        try {
            show(context, context.getText(resId), duration);
        } catch (Throwable ignored) {}
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
