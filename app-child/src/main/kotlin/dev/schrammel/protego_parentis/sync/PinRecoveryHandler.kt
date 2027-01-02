package dev.schrammel.protego_parentis.sync

import android.content.Context
import dev.schrammel.protego_parentis.audit.Audit
import dev.schrammel.protego_parentis.diagnostics.DiagnosticEvent
import dev.schrammel.protego_parentis.diagnostics.Diagnostics
import dev.schrammel.protego_parentis.enforcement.RequestNotifier
import dev.schrammel.protego_parentis.model.AuditAction
import dev.schrammel.protego_parentis.model.AuditActor
import dev.schrammel.protego_parentis.model.Defaults
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.ParentSession
import dev.schrammel.protego_parentis.security.PinAttempts
import dev.schrammel.protego_parentis.security.PinLock
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.SyncMessage
import dev.schrammel.protego_parentis.sync.core.SyncMessageType
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_NONCE
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_TARGET_DEVICE
import java.time.Instant
import java.util.UUID

/**
 * The lost-PIN exchange over sync (docs/PIN-RECOVERY.md, mechanism A).
 *
 * The child's side hears approvals: it checks each against the one request it
 * has open, counts distinct approvers, and — once the quorum is reached —
 * wipes its own PIN and lets whoever is holding it choose a new one. The
 * parent's side hears requests: it stores the one it has been asked to
 * answer, notifies, and the inbox card publishes an approval only after the
 * approving parent's own PIN has verified on *that* parent's phone.
 *
 * What this class refuses is as much of its job as what it accepts: an
 * approval whose nonce does not name the open request, one naming another
 * device, one that has expired, or one from a sender the roster does not
 * establish as a parent — that last one is [RosterRules]' decision, made
 * before this class ever runs.
 */
internal class PinRecoveryHandler(context: Context) {

    private val appContext = context.applicationContext
    private val store = PinRecoveryStore(appContext)

    /** A fresh nonce for a request this phone is about to raise. */
    fun newNonce(): String = UUID.randomUUID().toString().replace("-", "")

    // ---- child side ----

    /**
     * One parent device's approval of the request this phone has open.
     *
     * Returns true when the message was understood and counted, whether or
     * not it tipped the quorum — true-but-not-yet is how the router tells
     * this apart from a message that was refused.
     */
    fun applyApproval(message: SyncMessage): Boolean {
        val nonce = message.field(FIELD_NONCE) ?: return false
        val target = message.field(FIELD_TARGET_DEVICE) ?: return false
        val ownId = LocalDeviceId.current() ?: return false
        if (target != ownId) return false

        val open = store.openRequest() ?: return false
        // A nonce that does not match, or a request that has lapsed, makes
        // this approval worthless: refusing silently is exactly the point.
        if (open.nonce != nonce) return false
        if (open.isExpiredAt(Instant.now())) {
            store.clearOpenRequest()
            return false
        }
        if (open.eligibleParentIds.isNotEmpty() && message.sender !in open.eligibleParentIds) {
            return false
        }

        val approvals = store.recordApproval(message.sender, nonce = nonce, now = Instant.now())
        if (approvals == 0) return false
        val required = open.requiredApprovals.takeIf { it > 0 } ?: quorumRequired()
        if (approvals < required) return true

        // The quorum has spoken. The PIN goes, the attempt counter goes with
        // it (a legitimate reset is not an attack in progress), and the trace
        // lands in both logs before the open request is retired — so a crash
        // mid-way leaves the audit trail, not a clean slate.
        PinLock(appContext).clear()
        PinAttempts(appContext).recordSuccess()
        Audit.record(
            context = appContext,
            actor = AuditActor.PARENT,
            action = AuditAction.PIN_RECOVERY_APPROVED,
            subject = message.sender,
        )
        Diagnostics.record(appContext, DiagnosticEvent.PIN_RECOVERY_RESET)
        // Close any parent session that somehow survived the reset; the next
        // gate entry must go through the ordinary new-PIN flow (docs §A step 5).
        ParentSession.lock()
        store.clearOpenRequest()
        return true
    }

    /**
     * How many distinct parent approvals reset the PIN: the roster's parent
     * count, at least one, capped at [Defaults.PIN_RECOVERY_QUORUM_MAX].
     */
    fun quorumRequired(): Int = RosterStore(appContext).parents().size
        .coerceIn(1, Defaults.PIN_RECOVERY_QUORUM_MAX)

    // ---- parent side ----

    /**
     * A child is asking to reset its PIN. The router has already established
     * the sender as a rostered child; this stores the request — one at a
     * time, a newer one replacing the older — and tells the parent.
     */
    fun rememberRequest(message: SyncMessage, senderId: DeviceId): Boolean {
        val nonce = message.field(FIELD_NONCE) ?: return false
        store.saveIncomingRequest(
            nonce = nonce,
            childDevice = senderId.value,
            childName = message.senderName.orEmpty(),
            now = Instant.now(),
        )
        RequestNotifier(appContext).notifyPinRecoveryRequested(
            message.senderName?.clip().orEmpty()
                .ifBlank { message.sender.take(NAME_FALLBACK_LENGTH) },
        )
        return true
    }

    /** Every fresh request a parent's inbox may be showing, newest first. */
    fun incomingRequests(): List<PinRecoveryStore.IncomingRequest> {
        val now = Instant.now()
        val requests = store.incomingRequests()
        requests.filter { it.isExpiredAt(now) }.forEach { store.clearIncomingRequest(it.childDevice) }
        return requests.filterNot { it.isExpiredAt(now) }
    }

    /** The newest fresh request, or the one for [childDevice] when given. */
    fun incomingRequest(childDevice: String? = null): PinRecoveryStore.IncomingRequest? =
        incomingRequests().firstOrNull { childDevice == null || it.childDevice == childDevice }

    /**
     * Publishes this parent's approval. Called only after the approving
     * parent's own PIN has verified on this phone — that re-entry is the
     * human factor the whole mechanism rests on, and it lives in the caller,
     * not here. [publish] is the coordinator's approval publish, passed as a
     * lambda so this class never reaches into the sync graph itself.
     */
    fun approve(
        request: PinRecoveryStore.IncomingRequest,
        publish: (nonce: String, targetDevice: String) -> Unit,
    ) {
        publish(request.nonce, request.childDevice)
        store.clearIncomingRequest(request.childDevice)
    }

    private companion object {
        /** When no name was announced, the device id's head stands in. */
        const val NAME_FALLBACK_LENGTH = 8
    }
}
