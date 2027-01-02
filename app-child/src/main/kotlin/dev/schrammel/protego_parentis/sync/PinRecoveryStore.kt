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
 * refused against exactly this record. The parent's end holds one open request
 * per child device, keyed by that child's device id, so a second child asking
 * does not overwrite the first; the inbox renders every pending request and the
 * approval binds to the request's own nonce and child.
 *
 * Not a rule store: nothing here decides what a child may do or for how long,
 * so it stays out of [dev.schrammel.protego_parentis.rules] and the
 * `RulesInventoryTest` keyed-store list — this is security state, the same
 * category as the PIN hash and the attempt counters.
 */
class PinRecoveryStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    // ---- the child's end: the request this phone raised ----

    /** The open request this phone raised, or null when this phone is not asking. */
    fun openRequest(): OpenRequest? {
        val nonce = prefs.getString(KEY_OPEN_NONCE, null) ?: return null
        val raisedAt = prefs.getLong(KEY_OPEN_RAISED_AT, 0L)
        if (raisedAt <= 0L) return null
        val required = prefs.getLong(KEY_OPEN_REQUIRED_APPROVALS, 0L).toInt()
        val eligible = prefs.getStringSet(KEY_OPEN_ELIGIBLE_PARENTS, emptySet())
            .orEmpty()
            .toSet()
        return OpenRequest(nonce, Instant.ofEpochMilli(raisedAt), required, eligible)
    }

    /**
     * Stores a new open request in one atomic commit: fresh nonce, fresh raise
     * time, quorum snapshot, and NO carried-over approvals from any previous
     * nonce. Also records the quorum requirement and eligible parent set at
     * request creation so later roster churn cannot lower quorum mid-flight or
     * raise it so nobody can reach it.
     */
    fun saveOpenRequest(
        nonce: String,
        now: Instant,
        requiredApprovals: Int? = null,
        eligibleParentIds: Set<String>? = null,
    ) {
        val eligible = eligibleParentIds
            ?: RosterStore(appContext).parents().map { it.id.value }.toSet()
        val required = (requiredApprovals ?: eligible.size)
            .coerceIn(1, Defaults.PIN_RECOVERY_QUORUM_MAX)
        prefs.edit(commit = true) {
            putString(KEY_OPEN_NONCE, nonce)
            putLong(KEY_OPEN_RAISED_AT, now.toEpochMilli())
            putLong(KEY_OPEN_REQUIRED_APPROVALS, required.toLong())
            putStringSet(KEY_OPEN_ELIGIBLE_PARENTS, HashSet(eligible))
            remove(KEY_OPEN_APPROVALS)
        }
    }

    fun clearOpenRequest() {
        prefs.edit(commit = true) {
            remove(KEY_OPEN_NONCE)
            remove(KEY_OPEN_RAISED_AT)
            remove(KEY_OPEN_APPROVALS)
            remove(KEY_OPEN_REQUIRED_APPROVALS)
            remove(KEY_OPEN_ELIGIBLE_PARENTS)
        }
    }

    // ---- the parent's end: requests awaiting a decision, one per child ----

    /** Every stored request, most recently received first. */
    fun incomingRequests(): List<IncomingRequest> {
        val keys = prefs.all.keys
        return keys
            .filter { it.startsWith(KEY_INCOMING_PREFIX) && it.endsWith(KEY_INCOMING_NONCE_SUFFIX) }
            .mapNotNull { nonceKey ->
                val childId = nonceKey
                    .removePrefix(KEY_INCOMING_PREFIX)
                    .removeSuffix(KEY_INCOMING_NONCE_SUFFIX)
                if (childId.isEmpty()) return@mapNotNull null
                val nonce = prefs.getString(nonceKey, null) ?: return@mapNotNull null
                val receivedAt = prefs.getLong(incomingKey(childId, KEY_INCOMING_RECEIVED_SUFFIX), 0L)
                if (receivedAt <= 0L) return@mapNotNull null
                IncomingRequest(
                    nonce = nonce,
                    childDevice = childId,
                    childName = prefs.getString(
                        incomingKey(childId, KEY_INCOMING_NAME_SUFFIX),
                        null,
                    ).orEmpty(),
                    receivedAt = Instant.ofEpochMilli(receivedAt),
                )
            }
            .sortedByDescending { it.receivedAt }
    }

    /** The newest stored request, or the one for [childDevice] when given. */
    fun incomingRequest(childDevice: String? = null): IncomingRequest? {
        val requests = incomingRequests()
        return if (childDevice == null) {
            requests.firstOrNull()
        } else {
            requests.firstOrNull { it.childDevice == childDevice }
        }
    }

    fun saveIncomingRequest(
        nonce: String,
        childDevice: String,
        childName: String,
        now: Instant,
    ) {
        prefs.edit(commit = true) {
            removeLegacyIncomingKeys()
            putString(incomingKey(childDevice, KEY_INCOMING_NONCE_SUFFIX), nonce)
            putString(incomingKey(childDevice, KEY_INCOMING_NAME_SUFFIX), childName)
            putLong(incomingKey(childDevice, KEY_INCOMING_RECEIVED_SUFFIX), now.toEpochMilli())
        }
    }

    /** Clears one child's stored request, or every incoming request when null. */
    fun clearIncomingRequest(childDevice: String? = null) {
        prefs.edit(commit = true) {
            if (childDevice != null) {
                remove(incomingKey(childDevice, KEY_INCOMING_NONCE_SUFFIX))
                remove(incomingKey(childDevice, KEY_INCOMING_NAME_SUFFIX))
                remove(incomingKey(childDevice, KEY_INCOMING_RECEIVED_SUFFIX))
            } else {
                prefs.all.keys
                    .filter { it.startsWith(KEY_INCOMING_PREFIX) }
                    .forEach { remove(it) }
                removeLegacyIncomingKeys()
            }
        }
    }

    /** Shared by the two incoming-request edits. */
    private fun android.content.SharedPreferences.Editor.removeLegacyIncomingKeys() {
        remove(KEY_LEGACY_INCOMING_NONCE)
        remove(KEY_LEGACY_INCOMING_CHILD_ID)
        remove(KEY_LEGACY_INCOMING_CHILD_NAME)
        remove(KEY_LEGACY_INCOMING_RECEIVED_AT)
    }

    private fun incomingKey(childDevice: String, field: String) =
        "$KEY_INCOMING_PREFIX$childDevice$field"

    /** The request this phone raised, awaiting parent approval. */
    data class OpenRequest(
        val nonce: String,
        val raisedAt: Instant,
        val requiredApprovals: Int = 0,
        val eligibleParentIds: Set<String> = emptySet(),
    ) {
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
     *
     * Bound to [nonce] and expiry: a mismatched nonce or an expired request
     * records nothing. An expired request is also cleared so its leftover
     * votes cannot linger to meet a future request.
     */
    fun recordApproval(
        approverDevice: String,
        nonce: String? = null,
        now: Instant = Instant.now(),
    ): Int {
        val open = openRequest() ?: return 0
        if (open.isExpiredAt(now)) {
            clearOpenRequest()
            return 0
        }
        if (nonce != null && nonce != open.nonce) return currentApprovals(open).size
        if (open.eligibleParentIds.isNotEmpty() && approverDevice !in open.eligibleParentIds) {
            return currentApprovals(open).size
        }
        val approvals = currentApprovals(open) + approverDevice
        prefs.edit(commit = true) { putStringSet(KEY_OPEN_APPROVALS, HashSet(approvals)) }
        return approvals.size
    }

    private fun currentApprovals(open: OpenRequest): Set<String> {
        if (open.eligibleParentIds.isEmpty()) return prefs.getStringSet(KEY_OPEN_APPROVALS, emptySet()).orEmpty().toSet()
        return prefs.getStringSet(KEY_OPEN_APPROVALS, emptySet()).orEmpty()
            .filterTo(mutableSetOf()) { it in open.eligibleParentIds }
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
        const val KEY_OPEN_REQUIRED_APPROVALS = "open_required_approvals"
        const val KEY_OPEN_ELIGIBLE_PARENTS = "open_eligible_parents"

        const val KEY_INCOMING_PREFIX = "incoming_request:"
        const val KEY_INCOMING_NONCE_SUFFIX = ":nonce"
        const val KEY_INCOMING_NAME_SUFFIX = ":name"
        const val KEY_INCOMING_RECEIVED_SUFFIX = ":received_at"

        // Single-request keys written by the first build of PIN recovery.
        const val KEY_LEGACY_INCOMING_NONCE = "incoming_nonce"
        const val KEY_LEGACY_INCOMING_CHILD_ID = "incoming_child_id"
        const val KEY_LEGACY_INCOMING_CHILD_NAME = "incoming_child_name"
        const val KEY_LEGACY_INCOMING_RECEIVED_AT = "incoming_received_at"
    }
}
