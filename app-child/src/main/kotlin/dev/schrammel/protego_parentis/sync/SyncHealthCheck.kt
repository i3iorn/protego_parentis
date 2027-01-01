package dev.schrammel.protego_parentis.sync

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dev.schrammel.protego_parentis.diagnostics.DiagnosticEvent
import dev.schrammel.protego_parentis.diagnostics.Diagnostics
import java.time.Instant

/**
 * A running success/failure tally of one sync stage: turning an inbound envelope
 * back into a message ([Stage.DECRYPT]), publishing one ([Stage.PUBLISH]),
 * polling for more ([Stage.POLL]), or holding the realtime stream
 * ([Stage.STREAM]).
 *
 * On a public ntfy topic an occasional undecryptable line is someone else's
 * traffic and is expected. A working family on a quiet topic sees virtually
 * 100% decrypt success — and virtually 100% publish/poll/stream success. When
 * one stage breaks (the passphrase keying envelopes doesn't match, the relay
 * credentials are refused, the server is unreachable) every attempt at that
 * stage fails and no successes arrive. Counting that ratio turns a silently
 * broken stage into a loggable signal instead of a diagnostic mystery: the
 * per-attempt failure lines each stage already records roll out of the
 * bounded diagnostic log within the hour, but the dominance alert below is
 * what survives to be shared.
 *
 * Counts are kept in a rolling window so a long stretch of healthy traffic
 * cannot mask a fresh break: once the window is full both counters halve,
 * keeping the ratio responsive to the present rather than the past.
 *
 * The last-success timestamp per stage is kept alongside the counters so
 * staleness ("nothing has got through for six hours") is answerable from the
 * same store — see [snapshot] and [lastSuccessAt].
 */
internal class SyncHealthCheck(context: Context) {

    /** The sync stages whose health is tallied. One tally each, same rules. */
    enum class Stage(
        val prefix: String,
        val alert: DiagnosticEvent,
        val flaggedKey: String,
    ) {
        // The decrypt keys keep their original names: installs that already
        // counted decrypts before stages existed keep their history.
        DECRYPT("decrypt", DiagnosticEvent.SYNC_DECRYPT_FAILURES_HIGH, "decrypt_failures_flagged"),
        PUBLISH("publish", DiagnosticEvent.SYNC_PUBLISH_FAILURES_HIGH, "publish_failures_flagged"),
        POLL("poll", DiagnosticEvent.SYNC_POLL_FAILURES_HIGH, "poll_failures_flagged"),
        STREAM("stream", DiagnosticEvent.SYNC_STREAM_FAILURES_HIGH, "stream_failures_flagged"),
    }

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    /** Record one decrypt attempt's outcome. Kept for the receiver's call site. */
    fun recordDecrypt(success: Boolean) = record(Stage.DECRYPT, success)

    /** Record one attempt at [stage] and its outcome. */
    fun record(stage: Stage, success: Boolean) {
        var ok = prefs.getLong(okKey(stage), 0)
        var fail = prefs.getLong(failKey(stage), 0)
        if (success) ok++ else fail++

        // Decay once the window is full so history can't drown out a fresh break.
        if (ok + fail >= WINDOW_SIZE) {
            ok /= 2
            fail /= 2
        }
        prefs.edit {
            putLong(okKey(stage), ok)
            putLong(failKey(stage), fail)
            if (success) putLong(lastOkKey(stage), Instant.now().toEpochMilli())
        }
        updateDiagnostic(stage, ok, fail)
    }

    /** The current window counts for [stage]. */
    fun snapshot(stage: Stage): Snapshot =
        Snapshot(prefs.getLong(okKey(stage), 0), prefs.getLong(failKey(stage), 0))

    /** The decrypt window counts, as before stages existed. */
    fun snapshot(): Snapshot = snapshot(Stage.DECRYPT)

    /** When [stage] last succeeded, or null if it never has in this store. */
    fun lastSuccessAt(stage: Stage): Instant? =
        prefs.getLong(lastOkKey(stage), 0L).takeIf { it > 0 }?.let(Instant::ofEpochMilli)

    /**
     * Whether [stage] has attempts on record and its last success is older
     * than [maxAge] at [now]. A stage with no attempts yet is not stale.
     */
    fun isStale(stage: Stage, maxAge: kotlin.time.Duration, now: Instant = Instant.now()): Boolean {
        if (snapshot(stage).total == 0L) return false
        val last = lastSuccessAt(stage)?.toEpochMilli() ?: 0L
        return successIsStale(last, now.toEpochMilli(), maxAge.inWholeMilliseconds)
    }

    /** Clears every stage's window and flags — used between family setups. */
    fun reset() {
        prefs.edit {
            Stage.entries.forEach { stage ->
                remove(okKey(stage))
                remove(failKey(stage))
                remove(lastOkKey(stage))
                remove(stage.flaggedKey)
            }
        }
    }

    private fun updateDiagnostic(stage: Stage, ok: Long, fail: Long) {
        val flagged = prefs.getBoolean(stage.flaggedKey, false)
        val dominant = failuresDominate(ok, fail)
        when {
            dominant && !flagged -> {
                Diagnostics.record(
                    appContext,
                    stage.alert,
                    mapOf("stage" to stage.ordinal.toLong(), "failed" to fail, "succeeded" to ok),
                )
                prefs.edit { putBoolean(stage.flaggedKey, true) }
            }
            !dominant && flagged -> {
                // Recovered after being flagged: allow a later regression to report again.
                prefs.edit { putBoolean(stage.flaggedKey, false) }
            }
        }
    }

    private fun okKey(stage: Stage): String = "${stage.prefix}_ok"
    private fun failKey(stage: Stage): String = "${stage.prefix}_fail"
    private fun lastOkKey(stage: Stage): String = "last_ok_${stage.prefix}"

    data class Snapshot(val succeeded: Long, val failed: Long) {
        val total: Long get() = succeeded + failed
        val failureRatio: Double get() = if (total == 0L) 0.0 else failed.toDouble() / total
    }

    private companion object {
        const val FILE_NAME = "sync_health"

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
internal fun failuresDominate(succeeded: Long, failed: Long): Boolean {
    return failed >= MIN_FAILURES_FOR_ALERT && failed > succeeded * DOMINANCE_RATIO
}

/** [failuresDominate] under its original, decrypt-specific name. */
internal fun decryptFailuresDominate(succeeded: Long, failed: Long): Boolean =
    failuresDominate(succeeded, failed)

/**
 * Whether the last success at [lastSuccessMillis] is older than [maxAgeMillis]
 * at [nowMillis] — the staleness half of the health tally, kept pure so a test
 * can pin the boundary without a clock. A stage that has never succeeded
 * (0) is stale by this measure once anything has been attempted; callers that
 * want "never attempted yet is fine" check the attempt count first.
 */
internal fun successIsStale(lastSuccessMillis: Long, nowMillis: Long, maxAgeMillis: Long): Boolean =
    nowMillis - lastSuccessMillis > maxAgeMillis

private const val MIN_FAILURES_FOR_ALERT = 10L
private const val DOMINANCE_RATIO = 3L
