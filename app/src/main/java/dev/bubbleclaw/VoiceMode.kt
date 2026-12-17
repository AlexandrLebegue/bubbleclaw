package dev.bubbleclaw

import org.json.JSONArray

/**
 * Request shaping for voice turns. Voice turns share the active conversation (same
 * session, same persisted thread) but send a lean, text-only history: no screenshot,
 * no screen digest, no tool traffic, and a spoken-answer instruction whose length is a
 * user setting ([Length]).
 */
object VoiceMode {

    /** Number of history messages (user + assistant) sent with a voice turn. */
    const val MAX_HISTORY = 16

    /**
     * How long spoken answers may be. The token cap is generous on purpose: reasoning
     * models may spend part of it before the first spoken word.
     */
    enum class Length(val key: String, val maxTokens: Int, private val instruction: String) {
        Brief("brief", 250, "en une ou deux phrases courtes et naturelles"),
        Normal(
            "normal",
            700,
            "de façon naturelle et complète, comme à l'oral : en général trois à six phrases, " +
                "davantage si la question le demande"
        ),
        Detailed(
            "detailed",
            1500,
            "de façon détaillée, comme une vraie explication à l'oral : développe autant que la " +
                "question le mérite, avec un exemple si c'est utile"
        );

        fun systemPrompt(): String {
            val base = "Mode conversation vocale : ta réponse sera lue à voix haute. Réponds en français, " +
                "$instruction. Pas de markdown, pas de liste à puces, pas d'emoji, pas de code ni de " +
                "lien : enchaîne les idées avec des phrases complètes."
            return if (this == Brief) {
                "$base Si une réponse longue serait nécessaire, résume l'essentiel et propose de détailler dans le chat."
            } else {
                base
            }
        }

        companion object {
            val DEFAULT = Normal
            fun fromKey(key: String?): Length = values().firstOrNull { it.key == key } ?: DEFAULT
        }
    }

    /**
     * Keeps only plain text exchanges from [messages], newest [max] of them, starting on
     * a user message. Images, context headers and tool calls are stripped.
     */
    fun history(messages: List<ChatMessage>, max: Int = MAX_HISTORY): List<ChatMessage> {
        val useful = messages.filter { message ->
            !message.isError &&
                !message.isToolActivity &&
                message.toolCalls.isEmpty() &&
                message.imageDataUrl == null &&
                (message.role == "user" || message.role == "assistant") &&
                message.text.isNotBlank()
        }
        val window = useful.takeLast(max)
        val first = window.indexOfFirst { it.role == "user" }
        val trimmed = if (first > 0) window.drop(first) else if (first < 0) emptyList() else window
        return trimmed.map {
            ChatMessage(role = it.role, text = it.text.trim(), timestamp = it.timestamp, isVoice = it.isVoice)
        }
    }

    /** System instruction followed by the filtered history. */
    fun wireMessages(
        messages: List<ChatMessage>,
        length: Length = Length.DEFAULT,
        max: Int = MAX_HISTORY
    ): List<ChatMessage> = listOf(ChatMessage.system(length.systemPrompt())) + history(messages, max)

    fun toWire(messages: List<ChatMessage>, length: Length = Length.DEFAULT, max: Int = MAX_HISTORY): JSONArray {
        val array = JSONArray()
        for (message in wireMessages(messages, length, max)) array.put(message.toWireJson())
        return array
    }
}

/**
 * Energy based end-of-speech detector fed with one RMS value per audio frame. It only
 * decides when to stop recording; it never discards audio, so a too-quiet microphone
 * degrades into "tap to stop" rather than losing speech.
 *
 * The background level is learnt only before the user starts talking, then frozen:
 * learning it during speech made the soft parts of the voice raise the threshold until
 * normal speech counted as silence (the recording stopped mid-sentence). Once speech
 * started, a lower "release" threshold keeps soft word endings and quiet passages from
 * counting as silence. [endSilenceMs] <= 0 disables the automatic stop (tap to stop).
 */
class SilenceDetector(
    private val frameMs: Int = 50,
    private val minSpeechMs: Int = 200,
    private val endSilenceMs: Int = DEFAULT_END_SILENCE_MS,
    private val noSpeechTimeoutMs: Int = 15_000,
    private val absoluteThreshold: Double = 600.0,
    private val noiseFactor: Double = 3.0,
    private val maxNoiseThreshold: Double = 2_500.0,
    private val releaseRatio: Double = 0.6
) {
    enum class Decision { Continue, EndOfSpeech, NoSpeech }

    companion object {
        const val DEFAULT_END_SILENCE_MS = 2_500
        /** Choices offered in the settings; 0 = only stop on tap. */
        val END_SILENCE_CHOICES = listOf(1_500, 2_500, 4_000, 0)
    }

    var speechDetected = false
        private set
    var peakRms = 0.0
        private set

    private var noiseFloor = -1.0
    private var voicedMs = 0
    private var silenceMs = 0
    private var elapsedMs = 0

    /** Level above which a frame starts counting as speech. */
    fun threshold(): Double {
        val noise = if (noiseFloor > 0) minOf(noiseFloor * noiseFactor, maxNoiseThreshold) else 0.0
        return maxOf(absoluteThreshold, noise)
    }

    fun feed(rms: Double): Decision {
        elapsedMs += frameMs
        if (rms > peakRms) peakRms = rms
        val limit = if (speechDetected) threshold() * releaseRatio else threshold()
        val loud = rms > limit
        if (loud) {
            voicedMs += frameMs
            silenceMs = 0
            if (voicedMs >= minSpeechMs) speechDetected = true
        } else {
            silenceMs += frameMs
            if (!speechDetected) {
                voicedMs = maxOf(0, voicedMs - frameMs)
                // Track the background level only while waiting for the user to speak.
                noiseFloor = if (noiseFloor < 0) rms else noiseFloor * 0.95 + rms * 0.05
            }
        }
        return when {
            endSilenceMs > 0 && speechDetected && silenceMs >= endSilenceMs -> Decision.EndOfSpeech
            endSilenceMs > 0 && !speechDetected && elapsedMs >= noSpeechTimeoutMs -> Decision.NoSpeech
            else -> Decision.Continue
        }
    }
}

/** RIFF/WAVE helpers for 16-bit PCM recordings. */
object WavFormat {

    const val HEADER_SIZE = 44

    fun header(sampleRate: Int, channels: Int, bitsPerSample: Int, dataLength: Int): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val out = ByteArray(HEADER_SIZE)
        fun ascii(offset: Int, value: String) = value.forEachIndexed { i, c -> out[offset + i] = c.code.toByte() }
        fun int32(offset: Int, value: Int) {
            out[offset] = (value and 0xFF).toByte()
            out[offset + 1] = (value shr 8 and 0xFF).toByte()
            out[offset + 2] = (value shr 16 and 0xFF).toByte()
            out[offset + 3] = (value shr 24 and 0xFF).toByte()
        }
        fun int16(offset: Int, value: Int) {
            out[offset] = (value and 0xFF).toByte()
            out[offset + 1] = (value shr 8 and 0xFF).toByte()
        }
        ascii(0, "RIFF")
        int32(4, 36 + dataLength)
        ascii(8, "WAVE")
        ascii(12, "fmt ")
        int32(16, 16)
        int16(20, 1)
        int16(22, channels)
        int32(24, sampleRate)
        int32(28, byteRate)
        int16(32, blockAlign)
        int16(34, bitsPerSample)
        ascii(36, "data")
        int32(40, dataLength)
        return out
    }

    /** Loudness curve of a WAV clip: one value 0..1 per [windowMs] of audio. */
    class Envelope(val windowMs: Int, val values: FloatArray) {
        fun at(positionMs: Int): Float {
            if (values.isEmpty() || positionMs < 0) return 0f
            val index = positionMs / windowMs
            return if (index < values.size) values[index] else 0f
        }
    }

    /**
     * Computes the loudness envelope of a 16-bit PCM WAV file (any rate, any channel
     * count) so the UI can animate exactly with the voice being played. Values are
     * normalised to the loudest window of the clip. Returns null for other formats.
     */
    fun envelope(bytes: ByteArray, windowMs: Int = 40): Envelope? {
        if (bytes.size < HEADER_SIZE || String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE"
        ) {
            return null
        }
        fun u16(o: Int) = (bytes[o].toInt() and 0xFF) or ((bytes[o + 1].toInt() and 0xFF) shl 8)
        fun s32(o: Int) = u16(o) or (u16(o + 2) shl 16)
        var channels = 0
        var sampleRate = 0
        var bits = 0
        var dataStart = -1
        var dataLength = 0
        var offset = 12
        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = s32(offset + 4)
            val body = offset + 8
            if (id == "fmt " && body + 16 <= bytes.size) {
                if (u16(body) != 1) return null
                channels = u16(body + 2)
                sampleRate = s32(body + 4)
                bits = u16(body + 14)
            } else if (id == "data") {
                dataStart = body
                val remaining = bytes.size - body
                // Streamed WAVs may carry 0 or 0xFFFFFFFF as data size.
                dataLength = if (size <= 0 || size > remaining) remaining else size
                break
            }
            if (size < 0 || body + size > bytes.size) return null
            offset = body + size + (size and 1)
        }
        if (dataStart < 0 || bits != 16 || channels <= 0 || sampleRate <= 0) return null
        val frameBytes = channels * 2
        val framesPerWindow = maxOf(1, sampleRate * windowMs / 1000)
        val totalFrames = dataLength / frameBytes
        val windows = (totalFrames + framesPerWindow - 1) / framesPerWindow
        val rms = DoubleArray(windows)
        var peak = 0.0
        for (w in 0 until windows) {
            val first = w * framesPerWindow
            val last = minOf(totalFrames, first + framesPerWindow)
            var sum = 0.0
            for (frame in first until last) {
                val o = dataStart + frame * frameBytes
                val sample = (u16(o).toShort()).toDouble()
                sum += sample * sample
            }
            val value = Math.sqrt(sum / maxOf(1, last - first))
            rms[w] = value
            if (value > peak) peak = value
        }
        val reference = maxOf(peak, 1500.0)
        return Envelope(windowMs, FloatArray(windows) { (rms[it] / reference).toFloat().coerceIn(0f, 1f) })
    }

    /** Root mean square of 16-bit samples, 0..32768. */
    fun rms(samples: ShortArray, count: Int): Double {
        if (count <= 0) return 0.0
        var sum = 0.0
        for (i in 0 until count) {
            val v = samples[i].toDouble()
            sum += v * v
        }
        return Math.sqrt(sum / count)
    }
}
