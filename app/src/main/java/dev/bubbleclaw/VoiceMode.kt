package dev.bubbleclaw

import org.json.JSONArray

/**
 * Request shaping for voice turns. Voice turns share the active conversation (same
 * session, same persisted thread) but send a lean, text-only history: no screenshot,
 * no screen digest, no tool traffic, and a short-answer instruction.
 */
object VoiceMode {

    /** Number of history messages (user + assistant) sent with a voice turn. */
    const val MAX_HISTORY = 8

    /** Hard cap for spoken answers; 1–2 sentences fit comfortably. */
    const val MAX_COMPLETION_TOKENS = 150

    const val SYSTEM_PROMPT =
        "Mode conversation vocale : ta réponse sera lue à voix haute. Réponds en français, " +
            "en une ou deux phrases courtes et naturelles, sans markdown, sans liste, sans emoji, " +
            "sans code ni lien. Si une réponse longue serait nécessaire, résume l'essentiel et " +
            "propose de détailler dans le chat."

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
    fun wireMessages(messages: List<ChatMessage>, max: Int = MAX_HISTORY): List<ChatMessage> =
        listOf(ChatMessage.system(SYSTEM_PROMPT)) + history(messages, max)

    fun toWire(messages: List<ChatMessage>, max: Int = MAX_HISTORY): JSONArray {
        val array = JSONArray()
        for (message in wireMessages(messages, max)) array.put(message.toWireJson())
        return array
    }
}

/**
 * Energy based end-of-speech detector fed with one RMS value per audio frame. It only
 * decides when to stop recording; it never discards audio, so a too-quiet microphone
 * degrades into "tap to stop" rather than losing speech.
 */
class SilenceDetector(
    private val frameMs: Int = 50,
    private val minSpeechMs: Int = 200,
    private val endSilenceMs: Int = 1600,
    private val noSpeechTimeoutMs: Int = 10_000,
    private val absoluteThreshold: Double = 600.0,
    private val noiseFactor: Double = 3.0
) {
    enum class Decision { Continue, EndOfSpeech, NoSpeech }

    var speechDetected = false
        private set
    var peakRms = 0.0
        private set

    private var noiseFloor = -1.0
    private var voicedMs = 0
    private var silenceMs = 0
    private var elapsedMs = 0

    fun threshold(): Double = maxOf(absoluteThreshold, if (noiseFloor > 0) noiseFloor * noiseFactor else 0.0)

    fun feed(rms: Double): Decision {
        elapsedMs += frameMs
        if (rms > peakRms) peakRms = rms
        val loud = rms > threshold()
        if (loud) {
            voicedMs += frameMs
            silenceMs = 0
            if (voicedMs >= minSpeechMs) speechDetected = true
        } else {
            silenceMs += frameMs
            if (!speechDetected) voicedMs = maxOf(0, voicedMs - frameMs)
            // Track the background level only on quiet frames.
            noiseFloor = if (noiseFloor < 0) rms else noiseFloor * 0.95 + rms * 0.05
        }
        return when {
            speechDetected && silenceMs >= endSilenceMs -> Decision.EndOfSpeech
            !speechDetected && elapsedMs >= noSpeechTimeoutMs -> Decision.NoSpeech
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
