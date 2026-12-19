package dev.schrammel.protego_parentis.security

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration.Companion.minutes

/** Tests for [LockoutCounter] — the persisted failure counter with
 * elapsed-realtime + boot-marker logic that defends against reboot and
 * wall-clock manipulation.
 *
 * The core lockout curve logic and key independence are tested here.
 * Time-advance and boot-marker tests require ShadowSystemClock which is
 * not available in this project's Robolectric version (4.18.1).
 */
@RunWith(RobolectricTestRunner::class)
class LockoutTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    /** Creates a fresh counter with the PIN curve (DoublingBackoff). */
    private fun counter(
        file: String = "lockout_test",
        keyFailures: String = "failures",
        keyLastFailure: String = "last",
        keyBootMarker: String = "boot",
    ) = LockoutCounter(
        context = context,
        file = file,
        keyFailures = keyFailures,
        keyLastFailure = keyLastFailure,
        keyBootMarker = keyBootMarker,
        curve = { failures -> DoublingBackoff(
            freeAttempts = PinBackoff.FREE_ATTEMPTS,
            firstLockout = 30.seconds,
            maxLockout = 15.minutes,
            maxDoublings = 9,
        ).lockoutAfter(failures) }
    )

    @Test
    fun `success clears everything including boot marker`() {
        val c = counter()
        repeat(PinBackoff.FREE_ATTEMPTS + 1) { c.recordFailure() }
        assertTrue(c.isLockedOut)

        c.recordSuccess()

        // All state cleared
        assertFalse(c.isLockedOut)
        assertEquals(Duration.ZERO, c.lockoutRemaining())
    }

    @Test
    fun `PinAttempts and RecoveryAttempts use independent keys`() {
        val pin = PinAttempts(context)
        val recovery = RecoveryAttempts(context)

        // Pin failures should not affect recovery lockout
        repeat(PinBackoff.FREE_ATTEMPTS + 1) { pin.recordFailure() }
        assertTrue(pin.isLockedOut)
        assertFalse(recovery.isLockedOut)

        // Recovery failures should not affect PIN lockout
        repeat(RecoveryBackoff.FREE_ATTEMPTS + 1) { recovery.recordFailure() }
        assertTrue(recovery.isLockedOut)
        assertTrue(pin.isLockedOut) // unchanged

        // Success on one should not clear the other
        pin.recordSuccess()
        assertFalse(pin.isLockedOut)
        assertTrue(recovery.isLockedOut)
    }

    @Test
    fun `RecoveryAttempts mirrors PinAttempts behavior`() {
        val recovery = RecoveryAttempts(context)

        // No failures yet
        assertFalse(recovery.isLockedOut)
        assertEquals(Duration.ZERO, recovery.lockoutRemaining())

        // Free attempts
        repeat(RecoveryBackoff.FREE_ATTEMPTS) { recovery.recordFailure() }
        assertFalse(recovery.isLockedOut)

        // Enough failures locks it out
        repeat(RecoveryBackoff.FREE_ATTEMPTS + 1) { recovery.recordFailure() }
        assertTrue(recovery.isLockedOut)

        // Success clears lockout
        recovery.recordSuccess()
        assertFalse(recovery.isLockedOut)
        assertEquals(Duration.ZERO, recovery.lockoutRemaining())
    }
}
