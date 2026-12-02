package dev.schrammel.protego_parentis.security

import android.content.Context
import kotlin.time.Duration

/**
 * Tracks failed PIN attempts and enforces the [PinBackoff] curve.
 *
 * The persistence and timing rules live in [LockoutCounter]; this class only
 * supplies the PIN's own keys and curve. Its own keys keep a fumbled recovery
 * code from extending a PIN lockout, and the other way round.
 */
class PinAttempts(context: Context) {

    private val counter = LockoutCounter(
        context = context,
        file = FILE_NAME,
        keyFailures = KEY_FAILURES,
        keyLastFailure = KEY_LAST_FAILURE_ELAPSED,
        keyBootMarker = KEY_BOOT_MARKER,
        curve = PinBackoff::lockoutAfter,
    )

    /** How long until another attempt is accepted. Zero when unlocked. */
    fun lockoutRemaining(): Duration = counter.lockoutRemaining()

    val isLockedOut: Boolean get() = counter.isLockedOut

    fun recordFailure() = counter.recordFailure()

    fun recordSuccess() = counter.recordSuccess()

    private companion object {
        const val FILE_NAME = "pin_attempts"
        const val KEY_FAILURES = "consecutive_failures"
        const val KEY_LAST_FAILURE_ELAPSED = "last_failure_elapsed"
        const val KEY_BOOT_MARKER = "boot_marker"
    }
}
