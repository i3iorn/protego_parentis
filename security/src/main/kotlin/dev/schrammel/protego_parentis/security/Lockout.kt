package dev.schrammel.protego_parentis.security

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import androidx.core.content.edit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * A failure counter persisted across restarts and paired with a backoff curve.
 *
 * The persisted half of both lockouts is identical and security-relevant: the
 * count must survive a restart, and the time since the last failure must be
 * measured with [SystemClock.elapsedRealtime] because the wall clock is
 * attacker-controlled. Keeping two copies made that reasoning easy to fix in
 * one and forget in the other.
 *
 * Each counter gets its own key names in the same preferences file, so a
 * fumbled recovery code still cannot extend a PIN lockout.
 */
internal class LockoutCounter(
    context: Context,
    file: String,
    private val keyFailures: String,
    private val keyLastFailure: String,
    private val keyBootMarker: String,
    private val curve: (Int) -> Duration,
) {
    internal val prefs = context.applicationContext
        .getSharedPreferences(file, Context.MODE_PRIVATE)

    /** How long until another attempt is accepted. Zero when unlocked. */
    fun lockoutRemaining(): Duration {
        val failures = prefs.getInt(keyFailures, 0)
        val lockout = curve(failures)
        if (lockout == Duration.ZERO) return Duration.ZERO

        val since = elapsedSinceLastFailure() ?: return lockout
        return (lockout - since).coerceAtLeast(Duration.ZERO)
    }

    val isLockedOut: Boolean get() = lockoutRemaining() > Duration.ZERO

    @SuppressLint("ApplySharedPref")
    fun recordFailure() {
        prefs.edit(commit = true) {
            putInt(keyFailures, prefs.getInt(keyFailures, 0) + 1)
            putLong(keyLastFailure, SystemClock.elapsedRealtime())
            putLong(keyBootMarker, bootMarker())
        }
    }

    @SuppressLint("ApplySharedPref")
    fun recordSuccess() {
        prefs.edit(commit = true) {
            remove(keyFailures)
            remove(keyLastFailure)
            remove(keyBootMarker)
        }
    }

    /**
     * Null when the device has rebooted since the last failure, because
     * elapsed-realtime restarts from zero and the stored value is meaningless.
     * The failure count deliberately survives: a reboot must not reset progress
     * towards the cap, or rebooting becomes the bypass.
     */
    private fun elapsedSinceLastFailure(): Duration? {
        if (prefs.getLong(keyBootMarker, -1L) != bootMarker()) return null
        val last = prefs.getLong(keyLastFailure, -1L)
        if (last < 0L) return null
        return (SystemClock.elapsedRealtime() - last).coerceAtLeast(0L).milliseconds
    }

    /**
     * Changes on every boot: wall clock minus uptime is the approximate moment
     * the device started, stable while running and different after a restart.
     */
    private fun bootMarker(): Long =
        (System.currentTimeMillis() - SystemClock.elapsedRealtime()) / BOOT_MARKER_PRECISION_MS

    private companion object {
        /** Coarse enough to absorb clock drift, fine enough to detect a reboot. */
        const val BOOT_MARKER_PRECISION_MS = 10_000L
    }
}

/**
 * The doubling lockout curve shared by the PIN and recovery-code counters.
 *
 * Only the parameters differ; the arithmetic, and its overflow guard, must not.
 */
internal class DoublingBackoff(
    private val freeAttempts: Int,
    private val firstLockout: Duration,
    private val maxLockout: Duration,
    private val maxDoublings: Int,
) {
    fun lockoutAfter(consecutiveFailures: Int): Duration {
        if (consecutiveFailures <= freeAttempts) return Duration.ZERO

        val doublings = consecutiveFailures - freeAttempts - 1
        // Cap the exponent before shifting so a long-running attack cannot
        // overflow the multiplier and wrap around to a short lockout.
        val multiplier = 1 shl doublings.coerceIn(0, maxDoublings)
        return (firstLockout * multiplier).coerceAtMost(maxLockout)
    }
}
