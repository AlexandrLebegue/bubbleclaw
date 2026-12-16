package dev.bubbleclaw

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceTextTest {

    @Test
    fun cleanRemovesMarkdownLinksAndEmoji() {
        assertEquals("Salut toi !", VoiceText.clean("**Salut** _toi_ ! 👋"))
        assertEquals("Ouvre Réglages", VoiceText.clean("> 1. Ouvre [Réglages](app://settings)"))
        assertEquals("snake_case reste", VoiceText.clean("`snake_case` reste"))
        assertEquals("", VoiceText.clean("```"))
        assertEquals("", VoiceText.clean("  ** ✨ **  "))
    }

    @Test
    fun displayTextHidesReasoning() {
        assertEquals("Réponse", VoiceText.displayText("<think>blabla</think>Réponse"))
        assertEquals("Début", VoiceText.displayText("Début <think>en cours"))
    }

    @Test
    fun emptyTranscriptsAndWhisperHallucinationsAreIgnored() {
        assertTrue(VoiceText.isEmptyTranscript(""))
        assertTrue(VoiceText.isEmptyTranscript(" ... "))
        assertTrue(VoiceText.isEmptyTranscript(null))
        assertTrue(VoiceText.isEmptyTranscript("Sous-titres réalisés par la communauté d'Amara.org"))
        assertFalse(VoiceText.isEmptyTranscript("Quelle heure est-il ?"))
    }
}
