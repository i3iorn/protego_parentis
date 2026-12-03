package dev.schrammel.protego_parentis.security

import android.content.Context
import kotlin.time.Duration

/**
 * Tracks failed recovery-code attempts and enforces the [RecoveryBackoff] curve.
 *
 * The same persistence and timing discipline as [PinAttempts], in its own keys
 * of the same `pin_attempts` file, so the two counters never touch.
 */
class RecoveryAttempts(context: Context) {

    private val counter = LockoutCounter(
        context = context,
        file = FILE_NAME,
        keyFailures = KEY_FAILURES,
        keyLastFailure = KEY_LAST_FAILURE_ELAPSED,
        keyBootMarker = KEY_BOOT_MARKER,
        curve = RecoveryBackoff::lockoutAfter,
    )

    /** How long until another attempt is accepted. Zero when unlocked. */
    fun lockoutRemaining(): Duration = counter.lockoutRemaining()

    val isLockedOut: Boolean get() = counter.isLockedOut

    fun recordFailure() = counter.recordFailure()

    fun recordSuccess() = counter.recordSuccess()

    private companion object {
        const val FILE_NAME = "pin_attempts"
        const val KEY_FAILURES = "recovery_consecutive_failures"
        const val KEY_LAST_FAILURE_ELAPSED = "recovery_last_failure_elapsed"
        const val KEY_BOOT_MARKER = "recovery_boot_marker"
    }
}
