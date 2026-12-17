package dev.bubbleclaw

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationStoreTest {

    @Test
    fun titleComesFromFirstUserMessageAndCollapsesWhitespace() {
        val messages = listOf(
            ChatMessage(role = "assistant", text = "bonjour"),
            ChatMessage(role = "user", text = "  Lancer   YouTube\n s'il te plaît  ")
        )
        assertEquals("Lancer YouTube s'il te plaît", ConversationStore.titleFor(messages))
    }

    @Test
    fun titleFallsBackWhenNoUserMessageExists() {
        val messages = listOf(ChatMessage(role = "assistant", text = "bonjour"))
        assertEquals(ConversationStore.defaultTitle(), ConversationStore.titleFor(messages))
    }

    @Test
    fun sessionsAreStablePerConversationAndDistinctAcrossConversations() {
        val first = ConversationStore.sessionFor("android:bubbleclaw", "c1700000000001")
        val same = ConversationStore.sessionFor("android:bubbleclaw", "c1700000000001")
        val other = ConversationStore.sessionFor("android:bubbleclaw", "c1700000000002")
        assertEquals(first, same)
        assertNotEquals(first, other)
        assertTrue(first.startsWith("android:bubbleclaw:"))
    }

    private fun meta(id: String, title: String, preview: String = "") =
        ConversationStore.ConversationMeta(id, title, 0L, "s", preview = preview, messageCount = 1)

    @Test
    fun summaryCountsVisibleMessagesAndBuildsAOneLinePreview() {
        val messages = listOf(
            ChatMessage.user("Bonjour"),
            ChatMessage(role = "tool", text = "ok", toolCallId = "c1", isToolActivity = true),
            ChatMessage.assistant("**Salut** !\n\nComment  `ça` va ?"),
            ChatMessage(role = "assistant", text = "Injoignable", isError = true)
        )
        val summary = ConversationStore.summarize(meta("c1", "Bonjour").copy(messageCount = 0), messages)
        assertEquals(2, summary.messageCount)
        assertEquals("Salut ! Comment ça va ?", summary.preview)
        assertFalse(summary.isEmpty)
        assertFalse(summary.hasVoice)
        val voice = ConversationStore.summarize(meta("c2", "x"), listOf(ChatMessage.user("Hey").copy(isVoice = true)))
        assertTrue(voice.hasVoice)
        assertEquals("Toi : Hey", voice.preview)
        assertTrue(ConversationStore.summarize(meta("c3", "x"), emptyList()).isEmpty)
    }

    @Test
    fun previewIsClipped() {
        val long = "mot ".repeat(60)
        val preview = ConversationStore.previewOf(ChatMessage.assistant(long), max = 20)
        assertTrue(preview.length <= 21)
        assertTrue(preview.endsWith("…"))
    }

    @Test
    fun searchIgnoresCaseAndAccentsAndMatchesEveryWord() {
        val list = listOf(
            meta("a", "Recette des crêpes", "Toi : il faut du lait"),
            meta("b", "Météo de demain", "Il fera beau à Lyon"),
            meta("c", "Courses", "Pense aux CRÊPES")
        )
        assertEquals(listOf("a", "c"), ConversationStore.filter(list, "crepes").map { it.id })
        assertEquals(listOf("b"), ConversationStore.filter(list, "METEO lyon").map { it.id })
        assertEquals(listOf("a"), ConversationStore.filter(list, "lait crêpe").map { it.id })
        assertEquals(3, ConversationStore.filter(list, "  ").size)
        assertTrue(ConversationStore.filter(list, "piscine").isEmpty())
    }
}
