package com.jarvis.app.runtime

import com.jarvis.ui.theme.ThemeModeOverride
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VoiceEngineTest {
    @Test
    fun buildWavBytesWritesValid44BytePcmHeader() {
        val pcm = ByteArray(320) { (it % 127).toByte() }
        val wav = VoiceRecorderEngine.buildWavBytes(pcm, sampleRate = 16_000, channels = 1)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))

        val bb = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + pcm.size, bb.getInt(4))
        assertEquals(16, bb.getInt(16))
        assertEquals(1.toShort(), bb.getShort(20))
        assertEquals(1.toShort(), bb.getShort(22))
        assertEquals(16_000, bb.getInt(24))
        assertEquals(32_000, bb.getInt(28))
        assertEquals(16.toShort(), bb.getShort(34))
        assertEquals(pcm.size, bb.getInt(40))
    }

    @Test
    fun computeNormalizedRmsScalesSilentAndLoudSignals() {
        val silent = ShortArray(256)
        assertEquals(0f, VoiceRecorderEngine.computeNormalizedRms(silent, silent.size), 0.0001f)

        val quiet = ShortArray(256) { 600 }
        val quietRms = VoiceRecorderEngine.computeNormalizedRms(quiet, quiet.size)
        assertTrue("quiet rms=$quietRms", quietRms in 0.05f..0.2f)

        val fullScale = ShortArray(256) { Short.MAX_VALUE }
        val loudRms = VoiceRecorderEngine.computeNormalizedRms(fullScale, fullScale.size)
        assertTrue("loud rms=$loudRms should clamp to <= 1.0", loudRms in 0.99f..1.0f)
    }

    @Test
    fun silenceVadWaitsForSpeechThenStopsAfterSilenceOrMaxCap() {
        val vad = VoiceRecorderEngine.SilenceVadTracker(
            speechThreshold = 0.05f,
            silenceTimeoutMs = 1500L,
            minSpeechMs = 300L,
            noSpeechTimeoutMs = 10_000L,
            maxDurationMs = 30_000L
        )
        // Before user starts speaking: stays active up to noSpeechTimeoutMs
        assertEquals(VoiceRecorderEngine.VadDecision.CONTINUE, vad.update(0L, 0.01f))
        assertEquals(VoiceRecorderEngine.VadDecision.CONTINUE, vad.update(2000L, 0.01f))
        assertFalse(vad.hasHeardSpeech())

        // User speaks for 600ms
        assertEquals(VoiceRecorderEngine.VadDecision.CONTINUE, vad.update(2200L, 0.25f))
        assertEquals(VoiceRecorderEngine.VadDecision.CONTINUE, vad.update(2800L, 0.30f))
        assertTrue(vad.hasHeardSpeech())

        // Silence shorter than 1500ms does not stop
        assertEquals(VoiceRecorderEngine.VadDecision.CONTINUE, vad.update(4000L, 0.01f))
        // Silence >= 1500ms stops cleanly
        assertEquals(VoiceRecorderEngine.VadDecision.STOP_AFTER_SPEECH, vad.update(4400L, 0.01f))

        // Unspoken no-speech timeout
        val silentVad = VoiceRecorderEngine.SilenceVadTracker(noSpeechTimeoutMs = 5000L)
        assertEquals(VoiceRecorderEngine.VadDecision.CONTINUE, silentVad.update(100L, 0.005f))
        assertEquals(VoiceRecorderEngine.VadDecision.STOP_NO_SPEECH_TIMEOUT, silentVad.update(5100L, 0.005f))
    }

    @Test
    fun daemonEnvIncludesRuntimePathsForVoiceModules() {
        val tmpRoot = File("build/tmp/voice-env-test")
        val env = JarvisDaemonProcessManager.buildDaemonEnvironment(
            runtimeDir = File(tmpRoot, "runtime"),
            daemonDir = File(tmpRoot, "daemon"),
            dataDir = File(tmpRoot, "data"),
            daemonToken = "tok",
            bridgeToken = "btok"
        )
        assertEquals(File(tmpRoot, "runtime").absolutePath, env["JARVIS_RUNTIME_DIR"])
        assertEquals(File(tmpRoot, "runtime/node_modules").absolutePath, env["NODE_PATH"])
        assertEquals(File(tmpRoot, "runtime/node_modules").absolutePath, env["JARVIS_RUNTIME_NODE_MODULES"])
    }

    @Test
    fun silenceVadAdaptsToAmbientNoiseAndCatchesShortSpeech() {
        val vad = VoiceRecorderEngine.SilenceVadTracker(
            speechThreshold = 0.032f,
            silenceTimeoutMs = 1400L,
            minSpeechMs = 180L,
            noSpeechTimeoutMs = 12_000L,
            calibrationMs = 200L,
            adaptiveFloor = true
        )
        // Calibrate with steady indoor noise hum (~0.04) inside first 200ms
        assertEquals(VoiceRecorderEngine.VadDecision.CONTINUE, vad.update(0L, 0.038f))
        assertEquals(VoiceRecorderEngine.VadDecision.CONTINUE, vad.update(80L, 0.042f))
        assertEquals(VoiceRecorderEngine.VadDecision.CONTINUE, vad.update(160L, 0.040f))
        assertFalse(vad.hasHeardSpeech())
        assertTrue("adaptive threshold should exceed 0.04f hum: ${vad.currentThreshold()}", vad.currentThreshold() > 0.08f)

        // Ambient 0.045f does NOT false-trigger after calibration
        assertEquals(VoiceRecorderEngine.VadDecision.CONTINUE, vad.update(400L, 0.045f))
        assertFalse(vad.hasHeardSpeech())

        // Short spoken command lasting 220ms followed by 1450ms pause auto-stops cleanly
        assertEquals(VoiceRecorderEngine.VadDecision.CONTINUE, vad.update(600L, 0.24f))
        assertEquals(VoiceRecorderEngine.VadDecision.CONTINUE, vad.update(820L, 0.26f))
        assertTrue(vad.hasHeardSpeech())
        assertEquals(VoiceRecorderEngine.VadDecision.CONTINUE, vad.update(1900L, 0.04f))
        assertEquals(VoiceRecorderEngine.VadDecision.STOP_AFTER_SPEECH, vad.update(2270L, 0.04f))
    }

    @Test
    fun xiaoAiOverlayPaletteMatchesMainAppLightAndDarkTokens() {
        val light = XiaoAiOverlayTheme.paletteFor(isDark = false)
        val dark = XiaoAiOverlayTheme.paletteFor(isDark = true)

        assertFalse(light.isDark)
        assertEquals(0xFF161E31.toInt(), light.textPrimary)
        assertEquals(0xFF5D6C89.toInt(), light.textMuted)
        assertEquals(0xFF4F6EF7.toInt(), light.accent)
        assertEquals(0xF5F7FAFF.toInt(), light.panelTop)

        assertTrue(dark.isDark)
        assertEquals(0xFFEEF3FF.toInt(), dark.textPrimary)
        assertEquals(0xFF98A8C7.toInt(), dark.textMuted)
        assertEquals(0xFF7C9BFF.toInt(), dark.accent)
        assertEquals(0xF2121A30.toInt(), dark.panelTop)
        assertNotEquals(light.cardBg, dark.cardBg)

        assertEquals(ThemeModeOverride.FOLLOW_SYSTEM, ThemeModeOverride.fromKey("follow"))
        assertEquals(ThemeModeOverride.LIGHT, ThemeModeOverride.fromKey("LIGHT"))
        assertEquals(ThemeModeOverride.DARK, ThemeModeOverride.fromKey("dark"))
    }
}
