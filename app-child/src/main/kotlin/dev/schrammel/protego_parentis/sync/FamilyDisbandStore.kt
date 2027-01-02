package dev.schrammel.protego_parentis.sync

import android.content.Context
import androidx.core.content.edit

/**
 * Local record that a parent announced the family disbanded (#464).
 *
 * Kept in its own tiny preference file rather than family caches wiped by
 * `FamilyData.forget`, so a phone that left (or a child that kept its membership
 * by design under [dev.schrammel.protego_parentis.sync.core.Enrolment.shouldAcceptRevoke])
 * still shows a persistent disband banner until dismissed or a new family is
 * joined. Also latches the one-time disband notification so SSE overlap, poll
 * catch-up and replica repair of the same disband never re-alert repeatedly.
 *
 * Not a rule store: decides nothing about enforcement.
 */
class FamilyDisbandStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    val disbandedAtMillis: Long?
        get() = prefs.getLong(KEY_DISBANDED_AT_MS, 0L).takeIf { it > 0L }

    fun record(atMillis: Long) {
        prefs.edit(commit = true) { putLong(KEY_DISBANDED_AT_MS, atMillis) }
    }

    /** Returns true exactly once per stored disband until [clear]. */
    fun markNotifiedIfFirst(): Boolean = synchronized(LOCK) {
        if (prefs.getBoolean(KEY_NOTIFIED, false)) return@synchronized false
        prefs.edit(commit = true) { putBoolean(KEY_NOTIFIED, true) }
        true
    }

    fun clear() {
        prefs.edit(commit = true) { clear() }
    }

    private companion object {
        private val LOCK = Any()
        private const val FILE_NAME = "family_disband"
        private const val KEY_DISBANDED_AT_MS = "disbanded_at_ms"
        private const val KEY_NOTIFIED = "notified"
    }
}
