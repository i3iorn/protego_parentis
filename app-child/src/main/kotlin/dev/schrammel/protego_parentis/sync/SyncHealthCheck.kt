package dev.schrammel.protego_parentis.sync

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dev.schrammel.protego_parentis.diagnostics.DiagnosticEvent
import dev.schrammel.protego_parentis.diagnostics.Diagnostics

/**
 * A running success/failure tally of one stage: turning an inbound envelope back
 * into a sync message.
 *
 * On a public ntfy topic an occasional undecryptable line is someone else's
 * traffic and is expected. A working family on a quiet topic sees virtually
 * 100% decrypt success. When the same family's messages stop opening — because
 * the passphrase keying the envelope doesn't match — every inbound line fails
 * and no successes arrive. Counting that ratio turns a permanently silent
 * family into a loggable signal instead of a diagnostic mystery.
 *
 * Counts are kept in a rolling window so a long stretch of healthy traffic
 * cannot mask a fresh mismatch: once the window is full both counters halve,
 * keeping the ratio responsive to the present rather than the past.
 */
internal class SyncHealthCheck(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    /** Record one decryption attempt's outcome. */
    fun recordDecrypt(success: Boolean) {
        var ok = prefs.getLong(KEY_OK, 0)
        var fail = prefs.getLong(KEY_FAIL, 0)
        if (success) ok++ else fail++

        // Decay once the window is full so history can't drown out a fresh break.
        if (ok + fail >= WINDOW_SIZE) {
            ok /= 2
            fail /= 2
        }
        prefs.edit {
            putLong(KEY_OK, ok)
            putLong(KEY_FAIL, fail)
        }
        updateDiagnostic(ok, fail)
    }

    /** The current window counts. */
    fun snapshot(): Snapshot =
        Snapshot(prefs.getLong(KEY_OK, 0), prefs.getLong(KEY_FAIL, 0))

    /** Clears the window and any raised flag — used between family setups. */
    fun reset() {
        prefs.edit {
            remove(KEY_OK)
            remove(KEY_FAIL)
            remove(KEY_FLAGGED)
        }
    }

    private fun updateDiagnostic(ok: Long, fail: Long) {
        val flagged = prefs.getBoolean(KEY_FLAGGED, false)
        val dominant = decryptFailuresDominate(ok, fail)
        when {
            dominant && !flagged -> {
                Diagnostics.record(appContext, DiagnosticEvent.SYNC_DECRYPT_FAILURES_HIGH)
                prefs.edit { putBoolean(KEY_FLAGGED, true) }
            }
            !dominant && flagged -> {
                // Recovered after being flagged: allow a later regression to report again.
                prefs.edit { putBoolean(KEY_FLAGGED, false) }
            }
        }
    }

    data class Snapshot(val succeeded: Long, val failed: Long) {
        val total: Long get() = succeeded + failed
        val failureRatio: Double get() = if (total == 0L) 0.0 else failed.toDouble() / total
    }

    private companion object {
        const val FILE_NAME = "sync_health"
        const val KEY_OK = "decrypt_ok"
        const val KEY_FAIL = "decrypt_fail"
        const val KEY_FLAGGED = "decrypt_failures_flagged"

        /** How large the rolling window gets before both counters halve. */
        const val WINDOW_SIZE = 100L
    }
}

/**
 * The decision behind [SyncHealthCheck], extracted so a plain-JVM test can pin
 * it without a SharedPreferences instance: failures are "running much higher"
 * than successes when there are enough failures to be meaningful (not the odd
 * stranger on a public topic) and they outnumber successes several times over.
 */
internal fun decryptFailuresDominate(succeeded: Long, failed: Long): Boolean {
    return failed >= MIN_FAILURES_FOR_ALERT && failed > succeeded * DOMINANCE_RATIO
}

private const val MIN_FAILURES_FOR_ALERT = 10L
private const val DOMINANCE_RATIO = 3L
