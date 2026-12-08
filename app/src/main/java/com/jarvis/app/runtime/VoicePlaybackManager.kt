package com.jarvis.app.runtime

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Shared TTS playback controller used by MainActivity, FloatingAssistantService, and device.media(action="speak").
 * Requests AudioAttributes.USAGE_ASSISTANT + CONTENT_TYPE_SPEECH and supports instant barge-in cancellation.
 */
object VoicePlaybackManager {
    private const val TAG = "JarvisVoicePlay"

    enum class PlayState {
        IDLE,
        LOADING,
        PLAYING,
        ERROR
    }

    internal data class PlaybackStatus(
        val state: PlayState = PlayState.IDLE,
        val messageId: String = "",
        val info: String = ""
    )

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val generation = AtomicLong(0L)
    private val statusRef = AtomicReference(PlaybackStatus())
    private var mediaPlayer: MediaPlayer? = null
    private var nativeTts: TextToSpeech? = null
    private var focusRequest: AudioFocusRequest? = null
    private var audioManagerRef: AudioManager? = null
    private var activeTempFile: File? = null
    private var activeListener: ((PlayState, String, String) -> Unit)? = null

    fun isSpeaking(): Boolean {
        val st = statusRef.get().state
        return st == PlayState.LOADING || st == PlayState.PLAYING
    }

    fun currentMessageId(): String = statusRef.get().messageId

    internal fun buildSpeechAudioAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

    fun speak(
        context: Context,
        text: String,
        messageId: String = "",
        voice: String? = null,
        rate: Double? = null,
        pitch: Int? = null,
        onStateChange: ((state: PlayState, messageId: String, info: String) -> Unit)? = null
    ) {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) {
            onStateChange?.invoke(PlayState.ERROR, messageId, "播报文本不能为空")
            return
        }
        val appCtx = context.applicationContext
        val gen: Long
        synchronized(lock) {
            gen = generation.incrementAndGet()
            releaseResourcesLocked()
            activeListener = onStateChange
            updateStatusLocked(PlayState.LOADING, messageId, "正在合成语音…")
        }

        Thread {
            try {
                val res = DaemonClient.synthesizeSpeech(
                    context = appCtx,
                    text = cleanText.take(1200),
                    voice = voice,
                    rate = rate,
                    pitch = pitch
                )
                if (generation.get() != gen) return@Thread

                if (!res.ok) {
                    finishWithError(gen, messageId, res.error.ifBlank { "语音合成失败" })
                    return@Thread
                }
                if (res.useNativeTts) {
                    playWithSystemTts(appCtx, gen, messageId, res.text.ifBlank { cleanText })
                    return@Thread
                }
                if (res.audioBytes.size < 32) {
                    finishWithError(gen, messageId, "合成音频为空")
                    return@Thread
                }
                playAudioBytes(appCtx, gen, messageId, res.audioBytes, res.provider)
            } catch (t: Throwable) {
                if (generation.get() == gen) {
                    finishWithError(gen, messageId, t.message ?: t.javaClass.simpleName)
                }
            }
        }.apply {
            name = "JarvisVoiceSpeak"
            isDaemon = true
            start()
        }
    }

    fun stop() {
        val listener: ((PlayState, String, String) -> Unit)?
        val msgId: String
        synchronized(lock) {
            generation.incrementAndGet()
            msgId = statusRef.get().messageId
            listener = activeListener
            releaseResourcesLocked()
            statusRef.set(PlaybackStatus(PlayState.IDLE, "", ""))
            activeListener = null
        }
        if (listener != null) {
            mainHandler.post { listener(PlayState.IDLE, msgId, "") }
        }
    }

    private fun playAudioBytes(
        context: Context,
        gen: Long,
        messageId: String,
        audioBytes: ByteArray,
        provider: String
    ) {
        val tmpFile = File(context.cacheDir, "jarvis_tts_${gen}.mp3")
        tmpFile.writeBytes(audioBytes)
        val attrs = buildSpeechAudioAttributes()
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

        synchronized(lock) {
            if (generation.get() != gen) {
                runCatching { tmpFile.delete() }
                return
            }
            activeTempFile = tmpFile
            audioManagerRef = am
            if (am != null) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attrs)
                    .setOnAudioFocusChangeListener { change ->
                        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                            stop()
                        }
                    }
                    .build()
                focusRequest = req
                am.requestAudioFocus(req)
            }

            val player = MediaPlayer().apply {
                setAudioAttributes(attrs)
                setDataSource(tmpFile.absolutePath)
                setOnCompletionListener {
                    synchronized(lock) {
                        if (generation.get() == gen) {
                            val cb = activeListener
                            releaseResourcesLocked()
                            statusRef.set(PlaybackStatus(PlayState.IDLE, "", ""))
                            activeListener = null
                            if (cb != null) mainHandler.post { cb(PlayState.IDLE, messageId, "") }
                        }
                    }
                }
                setOnErrorListener { _, what, extra ->
                    Log.w(TAG, "MediaPlayer error what=$what extra=$extra")
                    finishWithError(gen, messageId, "音频播放异常 ($what/$extra)")
                    true
                }
                prepare()
                start()
            }
            mediaPlayer = player
            updateStatusLocked(PlayState.PLAYING, messageId, provider)
            Log.i(TAG, "Playing TTS provider=$provider bytes=${audioBytes.size}")
        }
    }

    private fun playWithSystemTts(context: Context, gen: Long, messageId: String, text: String) {
        if (!VoiceRecorderEngine.isSystemTtsAvailable(context)) {
            finishWithError(gen, messageId, "当前设备未安装系统 TTS 引擎，请切换为 Edge 神经语音。")
            return
        }
        mainHandler.post {
            synchronized(lock) {
                if (generation.get() != gen) return@post
                var ttsRef: TextToSpeech? = null
                ttsRef = TextToSpeech(context) { status ->
                    if (generation.get() != gen || status != TextToSpeech.SUCCESS) {
                        runCatching { ttsRef?.shutdown() }
                        if (generation.get() == gen && status != TextToSpeech.SUCCESS) {
                            finishWithError(gen, messageId, "系统 TTS 初始化失败 ($status)")
                        }
                        return@TextToSpeech
                    }
                    val engine = ttsRef ?: return@TextToSpeech
                    engine.setAudioAttributes(buildSpeechAudioAttributes())
                    engine.language = Locale.SIMPLIFIED_CHINESE
                    engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            synchronized(lock) {
                                if (generation.get() == gen) {
                                    updateStatusLocked(PlayState.PLAYING, messageId, "system")
                                }
                            }
                        }

                        override fun onDone(utteranceId: String?) {
                            synchronized(lock) {
                                if (generation.get() == gen) {
                                    val cb = activeListener
                                    releaseResourcesLocked()
                                    statusRef.set(PlaybackStatus(PlayState.IDLE, "", ""))
                                    activeListener = null
                                    if (cb != null) mainHandler.post { cb(PlayState.IDLE, messageId, "") }
                                }
                            }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            finishWithError(gen, messageId, "系统 TTS 播放出错")
                        }
                    })
                    engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis-$gen")
                }
                nativeTts = ttsRef
            }
        }
    }

    private fun finishWithError(gen: Long, messageId: String, reason: String) {
        val listener: ((PlayState, String, String) -> Unit)?
        synchronized(lock) {
            if (generation.get() != gen) return
            listener = activeListener
            releaseResourcesLocked()
            statusRef.set(PlaybackStatus(PlayState.ERROR, "", reason))
            activeListener = null
        }
        Log.w(TAG, "TTS error: $reason")
        if (listener != null) {
            mainHandler.post { listener(PlayState.ERROR, messageId, reason) }
        }
    }

    private fun updateStatusLocked(state: PlayState, messageId: String, info: String) {
        statusRef.set(PlaybackStatus(state, messageId, info))
        val cb = activeListener ?: return
        mainHandler.post { cb(state, messageId, info) }
    }

    private fun releaseResourcesLocked() {
        runCatching {
            mediaPlayer?.let { mp ->
                if (mp.isPlaying) mp.stop()
                mp.reset()
                mp.release()
            }
        }
        mediaPlayer = null

        runCatching {
            nativeTts?.stop()
            nativeTts?.shutdown()
        }
        nativeTts = null

        runCatching {
            val req = focusRequest
            val am = audioManagerRef
            if (req != null && am != null) {
                am.abandonAudioFocusRequest(req)
            }
        }
        focusRequest = null

        runCatching { activeTempFile?.delete() }
        activeTempFile = null
    }
}
