package ru.queuejw.lumetro.web

import android.content.Context
import android.webkit.JavascriptInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import ru.queuejw.lumetro.ai.PhoneControl

/**
 * v6.21: 手机控制页前端桥。
 *
 * 前端 4 个页面(index/chat/device/normal.html)调 window.CXPhoneBridge.*，
 * 但 native 此前只注入 CXNative，从未注入 CXPhoneBridge —— 于是"请求 Shizuku
 * 授权"直接 toast"手机控制仅支持安卓 App 内使用"、"刷新状态"显示"当前页面不支持
 * 原生桥"。这就是用户报的"新装后无法授权、没有设置窗口、提示不是手机端"。
 *
 * 这里把 PhoneControl 里本就现成的能力(status/request/openShizuku/execute)
 * 暴露成前端期望的同步 JSON 接口。纯桥接层：不碰 AI prompt、不碰 5 块缓存红线、
 * 不碰 system 前缀，命中率零影响。
 */
class PhoneBridge(private val ctx: Context) {

    private fun errJson(msg: String): String =
        JSONObject().put("ok", false).put("error", msg).toString()

    private fun statusJson(): String = try {
        val o = PhoneControl.status(ctx)
        // 前端诊断分三段：installed → binder → attached → else(尚未授权)。
        // PhoneControl 只有 granted；映射 attached=binder（binder 通即握手完成），
        // 这样 granted=false 时落到 else 分支正确显示"尚未授权，点请求授权"。
        if (!o.has("attached")) o.put("attached", o.optBoolean("binder", false))
        o.toString()
    } catch (t: Throwable) {
        errJson("状态读取失败：${t.message}")
    }

    @JavascriptInterface
    fun status(): String = statusJson()

    @JavascriptInterface
    fun refreshPermission(): String = statusJson()

    @JavascriptInterface
    fun request(): String = try {
        PhoneControl.request().toString()
    } catch (t: Throwable) {
        JSONObject().put("sent", false).put("error", "授权请求失败：${t.message}").toString()
    }

    @JavascriptInterface
    fun openShizuku(): String = try {
        PhoneControl.openShizuku(ctx).toString()
    } catch (t: Throwable) {
        errJson("打开 Shizuku 失败：${t.message}")
    }

    @JavascriptInterface
    fun run(action: String, arg: String): String = try {
        // execute 是 suspend；前端桥是同步契约，用 runBlocking 等待命令跑完再返回 JSON。
        runBlocking(Dispatchers.IO) { PhoneControl.execute(action, arg).toString() }
    } catch (t: Throwable) {
        errJson("执行失败：${t.message}")
    }
}
