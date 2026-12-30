package ru.queuejw.lumetro.live_mobile

import android.content.Context
import android.os.SystemClock
import android.util.Log
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger
import ru.queuejw.lumetro.web.BackendService
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * Live Mobile 独立轮询桥（与既有 /api/device/poll 队列隔离）。
 * 与 a13n-go 的 bridge.py 一致：一次请求对应一次结果，输入永不重放。
 */
object LiveMobileBridge {
    private const val BASE = "http://127.0.0.1:8123"
    private const val TAG = "LMLiveBridge"
    @Volatile private var started = false
    private var lastAuthWarnMs = 0L

    fun start(context: Context) {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
        }
        val app = context.applicationContext
        Thread({ loop(app) }, "lumetro-live-mobile-bridge").apply {
            isDaemon = true
            start()
        }
    }

    private fun loop(context: Context) {
        val controller = LiveMobileController.get(context)
        while (!Thread.currentThread().isInterrupted) {
            try {
                val resp = post("/api/device/mobile/poll", "{}")
                if (resp != null) {
                    val task = resp.optJSONObject("task")
                    if (task != null) {
                        val id = task.optString("id")
                        val method = task.optString("method")
                        val args = task.optJSONObject("args") ?: JSONObject()
                        // v8.04: 原生按 args.run 校验 owner；队列 run 作兜底防止归属漂移
                        val run = task.optString("run")
                        if (run.isNotEmpty() && !args.has("run")) args.put("run", run)
                        val t0 = SystemClock.uptimeMillis()
                        val result = if (id.isNotEmpty()) {
                            try {
                                controller.call(method, args, 30_000)
                            } catch (t: Throwable) {
                                JSONObject().put("error", "Live Mobile bridge failed: ${t.javaClass.simpleName}")
                            }
                        } else JSONObject().put("error", "Missing task id")
                        val cost = SystemClock.uptimeMillis() - t0
                        ExternalLogger.log(TAG, "call id=$id method=$method cost=${cost}ms err=${result.optString("error")}",
                            force = true)
                        if (id.isNotEmpty()) {
                            val done = JSONObject().put("id", id).put("result", result)
                            post("/api/device/mobile/finish", done.toString())
                        }
                        continue
                    }
                }
            } catch (_: Throwable) {
                // backend not up yet / transient
            }
            try { Thread.sleep(200) } catch (_: InterruptedException) { return }
        }
    }

    private fun post(path: String, body: String): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(BASE + path).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 1500
            conn.readTimeout = 60_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            // v8.02: route() 对所有 /api/ 强制 require_auth；动态取 per-boot launch key
            val key = BackendService.deviceLaunchKey()
            if (key.isNotEmpty()) conn.setRequestProperty("X-CX-Key", key)
            conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            if (code == 401) {
                val now = System.currentTimeMillis()
                if (now - lastAuthWarnMs > 1000L) {
                    lastAuthWarnMs = now
                    Log.w(TAG, "401 unauthorized on $path (launch key empty=${key.isEmpty()})")
                }
                return null
            }
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.use { s ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var n = s.read(buf)
                while (n > 0) { out.write(buf, 0, n); n = s.read(buf) }
                out.toString("UTF-8")
            } ?: return null
            JSONObject(raw)
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
