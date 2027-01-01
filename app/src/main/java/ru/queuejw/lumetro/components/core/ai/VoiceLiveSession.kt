package ru.queuejw.lumetro.components.core.ai

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import ru.queuejw.lumetro.ai.TtsAudioFocus
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * v8.62: 移植自原项目 saurlax/a13n-go 的 VoiceSession.kt（VOICE_COMMUNICATION +
 * AcousticEchoCanceler + AudioTrack 定长 PCM 队列 + Mic/Work 状态机），
 * 并按 Lumetro 后端（DeepSeek HTTP 文本接口）做等价适配：
 *
 * v8.61 的缺陷（反馈包 FILE_1798730449103 实证：0 条 VoiceLive 运行日志、
 * 且 AudioRecord 常开 VAD 与 SpeechRecognizer 抢同一麦克风）：
 *   1. AudioRecord 全时域跑 VAD，环境声/外放串音会误触发 pauseToAsk()；
 *   2. AudioRecord 与 SpeechRecognizer 同时占麦，vivo/Android 16 上易一路失败；
 *   3. VoiceLiveService.speak() 无调用方，AI 回复不朗读，不是「语音直接对话」。
 *
 * v8.62 改为双阶段单麦架构：
 *   - LISTENING/THINKING：只开 SpeechRecognizer 连续识别循环（人类语音才触发，
 *     识别到 final 文本才提交/打断，杜绝环境噪声误判）；
 *   - SPEAKING：先停识别，再开 AudioRecord + AEC 仅做 barge-in VAD，
 *     用户开口立刻停播报并切回识别，实现零延迟「插话打断」；
 *   - 任务回复文本由 VoiceLiveService 的 localReplyListener 交给 speak() 朗读，
 *     形成「说话 → 执行 → 朗读 → 插话 → 再说话」完整语音闭环。
 * 纯本地开销；不触碰 system 前缀 / 五符号 / HTML / 缓存红线。
 */
class VoiceLiveSession(
    private val ctx: Context,
    private val onState: (State) -> Unit,
    private val onPartial: (String) -> Unit,
    private val onFinalText: (String) -> Unit,
    private val onBargeIn: () -> Unit,
    private val onStop: () -> Unit,
) {
    enum class State { CONNECTING, LISTENING, BARGE_IN, THINKING, SPEAKING, MUTED, PAUSED }

    companion object {
        private const val TAG = "VoiceLive"
        private const val INPUT_RATE = 16000
        private const val VAD_RMS = 520.0
        private const val VAD_FRAMES = 3          // 3 × 20ms = 60ms 连续能量
        private const val SPEAK_GUARD_MS = 320L   // TTS 起始瞬态保护
        private const val RETRY_SHORT_MS = 250L
        private const val RETRY_LONG_MS = 900L
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var closed = false
    @Volatile private var micMuted = false
    @Volatile private var paused = false
    @Volatile private var state = State.CONNECTING
        set(value) {
            if (field != value) {
                field = value
                main.post { if (!closed) onState(value) }
            }
        }
    @Volatile private var recognizing = false
    @Volatile private var speakStartedAt = 0L
    private var vadStreak = 0
    private var bargeRecorder: AudioRecord? = null
    private var echo: AcousticEchoCanceler? = null
    private var player: AudioTrack? = null
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private var consecutiveErrors = 0
    /** v8.63: 离线引擎不可用时自动回退在线识别，避免 vivo 等 ROM 直接 error=2/13 死循环。 */
    private var preferOffline = true
    private val playback = LinkedBlockingQueue<ByteArray>()
    private val pendingBytes = AtomicInteger()
    private val retryListen = Runnable { startListeningLoop() }

    val isActive get() = !closed
    val currentState get() = state

    fun start() {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ExternalLogger.log(TAG, "RECORD_AUDIO denied", force = true)
            closed = true
            main.post { onStop() }
            return
        }
        main.post { startInternal() }
    }

    @SuppressLint("MissingPermission")
    private fun startInternal() {
        if (closed) return
        try {
            val track = buildPlayer()
            player = track
            thread(name = "VoiceLive playback") { play(track) }
            initTts()
            state = State.LISTENING
            ExternalLogger.log(TAG, "start ok rate=$INPUT_RATE mode=recognizer-loop", force = true)
            startListeningLoop()
        } catch (e: Exception) {
            ExternalLogger.log(TAG, "start FAILED: ${e.message}", force = true)
            stop()
        }
    }

    private fun format(rate: Int, channels: Int) = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(channels).build()

    private fun buildPlayer(): AudioTrack = AudioTrack.Builder()
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        )
        .setAudioFormat(format(INPUT_RATE, AudioFormat.CHANNEL_OUT_MONO))
        .apply {
            if (Build.VERSION.SDK_INT >= 31) {
                val minimum = AudioTrack.getMinBufferSize(
                    INPUT_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                setBufferSizeInBytes(maxOf(minimum, INPUT_RATE * 2 / 5))
            }
        }
        .build().apply {
            if (Build.VERSION.SDK_INT >= 31) {
                setStartThresholdInFrames(minOf(bufferSizeInFrames, INPUT_RATE * 80 / 1000))
            }
        }

    /** 与 a13n-go 一致的定长 PCM 播放队列，供未来直连实时音频流使用。 */
    fun feedPcm(pcm: ByteArray) {
        if (closed || pcm.isEmpty()) return
        if (pendingBytes.addAndGet(pcm.size) > INPUT_RATE * 2 * 30) {
            ExternalLogger.log(TAG, "playback backlog exceeded 30s", force = true)
            return
        }
        playback.add(pcm)
    }

    private fun play(track: AudioTrack) {
        try {
            track.play()
            while (!closed) {
                val pcm = playback.take()
                if (pcm.isEmpty() || closed) return
                if (!micMuted) {
                    val written = track.write(pcm, 0, pcm.size)
                    if (written != pcm.size) {
                        ExternalLogger.log(TAG, "playback wrote $written of ${pcm.size}", force = true)
                    }
                }
                pendingBytes.addAndGet(-pcm.size)
            }
        } finally {
            player = null
            track.release()
        }
    }

    // ============ 阶段一：LISTENING / THINKING，系统识别连续听 ============

    @SuppressLint("MissingPermission")
    private fun startListeningLoop() {
        if (closed || recognizing || micMuted || paused || state == State.SPEAKING) return
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
            ExternalLogger.log(TAG, "SpeechRecognizer unavailable", force = true)
            return
        }
        try {
            stopRecognition()
            val sr = SpeechRecognizer.createSpeechRecognizer(ctx.applicationContext)
            recognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    recognizing = true
                    consecutiveErrors = 0
                    if (state == State.LISTENING || state == State.BARGE_IN) state = State.LISTENING
                    ExternalLogger.log(TAG, "recognizer ready", force = true)
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {
                    val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty()
                    if (text.isNotBlank()) onPartial(text)
                }
                override fun onResults(results: Bundle?) {
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty()
                    recognizing = false
                    consecutiveErrors = 0
                    preferOffline = true
                    if (text.isNotBlank()) {
                        ExternalLogger.log(TAG, "final len=${text.length} q=${text.take(50)}", force = true)
                        state = State.THINKING
                        onFinalText(text)
                    } else {
                        state = State.LISTENING
                        main.postDelayed(retryListen, RETRY_SHORT_MS)
                    }
                }
                override fun onError(error: Int) {
                    recognizing = false
                    consecutiveErrors++
                    state = State.LISTENING
                    ExternalLogger.log(TAG, "recognizer error=$error streak=$consecutiveErrors preferOffline=$preferOffline", force = true)
                    if (preferOffline && (error == SpeechRecognizer.ERROR_NETWORK ||
                        error == SpeechRecognizer.ERROR_SERVER ||
                        error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
                    ) {
                        preferOffline = false
                        ExternalLogger.log(TAG, "offline -> online fallback err=$error", force = true)
                    }
                    val wait = if (error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                    ) RETRY_SHORT_MS else RETRY_LONG_MS
                    main.postDelayed(retryListen, if (consecutiveErrors >= 6) 2000L else wait)
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, preferOffline)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            ExternalLogger.log(TAG, "startListeningLoop preferOffline=$preferOffline", force = true)
            sr.startListening(intent)
        } catch (e: Exception) {
            recognizing = false
            ExternalLogger.log(TAG, "startListeningLoop FAILED: ${e.message}", force = true)
            main.postDelayed(retryListen, RETRY_LONG_MS)
        }
    }

    private fun stopRecognition() {
        main.removeCallbacks(retryListen)
        try { recognizer?.stopListening() } catch (_: Throwable) {}
        try { recognizer?.cancel() } catch (_: Throwable) {}
        try { recognizer?.destroy() } catch (_: Throwable) {}
        recognizer = null
        recognizing = false
    }

    // ============ 阶段二：SPEAKING，仅播报期间开 AudioRecord + AEC 做插话 VAD ============

    @SuppressLint("MissingPermission")
    private fun startBargeDetector() {
        stopBargeDetector()
        try {
            val rec = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(format(INPUT_RATE, AudioFormat.CHANNEL_IN_MONO))
                .setBufferSizeInBytes(
                    maxOf(
                        INPUT_RATE / 5,
                        AudioRecord.getMinBufferSize(
                            INPUT_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                        )
                    )
                ).build()
            bargeRecorder = rec
            if (AcousticEchoCanceler.isAvailable()) {
                echo = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
            }
            rec.startRecording()
            check(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            vadStreak = 0
            thread(name = "VoiceLive barge VAD") { pump(rec) }
        } catch (e: Exception) {
            ExternalLogger.log(TAG, "barge detector FAILED: ${e.message}", force = true)
            stopBargeDetector()
        }
    }

    private fun stopBargeDetector() {
        val rec = bargeRecorder
        bargeRecorder = null
        try { echo?.release() } catch (_: Throwable) {}
        echo = null
        try { rec?.stop() } catch (_: Throwable) {}
        try { rec?.release() } catch (_: Throwable) {}
        vadStreak = 0
    }

    private fun pump(rec: AudioRecord) {
        val pcm = ByteArray(INPUT_RATE / 50 * 2) // 20ms PCM16
        try {
            while (!closed && bargeRecorder === rec && state == State.SPEAKING) {
                val n = rec.read(pcm, 0, pcm.size)
                if (n <= 0) break
                if (micMuted || paused) {
                    vadStreak = 0
                    continue
                }
                if (System.currentTimeMillis() - speakStartedAt < SPEAK_GUARD_MS) {
                    vadStreak = 0
                    continue
                }
                if (rms(pcm, n) > VAD_RMS) {
                    vadStreak++
                    if (vadStreak >= VAD_FRAMES) {
                        vadStreak = 0
                        main.post { onBargeIn() }
                        return
                    }
                } else {
                    vadStreak = 0
                }
            }
        } catch (e: Exception) {
            if (!closed) ExternalLogger.log(TAG, "barge VAD ended: ${e.message}", force = true)
        }
    }

    private fun rms(data: ByteArray, len: Int): Double {
        var sum = 0.0
        var i = 0
        while (i + 1 < len) {
            val s = ((data[i + 1].toInt() shl 8) or (data[i].toInt() and 0xFF)).toShort().toInt()
            sum += s.toDouble() * s
            i += 2
        }
        return if (i > 0) sqrt(sum / (i / 2)) else 0.0
    }

    /** 用户开口插话：停播报 + 通知宿主挂起当前任务 + 立刻回到语音识别。 */
    private fun onBargeIn() {
        if (closed || micMuted || paused) return
        ExternalLogger.log(TAG, "barge-in detected state=$state", force = true)
        stopSpeaking()
        state = State.BARGE_IN
        onBargeIn()
        onPartial("🎧 听到你说话了，正在识别…")
        startListeningLoop()
    }

    // ============ TTS 播报 ============

    private fun initTts() {
        if (tts != null) return
        try {
            tts = TextToSpeech(ctx.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.setLanguage(Locale.CHINESE)
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            main.post { if (!closed) state = State.SPEAKING }
                        }
                        override fun onDone(utteranceId: String?) {
                            main.post {
                                if (!closed) {
                                    stopBargeDetector()
                                    if (TtsAudioFocus.isHeldBy(VoiceLiveSession)) {
                                        TtsAudioFocus.abandon(VoiceLiveSession)
                                    }
                                    state = State.LISTENING
                                    startListeningLoop()
                                }
                            }
                        }
                        override fun onError(utteranceId: String?) {
                            main.post {
                                if (!closed) {
                                    stopBargeDetector()
                                    if (TtsAudioFocus.isHeldBy(VoiceLiveSession)) {
                                        TtsAudioFocus.abandon(VoiceLiveSession)
                                    }
                                    state = State.LISTENING
                                    startListeningLoop()
                                }
                            }
                        }
                    })
                } else {
                    ExternalLogger.log(TAG, "TTS init failed status=$status", force = true)
                }
            }
        } catch (e: Exception) {
            ExternalLogger.log(TAG, "TTS init FAILED: ${e.message}", force = true)
        }
    }

    /** 语音播报询问/回复；用户开口立即打断。 */
    fun speak(text: String) {
        val clean = text.trim()
        if (closed || clean.isEmpty()) return
        initTts()
        val engine = tts ?: return
        if (!TtsAudioFocus.request(ctx, VoiceLiveSession) { stopSpeaking() }) return
        stopRecognition()
        speakStartedAt = System.currentTimeMillis()
        state = State.SPEAKING
        startBargeDetector()
        engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "voice_live_${System.currentTimeMillis()}")
        ExternalLogger.log(TAG, "speak len=${clean.length}", force = true)
    }

    fun stopSpeaking() {
        stopBargeDetector()
        if (TtsAudioFocus.isHeldBy(VoiceLiveSession)) TtsAudioFocus.abandon(VoiceLiveSession)
        try { tts?.stop() } catch (_: Throwable) {}
        playback.clear()
        pendingBytes.set(0)
        if (!closed && !recognizing) state = State.LISTENING
    }

    fun toggleMute() {
        if (closed) return
        micMuted = !micMuted
        if (micMuted) {
            stopRecognition()
            stopBargeDetector()
        } else startListeningLoop()
        state = when {
            paused -> State.PAUSED
            micMuted -> State.MUTED
            recognizing -> State.BARGE_IN
            else -> State.LISTENING
        }
        ExternalLogger.log(TAG, "muted=$micMuted", force = true)
    }

    fun setPaused(value: Boolean) {
        if (closed) return
        paused = value
        if (value) {
            stopSpeaking()
            stopRecognition()
        } else startListeningLoop()
        state = when {
            paused -> State.PAUSED
            micMuted -> State.MUTED
            recognizing -> State.BARGE_IN
            else -> State.LISTENING
        }
        ExternalLogger.log(TAG, "paused=$paused", force = true)
    }

    fun stop() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        stopRecognition()
        stopSpeaking()
        playback.add(ByteArray(0))
        try { tts?.shutdown() } catch (_: Throwable) {}
        tts = null
        ExternalLogger.log(TAG, "stopped", force = true)
        main.post { onStop() }
    }
}
