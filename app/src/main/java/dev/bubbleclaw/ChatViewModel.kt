package dev.bubbleclaw

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Owns the persisted conversation and the network turn loop so that rotation, closing
 * the panel and relaunching never lose messages. Network and disk work never run on main.
 */
class ChatViewModel private constructor(context: Context) {

    interface Listener {
        fun onChanged()
    }

    /** Main-thread callbacks for one voice turn; stale turns never call back. */
    interface VoiceTurnListener {
        fun onVoiceDelta(piece: String)
        fun onVoiceDone(text: String)
        fun onVoiceError(message: String)
    }

    companion object {
        @Volatile
        private var instance: ChatViewModel? = null

        /** Process-wide engine so a turn keeps running after the panel is closed. */
        fun get(context: Context): ChatViewModel =
            instance ?: synchronized(this) {
                instance ?: ChatViewModel(context.applicationContext).also { instance = it }
            }
    }

    private val appContext = context
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val lock = Any()
    private val messageList = ArrayList<ChatMessage>()
    private val executor = Executors.newSingleThreadExecutor()
    private val persistence = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val imageCache = HashMap<String, String>()

    @Volatile
    private var activeId: String = ""
    private var activeSession: String = AppPrefs.sessionId
    private var conversationTitle: String = ConversationStore.defaultTitle()

    @Volatile
    private var dataEpoch: Int = 0
    private val deletedIds: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    @Volatile
    private var activeClient: ApiClient? = null

    @Volatile
    private var contextInfo: ScreenContextInfo? = null

    @Volatile
    private var pendingContext: ScreenContextInfo? = null

    @Volatile
    private var pendingAttachmentPath: String? = null

    @Volatile
    private var generation: Int = 0

    @Volatile
    var streamingText: String = ""
        private set

    @Volatile
    var isStreaming: Boolean = false
        private set

    @Volatile
    var status: String = "Prêt"
        private set

    @Volatile
    private var lastQuestion: String? = null

    /** A typed answer finished while the panel was closed and has not been opened yet. */
    @Volatile
    private var unreadAnswer = false

    /** Generation of the voice turn in flight, -1 when none. */
    @Volatile
    private var voiceTurn: Int = -1

    init {
        val metas = ConversationStore.list(appContext)
        val savedId = AppPrefs.activeConversationId
        val active = metas.firstOrNull { it.id == savedId }
            ?: metas.firstOrNull()
            ?: ConversationStore.create(appContext, AppPrefs.sessionId)
        activeId = active.id
        activeSession = active.sessionId
        conversationTitle = active.title
        AppPrefs.activeConversationId = activeId
        val loaded = ConversationStore.load(appContext, activeId)
        synchronized(lock) {
            messageList.addAll(loaded)
            lastQuestion = loaded.lastOrNull {
                it.role == "user" && !it.isToolActivity && !it.isError
            }?.text
        }
        if (conversationTitle == ConversationStore.defaultTitle()) {
            val derived = ConversationStore.titleFor(loaded)
            if (derived != conversationTitle) {
                conversationTitle = derived
                persist()
            }
        }
    }

    fun attach(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun detach(listener: Listener) {
        listeners.remove(listener)
    }

    fun setContext(info: ScreenContextInfo?) {
        if (info != null) {
            contextInfo = info
            notifyChanged()
        }
    }

    fun context(): ScreenContextInfo? = contextInfo

    fun setPendingContext(info: ScreenContextInfo) {
        pendingContext = info
        notifyChanged()
    }

    fun setPendingAttachment(path: String?) {
        pendingAttachmentPath = path
        notifyChanged()
    }

    fun hasPendingAttachment(): Boolean = pendingAttachmentPath != null

    fun messages(): List<ChatMessage> = synchronized(lock) { messageList.toList() }

    fun activeConversationId(): String = activeId

    fun activeConversationTitle(): String = conversationTitle

    /**
     * Saved conversations, newest first, with the active one reflecting the in-memory
     * state. Empty conversations other than the active one are hidden (they only appear
     * when a fresh session was opened and never used). Reads every file: not for hot paths.
     */
    fun conversations(): List<ConversationStore.ConversationMeta> {
        val list = ConversationStore.list(appContext)
        val messages = messages()
        val current = ConversationStore.summarize(
            ConversationStore.ConversationMeta(
                activeId,
                conversationTitle,
                messages.lastOrNull()?.timestamp ?: System.currentTimeMillis(),
                activeSession
            ),
            messages
        )
        val others = list.filter { it.id != activeId && !it.isEmpty && it.id !in deletedIds }
        return (others + current).sortedByDescending { it.updatedAt }
    }

    /** Renames a conversation; the automatic title is never applied over a custom one. */
    fun renameConversation(id: String, title: String, done: (() -> Unit)? = null) {
        val clean = title.trim().replace(Regex("\\s+"), " ").take(60)
        if (clean.isEmpty()) return
        if (id == activeId) {
            synchronized(lock) { conversationTitle = clean }
            persist()
        } else {
            persistence.execute { ConversationStore.rename(appContext, id, clean) }
        }
        // Runs after the write above (same single-thread executor).
        persistence.execute { main.post { done?.invoke() } }
        notifyChanged()
    }

    fun newConversation() {
        val current = messages()
        if (current.isEmpty() && conversationTitle == ConversationStore.defaultTitle()) return
        generation++
        activeClient?.cancel()
        dropIfUnused()
        val meta = ConversationStore.create(appContext, AppPrefs.sessionId)
        activate(meta, emptyList())
        notifyChanged()
    }

    /**
     * Called when the chat or the voice screen is opened: starts a new conversation when
     * the active one has been idle for longer than the user setting (see [SessionPolicy]).
     * The previous conversation stays saved. Never interrupts a turn in progress.
     * Returns true when a new conversation was started. Main thread.
     */
    fun startFreshIfIdle(keepUnreadAnswer: Boolean = false): Boolean {
        if (isStreaming) return false
        // "Réponse prête": the user comes back to read it, never hide it in the history.
        val unread = unreadAnswer
        unreadAnswer = false
        if (keepUnreadAnswer && unread) return false
        val last = synchronized(lock) { messageList.lastOrNull()?.timestamp }
        if (!SessionPolicy.shouldStartNew(last, System.currentTimeMillis(), AppPrefs.newSessionAfterMinutes)) {
            return false
        }
        Diag.log("new conversation after idle")
        val meta = ConversationStore.create(appContext, AppPrefs.sessionId)
        generation++
        activate(meta, emptyList())
        notifyChanged()
        return true
    }

    fun switchConversation(id: String) {
        if (id == activeId) return
        val meta = ConversationStore.list(appContext).firstOrNull { it.id == id } ?: return
        generation++
        activeClient?.cancel()
        dropIfUnused()
        val loaded = ConversationStore.load(appContext, id)
        val title = if (meta.title == ConversationStore.defaultTitle()) {
            ConversationStore.titleFor(loaded)
        } else {
            meta.title
        }
        activate(meta.copy(title = title), loaded)
        notifyChanged()
    }

    fun deleteConversation(id: String): Boolean {
        val exists = ConversationStore.list(appContext).any { it.id == id }
        if (!exists) return false
        Diag.log("conversation deleted")
        deletedIds.add(id)
        if (id != activeId) {
            ConversationStore.delete(appContext, id)
            return true
        }
        generation++
        activeClient?.cancel()
        ConversationStore.delete(appContext, id)
        val next = ConversationStore.list(appContext).firstOrNull()
        if (next == null) {
            val meta = ConversationStore.create(appContext, AppPrefs.sessionId)
            activate(meta, emptyList())
        } else {
            val loaded = ConversationStore.load(appContext, next.id)
            val title = if (next.title == ConversationStore.defaultTitle()) {
                ConversationStore.titleFor(loaded)
            } else {
                next.title
            }
            activate(next.copy(title = title), loaded)
        }
        notifyChanged()
        return true
    }

    /** Deletes the active conversation file when it was never used (before leaving it). */
    private fun dropIfUnused() {
        val id = activeId
        val unused = synchronized(lock) { messageList.isEmpty() } &&
            conversationTitle == ConversationStore.defaultTitle()
        if (unused) persistence.execute { ConversationStore.delete(appContext, id) }
    }

    private fun activate(meta: ConversationStore.ConversationMeta, loaded: List<ChatMessage>) {
        synchronized(lock) {
            activeId = meta.id
            activeSession = meta.sessionId
            conversationTitle = meta.title
            messageList.clear()
            messageList.addAll(loaded)
            lastQuestion = loaded.lastOrNull {
                it.role == "user" && !it.isToolActivity && !it.isError
            }?.text
        }
        AppPrefs.activeConversationId = meta.id
        unreadAnswer = false
        pendingContext = null
        pendingAttachmentPath = null
        streamingText = ""
        isStreaming = false
        status = "Prêt"
        synchronized(imageCache) { imageCache.clear() }
        BubbleService.setState(BubbleState.Idle)
    }

    fun send(question: String) {
        val clean = question.trim()
        if (clean.isEmpty() || isStreaming) return

        // A capture taken on purpose with the camera button always goes with the message.
        val explicitCapture = pendingContext != null
        val attached = resolveAttachContext()
        val header = attached?.let { buildContextHeader(it) }
        val sourceImage = pendingAttachmentPath
            ?: if (AppPrefs.sendScreenshot || explicitCapture) attached?.imagePath else null
        val imagePath = ConversationStore.attachImage(appContext, activeId, sourceImage)
        pendingContext = null
        pendingAttachmentPath = null

        lastQuestion = clean
        addMessage(
            ChatMessage.user(
                text = clean,
                imagePath = imagePath,
                contextHeader = header
            )
        )
        startTurn()
    }

    /**
     * Sends a spoken question in the active conversation. Voice turns never attach the
     * screenshot, the screen digest nor tools, send a short text-only history and cap the
     * answer length (see [VoiceMode]). A running text turn is cancelled first. Main thread.
     */
    fun sendVoice(question: String, listener: VoiceTurnListener) {
        val clean = question.trim()
        if (clean.isEmpty()) return
        if (isStreaming) abortTurnForVoice()
        lastQuestion = clean
        addMessage(ChatMessage.user(text = clean).copy(isVoice = true))
        startTurn(listener)
    }

    /** Replays the last voice question after a gateway error, without duplicating it. */
    fun retryVoice(listener: VoiceTurnListener): Boolean {
        if (isStreaming) abortTurnForVoice()
        synchronized(lock) { messageList.removeAll { it.isError } }
        persist()
        val hasQuestion = synchronized(lock) {
            messageList.lastOrNull { !it.isToolActivity }?.role == "user"
        }
        if (!hasQuestion) return false
        startTurn(listener)
        return true
    }

    /**
     * Stops the voice turn in flight (barge-in or closing the voice screen). The part of
     * the answer already received is kept in the thread when [keepPartial] so the history
     * matches what was heard. Main thread.
     */
    fun stopVoiceTurn(keepPartial: Boolean) {
        if (!isStreaming || voiceTurn != generation) return
        val partial = streamingText.trim()
        abortTurnForVoice()
        if (keepPartial && partial.isNotEmpty()) {
            addMessage(ChatMessage.assistant("$partial …").copy(isVoice = true))
        }
        notifyChanged()
    }

    private fun abortTurnForVoice() {
        generation++
        activeClient?.cancel()
        streamingText = ""
        isStreaming = false
        status = "Prêt"
        BubbleService.setState(BubbleState.Idle)
    }

    fun retry() {
        if (isStreaming) return
        synchronized(lock) { messageList.removeAll { it.isError } }
        persist()
        if (lastQuestion == null) return
        startTurn()
    }

    /** Stops the current turn, drops the partial answer and re-enables input immediately. */
    fun cancel() {
        if (!isStreaming) return
        generation++
        activeClient?.cancel()
        main.post {
            streamingText = ""
            isStreaming = false
            status = "Prêt"
            BubbleService.setState(BubbleState.Idle)
            notifyChanged()
        }
    }

    fun clearAllConversations() {
        generation++
        val previous = ConversationStore.list(appContext).map { it.id }
        deletedIds.addAll(previous)
        activeClient?.cancel()
        ConversationStore.clearAll(appContext)
        val meta = ConversationStore.create(appContext, AppPrefs.sessionId)
        activate(meta, emptyList())
        notifyChanged()
    }

    fun clearConversation() {
        Diag.log("conversation cleared")
        generation++
        activeClient?.cancel()
        val meta = synchronized(lock) {
            dataEpoch++
            messageList.clear()
            lastQuestion = null
            conversationTitle = ConversationStore.defaultTitle()
            activeSession = ConversationStore.sessionFor(AppPrefs.sessionId, activeId)
            activeMetaLocked()
        }
        pendingContext = null
        pendingAttachmentPath = null
        streamingText = ""
        isStreaming = false
        status = "Prêt"
        synchronized(imageCache) { imageCache.clear() }
        BubbleService.setState(BubbleState.Idle)
        persistence.execute { ConversationStore.save(appContext, meta, emptyList()) }
        notifyChanged()
    }

    private fun resolveAttachContext(): ScreenContextInfo? {
        pendingContext?.let { return it }
        // Voice turns never carry the screen context, so they do not count here: the first
        // typed message after a voice exchange still gets the context header.
        val hasUserMessage = synchronized(lock) {
            messageList.any { it.role == "user" && !it.isToolActivity && !it.isError && !it.isVoice }
        }
        return if (!hasUserMessage || AppPrefs.sendScreenshot) contextInfo else null
    }

    private fun startTurn(voice: VoiceTurnListener? = null) {
        Diag.log(if (voice != null) "network voice turn start" else "network turn start")
        val turn = generation
        voiceTurn = if (voice != null) turn else -1
        val session = activeSession
        isStreaming = true
        streamingText = ""
        status = "Connexion…"
        BubbleService.setState(BubbleState.Thinking)
        notifyChanged()
        executor.execute { runTurn(turn, session, voice) }
    }

    private fun runTurn(turn: Int, session: String, voice: VoiceTurnListener?) {
        var iteration = 0
        try {
            while (true) {
                if (turn != generation) return
                val tools = if (voice == null && AppPrefs.controlMode && ScreenReaderService.instance != null) {
                    ControlTools.schema()
                } else {
                    null
                }
                val client = ApiClient.fromPrefs(session)
                activeClient = client
                val result = try {
                    val length = AppPrefs.voiceAnswerLength
                    val wire = if (voice != null) VoiceMode.toWire(messages(), length) else buildWire()
                    val cap = if (voice != null) length.maxTokens else null
                    client.send(wire, tools, cap) { piece ->
                        main.post {
                            if (turn == generation) {
                                streamingText += piece
                                voice?.onVoiceDelta(piece)
                                notifyChanged()
                            }
                        }
                    }
                } finally {
                    if (activeClient === client) activeClient = null
                }
                if (turn != generation) return

                if (result.toolCalls.isNotEmpty() && tools != null) {
                    if (iteration >= 6) {
                        addMessage(
                            ChatMessage.assistant(
                                "Trop d'actions enchaînées, je m'arrête là. Reformule ou relance."
                            )
                        )
                        finish(false, turn, voice, "")
                        return
                    }
                    addMessage(ChatMessage.assistant(result.content, result.toolCalls))
                    for (call in result.toolCalls) {
                        val outcome = ControlTools.execute(call, contextInfo)
                        addMessage(
                            ChatMessage(
                                role = "tool",
                                text = outcome.text,
                                toolCallId = call.id,
                                isToolActivity = true
                            )
                        )
                        if (outcome.imageDataUrl != null) {
                            addMessage(
                                ChatMessage(
                                    role = "user",
                                    text = "[Capture actualisée après action]",
                                    imageDataUrl = outcome.imageDataUrl
                                )
                            )
                        }
                    }
                    main.post {
                        if (turn == generation) {
                            streamingText = ""
                            notifyChanged()
                        }
                    }
                    iteration++
                    continue
                }

                val finalText = result.content.ifBlank { streamingText }
                    .ifBlank { "Réponse vide du gateway, réessaie." }
                addMessage(ChatMessage.assistant(finalText).copy(isVoice = voice != null))
                finish(true, turn, voice, finalText)
                return
            }
        } catch (e: ApiException) {
            if (turn == generation) fail(e.message ?: ApiClient.UNREACHABLE, turn, voice)
        } catch (e: Exception) {
            if (turn == generation) {
                fail(e.message?.let { "Erreur : $it" } ?: ApiClient.UNREACHABLE, turn, voice)
            }
        }
    }

    private fun finish(success: Boolean, turn: Int, voice: VoiceTurnListener?, text: String) {
        main.post {
            if (turn != generation) return@post
            streamingText = ""
            isStreaming = false
            if (success) {
                if (voice == null && !BubbleService.isChatOpen()) unreadAnswer = true
                status = "En ligne"
                // A spoken answer has already been heard: no "answer ready" badge.
                BubbleService.setState(if (voice != null) BubbleState.Idle else BubbleState.AnswerReady)
            } else {
                BubbleService.setState(BubbleState.Idle)
            }
            notifyChanged()
            voice?.onVoiceDone(text)
        }
    }

    private fun fail(message: String, turn: Int, voice: VoiceTurnListener?) {
        if (turn != generation) return
        Diag.log("network turn failed")
        addMessage(ChatMessage(role = "assistant", text = message, isError = true))
        main.post {
            if (turn != generation) return@post
            streamingText = ""
            isStreaming = false
            status = "Injoignable"
            BubbleService.setState(BubbleState.Idle)
            notifyChanged()
            voice?.onVoiceError(message)
        }
    }

    private fun addMessage(message: ChatMessage) {
        synchronized(lock) {
            messageList.add(message)
            if (conversationTitle == ConversationStore.defaultTitle()) {
                val derived = ConversationStore.titleFor(messageList)
                if (derived != conversationTitle) conversationTitle = derived
            }
        }
        persist()
        main.post { notifyChanged() }
    }

    private fun activeMetaLocked(): ConversationStore.ConversationMeta =
        ConversationStore.ConversationMeta(
            activeId,
            conversationTitle,
            System.currentTimeMillis(),
            activeSession
        )

    private fun persist() {
        val meta: ConversationStore.ConversationMeta
        val snapshot: List<ChatMessage>
        val epoch: Int
        synchronized(lock) {
            meta = activeMetaLocked()
            snapshot = messageList.toList()
            epoch = dataEpoch
        }
        persistence.execute {
            if (deletedIds.contains(meta.id)) return@execute
            if (meta.id == activeId && epoch != dataEpoch) return@execute
            ConversationStore.save(appContext, meta, snapshot)
        }
    }

    private fun notifyChanged() {
        for (listener in listeners) listener.onChanged()
    }

    private fun buildWire(): JSONArray {
        val useful = messages().filter { !it.isError }
        val window = if (useful.size > 40) useful.takeLast(40) else useful
        val start = window.indexOfFirst { it.role == "user" }
        val capped = if (start >= 0) window.drop(start) else window

        val array = JSONArray()
        for (message in capped) {
            val text = message.contextHeader?.let { "$it\n\n${message.text}" } ?: message.text
            val image = message.imageDataUrl
                ?: message.imagePath?.let { loadImageDataUrl(it) }
            array.put(
                message.copy(
                    text = text,
                    imageDataUrl = image,
                    imagePath = null,
                    contextHeader = null
                ).toWireJson()
            )
        }
        return array
    }

    private fun buildContextHeader(info: ScreenContextInfo): String {
        val builder = StringBuilder(info.promptHeader())
        if (info.width > 0 && info.height > 0) {
            builder.append("\nCapture : ").append(info.width).append(" × ").append(info.height)
                .append(" px")
        }
        if (!info.visibleText.isNullOrBlank()) {
            builder.append("\nTexte visible : ").append(info.visibleText)
        }
        return builder.toString()
    }

    private fun loadImageDataUrl(path: String): String? {
        synchronized(imageCache) {
            imageCache[path]?.let { return it }
        }
        val data = runCatching {
            val bytes = File(path).readBytes()
            "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
        }.getOrNull()
        if (data != null) synchronized(imageCache) { imageCache[path] = data }
        return data
    }

}
