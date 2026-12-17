package dev.bubbleclaw

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.text.method.LinkMovementMethod
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class ChatActivity : AppCompatActivity(), ChatViewModel.Listener {

    private lateinit var viewModel: ChatViewModel
    private lateinit var root: FrameLayout
    private lateinit var panel: LinearLayout
    private lateinit var headerRow: LinearLayout
    private lateinit var inputRow: LinearLayout
    private lateinit var contextCard: LinearLayout
    private lateinit var scroll: MaxHeightScrollView
    private lateinit var container: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var conversationTitle: TextView
    private lateinit var screenshotToggle: ImageButton
    private lateinit var attachButton: ImageButton
    private lateinit var input: EditText
    private lateinit var sendButton: ImageButton
    private lateinit var contextApp: TextView
    private lateinit var contextPage: TextView
    private lateinit var contextThumb: ImageView
    private lateinit var appIcon: ImageView
    private lateinit var mascotSlot: FrameLayout
    private lateinit var mascot: LobsterView
    private lateinit var headerDots: BouncingDotsView
    private lateinit var wave: VoiceWaveView

    /** Dictation (speech to text) in the composer; the answer stays a normal chat answer. */
    private enum class Dictation { Off, Listening, Transcribing }

    private var dictation = Dictation.Off
    private var recorder: VoiceRecorder? = null
    private val sttExecutor = Executors.newSingleThreadExecutor()
    @Volatile
    private var sttClient: SpeachesClient? = null
    private var sttGeneration = 0
    private var actionIcon = 0
    private var lastStreamLength = 0
    private var lastChunkAt = 0L
    private var lastChunkSize = 0

    private val dictationListener = object : VoiceRecorder.Listener {
        override fun onLevel(level: Float) {
            if (dictation == Dictation.Listening) wave.inputLevel = level
        }

        override fun onRecorded(result: VoiceRecorder.Result) {
            recorder = null
            if (isDestroyed || dictation != Dictation.Listening) {
                result.file.delete()
                return
            }
            val silent = !result.speechDetected && result.peakRms < 350.0
            if (result.durationMs < 400 || silent) {
                result.file.delete()
                endDictation()
                toast(getString(R.string.chat_heard_nothing))
                return
            }
            transcribe(result.file)
        }

        override fun onRecordError(message: String) {
            recorder = null
            if (isDestroyed) return
            endDictation()
            toast(message)
        }
    }

    private var renderedCount = -1
    private var renderedConversationId: String? = null
    /** Material "emphasized decelerate": fast start, long soft landing. */
    private val emphasized = android.view.animation.PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
    private val decelerate = android.view.animation.DecelerateInterpolator(2f)
    private var wasStreaming = false
    private val happyReset = Runnable {
        if (!viewModel.isStreaming) mascot.mood = LobsterMood.Idle
    }
    private var streamingView: TextView? = null
    private var thinkingView: ThinkingIndicatorView? = null
    private var contextInfo: ScreenContextInfo? = null
    private var currentImagePath: String? = null
    private var shimmer: ShimmerDrawable? = null
    private var closing = false

    /** Keyboard open: the composer must stay visible above it, messages shrink first. */
    private var imeVisible = false
    private lateinit var stripScroll: android.widget.HorizontalScrollView
    private lateinit var stripList: LinearLayout
    private var stripWanted = false
    private var stripSignature = ""
    private var stripVersion = 0
    private var stripRequest = 0
    private var reloadPicker: (() -> Unit)? = null
    /** Reads the conversation files off the main thread (strip and list). */
    private val listExecutor = Executors.newSingleThreadExecutor()

    private val pickAttachment = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        awaitingResult = false
        if (uri != null) importAttachment(uri)
    }

    /** True while the system picker or the mic permission dialog covers the panel. */
    private var awaitingResult = false

    private val contextListener: (ScreenContextInfo?) -> Unit = { info ->
        if (info != null) {
            contextInfo = info
            populateContext(info)
            if (!info.loading) viewModel.setContext(info)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Diag.log("chat activity create")
        setContentView(R.layout.activity_chat)
        runCatching { BubbleService.onChatOpened(this) }
        runCatching { WindowCompat.setDecorFitsSystemWindows(window, false) }
            .onFailure { Diag.log("decor fits failed: ${it.javaClass.simpleName}") }
        runCatching {
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            window.setDimAmount(0f)
            window.setWindowAnimations(0)
        }.onFailure { Diag.log("window styling failed: ${it.javaClass.simpleName}") }

        root = findViewById(R.id.chat_root)
        panel = findViewById(R.id.chat_panel)
        headerRow = findViewById(R.id.header_row)
        inputRow = findViewById(R.id.input_row)
        contextCard = findViewById(R.id.context_card)
        stripScroll = findViewById(R.id.conversation_strip_scroll)
        stripList = findViewById(R.id.conversation_strip)
        scroll = findViewById(R.id.scroll)
        container = findViewById(R.id.messages_container)
        statusText = findViewById(R.id.status_text)
        conversationTitle = findViewById(R.id.conversation_title)
        screenshotToggle = findViewById(R.id.screenshot_toggle)
        attachButton = findViewById(R.id.attach_button)
        input = findViewById(R.id.input)
        sendButton = findViewById(R.id.send_button)
        contextApp = findViewById(R.id.context_app)
        contextPage = findViewById(R.id.context_page)
        contextThumb = findViewById(R.id.context_thumb)
        appIcon = findViewById(R.id.app_icon)
        mascotSlot = findViewById(R.id.mascot_slot)
        headerDots = findViewById(R.id.header_dots)
        wave = findViewById(R.id.chat_wave)
        // While the answer streams, the waves pulse with the incoming text.
        wave.outputLevel = { streamLevel() }

        if (savedInstanceState == null) {
            panel.alpha = 0f
            panel.translationY = dp(ENTRANCE_SLIDE_DP).toFloat()
            panel.scaleX = ENTRANCE_SCALE
            panel.scaleY = ENTRANCE_SCALE
            root.alpha = 0f
        }

        shimmer = ShimmerDrawable().also { contextCard.foreground = it }

        mascot = LobsterView(this)
        mascotSlot.addView(
            mascot,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // The panel always sits at the bottom of the screen: the field stays under the thumb
        // (and right above the keyboard once it opens). The bubble parks at the top center.
        val panelParams = panel.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        panelParams.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        // Leave room for the parked bubble above the panel when it grows tall.
        panelParams.topMargin = dp(88)
        panelParams.bottomMargin = dp(12)
        panelParams.leftMargin = dp(16)
        panelParams.rightMargin = dp(16)
        panel.layoutParams = panelParams
        panel.setOnClickListener { }
        contextCard.setOnClickListener { showFullScreen(currentImagePath) }
        runCatching { BubbleService.sinkBubble() }

        root.setOnClickListener { closePanel() }

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val system = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(0, system.top, 0, maxOf(system.bottom, ime.bottom))
            val keyboard = insets.isVisible(WindowInsetsCompat.Type.ime())
            val opened = keyboard && !imeVisible
            imeVisible = keyboard
            updateStripVisibility()
            view.post {
                updatePanelGeometry()
                // Keep the latest message in sight right above the field being typed in.
                if (opened) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
            }
            insets
        }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updatePanelGeometry()
        }

        viewModel = ChatViewModel.get(this)
        // Reopening after a pause starts a new (saved) conversation, see SessionPolicy.
        if (savedInstanceState == null) viewModel.startFreshIfIdle(keepUnreadAnswer = true)
        conversationTitle.setOnClickListener { showConversationPicker() }
        findViewById<TextView>(R.id.new_conversation_button).setOnClickListener {
            viewModel.newConversation()
        }
        screenshotToggle.setOnClickListener {
            AppPrefs.sendScreenshot = !AppPrefs.sendScreenshot
            updateComposerToggles()
        }
        attachButton.setOnClickListener {
            awaitingResult = true
            pickAttachment.launch("image/*")
        }
        ContextHolder.addListener(contextListener)
        contextInfo = resolveContext()
        populateContext(contextInfo)
        if (contextInfo != null && contextInfo?.loading == false) {
            viewModel.setContext(contextInfo)
        }

        findViewById<TextView>(R.id.close_button).setOnClickListener { closePanel() }
        findViewById<ImageButton>(R.id.retake_context).setOnClickListener { captureContext() }
        contextThumb.setOnClickListener {
            if (currentImagePath != null) showFullScreen(currentImagePath) else captureContext()
        }
        findViewById<ImageButton>(R.id.voice_mode_button).setOnClickListener {
            Diag.log("chat -> voice")
            cancelDictation()
            runCatching { startActivity(VoiceActivity.intent(this, autoListen = true)) }
            closePanel()
        }
        sendButton.setOnClickListener { onActionTap() }
        input.doAfterTextChanged { updateActionButton() }
        input.setOnEditorActionListener { _, actionId, event ->
            val enter = event != null &&
                event.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEND || (enter && event?.isShiftPressed != true)) {
                submit()
                true
            } else {
                false
            }
        }

        viewModel.attach(this)
        render()
        if (savedInstanceState == null) {
            playPanelEntrance()
        } else {
            panel.alpha = 1f
            panel.translationY = 0f
            panel.scaleX = 1f
            panel.scaleY = 1f
            root.alpha = 1f
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        closePanel()
    }

    /**
     * Opening: the veil fades in, the panel rises from the bottom while it settles to full
     * size, then its sections (header, strip, context, messages, composer) follow in a
     * short cascade. Rendered on a hardware layer so the glass panel and its shadow do not
     * redraw every frame.
     */
    private fun playPanelEntrance() {
        // Wait for the first real layout so the panel is measured with its messages.
        panel.post {
            if (isFinishing || isDestroyed) return@post
            root.animate().alpha(1f).setDuration(220).setInterpolator(decelerate).start()
            panel.pivotX = panel.width / 2f
            panel.pivotY = panel.height.toFloat()
            panel.animate().cancel()
            panel.animate()
                .alpha(1f)
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setStartDelay(40)
                .setDuration(340)
                .setInterpolator(emphasized)
                .withLayer()
                .start()
            var delay = 90L
            for (i in 0 until panel.childCount) {
                val section = panel.getChildAt(i)
                if (section.visibility != View.VISIBLE) continue
                section.alpha = 0f
                section.translationY = dp(10).toFloat()
                section.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setStartDelay(delay)
                    .setDuration(260)
                    .setInterpolator(decelerate)
                    .start()
                delay += 35L
            }
        }
    }

    fun requestCloseFromBubble() {
        closePanel()
    }

    private fun closePanel() {
        if (closing) return
        closing = true
        if (!::panel.isInitialized) {
            runCatching { finish() }
            return
        }
        // Not on screen: animations may never run, close right away.
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            finish()
            overridePendingTransition(0, 0)
            return
        }
        // Safety net in case the end action never fires.
        panel.postDelayed({ if (!isFinishing && !isDestroyed) finish() }, CLOSE_FALLBACK_MS)
        panel.animate().cancel()
        root.animate().alpha(0f).setStartDelay(60).setDuration(160).start()
        panel.animate()
            .alpha(0f)
            .translationY(dp(ENTRANCE_SLIDE_DP / 2).toFloat())
            .scaleX(ENTRANCE_SCALE)
            .scaleY(ENTRANCE_SCALE)
            .setStartDelay(0)
            .setDuration(180)
            .setInterpolator(android.view.animation.AccelerateInterpolator(1.5f))
            .withLayer()
            .withEndAction {
                finish()
                overridePendingTransition(0, 0)
            }
            .start()
    }

    override fun onStop() {
        super.onStop()
        // The microphone is only used while the panel is in front.
        if (!isChangingConfigurations) cancelDictation()
        // Home, app switch or screen off: a floating panel has no place in the background
        // (the bubble would keep trying to close a hidden panel). The conversation and any
        // answer in progress live in the engine, the next tap reopens them.
        if (!isChangingConfigurations && !awaitingResult && !isFinishing) {
            Diag.log("chat panel left the screen, closing")
            closing = true
            finish()
            overridePendingTransition(0, 0)
        }
    }

    override fun onDestroy() {
        Diag.log("chat activity destroy")
        cancelDictation()
        sttExecutor.shutdownNow()
        listExecutor.shutdownNow()
        val rotating = isChangingConfigurations
        runCatching { BubbleService.onChatClosed(this, keepPendingCapture = rotating) }
        runCatching { BubbleService.restoreBubble(restorePosition = !rotating) }
        runCatching { ContextHolder.removeListener(contextListener) }
        runCatching { shimmer?.stop() }
        runCatching {
            if (::mascot.isInitialized) {
                mascot.removeCallbacks(happyReset)
                mascot.animate().cancel()
            }
        }
        runCatching { if (::viewModel.isInitialized) viewModel.detach(this) }
        super.onDestroy()
    }

    override fun onChanged() {
        render()
    }

    private fun resolveContext(): ScreenContextInfo? {
        ContextHolder.get()?.let { return it }
        val summary = intent.getStringExtra(BubbleService.EXTRA_CONTEXT)
        val image = intent.getStringExtra(BubbleService.EXTRA_IMAGE_PATH)
        val thumb = intent.getStringExtra(BubbleService.EXTRA_THUMB_PATH)
        if (summary == null && image == null && thumb == null) return null
        val time = SimpleDateFormat("HH:mm", Locale.FRANCE).format(Date())
        return ScreenContextInfo(
            appName = null,
            page = null,
            windowTitle = summary,
            time = time,
            imagePath = image,
            thumbPath = thumb,
            width = 0,
            height = 0,
            visibleText = null,
            accessibilityMissing = false
        )
    }

    private fun populateContext(info: ScreenContextInfo?) {
        if (info == null) {
            shimmer?.stop()
            contextCard.foreground = null
            contextApp.text = "Contexte indisponible"
            contextPage.text = getString(R.string.chat_capture_tap)
            showCapturePlaceholder()
            appIcon.setImageResource(R.drawable.ic_launcher)
            currentImagePath = null
            return
        }
        if (info.loading) {
            contextApp.text = getString(R.string.chat_capture_loading)
            contextPage.text = info.page?.takeIf { it.isNotBlank() }
                ?: info.windowTitle?.takeIf { it.isNotBlank() }
                ?: getString(R.string.chat_capture_preparing)
            contextThumb.visibility = View.GONE
            currentImagePath = null
            shimmer?.let {
                contextCard.foreground = it
                it.start()
            }
            return
        }
        shimmer?.stop()
        contextCard.foreground = null
        contextApp.text = info.appName?.takeIf { it.isNotBlank() } ?: "Application inconnue"
        contextPage.text = when {
            info.accessibilityMissing -> "Service d'accessibilité désactivé — active-le dans les réglages."
            else -> info.page?.takeIf { it.isNotBlank() }
                ?: info.windowTitle?.takeIf { it.isNotBlank() }
                ?: "Fenêtre active"
        }
        currentImagePath = info.imagePath ?: info.thumbPath

        val packageName = info.appPackage
        if (!packageName.isNullOrBlank()) {
            runCatching {
                appIcon.setImageDrawable(packageManager.getApplicationIcon(packageName))
            }.onFailure { appIcon.setImageResource(R.drawable.ic_launcher) }
        } else {
            appIcon.setImageResource(R.drawable.ic_launcher)
        }

        val thumbPath = info.thumbPath
        val thumb = thumbPath?.let { runCatching { BitmapFactory.decodeFile(it) }.getOrNull() }
        if (thumb != null) {
            contextThumb.visibility = View.VISIBLE
            contextThumb.imageTintList = null
            contextThumb.scaleType = ImageView.ScaleType.CENTER_CROP
            contextThumb.setPadding(0, 0, 0, 0)
            contextThumb.contentDescription = getString(R.string.screenshot_fullscreen)
            contextThumb.setImageBitmap(thumb)
        } else {
            showCapturePlaceholder()
        }
    }

    /** No screenshot yet: the thumbnail slot becomes a camera button. */
    private fun showCapturePlaceholder() {
        contextThumb.visibility = View.VISIBLE
        contextThumb.setImageResource(R.drawable.ic_camera)
        contextThumb.imageTintList = android.content.res.ColorStateList.valueOf(
            ContextCompat.getColor(this, R.color.coral_light)
        )
        contextThumb.scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = dp(8)
        contextThumb.setPadding(pad, pad, pad, pad)
        contextThumb.contentDescription = getString(R.string.chat_retake_context)
    }

    private fun submit() {
        val text = input.text.toString()
        if (text.isBlank() || viewModel.isStreaming) return
        input.setText("")
        viewModel.send(text)
    }

    private fun captureContext() {
        val reader = ScreenReaderService.instance
        if (reader == null) {
            android.widget.Toast.makeText(
                this,
                getString(R.string.chat_context_unavailable),
                android.widget.Toast.LENGTH_LONG
            ).show()
            return
        }
        val button = findViewById<ImageButton>(R.id.retake_context)
        button.isEnabled = false
        // Hide the panel, the keyboard and the bubble for a moment so the screenshot shows
        // the app behind the chat rather than the chat itself.
        runCatching {
            getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(input.windowToken, 0)
        }
        root.animate().cancel()
        root.alpha = 0f
        runCatching { BubbleService.setBubbleHidden(true) }
        root.postDelayed({ captureNow(reader, button) }, 220)
        // Safety net: never leave the panel invisible if the capture callback is lost.
        root.postDelayed({
            if (!isDestroyed && root.alpha == 0f) {
                runCatching { BubbleService.setBubbleHidden(false) }
                root.alpha = 1f
                button.isEnabled = true
            }
        }, 5_000)
    }

    private fun captureNow(reader: ScreenReaderService, button: ImageButton) {
        reader.capture { capture ->
            runOnUiThread {
                runCatching { BubbleService.setBubbleHidden(false) }
                if (isFinishing || isDestroyed) return@runOnUiThread
                root.animate().alpha(1f).setDuration(180).start()
                button.isEnabled = true
                if (capture == null) {
                    android.widget.Toast.makeText(
                        this,
                        getString(R.string.chat_context_unavailable),
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                    return@runOnUiThread
                }
                val directory = java.io.File(cacheDir, "captures").apply { mkdirs() }
                val stamp = System.currentTimeMillis()
                val imageFile = java.io.File(directory, "capture_$stamp.jpg")
                val thumbFile = java.io.File(directory, "capture_${stamp}_thumb.jpg")
                runCatching {
                    imageFile.writeBytes(capture.jpeg)
                    thumbFile.writeBytes(jpegOf(capture.thumbnail))
                }
                val info = ScreenContextInfo(
                    appName = reader.foregroundAppName,
                    page = reader.currentPageUrl(),
                    windowTitle = reader.currentWindowTitle,
                    time = SimpleDateFormat("HH:mm", Locale.FRANCE).format(Date()),
                    imagePath = imageFile.takeIf { it.exists() }?.absolutePath,
                    thumbPath = thumbFile.takeIf { it.exists() }?.absolutePath,
                    width = capture.bitmap.width,
                    height = capture.bitmap.height,
                    visibleText = if (AppPrefs.includeVisibleText) reader.visibleTextDigest() else null,
                    accessibilityMissing = false,
                    appPackage = reader.foregroundAppPackage
                )
                viewModel.setPendingContext(info)
                populateContext(info)
                android.widget.Toast.makeText(
                    this,
                    getString(R.string.chat_context_attached),
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun jpegOf(bitmap: android.graphics.Bitmap): ByteArray {
        val stream = java.io.ByteArrayOutputStream()
        bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, stream)
        return stream.toByteArray()
    }

    private fun render() {
        val messages = viewModel.messages()
        // Rebuild on a new message, and on a conversation switch even when both threads
        // have the same number of messages.
        val conversationId = viewModel.activeConversationId()
        val sameConversation = conversationId == renderedConversationId
        var smoothScroll = false
        if (sameConversation && renderedCount > 0 && messages.size > renderedCount) {
            // New messages in the thread on screen: append them only, the rest stays put.
            val replacesStream = streamingView != null
            removeTransient(streamingView)
            removeTransient(thinkingView)
            streamingView = null
            thinkingView = null
            val first = container.childCount
            for (message in messages.subList(renderedCount, messages.size)) addMessageView(message)
            for (i in first until container.childCount) {
                val view = container.getChildAt(i)
                // The final answer takes the place of the streamed text already on screen.
                val isAnswer = (view as? LinearLayout)?.gravity?.and(Gravity.START) == Gravity.START
                if (!(replacesStream && isAnswer)) animateIn(view, (i - first) * 45L)
            }
            renderedCount = messages.size
            smoothScroll = true
        } else if (messages.size != renderedCount || !sameConversation) {
            // First message of an empty thread: it appears like the following ones.
            val firstMessages = sameConversation && renderedCount == 0 && messages.isNotEmpty()
            renderedConversationId = conversationId
            container.removeAllViews()
            if (messages.isEmpty()) addEmptyState()
            for (message in messages) addMessageView(message)
            if (firstMessages) {
                for (i in 0 until container.childCount) animateIn(container.getChildAt(i), i * 45L)
                smoothScroll = true
            }
            renderedCount = messages.size
            streamingView = null
            thinkingView = null
        }

        if (viewModel.isStreaming) {
            val text = viewModel.streamingText
            if (text.isBlank()) {
                removeTransient(streamingView)
                streamingView = null
                if (thinkingView == null) {
                    thinkingView = addThinkingBubble().also { indicator ->
                        (indicator.parent as? View)?.let { animateIn(it, 120L) }
                    }
                    smoothScroll = true
                }
            } else {
                removeTransient(thinkingView)
                thinkingView = null
                val view = streamingView
                if (view == null || view.parent == null) {
                    streamingView = addAssistantBubble(text).also { bubble ->
                        (bubble.parent as? View)?.let { animateIn(it, 0L) }
                    }
                    smoothScroll = true
                } else {
                    applyAssistantText(view, text)
                }
            }
        } else {
            removeTransient(streamingView)
            streamingView = null
            removeTransient(thinkingView)
            thinkingView = null
        }
        headerDots.visibility =
            if (viewModel.isStreaming && viewModel.streamingText.isBlank()) View.VISIBLE
            else View.GONE

        conversationTitle.text = "${viewModel.activeConversationTitle()} ▾"
        refreshStripIfNeeded()
        updateComposerToggles()
        statusText.text = viewModel.status
        statusText.setTextColor(
            ContextCompat.getColor(
                this,
                if (viewModel.status == "Injoignable") R.color.danger else R.color.success
            )
        )
        trackStream()
        updateActionButton()
        updateWave()

        if (viewModel.isStreaming) {
            mascot.mood = LobsterMood.Thinking
            wasStreaming = true
        } else if (wasStreaming) {
            mascot.mood = LobsterMood.Happy
            wasStreaming = false
            mascot.removeCallbacks(happyReset)
            mascot.postDelayed(happyReset, 1600)
        } else if (mascot.mood == LobsterMood.Thinking) {
            mascot.mood = LobsterMood.Idle
        }

        adjustScroll(smoothScroll)
    }

    /** Removes a streaming/thinking bubble together with its row. */
    private fun removeTransient(view: View?) {
        val row = view?.parent as? View ?: return
        if (row.parent === container) container.removeView(row) else (view.parent as? ViewGroup)?.removeView(view)
    }

    /** New message: fades in while sliding up a little. */
    private fun animateIn(view: View, delay: Long) {
        view.alpha = 0f
        view.translationY = dp(14).toFloat()
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .setStartDelay(delay)
            .setDuration(280)
            .setInterpolator(decelerate)
            .start()
    }

    // region Composer action, dictation and waves

    private fun onActionTap() {
        when {
            dictation == Dictation.Listening -> recorder?.stop()
            dictation == Dictation.Transcribing -> cancelDictation()
            viewModel.isStreaming -> viewModel.cancel()
            input.text.isNotBlank() -> submit()
            else -> startDictation()
        }
    }

    /** Single round button: mic when the field is empty, send with text, stop while busy. */
    private fun updateActionButton() {
        if (!::viewModel.isInitialized) return
        val live = dictation == Dictation.Listening
        val icon = when {
            dictation != Dictation.Off || viewModel.isStreaming -> R.drawable.ic_stop
            input.text.isNotBlank() -> R.drawable.ic_send
            else -> R.drawable.ic_mic
        }
        sendButton.setBackgroundResource(if (live) R.drawable.bg_chat_action_live else R.drawable.bg_chat_action)
        sendButton.imageTintList = android.content.res.ColorStateList.valueOf(
            ContextCompat.getColor(this, if (live) R.color.text_primary else R.color.ink)
        )
        sendButton.alpha = if (dictation == Dictation.Transcribing) 0.6f else 1f
        sendButton.contentDescription = getString(
            when {
                dictation != Dictation.Off -> R.string.chat_dictate_stop
                viewModel.isStreaming -> R.string.chat_cancel
                input.text.isNotBlank() -> R.string.chat_send
                else -> R.string.chat_dictate
            }
        )
        if (icon != actionIcon) {
            val first = actionIcon == 0
            actionIcon = icon
            sendButton.setImageResource(icon)
            if (!first) {
                sendButton.scaleX = 0.7f
                sendButton.scaleY = 0.7f
                sendButton.animate().scaleX(1f).scaleY(1f).setDuration(220)
                    .setInterpolator(android.view.animation.OvershootInterpolator(2.5f)).start()
            }
        }
    }

    private fun updateWave() {
        wave.mode = when {
            dictation == Dictation.Listening -> VoiceWaveView.Mode.Listening
            dictation == Dictation.Transcribing -> VoiceWaveView.Mode.Thinking
            viewModel.isStreaming && viewModel.streamingText.isBlank() -> VoiceWaveView.Mode.Thinking
            viewModel.isStreaming -> VoiceWaveView.Mode.Speaking
            else -> VoiceWaveView.Mode.Idle
        }
        if (dictation != Dictation.Listening) wave.inputLevel = 0f
    }

    /** Remembers when and how much text arrived, to make the waves pulse with the stream. */
    private fun trackStream() {
        if (!viewModel.isStreaming) {
            lastStreamLength = 0
            return
        }
        val length = viewModel.streamingText.length
        if (length > lastStreamLength) {
            lastChunkSize = length - lastStreamLength
            lastChunkAt = System.currentTimeMillis()
        }
        lastStreamLength = length
    }

    private fun streamLevel(): Float {
        if (lastChunkAt == 0L) return 0f
        val age = (System.currentTimeMillis() - lastChunkAt).toFloat()
        val burst = 0.35f + minOf(0.55f, lastChunkSize / 24f)
        return (burst * kotlin.math.exp(-age / 420f)).coerceIn(0f, 1f)
    }

    private fun startDictation() {
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            awaitingResult = true
            androidx.core.app.ActivityCompat.requestPermissions(
                this,
                arrayOf(android.Manifest.permission.RECORD_AUDIO),
                REQUEST_DICTATION
            )
            return
        }
        SpeachesClient.validateBaseUrl(AppPrefs.speachesUrl)?.let {
            toast(it)
            return
        }
        runCatching {
            getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(input.windowToken, 0)
        }
        Diag.log("chat dictation start")
        val next = VoiceRecorder(File(cacheDir, "voice/dictation"), dictationListener)
        recorder = next
        next.start()
        dictation = Dictation.Listening
        input.isEnabled = false
        input.hint = getString(R.string.chat_listening_hint)
        updateActionButton()
        updateWave()
    }

    private fun transcribe(file: File) {
        dictation = Dictation.Transcribing
        input.hint = getString(R.string.chat_transcribing_hint)
        updateActionButton()
        updateWave()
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
            } finally {
                file.delete()
            }
            runOnUiThread {
                if (isDestroyed || generation != sttGeneration) return@runOnUiThread
                sttClient = null
                endDictation()
                when {
                    error != null -> toast(error!!)
                    VoiceText.isEmptyTranscript(text) -> toast(getString(R.string.chat_heard_nothing))
                    else -> insertTranscript(text!!.trim())
                }
            }
        }
    }

    /** Puts the transcript in the field and, by default, sends it as a normal message. */
    private fun insertTranscript(text: String) {
        val current = input.text.toString().trim()
        val combined = if (current.isEmpty()) text else "$current $text"
        input.setText(combined)
        input.setSelection(combined.length)
        if (AppPrefs.dictationAutoSend && !viewModel.isStreaming) submit()
    }

    private fun endDictation() {
        dictation = Dictation.Off
        input.isEnabled = true
        input.hint = getString(R.string.chat_hint)
        if (::wave.isInitialized) wave.inputLevel = 0f
        updateActionButton()
        if (::wave.isInitialized) updateWave()
    }

    private fun cancelDictation() {
        recorder?.cancel()
        recorder = null
        sttGeneration++
        sttClient?.cancel()
        sttClient = null
        if (dictation != Dictation.Off && !isDestroyed) endDictation()
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_DICTATION) return
        awaitingResult = false
        if (grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            startDictation()
        } else {
            toast(getString(R.string.chat_mic_denied))
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    // endregion

    // region Conversations: switcher strip, list, rename and delete

    /** Rebuilds the strip only when what it shows may have changed (cheap check per render). */
    private fun refreshStripIfNeeded() {
        val signature = viewModel.activeConversationId() + "|" +
            viewModel.activeConversationTitle() + "|" + viewModel.messages().isEmpty() + "|" + stripVersion
        if (signature == stripSignature) return
        stripSignature = signature
        val request = ++stripRequest
        loadConversations { list -> if (request == stripRequest) buildStrip(list) }
    }

    /** Reads the conversation list off the main thread and delivers it on the main thread. */
    private fun loadConversations(done: (List<ConversationStore.ConversationMeta>) -> Unit) {
        runCatching {
            listExecutor.execute {
                val list = runCatching { viewModel.conversations() }.getOrDefault(emptyList())
                runOnUiThread { if (!isDestroyed) done(list) }
            }
        } // Rejected once the panel is being destroyed: nothing to show anymore.
    }

    private fun buildStrip(conversations: List<ConversationStore.ConversationMeta>) {
        stripList.removeAllViews()
        // Nothing to switch to: keep the panel compact.
        stripWanted = conversations.size > 1
        updateStripVisibility()
        if (!stripWanted) return
        val activeId = viewModel.activeConversationId()
        var activeChip: View? = null
        for (conversation in conversations.take(STRIP_MAX)) {
            val active = conversation.id == activeId
            val chip = stripChip(chipLabel(conversation), active).apply {
                contentDescription = conversation.title
                setOnClickListener { switchTo(conversation) }
                setOnLongClickListener {
                    showConversationOptions(conversation, onChanged = null)
                    true
                }
            }
            stripList.addView(chip)
            if (active) activeChip = chip
        }
        stripList.addView(
            stripChip(getString(R.string.chat_conversation_all), active = false).apply {
                contentDescription = getString(R.string.chat_conversation_all_description)
                setOnClickListener { showConversationPicker() }
            }
        )
        val target = activeChip
        stripScroll.post {
            if (target == null) {
                stripScroll.scrollTo(0, 0)
            } else {
                // Keep the active chip in sight, slightly inset from the left edge.
                stripScroll.smoothScrollTo(maxOf(0, target.left - dp(24)), 0)
            }
        }
    }

    private fun chipLabel(conversation: ConversationStore.ConversationMeta): String =
        (if (conversation.hasVoice) "🎙 " else "") + conversation.title

    private fun stripChip(label: String, active: Boolean): TextView = TextView(this).apply {
        text = label
        textSize = 13f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        maxWidth = dp(170)
        gravity = Gravity.CENTER
        minHeight = dp(34)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        isClickable = true
        isFocusable = true
        isSelected = active
        setBackgroundResource(if (active) R.drawable.bg_composer_toggle_on else R.drawable.bg_composer_toggle_off)
        setTextColor(
            ContextCompat.getColor(this@ChatActivity, if (active) R.color.coral_light else R.color.text_primary)
        )
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(6) }
    }

    private fun updateStripVisibility() {
        // While typing the strip folds away: the field and the last messages matter more.
        val visibility = if (stripWanted && !imeVisible) View.VISIBLE else View.GONE
        if (stripScroll.visibility != visibility) stripScroll.visibility = visibility
    }

    private fun switchTo(conversation: ConversationStore.ConversationMeta) {
        if (conversation.id == viewModel.activeConversationId()) return
        cancelDictation()
        viewModel.switchConversation(conversation.id)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun invalidateConversationList() {
        stripVersion++
        refreshStripIfNeeded()
    }

    private fun showConversationPicker() {
        val dialog = Dialog(this, R.style.Theme_BubbleClaw_Dialog)
        val view = layoutInflater.inflate(R.layout.dialog_conversations, null)
        dialog.setContentView(view)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setDimAmount(0.35f)
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.9f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )

        val scrollView = view.findViewById<MaxHeightScrollView>(R.id.conversation_scroll)
        scrollView.maxHeight = (resources.displayMetrics.heightPixels * 0.5f).toInt()
        val list = view.findViewById<LinearLayout>(R.id.conversation_list)
        val search = view.findViewById<EditText>(R.id.conversation_search)
        val noResult = view.findViewById<TextView>(R.id.conversation_no_result)
        var all = emptyList<ConversationStore.ConversationMeta>()

        fun fill() {
            list.removeAllViews()
            val shown = ConversationStore.filter(all, search.text.toString())
            noResult.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
            val now = System.currentTimeMillis()
            shown.forEachIndexed { index, conversation ->
                list.addView(conversationRow(conversation, now, dialog) { reload() })
                if (index < shown.lastIndex) {
                    list.addView(
                        View(this).apply {
                            setBackgroundColor(ContextCompat.getColor(this@ChatActivity, R.color.panel_high))
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
                        }
                    )
                }
            }
        }
        reloadPicker = {
            loadConversations { loaded ->
                if (dialog.isShowing) {
                    all = loaded
                    // Search only helps once the list gets long.
                    if (loaded.size > SEARCH_FROM) search.visibility = View.VISIBLE
                    fill()
                }
            }
        }
        search.doAfterTextChanged { fill() }
        dialog.setOnDismissListener { reloadPicker = null }

        view.findViewById<TextView>(R.id.conversation_dialog_close)
            .setOnClickListener { dialog.dismiss() }
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.conversation_new_button)
            .setOnClickListener {
                cancelDictation()
                viewModel.newConversation()
                dialog.dismiss()
            }
        dialog.show()
        reload()
    }

    private fun reload() {
        reloadPicker?.invoke()
    }

    private fun conversationRow(
        conversation: ConversationStore.ConversationMeta,
        now: Long,
        dialog: Dialog,
        onChanged: () -> Unit
    ): View {
        val active = conversation.id == viewModel.activeConversationId()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(10), dp(0), dp(10))
            isClickable = true
            isFocusable = true
            setBackgroundResource(selectableItemBackground())
        }
        row.addView(
            TextView(this).apply {
                text = if (active) "✓" else if (conversation.hasVoice) "🎙" else ""
                width = dp(26)
                setTextColor(ContextCompat.getColor(this@ChatActivity, R.color.coral_light))
                textSize = if (active) 16f else 13f
                gravity = Gravity.CENTER
            }
        )
        val labels = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleLine.addView(
            TextView(this).apply {
                text = conversation.title
                setTextColor(
                    ContextCompat.getColor(this@ChatActivity, if (active) R.color.coral_light else R.color.text_primary)
                )
                textSize = 15f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        titleLine.addView(
            TextView(this).apply {
                text = RelativeTime.format(conversation.updatedAt, now)
                setTextColor(ContextCompat.getColor(this@ChatActivity, R.color.text_secondary))
                textSize = 11f
                setPadding(dp(8), 0, 0, 0)
            }
        )
        labels.addView(titleLine)
        labels.addView(
            TextView(this).apply {
                text = conversation.preview.ifBlank { getString(R.string.chat_conversation_empty_preview) }
                setTextColor(ContextCompat.getColor(this@ChatActivity, R.color.text_secondary))
                textSize = 12.5f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            }
        )
        row.addView(labels)
        row.addView(
            TextView(this).apply {
                text = "⋮"
                textSize = 20f
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(this@ChatActivity, R.color.text_secondary))
                setBackgroundResource(selectableItemBackground())
                contentDescription = getString(R.string.chat_conversation_options, conversation.title)
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(44))
                setOnClickListener { showConversationOptions(conversation, onChanged) }
            }
        )
        row.setOnClickListener {
            switchTo(conversation)
            dialog.dismiss()
        }
        row.setOnLongClickListener {
            showConversationOptions(conversation, onChanged)
            true
        }
        return row
    }

    /** Rename / delete menu, shared by the strip (long press) and the full list (⋮). */
    private fun showConversationOptions(
        conversation: ConversationStore.ConversationMeta,
        onChanged: (() -> Unit)?
    ) {
        val items = arrayOf(getString(R.string.chat_conversation_rename), getString(R.string.chat_delete_conversation))
        AlertDialog.Builder(this)
            .setTitle(conversation.title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showRenameDialog(conversation, onChanged)
                    1 -> confirmDelete(conversation, onChanged)
                }
            }
            .show()
    }

    private fun showRenameDialog(
        conversation: ConversationStore.ConversationMeta,
        onChanged: (() -> Unit)?
    ) {
        val field = EditText(this).apply {
            setText(conversation.title)
            setSelectAllOnFocus(true)
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val frame = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(field)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.chat_conversation_rename_title)
            .setView(frame)
            .setNegativeButton(R.string.chat_delete_no, null)
            .setPositiveButton(R.string.chat_conversation_rename_ok) { _, _ ->
                viewModel.renameConversation(conversation.id, field.text.toString()) {
                    if (!isDestroyed) {
                        invalidateConversationList()
                        onChanged?.invoke()
                    }
                }
            }
            .create()
        dialog.setOnShowListener {
            field.requestFocus()
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        }
        dialog.show()
    }

    private fun confirmDelete(
        conversation: ConversationStore.ConversationMeta,
        onChanged: (() -> Unit)?
    ) {
        AlertDialog.Builder(this)
            .setMessage(R.string.chat_delete_confirm)
            .setNegativeButton(R.string.chat_delete_no, null)
            .setPositiveButton(R.string.chat_delete_yes) { _, _ ->
                viewModel.deleteConversation(conversation.id)
                invalidateConversationList()
                onChanged?.invoke()
            }
            .show()
    }

    // endregion

    private fun selectableItemBackground(): Int {
        val typed = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, typed, true)
        return typed.resourceId
    }

    private fun updateComposerToggles() {
        if (!::viewModel.isInitialized) return
        val sendScreenshot = AppPrefs.sendScreenshot
        screenshotToggle.isSelected = sendScreenshot
        screenshotToggle.contentDescription = getString(
            if (sendScreenshot) R.string.chat_send_screenshot_on else R.string.chat_send_screenshot_off
        )
        if (::attachButton.isInitialized) {
            attachButton.isSelected = viewModel.hasPendingAttachment()
        }
    }

    private fun importAttachment(uri: Uri) {
        Thread {
            val bitmap = decodeAttachment(uri)
            if (bitmap == null) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(
                        this,
                        getString(R.string.chat_attachment_unsupported),
                        Toast.LENGTH_LONG
                    ).show()
                }
                return@Thread
            }
            val scaled = scaleToMaxWidth(bitmap, 1080)
            if (scaled !== bitmap) bitmap.recycle()
            val directory = java.io.File(cacheDir, "attachments").apply { mkdirs() }
            val target = java.io.File(directory, "attach_${System.currentTimeMillis()}.jpg")
            val written = runCatching {
                target.outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            }.getOrDefault(false)
            scaled.recycle()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (written && target.exists()) {
                    viewModel.setPendingAttachment(target.absolutePath)
                    updateComposerToggles()
                    Toast.makeText(this, getString(R.string.chat_attachment_added), Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, getString(R.string.chat_attachment_failed), Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun decodeAttachment(uri: Uri): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (bounds.outWidth > 0 && bounds.outWidth / sample > 2160) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    }.getOrNull()

    private fun scaleToMaxWidth(source: Bitmap, maxWidth: Int): Bitmap {
        if (source.width <= maxWidth) return source
        val ratio = maxWidth.toFloat() / source.width
        val height = (source.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, maxWidth, height, true)
    }

    private fun addEmptyState() {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(12), dp(22), dp(12), dp(22))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val slot = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(96))
        }
        slot.addView(
            LobsterView(this).apply { mood = LobsterMood.Idle },
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        column.addView(slot)
        column.addView(
            TextView(this).apply {
                text = getString(R.string.chat_empty_welcome)
                setTextColor(ContextCompat.getColor(this@ChatActivity, R.color.text_secondary))
                textSize = 14f
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(10), dp(16), 0)
            }
        )
        container.addView(column)
    }

    private fun addThinkingBubble(): ThinkingIndicatorView {
        val row = bubbleRow(Gravity.START)
        val indicator = ThinkingIndicatorView(this)
        row.addView(indicator)
        container.addView(row)
        return indicator
    }

    private fun addMessageView(message: ChatMessage) {
        if (message.role == "assistant" && isPlaceholder(message.text)) return
        when {
            message.isError -> addErrorView(message.text)
            message.toolCalls.isNotEmpty() -> {
                if (message.text.isNotBlank()) addAssistantBubble(message.text)
                for (call in message.toolCalls) {
                    addActivityLine("⚙︎ ${call.name}(${shorten(call.arguments, 90)})")
                }
            }
            message.role == "tool" -> addActivityLine("↳ ${shorten(message.text, 180)}")
            message.role == "user" -> addUserBubble(
                if (message.isVoice) "🎙 ${message.text}" else message.text
            )
            else -> addAssistantBubble(message.text)
        }
    }

    private fun addUserBubble(text: String): TextView {
        val row = bubbleRow(Gravity.END)
        val bubble = bubbleTextView(text, R.drawable.bg_bubble_user, R.color.ink)
        row.addView(bubble)
        container.addView(row)
        return bubble
    }

    private fun addAssistantBubble(text: String): TextView {
        val row = bubbleRow(Gravity.START)
        val bubble = bubbleTextView("", R.drawable.bg_bubble_assistant, R.color.text_primary)
        applyAssistantText(bubble, text)
        row.addView(bubble)
        container.addView(row)
        return bubble
    }

    private fun applyAssistantText(view: TextView, text: String) {
        view.text = MarkdownRenderer.render(this, text)
        view.movementMethod = LinkMovementMethod.getInstance()
        view.highlightColor = Color.TRANSPARENT
    }

    private fun addErrorView(reason: String) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_bubble_error)
            val pad = dp(14)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(
                maxBubbleWidth(),
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        card.addView(
            TextView(this).apply {
                text = reason
                setTextColor(ContextCompat.getColor(this@ChatActivity, R.color.danger))
                textSize = 14f
            }
        )
        card.addView(
            TextView(this).apply {
                text = getString(R.string.chat_retry)
                setTextColor(ContextCompat.getColor(this@ChatActivity, R.color.coral_light))
                textSize = 14f
                setPadding(0, dp(8), 0, 0)
                setOnClickListener { viewModel.retry() }
            }
        )
        container.addView(card)
    }

    private fun addActivityLine(text: String) {
        container.addView(
            TextView(this).apply {
                this.text = text
                setTextColor(ContextCompat.getColor(this@ChatActivity, R.color.text_secondary))
                textSize = 11f
                typeface = android.graphics.Typeface.MONOSPACE
                setPadding(dp(4), dp(3), dp(4), dp(3))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) }
            }
        )
    }

    private fun bubbleRow(gravity: Int): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        this.gravity = gravity
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) }
    }

    private fun bubbleTextView(text: String, background: Int, color: Int): TextView =
        TextView(this).apply {
            this.text = text
            setTextColor(ContextCompat.getColor(this@ChatActivity, color))
            textSize = 15f
            setLineSpacing(0f, 1.12f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            maxWidth = maxBubbleWidth()
            setBackgroundResource(background)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnLongClickListener {
                val clipboard = getSystemService(ClipboardManager::class.java)
                clipboard?.setPrimaryClip(
                    ClipData.newPlainText(getString(R.string.app_name), this.text?.toString().orEmpty())
                )
                android.widget.Toast.makeText(
                    this@ChatActivity,
                    getString(R.string.chat_message_copied),
                    android.widget.Toast.LENGTH_SHORT
                ).show()
                true
            }
        }

    private fun maxBubbleWidth(): Int =
        (resources.displayMetrics.widthPixels * 0.82f).toInt()

    private fun adjustScroll(smooth: Boolean = false) {
        scroll.post {
            val content = scroll.getChildAt(0) ?: return@post
            if (content.height <= scroll.height) {
                scroll.scrollTo(0, 0)
            } else {
                val bottom = content.height - scroll.height
                if (smooth) scroll.smoothScrollTo(0, bottom) else scroll.scrollTo(0, bottom)
            }
        }
    }

    private fun showFullScreen(path: String?) {
        if (path.isNullOrBlank()) return
        val bitmap = runCatching { BitmapFactory.decodeFile(path) }.getOrNull() ?: return
        val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val image = ImageView(this).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            contentDescription = getString(R.string.screenshot_fullscreen_description)
            setOnClickListener { dialog.dismiss() }
        }
        dialog.setContentView(
            image,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        runCatching { dialog.show() }
            .onFailure { Diag.log("fullscreen dialog failed: ${it.javaClass.simpleName}") }
    }

    private fun updatePanelGeometry() {
        val metrics = resources.displayMetrics
        val targetWidth = minOf((metrics.widthPixels * 0.92f).toInt(), dp(420))
        if (panel.layoutParams.width != targetWidth) {
            panel.layoutParams = panel.layoutParams.apply { width = targetWidth }
        }
        val available = root.height - root.paddingTop - root.paddingBottom
        if (available <= 0) return
        val maxPanel = minOf(
            (available * 0.80f).toInt(),
            (available - dp(88) - dp(16)).coerceAtLeast(dp(120))
        )
        // While typing on a small screen, fold the context card (📷 stays in the header).
        val stripHeight = if (stripScroll.visibility == View.VISIBLE) stripScroll.measuredHeight else 0
        val withoutCard = maxPanel - headerRow.measuredHeight - stripHeight - inputRow.measuredHeight
        val showCard = !imeVisible || withoutCard - contextCard.measuredHeight >= dp(140)
        val cardVisibility = if (showCard) View.VISIBLE else View.GONE
        if (contextCard.visibility != cardVisibility) contextCard.post { contextCard.visibility = cardVisibility }
        val contextHeight = if (showCard) contextCard.measuredHeight else 0
        val fixed = headerRow.measuredHeight + stripHeight + contextHeight + inputRow.measuredHeight
        // Never reserve a minimum for the messages while the keyboard is open: the input
        // row must always fit above it (the scroll view also has layout_weight=1 so the
        // LinearLayout shrinks it, never the composer, when space runs out).
        val floor = if (imeVisible) dp(48) else dp(120)
        val minimum = if (imeVisible) 0 else dp(180)
        if (scroll.minimumHeight != minimum) scroll.minimumHeight = minimum
        scroll.maxHeight = (maxPanel - fixed).coerceAtLeast(floor)
    }

    private fun isPlaceholder(text: String): Boolean {
        val clean = text.trim()
        return clean == "…" || clean == "..." || clean.startsWith("Réflexion")
    }

    private fun shorten(value: String, max: Int): String =
        if (value.length <= max) value else value.substring(0, max).trimEnd() + "…"

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val REQUEST_DICTATION = 4108
        const val ENTRANCE_SLIDE_DP = 56
        const val CLOSE_FALLBACK_MS = 700L
        const val ENTRANCE_SCALE = 0.94f
        /** Conversations shown in the strip; the full list is one tap away. */
        const val STRIP_MAX = 12
        /** The search field appears once the list is longer than this. */
        const val SEARCH_FROM = 5
    }
}
