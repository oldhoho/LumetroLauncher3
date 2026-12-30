package ru.queuejw.lumetro.utils

import ru.queuejw.lumetro.diagnostics.AppLogger
import ru.queuejw.lumetro.diagnostics.LogLevel
import ru.queuejw.lumetro.diagnostics.LogModule
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import ru.queuejw.lumetro.components.core.Lumetro
import ru.queuejw.lumetro.inspire.ScreenContentNode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.fleey.ppocrv5.ocr.AcceleratorType
import me.fleey.ppocrv5.ocr.OcrEngine
import me.fleey.ppocrv5.ocr.OcrResult
import me.fleey.ppocrv5.ocr.RotatedBox
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.math.floor

object MlKitOcr {
    // v8.11: PaddleOCR V5 三项模型合计 ~34MB，nativeCreate 每次要重新加载+编译，
    // 实测导致每轮识屏 2~14s（B站单任务 5 次 OCR 共 46.3s，而模型决策只有 0.5~1.7s）。
    // 常驻引擎 10 分钟，仅内存压力时释放；复用后每轮只剩纯推理。
    private const val PRELOAD_UNUSED_RELEASE_DELAY_MS = 600_000L

    private val running = AtomicBoolean(false)
    private val preloadMutex = Mutex()
    private val taskMutex = Mutex()
    private val engineUseMutex = Mutex()
    private val preloadScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var preloadedEngine: OcrEngine? = null
    private var preloadReleaseJob: Job? = null
    val taskRunning: Boolean
        get() = running.get()
    const val TAG = "MlKitOcr"

    suspend fun preload() {
        preloadMutex.withLock {
            if (preloadedEngine == null) {
                preloadedEngine = createEngine()
                if (preloadedEngine == null) {
                    return
                }
                Log.d(TAG, "preload: OCR engine ready")
            }
            schedulePreloadReleaseLocked()
        }
    }

    fun releasePreload() {
        preloadScope.launch {
            releaseUnusedPreloadedEngine("memory pressure")
        }
    }

    suspend fun detect(img: Bitmap): ArrayList<ScreenContentNode> =
        withContext(Dispatchers.Default) {
            taskMutex.withLock {
                val nodes = ArrayList<ScreenContentNode>()
                if (img.width < 32 || img.height < 32) return@withLock nodes
                running.set(true)
                try {
                    AppLogger.event(
                        LogModule.OCR, "detect_started",
                        LogLevel.DEBUG,
                        fields = mapOf("width" to img.width, "height" to img.height))
                    withBuiltInEngine(retainPreloaded = true) { engine ->
                        processWithEngine(engine, img, nodes)
                    }
                    AppLogger.event(
                        LogModule.OCR, "detect_completed",
                        LogLevel.DEBUG, fields = mapOf("count" to nodes.size))
                    nodes
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.event(
                        LogModule.OCR, "detect_failed",
                        LogLevel.ERROR, error = e)
                    throw e
                } finally {
                    running.set(false)
                }
            }
        }

    suspend fun detectTextBoxes(img: Bitmap): ArrayList<Rect> =
        withContext(Dispatchers.Default) {
            taskMutex.withLock {
                val boxes = ArrayList<Rect>()
                if (img.width < 32 || img.height < 32) return@withLock boxes
                running.set(true)
                try {
                    withBuiltInEngine(retainPreloaded = true) { engine ->
                        engine.detectTextBoxes(img).forEach { box ->
                            box.toRect(img.width, img.height)?.let(boxes::add)
                        }
                    }
                    boxes
                } finally {
                    running.set(false)
                }
            }
        }

    /** Recognizes an already detected text-line crop without running detection again. */
    suspend fun recognizeTextBox(img: Bitmap): String = withContext(Dispatchers.Default) {
        taskMutex.withLock {
            if (img.width < 2 || img.height < 2) return@withLock ""
            running.set(true)
            try {
                withBuiltInEngine(retainPreloaded = true) { engine ->
                    engine.recognizeTextBox(img)?.text.orEmpty()
                }.orEmpty()
            } finally {
                running.set(false)
            }
        }
    }

    private suspend fun <T> withBuiltInEngine(
        retainPreloaded: Boolean,
        block: (OcrEngine) -> T,
    ): T? =
        engineUseMutex.withLock {
            val preloaded = preloadMutex.withLock {
                preloadedEngine?.also {
                    if (retainPreloaded) {
                        schedulePreloadReleaseLocked()
                    } else {
                        preloadedEngine = null
                        preloadReleaseJob?.cancel()
                        preloadReleaseJob = null
                    }
                }
            }
            if (preloaded != null) {
                if (retainPreloaded) block(preloaded) else preloaded.use(block)
            } else {
                val created = createEngine()
                if (created == null) {
                    null
                } else if (retainPreloaded) {
                    // v8.11: retainPreloaded=true 时新建引擎也必须留在 preloadedEngine，
                    // 否则下一轮仍会重建（旧实现 createEngine()?.use 用完即毁）。
                    preloadMutex.withLock {
                        preloadedEngine = created
                        schedulePreloadReleaseLocked()
                    }
                    block(created)
                } else {
                    created.use(block)
                }
            }
        }

    private fun schedulePreloadReleaseLocked() {
        preloadReleaseJob?.cancel()
        preloadReleaseJob = preloadScope.launch {
            delay(PRELOAD_UNUSED_RELEASE_DELAY_MS)
            releaseUnusedPreloadedEngine("timeout")
        }
    }

    private suspend fun releaseUnusedPreloadedEngine(reason: String) {
        engineUseMutex.withLock {
            preloadMutex.withLock {
                val engine = preloadedEngine ?: return@withLock
                engine.close()
                preloadedEngine = null
                preloadReleaseJob = null
                Log.d(TAG, "preload: OCR engine released by $reason")
            }
        }
    }

    private fun createEngine(): OcrEngine? {
        val t0 = android.os.SystemClock.elapsedRealtime()
        val engine = OcrEngine.create(Lumetro.instance, AcceleratorType.CPU)
            .getOrElse { error ->
                AppLogger.event(LogModule.OCR, "engine_initialization_failed", LogLevel.ERROR, error = error)
                Log.e(TAG, "OCR engine init failed", error)
                null
            }
        runCatching {
            ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                "OcrEngineInit",
                "cost=${android.os.SystemClock.elapsedRealtime() - t0}ms ok=${engine != null}",
                force = true)
        }
        return engine
    }

    private fun processWithEngine(
        engine: OcrEngine,
        img: Bitmap,
        nodes: ArrayList<ScreenContentNode>
    ) {
        engine.process(img).forEach { result ->
            val node = result.toScreenContentNode(img.width, img.height) ?: return@forEach
            nodes.add(node)
        }
    }

    private fun OcrResult.toScreenContentNode(
        imageWidth: Int,
        imageHeight: Int
    ): ScreenContentNode? {
        if (text.isBlank()) {
            return null
        }
        val corners = box.getCorners()
        if (corners.isEmpty()) {
            return null
        }
        val minX = corners.minOf { it.x }
        val maxX = corners.maxOf { it.x }
        val minY = corners.minOf { it.y }
        val maxY = corners.maxOf { it.y }
        val left = floor(minX.toDouble()).toInt().coerceIn(0, imageWidth)
        val right = ceil(maxX.toDouble()).toInt().coerceIn(0, imageWidth)
        val top = floor(minY.toDouble()).toInt().coerceIn(0, imageHeight)
        val bottom = ceil(maxY.toDouble()).toInt().coerceIn(0, imageHeight)
        if (right <= left || bottom <= top) {
            return null
        }
        return ScreenContentNode(Rect(left, top, right, bottom), text)
    }

    private fun RotatedBox.toRect(imageWidth: Int, imageHeight: Int): Rect? {
        val corners = getCorners()
        if (corners.isEmpty()) return null
        val left = floor(corners.minOf { it.x }.toDouble()).toInt().coerceIn(0, imageWidth)
        val right = ceil(corners.maxOf { it.x }.toDouble()).toInt().coerceIn(0, imageWidth)
        val top = floor(corners.minOf { it.y }.toDouble()).toInt().coerceIn(0, imageHeight)
        val bottom = ceil(corners.maxOf { it.y }.toDouble()).toInt().coerceIn(0, imageHeight)
        return if (right > left && bottom > top) Rect(left, top, right, bottom) else null
    }

}
