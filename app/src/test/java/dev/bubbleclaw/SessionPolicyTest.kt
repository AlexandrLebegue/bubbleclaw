package dev.bubbleclaw

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionPolicyTest {

    private val now = 1_800_000_000_000L
    private val minute = 60_000L

    @Test
    fun emptyConversationIsAlwaysReused() {
        for (choice in SessionPolicy.CHOICES) assertFalse(SessionPolicy.shouldStartNew(null, now, choice))
    }

    @Test
    fun idleDelayIsRespected() {
        assertFalse(SessionPolicy.shouldStartNew(now - 9 * minute, now, 10))
        assertTrue(SessionPolicy.shouldStartNew(now - 10 * minute, now, 10))
        assertTrue(SessionPolicy.shouldStartNew(now - 45 * minute, now, 30))
    }

    @Test
    fun everyOpeningAndNeverModes() {
        assertTrue(SessionPolicy.shouldStartNew(now - 1_000, now, SessionPolicy.EVERY_OPENING))
        assertFalse(SessionPolicy.shouldStartNew(now - 1000 * minute, now, SessionPolicy.NEVER))
    }
}
