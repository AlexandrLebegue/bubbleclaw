package dev.bubbleclaw

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Tap-to-talk voice conversation. One big mic button drives a small state machine:
 *
 * Idle → (tap) Listening → (tap / end of speech) Transcribing → Thinking → Speaking → Idle
 *
 * Tapping while thinking or speaking interrupts the answer and listens again (barge-in).
 * The microphone is only open while this screen is in the foreground: leaving it (or
 * closing it) cancels the recording, the STT call, the gateway turn and the playback.
 * All state lives on the main thread; network and audio run on workers.
 */
class VoiceActivity : AppCompatActivity(),
    VoiceRecorder.Listener,
    VoicePlayer.Listener,
    ChatViewModel.VoiceTurnListener {

    private enum class Phase { Idle, Listening, Transcribing, Thinking, Speaking, Error }

    /** What the "Réessayer" button replays. */
    private enum class Failure { None, Mic, Permission, PermissionBlocked, Config, Stt, Gateway }

    companion object {
        const val ACTION_VOICE = "dev.bubbleclaw.action.VOICE"
        private const val REQUEST_RECORD_AUDIO = 4107
        private const val MIN_RECORDING_MS = 400L
        private const val SILENT_PEAK_RMS = 350.0
        private const val RELISTEN_DELAY_MS = 350L
        private const val MAX_EMPTY_STREAK = 2
        private const val LONG_ANSWER_CHARS = 260
        private const val CONVERSATION_MENU_MAX = 8
        private const val MENU_NEW = 1000

        /** When true, the screen starts listening as soon as it opens (bubble long press). */
        const val EXTRA_AUTO_LISTEN = "dev.bubbleclaw.extra.AUTO_LISTEN"

        fun intent(context: android.content.Context, autoListen: Boolean = false): Intent =
            Intent(context, VoiceActivity::class.java)
                .setAction(ACTION_VOICE)
                .putExtra(EXTRA_AUTO_LISTEN, autoListen)
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var viewModel: ChatViewModel
    private lateinit var player: VoicePlayer
    private lateinit var sttExecutor: ExecutorService
    private lateinit var recordingsDir: File

    private lateinit var orb: VoiceOrbView
    private lateinit var wave: VoiceWaveView
    private lateinit var scrim: View
    private lateinit var content: View
    private lateinit var lobster: LobsterView
    private lateinit var status: TextView
    private lateinit var hint: TextView
    private lateinit var badge: TextView
    private lateinit var cancelButton: TextView
    private lateinit var transcriptScroll: MaxHeightScrollView
    private lateinit var userText: TextView
    private lateinit var answerText: TextView
    private lateinit var emptyText: TextView
    private lateinit var errorBox: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var errorSecondary: MaterialButton

    private var phase = Phase.Idle
    private var failure = Failure.None
    private var recorder: VoiceRecorder? = null
    @Volatile
    private var sttClient: SpeachesClient? = null
    private var sttGeneration = 0
    private var pendingRecording: File? = null
    private var emptyStreak = 0
    private var ttsForTurn = true
    private var turnActive = false
    private var listenAfterPermission = false
    /** Shown instead of the speaking hint when the Android voice replaced Speaches. */
    private var fallbackNotice: String? = null
    private var destroyed = false
    private var answerTextSize = 22f
    private var closing = false

    private val chunker = SentenceChunker()
    private val streamed = StringBuilder()

    /**
     * Safety net: if the voice turn is invalidated elsewhere (conversation switched or
     * cleared from the chat panel), the engine stops streaming without calling us back.
     * The check is posted so it runs after onVoiceDone/onVoiceError, which the engine
     * delivers in the same main-thread task as its change notification.
     */
    private val engineListener = object : ChatViewModel.Listener {
        override fun onChanged() {
            main.post {
                if (!destroyed) updateBadge()
                if (!destroyed && turnActive && !viewModel.isStreaming) {
                    turnActive = false
                    player.stop()
                    setPhase(Phase.Idle)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_voice)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Scrim and waves run edge to edge under the system bars; only the content is inset.
        content = findViewById(R.id.voice_content)
        ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(view.paddingLeft, bars.top, view.paddingRight, bars.bottom)
            insets
        }

        viewModel = ChatViewModel.get(this)
        player = VoicePlayer(this, this)
        sttExecutor = Executors.newSingleThreadExecutor()
        recordingsDir = File(cacheDir, "voice/rec")

        orb = findViewById(R.id.voice_orb)
        wave = findViewById(R.id.voice_wave)
        scrim = findViewById(R.id.voice_scrim)
        status = findViewById(R.id.voice_status)
        hint = findViewById(R.id.voice_hint)
        badge = findViewById(R.id.voice_mode_badge)
        badge.setOnClickListener { showConversationMenu() }
        cancelButton = findViewById(R.id.voice_cancel)
        transcriptScroll = findViewById(R.id.voice_transcript_scroll)
        userText = findViewById(R.id.voice_user_text)
        answerText = findViewById(R.id.voice_answer_text)
        transcriptScroll.maxHeight = (resources.displayMetrics.heightPixels * 0.42f).toInt()
        // The agent waves follow the loudness of the audio actually being played.
        wave.outputLevel = { player.outputLevel() }
        emptyText = findViewById(R.id.voice_empty)
        errorBox = findViewById(R.id.voice_error_box)
        errorText = findViewById(R.id.voice_error_text)
        errorSecondary = findViewById(R.id.voice_error_secondary)

        lobster = LobsterView(this)
        findViewById<FrameLayout>(R.id.voice_mascot).addView(
            lobster,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )

        findViewById<View>(R.id.voice_close).setOnClickListener { closeAnimated() }
        findViewById<View>(R.id.voice_settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = closeAnimated()
        })
        orb.setOnClickListener { onMicTap() }
        cancelButton.setOnClickListener { cancelCurrent() }
        findViewById<MaterialButton>(R.id.voice_retry).setOnClickListener { retry() }
        errorSecondary.setOnClickListener { openFailureSettings() }

        viewModel.attach(engineListener)
        // A new activation after a pause starts a new (saved) conversation.
        if (savedInstanceState == null) viewModel.startFreshIfIdle()
        Diag.log("voice screen opened")
        render()
        if (savedInstanceState == null) playEntrance()
        // Restored after process death: never reopen the microphone on our own.
        if (savedInstanceState == null) consumeAutoListen(intent)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        transcriptScroll.maxHeight = (resources.displayMetrics.heightPixels * 0.42f).toInt()
    }

    /** Scrim fades in, content rises; the waves grow on their own. */
    private fun playEntrance() {
        scrim.alpha = 0f
        scrim.animate().alpha(1f).setDuration(260).start()
        content.alpha = 0f
        content.translationY = 28f * resources.displayMetrics.density
        content.animate()
            .alpha(1f)
            .translationY(0f)
            .setStartDelay(60)
            .setDuration(320)
            .setInterpolator(android.view.animation.DecelerateInterpolator(2f))
            .start()
    }

    /** Stops audio at once, then lets the overlay melt away before finishing. */
    private fun closeAnimated() {
        if (closing) return
        closing = true
        stopEverything(keepPartial = true)
        content.animate().alpha(0f).translationY(20f * resources.displayMetrics.density).setDuration(200).start()
        scrim.animate().alpha(0f).setStartDelay(60).setDuration(220).start()
        wave.exit { if (!isFinishing) finish() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeAutoListen(intent)
    }

    /** Starts listening once for an auto-listen launch, unless already busy. */
    private fun consumeAutoListen(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_AUTO_LISTEN, false) != true) return
        intent.removeExtra(EXTRA_AUTO_LISTEN)
        if (phase == Phase.Idle && !turnActive && !player.isActive && viewModel.startFreshIfIdle()) updateBadge()
        if (phase == Phase.Idle || phase == Phase.Error) orb.post { if (!destroyed) startListening() }
    }

    override fun onResume() {
        super.onResume()
        // Settings may have changed while away (TTS on/off, auto mode).
        updateBadge()
        if (failure == Failure.PermissionBlocked && hasMicPermission()) {
            clearError()
            setPhase(Phase.Idle)
        }
    }

    override fun onStop() {
        super.onStop()
        // The microphone is never used in the background: leaving the screen stops it all.
        if (!isChangingConfigurations) stopEverything(keepPartial = true)
    }

    override fun onDestroy() {
        destroyed = true
        viewModel.detach(engineListener)
        stopEverything(keepPartial = true)
        player.release()
        sttExecutor.shutdownNow()
        main.removeCallbacksAndMessages(null)
        recordingsDir.listFiles()?.forEach { it.delete() }
        Diag.log("voice screen closed")
        super.onDestroy()
    }

    // region Mic button

    private fun onMicTap() {
        when (phase) {
            Phase.Idle, Phase.Error -> startListening()
            Phase.Listening -> recorder?.stop()
            Phase.Transcribing -> {
                cancelTranscription()
                startListening()
            }
            Phase.Thinking, Phase.Speaking -> {
                Diag.log("voice barge-in")
                interruptAnswer()
                startListening()
            }
        }
    }

    /** "Annuler" under the button: drop the current recording or transcription. */
    private fun cancelCurrent() {
        when (phase) {
            Phase.Listening -> {
                recorder?.cancel()
                recorder = null
            }
            Phase.Transcribing -> cancelTranscription()
            Phase.Thinking, Phase.Speaking -> interruptAnswer()
            else -> Unit
        }
        main.removeCallbacksAndMessages(null)
        setPhase(Phase.Idle)
    }

    private fun retry() {
        val previous = failure
        clearError()
        when (previous) {
            Failure.Stt -> pendingRecording?.takeIf { it.exists() }?.let { transcribe(it) } ?: startListening()
            Failure.Gateway -> {
                prepareAnswer()
                setPhase(Phase.Thinking)
                if (!viewModel.retryVoice(this)) {
                    turnActive = false
                    setPhase(Phase.Idle)
                }
            }
            else -> startListening()
        }
    }

    private fun openFailureSettings() {
        when (failure) {
            Failure.PermissionBlocked -> runCatching {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                )
            }
            else -> startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    // endregion

    // region Listening

    private fun startListening() {
        main.removeCallbacksAndMessages(null)
        clearError()
        SpeachesClient.validateBaseUrl(AppPrefs.speachesUrl)?.let {
            showError(Failure.Config, it)
            return
        }
        if (!hasMicPermission()) {
            requestMicPermission()
            return
        }
        val audio = getSystemService(AUDIO_SERVICE) as AudioManager
        if (audio.mode == AudioManager.MODE_IN_CALL || audio.mode == AudioManager.MODE_IN_COMMUNICATION) {
            showError(Failure.Mic, getString(R.string.voice_in_call))
            return
        }
        player.stop()
        deletePendingRecording()
        recorder?.cancel()
        val next = VoiceRecorder(recordingsDir, this)
        recorder = next
        next.start()
        setPhase(Phase.Listening)
    }

    override fun onLevel(level: Float) {
        if (phase == Phase.Listening) {
            orb.setLevel(level)
            wave.inputLevel = level
        }
    }

    override fun onRecorded(result: VoiceRecorder.Result) {
        recorder = null
        if (destroyed || phase != Phase.Listening) {
            result.file.delete()
            return
        }
        val silent = !result.speechDetected && result.peakRms < SILENT_PEAK_RMS
        if (result.durationMs < MIN_RECORDING_MS || silent) {
            result.file.delete()
            heardNothing(result.reason)
            return
        }
        transcribe(result.file)
    }

    override fun onRecordError(message: String) {
        recorder = null
        if (destroyed) return
        showError(Failure.Mic, message)
    }

    /** Empty audio or transcript: listen again once, then wait for a tap. */
    private fun heardNothing(reason: VoiceRecorder.EndReason?) {
        emptyStreak++
        val tapped = reason == VoiceRecorder.EndReason.Tap
        if (!tapped && emptyStreak < MAX_EMPTY_STREAK) {
            startListening()
        } else {
            emptyStreak = 0
            setPhase(Phase.Idle)
            hint.text = getString(R.string.voice_hint_heard_nothing)
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestMicPermission() {
        listenAfterPermission = true
        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_RECORD_AUDIO)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_RECORD_AUDIO) return
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        val wanted = listenAfterPermission
        listenAfterPermission = false
        when {
            granted -> if (wanted) startListening()
            // No rationale after a refusal means "don't ask again": only system settings can help.
            !ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.RECORD_AUDIO) ->
                showError(Failure.PermissionBlocked, getString(R.string.voice_permission_blocked))
            else -> showError(Failure.Permission, getString(R.string.voice_permission_needed))
        }
    }

    // endregion

    // region Transcription

    private fun transcribe(file: File) {
        pendingRecording = file
        setPhase(Phase.Transcribing)
        val generation = ++sttGeneration
        val client = SpeachesClient.fromPrefs()
        sttClient = client
        sttExecutor.execute {
            var text: String? = null
            var error: String? = null
            try {
                text = client.transcribe(file)
            } catch (e: ApiException) {
                error = e.message ?: SpeachesClient.UNREACHABLE
            } catch (e: Exception) {
                error = SpeachesClient.UNREACHABLE
            }
            main.post {
                if (destroyed || generation != sttGeneration || phase != Phase.Transcribing) return@post
                sttClient = null
                if (error != null) {
                    Diag.log("voice stt failed")
                    showError(Failure.Stt, error!!)
                } else {
                    onTranscript(text.orEmpty())
                }
            }
        }
    }

    private fun cancelTranscription() {
        sttGeneration++
        sttClient?.cancel()
        sttClient = null
    }

    private fun onTranscript(text: String) {
        deletePendingRecording()
        if (VoiceText.isEmptyTranscript(text)) {
            heardNothing(null)
            return
        }
        emptyStreak = 0
        showUserText(text)
        prepareAnswer()
        setPhase(Phase.Thinking)
        viewModel.sendVoice(text, this)
    }

    // endregion

    // region Answer

    private fun prepareAnswer() {
        chunker.reset()
        streamed.setLength(0)
        ttsForTurn = AppPrefs.ttsEnabled
        turnActive = true
        fallbackNotice = null
        if (ttsForTurn) player.begin() else player.stop()
        answerText.text = ""
    }

    override fun onVoiceDelta(piece: String) {
        if (destroyed || !turnActive) return
        streamed.append(piece)
        showAnswerText(VoiceText.displayText(streamed.toString()))
        if (ttsForTurn) {
            chunker.feed(piece).forEach { player.enqueue(it) }
        } else if (phase == Phase.Thinking) {
            setPhase(Phase.Speaking)
        }
    }

    override fun onVoiceDone(text: String) {
        if (destroyed || !turnActive) return
        turnActive = false
        // Non-streamed answers (or a final text longer than the deltas) are spoken in full.
        val already = streamed.toString()
        if (already.isEmpty()) {
            streamed.append(text)
            if (ttsForTurn) chunker.feed(text).forEach { player.enqueue(it) }
        }
        showAnswerText(VoiceText.displayText(streamed.toString().ifBlank { text }))
        if (ttsForTurn) {
            chunker.flush().forEach { player.enqueue(it) }
            player.endOfInput()
        } else {
            answerFinished()
        }
    }

    override fun onVoiceError(message: String) {
        if (destroyed || !turnActive) return
        turnActive = false
        player.stop()
        showError(Failure.Gateway, message)
    }

    override fun onSpeakingStarted() {
        if (phase == Phase.Thinking) setPhase(Phase.Speaking)
    }

    override fun onSpeakingDone() {
        if (phase == Phase.Thinking || phase == Phase.Speaking) answerFinished()
    }

    override fun onFallbackVoice(message: String) {
        if (destroyed) return
        fallbackNotice = message
        hint.text = message
    }

    override fun onInterrupted() {
        if (destroyed) return
        Diag.log("voice playback interrupted (audio focus)")
        if (turnActive) {
            turnActive = false
            viewModel.stopVoiceTurn(keepPartial = true)
        }
        setPhase(Phase.Idle)
    }

    private fun answerFinished() {
        setPhase(Phase.Idle)
        if (AppPrefs.voiceAutoListen) {
            // Short pause so the end of the speaker output is not recorded.
            main.postDelayed({
                if (!destroyed && phase == Phase.Idle && failure == Failure.None && !isFinishing) startListening()
            }, RELISTEN_DELAY_MS)
        }
    }

    /** Barge-in: silence the answer and stop the gateway turn, keeping what was heard. */
    private fun interruptAnswer() {
        player.stop()
        if (turnActive) {
            turnActive = false
            viewModel.stopVoiceTurn(keepPartial = true)
        }
    }

    // endregion

    // region Teardown

    private fun stopEverything(keepPartial: Boolean) {
        main.removeCallbacksAndMessages(null)
        recorder?.cancel()
        recorder = null
        cancelTranscription()
        deletePendingRecording()
        player.stop()
        if (turnActive) {
            turnActive = false
            viewModel.stopVoiceTurn(keepPartial)
        }
        if (!destroyed && phase != Phase.Error) setPhase(Phase.Idle)
    }

    private fun deletePendingRecording() {
        pendingRecording?.delete()
        pendingRecording = null
    }

    // endregion

    // region Rendering

    private fun setPhase(next: Phase) {
        phase = next
        if (next != Phase.Error) clearErrorViews()
        render()
    }

    private fun showError(kind: Failure, message: String) {
        recorder?.cancel()
        recorder = null
        failure = kind
        phase = Phase.Error
        errorText.text = message
        errorBox.visibility = View.VISIBLE
        val secondary = when (kind) {
            Failure.PermissionBlocked -> getString(R.string.voice_open_app_settings)
            Failure.Config, Failure.Stt -> getString(R.string.voice_open_settings)
            else -> null
        }
        errorSecondary.visibility = if (secondary != null) View.VISIBLE else View.GONE
        errorSecondary.text = secondary.orEmpty()
        render()
    }

    private fun clearError() {
        failure = Failure.None
        clearErrorViews()
    }

    private fun clearErrorViews() {
        if (phase != Phase.Error) failure = Failure.None
        errorBox.visibility = View.GONE
    }

    private fun render() {
        val (statusRes, hintRes) = when (phase) {
            Phase.Idle -> R.string.voice_status_idle to R.string.voice_hint_idle
            Phase.Listening -> R.string.voice_status_listening to R.string.voice_hint_listening
            Phase.Transcribing -> R.string.voice_status_thinking to R.string.voice_hint_transcribing
            Phase.Thinking -> R.string.voice_status_thinking to R.string.voice_hint_thinking
            Phase.Speaking -> R.string.voice_status_speaking to R.string.voice_hint_speaking
            Phase.Error -> R.string.voice_status_error to R.string.voice_hint_idle
        }
        val newStatus = getString(statusRes)
        if (status.text.toString() != newStatus) {
            status.text = newStatus
            status.alpha = 0.3f
            status.animate().alpha(1f).setDuration(180).start()
        }
        val notice = fallbackNotice
        if (phase == Phase.Speaking && notice != null) hint.text = notice else hint.setText(hintRes)
        wave.mode = when (phase) {
            Phase.Listening -> VoiceWaveView.Mode.Listening
            Phase.Transcribing, Phase.Thinking -> VoiceWaveView.Mode.Thinking
            Phase.Speaking -> VoiceWaveView.Mode.Speaking
            else -> VoiceWaveView.Mode.Idle
        }
        if (phase != Phase.Listening) wave.inputLevel = 0f
        orb.mode = when (phase) {
            Phase.Listening -> VoiceOrbView.Mode.Listening
            Phase.Transcribing, Phase.Thinking -> VoiceOrbView.Mode.Busy
            Phase.Speaking -> VoiceOrbView.Mode.Speaking
            else -> VoiceOrbView.Mode.Idle
        }
        orb.contentDescription = getString(
            when (phase) {
                Phase.Listening -> R.string.voice_mic_stop
                Phase.Thinking, Phase.Speaking, Phase.Transcribing -> R.string.voice_mic_interrupt
                else -> R.string.voice_mic_start
            }
        )
        lobster.mood = when (phase) {
            Phase.Transcribing, Phase.Thinking -> LobsterMood.Thinking
            Phase.Speaking -> LobsterMood.Happy
            else -> LobsterMood.Idle
        }
        cancelButton.visibility =
            if (phase == Phase.Listening || phase == Phase.Transcribing) View.VISIBLE else View.INVISIBLE
        updateBadge()
    }

    private fun updateBadge() {
        val mode = getString(
            when {
                !AppPrefs.ttsEnabled -> R.string.voice_mode_text_only
                AppPrefs.voiceAutoListen -> R.string.voice_mode_auto
                else -> R.string.voice_mode_manual
            }
        )
        badge.text = getString(R.string.voice_badge, mode, viewModel.activeConversationTitle())
    }

    /**
     * Lets the user resume an earlier conversation (or start a new one) without leaving
     * the voice screen. Whatever is in progress is stopped first.
     */
    private fun showConversationMenu() {
        val conversations = viewModel.conversations().take(CONVERSATION_MENU_MAX)
        val activeId = viewModel.activeConversationId()
        val popup = android.widget.PopupMenu(this, badge)
        popup.menu.add(0, MENU_NEW, 0, getString(R.string.chat_new_conversation))
        conversations.forEachIndexed { index, conversation ->
            val mark = if (conversation.id == activeId) "✓ " else ""
            popup.menu.add(0, index, index + 1, mark + conversation.title)
        }
        popup.setOnMenuItemClickListener { item ->
            val target = conversations.getOrNull(item.itemId)
            if (item.itemId != MENU_NEW && (target == null || target.id == activeId)) return@setOnMenuItemClickListener true
            stopEverything(keepPartial = true)
            if (item.itemId == MENU_NEW) viewModel.newConversation() else viewModel.switchConversation(target!!.id)
            showLastExchange()
            updateBadge()
            true
        }
        popup.show()
    }

    /** Shows the last question and answer of the active conversation (after a switch). */
    private fun showLastExchange() {
        val visible = viewModel.messages().filter {
            (it.role == "user" || it.role == "assistant") && !it.isToolActivity && !it.isError && it.text.isNotBlank()
        }
        val lastUser = visible.lastOrNull { it.role == "user" }
        if (lastUser == null) {
            userText.visibility = View.GONE
            answerText.visibility = View.GONE
            answerText.text = ""
            emptyText.visibility = View.VISIBLE
            return
        }
        showUserText(lastUser.text)
        visible.lastOrNull()?.takeIf { it.role == "assistant" }?.let {
            showAnswerText(VoiceText.displayText(it.text))
        }
    }

    private fun showUserText(text: String) {
        emptyText.visibility = View.GONE
        userText.visibility = View.VISIBLE
        userText.text = getString(R.string.voice_user_quote, text)
        answerText.visibility = View.GONE
        answerText.text = ""
    }

    private fun showAnswerText(text: String) {
        if (text.isEmpty()) return
        emptyText.visibility = View.GONE
        if (answerText.visibility != View.VISIBLE) {
            answerText.alpha = 0f
            answerText.animate().alpha(1f).setDuration(220).start()
        }
        answerText.visibility = View.VISIBLE
        // Long answers get a smaller size so more of them fits on screen.
        val size = if (text.length > LONG_ANSWER_CHARS) 18f else 22f
        if (answerTextSize != size) {
            answerTextSize = size
            answerText.textSize = size
        }
        answerText.text = text
        transcriptScroll.post { transcriptScroll.fullScroll(View.FOCUS_DOWN) }
    }

    // endregion
}
