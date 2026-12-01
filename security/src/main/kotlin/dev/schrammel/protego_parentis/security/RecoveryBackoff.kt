package dev.schrammel.protego_parentis.security

import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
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
    const val FREE_ATTEMPTS = 3

    private val FIRST_LOCKOUT = 15.minutes

    /** A full day between guesses makes a brute-force run years long. */
    private val MAX_LOCKOUT = 24.hours

    fun lockoutAfter(consecutiveFailures: Int): Duration {
        if (consecutiveFailures <= FREE_ATTEMPTS) return Duration.ZERO

        val doublings = consecutiveFailures - FREE_ATTEMPTS - 1
        val multiplier = 1 shl doublings.coerceIn(0, MAX_DOUBLINGS)
        return (FIRST_LOCKOUT * multiplier).coerceAtMost(MAX_LOCKOUT)
    }

    /** Enough doublings to exceed the cap; more would risk overflowing the shift. */
    private const val MAX_DOUBLINGS = 30
}
