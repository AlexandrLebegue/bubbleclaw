package dev.bubbleclaw

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * Records 16 kHz mono PCM into a WAV file on a dedicated thread. The recording ends on
 * [stop] (tap), on end of speech, when nothing is said for a while or after [MAX_DURATION_MS].
 * Every callback is delivered on the main thread and never after [cancel].
 */
class VoiceRecorder(
    private val directory: File,
    private val listener: Listener,
    /** Silence that ends the recording, 0 = only [stop] (tap) or the maximum duration. */
    private val endSilenceMs: Int = AppPrefs.voiceEndSilenceMs
) {

    interface Listener {
        /** Input level 0..1 for the UI, about 20 times per second. */
        fun onLevel(level: Float)
        fun onRecorded(result: Result)
        fun onRecordError(message: String)
    }

    enum class EndReason { Tap, EndOfSpeech, NoSpeech, MaxDuration }

    data class Result(
        val file: File,
        val durationMs: Long,
        val speechDetected: Boolean,
        val peakRms: Double,
        val reason: EndReason
    )

    companion object {
        const val SAMPLE_RATE = 16_000
        /** Long questions and dictations fit; 2 min of 16 kHz mono is about 3.8 MB. */
        const val MAX_DURATION_MS = 120_000L
        private const val FRAME_MS = 50
        const val MIC_BUSY =
            "Micro indisponible : il est peut-être utilisé par un appel ou une autre app."
    }

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var stopReason: EndReason? = null

    @Volatile
    private var cancelled = false

    private var thread: Thread? = null

    val isRecording: Boolean
        get() = thread?.isAlive == true && !cancelled && stopReason == null

    /** Starts recording; the caller must hold RECORD_AUDIO. Returns false if already running. */
    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (thread?.isAlive == true) return false
        stopReason = null
        cancelled = false
        val worker = Thread({ record() }, "bubbleclaw-recorder")
        thread = worker
        worker.start()
        return true
    }

    /** Ends the recording and delivers the file through [Listener.onRecorded]. */
    fun stop() {
        if (stopReason == null) stopReason = EndReason.Tap
    }

    /** Ends the recording, deletes the audio and suppresses every pending callback. */
    fun cancel() {
        cancelled = true
        if (stopReason == null) stopReason = EndReason.Tap
    }

    @SuppressLint("MissingPermission")
    private fun record() {
        directory.mkdirs()
        val file = File(directory, "rec-${System.currentTimeMillis()}.wav")
        val frameSamples = SAMPLE_RATE * FRAME_MS / 1000
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            postError(MIC_BUSY)
            return
        }
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, frameSamples * 2 * 4)
            )
        } catch (e: SecurityException) {
            postError("Autorisation micro refusée.")
            return
        } catch (e: Exception) {
            postError(MIC_BUSY)
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            postError(MIC_BUSY)
            return
        }
        val detector = SilenceDetector(frameMs = FRAME_MS, endSilenceMs = endSilenceMs)
        var dataBytes = 0
        var failure: String? = null
        var reason = EndReason.Tap
        try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                failure = MIC_BUSY
            } else {
                Diag.log("voice recording started")
                val samples = ShortArray(frameSamples)
                val bytes = ByteArray(frameSamples * 2)
                BufferedOutputStream(FileOutputStream(file)).use { out ->
                    out.write(ByteArray(WavFormat.HEADER_SIZE))
                    while (true) {
                        stopReason?.let { reason = it }
                        if (stopReason != null) break
                        val read = record.read(samples, 0, frameSamples)
                        if (read < 0) {
                            failure = MIC_BUSY
                            break
                        }
                        if (read == 0) continue
                        for (i in 0 until read) {
                            val v = samples[i].toInt()
                            bytes[i * 2] = (v and 0xFF).toByte()
                            bytes[i * 2 + 1] = (v shr 8 and 0xFF).toByte()
                        }
                        out.write(bytes, 0, read * 2)
                        dataBytes += read * 2
                        val rms = WavFormat.rms(samples, read)
                        val level = (rms / 6000.0).coerceIn(0.0, 1.0).toFloat()
                        main.post { if (!cancelled) listener.onLevel(level) }
                        val durationMs = dataBytes / 2 * 1000L / SAMPLE_RATE
                        when (detector.feed(rms)) {
                            SilenceDetector.Decision.EndOfSpeech -> stopReason = EndReason.EndOfSpeech
                            SilenceDetector.Decision.NoSpeech -> stopReason = EndReason.NoSpeech
                            SilenceDetector.Decision.Continue ->
                                if (durationMs >= MAX_DURATION_MS) stopReason = EndReason.MaxDuration
                        }
                    }
                }
            }
        } catch (e: Exception) {
            failure = if (cancelled) null else MIC_BUSY
        } finally {
            runCatching { record.stop() }
            record.release()
        }
        if (cancelled) {
            file.delete()
            return
        }
        if (failure != null) {
            file.delete()
            postError(failure!!)
            return
        }
        runCatching {
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(0)
                raf.write(WavFormat.header(SAMPLE_RATE, 1, 16, dataBytes))
            }
        }
        val result = Result(
            file = file,
            durationMs = dataBytes / 2 * 1000L / SAMPLE_RATE,
            speechDetected = detector.speechDetected,
            peakRms = detector.peakRms,
            reason = reason
        )
        Diag.log("voice recording ended ${reason.name} ${result.durationMs} ms")
        main.post {
            if (cancelled) file.delete() else listener.onRecorded(result)
        }
    }

    private fun postError(message: String) {
        Diag.log("voice recording failed")
        main.post { if (!cancelled) listener.onRecordError(message) }
    }
}
