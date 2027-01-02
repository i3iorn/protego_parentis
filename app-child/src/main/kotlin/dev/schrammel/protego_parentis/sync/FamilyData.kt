package dev.schrammel.protego_parentis.sync

import android.content.Context
import dev.schrammel.protego_parentis.rules.SosStore

/**
 * Everything a phone knows because it was in a family.
 *
 * Gathered in one place so that leaving one can actually mean leaving. Clearing
 * the connection settings alone left behind, on a parent's phone, the child's last
 * position, where they had recently arrived and departed, the sites they had
 * reached, their requests, and every family device's public key and name — a
 * complete little dossier on a phone that had walked away from the family.
 *
 * Deliberately not the child's own records. Their usage history, rules, goals and
 * shared history are theirs and describe their own device; they survive leaving a
 * family exactly as they survive never joining one. What goes is what arrived from
 * somebody else, or what was only ever kept in order to talk to them.
 */
object FamilyData {

    /**
     * Forgets the family and everything learned from it.
     *
     * Ordered so the connection goes first: if this is interrupted halfway, a
     * phone with stale records and no way to reach the family is a much better
     * outcome than a phone still talking to a family it has been removed from.
     */
    fun forget(context: Context) {
        RosterStore(context).forgetAll()
        SyncConfigStore(context).forgetReplayState()
        HeartbeatStore(context).latest = null
        NewAppStore(context).forgetAll()
        DailySummaryStore(context).forget()
        FamilyEventStore(context).forgetAll()
        // The conversation goes with the family. A phone that has left holding a
        // transcript of what was said inside it is the dossier problem again, in
        // the most personal form this app has.
        ChatStore(context).forgetAll()
        // And the replica, which is where the rules, roster, requests, history
        // and conversation actually live now — a phone that kept it would still
        // be holding all of them after walking away from the family.
        //
        // Wiped rather than tombstoned, deliberately. A tombstone would
        // replicate, and one phone leaving must not delete the family's history
        // from the phones that stayed.
        ReplicatedStateStore(context).forgetAll()
        // And the note saying the rules had already been published into it,
        // which the wipe above has just made untrue.
        PolicyReplication(context).forgetPushed()
        // Two pieces of child-scoped state arrived from the family and must not
        // outlive it. A phone that leaves mid-emergency stays in emergency mode
        // otherwise, and emergency mode lifts every restriction — a child who
        // walks away from the family would be held hostage by their own lifted
        // phone, with no family left to end it. Likewise an open PIN-recovery
        // request or a forwarded incoming request keeps a nonce that some other
        // family's parent could still approve.
        SosStore(context).clear()
        PinRecoveryStore(context).clearOpenRequest()
        PinRecoveryStore(context).clearIncomingRequest()

        // The child's app inventory we received from the family — it describes
        // their device, not ours, and must not survive leaving the family.
        AppInventoryStore(context).forgetAll()
    }
}
