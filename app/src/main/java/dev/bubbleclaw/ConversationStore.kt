package dev.bubbleclaw

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Persists chat threads as one JSON file per conversation in filesDir/conversations.
 * Images are kept as file paths inside a per-conversation cache directory, never as
 * base64 inside the JSON.
 */
object ConversationStore {

    private const val DIR_NAME = "conversations"
    private const val LEGACY_FILE = "conversation.json"
    private const val DEFAULT_TITLE = "Nouvelle conversation"
    private val lock = Any()

    data class ConversationMeta(
        val id: String,
        val title: String,
        val updatedAt: Long,
        val sessionId: String,
        /** Last visible message, one line (list and switcher previews). */
        val preview: String = "",
        /** User and assistant messages, tool traffic and errors excluded. */
        val messageCount: Int = 0,
        /** True when the conversation was (partly) spoken in voice mode. */
        val hasVoice: Boolean = false
    ) {
        val isEmpty: Boolean get() = messageCount == 0
    }

    /** Fills the list-only fields of [meta] from [messages]. */
    fun summarize(meta: ConversationMeta, messages: List<ChatMessage>): ConversationMeta {
        val visible = messages.filter { isVisible(it) }
        return meta.copy(
            preview = previewOf(visible.lastOrNull()),
            messageCount = visible.size,
            hasVoice = visible.any { it.isVoice }
        )
    }

    private fun isVisible(message: ChatMessage): Boolean =
        (message.role == "user" || message.role == "assistant") &&
            !message.isToolActivity && !message.isError && message.text.isNotBlank()

    /** One line of plain text from a message: markdown marks and line breaks removed. */
    fun previewOf(message: ChatMessage?, max: Int = 90): String {
        if (message == null) return ""
        val plain = message.text
            .replace(Regex("<think>[\\s\\S]*?(</think>|$)"), " ")
            .replace(Regex("[*_`#>|]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        val clipped = if (plain.length <= max) plain else plain.take(max).trimEnd() + "…"
        return if (message.role == "assistant") clipped else "Toi : $clipped"
    }

    /**
     * Case and accent insensitive filter over title and preview, for the conversation
     * search field. A blank query keeps everything.
     */
    fun filter(conversations: List<ConversationMeta>, query: String): List<ConversationMeta> {
        val needle = fold(query)
        if (needle.isBlank()) return conversations
        val words = needle.split(' ').filter { it.isNotBlank() }
        return conversations.filter { meta ->
            val haystack = fold(meta.title + " " + meta.preview)
            words.all { haystack.contains(it) }
        }
    }

    private fun fold(value: String): String =
        java.text.Normalizer.normalize(value.lowercase(), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()

    /** Renames a saved conversation without touching its messages. */
    fun rename(context: Context, id: String, title: String) {
        synchronized(lock) {
            val target = file(context, id)
            if (!target.exists()) return
            val meta = metaOf(target) ?: return
            save(context, meta.copy(title = title), load(context, id))
        }
    }

    fun defaultTitle(): String = DEFAULT_TITLE

    fun directory(context: Context): File = File(context.filesDir, DIR_NAME).apply { mkdirs() }

    fun file(context: Context, id: String): File = File(directory(context), "$id.json")

    private fun imagesRoot(context: Context): File =
        File(context.cacheDir, "conversation").apply { mkdirs() }

    fun imageDirectory(context: Context, id: String): File =
        File(imagesRoot(context), id).apply { mkdirs() }

    fun list(context: Context): List<ConversationMeta> {
        synchronized(lock) {
            migrateLegacy(context)
            return scan(context)
        }
    }

    fun load(context: Context, id: String): List<ChatMessage> {
        synchronized(lock) {
            val target = file(context, id)
            if (!target.exists()) return emptyList()
            val messages = runCatching {
                val root = JSONObject(target.readText())
                val array = root.optJSONArray("messages") ?: JSONArray()
                val result = ArrayList<ChatMessage>(array.length())
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    result.add(fromJson(item))
                }
                result
            }.getOrDefault(emptyList())
            return messages
        }
    }

    fun save(context: Context, meta: ConversationMeta, messages: List<ChatMessage>) {
        synchronized(lock) {
            runCatching {
                val array = JSONArray()
                for (message in messages) array.put(toJson(message))
                val root = JSONObject()
                    .put("version", 2)
                    .put("id", meta.id)
                    .put("title", meta.title)
                    .put("sessionId", meta.sessionId)
                    .put("updatedAt", meta.updatedAt)
                    .put("messages", array)
                val target = file(context, meta.id)
                val temp = File(target.parentFile, "${target.name}.tmp")
                temp.writeText(root.toString())
                if (!temp.renameTo(target)) {
                    target.delete()
                    if (!temp.renameTo(target)) temp.delete()
                }
            }
        }
    }

    fun create(context: Context, baseSessionId: String): ConversationMeta {
        val stamp = System.currentTimeMillis()
        val id = "c$stamp"
        val meta = ConversationMeta(
            id = id,
            title = DEFAULT_TITLE,
            updatedAt = stamp,
            sessionId = sessionFor(baseSessionId, id)
        )
        save(context, meta, emptyList())
        return meta
    }

    fun delete(context: Context, id: String) {
        synchronized(lock) {
            runCatching { file(context, id).delete() }
            runCatching { imageDirectory(context, id).deleteRecursively() }
        }
    }

    fun clearAll(context: Context) {
        synchronized(lock) {
            runCatching { directory(context).listFiles()?.forEach { it.delete() } }
            runCatching { imagesRoot(context).deleteRecursively() }
            runCatching { File(context.filesDir, LEGACY_FILE).delete() }
        }
    }

    /** Copies a capture into the conversation cache so capture pruning cannot break history. */
    fun attachImage(context: Context, conversationId: String, sourcePath: String?): String? {
        if (sourcePath.isNullOrBlank()) return null
        val source = File(sourcePath)
        if (!source.exists()) return null
        return runCatching {
            val directory = imageDirectory(context, conversationId)
            val target = File(directory, "ctx_${System.currentTimeMillis()}.jpg")
            source.copyTo(target, overwrite = true)
            target.absolutePath
        }.getOrNull()
    }

    fun sessionFor(baseSessionId: String, conversationId: String): String =
        "$baseSessionId:${conversationId.takeLast(8)}"

    private fun scan(context: Context): List<ConversationMeta> =
        directory(context).listFiles { file -> file.isFile && file.extension == "json" }
            ?.mapNotNull { metaOf(it) }
            ?.sortedByDescending { it.updatedAt }
            .orEmpty()

    private fun metaOf(file: File): ConversationMeta? = runCatching {
        val root = JSONObject(file.readText())
        val array = root.optJSONArray("messages") ?: JSONArray()
        val messages = ArrayList<ChatMessage>(array.length())
        for (i in 0 until array.length()) {
            array.optJSONObject(i)?.let { messages.add(fromJson(it)) }
        }
        summarize(
            ConversationMeta(
                id = root.optString("id").ifBlank { file.nameWithoutExtension },
                title = root.optString("title").ifBlank { DEFAULT_TITLE },
                updatedAt = root.optLong("updatedAt", file.lastModified()),
                sessionId = root.optString("sessionId").ifBlank { AppPrefs.sessionId }
            ),
            messages
        )
    }.getOrNull()

    private fun migrateLegacy(context: Context) {
        val legacy = File(context.filesDir, LEGACY_FILE)
        if (!legacy.exists()) return
        runCatching {
            val root = JSONObject(legacy.readText())
            val array = root.optJSONArray("messages") ?: JSONArray()
            val messages = ArrayList<ChatMessage>(array.length())
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                messages.add(fromJson(item))
            }
            val id = "legacy"
            val meta = ConversationMeta(
                id = id,
                title = titleFor(messages),
                updatedAt = legacy.lastModified(),
                sessionId = AppPrefs.sessionId
            )
            save(context, meta, messages)
            legacy.delete()
            if (AppPrefs.activeConversationId.isBlank()) {
                AppPrefs.activeConversationId = id
            }
        }
    }

    fun titleFor(messages: List<ChatMessage>): String {
        val first = messages.firstOrNull {
            it.role == "user" && !it.isToolActivity && !it.isError && it.text.isNotBlank()
        }?.text ?: return DEFAULT_TITLE
        return first.trim().replace(Regex("\\s+"), " ").take(38).ifBlank { DEFAULT_TITLE }
    }

    private fun toJson(message: ChatMessage): JSONObject {
        val json = JSONObject()
            .put("role", message.role)
            .put("text", message.text)
            .put("timestamp", message.timestamp)
            .put("error", message.isError)
            .put("toolActivity", message.isToolActivity)
        if (message.isVoice) json.put("voice", true)
        message.imagePath?.let { json.put("imagePath", it) }
        message.contextHeader?.let { json.put("contextHeader", it) }
        message.toolCallId?.let { json.put("toolCallId", it) }
        if (message.toolCalls.isNotEmpty()) {
            val calls = JSONArray()
            for (call in message.toolCalls) {
                calls.put(
                    JSONObject()
                        .put("id", call.id)
                        .put("name", call.name)
                        .put("arguments", call.arguments)
                )
            }
            json.put("toolCalls", calls)
        }
        return json
    }

    private fun fromJson(json: JSONObject): ChatMessage {
        val calls = ArrayList<ToolCall>()
        val rawCalls = json.optJSONArray("toolCalls")
        if (rawCalls != null) {
            for (i in 0 until rawCalls.length()) {
                val item = rawCalls.optJSONObject(i) ?: continue
                calls.add(
                    ToolCall(
                        id = item.optString("id", "call_$i"),
                        name = item.optString("name"),
                        arguments = item.optString("arguments", "{}")
                    )
                )
            }
        }
        return ChatMessage(
            role = json.optString("role", "assistant"),
            text = json.optString("text", ""),
            toolCalls = calls,
            toolCallId = json.optString("toolCallId").takeIf { it.isNotEmpty() },
            isError = json.optBoolean("error", false),
            isToolActivity = json.optBoolean("toolActivity", false),
            timestamp = json.optLong("timestamp", System.currentTimeMillis()),
            imagePath = json.optString("imagePath").takeIf { it.isNotEmpty() },
            contextHeader = json.optString("contextHeader").takeIf { it.isNotEmpty() },
            isVoice = json.optBoolean("voice", false)
        )
    }
}
