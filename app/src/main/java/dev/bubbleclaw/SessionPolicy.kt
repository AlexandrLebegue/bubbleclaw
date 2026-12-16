package dev.bubbleclaw

/**
 * Decides when opening the chat or the voice screen should start a fresh conversation
 * instead of continuing the active one. Older conversations stay saved and can be
 * reopened from the conversation picker. Pure Kotlin, covered by JVM tests.
 */
object SessionPolicy {

    /** Start a new conversation on every opening. */
    const val EVERY_OPENING = 0

    /** Always continue the active conversation. */
    const val NEVER = -1

    const val DEFAULT_MINUTES = 10

    /** Choices offered in the settings, in display order. */
    val CHOICES = listOf(EVERY_OPENING, 5, 10, 30, NEVER)

    /**
     * @param lastActivity timestamp of the last message of the active conversation, or
     *   null when it is empty (an empty conversation is always reused).
     * @param minutes [EVERY_OPENING], [NEVER] or an idle delay in minutes.
     */
    fun shouldStartNew(lastActivity: Long?, now: Long, minutes: Int): Boolean {
        if (lastActivity == null || minutes == NEVER) return false
        if (minutes <= EVERY_OPENING) return true
        return now - lastActivity >= minutes * 60_000L
    }
}
