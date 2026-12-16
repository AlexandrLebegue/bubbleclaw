package dev.bubbleclaw

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SentenceChunkerTest {

    private fun streamAll(chunker: SentenceChunker, pieces: List<String>): List<String> {
        val out = ArrayList<String>()
        for (piece in pieces) out.addAll(chunker.feed(piece))
        out.addAll(chunker.flush())
        return out
    }

    @Test
    fun splitsOnTerminatorsOnlyOnceFollowedBySpace() {
        val chunker = SentenceChunker()
        assertEquals(emptyList<String>(), chunker.feed("Bonjour Alex."))
        assertEquals(listOf("Bonjour Alex."), chunker.feed(" Il fait beau"))
        assertEquals(listOf("Il fait beau !"), chunker.feed(" ! Et toi ?"))
        assertEquals(listOf("Et toi ?"), chunker.flush())
    }

    @Test
    fun handlesEllipsisQuestionAndNewLines() {
        val result = streamAll(SentenceChunker(), listOf("Hmm… je vois", ". Vraiment ?! Oui\nSuite"))
        assertEquals(listOf("Hmm…", "je vois.", "Vraiment ?!", "Oui", "Suite"), result)
    }

    @Test
    fun streamedTokenByTokenGivesSameResultAsWhole() {
        val text = "Il est 14 h 30. La réunion commence à 15 h. Pense à ton badge !"
        val whole = streamAll(SentenceChunker(), listOf(text))
        val tokens = streamAll(SentenceChunker(), text.map { it.toString() })
        assertEquals(whole, tokens)
        assertEquals(3, whole.size)
    }

    @Test
    fun doesNotSplitDecimalsNorListMarkers() {
        val result = streamAll(SentenceChunker(), listOf("La version 3.5 est sortie. 1. Ouvre l'app. 2. Touche le micro."))
        // The list numbers are not split off as sentences, and are not read aloud either.
        assertEquals(listOf("La version 3.5 est sortie.", "Ouvre l'app.", "Touche le micro."), result)
    }

    @Test
    fun mergesTooShortFragmentsWithTheNextSentence() {
        val result = streamAll(SentenceChunker(), listOf("Ok. Je lance la musique."))
        assertEquals(listOf("Ok. Je lance la musique."), result)
    }

    @Test
    fun stripsMarkdownFromSentences() {
        val result = streamAll(
            SentenceChunker(),
            listOf("## Titre\n- **Gras** et *italique*.\n", "Voir [la doc](https://x.y) et `code` 🦞 !")
        )
        assertEquals(listOf("Titre", "Gras et italique.", "Voir la doc et code !"), result)
    }

    @Test
    fun dropsReasoningBlocksEvenWhenSplitAcrossDeltas() {
        val chunker = SentenceChunker()
        val out = ArrayList<String>()
        out += chunker.feed("<think>L'utilisateur veut. Une")
        out += chunker.feed(" réponse.</think>Voilà")
        out += chunker.feed(" la réponse. Fin.")
        out += chunker.flush()
        assertEquals(listOf("Voilà la réponse.", "Fin."), out)
    }

    @Test
    fun unterminatedReasoningIsNeverSpoken() {
        val result = streamAll(SentenceChunker(), listOf("Bonjour. <think>je réfléchis encore. Et encore."))
        assertEquals(listOf("Bonjour."), result)
    }

    @Test
    fun codeFencesAndTableRulesAreSkipped() {
        val result = streamAll(SentenceChunker(), listOf("```kotlin\nval x = 1\n```\n| a | b |\n|---|---|\nFin."))
        assertEquals(listOf("val x = 1", "a, b", "Fin."), result)
    }

    @Test
    fun softSplitsVeryLongSentencesOnCommas() {
        val long = "mot ".repeat(60).trim() + ", et la suite arrive ensuite."
        val result = streamAll(SentenceChunker(softLimit = 100), listOf(long))
        assertEquals(2, result.size)
        assertTrue(result[0].endsWith("mot"))
        assertEquals("et la suite arrive ensuite.", result[1])
    }
}
