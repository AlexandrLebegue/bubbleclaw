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

    @Test
    fun softSpeechAfterTheStartDoesNotEndTheRecording() {
        // Regression: quiet syllables used to count as silence and cut the sentence.
        val detector = SilenceDetector(frameMs = 50, endSilenceMs = 1600)
        repeat(10) { detector.feed(100.0) }
        repeat(10) { detector.feed(3000.0) }
        assertTrue(detector.speechDetected)
        repeat(60) { assertEquals(SilenceDetector.Decision.Continue, detector.feed(450.0)) }
    }

    @Test
    fun thresholdDoesNotClimbWhileTheUserTalks() {
        val detector = SilenceDetector(frameMs = 50)
        repeat(10) { detector.feed(150.0) }
        val before = detector.threshold()
        repeat(10) { detector.feed(4000.0) }
        // Pauses between words, louder than the room but quieter than the voice.
        repeat(200) { detector.feed(if (it % 4 == 0) 4000.0 else 300.0) }
        assertEquals(before, detector.threshold(), 0.001)
    }

    @Test
    fun noisyRoomThresholdIsCapped() {
        val detector = SilenceDetector(maxNoiseThreshold = 2500.0)
        // The room gets noisier before the user talks (TV, car…).
        repeat(20) { detector.feed(500.0) }
        repeat(120) { detector.feed(1200.0) }
        assertEquals(2500.0, detector.threshold(), 0.001)
        assertFalse(detector.speechDetected)
    }

    @Test
    fun manualModeNeverStopsOnItsOwn() {
        val detector = SilenceDetector(frameMs = 50, endSilenceMs = 0, noSpeechTimeoutMs = 1000)
        repeat(100) { assertEquals(SilenceDetector.Decision.Continue, detector.feed(100.0)) }
        repeat(10) { detector.feed(4000.0) }
        repeat(400) { assertEquals(SilenceDetector.Decision.Continue, detector.feed(100.0)) }
    }

    @Test
    fun defaultWaitsLongerThanBeforeAfterTheLastWord() {
        val detector = SilenceDetector(frameMs = 50)
        repeat(10) { detector.feed(100.0) }
        repeat(10) { detector.feed(4000.0) }
        var frames = 0
        while (detector.feed(100.0) == SilenceDetector.Decision.Continue && frames < 1000) frames++
        assertEquals(SilenceDetector.DEFAULT_END_SILENCE_MS / 50, frames + 1)
        assertTrue(SilenceDetector.DEFAULT_END_SILENCE_MS > 1600)
    }

    private fun wav(sampleRate: Int, samples: ShortArray, dataSizeOverride: Int? = null): ByteArray {
        val data = ByteArray(samples.size * 2)
        samples.forEachIndexed { i, v ->
            data[i * 2] = (v.toInt() and 0xFF).toByte()
            data[i * 2 + 1] = (v.toInt() shr 8 and 0xFF).toByte()
        }
        val header = WavFormat.header(sampleRate, 1, 16, dataSizeOverride ?: data.size)
        return header + data
    }

    @Test
    fun envelopeFollowsLoudnessPerWindow() {
        // 22.05 kHz: 40 ms windows of 882 frames. Silence, then loud, then half.
        val rate = 22_050
        val window = rate * 40 / 1000
        val samples = ShortArray(window * 3) { i ->
            when (i / window) {
                0 -> 0
                1 -> if (i % 2 == 0) 8000 else -8000
                else -> if (i % 2 == 0) 4000 else -4000
            }.toShort()
        }
        val envelope = WavFormat.envelope(wav(rate, samples))!!
        assertEquals(3, envelope.values.size)
        assertEquals(0f, envelope.values[0], 0.001f)
        assertEquals(1f, envelope.values[1], 0.001f)
        assertEquals(0.5f, envelope.values[2], 0.001f)
        assertEquals(1f, envelope.at(45), 0.001f)
        assertEquals(0f, envelope.at(10_000), 0.0f)
    }

    @Test
    fun envelopeAcceptsStreamedDataSizeAndRejectsGarbage() {
        val samples = ShortArray(1600) { 3000 }
        val streamed = WavFormat.envelope(wav(16_000, samples, dataSizeOverride = -1))
        assertEquals(3, streamed!!.values.size)
        assertEquals(null, WavFormat.envelope(ByteArray(100)))
        assertEquals(null, WavFormat.envelope("not a wav at all, definitely not".repeat(3).toByteArray()))
    }

    @Test
    fun quietClipsAreNotBlownUp() {
        val envelope = WavFormat.envelope(wav(16_000, ShortArray(640) { 150 }))!!
        assertTrue(envelope.values[0] < 0.2f)
    }
}
