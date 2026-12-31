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
 * v8.61: 移植自原项目 saurlax/a13n-go 的 VoiceSession.kt（实时音频采集/播放/AEC/状态机），
 * 并按 Lumetro 后端（DeepSeek HTTP）做等价适配：
 *   - 保留 AudioRecord(VOICE_COMMUNICATION, 20ms PCM16) + AcousticEchoCanceler
 *     + AudioTrack 低延迟播放队列 + Mic/Work 状态机；
 *   - 原项目把 PCM 经 LocalSocket 送 OpenAI Realtime WebSocket 并由服务端 VAD 打断；
 *     Lumetro 改为本地 VAD 检测开口 → 立即打断 TTS / 挂起当前任务 → 系统
 *     SpeechRecognizer 连续识别 → 文本直发 DeepSeek，实现「语音直接对话 +
 *     中途打断插话」，零额外 token 成本、不引入新的付费实时音频服务。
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
        private const val BARGE_COOLDOWN_MS = 2600L
        private const val SPEAK_GUARD_MS = 320L   // TTS 起始瞬态保护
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
    @Volatile private var bargeUntil = 0L
    @Volatile private var speakStartedAt = 0L
    private var vadStreak = 0
    private var recorder: AudioRecord? = null
    private var echo: AcousticEchoCanceler? = null
    private var player: AudioTrack? = null
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private val playback = LinkedBlockingQueue<ByteArray>()
    private val pendingBytes = AtomicInteger()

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
            recorder = rec
            if (AcousticEchoCanceler.isAvailable()) {
                echo = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
            }
            val track = buildPlayer()
            player = track
            thread(name = "VoiceLive playback") { play(track) }
            rec.startRecording()
            check(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            state = State.LISTENING
            thread(name = "VoiceLive microphone") { pump(rec) }
            initTts()
            ExternalLogger.log(TAG, "start ok rate=$INPUT_RATE aec=${echo != null}", force = true)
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

    private fun pump(rec: AudioRecord) {
        val pcm = ByteArray(INPUT_RATE / 50 * 2) // 20ms PCM16
        try {
            while (!closed) {
                val n = rec.read(pcm, 0, pcm.size)
                if (n <= 0 || closed) break
                if (micMuted || paused) {
                    vadStreak = 0
                    continue
                }
                val now = System.currentTimeMillis()
                if (now < bargeUntil) {
                    vadStreak = 0
                    continue
                }
                if (state == State.SPEAKING && now - speakStartedAt < SPEAK_GUARD_MS) {
                    vadStreak = 0
                    continue
                }
                val rms = rms(pcm, n)
                if (rms > VAD_RMS) {
                    vadStreak++
                    if (vadStreak >= VAD_FRAMES) {
                        vadStreak = 0
                        bargeUntil = now + BARGE_COOLDOWN_MS
                        main.post { onBargeIn() }
                    }
                } else {
                    vadStreak = 0
                }
            }
        } catch (e: Exception) {
            if (!closed) ExternalLogger.log(TAG, "mic ended: ${e.message}", force = true)
        } finally {
            playback.add(ByteArray(0))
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

    /** 用户开口插话：立即停止播报并启动连续语音识别，由调用方挂起/打断当前任务。 */
    private fun onBargeIn() {
        if (closed || micMuted || paused) return
        ExternalLogger.log(TAG, "barge-in detected state=$state", force = true)
        stopSpeaking()
        state = State.BARGE_IN
        onBargeIn()
        onPartial("🎧 听到你说话了，正在识别…")
        startRecognition()
    }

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
                            main.post { if (!closed && !recognizing) state = State.LISTENING }
                        }
                        override fun onError(utteranceId: String?) {
                            main.post { if (!closed && !recognizing) state = State.LISTENING }
                        }
                    })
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
        speakStartedAt = System.currentTimeMillis()
        state = State.SPEAKING
        engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "voice_live_${System.currentTimeMillis()}")
        ExternalLogger.log(TAG, "speak len=${clean.length}", force = true)
    }

    fun stopSpeaking() {
        if (TtsAudioFocus.isHeldBy(VoiceLiveSession)) TtsAudioFocus.abandon(VoiceLiveSession)
        try { tts?.stop() } catch (_: Throwable) {}
        playback.clear()
        pendingBytes.set(0)
        if (!closed && !recognizing) state = State.LISTENING
    }

    @SuppressLint("MissingPermission")
    private fun startRecognition() {
        if (closed) return
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
            ExternalLogger.log(TAG, "SpeechRecognizer unavailable", force = true)
            state = State.LISTENING
            return
        }
        try {
            stopRecognition()
            val sr = SpeechRecognizer.createSpeechRecognizer(ctx.applicationContext)
            recognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    recognizing = true
                    state = State.BARGE_IN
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
                    bargeUntil = System.currentTimeMillis() + BARGE_COOLDOWN_MS
                    if (text.isNotBlank()) {
                        ExternalLogger.log(TAG, "final text=${text.take(60)}", force = true)
                        state = State.THINKING
                        onFinalText(text)
                    } else {
                        state = State.LISTENING
                    }
                }
                override fun onError(error: Int) {
                    recognizing = false
                    state = State.LISTENING
                    ExternalLogger.log(TAG, "recognizer error=$error", force = true)
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            sr.startListening(intent)
        } catch (e: Exception) {
            recognizing = false
            ExternalLogger.log(TAG, "startRecognition FAILED: ${e.message}", force = true)
            state = State.LISTENING
        }
    }

    private fun stopRecognition() {
        try { recognizer?.stopListening() } catch (_: Throwable) {}
        try { recognizer?.cancel() } catch (_: Throwable) {}
        try { recognizer?.destroy() } catch (_: Throwable) {}
        recognizer = null
        recognizing = false
    }

    fun toggleMute() {
        if (closed) return
        micMuted = !micMuted
        if (micMuted) stopRecognition()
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
        if (value) stopSpeaking()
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
        try { echo?.release() } catch (_: Throwable) {}
        try { recorder?.stop() } catch (_: Throwable) {}
        try { recorder?.release() } catch (_: Throwable) {}
        recorder = null
        playback.add(ByteArray(0))
        try { tts?.shutdown() } catch (_: Throwable) {}
        tts = null
        ExternalLogger.log(TAG, "stopped", force = true)
        main.post { onStop() }
    }
}
