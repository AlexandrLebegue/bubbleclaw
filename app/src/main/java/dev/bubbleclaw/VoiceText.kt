package dev.bubbleclaw

/**
 * Pure text helpers for the voice mode: turns streamed markdown into short, speakable
 * sentences. No Android dependency so it is fully covered by JVM unit tests.
 */
object VoiceText {

    private val IMAGE = Regex("!\\[[^\\]]*]\\([^)]*\\)")
    private val LINK = Regex("\\[([^\\]]+)]\\([^)]*\\)")
    private val AUTOLINK = Regex("<(https?://[^>\\s]+)>")
    private val HTML_TAG = Regex("</?[a-zA-Z][^>]*>")
    private val LINE_PREFIX = Regex("^\\s*(#{1,6}\\s+|>\\s*|[-*+•]\\s+|\\d{1,3}[.)]\\s+)")
    private val TABLE_RULE = Regex("^[\\s|:\\-]+$")
    private val LONE_UNDERSCORE = Regex("(?<![\\p{L}\\p{N}])_+|_+(?![\\p{L}\\p{N}])")
    private val SPACES = Regex("\\s+")
    private val SPACE_BEFORE_COMMA = Regex("\\s+([,;])")

    /** Known Whisper hallucinations on silence or noise (French subtitles credits). */
    private val HALLUCINATIONS = listOf(
        "amara.org",
        "sous-titrage",
        "sous-titres réalisés",
        "sous-titres par",
        "merci d'avoir regardé",
        "abonnez-vous"
    )

    /**
     * Removes markdown, links, tags and emoji from one sentence or line so the TTS engine
     * reads natural text. Returns an empty string when nothing speakable remains.
     */
    fun clean(raw: String): String {
        var text = raw.replace("<think>", " ").replace("</think>", " ")
        if (text.trimStart().startsWith("```")) return ""
        if (TABLE_RULE.matches(text) && text.contains('-')) return ""
        // Nested prefixes ("> 1. ") are removed one after the other.
        while (true) {
            val stripped = LINE_PREFIX.replace(text, "")
            if (stripped == text) break
            text = stripped
        }
        text = IMAGE.replace(text, " ")
        text = LINK.replace(text) { it.groupValues[1] }
        text = AUTOLINK.replace(text) { it.groupValues[1] }
        text = HTML_TAG.replace(text, " ")
        text = text.replace("```", " ")
            .replace("`", "")
            .replace("**", "")
            .replace("__", "")
            .replace("~~", "")
            .replace("*", "")
            .replace('|', ',')
        text = LONE_UNDERSCORE.replace(text, " ")
        text = stripEmoji(text)
        text = SPACES.replace(text, " ").trim()
        text = SPACE_BEFORE_COMMA.replace(text, "$1")
        text = text.trim(',', ';', ' ')
        return if (speakableChars(text) == 0) "" else text
    }

    /** Streamed answer as shown on screen: reasoning blocks removed, whitespace kept. */
    fun displayText(raw: String): String {
        var text = raw
        while (true) {
            val open = text.indexOf("<think>")
            if (open < 0) break
            val close = text.indexOf("</think>", open)
            text = if (close < 0) text.substring(0, open) else text.removeRange(open, close + 8)
        }
        return text.replace("</think>", "").trim()
    }

    /** Count of letters and digits, used to reject fragments with nothing to say. */
    fun speakableChars(text: String): Int = text.count { it.isLetterOrDigit() }

    /** True when an STT result is empty or a known silence hallucination. */
    fun isEmptyTranscript(text: String?): Boolean {
        val value = text?.trim().orEmpty()
        if (speakableChars(value) == 0) return true
        val lower = value.lowercase()
        return HALLUCINATIONS.any { lower.contains(it) } && value.length < 120
    }

    private fun stripEmoji(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val skip = cp == 0x200D || cp in 0xFE00..0xFE0F || cp in 0x1F000..0x1FAFF ||
                cp in 0x2600..0x27BF || cp in 0x2B00..0x2BFF || cp in 0x1F1E6..0x1F1FF ||
                Character.getType(cp) == Character.OTHER_SYMBOL.toInt() ||
                Character.getType(cp) == Character.SURROGATE.toInt()
            if (!skip) out.appendCodePoint(cp)
            i += Character.charCount(cp)
        }
        return out.toString()
    }
}

/**
 * Incremental sentence splitter for a streamed answer. Feed deltas as they arrive and get
 * back cleaned sentences as soon as a boundary (`.`, `!`, `?`, `…`, new line) is certain.
 * Reasoning blocks (`<think>…</think>`) are dropped. Not thread safe: use from one thread.
 */
class SentenceChunker(
    private val minSpeakable: Int = 3,
    private val softLimit: Int = 220
) {
    private val pending = StringBuilder()

    /** Appends a delta and returns the sentences that are now complete. */
    fun feed(piece: String): List<String> {
        if (piece.isEmpty()) return emptyList()
        pending.append(piece)
        return drain(final = false)
    }

    /** Returns whatever is left once the stream is over and resets the chunker. */
    fun flush(): List<String> {
        val out = drain(final = true)
        pending.setLength(0)
        return out
    }

    fun reset() {
        pending.setLength(0)
    }

    private fun drain(final: Boolean): List<String> {
        stripThink(final)
        val out = ArrayList<String>()
        val limit = scanLimit(final)
        var start = 0
        var i = 0
        while (i < limit) {
            val c = pending[i]
            var cut = -1
            if (c == '\n') {
                cut = i + 1
            } else if (c in TERMINATORS) {
                var j = i
                while (j + 1 < limit && (pending[j + 1] in TERMINATORS || pending[j + 1] in CLOSERS)) j++
                if (j + 1 >= limit) {
                    if (final && limit == pending.length) cut = j + 1 else break
                } else if (pending[j + 1].isWhitespace() && !isListMarker(start, i)) {
                    cut = j + 1
                }
                i = j
            } else if (i - start >= softLimit && (c == ',' || c == ';' || c == ':') &&
                i + 1 < limit && pending[i + 1] == ' '
            ) {
                cut = i + 1
            }
            if (cut > 0) {
                val sentence = VoiceText.clean(pending.substring(start, cut))
                if (sentence.isEmpty()) {
                    start = cut
                } else if (VoiceText.speakableChars(sentence) >= minSpeakable || c == '\n') {
                    out.add(sentence)
                    start = cut
                }
                // Otherwise the fragment is too short ("Ok.") and is merged with the next one.
            }
            i++
        }
        if (final && start < pending.length) {
            val rest = VoiceText.clean(pending.substring(start))
            if (rest.isNotEmpty()) out.add(rest)
            start = pending.length
        }
        pending.delete(0, start)
        return out
    }

    /** Never scan into an unterminated reasoning block. */
    private fun scanLimit(final: Boolean): Int {
        val open = pending.indexOf(THINK_OPEN)
        return if (open >= 0 && !final) open else pending.length
    }

    private fun stripThink(final: Boolean) {
        while (true) {
            val open = pending.indexOf(THINK_OPEN)
            if (open < 0) break
            val close = pending.indexOf(THINK_CLOSE, open)
            if (close < 0) {
                if (final) pending.setLength(open)
                break
            }
            pending.delete(open, close + THINK_CLOSE.length)
        }
        // Some templates emit only the closing tag: drop the tag itself.
        var orphan = pending.indexOf(THINK_CLOSE)
        while (orphan >= 0) {
            pending.delete(orphan, orphan + THINK_CLOSE.length)
            orphan = pending.indexOf(THINK_CLOSE)
        }
    }

    /** "1. " at the start of a line is a list marker, not the end of a sentence. */
    private fun isListMarker(start: Int, terminator: Int): Boolean {
        if (pending[terminator] != '.') return false
        val segment = pending.substring(start, terminator).trim()
        return segment.isNotEmpty() && segment.length <= 3 && segment.all { it.isDigit() }
    }

    private companion object {
        const val THINK_OPEN = "<think>"
        const val THINK_CLOSE = "</think>"
        const val TERMINATORS = ".!?…"
        const val CLOSERS = "»\"')]*_"
    }
}
