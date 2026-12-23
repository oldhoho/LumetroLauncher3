package ru.queuejw.lumetro.utils;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

public class ToastHelper {

    public static void showInUIThread(Context context, String text) {
        new Handler(Looper.getMainLooper()).post(() -> ru.queuejw.lumetro.utils.FloatToast.show(context, text, Toast.LENGTH_SHORT));
    }

    public static void showInUIThread(Context context, int res) {
        new Handler(Looper.getMainLooper()).post(() -> ru.queuejw.lumetro.utils.FloatToast.show(context, res, Toast.LENGTH_SHORT));
    }
}
