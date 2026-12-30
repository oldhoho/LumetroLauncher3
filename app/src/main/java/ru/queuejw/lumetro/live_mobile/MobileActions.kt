package ru.queuejw.lumetro.live_mobile

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.*
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.view.Display
import android.view.ViewConfiguration
import android.accessibilityservice.AccessibilityServiceInfo
import kotlin.math.roundToInt
import org.json.JSONObject
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger

// Keep system actions separate from launch intents and accessibility node IDs.
@Suppress("DEPRECATION")
internal fun systemAction(key: String): Int? = when (key) {
    "back" -> GLOBAL_ACTION_BACK
    "recents" -> GLOBAL_ACTION_RECENTS
    "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
    "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
    "split_screen" -> GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN
    "all_apps" -> if (Build.VERSION.SDK_INT >= 31) GLOBAL_ACTION_ACCESSIBILITY_ALL_APPS else null
    "dismiss_shade" -> if (Build.VERSION.SDK_INT >= 31) GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE else null
    "up" -> if (Build.VERSION.SDK_INT >= 33) GLOBAL_ACTION_DPAD_UP else null
    "down" -> if (Build.VERSION.SDK_INT >= 33) GLOBAL_ACTION_DPAD_DOWN else null
    "left" -> if (Build.VERSION.SDK_INT >= 33) GLOBAL_ACTION_DPAD_LEFT else null
    "right" -> if (Build.VERSION.SDK_INT >= 33) GLOBAL_ACTION_DPAD_RIGHT else null
    "select" -> if (Build.VERSION.SDK_INT >= 33) GLOBAL_ACTION_DPAD_CENTER else null
    else -> null
}

internal data class GestureFrame(val pkg: String?, val window: Int?, val bounds: Rect, val rotation: Int, val screenRevision: Long) {
    // v8.06: 坐标网格统一为屏幕原始像素（与 PhoneControl 带坐标 OCR 的 @x,y 同源）。
    // 原实现把 imageSize 缩到长边 1280，导致模型抄 OCR 坐标后手势被 displayPoint
    // 再乘一次缩放系数，落点偏移近一倍；截图仍用 captureSize 保持 <=1MB。
    val imageSize: Size = Size(bounds.width(), bounds.height())
    val captureSize: Size = run {
        val scale = minOf(1f, 1280f / maxOf(bounds.width(), bounds.height()))
        Size((bounds.width() * scale).roundToInt(), (bounds.height() * scale).roundToInt())
    }

    fun describe(result: JSONObject): JSONObject = result
        .put("width", imageSize.width).put("height", imageSize.height)
        .put("orientation", if (bounds.width() > bounds.height()) "landscape" else "portrait")
        .put("rotation", rotation * 90).put("screen_revision", screenRevision)

    fun pixelX(x: Int) = (x * (imageSize.width - 1f) / (bounds.width() - 1)).roundToInt()
    fun pixelY(y: Int) = (y * (imageSize.height - 1f) / (bounds.height() - 1)).roundToInt()

    fun displayPoint(x: Float, y: Float): PointF? {
        if (x !in 0f..(imageSize.width - 1f) || y !in 0f..(imageSize.height - 1f)) return null
        return PointF(x * (bounds.width() - 1) / (imageSize.width - 1),
            y * (bounds.height() - 1) / (imageSize.height - 1))
    }
}

/** canPerformGestures 是隐藏字段，仅用于诊断日志与手势前自检；真正授权来自 manifest。 */
internal fun gesturesEnabled(info: AccessibilityServiceInfo?): Boolean {
    if (info == null) return false
    return try {
        val f = AccessibilityServiceInfo::class.java.getDeclaredField("canPerformGestures")
        f.isAccessible = true
        f.getBoolean(info)
    } catch (_: Throwable) {
        true // 反射不可用时按 manifest 声明推定
    }
}

internal class MobileGesture(
    private val host: AccessibilityService,
    private val frame: GestureFrame,
    private val current: () -> Boolean,
    private val finish: (error: String?) -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var done = false

    private fun settle(error: String?, tag: String) {
        if (done) return
        done = true
        handler.removeCallbacksAndMessages(null)
        ExternalLogger.log("LiveMobile", "gesture $tag err=${error.orEmpty()}", force = true)
        finish(error)
    }

    private fun rejected() = settle("Gesture rejected or interrupted", "rejected")

    private fun point(args: JSONObject, x: String, y: String): PointF? {
        val u = args.optInt(x, -1)
        val v = args.optInt(y, -1)
        return frame.displayPoint(u.toFloat(), v.toFloat())
    }

    private fun path(from: PointF, to: PointF? = null) = Path().apply {
        moveTo(from.x, from.y)
        if (to != null) lineTo(to.x, to.y)
    }

    private fun builder(): GestureDescription.Builder = GestureDescription.Builder().apply {
        if (Build.VERSION.SDK_INT >= 30) setDisplayId(Display.DEFAULT_DISPLAY)
    }

    fun start(args: JSONObject, tapDuration: Long = 60) {
        val kind = args.optString("kind")
        if (kind == "path") {
            val path = frame.drawingPath(args.getString("d"))
                ?: return finish("Use one nonzero M/L/Q/C/Z path with all points inside the screenshot")
            val dur = args.getLong("duration_ms")
            val stroke = StrokeDescription(path, 0, dur)
            return dispatch(builder().addStroke(stroke).build(), null, dur + 1800L)
        }
        val first = point(args, "x", "y") ?: return finish("Point outside screenshot bounds")
        val hold = ViewConfiguration.getLongPressTimeout() + 150L
        val b = builder()
        fun stroke(from: PointF, to: PointF? = null, duration: Long = 60, delay: Long = 0) {
            b.addStroke(StrokeDescription(path(from, to), delay, duration))
        }
        var maxDuration = tapDuration
        when (kind) {
            "tap" -> stroke(first, duration = tapDuration)
            "double_tap" -> {
                stroke(first)
                stroke(first, delay = 150)
                maxDuration = 150 + tapDuration
            }
            "long_press" -> {
                stroke(first, duration = hold)
                maxDuration = hold
            }
            else -> {
                val last = point(args, "end_x", "end_y") ?: return finish("Missing or out-of-bounds endpoint")
                if (first == last) return rejected()
                when (kind) {
                    "swipe" -> {
                        stroke(first, last, 320)
                        maxDuration = 320
                    }
                    "drag" -> {
                        val press = StrokeDescription(path(first), 0, hold, true)
                        b.addStroke(press)
                        val move = press.continueStroke(path(first, last), 0, 550, false)
                        return dispatch(b.build(), builder().addStroke(move).build(), hold + 550 + 1800L)
                    }
                    "zoom_in", "zoom_out" -> {
                        val a = PointF(first.x * .6f + last.x * .4f, first.y * .6f + last.y * .4f)
                        val b2 = PointF(first.x * .4f + last.x * .6f, first.y * .4f + last.y * .6f)
                        if (kind == "zoom_in") {
                            stroke(a, first, 400)
                            stroke(b2, last, 400)
                        } else {
                            stroke(first, a, 400)
                            stroke(last, b2, 400)
                        }
                        maxDuration = 800
                    }
                    else -> return rejected()
                }
            }
        }
        dispatch(b.build(), null, maxDuration + 1800L)
    }

    private fun dispatch(gesture: GestureDescription, continuation: GestureDescription? = null, timeoutMs: Long = 2400L) {
        val t0 = SystemClock.uptimeMillis()
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(description: GestureDescription) {
                if (continuation == null) settle(null, "completed cost=${SystemClock.uptimeMillis() - t0}ms")
                else if (current()) dispatch(continuation)
                else settle("Gesture rejected or interrupted", "continuation interrupted")
            }

            override fun onCancelled(description: GestureDescription) =
                settle("Gesture rejected or interrupted", "cancelled cost=${SystemClock.uptimeMillis() - t0}ms")
        }
        // v8.08: 若服务未声明 canPerformGestures=true，系统静默丢弃手势且回调永不触发，
        // 直接失败并落盘，避免盲等超时；需用户重新启用无障碍服务使 manifest 生效。
        if (!gesturesEnabled(host.serviceInfo)) {
            settle("Accessibility gestures not enabled: re-enable Lumetro accessibility service once", "no gesture permission")
            return
        }
        // v8.07: 部分 OEM(如 vivo Android 16) 的 dispatchGesture 返回 true 但
        // GestureResultCallback 永不回调，导致 controller.pending 泄漏、后续所有
        // 请求被误判为「无授权」。显式指定 displayId/handler，并加硬超时兜底。
        handler.postDelayed({
            settle("Gesture result timeout", "callback timeout after ${timeoutMs}ms")
        }, timeoutMs)
        val ok = try {
            host.dispatchGesture(gesture, callback, handler)
        } catch (t: Throwable) {
            ExternalLogger.log("LiveMobile", "gesture dispatch threw ${t.javaClass.simpleName}", force = true)
            false
        }
        if (!ok) settle("Gesture rejected or interrupted", "dispatch returned false")
    }
}
