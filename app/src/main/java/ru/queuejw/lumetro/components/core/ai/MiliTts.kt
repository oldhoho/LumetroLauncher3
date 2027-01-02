package ru.queuejw.lumetro.components.core.ai

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import ru.queuejw.lumetro.ai.TtsAudioFocus
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32

/**
 * v8.109: 米粒 mili-tts（kevinzhow/mili-tts v0.3.7，Apache-2.0）端侧离线中英双语朗读引擎。
 *
 * 纯 Rust 前端 + mili-yomi-zh 多音字/停顿模型 + zh-en-l1-1 冻结双语 trunk + 3 支 FiLM 音色适配器，
 * 编译为 WebAssembly（+simd128），24 kHz 单声道 PCM16 输出。
 *
 * v8.109 关键改进：
 * 1. 分段 + 播放端高低水位背压流式朗读：按标点/字数切成 <=180 字符段逐段前端分析与合成，
 *    PCM 队列水位 >=64 块时暂停 JS 合成，<=24 块时恢复；队列不再溢出丢帧，长文本无长度上限，
 *    首段 ~150 ms 起播、停止即时生效。
 * 2. 重编 WASM 暴露 pitch_range（语调起伏 0.4–2.0×），并开放句间停顿倍率、英文相对语速、
 *    运行时中/英用户发音词典（set_user_dict_zh / set_user_dict_en）。
 * 3. 持久缓存 CRC32 校验：覆盖安装自动更新变化的 bridge/WASM，未变化的 GGUF 权重不重拷，
 *    零联网、零下载、零 token。
 * 4. v8.110 长文本中断加固：取消按 seq 定向（杜绝延迟 cancel 误杀新朗读）、JS 背压等待 1.5 s
 *    自愈超时、原生 3 s 段级卡滞巡检（12 s 无进展自动解除背压并重派当前段最多 2 次）、
 *    AudioTrack.write 返回 0 短重试、逐段/每 25 块进度日志。
 */
object MiliTts {
    private const val TAG = "MiliTTS"
    private const val BASE_URL = "https://mili.assets.local/"
    private const val CACHE_DIR = "mili_cache"
    private const val PREFS_NAME = "lumetro_mili_prefs"
    private const val KEY_VOICE = "mili_voice"
    private const val KEY_SPEED = "mili_speed"
    private const val KEY_PITCH = "mili_pitch"
    private const val KEY_GAIN = "mili_gain"
    private const val KEY_PITCH_RANGE = "mili_pitch_range"
    private const val KEY_EN_RATIO = "mili_en_ratio"
    private const val KEY_REST_SCALE = "mili_rest_scale"
    private const val KEY_DICT_ZH = "mili_dict_zh"
    private const val KEY_DICT_EN = "mili_dict_en"
    private const val KEY_PRESETS = "mili_presets"
    private const val SAMPLE_RATE = 24000
    private const val INIT_TIMEOUT_MS = 30000L
    private const val SEGMENT_CHARS = 180
    private const val HIGH_WATER = 96
    private const val LOW_WATER = 32
    private const val QUEUE_CAPACITY = 384

    const val ENGINE_MILI = "mili"
    const val ENGINE_SYSTEM = "system"
    const val MIN_SPEED = 0.6f
    const val MAX_SPEED = 1.6f
    const val DEFAULT_SPEED = 0.98f
    const val MIN_PITCH = -6f
    const val MAX_PITCH = 6f
    const val DEFAULT_PITCH = 0f
    const val MIN_GAIN = 1.0f
    const val MAX_GAIN = 3.0f
    const val DEFAULT_GAIN = 1.5f
    const val MIN_PITCH_RANGE = 0.4f
    const val MAX_PITCH_RANGE = 2.0f
    const val DEFAULT_PITCH_RANGE = 1.0f
    const val MIN_EN_RATIO = 0.7f
    const val MAX_EN_RATIO = 1.3f
    const val DEFAULT_EN_RATIO = 1.0f
    const val MIN_REST_SCALE = 0.0f
    const val MAX_REST_SCALE = 2.0f
    const val DEFAULT_REST_SCALE = 1.0f

    val VOICES = linkedMapOf(
        "suqing" to "苏晴 · 女声",
        "linxi" to "林溪 · 女声",
        "luchuan" to "陆川 · 男声"
    )

    private val ASSET_FILES = listOf(
        "bridge.html", "glue.js", "mili.wasm", "yomi.gguf", "trunk.gguf",
        "suqing.film.gguf", "linxi.film.gguf", "luchuan.film.gguf"
    )

    data class Preset(
        val name: String, val voice: String,
        val speed: Float, val pitch: Float, val gain: Float,
        val pitchRange: Float = DEFAULT_PITCH_RANGE,
        val enRatio: Float = DEFAULT_EN_RATIO,
        val restScale: Float = DEFAULT_REST_SCALE
    )

    private val main = Handler(Looper.getMainLooper())
    private val seqGen = AtomicInteger(0)
    private val pcmQueue = LinkedBlockingQueue<ByteArray>(QUEUE_CAPACITY)
    @Volatile private var ready = false
    @Volatile private var initFailed = false
    @Volatile private var appCtx: Context? = null
    @Volatile private var webView: WebView? = null
    @Volatile private var activeSeq = -1
    @Volatile private var owner: Any? = null
    @Volatile private var onDone: (() -> Unit)? = null
    @Volatile private var playThread: Thread? = null
    @Volatile private var playbackStopped = false
    @Volatile var externalFocus = false
    @Volatile private var playbackGain = DEFAULT_GAIN
    @Volatile private var backpressure = false
    @Volatile private var segments: List<String> = emptyList()
    @Volatile private var segIndex = 0
    @Volatile private var lastProgressMs = 0L
    @Volatile private var stallRetries = 0
    private var loggedProgressChunks = 0

    /** 段级卡滞巡检：JS 挂起/背压 resume 丢失时自动解除并最多重派当前段 2 次。 */
    private val stallCheck = object : Runnable {
        override fun run() {
            val seq = activeSeq
            if (seq < 0 || playbackStopped) return
            val idle = System.currentTimeMillis() - lastProgressMs
            if (idle > 12_000L) {
                ExternalLogger.log(TAG,
                    "stall detected idle=${idle}ms seq=$seq seg=$segIndex/${segments.size} " +
                        "q=${pcmQueue.size} paused=$backpressure retries=$stallRetries", force = true)
                if (backpressure) {
                    backpressure = false
                    webView?.evaluateJavascript("window.__miliResume && window.__miliResume()", null)
                }
                if (stallRetries < 2) {
                    stallRetries++
                    lastProgressMs = System.currentTimeMillis()
                    val idx = segIndex
                    webView?.evaluateJavascript("window.__miliCancelFor && window.__miliCancelFor($seq);", null)
                    main.post {
                        if (seq == activeSeq && idx == segIndex && !playbackStopped) dispatchSegment(seq)
                    }
                }
            }
            main.postDelayed(this, 3000L)
        }
    }

    private var pendingText: String? = null
    private var loggedChunkSeq = -1
    private var droppedChunks = 0
    private val initTimeout = Runnable {
        if (!ready && !initFailed) {
            initFailed = true
            ExternalLogger.log(TAG, "init TIMEOUT", force = true)
            failPending("init timeout")
        }
    }

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @JvmStatic fun engine(ctx: Context): String {
        val v = prefs(ctx).getString("tts_engine", ENGINE_MILI) ?: ENGINE_MILI
        return when (v) {
            ENGINE_SYSTEM, ENGINE_MILI -> v
            else -> ENGINE_MILI
        }
    }

    @JvmStatic fun setEngine(ctx: Context, value: String) {
        prefs(ctx).edit().putString("tts_engine", value).apply()
        ExternalLogger.log(TAG, "engine=$value", force = true)
        stop(null)
        externalFocus = false
    }

    @JvmStatic fun voice(ctx: Context): String =
        VOICES.keys.firstOrNull { it == prefs(ctx).getString(KEY_VOICE, "suqing") } ?: "suqing"

    @JvmStatic fun setVoice(ctx: Context, v: String) {
        if (!VOICES.containsKey(v)) return
        prefs(ctx).edit().putString(KEY_VOICE, v).apply()
    }

    @JvmStatic fun speed(ctx: Context): Float =
        prefs(ctx).getFloat(KEY_SPEED, DEFAULT_SPEED).coerceIn(MIN_SPEED, MAX_SPEED)

    @JvmStatic fun setSpeed(ctx: Context, v: Float) {
        prefs(ctx).edit().putFloat(KEY_SPEED, v.coerceIn(MIN_SPEED, MAX_SPEED)).apply()
    }

    @JvmStatic fun pitch(ctx: Context): Float =
        prefs(ctx).getFloat(KEY_PITCH, DEFAULT_PITCH).coerceIn(MIN_PITCH, MAX_PITCH)

    @JvmStatic fun setPitch(ctx: Context, v: Float) {
        prefs(ctx).edit().putFloat(KEY_PITCH, v.coerceIn(MIN_PITCH, MAX_PITCH)).apply()
    }

    @JvmStatic fun gain(ctx: Context): Float =
        prefs(ctx).getFloat(KEY_GAIN, DEFAULT_GAIN).coerceIn(MIN_GAIN, MAX_GAIN)

    @JvmStatic fun setGain(ctx: Context, v: Float) {
        prefs(ctx).edit().putFloat(KEY_GAIN, v.coerceIn(MIN_GAIN, MAX_GAIN)).apply()
    }

    @JvmStatic fun pitchRange(ctx: Context): Float =
        prefs(ctx).getFloat(KEY_PITCH_RANGE, DEFAULT_PITCH_RANGE).coerceIn(MIN_PITCH_RANGE, MAX_PITCH_RANGE)

    @JvmStatic fun setPitchRange(ctx: Context, v: Float) {
        prefs(ctx).edit().putFloat(KEY_PITCH_RANGE, v.coerceIn(MIN_PITCH_RANGE, MAX_PITCH_RANGE)).apply()
    }

    @JvmStatic fun enRatio(ctx: Context): Float =
        prefs(ctx).getFloat(KEY_EN_RATIO, DEFAULT_EN_RATIO).coerceIn(MIN_EN_RATIO, MAX_EN_RATIO)

    @JvmStatic fun setEnRatio(ctx: Context, v: Float) {
        prefs(ctx).edit().putFloat(KEY_EN_RATIO, v.coerceIn(MIN_EN_RATIO, MAX_EN_RATIO)).apply()
    }

    @JvmStatic fun restScale(ctx: Context): Float =
        prefs(ctx).getFloat(KEY_REST_SCALE, DEFAULT_REST_SCALE).coerceIn(MIN_REST_SCALE, MAX_REST_SCALE)

    @JvmStatic fun setRestScale(ctx: Context, v: Float) {
        prefs(ctx).edit().putFloat(KEY_REST_SCALE, v.coerceIn(MIN_REST_SCALE, MAX_REST_SCALE)).apply()
    }

    @JvmStatic fun dictZh(ctx: Context): String = prefs(ctx).getString(KEY_DICT_ZH, "") ?: ""
    @JvmStatic fun dictEn(ctx: Context): String = prefs(ctx).getString(KEY_DICT_EN, "") ?: ""

    /** 运行时用户发音词典（TSV：中文词<TAB>带调拼音；英文词<TAB>ARPAbet 音素）。 */
    @JvmStatic fun setDict(ctx: Context, zh: String, en: String) {
        prefs(ctx).edit().putString(KEY_DICT_ZH, zh).putString(KEY_DICT_EN, en).apply()
        applyDictToJs()
        ExternalLogger.log(TAG, "dict set zh=${zh.length} en=${en.length}", force = true)
    }

    private fun applyDictToJs() {
        val w = webView ?: return
        val ctx = appCtx ?: return
        val js = "window.__miliSetDict && window.__miliSetDict({zh:${jsonStr(dictZh(ctx))},en:${jsonStr(dictEn(ctx))}})"
        main.post { w.evaluateJavascript(js, null) }
    }

    @JvmStatic fun resetKnobs(ctx: Context) {
        prefs(ctx).edit()
            .remove(KEY_VOICE).remove(KEY_SPEED).remove(KEY_PITCH).remove(KEY_GAIN)
            .remove(KEY_PITCH_RANGE).remove(KEY_EN_RATIO).remove(KEY_REST_SCALE).apply()
        ExternalLogger.log(TAG, "knobs reset", force = true)
    }

    /** PCM16LE 增益 + tanh 软限幅，小信号近似线性、峰值不硬削波。 */
    internal fun applyGain(src: ByteArray, g: Float): ByteArray {
        if (g <= 1.0f || src.size < 2) return src
        val out = ByteArray(src.size)
        var i = 0
        while (i + 1 < src.size) {
            val v = ((src[i + 1].toInt() shl 8) or (src[i].toInt() and 0xFF)).toShort().toInt()
            val y = (32767.0 * kotlin.math.tanh(v.toDouble() * g / 32767.0))
                .toInt().coerceIn(-32768, 32767)
            out[i] = (y and 0xFF).toByte()
            out[i + 1] = ((y shr 8) and 0xFF).toByte()
            i += 2
        }
        if (src.size % 2 == 1) out[src.size - 1] = src[src.size - 1]
        return out
    }

    /** 按句末标点/逗号/字数切段，不拆开英文单词，每段 <= [SEGMENT_CHARS] 字符。 */
    internal fun splitSegments(text: String, maxChars: Int = SEGMENT_CHARS): List<String> {
        val src = text.trim()
        if (src.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        var start = 0
        val strongPunct = charArrayOf('\n', '。', '！', '？', '!', '?', '；', ';', '…')
        val softPunct = charArrayOf('，', ',', '、', '：', ':')
        while (start < src.length) {
            val limit = minOf(src.length, start + maxChars)
            var bestStrong = -1
            var bestSoft = -1
            for (k in start until limit) {
                val c = src[k]
                if (c in strongPunct) bestStrong = k + 1
                else if (c in softPunct) bestSoft = k + 1
            }
            var end = when {
                bestStrong >= start + 40 -> bestStrong
                bestSoft >= start + 120 -> bestSoft
                else -> limit
            }
            if (end == limit && end < src.length) {
                var k = end
                while (k > start + maxChars / 2 &&
                    !src[k - 1].isWhitespace() && src[k - 1] !in strongPunct && src[k - 1] !in softPunct
                ) k--
                if (k > start + maxChars / 2) end = k
            }
            val seg = src.substring(start, end).trim()
            if (seg.isNotEmpty()) out.add(seg)
            start = end
        }
        return out
    }

    @JvmStatic fun presets(ctx: Context): List<Preset> {
        val raw = prefs(ctx).getString(KEY_PRESETS, "[]") ?: "[]"
        val out = ArrayList<Preset>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(Preset(
                    o.optString("name"),
                    VOICES.keys.firstOrNull { it == o.optString("voice", "suqing") } ?: "suqing",
                    o.optDouble("speed", DEFAULT_SPEED.toDouble()).toFloat().coerceIn(MIN_SPEED, MAX_SPEED),
                    o.optDouble("pitch", DEFAULT_PITCH.toDouble()).toFloat().coerceIn(MIN_PITCH, MAX_PITCH),
                    o.optDouble("gain", DEFAULT_GAIN.toDouble()).toFloat().coerceIn(MIN_GAIN, MAX_GAIN),
                    o.optDouble("pitchRange", DEFAULT_PITCH_RANGE.toDouble()).toFloat().coerceIn(MIN_PITCH_RANGE, MAX_PITCH_RANGE),
                    o.optDouble("enRatio", DEFAULT_EN_RATIO.toDouble()).toFloat().coerceIn(MIN_EN_RATIO, MAX_EN_RATIO),
                    o.optDouble("restScale", DEFAULT_REST_SCALE.toDouble()).toFloat().coerceIn(MIN_REST_SCALE, MAX_REST_SCALE)
                ))
            }
        } catch (_: Throwable) {}
        return out
    }

    private fun presetArray(list: List<Preset>): JSONArray {
        val arr = JSONArray()
        for (p in list) {
            arr.put(JSONObject().apply {
                put("name", p.name); put("voice", p.voice)
                put("speed", p.speed.toDouble()); put("pitch", p.pitch.toDouble()); put("gain", p.gain.toDouble())
                put("pitchRange", p.pitchRange.toDouble()); put("enRatio", p.enRatio.toDouble())
                put("restScale", p.restScale.toDouble())
            })
        }
        return arr
    }

    @JvmStatic fun saveCurrentAsPreset(ctx: Context, name: String): Boolean {
        val n = name.trim().take(24)
        if (n.isEmpty()) return false
        val cur = Preset(n, voice(ctx), speed(ctx), pitch(ctx), gain(ctx),
            pitchRange(ctx), enRatio(ctx), restScale(ctx))
        val list = presets(ctx).filterNot { it.name == n }.toMutableList()
        list.add(cur)
        while (list.size > 12) list.removeAt(0)
        prefs(ctx).edit().putString(KEY_PRESETS, presetArray(list).toString()).apply()
        ExternalLogger.log(TAG, "preset saved name=$n voice=${cur.voice} speed=${cur.speed} pitch=${cur.pitch} gain=${cur.gain} range=${cur.pitchRange}", force = true)
        return true
    }

    @JvmStatic fun applyPreset(ctx: Context, name: String): Boolean {
        val p = presets(ctx).firstOrNull { it.name == name } ?: return false
        setVoice(ctx, p.voice); setSpeed(ctx, p.speed); setPitch(ctx, p.pitch); setGain(ctx, p.gain)
        setPitchRange(ctx, p.pitchRange); setEnRatio(ctx, p.enRatio); setRestScale(ctx, p.restScale)
        ExternalLogger.log(TAG, "preset applied name=$name", force = true)
        return true
    }

    @JvmStatic fun deletePreset(ctx: Context, name: String) {
        val list = presets(ctx).filterNot { it.name == name }
        prefs(ctx).edit().putString(KEY_PRESETS, presetArray(list).toString()).apply()
    }

    private fun crc32(bytes: ByteArray): Long {
        val c = CRC32(); c.update(bytes); return c.value
    }

    /** 从 filesDir/mili_cache 读取模型；CRC32 校验，仅覆盖变化的资产，覆盖安装无需下载。 */
    private fun ensureCache(ctx: Context): File {
        val dir = File(ctx.filesDir, CACHE_DIR)
        if (!dir.exists()) dir.mkdirs()
        var copied = 0
        for (name in ASSET_FILES) {
            val bytes = ctx.assets.open("mili/$name").use { it.readBytes() }
            val cached = File(dir, name)
            val crc = crc32(bytes)
            if (cached.isFile && cached.length() == bytes.size.toLong() && crc32(cached.readBytes()) == crc) continue
            try {
                cached.writeBytes(bytes)
                copied++
            } catch (e: Throwable) {
                ExternalLogger.log(TAG, "cache write failed $name: ${e.message}", force = true)
            }
        }
        if (copied > 0) ExternalLogger.log(TAG, "cache refreshed files=$copied dir=${dir.absolutePath}", force = true)
        return dir
    }

    /** 朗读一段文本（自动分段背压流式）；mili-tts 自带中英双语前端，无需任何替换预处理。 */
    @JvmStatic
    fun speak(ctx: Context, who: Any, text: String, onDone: (() -> Unit)?) {
        val plain = text.trim().replace("\u0000", "")
        val app = ctx.applicationContext
        stopInternal(notify = false)
        if (plain.isEmpty()) {
            onDone?.let { main.post(it) }
            return
        }
        if (!externalFocus && !TtsAudioFocus.request(app, who) { stopInternal(notify = true) }) {
            ExternalLogger.log(TAG, "audio focus denied", force = true)
            onDone?.let { main.post(it) }
            return
        }
        val seq = seqGen.incrementAndGet()
        appCtx = app
        activeSeq = seq
        owner = who
        this.onDone = onDone
        playbackStopped = false
        loggedChunkSeq = -1
        droppedChunks = 0
        backpressure = false
        stallRetries = 0
        loggedProgressChunks = 0
        lastProgressMs = System.currentTimeMillis()
        playbackGain = gain(app)
        segments = splitSegments(plain)
        segIndex = 0
        main.removeCallbacks(stallCheck)
        main.postDelayed(stallCheck, 3000L)
        ExternalLogger.log(TAG,
            "speak seq=$seq voice=${voice(app)} speed=${speed(app)} pitch=${pitch(app)} " +
                "gain=$playbackGain range=${pitchRange(app)} enRatio=${enRatio(app)} rest=${restScale(app)} " +
                "len=${plain.length} segments=${segments.size}",
            force = true)
        ensureInit(app)
        if (ready) startSegments(seq)
        else pendingText = plain
    }

    private fun startSegments(seq: Int) {
        pendingText?.let {
            segments = splitSegments(it)
            pendingText = null
        }
        segIndex = 0
        dispatchSegment(seq)
    }

    private fun dispatchSegment(seq: Int) {
        val w = webView ?: return failPending("webview missing")
        val ctx = appCtx ?: return failPending("context missing")
        if (seq != activeSeq || playbackStopped) return
        if (segIndex >= segments.size) {
            if (!pcmQueue.offer(ByteArray(0))) {
                pcmQueue.poll()
                pcmQueue.offer(ByteArray(0))
            }
            return
        }
        val idx = segIndex
        ExternalLogger.log(TAG, "dispatch seq=$seq seg=$idx/${segments.size} len=${segments[idx].length}", force = true)
        val js = "window.__miliSpeak(${jsonStr(segments[idx])}, ${jsonStr(voice(ctx))}, " +
            "${speed(ctx)}, ${pitch(ctx)}, ${pitchRange(ctx)}, ${enRatio(ctx)}, ${restScale(ctx)}, $seq, $idx)"
        w.evaluateJavascript(js, null)
    }

    @JvmStatic fun stop(who: Any?) {
        if (who != null && owner !== who) return
        stopInternal(notify = true)
    }

    @JvmStatic fun debugState(): String =
        "engine=$ENGINE_MILI ready=$ready failed=$initFailed seq=$activeSeq seg=$segIndex/${segments.size} " +
            "q=${pcmQueue.size} paused=$backpressure dropped=$droppedChunks retries=$stallRetries " +
            "idle=${System.currentTimeMillis() - lastProgressMs}ms playing=${playThread != null}"

    private fun ensureInit(ctx: Context) {
        if (ready && webView != null) return
        if (initFailed && webView != null) {
            try { webView?.destroy() } catch (_: Throwable) {}
            webView = null
            ready = false
            initFailed = false
            ExternalLogger.log(TAG, "re-init after failure", force = true)
        }
        if (webView != null) return
        try {
            val dir = ensureCache(ctx)
            val html = String(File(dir, "bridge.html").readBytes(), Charsets.UTF_8)
            val glue = String(File(dir, "glue.js").readBytes(), Charsets.UTF_8)
            val wasm = Base64.encodeToString(File(dir, "mili.wasm").readBytes(), Base64.NO_WRAP)
            val yomi = Base64.encodeToString(File(dir, "yomi.gguf").readBytes(), Base64.NO_WRAP)
            val trunk = Base64.encodeToString(File(dir, "trunk.gguf").readBytes(), Base64.NO_WRAP)
            val adapters = VOICES.keys.joinToString(",", "{", "}") { name ->
                "\"$name\":\"${Base64.encodeToString(File(dir, "$name.film.gguf").readBytes(), Base64.NO_WRAP)}\""
            }
            val dict = "{zh:${jsonStr(dictZh(ctx))},en:${jsonStr(dictEn(ctx))}}"
            ExternalLogger.log(TAG,
                "init from persistent cache=${dir.exists()} " +
                    "wasm=${wasm.length} yomi=${yomi.length} trunk=${trunk.length} html=${html.length}",
                force = true)
            val w = WebView(ctx)
            w.settings.javaScriptEnabled = true
            w.settings.allowFileAccess = false
            w.settings.allowContentAccess = false
            w.settings.cacheMode = WebSettings.LOAD_NO_CACHE
            w.settings.domStorageEnabled = false
            w.webChromeClient = object : android.webkit.WebChromeClient() {
                override fun onConsoleMessage(msg: android.webkit.ConsoleMessage?): Boolean {
                    ExternalLogger.log(TAG, "js console ${msg?.messageLevel()}: ${msg?.message()}", force = true)
                    return true
                }
            }
            w.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?, request: android.webkit.WebResourceRequest?
                ): WebResourceResponse? {
                    val url = request?.url ?: return null
                    if (url.host != "mili.assets.local") return null
                    return WebResourceResponse(
                        "text/plain", "utf-8", 204, "No Content", emptyMap(),
                        ByteArrayInputStream(ByteArray(0))
                    )
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    view?.evaluateJavascript(glue + "\n;window.__wb=wasm_bindgen;", null)
                    view?.evaluateJavascript("window.__miliAssets={wasm:'$wasm',yomi:'$yomi',trunk:'$trunk',adapters:$adapters,dict:$dict};", null)
                    view?.evaluateJavascript("window.__miliInit && window.__miliInit();", null)
                }

                override fun onReceivedError(
                    view: WebView?, request: android.webkit.WebResourceRequest?,
                    error: android.webkit.WebResourceError?
                ) {
                    ExternalLogger.log(TAG, "page error ${request?.url} ${error?.errorCode} ${error?.description}", force = true)
                }
            }
            w.addJavascriptInterface(Bridge(), "MiliBridge")
            webView = w
            main.removeCallbacks(initTimeout)
            main.postDelayed(initTimeout, INIT_TIMEOUT_MS)
            w.loadDataWithBaseURL(BASE_URL, html, "text/html; charset=utf-8", "utf-8", null)
            ExternalLogger.log(TAG, "init start html=${html.length}", force = true)
        } catch (e: Throwable) {
            initFailed = true
            ExternalLogger.log(TAG, "init FAILED: ${e.message}", force = true)
            failPending("webview create failed")
        }
    }

    private fun stopInternal(notify: Boolean) {
        val oldSeq = activeSeq
        activeSeq = -1
        playbackStopped = true
        backpressure = false
        pcmQueue.clear()
        segments = emptyList()
        segIndex = 0
        main.removeCallbacks(stallCheck)
        try { playThread?.interrupt() } catch (_: Throwable) {}
        playThread = null
        val who = owner
        owner = null
        val cb = onDone
        onDone = null
        pendingText = null
        // 只取消旧 seq，避免延迟执行的 cancel 误杀紧接着开始的下一次朗读。
        webView?.let { w ->
            main.post {
                w.evaluateJavascript("window.__miliCancelFor && window.__miliCancelFor($oldSeq);", null)
            }
        }
        if (!externalFocus && who != null && TtsAudioFocus.isHeldBy(who)) TtsAudioFocus.abandon(who)
        if (notify) cb?.let { main.post(it) }
    }

    private fun failPending(reason: String) {
        ExternalLogger.log(TAG, "fail: $reason", force = true)
        stopInternal(notify = true)
    }

    private fun enqueueChunk(seq: Int, b64: String) {
        if (seq != activeSeq || playbackStopped) return
        lastProgressMs = System.currentTimeMillis()
        try {
            val pcm = Base64.decode(b64, Base64.NO_WRAP)
            loggedProgressChunks++
            if (loggedChunkSeq != seq) {
                loggedChunkSeq = seq
                var peak = 0
                var sumSq = 0L
                var count = 0
                var i = 0
                while (i + 1 < pcm.size) {
                    val v = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
                    peak = maxOf(peak, kotlin.math.abs(v))
                    sumSq += v.toLong() * v.toLong()
                    count++
                    i += 2
                }
                val rms = if (count > 0) kotlin.math.sqrt(sumSq.toDouble() / count) else 0.0
                ExternalLogger.log(TAG, "first chunk seq=$seq bytes=${pcm.size} peak=$peak rms=${rms.toInt()}", force = true)
            }
            if (pcmQueue.size >= HIGH_WATER) backpressure = true
            if (!pcmQueue.offer(pcm)) {
                droppedChunks++
                pcmQueue.poll()
                pcmQueue.offer(pcm)
            }
            if (loggedProgressChunks % 25 == 0) {
                ExternalLogger.log(TAG,
                    "progress seq=$seq seg=$segIndex/${segments.size} chunks=$loggedProgressChunks " +
                        "q=${pcmQueue.size} paused=$backpressure dropped=$droppedChunks", force = true)
            }
            if (playThread == null || !playThread!!.isAlive) startPlayback(seq)
        } catch (e: Exception) {
            ExternalLogger.log(TAG, "chunk decode FAILED: ${e.message}", force = true)
            failPending("chunk decode failed")
        }
    }

    private fun startPlayback(seq: Int) {
        val t = Thread({
            var track: AudioTrack? = null
            var interrupted = false
            var written = 0L
            try {
                val bufSize = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(16384)
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val fmt = AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
                track = AudioTrack(attrs, fmt, bufSize, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE)
                track.setVolume(1.0f)
                track.play()
                val g = playbackGain
                ExternalLogger.log(TAG, "AudioTrack play seq=$seq sr=$SAMPLE_RATE buf=$bufSize gain=$g", force = true)
                var zeroWrites = 0
                while (!playbackStopped && seq == activeSeq) {
                    val raw = pcmQueue.take()
                    if (backpressure && pcmQueue.size <= LOW_WATER) {
                        backpressure = false
                        main.post { webView?.evaluateJavascript("window.__miliResume && window.__miliResume()", null) }
                    }
                    if (raw.isEmpty()) break
                    val data = applyGain(raw, g)
                    var off = 0
                    while (off < data.size && !playbackStopped && seq == activeSeq) {
                        val n = track.write(data, off, data.size - off)
                        if (n <= 0) {
                            // 瞬时 underrun / ROM 音频栈抖动时短暂重试，避免误判成失败而掐断整段朗读。
                            if (n == 0 && zeroWrites++ < 20) {
                                Thread.sleep(10)
                                continue
                            }
                            ExternalLogger.log(TAG, "AudioTrack write stopped seq=$seq ret=$n state=${track.state}", force = true)
                            break
                        }
                        zeroWrites = 0
                        off += n
                        written += n
                    }
                }
            } catch (_: InterruptedException) {
                interrupted = true
            } catch (e: Throwable) {
                ExternalLogger.log(TAG, "AudioTrack FAILED: ${e.message}", force = true)
                main.post { if (seq == activeSeq) failPending("audiotrack failed") }
            } finally {
                ExternalLogger.log(TAG, "AudioTrack release seq=$seq written=$written bytes dropped=$droppedChunks", force = true)
                try { track?.stop() } catch (_: Throwable) {}
                try { track?.release() } catch (_: Throwable) {}
                if (playThread === Thread.currentThread()) playThread = null
                if (!interrupted && !playbackStopped && seq == activeSeq) {
                    main.post { finishPlayback(seq) }
                }
            }
        }, "mili-pcm")
        playThread = t
        t.start()
    }

    private fun finishPlayback(seq: Int) {
        if (seq != activeSeq) return
        val cb = onDone
        stopInternal(notify = false)
        cb?.let { main.post(it) }
    }

    private fun jsonStr(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
            }
        }
        return sb.append('"').toString()
    }

    private class Bridge {
        @JavascriptInterface fun onReady(ok: String, info: String) {
            main.post {
                main.removeCallbacks(initTimeout)
                ready = ok == "true"
                initFailed = !ready
                ExternalLogger.log(TAG, "init ready=$ready info=$info", force = true)
                if (ready) {
                    if (pendingText != null) startSegments(activeSeq)
                    else applyDictToJs()
                } else failPending(info)
            }
        }

        /** JS 背压查询：队列高水位时返回 true，JS 暂停合成直到 __miliResume()。 */
        @JavascriptInterface fun isPaused(seqStr: String): String =
            if (seqStr.toIntOrNull() == activeSeq && backpressure) "true" else "false"

        @JavascriptInterface fun onChunk(seqStr: String, b64: String) {
            enqueueChunk(seqStr.toIntOrNull() ?: -1, b64)
        }

        /** 单段合成结束，由原生推进下一段；全部段结束后入队播放终止哨兵。 */
        @JavascriptInterface fun onSegmentDone(seqStr: String, segStr: String, frames: String) {
            val seq = seqStr.toIntOrNull() ?: -1
            val idx = segStr.toIntOrNull() ?: -1
            ExternalLogger.log(TAG, "segment done seq=$seq idx=$idx frames=$frames", force = true)
            main.post {
                if (seq != activeSeq || idx != segIndex || playbackStopped) return@post
                lastProgressMs = System.currentTimeMillis()
                if (frames == "-1") return@post
                segIndex++
                dispatchSegment(seq)
            }
        }

        @JavascriptInterface fun onError(seqStr: String, msg: String) {
            val seq = seqStr.toIntOrNull() ?: -1
            ExternalLogger.log(TAG, "js error seq=$seq msg=$msg", force = true)
            main.post { if (seq == activeSeq) failPending(msg) }
        }
    }
}
