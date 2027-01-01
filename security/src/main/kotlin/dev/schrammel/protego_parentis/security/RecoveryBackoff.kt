package dev.schrammel.protego_parentis.security

import dev.schrammel.protego_parentis.model.Defaults
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * How long to refuse recovery-code attempts after repeated failures.
 *
 * The same shape as [PinBackoff], with a steeper floor and ceiling: the
 * break-glass code is typed rarely — a handful of times in the phone's life —
 * so a wrong guess costs far more, and a sustained attack hits a full day
 * between tries rather than fifteen minutes. Separate from the PIN curve on
 * purpose: someone fumbling the code field must not lock out the PIN field
 * they may still remember, and the other way round.
 *
 * Internal: [RecoveryAttempts] is the lockout entry point and already exposes
 * the curve's effect as a plain [Duration].
 */
internal object RecoveryBackoff {

    /** Failures allowed before any delay is imposed. */
    const val FREE_ATTEMPTS = Defaults.RECOVERY_BACKOFF_FREE_ATTEMPTS

    private val curve = DoublingBackoff(
        freeAttempts = FREE_ATTEMPTS,
        firstLockout = Defaults.RECOVERY_BACKOFF_BASE_MINUTES.minutes,
        // A full day between guesses makes a brute-force run years long.
        maxLockout = Defaults.RECOVERY_BACKOFF_MAX_MINUTES.minutes,
        maxDoublings = 30,
    )

    fun lockoutAfter(consecutiveFailures: Int): Duration = curve.lockoutAfter(consecutiveFailures)
}
