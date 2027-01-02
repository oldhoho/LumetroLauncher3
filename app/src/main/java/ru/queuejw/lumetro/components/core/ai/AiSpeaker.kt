package ru.queuejw.lumetro.components.core.ai

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import ru.queuejw.lumetro.ai.TtsAudioFocus
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * v8.108: 全项目唯一朗读分流器，统一走端侧离线 [MiliTts]（米粒 mili-tts 中英双语），
 * 可选系统 TTS（缺中文数据时自动回退米粒）。
 *
 * 已彻底清除绿豆 / LtVox / 英文拼音替换字典及其两套 WASM 资源，
 * 中英混读由 mili-tts 自带双语前端 + mili-yomi-zh 多音字模型直接处理，零联网、零 token。
 * [TtsAudioFocus] 与总看门狗保留，任何引擎失联都能收尾且 onDone 恰好回调一次。
 */
object AiSpeaker {
    private const val TAG = "AiSpeaker"
    private val main = Handler(Looper.getMainLooper())
    private val seqGen = AtomicInteger(0)

    @Volatile private var sysTts: TextToSpeech? = null
    @Volatile private var sysFailed = false
    @Volatile private var activeOwner: Any? = null
    @Volatile private var activeSeq = -1
    @Volatile private var activeDone: (() -> Unit)? = null
    @Volatile private var watchdog: Runnable? = null

    @JvmStatic
    fun debugState(): String =
        "sysTts=${sysTts != null} sysFailed=$sysFailed " +
            "owner=${activeOwner?.javaClass?.simpleName ?: "-"} seq=$activeSeq ${MiliTts.debugState()}"

    @JvmStatic
    fun isHeldBy(who: Any): Boolean = TtsAudioFocus.isHeldBy(who) || activeOwner === who

    @JvmStatic
    fun speak(ctx: Context, who: Any, text: String, onDone: (() -> Unit)?) {
        val clean = text.trim()
        val app = ctx.applicationContext
        stopInternal(notify = false)
        if (clean.isEmpty()) {
            onDone?.let { main.post(it) }
            return
        }
        if (!TtsAudioFocus.request(app, who) { stop(who) }) {
            ExternalLogger.log(TAG, "audio focus denied", force = true)
            onDone?.let { main.post(it) }
            return
        }
        val seq = seqGen.incrementAndGet()
        activeOwner = who
        activeSeq = seq
        activeDone = onDone
        val engine = MiliTts.engine(app)
        ExternalLogger.log(TAG, "speak seq=$seq engine=$engine len=${clean.length}", force = true)
        when (engine) {
            MiliTts.ENGINE_MILI -> {
                armTotalWatchdog(who, seq, "mili", "mili", clean.length)
                MiliTts.externalFocus = true
                MiliTts.speak(app, who, clean) { finish(who, seq) }
            }
            else -> {
                armTotalWatchdog(who, seq, "system", "system")
                ensureSystemTts(app, who, seq, clean)
            }
        }
    }

    /** [who] 为 null 无条件停止（设置页试听/切换引擎），否则只停该持有者。 */
    @JvmStatic
    fun stop(who: Any?) {
        if (who != null && activeOwner !== who && !TtsAudioFocus.isHeldBy(who)) return
        stopInternal(notify = true)
    }

    @JvmStatic
    fun abandon(who: Any) {
        if (TtsAudioFocus.isHeldBy(who)) TtsAudioFocus.abandon(who)
    }

    private fun clearWatchdog() {
        val w = watchdog
        watchdog = null
        if (w != null) main.removeCallbacks(w)
    }

    /** 引擎初始化/合成/播放任一环失联时强制收尾；长文本按字数放宽超时避免误截断。 */
    private fun armTotalWatchdog(who: Any, seq: Int, label: String, engineKey: String, chars: Int = 0) {
        clearWatchdog()
        val timeout = if (engineKey == "mili") (45_000L + chars * 250L).coerceAtMost(1_800_000L) else 45_000L
        val w = Runnable {
            if (activeSeq != seq) return@Runnable
            ExternalLogger.log(TAG, "engine TIMEOUT $label seq=$seq timeout=$timeout", force = true)
            watchdog = null
            when (engineKey) {
                "mili" -> MiliTts.stop(who)
                "system" -> { try { sysTts?.stop() } catch (_: Throwable) {} }
            }
            finish(who, seq)
        }
        watchdog = w
        main.postDelayed(w, timeout)
    }

    private fun finish(who: Any, seq: Int) {
        if (activeSeq != seq || activeOwner !== who) return
        clearWatchdog()
        activeOwner = null
        activeSeq = -1
        val cb = activeDone
        activeDone = null
        MiliTts.externalFocus = false
        if (TtsAudioFocus.isHeldBy(who)) TtsAudioFocus.abandon(who)
        cb?.let { main.post(it) }
        ExternalLogger.log(TAG, "done seq=$seq", force = true)
    }

    private fun stopInternal(notify: Boolean) {
        clearWatchdog()
        val who = activeOwner
        val cb = activeDone
        activeOwner = null
        activeSeq = -1
        activeDone = null
        try { sysTts?.stop() } catch (_: Throwable) {}
        MiliTts.stop(null)
        MiliTts.externalFocus = false
        if (who != null && TtsAudioFocus.isHeldBy(who)) TtsAudioFocus.abandon(who)
        if (notify) cb?.let { main.post(it) }
    }

    private fun ensureSystemTts(app: Context, who: Any, seq: Int, text: String) {
        val existing = sysTts
        if (existing != null && !sysFailed) {
            try { existing.speak(text, TextToSpeech.QUEUE_FLUSH, null, "ai_speaker_$seq") }
            catch (e: Throwable) {
                ExternalLogger.log(TAG, "system speak FAILED: ${e.message}; fallback mili", force = true)
                fallbackToMili(app, who, seq, text)
            }
            return
        }
        if (sysFailed) {
            fallbackToMili(app, who, seq, text)
            return
        }
        try {
            sysTts = TextToSpeech(app) { status ->
                if (status != TextToSpeech.SUCCESS) {
                    sysFailed = true
                    ExternalLogger.log(TAG, "system TTS init status=$status; fallback mili", force = true)
                    main.post { if (activeSeq == seq) fallbackToMili(app, who, seq, text) }
                    return@TextToSpeech
                }
                val e = sysTts?.setLanguage(Locale.CHINESE) ?: TextToSpeech.ERROR
                if (e == TextToSpeech.LANG_MISSING_DATA || e == TextToSpeech.LANG_NOT_SUPPORTED) {
                    sysFailed = true
                    ExternalLogger.log(TAG, "system TTS no Chinese data ($e); fallback mili", force = true)
                    main.post { if (activeSeq == seq) fallbackToMili(app, who, seq, text) }
                    return@TextToSpeech
                }
                sysTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        val id = utteranceId?.substringAfterLast('_')?.toIntOrNull() ?: -1
                        main.post { finish(who, id) }
                    }
                    override fun onError(utteranceId: String?) {
                        val id = utteranceId?.substringAfterLast('_')?.toIntOrNull() ?: -1
                        main.post { finish(who, id) }
                    }
                })
                main.post {
                    if (activeSeq == seq) {
                        sysTts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "ai_speaker_$seq")
                    }
                }
            }
        } catch (e: Throwable) {
            sysFailed = true
            ExternalLogger.log(TAG, "system TTS create FAILED: ${e.message}; fallback mili", force = true)
            fallbackToMili(app, who, seq, text)
        }
    }

    private fun fallbackToMili(app: Context, who: Any, seq: Int, text: String) {
        if (activeSeq != seq || activeOwner !== who) return
        MiliTts.setEngine(app, MiliTts.ENGINE_MILI)
        armTotalWatchdog(who, seq, "mili", "mili", text.length)
        MiliTts.externalFocus = true
        MiliTts.speak(app, who, text) { finish(who, seq) }
    }
}
