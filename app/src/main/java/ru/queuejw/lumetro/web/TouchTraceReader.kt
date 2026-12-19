package ru.queuejw.lumetro.web

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.math.abs

/**
 * v6.58: getevent 触摸轨迹读取器（手动编程用）。
 *
 * 无障碍服务没有 onTouchEvent 回调，全屏 overlay 又会吞掉用户操作，
 * 故用 Shizuku 执行 `getevent` 流式读取原始触摸事件，解析 ABS_MT_* 轨迹，
 * 在 BTN_TOUCH 抬起时汇总成一个手势步骤写入 stepsJson。
 *
 * 纯本地、零 token；只读 /dev/input，不注入、不影响用户正常操作。
 */
internal class TouchTraceReader(
    private val ctx: Context,
    private val steps: JSONArray,
    private val excludedAreas: () -> List<IntArray>,
    private val isRecording: () -> Boolean
) {
    @Volatile
    private var running = true
    private var thread: Thread? = null
    private var proc: Process? = null

    private var xMax = 0
    private var yMax = 0
    private var screenW = 0
    private var screenH = 0

    // 当前 slot 轨迹：slotIndex -> (x,y,startX,startY,startT,lastT,active)
    // sx/sy = -1f 表示尚未收到首帧坐标
    private data class Slot(var x: Float = -1f, var y: Float = -1f,
                            var sx: Float = -1f, var sy: Float = -1f,
                            var st: Long = 0L, var lt: Long = 0L,
                            var valid: Boolean = false)
    private val slots = HashMap<Int, Slot>()
    private var curSlot = 0
    private var touchDown = false

    fun start() {
        screenW = ctx.resources.displayMetrics.widthPixels
        screenH = ctx.resources.displayMetrics.heightPixels
        thread = Thread {
            try { readLoop() } catch (t: Throwable) { android.util.Log.w("TouchTraceReader", "loop err: ${t.message}") }
        }.also { it.isDaemon = true; it.start() }
    }

    fun stop() {
        running = false
        try { proc?.destroy() } catch (t: Throwable) {}
        thread = null
    }

    private fun shizukuProcess(cmd: String): Process? {
        val granted = runCatching {
            Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) return null
        val m = Shizuku::class.java.getDeclaredMethod(
            "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
        m.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return m.invoke(null, arrayOf("/system/bin/sh", "-c", cmd), null, null) as? Process
    }

    private fun readLoop() {
        // 1) 找触摸屏设备 + 坐标范围
        val infoProc = shizukuProcess("getevent -il 2>/dev/null")
            ?: run { android.util.Log.w("TouchTraceReader", "no shizuku; recording gestures unavailable"); return }
        val info = BufferedReader(InputStreamReader(infoProc.inputStream)).use { r ->
            val sb = StringBuilder(); var line: String?
            while (r.readLine().also { line = it } != null && sb.length < 400000) sb.append(line).append('\n')
            sb.toString()
        }
        try { infoProc.destroy() } catch (t: Throwable) {}

        var touchDev = ""
        val lines = info.lines()
        var curDev = ""
        var xMaxDev = 0; var yMaxDev = 0
        for (ln in lines) {
            if (ln.contains("add device") && ln.contains("/dev/input/")) {
                // 保存上一个设备
                if (curDev.isNotEmpty() && xMaxDev > 0 && yMaxDev > 0 && touchDev.isEmpty()) {
                    touchDev = curDev; xMax = xMaxDev; yMax = yMaxDev
                }
                curDev = ln.substringAfter("/dev/input/").substringBefore(":").let { "/dev/input/$it" }
                xMaxDev = 0; yMaxDev = 0
            }
            if (ln.contains("ABS_MT_POSITION_X")) xMaxDev = maxOf(xMaxDev, parseMax(ln))
            if (ln.contains("ABS_MT_POSITION_Y")) yMaxDev = maxOf(yMaxDev, parseMax(ln))
        }
        if (curDev.isNotEmpty() && xMaxDev > 0 && yMaxDev > 0 && touchDev.isEmpty()) {
            touchDev = curDev; xMax = xMaxDev; yMax = yMaxDev
        }
        if (touchDev.isEmpty() || xMax <= 0 || yMax <= 0) {
            android.util.Log.w("TouchTraceReader", "touch device not found; gestures unavailable")
            return
        }

        // 2) 流式读取 getevent
        val p = shizukuProcess("getevent -l $touchDev 2>/dev/null") ?: return
        proc = p
        try { p.outputStream?.close() } catch (t: Throwable) {}
        val br = BufferedReader(InputStreamReader(p.inputStream))
        while (running) {
            val line = br.readLine() ?: break
            parseEvent(line)
        }
        try { br.close() } catch (t: Throwable) {}
    }

    private fun parseMax(line: String): Int {
        // ... max=1079 ...
        val i = line.indexOf("max=")
        if (i < 0) return 0
        return line.substring(i + 4).substringBefore(',').substringBefore(' ')
            .trim().toIntOrNull(16) ?: 0
    }

    private fun hex(line: String): Int {
        // 末尾十六进制值，如 0000042c 或 00000001
        val parts = line.trim().split(Regex("\\s+"))
        val v = parts.lastOrNull() ?: return 0
        return v.toIntOrNull(16) ?: 0
    }

    private fun normX(v: Int) = (v.toFloat() / xMax * screenW).coerceIn(0f, screenW.toFloat())
    private fun normY(v: Int) = (v.toFloat() / yMax * screenH).coerceIn(0f, screenH.toFloat())

    private fun parseEvent(line: String) {
        if (!running || !isRecording()) return
        // 只关心触摸屏设备行（避免键盘/传感器干扰）
        if (!line.contains("ABS_MT_") && !line.contains("BTN_TOUCH")) return
        when {
            line.contains("ABS_MT_SLOT") -> {
                curSlot = hex(line) and 0xff
                slots.getOrPut(curSlot) { Slot() }
            }
            line.contains("ABS_MT_TRACKING_ID") -> {
                val id = hex(line)
                if (id == 0xffffffff.toInt()) {
                    // 抬指：标记无效
                    slots[curSlot]?.valid = false
                } else {
                    val now = System.currentTimeMillis()
                    slots[curSlot] = Slot(st = now, lt = now, valid = true)
                }
            }
            line.contains("ABS_MT_POSITION_X") -> {
                val s = slots.getOrPut(curSlot) { Slot() }
                val nx = normX(hex(line))
                if (s.sx < 0f) { s.sx = nx; s.st = System.currentTimeMillis() }
                s.x = nx
            }
            line.contains("ABS_MT_POSITION_Y") -> {
                val s = slots.getOrPut(curSlot) { Slot() }
                val ny = normY(hex(line))
                if (s.sy < 0f) { s.sy = ny; s.st = System.currentTimeMillis() }
                s.y = ny
            }
            line.contains("BTN_TOUCH") -> {
                val down = hex(line) == 1
                if (down) {
                    touchDown = true
                } else if (touchDown) {
                    touchDown = false
                    finalizeGesture()
                }
            }
        }
        // 更新时间戳
        if (line.contains("ABS_MT_POSITION")) slots[curSlot]?.lt = System.currentTimeMillis()
    }

    /** BTN_TOUCH 抬起：汇总所有 slot 轨迹 → 一个手势步骤。 */
    private fun finalizeGesture() {
        // 有起点坐标的 slot 才算一条有效轨迹
        val active = slots.values.filter { it.sx >= 0f && it.sy >= 0f && it.x >= 0f && it.y >= 0f }
        if (active.isEmpty()) { slots.clear(); return }
        // 过滤落在悬浮球/输入框区域的手势（悬浮球自身点击/长按不应被记为动作）
        val primary = active.first()
        val px = (primary.sx + primary.x) / 2f
        val py = (primary.sy + primary.y) / 2f
        val area = try { excludedAreas() } catch (t: Throwable) { emptyList() }
        if (area.any { r -> px in r[0].toFloat()..r[2].toFloat() && py in r[1].toFloat()..r[3].toFloat() }) {
            slots.clear(); return
        }

        val dur = (primary.lt - primary.st).coerceAtLeast(0)
        val dx = primary.x - primary.sx
        val dy = primary.y - primary.sy
        val dist = kotlin.math.hypot(dx, dy)
        val pointers = active.size
        val step = when {
            pointers >= 3 -> swipe(primary, dur, "三指滑动(降级单指)")
            pointers == 2 -> swipe(primary, dur, "双指手势(降级单指)")
            dist < dp(14) && dur >= 450L -> longPress(primary, dur)
            dist >= dp(14) -> swipe(primary, dur, if (dur >= 450L) "长按拖动" else "滑动")
            else -> tap(primary)
        }
        synchronized(steps) { steps.put(step) }
        slots.clear()
    }

    private fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()
    private fun xi(v: Float) = v.toInt()

    private fun tap(s: Slot): JSONObject = JSONObject().apply {
        put("action", "tap"); put("arg", "${xi(s.x)} ${xi(s.y)}")
        put("label", "点击 ${xi(s.x)},${xi(s.y)}"); put("type", "tap"); put("wait_ms", 200)
    }
    private fun longPress(s: Slot, dur: Long): JSONObject = JSONObject().apply {
        val d = dur.coerceIn(500L, 1500L)
        put("action", "swipe"); put("arg", "${xi(s.sx)} ${xi(s.sy)} ${xi(s.x)} ${xi(s.y)} $d")
        put("label", "长按 ${xi(s.x)},${xi(s.y)}"); put("type", "longpress"); put("wait_ms", 250)
    }
    private fun swipe(s: Slot, dur: Long, label: String): JSONObject = JSONObject().apply {
        val d = dur.coerceIn(180L, 2000L)
        put("action", "swipe")
        put("arg", "${xi(s.sx)} ${xi(s.sy)} ${xi(s.x)} ${xi(s.y)} $d")
        put("label", label); put("type", "swipe"); put("wait_ms", 300)
    }
}
