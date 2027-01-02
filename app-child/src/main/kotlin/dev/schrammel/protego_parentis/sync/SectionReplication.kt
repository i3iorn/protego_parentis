package dev.schrammel.protego_parentis.sync

import android.content.Context
import dev.schrammel.protego_parentis.audit.Audit
import dev.schrammel.protego_parentis.enforcement.RequestNotifier
import dev.schrammel.protego_parentis.enumOrNull
import dev.schrammel.protego_parentis.model.AuditAction
import dev.schrammel.protego_parentis.model.AuditActor
import dev.schrammel.protego_parentis.model.ChatText
import dev.schrammel.protego_parentis.model.RequestState
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.Enrolment
import dev.schrammel.protego_parentis.sync.core.ReplicationRules
import dev.schrammel.protego_parentis.sync.core.StateOp
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.Vouch
import java.time.Instant
import dev.schrammel.protego_parentis.security.LocalDeviceId

/**
 * Messages people typed, as replicated state.
 *
 * Two registers per message — who said it and what they said — under an id that
 * carries the second it was sent. Nothing else: no read receipts, no delivery
 * state, no edit history. A conversation is the one part of this app where the
 * content is the whole point, so everything around it stays as thin as it can.
 *
 * Both roles may write here, which is the point of a conversation, and the
 * ordinary path rules still apply — see [ReplicationRules.mayWrite].
 */
class ChatReplication(context: Context) {

    private val appContext = context.applicationContext
    private val stream = StreamReplication(appContext)

    /**
     * Records a message. Returns its id, or null if the text was not usable.
     *
     * [ChatText] does the refusing: length, emptiness and everything else it
     * already decides for the local store. Replication does not get its own
     * opinion about what a message may contain, because two opinions would
     * eventually disagree.
     */
    fun send(raw: String, senderName: String): String? {
        val text = ChatText.sanitise(raw) ?: return null
        return stream.append(
            section = ReplicationRules.CHAT,
            fields = mapOf(FIELD_TEXT to text, FIELD_FROM to senderName),
        )
    }

    /** The conversation, newest first. */
    fun messages(): List<ChatLine> = stream.entries(ReplicationRules.CHAT).mapNotNull { entry ->
        ChatLine(
            id = entry.id,
            at = Instant.ofEpochSecond(entry.createdAt),
            from = entry.text(FIELD_FROM).orEmpty(),
            by = entry.by,
            text = entry.text(FIELD_TEXT) ?: return@mapNotNull null,
        )
    }

    private companion object {
        const val FIELD_TEXT = "text"
        const val FIELD_FROM = "from"
    }
}

/** One line of the family conversation. */
data class ChatLine(
    val id: String,
    val at: Instant,
    /** The name the sender's phone went by, copied at the time it was sent. */
    val from: String,
    /** The sending device's id, so a reader can tell its own messages apart. */
    val by: String,
    val text: String,
)

/**
 * Asks for more time, and the answers to them.
 *
 * The one stream where the write rules go finer than a section. A request
 * carries both what was asked and what was decided, and the managed phone may
 * write only the first half — if it could write `state` it could approve itself,
 * which is the exact thing the whole negotiation exists to prevent. That is
 * enforced in [ReplicationRules.mayWriteRequestField], on the receiving side, so
 * it holds regardless of what a modified app chose to send.
 *
 * Replacing REQUEST_RAISED and REQUEST_DECIDED with registers also removes a
 * bug the old messages had: two parents answering at once each published a
 * decision, and whichever arrived last won on each phone independently, so the
 * family could disagree about the answer. Now both write the same register and
 * every replica resolves it the same way.
 */
class RequestReplication(context: Context) {

    private val appContext = context.applicationContext
    private val stream = StreamReplication(appContext)

    /** Raises a request. Returns its id. */
    fun raise(
        minutes: Int,
        reason: String,
        target: String,
        targetLabel: String,
        expiresAt: Instant,
        /**
         * The id the raising phone knows this request by.
         *
         * Carried so that phone can match an answer back to its own record: the
         * replicated entry has an id of its own, and without this the child
         * would receive a decision it could not attach to anything.
         */
        localId: String? = null,
    ): String? = stream.append(
        section = ReplicationRules.REQUESTS,
        fields = buildMap {
            localId?.let { put(FIELD_LOCAL_ID, it) }
            putAll(
                mapOf(
                    FIELD_MINUTES to minutes.toString(),
            FIELD_REASON to reason,
            FIELD_TARGET to target,
            FIELD_TARGET_LABEL to targetLabel,
                    FIELD_STATE to RequestState.PENDING.name,
                    FIELD_EXPIRES_AT to expiresAt.epochSecond.toString(),
                ),
            )
        },
    )

    /**
     * Answers one. Refused on the managed phone by every other replica, so this
     * is a parent-side call in practice even though nothing here says so.
     */
    fun decide(id: String, state: RequestState, note: String?, decidedBy: String): Boolean =
        stream.amend(
            section = ReplicationRules.REQUESTS,
            id = id,
            fields = buildMap {
                put(FIELD_STATE, state.name)
                put(FIELD_DECIDED_BY, decidedBy)
                put(FIELD_DECIDED_AT, Instant.now().epochSecond.toString())
                note?.takeIf(String::isNotBlank)?.let { put(FIELD_NOTE, it) }
            },
        )

    fun all(): List<ReplicatedRequest> =
        stream.entries(ReplicationRules.REQUESTS).mapNotNull { entry ->
            ReplicatedRequest(
                id = entry.id,
                at = Instant.ofEpochSecond(entry.createdAt),
                minutes = entry.number(FIELD_MINUTES)?.toInt() ?: return@mapNotNull null,
                reason = entry.text(FIELD_REASON).orEmpty(),
                target = entry.text(FIELD_TARGET).orEmpty(),
                targetLabel = entry.text(FIELD_TARGET_LABEL).orEmpty(),
                state = entry.text(FIELD_STATE)
                    ?.let { name -> enumOrNull<RequestState>(name) }
                    ?: RequestState.PENDING,
                note = entry.text(FIELD_NOTE),
                decidedBy = entry.text(FIELD_DECIDED_BY),
                decidedAt = entry.number(FIELD_DECIDED_AT)?.let(Instant::ofEpochSecond),
                // An older entry with no expiry gets one derived from when it was
                // raised, so it can still lapse rather than sitting open forever.
                expiresAt = entry.number(FIELD_EXPIRES_AT)?.let(Instant::ofEpochSecond)
                    ?: Instant.ofEpochSecond(entry.createdAt).plusSeconds(DEFAULT_LIFETIME_SECONDS),
                by = entry.by,
                localId = entry.text(FIELD_LOCAL_ID),
            )
        }

    fun pending(): List<ReplicatedRequest> = all().filter { it.state == RequestState.PENDING }

    private companion object {
        const val FIELD_MINUTES = "minutes"
        const val FIELD_REASON = "reason"
        const val FIELD_TARGET = "target"
        const val FIELD_TARGET_LABEL = "targetLabel"
        const val FIELD_STATE = "state"
        const val FIELD_NOTE = "note"
        const val FIELD_DECIDED_BY = "decidedBy"
        const val FIELD_DECIDED_AT = "decidedAt"
        const val FIELD_EXPIRES_AT = "expiresAt"
        const val FIELD_LOCAL_ID = "localId"

        /** Only for entries written before the expiry travelled with them. */
        const val DEFAULT_LIFETIME_SECONDS = 2L * 60 * 60
    }
}

/** One request, as every device in the family sees it. */
data class ReplicatedRequest(
    val id: String,
    val at: Instant,
    val minutes: Int,
    val reason: String,
    val target: String,
    val targetLabel: String,
    val state: RequestState,
    val note: String?,
    val decidedBy: String?,
    val decidedAt: Instant?,
    val expiresAt: Instant,
    /** The device that raised it. */
    val by: String,
    /** What the raising phone calls it, so it can match an answer back. */
    val localId: String?,
) {
    fun isOpenAt(now: Instant): Boolean = state.isOpen && now.isBefore(expiresAt)
}

/**
 * Who is in the family, as replicated state.
 *
 * Replaces the vouch-and-revoke messages with the thing they were emulating: a
 * shared list every device holds a copy of. A parent approving a phone writes
 * one entry; every other replica converges on it without a separate vouch being
 * timed correctly, which is what the old design needed a repeated re-vouch on
 * every screen open to paper over.
 *
 * Only parents may write here, unchanged from before — see
 * [ReplicationRules.mayWrite] and [Enrolment]. The managed phone still cannot
 * enrol anybody, and still cannot un-enrol itself remotely.
 *
 * The local [RosterStore] remains the authority for *this* device's trust
 * decisions, because it is what the message-admission path reads and it must
 * keep working with no network at all. This mirrors into it rather than
 * replacing it.
 */
class RosterReplication(context: Context) {

    private val appContext = context.applicationContext
    private val state = ReplicatedStateStore(appContext)
    private val roster = RosterStore(appContext)

    /**
     * Records the parent vouches this phone holds into the shared roster section.
     *
     * Only PARENT entries other than this phone itself are published as live
     * rows: the shared roster is the parent-vouch set (child approval is
     * per-phone by design and never accepted from replica), and this phone is
     * never in its own local RosterStore so another parent's live row for this
     * phone must never be overwritten or tombstoned by this phone's push.
     */
    fun push(): List<StateOp> {
        val origin = LocalDeviceId.current() ?: return emptyList()
        val known = roster.devices.filter { it.role == SyncRole.PARENT && it.id.value != origin }

        val values = buildMap<String, String?> {
            known.forEach { device ->
                val root = "${ReplicationRules.ROSTER}${ReplicationRules.SEPARATOR}${device.id.value}"
                put("$root/name", device.name)
                put("$root/role", device.role.name)
                put("$root/key", device.publicKey)
            }
            // Tombstone ONLY ids in the explicit revocation ledger — never ids
            // merely absent from this phone's local RosterStore. Local absence
            // is not revocation intent (self is never in local roster, and child
            // approval is per-phone), and tombstoning by absence caused peers
            // to revoke this phone itself and churn children across parents.
            val live = known.map { it.id.value }.toSet()
            val rootPrefix = "${ReplicationRules.ROSTER}${ReplicationRules.SEPARATOR}"
            roster.revokedParentIds()
                .filterNot { it == origin || it in live }
                .forEach { revokedId ->
                    put("$rootPrefix$revokedId/name", null)
                    put("$rootPrefix$revokedId/role", null)
                    put("$rootPrefix$revokedId/key", null)
                }
        }
        return state.writeAll(values, origin, RoleStore(appContext).roleOrChild.toSyncRole())
    }

    /**
     * Enrols anything the family has agreed on that this phone does not have.
     *
     * Mere absence is still ignored: a lagging replica must not un-trust the
     * whole family. An explicit tombstone is different — it is the replicated
     * record of a revocation that may have been published while this phone was
     * offline past the relay's retention, so a tombstoned roster id (with no
     * live fields left) removes that device from the local roster.
     */
    fun pullIntoRoster() {
        val self = LocalDeviceId.current()
        val held = roster.devices.map { it.id.value }.toSet()
        val revokedParents = roster.revokedParentIds()
        val refused = roster.refused
        val root = "${ReplicationRules.ROSTER}${ReplicationRules.SEPARATOR}"

        state.idsUnder(ReplicationRules.ROSTER)
            .filterNot { it == self || it == FAMILY_META_ID || it in held || it in revokedParents || it in refused }
            .forEach { id ->
                val fields = state.children("${ReplicationRules.ROSTER}${ReplicationRules.SEPARATOR}$id")
                val vouch = Vouch(
                    id = DeviceId(id),
                    name = fields["name"].orEmpty(),
                    role = SyncRole.parse(fields["role"]) ?: return@forEach,
                    publicKey = fields["key"] ?: return@forEach,
                )
                // The same check a vouch message went through: a key that does
                // not match its id, or an entry naming the managed phone, is
                // refused here exactly as it was there.
                if (self != null && Enrolment.shouldAccept(vouch, DeviceId(self))) {
                    roster.enrol(vouch)
                    val name = vouch.name.ifBlank { vouch.id.value }
                    Audit.record(
                        context = appContext,
                        actor = AuditActor.PARENT,
                        action = AuditAction.DEVICE_APPROVED,
                        subject = name,
                        after = vouch.role.name,
                    )
                    // This enrolment happens with no screen open and nobody
                    // watching — exactly the case notifyDeviceAdded's own doc
                    // comment says must never go silent. The legacy
                    // DEVICE_VOUCHED message path (SyncReceiver.applyVouch)
                    // already does this; this additive, background path was
                    // the one place it was missing.
                    RequestNotifier(appContext).notifyDeviceAdded(name)
                }
            }

        val liveIds = state.idsUnder(ReplicationRules.ROSTER)
        val tombstonedIds = state.entries
            .filter { (path, entry) -> entry.isTombstone && path.startsWith(root) }
            .keys
            .mapNotNull { path ->
                path.removePrefix(root).substringBefore(ReplicationRules.SEPARATOR).takeIf(String::isNotEmpty)
            }
            .toSet()
        tombstonedIds
            .filterNot { it == self || it == FAMILY_META_ID || it in liveIds }
            .forEach { id ->
                // Remember the tombstoned id in the revocation ledger even if we
                // did not hold it locally, so a later higher-Lamport live write
                // from a stale peer cannot silently re-enrol it via pullIntoRoster.
                roster.markRevokedParentId(id)
                val target = roster.devices.firstOrNull { it.id.value == id } ?: return@forEach
                if (!Enrolment.shouldAcceptRevoke(target.role)) return@forEach
                roster.revoke(target.id)
                Audit.record(
                    context = appContext,
                    actor = AuditActor.PARENT,
                    action = AuditAction.DEVICE_REVOKED,
                    subject = target.name,
                )
                RequestNotifier(appContext).notifyDeviceRemoved(target.name)
            }
    }

    /** Timestamp (epoch ms) of a parent-published replicated disband record, if any. */
    fun replicatedDisbandAtMillis(): Long? = state.value(DISBAND_PATH)?.toLongOrNull()

    companion object {
        /** Reserved non-device id under `roster/` for family-level metadata. */
        internal const val FAMILY_META_ID = "_family"
        private const val DISBAND_PATH =
            "${ReplicationRules.ROSTER}${ReplicationRules.SEPARATOR}$FAMILY_META_ID${ReplicationRules.SEPARATOR}disbanded"
    }
}
