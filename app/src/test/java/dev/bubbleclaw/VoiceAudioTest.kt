package dev.bubbleclaw

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceAudioTest {

    @Test
    fun wavHeaderDescribes16kMonoPcm() {
        val header = WavFormat.header(16_000, 1, 16, 32_000)
        assertEquals(44, header.size)
        assertEquals("RIFF", String(header, 0, 4))
        assertEquals("WAVE", String(header, 8, 4))
        assertEquals("data", String(header, 36, 4))
        fun int32(o: Int) = (header[o].toInt() and 0xFF) or ((header[o + 1].toInt() and 0xFF) shl 8) or
            ((header[o + 2].toInt() and 0xFF) shl 16) or ((header[o + 3].toInt() and 0xFF) shl 24)
        assertEquals(36 + 32_000, int32(4))
        assertEquals(16_000, int32(24))
        assertEquals(32_000, int32(28))
        assertEquals(32_000, int32(40))
        assertEquals(1, header[22].toInt())
    }

    @Test
    fun rmsOfConstantSignal() {
        val samples = ShortArray(10) { 1000 }
        assertEquals(1000.0, WavFormat.rms(samples, 10), 0.001)
        assertEquals(0.0, WavFormat.rms(samples, 0), 0.0)
    }

    @Test
    fun detectorEndsAfterSpeechThenSilence() {
        val detector = SilenceDetector(frameMs = 50, endSilenceMs = 500)
        repeat(10) { assertEquals(SilenceDetector.Decision.Continue, detector.feed(100.0)) }
        repeat(10) { assertEquals(SilenceDetector.Decision.Continue, detector.feed(4000.0)) }
        assertTrue(detector.speechDetected)
        var decision = SilenceDetector.Decision.Continue
        var frames = 0
        while (decision == SilenceDetector.Decision.Continue && frames < 100) {
            decision = detector.feed(120.0)
            frames++
        }
        assertEquals(SilenceDetector.Decision.EndOfSpeech, decision)
        assertEquals(10, frames)
    }

    @Test
    fun detectorReportsNoSpeechAfterTimeout() {
        val detector = SilenceDetector(frameMs = 50, noSpeechTimeoutMs = 1000)
        var decision = SilenceDetector.Decision.Continue
        var frames = 0
        while (decision == SilenceDetector.Decision.Continue && frames < 100) {
            decision = detector.feed(200.0)
            frames++
        }
        assertEquals(SilenceDetector.Decision.NoSpeech, decision)
        assertEquals(20, frames)
        assertFalse(detector.speechDetected)
    }

    @Test
    fun shortClicksDoNotCountAsSpeech() {
        val detector = SilenceDetector(frameMs = 50, minSpeechMs = 200)
        repeat(20) {
            detector.feed(if (it % 5 == 0) 5000.0 else 100.0)
        }
        assertFalse(detector.speechDetected)
    }

    @Test
    fun loudBackgroundRaisesTheThreshold() {
        val detector = SilenceDetector(absoluteThreshold = 600.0, noiseFactor = 3.0)
        repeat(40) { detector.feed(500.0) }
        assertTrue(detector.threshold() > 1400.0)
    }
}
