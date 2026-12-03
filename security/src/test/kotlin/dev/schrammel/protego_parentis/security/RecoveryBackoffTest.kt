package dev.schrammel.protego_parentis.security

import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import org.junit.Assert.assertEquals
import org.junit.Test

/** The recovery curve: a steeper floor and a day-long ceiling than the PIN's. */
class RecoveryBackoffTest {

    @Test
    fun `the first few wrong codes cost nothing`() {
        assertEquals(Duration.ZERO, RecoveryBackoff.lockoutAfter(0))
        assertEquals(Duration.ZERO, RecoveryBackoff.lockoutAfter(RecoveryBackoff.FREE_ATTEMPTS))
    }

    @Test
    fun `the first lockout is fifteen minutes`() {
        assertEquals(15.minutes, RecoveryBackoff.lockoutAfter(RecoveryBackoff.FREE_ATTEMPTS + 1))
    }

    @Test
    fun `the lockout doubles after that`() {
        assertEquals(30.minutes, RecoveryBackoff.lockoutAfter(RecoveryBackoff.FREE_ATTEMPTS + 2))
        assertEquals(60.minutes, RecoveryBackoff.lockoutAfter(RecoveryBackoff.FREE_ATTEMPTS + 3))
    }

    @Test
    fun `a sustained attack is capped at a full day`() {
        assertEquals(24.hours, RecoveryBackoff.lockoutAfter(40))
        assertEquals(24.hours, RecoveryBackoff.lockoutAfter(400))
    }

    @Test
    fun `a negative count is treated as no failures`() {
        assertEquals(Duration.ZERO, RecoveryBackoff.lockoutAfter(-3))
    }
}
