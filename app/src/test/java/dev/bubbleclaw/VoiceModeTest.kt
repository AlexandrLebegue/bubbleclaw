package dev.bubbleclaw

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONArray

class VoiceModeTest {

    private fun user(text: String) = ChatMessage.user(text)
    private fun assistant(text: String) = ChatMessage.assistant(text)

    @Test
    fun historyDropsImagesContextToolsAndErrors() {
        val messages = listOf(
            ChatMessage.user("Que vois-tu ?", imagePath = "/cache/a.jpg", contextHeader = "[Contexte écran] Chrome"),
            ChatMessage.assistant("", listOf(ToolCall("c1", "tap", "{}"))),
            ChatMessage(role = "tool", text = "ok", toolCallId = "c1", isToolActivity = true),
            ChatMessage(role = "user", text = "[Capture actualisée après action]", imageDataUrl = "data:image/jpeg;base64,AAA"),
            assistant("Une page web."),
            ChatMessage(role = "assistant", text = "OpenClaw injoignable.", isError = true),
            user("Merci").copy(isVoice = true)
        )
        val history = VoiceMode.history(messages)
        assertEquals(listOf("user", "assistant", "user"), history.map { it.role })
        assertEquals(listOf("Que vois-tu ?", "Une page web.", "Merci"), history.map { it.text })
        history.forEach {
            assertNull(it.imagePath)
            assertNull(it.imageDataUrl)
            assertNull(it.contextHeader)
            assertTrue(it.toolCalls.isEmpty())
        }
    }

    @Test
    fun historyIsBoundedAndStartsWithUser() {
        val messages = (1..12).flatMap { listOf(user("q$it"), assistant("r$it")) }
        val history = VoiceMode.history(messages)
        assertTrue(history.size <= VoiceMode.MAX_HISTORY)
        assertEquals("user", history.first().role)
        assertEquals("r12", history.last().text)
        assertEquals(VoiceMode.MAX_HISTORY, history.size)
        // Window of 8 that would start on an assistant message is trimmed to a user turn.
        val odd = listOf(assistant("a0")) + messages.takeLast(7)
        assertEquals("user", VoiceMode.history(odd).first().role)
    }

    @Test
    fun wireStartsWithShortAnswerInstructionAndIsTextOnly() {
        val wire = VoiceMode.toWire(
            listOf(ChatMessage.user("Bonjour", imagePath = "/x.jpg", contextHeader = "[Contexte écran]"))
        )
        assertEquals(2, wire.length())
        val system = wire.getJSONObject(0)
        assertEquals("system", system.getString("role"))
        assertTrue(system.getString("content").contains("une ou deux phrases"))
        assertTrue(system.getString("content").contains("sans markdown"))
        val first = wire.getJSONObject(1)
        assertEquals("user", first.getString("role"))
        assertEquals("Bonjour", first.getString("content"))
        assertFalse(wire.toString().contains("image_url"))
        assertFalse(wire.toString().contains("Contexte"))
    }

    @Test
    fun voicePayloadCapsTokensAndNeverSendsTools() {
        val payload = ApiClient.buildPayload(
            model = "openclaw/boss",
            sessionId = "android:bubbleclaw:c1",
            messages = VoiceMode.toWire(listOf(user("Salut"))),
            tools = null,
            stream = true,
            maxCompletionTokens = VoiceMode.MAX_COMPLETION_TOKENS
        )
        assertEquals("openclaw/boss", payload.getString("model"))
        assertEquals("android:bubbleclaw:c1", payload.getString("user"))
        assertTrue(payload.getBoolean("stream"))
        assertEquals(150, payload.getInt("max_completion_tokens"))
        assertFalse(payload.has("tools"))
    }

    @Test
    fun textPayloadIsUnchangedWithoutCap() {
        val tools = JSONArray().put(org.json.JSONObject().put("type", "function"))
        val payload = ApiClient.buildPayload("openclaw/boss", "s", JSONArray(), tools, false)
        assertFalse(payload.has("max_completion_tokens"))
        assertEquals(1, payload.getJSONArray("tools").length())
        val empty = ApiClient.buildPayload("openclaw/boss", "s", JSONArray(), JSONArray(), false)
        assertFalse(empty.has("tools"))
    }

    @Test
    fun speachesSpeechPayloadMatchesTheApi() {
        val json = SpeachesClient.speechPayload("speaches-ai/piper-fr_FR-upmc-medium", "upmc", "Salut")
        assertEquals("speaches-ai/piper-fr_FR-upmc-medium", json.getString("model"))
        assertEquals("upmc", json.getString("voice"))
        assertEquals("Salut", json.getString("input"))
        assertEquals("wav", json.getString("response_format"))
    }

    @Test
    fun speachesUrlValidation() {
        assertNull(SpeachesClient.validateBaseUrl("http://192.168.1.59:18030"))
        assertNull(SpeachesClient.validateBaseUrl("https://voice.local/v1"))
        assertTrue(SpeachesClient.validateBaseUrl("") != null)
        assertTrue(SpeachesClient.validateBaseUrl("192.168.1.59:18030") != null)
        assertTrue(SpeachesClient.validateBaseUrl("ftp://host") != null)
    }
}
