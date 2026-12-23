package ru.queuejw.lumetro.utils;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import ru.queuejw.lumetro.web.WebConsoleActivity;

/**
 * v7.19: 系统 Toast 浮在 TYPE_APPLICATION_OVERLAY(2038) 之下，AI 悬浮窗打开时完全看不见。
 * 这里统一改走「浮层内顶层提示条」：浮层显示时把提示 View 加进 aiFloatRoot 最上层，
 * 不新增独立窗口（不触发窗口差集让出、不抢焦点）；浮层未显示时回退系统 Toast。
 */
public final class FloatToast {

    private static final Handler HANDLER = new Handler(Looper.getMainLooper());

    private FloatToast() {}

    public static void show(Context context, CharSequence text, int duration) {
        if (context == null || text == null) return;
        HANDLER.post(() -> {
            if (WebConsoleActivity.showFloatToast(context, text.toString())) return;
            try {
                Toast.makeText(context, text, duration <= 0 ? Toast.LENGTH_SHORT : duration).show();
            } catch (Throwable ignored) {}
        });
    }

    public static void show(Context context, int resId, int duration) {
        if (context == null) return;
        try {
            show(context, context.getText(resId), duration);
        } catch (Throwable ignored) {}
    }
}
