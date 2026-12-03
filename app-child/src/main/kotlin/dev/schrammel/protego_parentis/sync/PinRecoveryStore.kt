package dev.schrammel.protego_parentis.sync

import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.model.Defaults
import java.time.Instant

/**
 * The two ends of a lost-PIN recovery exchange, one small preference file
 * (docs/PIN-RECOVERY.md, mechanism A).
 *
 * The child's end holds the one request it has raised — its nonce and when —
 * and nothing else: an approval arriving for a superseded or expired nonce is
 * refused against exactly this record. The parent's end holds the one request
 * it has been asked to approve, so the inbox card has something to render and
 * the approval something to bind to.
 *
 * Not a rule store: nothing here decides what a child may do or for how long,
 * so it stays out of [dev.schrammel.protego_parentis.rules] and the
 * `RulesInventoryTest` keyed-store list — this is security state, the same
 * category as the PIN hash and the attempt counters.
 */
class PinRecoveryStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    // ---- the child's end: the request this phone raised ----

    /** The nonce of the open request, or null when this phone is not asking. */
    fun openRequest(): OpenRequest? {
        val nonce = prefs.getString(KEY_OPEN_NONCE, null) ?: return null
        val raisedAt = prefs.getLong(KEY_OPEN_RAISED_AT, 0L)
        if (raisedAt <= 0L) return null
        return OpenRequest(nonce, Instant.ofEpochMilli(raisedAt))
    }

    fun saveOpenRequest(nonce: String, now: Instant) {
        prefs.edit(commit = true) {
            putString(KEY_OPEN_NONCE, nonce)
            putLong(KEY_OPEN_RAISED_AT, now.toEpochMilli())
        }
    }

    fun clearOpenRequest() {
        prefs.edit(commit = true) {
            remove(KEY_OPEN_NONCE)
            remove(KEY_OPEN_RAISED_AT)
            remove(KEY_OPEN_APPROVALS)
        }
    }

    // ---- the parent's end: the request awaiting a decision ----

    /** The request a child raised and no parent has answered yet, or null. */
    fun incomingRequest(): IncomingRequest? {
        val nonce = prefs.getString(KEY_INCOMING_NONCE, null) ?: return null
        val childId = prefs.getString(KEY_INCOMING_CHILD_ID, null) ?: return null
        val receivedAt = prefs.getLong(KEY_INCOMING_RECEIVED_AT, 0L)
        if (receivedAt <= 0L) return null
        return IncomingRequest(
            nonce = nonce,
            childDevice = childId,
            childName = prefs.getString(KEY_INCOMING_CHILD_NAME, null).orEmpty(),
            receivedAt = Instant.ofEpochMilli(receivedAt),
        )
    }

    fun saveIncomingRequest(
        nonce: String,
        childDevice: String,
        childName: String,
        now: Instant,
    ) {
        prefs.edit(commit = true) {
            putString(KEY_INCOMING_NONCE, nonce)
            putString(KEY_INCOMING_CHILD_ID, childDevice)
            putString(KEY_INCOMING_CHILD_NAME, childName)
            putLong(KEY_INCOMING_RECEIVED_AT, now.toEpochMilli())
        }
    }

    fun clearIncomingRequest() {
        prefs.edit(commit = true) {
            remove(KEY_INCOMING_NONCE)
            remove(KEY_INCOMING_CHILD_ID)
            remove(KEY_INCOMING_CHILD_NAME)
            remove(KEY_INCOMING_RECEIVED_AT)
        }
    }

    /** The request this phone raised, awaiting parent approval. */
    data class OpenRequest(val nonce: String, val raisedAt: Instant) {
        /** The TTL is a security property, not a preference; see [Defaults]. */
        fun isExpiredAt(now: Instant): Boolean = now.isAfter(
            raisedAt.plusSeconds(Defaults.PIN_RECOVERY_REQUEST_TTL_MINUTES * 60),
        )
    }

    /**
     * Records one approving device against the open request and returns how
     * many *distinct* devices have approved — the quorum count. The same
     * device approving twice counts once; approval lists live only as long
     * as the open request they answer.
     */
    fun recordApproval(approverDevice: String): Int {
        val approvals = prefs.getStringSet(KEY_OPEN_APPROVALS, emptySet()).orEmpty() +
            setOf(approverDevice)
        prefs.edit(commit = true) { putStringSet(KEY_OPEN_APPROVALS, approvals) }
        return approvals.size
    }

    /** A child's request this phone may approve, until it lapses. */
    data class IncomingRequest(
        val nonce: String,
        val childDevice: String,
        val childName: String,
        val receivedAt: Instant,
    ) {
        /** The TTL is a security property, not a preference; see [Defaults]. */
        fun isExpiredAt(now: Instant): Boolean = now.isAfter(
            receivedAt.plusSeconds(Defaults.PIN_RECOVERY_REQUEST_TTL_MINUTES * 60),
        )
    }

    private companion object {
        const val FILE_NAME = "pin_recovery"
        const val KEY_OPEN_NONCE = "open_nonce"
        const val KEY_OPEN_RAISED_AT = "open_raised_at"
        const val KEY_OPEN_APPROVALS = "open_approvals"
        const val KEY_INCOMING_NONCE = "incoming_nonce"
        const val KEY_INCOMING_CHILD_ID = "incoming_child_id"
        const val KEY_INCOMING_CHILD_NAME = "incoming_child_name"
        const val KEY_INCOMING_RECEIVED_AT = "incoming_received_at"
    }
}
