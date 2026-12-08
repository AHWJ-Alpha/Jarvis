package com.jarvis.app.runtime

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

/**
 * Pure Android AudioRecord capture engine (16 kHz, mono, PCM 16-bit -> WAV).
 * Works on China ROMs even when GMS/Xiaomi RecognitionService is missing or disabled.
 */
class VoiceRecorderEngine {
    interface Listener {
        fun onStarted()
        fun onLevel(level: Float, durationMs: Long)
        fun onFinished(wavBytes: ByteArray, durationMs: Long)
        fun onCancelled()
        fun onBackgroundSilenced() {}
        fun onError(message: String)
    }

    internal enum class VadDecision {
        CONTINUE,
        STOP_AFTER_SPEECH,
        STOP_NO_SPEECH_TIMEOUT,
        STOP_MAX_DURATION
    }

    internal class SilenceVadTracker(
        private val speechThreshold: Float = 0.032f,
        private val silenceTimeoutMs: Long = 1400L,
        private val minSpeechMs: Long = 180L,
        private val noSpeechTimeoutMs: Long = 12_000L,
        private val maxDurationMs: Long = 60_000L,
        private val calibrationMs: Long = 200L,
        private val adaptiveFloor: Boolean = true
    ) {
        private var startMs: Long = -1L
        private var speechDetected = false
        private var firstSpeechMs: Long = 0L
        private var lastSpeechMs: Long = 0L
        private var floorSum: Double = 0.0
        private var floorSamples: Int = 0

        internal fun currentThreshold(): Float {
            if (!adaptiveFloor || floorSamples <= 0) return speechThreshold
            val ambientFloor = (floorSum / floorSamples).toFloat()
            return maxOf(speechThreshold, ambientFloor * 2.2f + 0.015f).coerceAtMost(0.22f)
        }

        fun update(nowMs: Long, level: Float): VadDecision {
            if (startMs < 0L) startMs = nowMs
            val elapsed = nowMs - startMs
            if (elapsed >= maxDurationMs) return VadDecision.STOP_MAX_DURATION

            val calibrating = adaptiveFloor && !speechDetected && calibrationMs > 0L && elapsed <= calibrationMs
            if (calibrating) {
                val burstThreshold = maxOf(speechThreshold * 3.5f, 0.12f)
                if (level >= burstThreshold) {
                    speechDetected = true
                    firstSpeechMs = nowMs
                    lastSpeechMs = nowMs
                    return VadDecision.CONTINUE
                }
                floorSum += level.coerceIn(0f, 0.25f)
                floorSamples++
                return VadDecision.CONTINUE
            }

            val threshold = currentThreshold()
            if (level >= threshold) {
                if (!speechDetected) {
                    speechDetected = true
                    firstSpeechMs = nowMs
                }
                lastSpeechMs = nowMs
                return VadDecision.CONTINUE
            }

            if (speechDetected) {
                val spokeDuration = lastSpeechMs - firstSpeechMs
                val silenceDuration = nowMs - lastSpeechMs
                if (spokeDuration >= minSpeechMs && silenceDuration >= silenceTimeoutMs) {
                    return VadDecision.STOP_AFTER_SPEECH
                }
            } else if (elapsed >= noSpeechTimeoutMs) {
                return VadDecision.STOP_NO_SPEECH_TIMEOUT
            }
            return VadDecision.CONTINUE
        }

        fun hasHeardSpeech(): Boolean = speechDetected
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val recording = AtomicBoolean(false)
    private val finishRequested = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    private val workerRef = AtomicReference<Thread?>(null)

    fun isRecording(): Boolean = recording.get()

    @SuppressLint("MissingPermission")
    fun start(
        context: Context,
        autoVadStop: Boolean = true,
        listener: Listener
    ): Boolean {
        val appCtx = context.applicationContext
        if (!hasRecordPermission(appCtx)) {
            mainHandler.post { listener.onError("未授予麦克风权限（RECORD_AUDIO），请先授权。") }
            return false
        }
        if (!recording.compareAndSet(false, true)) {
            return false
        }
        finishRequested.set(false)
        cancelRequested.set(false)

        val worker = Thread {
            var recorder: AudioRecord? = null
            var notifiedSilence = false
            val pcmOut = ByteArrayOutputStream(32_000)
            val startElapsed = SystemClock.elapsedRealtime()
            val vad = SilenceVadTracker()
            try {
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuf <= 0) {
                    recording.set(false)
                    mainHandler.post { listener.onError("无法初始化音频采样参数。") }
                    return@Thread
                }
                val bufferBytes = maxOf(minBuf * 2, FRAME_SAMPLES * 2)
                recorder = createAudioRecord(bufferBytes)
                if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
                    runCatching { recorder?.release() }
                    recording.set(false)
                    mainHandler.post { listener.onError("麦克风初始化失败，可能正被其他通话占用。") }
                    return@Thread
                }

                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    runCatching { recorder.release() }
                    recording.set(false)
                    mainHandler.post { listener.onError("系统拒绝开启麦克风录音。") }
                    return@Thread
                }

                runCatching { HapticScheduler.playUi(appCtx, "click") }
                mainHandler.post { listener.onStarted() }

                val shortBuf = ShortArray(FRAME_SAMPLES)
                val byteBuf = ByteArray(FRAME_SAMPLES * 2)
                var lastUiPost = 0L
                var smoothedLevel = 0f
                var zeroRunStartMs = -1L

                while (recording.get() && !finishRequested.get() && !cancelRequested.get()) {
                    val readCount = recorder.read(shortBuf, 0, shortBuf.size)
                    if (readCount <= 0) {
                        if (readCount < 0) break
                        continue
                    }

                    var allZero = true
                    for (i in 0 until readCount) {
                        val s = shortBuf[i].toInt()
                        if (s != 0) allZero = false
                        byteBuf[i * 2] = (s and 0xFF).toByte()
                        byteBuf[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
                    }
                    pcmOut.write(byteBuf, 0, readCount * 2)

                    val now = SystemClock.elapsedRealtime()
                    val elapsed = now - startElapsed

                    if (elapsed > 250L && allZero) {
                        if (zeroRunStartMs < 0L) zeroRunStartMs = now
                        if (!notifiedSilence && (now - zeroRunStartMs) >= 650L) {
                            notifiedSilence = true
                            mainHandler.post { listener.onBackgroundSilenced() }
                        }
                    } else {
                        zeroRunStartMs = -1L
                    }

                    val rms = computeNormalizedRms(shortBuf, readCount)
                    smoothedLevel = smoothedLevel * 0.55f + rms * 0.45f

                    if (now - lastUiPost >= 75L) {
                        lastUiPost = now
                        val lv = smoothedLevel.coerceIn(0f, 1f)
                        mainHandler.post { listener.onLevel(lv, elapsed) }
                    }

                    if (autoVadStop) {
                        when (vad.update(now, rms)) {
                            VadDecision.CONTINUE -> Unit
                            VadDecision.STOP_AFTER_SPEECH,
                            VadDecision.STOP_MAX_DURATION -> {
                                finishRequested.set(true)
                            }
                            VadDecision.STOP_NO_SPEECH_TIMEOUT -> {
                                finishRequested.set(true)
                            }
                        }
                    } else if (elapsed >= 60_000L) {
                        finishRequested.set(true)
                    }
                }

                runCatching { recorder.stop() }
                val totalDuration = (SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(0L)
                val cancelled = cancelRequested.get()
                val pcmBytes = pcmOut.toByteArray()

                recording.set(false)
                if (cancelled) {
                    mainHandler.post { listener.onCancelled() }
                } else if (pcmBytes.size < 3200) {
                    mainHandler.post { listener.onError("录音时间太短，请按住或说话至少半秒再结束。") }
                } else {
                    val wavBytes = buildWavBytes(pcmBytes, SAMPLE_RATE, 1)
                    runCatching { HapticScheduler.playUi(appCtx, "confirm") }
                    mainHandler.post { listener.onFinished(wavBytes, totalDuration) }
                }
            } catch (t: Throwable) {
                recording.set(false)
                if (cancelRequested.get()) {
                    mainHandler.post { listener.onCancelled() }
                } else {
                    mainHandler.post { listener.onError("录音失败：${t.message ?: t.javaClass.simpleName}") }
                }
            } finally {
                runCatching { recorder?.release() }
                recording.set(false)
                workerRef.compareAndSet(Thread.currentThread(), null)
            }
        }.apply {
            name = "JarvisVoiceRecorder"
            isDaemon = true
        }
        workerRef.set(worker)
        worker.start()
        return true
    }

    fun stopAndFinish() {
        if (!recording.get()) return
        finishRequested.set(true)
    }

    fun cancel() {
        cancelRequested.set(true)
        recording.set(false)
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(bufferBytes: Int): AudioRecord? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (src in sources) {
            val rec = runCatching {
                AudioRecord(
                    src,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes
                )
            }.getOrNull()
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                return rec
            }
            runCatching { rec?.release() }
        }
        return null
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val FRAME_SAMPLES = 1024

        fun hasRecordPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

        fun isSystemSttAvailable(context: Context): Boolean = runCatching {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            SpeechRecognizer.isRecognitionAvailable(context) ||
                intent.resolveActivity(context.packageManager) != null
        }.getOrDefault(false)

        fun isSystemTtsAvailable(context: Context): Boolean = runCatching {
            val intent = Intent("android.intent.action.TTS_SERVICE")
            val list = context.packageManager.queryIntentServices(intent, 0)
            list.isNotEmpty()
        }.getOrDefault(false)

        internal fun computeNormalizedRms(samples: ShortArray, count: Int): Float {
            if (count <= 0 || samples.isEmpty()) return 0f
            val n = minOf(count, samples.size)
            var sumSq = 0.0
            for (i in 0 until n) {
                val v = samples[i].toDouble() / 32768.0
                sumSq += v * v
            }
            val rms = sqrt(sumSq / n)
            // Boost speech dynamic range naturally into 0..1 without clipping quiet speech.
            return (rms * 4.2).toFloat().coerceIn(0f, 1f)
        }

        internal fun buildWavBytes(
            pcm16Le: ByteArray,
            sampleRate: Int = SAMPLE_RATE,
            channels: Int = 1
        ): ByteArray {
            val bitsPerSample = 16
            val byteRate = sampleRate * channels * (bitsPerSample / 8)
            val blockAlign = channels * (bitsPerSample / 8)
            val dataSize = pcm16Le.size
            val chunkSize = 36 + dataSize
            val out = ByteArray(44 + dataSize)

            // "RIFF"
            out[0] = 'R'.code.toByte(); out[1] = 'I'.code.toByte(); out[2] = 'F'.code.toByte(); out[3] = 'F'.code.toByte()
            writeIntLe(out, 4, chunkSize)
            // "WAVEfmt "
            out[8] = 'W'.code.toByte(); out[9] = 'A'.code.toByte(); out[10] = 'V'.code.toByte(); out[11] = 'E'.code.toByte()
            out[12] = 'f'.code.toByte(); out[13] = 'm'.code.toByte(); out[14] = 't'.code.toByte(); out[15] = ' '.code.toByte()
            writeIntLe(out, 16, 16) // PCM subchunk size
            writeShortLe(out, 20, 1) // AudioFormat = 1 (PCM)
            writeShortLe(out, 22, channels)
            writeIntLe(out, 24, sampleRate)
            writeIntLe(out, 28, byteRate)
            writeShortLe(out, 32, blockAlign)
            writeShortLe(out, 34, bitsPerSample)
            // "data"
            out[36] = 'd'.code.toByte(); out[37] = 'a'.code.toByte(); out[38] = 't'.code.toByte(); out[39] = 'a'.code.toByte()
            writeIntLe(out, 40, dataSize)
            System.arraycopy(pcm16Le, 0, out, 44, dataSize)
            return out
        }

        private fun writeIntLe(buf: ByteArray, offset: Int, value: Int) {
            buf[offset] = (value and 0xFF).toByte()
            buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
            buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
            buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
        }

        private fun writeShortLe(buf: ByteArray, offset: Int, value: Int) {
            buf[offset] = (value and 0xFF).toByte()
            buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        }
    }
}
