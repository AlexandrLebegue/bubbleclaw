package dev.bubbleclaw

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Speaks an answer sentence by sentence. Sentences are synthesized one at a time by
 * Speaches on a worker thread (keeps order) and played back-to-back with MediaPlayer as
 * soon as the first one is ready. When Speaches fails, the sentence is spoken by the
 * Android TextToSpeech engine instead (fallback, never blocks the main path).
 *
 * Public methods must be called on the main thread. [release] frees everything.
 */
class VoicePlayer(context: Context, private val listener: Listener) {

    interface Listener {
        fun onSpeakingStarted()
        /** All enqueued sentences were played (or skipped) after [endOfInput]. */
        fun onSpeakingDone()
        /** Speaches TTS failed and the Android voice took over (shown once per answer). */
        fun onFallbackVoice(message: String)
        /** Audio focus lost (incoming call, other app): playback was stopped. */
        fun onInterrupted()
    }

    private sealed class Item {
        class Audio(val file: File, val envelope: WavFormat.Envelope?) : Item()
        class Text(val text: String) : Item()
    }

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val synth: ExecutorService = Executors.newSingleThreadExecutor()
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val cacheDir = File(appContext.cacheDir, "voice/tts")
    private val queue = ArrayDeque<Item>()
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    @Volatile
    private var client: SpeachesClient? = null

    private var generation = 0
    private var pendingSynth = 0
    private var inputClosed = true
    private var playing = false
    private var started = false
    private var doneNotified = true
    private var fallbackNotified = false
    private var player: MediaPlayer? = null
    private var playerStarted = false
    private var playingEnvelope: WavFormat.Envelope? = null
    private var systemSpeaking = false
    private var focusRequest: AudioFocusRequest? = null

    private var systemTts: TextToSpeech? = null
    private var systemTtsReady = false
    private var systemTtsFailed = false
    private var currentUtterance: String? = null

    private var released = false

    val isActive: Boolean
        get() = !doneNotified

    /**
     * Loudness of what is being heard right now, 0..1, for the speaking animation. Exact
     * for Speaches audio (envelope of the WAV at the player position); a speech-like
     * synthetic curve for the Android voice, whose audio is not observable. Main thread.
     */
    fun outputLevel(): Float {
        val mp = player
        if (mp != null && playerStarted) {
            val position = runCatching { mp.currentPosition }.getOrDefault(-1)
            return playingEnvelope?.at(position) ?: 0.5f
        }
        if (systemSpeaking) {
            val t = System.currentTimeMillis() / 1000.0
            val syllables = Math.abs(Math.sin(t * 11.0)) * (0.6 + 0.4 * Math.sin(t * 2.3))
            return (0.25 + 0.6 * syllables).toFloat()
        }
        return 0f
    }

    /** Starts a new answer, dropping anything still queued from the previous one. */
    fun begin() {
        stop()
        client = SpeachesClient.fromPrefs()
        inputClosed = false
        started = false
        doneNotified = false
        fallbackNotified = false
    }

    fun enqueue(sentence: String) {
        if (released || inputClosed || sentence.isBlank()) return
        val turn = generation
        val speaches = client ?: SpeachesClient.fromPrefs().also { client = it }
        pendingSynth++
        synth.execute {
            val file = try {
                speaches.speak(sentence, cacheDir)
            } catch (e: Exception) {
                null
            }
            // Loudness curve computed off the main thread, used to animate the waves.
            val envelope = file?.let { runCatching { WavFormat.envelope(it.readBytes()) }.getOrNull() }
            main.post {
                if (turn != generation || released) {
                    file?.delete()
                    return@post
                }
                pendingSynth--
                if (file != null) {
                    queue.add(Item.Audio(file, envelope))
                } else {
                    Diag.log("voice tts speaches failed, android fallback")
                    queue.add(Item.Text(sentence))
                    if (!fallbackNotified) {
                        fallbackNotified = true
                        listener.onFallbackVoice(
                            "Voix Speaches indisponible : lecture avec la voix d'Android."
                        )
                    }
                }
                pump()
            }
        }
    }

    /** No more sentences for this answer: [Listener.onSpeakingDone] fires once drained. */
    fun endOfInput() {
        if (released) return
        inputClosed = true
        pump()
    }

    /** Stops playback immediately and forgets the queue (barge-in, close). */
    fun stop() {
        generation++
        client?.cancel()
        pendingSynth = 0
        inputClosed = true
        doneNotified = true
        playing = false
        playerStarted = false
        playingEnvelope = null
        systemSpeaking = false
        player?.let { mp ->
            runCatching { mp.stop() }
            mp.release()
        }
        player = null
        currentUtterance = null
        runCatching { systemTts?.stop() }
        while (queue.isNotEmpty()) (queue.poll() as? Item.Audio)?.file?.delete()
        abandonFocus()
    }

    fun release() {
        stop()
        released = true
        synth.shutdownNow()
        runCatching { systemTts?.shutdown() }
        systemTts = null
        cacheDir.listFiles()?.forEach { it.delete() }
    }

    private fun pump() {
        if (released || playing) return
        val item = queue.peek()
        if (item == null) {
            if (inputClosed && pendingSynth == 0 && !doneNotified) {
                doneNotified = true
                abandonFocus()
                listener.onSpeakingDone()
            }
            return
        }
        if (item is Item.Text && !systemTtsReady && !systemTtsFailed) {
            ensureSystemTts()
            return // pump() runs again once the engine is initialised
        }
        queue.poll()
        requestFocus()
        if (!started) {
            started = true
            listener.onSpeakingStarted()
        }
        when (item) {
            is Item.Audio -> playFile(item.file, item.envelope)
            is Item.Text -> speakWithSystem(item.text)
        }
    }

    private fun playFile(file: File, envelope: WavFormat.Envelope?) {
        val turn = generation
        playing = true
        playerStarted = false
        playingEnvelope = envelope
        val mp = MediaPlayer()
        player = mp
        val next = {
            if (turn == generation) {
                if (player === mp) player = null
                playerStarted = false
                playingEnvelope = null
                runCatching { mp.release() }
                file.delete()
                playing = false
                pump()
            }
        }
        try {
            mp.setAudioAttributes(attributes)
            mp.setDataSource(file.path)
            mp.setOnCompletionListener { next() }
            mp.setOnErrorListener { _, _, _ ->
                next()
                true
            }
            mp.setOnPreparedListener {
                if (turn == generation) {
                    it.start()
                    playerStarted = true
                }
            }
            mp.prepareAsync()
        } catch (e: Exception) {
            next()
        }
    }

    private fun speakWithSystem(text: String) {
        val tts = systemTts
        if (tts == null || !systemTtsReady) {
            pump()
            return
        }
        playing = true
        systemSpeaking = true
        val id = "bc-${System.nanoTime()}"
        currentUtterance = id
        tts.setAudioAttributes(attributes)
        val code = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        if (code != TextToSpeech.SUCCESS) onUtteranceEnd(id)
    }

    private fun onUtteranceEnd(id: String?) {
        if (id == null || id != currentUtterance) return
        currentUtterance = null
        playing = false
        systemSpeaking = false
        pump()
    }

    private fun ensureSystemTts() {
        if (systemTts != null) return
        val turn = generation
        systemTts = TextToSpeech(appContext) { status ->
            main.post {
                if (released) return@post
                val tts = systemTts
                if (status == TextToSpeech.SUCCESS && tts != null) {
                    tts.language = Locale.FRANCE
                    tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) = Unit
                        override fun onDone(utteranceId: String?) {
                            main.post { onUtteranceEnd(utteranceId) }
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            main.post { onUtteranceEnd(utteranceId) }
                        }
                        override fun onError(utteranceId: String?, errorCode: Int) {
                            main.post { onUtteranceEnd(utteranceId) }
                        }
                    })
                    systemTtsReady = true
                } else {
                    systemTtsFailed = true
                    // Nothing can speak these sentences: drop them so the loop goes on.
                    queue.removeAll { it is Item.Text }
                }
                if (turn == generation) pump()
            }
        }
    }

    private fun requestFocus() {
        if (focusRequest != null) return
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener({ change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS ||
                    change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                ) {
                    if (!doneNotified) {
                        stop()
                        listener.onInterrupted()
                    }
                }
            }, main)
            .build()
        focusRequest = request
        runCatching { audioManager.requestAudioFocus(request) }
    }

    private fun abandonFocus() {
        val request = focusRequest ?: return
        focusRequest = null
        runCatching { audioManager.abandonAudioFocusRequest(request) }
    }
}
