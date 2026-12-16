package dev.bubbleclaw

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.app.NotificationCompat
import java.io.File
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.hypot

class BubbleService : Service() {

    companion object {
        const val ACTION_START = "dev.bubbleclaw.action.START_BUBBLE"
        const val ACTION_STOP = "dev.bubbleclaw.action.STOP_BUBBLE"
        const val EXTRA_IMAGE_PATH = "extra_image_path"
        const val EXTRA_THUMB_PATH = "extra_thumb_path"
        const val EXTRA_CONTEXT = "extra_context"
        const val EXTRA_BUBBLE_AT_BOTTOM = "extra_bubble_at_bottom"
        const val EXTRA_BUBBLE_X = "extra_bubble_x"
        const val EXTRA_BUBBLE_Y = "extra_bubble_y"

        private const val CHANNEL_ID = "bubble"
        private const val NOTIFICATION_ID = 1
        private const val MENU_OPEN = 1
        private const val MENU_CONTROL = 2
        private const val MENU_SETTINGS = 3
        private const val MENU_HIDE = 4
        private const val MENU_CLEAR = 5
        private const val MENU_VOICE = 6

        @Volatile
        private var instance: BubbleService? = null

        @Volatile
        private var chatActivity: WeakReference<ChatActivity>? = null

        fun start(context: Context): Boolean {
            val intent = Intent(context, BubbleService::class.java).setAction(ACTION_START)
            return runCatching {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure {
                Diag.log("service start refused: ${it.javaClass.simpleName}")
            }.isSuccess
        }

        fun stop(context: Context) {
            val intent = Intent(context, BubbleService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
                .onFailure {
                    Diag.log("service stop fallback: ${it.javaClass.simpleName}")
                    runCatching { context.stopService(Intent(context, BubbleService::class.java)) }
                }
        }

        fun setState(state: BubbleState) {
            val service = instance ?: return
            Diag.log("state=$state")
            val apply = { service.bubbleView?.state = state; Unit }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                runCatching { apply() }
            } else {
                service.handler.post { runCatching { apply() } }
            }
            if (state == BubbleState.AnswerReady) {
                service.handler.post {
                    if (!isChatOpen()) {
                        service.updateNotification(
                            service.getString(R.string.bubble_notification_ready)
                        )
                    }
                }
            }
        }

        fun isRunning(): Boolean = instance != null

        fun onChatOpened(activity: ChatActivity) {
            chatActivity = WeakReference(activity)
            val service = instance
            service?.ensureChatBubblePosition()
            service?.bubbleView?.contentDescription =
                service.getString(R.string.bubble_description_close)
            service?.updateNotification(service.getString(R.string.bubble_notification_text))
        }

        fun onChatClosed(activity: ChatActivity, keepPendingCapture: Boolean = false) {
            if (chatActivity?.get() === activity) {
                chatActivity = null
                if (!keepPendingCapture) instance?.cancelPendingCapture()
                instance?.bubbleView?.contentDescription =
                    instance?.getString(R.string.bubble_description_open)
            }
        }

        fun isChatOpen(): Boolean {
            val activity = chatActivity?.get() ?: return false
            return !activity.isFinishing && !activity.isDestroyed
        }

        fun closeChat() {
            val activity = chatActivity?.get() ?: return
            if (activity.isFinishing || activity.isDestroyed) return
            activity.requestCloseFromBubble()
        }

        /** Hides the bubble while the chat takes an on-demand screenshot. */
        fun setBubbleHidden(hidden: Boolean) {
            instance?.bubbleView?.visibility = if (hidden) android.view.View.INVISIBLE else android.view.View.VISIBLE
        }

        fun sinkBubble() {
            instance?.animateBubbleSink()
        }

        fun refreshBubbleSize() {
            instance?.resizeBubble()
        }

        fun refreshBubbleSkin() {
            instance?.applyBubbleSkin()
        }

        fun restoreBubble(restorePosition: Boolean = true) {
            instance?.animateBubbleRestore()
            if (restorePosition) instance?.restoreChatBubblePosition()
        }
    }

    private var windowManager: WindowManager? = null
    private var bubbleView: LobsterBubbleView? = null
    private var params: WindowManager.LayoutParams? = null
    private val handler = Handler(Looper.getMainLooper())
    private var snapAnimator: android.animation.ValueAnimator? = null
    private var moveAnimator: android.animation.ValueAnimator? = null

    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0
    private var dragging = false
    private var longPressFired = false

    @Volatile
    private var capturing = false

    private var captureGeneration = 0
    private var captureTimeout: Runnable? = null

    private var movedForChat = false
    private var movedByUserSinceCenter = false
    private var preChatX = -1
    private var preChatY = -1

    /** Reaction bar shown while the finger stays down after a long press. */
    private var reactionBar: ReactionBarView? = null
    private var reactionDefault = -1

    private val longPressRunnable = Runnable {
        if (!dragging) {
            longPressFired = true
            Diag.log("bubble long press")
            bubbleView?.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            bubbleView?.playTapReaction()
            // Sliding a finger is impractical with TalkBack: keep the classic menu there.
            if (touchExplorationEnabled() || !showReactions()) showMenu()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        chatActivity = null
        Diag.log("service created")
        runCatching { createChannel() }.onFailure { Diag.log("notification channel error: ${it.javaClass.simpleName}") }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Diag.log("service start action=${intent?.action ?: "none"}")
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        runCatching { startForeground(NOTIFICATION_ID, buildNotification()) }
            .onFailure {
                Diag.log("startForeground failed: ${it.javaClass.simpleName}")
                runCatching { stopSelf() }
                return START_NOT_STICKY
            }
        if (!Settings.canDrawOverlays(this)) {
            Diag.log("overlay permission missing")
            Toast.makeText(this, "Autorisation d'affichage par-dessus requise.", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }
        if (!AppPrefs.bubbleEnabled) {
            Diag.log("bubble disabled")
            stopSelf()
            return START_NOT_STICKY
        }
        if (bubbleView == null) {
            runCatching { addBubble() }.onFailure {
                Diag.log("addBubble failed: ${it.javaClass.simpleName}")
                runCatching { stopSelf() }
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        removeReactions()
        val layout = params ?: return
        val size = dp(AppPrefs.bubbleSizeDp)
        val width = resources.displayMetrics.widthPixels
        val height = resources.displayMetrics.heightPixels
        if (movedForChat) {
            layout.x = ((width - size) / 2).coerceAtLeast(0)
            layout.y = topBubbleY()
        } else {
            layout.x = if (AppPrefs.bubbleOnLeft) 0 else (width - size).coerceAtLeast(0)
            clampY(layout, height)
        }
        updateLayout(layout)
    }

    override fun onDestroy() {
        removeReactions()
        handler.removeCallbacksAndMessages(null)
        snapAnimator?.cancel()
        moveAnimator?.cancel()
        bubbleView?.let { view ->
            runCatching { windowManager?.removeView(view) }
        }
        bubbleView = null
        params = null
        chatActivity = null
        instance = null
        Diag.log("service destroyed")
        super.onDestroy()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.bubble_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.bubble_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun updateNotification(contentText: String) {
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, buildNotification(contentText))
        }
    }

    private fun buildNotification(
        contentText: String = getString(R.string.bubble_notification_text)
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, BubbleService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.bubble_notification_title))
            .setContentText(contentText)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, getString(R.string.bubble_notification_stop), stopIntent)
            .build()
    }

    private fun addBubble() {
        val manager = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = manager
        val size = dp(AppPrefs.bubbleSizeDp)
        val metrics = resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels

        val view = LobsterBubbleView(this).apply {
            skin = AppPrefs.bubbleSkin
            contentDescription = getString(R.string.bubble_description_open)
        }
        val layout = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (AppPrefs.bubbleOnLeft) 0 else (width - size).coerceAtLeast(0)
            y = AppPrefs.bubbleY.takeIf { it >= 0 } ?: (height / 3)
        }
        clampY(layout, height)

        view.setOnTouchListener { _, event -> handleTouch(event, layout, width, height); true }
        manager.addView(view, layout)
        bubbleView = view
        params = layout
    }

    private fun handleTouch(event: MotionEvent, layout: WindowManager.LayoutParams, width: Int, height: Int) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                startX = layout.x
                startY = layout.y
                dragging = false
                longPressFired = false
                handler.postDelayed(longPressRunnable, 480)
            }
            MotionEvent.ACTION_MOVE -> {
                // After a long press the finger chooses a reaction instead of dragging.
                if (longPressFired) {
                    if (reactionBar != null) updateReactionPointer(event.rawX, event.rawY)
                    return
                }
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (!dragging && hypot(dx.toDouble(), dy.toDouble()) > dp(8).toDouble()) {
                    dragging = true
                    handler.removeCallbacks(longPressRunnable)
                    moveAnimator?.cancel()
                    if (movedForChat) movedByUserSinceCenter = true
                }
                if (dragging) {
                    layout.x = (startX + dx).toInt()
                    layout.y = (startY + dy).toInt()
                    clampY(layout, height)
                    updateLayout(layout)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRunnable)
                val bar = reactionBar
                if (longPressFired && bar != null) {
                    if (event.actionMasked == MotionEvent.ACTION_UP) updateReactionPointer(event.rawX, event.rawY)
                    val picked = if (event.actionMasked == MotionEvent.ACTION_UP) {
                        bar.items.getOrNull(bar.highlighted)?.id
                    } else {
                        null
                    }
                    dismissReactions()
                    picked?.let { runMenuAction(it) }
                } else if (dragging) {
                    snapToEdge(layout, width, height)
                } else if (!longPressFired && event.actionMasked == MotionEvent.ACTION_UP) {
                    onBubbleTap()
                }
                dragging = false
            }
        }
    }

    private fun clampY(layout: WindowManager.LayoutParams, screenHeight: Int) {
        val minY = dp(24)
        val maxY = (screenHeight - dp(AppPrefs.bubbleSizeDp) - dp(24)).coerceAtLeast(minY)
        layout.y = layout.y.coerceIn(minY, maxY)
    }

    private fun updateLayout(layout: WindowManager.LayoutParams) {
        val view = bubbleView ?: return
        runCatching { windowManager?.updateViewLayout(view, layout) }
    }

    private fun applyBubbleSkin() {
        bubbleView?.skin = AppPrefs.bubbleSkin
    }

    private fun resizeBubble() {
        val layout = params ?: return
        val size = dp(AppPrefs.bubbleSizeDp)
        if (layout.width == size && layout.height == size) return
        val width = resources.displayMetrics.widthPixels
        val height = resources.displayMetrics.heightPixels
        layout.width = size
        layout.height = size
        if (movedForChat) {
            layout.x = ((width - size) / 2).coerceAtLeast(0)
            layout.y = topBubbleY()
        } else {
            layout.x = if (AppPrefs.bubbleOnLeft) 0 else (width - size).coerceAtLeast(0)
            clampY(layout, height)
        }
        updateLayout(layout)
    }

    private fun snapToEdge(layout: WindowManager.LayoutParams, width: Int, height: Int) {
        clampY(layout, height)
        val size = dp(AppPrefs.bubbleSizeDp)
        val center = layout.x + size / 2
        val target = if (center < width / 2) 0 else width - size
        AppPrefs.bubbleY = layout.y
        AppPrefs.bubbleOnLeft = target == 0
        snapAnimator?.cancel()
        snapAnimator = android.animation.ValueAnimator.ofInt(layout.x, target).apply {
            duration = 180
            addUpdateListener {
                layout.x = it.animatedValue as Int
                updateLayout(layout)
            }
            start()
        }
    }

    private fun onBubbleTap() {
        Diag.log("bubble tap")
        bubbleView?.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
        bubbleView?.playTapReaction()
        if (isChatOpen()) {
            cancelPendingCapture()
            closeChat()
            return
        }
        if (capturing) return
        capturing = true
        val generation = ++captureGeneration
        animateBubbleSink()
        ensureChatBubblePosition()
        armCaptureTimeout()
        val reader = ScreenReaderService.instance
        val app = reader?.foregroundAppName
        val page = reader?.currentPageUrl()
        val title = reader?.currentWindowTitle
        val pkg = reader?.foregroundAppPackage
        val time = SimpleDateFormat("HH:mm", Locale.FRANCE).format(Date())

        if (reader == null || !AppPrefs.autoScreenshot) {
            Diag.log("capture skipped reader=${reader != null} auto=${AppPrefs.autoScreenshot}")
            val info = ScreenContextInfo(
                appName = app,
                page = page,
                windowTitle = title,
                time = time,
                imagePath = null,
                thumbPath = null,
                width = 0,
                height = 0,
                visibleText = if (AppPrefs.includeVisibleText) reader?.visibleTextDigest() else null,
                accessibilityMissing = reader == null,
                appPackage = pkg
            )
            capturing = false
            clearCaptureTimeout()
            openChat(info)
            return
        }

        Diag.log("capture start")
        // Open the panel right away with a skeleton; the capture fills it in later.
        openChat(
            ScreenContextInfo(
                appName = app,
                page = page,
                windowTitle = title,
                time = time,
                imagePath = null,
                thumbPath = null,
                width = 0,
                height = 0,
                visibleText = null,
                accessibilityMissing = false,
                appPackage = pkg,
                loading = true
            )
        )

        reader.capture { capture ->
            if (generation != captureGeneration) return@capture
            clearCaptureTimeout()
            if (capture == null) {
                Diag.log("capture failed")
                capturing = false
                handler.post {
                    if (generation == captureGeneration) {
                        ContextHolder.put(
                            ScreenContextInfo(
                                app, page, title, time, null, null, 0, 0, null, false, pkg
                            )
                        )
                    }
                }
                return@capture
            }
            Diag.log("capture ok ${capture.bitmap.width}x${capture.bitmap.height}")
            capturing = false
            val directory = File(cacheDir, "captures").apply { mkdirs() }
            val stamp = System.currentTimeMillis()
            val imageFile = File(directory, "capture_$stamp.jpg")
            val thumbFile = File(directory, "capture_${stamp}_thumb.jpg")
            runCatching {
                imageFile.writeBytes(capture.jpeg)
                thumbFile.writeBytes(jpegOf(capture.thumbnail))
            }
            pruneCaptures(directory)
            val imagePath = imageFile.takeIf { it.exists() }?.absolutePath
            val thumbPath = thumbFile.takeIf { it.exists() }?.absolutePath
            val width = capture.bitmap.width
            val height = capture.bitmap.height
            handler.post {
                if (generation != captureGeneration) return@post
                val info = ScreenContextInfo(
                    appName = app,
                    page = page,
                    windowTitle = title,
                    time = time,
                    imagePath = imagePath,
                    thumbPath = thumbPath,
                    width = width,
                    height = height,
                    visibleText = if (AppPrefs.includeVisibleText) reader.visibleTextDigest() else null,
                    accessibilityMissing = false,
                    appPackage = pkg
                )
                ContextHolder.put(info)
            }
        }
    }

    private fun armCaptureTimeout() {
        clearCaptureTimeout()
        val timeout = Runnable {
            if (capturing) {
                Diag.log("capture timeout")
                capturing = false
            }
        }
        captureTimeout = timeout
        handler.postDelayed(timeout, 3000)
    }

    private fun clearCaptureTimeout() {
        captureTimeout?.let { handler.removeCallbacks(it) }
        captureTimeout = null
    }

    private fun cancelPendingCapture() {
        captureGeneration++
        capturing = false
        clearCaptureTimeout()
    }

    private fun ensureChatBubblePosition() {
        val layout = params ?: return
        if (movedForChat) return
        preChatX = layout.x
        preChatY = layout.y
        movedForChat = true
        movedByUserSinceCenter = false
        val size = dp(AppPrefs.bubbleSizeDp)
        val width = resources.displayMetrics.widthPixels
        val targetX = ((width - size) / 2).coerceAtLeast(0)
        animateBubbleTo(layout, targetX, topBubbleY(), 220)
    }

    private fun restoreChatBubblePosition() {
        if (!movedForChat) return
        val layout = params ?: run {
            movedForChat = false
            return
        }
        movedForChat = false
        val width = resources.displayMetrics.widthPixels
        val height = resources.displayMetrics.heightPixels
        val size = dp(AppPrefs.bubbleSizeDp)
        if (movedByUserSinceCenter || preChatX < 0) {
            movedByUserSinceCenter = false
            snapToEdge(layout, width, height)
            return
        }
        val targetX = preChatX.coerceIn(0, (width - size).coerceAtLeast(0))
        val targetY = preChatY.coerceIn(dp(24), (height - size - dp(24)).coerceAtLeast(dp(24)))
        animateBubbleTo(layout, targetX, targetY, 180)
    }

    private fun animateBubbleTo(
        layout: WindowManager.LayoutParams,
        targetX: Int,
        targetY: Int,
        duration: Int
    ) {
        snapAnimator?.cancel()
        moveAnimator?.cancel()
        val startX = layout.x
        val startY = layout.y
        if (startX == targetX && startY == targetY) return
        moveAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration.toLong()
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener {
                val progress = it.animatedValue as Float
                layout.x = (startX + (targetX - startX) * progress).toInt()
                layout.y = (startY + (targetY - startY) * progress).toInt()
                updateLayout(layout)
            }
            start()
        }
    }

    private fun topBubbleY(): Int {
        val inset = runCatching {
            bubbleView?.rootWindowInsets
                ?.getInsets(android.view.WindowInsets.Type.statusBars())
                ?.top
        }.getOrNull() ?: 0
        val statusBar = if (inset > 0) {
            inset
        } else {
            val id = resources.getIdentifier("status_bar_height", "dimen", "android")
            if (id > 0) resources.getDimensionPixelSize(id) else dp(24)
        }
        return statusBar + dp(8)
    }

    private fun jpegOf(bitmap: android.graphics.Bitmap): ByteArray {
        val stream = java.io.ByteArrayOutputStream()
        bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, stream)
        return stream.toByteArray()
    }

    private fun pruneCaptures(directory: File) {
        runCatching {
            directory.listFiles()
                ?.sortedByDescending { it.lastModified() }
                ?.drop(20)
                ?.forEach { it.delete() }
        }
    }

    private fun openChat(info: ScreenContextInfo) {
        Diag.log("chat open requested")
        ContextHolder.put(info)
        bubbleView?.state = BubbleState.Idle
        val screenHeight = resources.displayMetrics.heightPixels
        val size = dp(AppPrefs.bubbleSizeDp)
        val bubbleCenterX = if (movedForChat) {
            resources.displayMetrics.widthPixels / 2
        } else {
            (params?.x ?: 0) + size / 2
        }
        val bubbleCenterY = if (movedForChat) {
            topBubbleY() + size / 2
        } else {
            (params?.y ?: 0) + size / 2
        }
        val bubbleAtBottom = !movedForChat && bubbleCenterY > screenHeight / 2
        val intent = Intent(this, ChatActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(EXTRA_IMAGE_PATH, info.imagePath)
            putExtra(EXTRA_THUMB_PATH, info.thumbPath)
            putExtra(EXTRA_CONTEXT, info.summary())
            putExtra(EXTRA_BUBBLE_AT_BOTTOM, bubbleAtBottom)
            putExtra(EXTRA_BUBBLE_X, bubbleCenterX)
            putExtra(EXTRA_BUBBLE_Y, bubbleCenterY)
        }
        runCatching { startActivity(intent) }
            .onFailure { Diag.log("chat start failed: ${it.javaClass.simpleName}") }
    }

    private fun animateBubbleSink() {
        val view = bubbleView ?: return
        view.animate().cancel()
        view.animate()
            .scaleX(0.86f)
            .scaleY(0.86f)
            .setDuration(90)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .start()
    }

    private fun animateBubbleRestore() {
        val view = bubbleView ?: return
        view.animate().cancel()
        view.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(140)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .start()
    }

    private fun showMenu() {
        val view = bubbleView ?: return
        val themed = ContextThemeWrapper(this, R.style.Theme_BubbleClaw)
        val popup = PopupMenu(themed, view)
        popup.menu.add(0, MENU_OPEN, 0, getString(R.string.menu_open_chat))
        popup.menu.add(0, MENU_VOICE, 0, getString(R.string.menu_voice))
        popup.menu.add(
            0,
            MENU_CONTROL,
            1,
            getString(if (AppPrefs.controlMode) R.string.menu_control_on else R.string.menu_control_off)
        )
        popup.menu.add(0, MENU_SETTINGS, 2, getString(R.string.menu_settings))
        popup.menu.add(0, MENU_CLEAR, 3, getString(R.string.menu_clear_chat))
        popup.menu.add(0, MENU_HIDE, 4, getString(R.string.menu_hide_bubble))
        popup.setOnMenuItemClickListener { item ->
            runMenuAction(item.itemId)
            true
        }
        runCatching { popup.show() }.onFailure {
            Toast.makeText(this, "Menu momentanément indisponible.", Toast.LENGTH_SHORT).show()
        }
    }

    /** Shared by the reaction bar and the classic popup menu. */
    private fun runMenuAction(id: Int) {
        when (id) {
            MENU_OPEN -> onBubbleTap()
            MENU_VOICE -> {
                Diag.log("voice requested from bubble")
                runCatching {
                    startActivity(
                        VoiceActivity.intent(this, autoListen = true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }.onFailure { Diag.log("voice start failed: ${it.javaClass.simpleName}") }
            }
            MENU_CONTROL -> {
                AppPrefs.controlMode = !AppPrefs.controlMode
                val message = if (AppPrefs.controlMode) {
                    if (ScreenReaderService.instance == null) {
                        "Mode contrôle activé — active le service d'accessibilité pour agir."
                    } else {
                        "Mode contrôle activé"
                    }
                } else {
                    "Mode contrôle désactivé"
                }
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            }
            MENU_SETTINGS -> startActivity(
                Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            MENU_CLEAR -> confirmClearConversation()
            MENU_HIDE -> {
                AppPrefs.bubbleEnabled = false
                Toast.makeText(this, "Bulle masquée", Toast.LENGTH_SHORT).show()
                stopSelf()
            }
        }
    }

    private fun touchExplorationEnabled(): Boolean {
        val manager = getSystemService(ACCESSIBILITY_SERVICE) as? android.view.accessibility.AccessibilityManager
        return manager?.isTouchExplorationEnabled == true
    }

    /**
     * Shows the reaction bar next to the bubble. Voice is the default pick and sits on
     * the side of the bubble, so a long press released without moving opens the voice
     * conversation. Returns false when the overlay cannot be added.
     */
    private fun showReactions(): Boolean {
        val manager = windowManager ?: return false
        val bubble = bubbleView ?: return false
        removeReactions()
        val metrics = resources.displayMetrics
        val screenWidth = metrics.widthPixels
        val bubbleRect = bubbleScreenRect(bubble)
        val onRight = bubbleRect.centerX() > screenWidth / 2
        val base = listOf(
            ReactionBarView.Item(MENU_VOICE, "🎙️", getString(R.string.reaction_voice)),
            ReactionBarView.Item(MENU_OPEN, "💬", getString(R.string.reaction_chat)),
            ReactionBarView.Item(
                MENU_CONTROL,
                "🕹️",
                getString(if (AppPrefs.controlMode) R.string.reaction_control_on else R.string.reaction_control_off)
            ),
            ReactionBarView.Item(MENU_SETTINGS, "⚙️", getString(R.string.reaction_settings)),
            ReactionBarView.Item(MENU_CLEAR, "🧹", getString(R.string.reaction_clear)),
            ReactionBarView.Item(MENU_HIDE, "🙈", getString(R.string.reaction_hide))
        )
        val items = if (onRight) base.reversed() else base
        val bar = ReactionBarView(this, items)
        val width = bar.desiredWidth
        val height = bar.desiredHeight
        val gap = dp(8)
        val x = (bubbleRect.centerX() - width / 2).coerceIn(0, (screenWidth - width).coerceAtLeast(0))
        val above = bubbleRect.top - gap - bar.pillBottom.toInt()
        val y = if (above >= dp(24)) above else bubbleRect.bottom + gap - bar.pillTop.toInt()
        val layout = WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
        }
        val added = runCatching { manager.addView(bar, layout) }.isSuccess
        if (!added) {
            Diag.log("reaction bar unavailable")
            return false
        }
        reactionBar = bar
        reactionDefault = items.indexOfFirst { it.id == MENU_VOICE }
        bar.highlight(reactionDefault)
        return true
    }

    private fun updateReactionPointer(rawX: Float, rawY: Float) {
        val bar = reactionBar ?: return
        val bubble = bubbleView ?: return
        val index = bar.pointerAt(rawX, rawY, bubbleScreenRect(bubble), reactionDefault)
        if (index != bar.highlighted) {
            bar.highlight(index)
            if (index >= 0) bubble.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    /** Plays the exit animation, then removes the overlay window. */
    private fun dismissReactions() {
        val bar = reactionBar ?: return
        reactionBar = null
        bar.dismiss { removeReactionView(bar) }
        // Safety net in case the view stops animating (screen off, detached).
        handler.postDelayed({ removeReactionView(bar) }, 600)
    }

    private fun removeReactions() {
        val bar = reactionBar ?: return
        reactionBar = null
        removeReactionView(bar)
    }

    private fun removeReactionView(bar: ReactionBarView) {
        if (bar.isAttachedToWindow) runCatching { windowManager?.removeView(bar) }
    }

    private fun bubbleScreenRect(view: android.view.View): android.graphics.Rect {
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return android.graphics.Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
    }

    private fun confirmClearConversation() {
        val themed = ContextThemeWrapper(this, R.style.Theme_BubbleClaw)
        AlertDialog.Builder(themed)
            .setMessage(getString(R.string.chat_clear_confirm))
            .setNegativeButton(getString(R.string.chat_clear_no), null)
            .setPositiveButton(getString(R.string.chat_clear_yes)) { _, _ ->
                ChatViewModel.get(this).clearConversation()
                Toast.makeText(this, getString(R.string.chat_cleared), Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

}
