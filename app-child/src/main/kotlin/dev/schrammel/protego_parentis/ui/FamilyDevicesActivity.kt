package dev.schrammel.protego_parentis.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.audit.Audit
import dev.schrammel.protego_parentis.model.AuditAction
import dev.schrammel.protego_parentis.model.AuditActor
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.HeartbeatStore
import dev.schrammel.protego_parentis.sync.RosterReplication
import dev.schrammel.protego_parentis.sync.RosterStore
import dev.schrammel.protego_parentis.sync.SyncConfigStore
import dev.schrammel.protego_parentis.sync.SyncCoordinator
import dev.schrammel.protego_parentis.sync.SyncGraph
import dev.schrammel.protego_parentis.sync.appVersionName
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.Enrolment
import dev.schrammel.protego_parentis.sync.core.KnownDevice
import dev.schrammel.protego_parentis.sync.core.PendingDevice
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.toSyncRole
import dev.schrammel.protego_parentis.sync.versionsDiffer

/**
 * Who is in the family, and which phone is which.
 *
 * This screen is the whole point of per-device signing. Encryption proves a
 * message came from someone with the family passphrase; the roster is where a
 * person decides *which* someone. Enrolment is manual and needs a fingerprint
 * compared against the other phone's screen, because the attacker this defends
 * against lives in the house and can wait for a convenient moment to announce.
 *
 * PIN-gated. On the child's device that is obvious. On a parent's phone it
 * matters just as much: approving a device is the act that lets it start
 * answering requests.
 *
 * **Who may approve.** Parents. Not the child's phone — if the phone under
 * management could admit a parent device, whoever holds that phone could admit one
 * of their own and answer their own requests, and the roster would be protecting
 * nothing. A parent approving here tells the rest of the family, and every phone
 * that already trusts them enrols the newcomer without anybody touching it.
 *
 * The single exception is the founding parent, who cannot be vouched for because
 * there is nobody yet to do the vouching. That one enrolment happens here, on the
 * child's phone, behind the PIN, by whoever is setting it up — and once it has a
 * parent this screen never offers to approve again.
 *
 * A pending device claiming to be a second managed phone is a different story
 * (#45): approving it admits it on this phone only, and is never vouched to
 * the rest of the family. Each parent compares the fingerprint and approves
 * it on their own phone, so one compromised parent phone can't add a device
 * that receives every rule and every position.
 */
class FamilyDevicesActivity : ParentGatedActivity() {

    private lateinit var roster: RosterStore
    private lateinit var config: SyncConfigStore
    private lateinit var sync: SyncCoordinator
    private lateinit var column: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        roster = RosterStore(this)
        config = SyncConfigStore(this)
        sync = SyncGraph.get(this)
        column = contentColumn()
        showColumn(column)
    }

    override fun onGatedContentVisible() {
        // Announcing on arrival is what makes the other phone's list fill in while
        // someone is standing in front of it, rather than up to an hour later.
        sync.announceSelf(force = true)
        // Same reasoning, for the rest of the family: a newly-joined parent phone
        // trusts nobody until it has approved one existing device by hand, and
        // only then can it act on a vouch at all. Repeating every vouch this
        // phone can make, every time this screen opens, is what lets that phone
        // pick up everyone else without a coincidence of timing deciding whether
        // it has to approve them one by one too.
        revouchKnownParents()
        sync.pollNow { runOnUiThread { if (!isFinishing && !isDestroyed) render() } }
        render()
    }

    override fun onGatedContentHidden() {
        column.removeAllViews()
    }

    /**
     * The roster is visible to the family member it describes: who is trusted,
     * who is waiting, what this phone's fingerprint is. Deciding — approving,
     * renaming, revoking, even renaming this phone — is the parent's, and waits
     * for the PIN.
     */
    override fun supportsReadOnly() = true

    private fun render() {
        column.removeAllViews()
        column.addView(screenTitle(getString(R.string.devices_title)))
        column.addView(bodyText(getString(R.string.devices_intro)))
        if (!canEdit) {
            column.addView(readOnlyBanner { requestUnlock { onGatedContentVisible() } })
        }
        if (dev.schrammel.protego_parentis.sync.FamilyDisbandStore(this).disbandedAtMillis != null) {
            column.addView(disbandedCard())
        }

        column.addView(sectionHeader(getString(R.string.devices_this_phone)))
        column.addView(thisPhone())

        val mayApprove = Enrolment.mayApprove(role(), roster.parents().size)

        val pending = if (mayApprove) roster.pending else emptyList()
        if (pending.isNotEmpty()) {
            // Waiting phones are shown in read-only too — the family member
            // looking at this screen must be able to see that a phone is
            // standing at the door, or a parent who has not unlocked this
            // visit reads "not pending, not known" and nothing ever gets
            // approved. Only the deciding is PIN-gated: each card's approve
            // affordance routes through [requestUnlock] the same way every
            // other write on a read-only visit does.
            column.addView(sectionHeader(getString(R.string.devices_waiting)))
            column.addView(captionText(getString(R.string.devices_waiting_hint)))
            addCollapsibleRows(column, pending.map(::pendingCard))
        } else if (!mayApprove || !canEdit) {
            // Said plainly rather than by an absent button: a screen that
            // lists nothing waiting and offers nothing looks broken. In
            // read-only the standing text says whose decision it is.
            column.addView(sectionHeader(getString(R.string.devices_waiting)))
            column.addView(bodyText(getString(R.string.devices_parents_decide)))
        }

        val refused = roster.refused
        if (refused.isNotEmpty()) {
            column.addView(sectionHeader(getString(R.string.devices_refused)))
            column.addView(captionText(getString(R.string.devices_refused_hint)))
            column.addView(group(refused.sorted().map(::refusedRow)))
        }

        column.addView(sectionHeader(getString(R.string.devices_trusted)))
        val known = roster.devices.sortedBy { it.name.lowercase() }
        if (known.isEmpty()) {
            column.addView(bodyText(getString(R.string.devices_none)))
        } else {
            // Said once above the list rather than repeated on every row: the
            // interesting fact is that the family has drifted apart, not which
            // particular phone is the odd one out.
            if (known.any { versionsDiffer(myVersion, it.appVersion) }) {
                column.addView(captionText(getString(R.string.devices_version_mixed, myVersion)))
            }
            column.addView(group(known.map(::knownRow)))
        }

        // The one screen behind Settings that people reach for directly, on its
        // own row rather than a tap further inside Settings — pairing a new
        // phone or fixing a mistyped relay is usually the reason someone opened
        // this screen at all, not a detour from looking at who's in the family.
        addSection(
            column,
            null,
            listOf(
                navigationRow(
                    getString(R.string.parent_row_sync),
                    getString(R.string.parent_row_sync_detail),
                ) { startActivity(JoinFamilyActivity.intent(this)) },
            ),
        )

        // Settings used to hang off this screen, on the reasoning that they are
        // things you reach because of the family you are looking at. They have
        // their own row on the dashboard now (#78) — this was the only way in,
        // and a setting nobody can find is not protected by being tidy.
    }

    private fun disbandedCard(): LinearLayout = card {
        addView(
            TextView(this@FamilyDevicesActivity).apply {
                setText(R.string.family_disbanded_banner_title)
                styleAs(R.style.TextAppearance_Dementor_Subtitle)
            },
        )
        addView(captionText(getString(R.string.family_disbanded_banner_detail)))
        val leave = {
            confirmDialog(
                R.string.family_disbanded_leave_action,
                getString(R.string.family_disbanded_leave_body),
                R.string.family_disbanded_leave_action,
            ) {
                sync.leave()
                dev.schrammel.protego_parentis.sync.FamilyDisbandStore(this@FamilyDevicesActivity).clear()
                render()
            }
        }
        if (SyncConfigStore(this@FamilyDevicesActivity).load().topic.isNotBlank()) {
            addView(
                Button(this@FamilyDevicesActivity).apply {
                    setText(R.string.family_disbanded_leave_action)
                    layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply {
                        topMargin = dimen(R.dimen.space_sm)
                    }
                    setOnClickListener {
                        if (canEdit) leave() else requestUnlock { leave() }
                    }
                },
            )
        }
        addView(
            Button(this@FamilyDevicesActivity).apply {
                setText(R.string.family_disbanded_dismiss_action)
                layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply {
                    topMargin = dimen(R.dimen.space_xs)
                }
                setOnClickListener {
                    dev.schrammel.protego_parentis.sync.FamilyDisbandStore(this@FamilyDevicesActivity).clear()
                    render()
                }
            },
        )
    }

    private fun thisPhone(): LinearLayout = card {
        val settings = config.load()
        addView(
            TextView(this@FamilyDevicesActivity).apply {
                text = settings.deviceName
                styleAs(R.style.TextAppearance_Dementor_Subtitle)
            },
        )
        addView(
            statRow(
                getString(R.string.devices_fingerprint),
                settings.deviceId.ifBlank { getString(R.string.devices_no_identity) },
            ),
        )
        addView(
            statRow(
                getString(R.string.devices_version),
                myVersion,
            ),
        )
        addView(captionText(getString(R.string.devices_fingerprint_hint)))
        addView(
            Button(this@FamilyDevicesActivity).apply {
                setText(R.string.devices_rename_this)
                // Naming this phone is an edit like any other: the roster's
                // names are what a parent compares fingerprints against.
                visibility = if (canEdit) View.VISIBLE else View.GONE
                setOnClickListener { renameSelf(settings.deviceName) }
            },
        )
    }

    /**
     * A device asking to join, with the two facts needed to decide: what it calls
     * itself, and the fingerprint to check against its own screen.
     */
    private fun pendingCard(device: PendingDevice): LinearLayout = card {
        addView(
            TextView(this@FamilyDevicesActivity).apply {
                text = device.name.ifBlank { getString(R.string.devices_unnamed) }
                styleAs(R.style.TextAppearance_Dementor_Subtitle)
            },
        )
        addView(statRow(getString(R.string.devices_role), roleName(device.role)))
        addView(statRow(getString(R.string.devices_fingerprint), device.id.value))

        addView(
            LinearLayout(this@FamilyDevicesActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply {
                    topMargin = dimen(R.dimen.space_sm)
                }
                addView(
                    Button(context).apply {
                        setText(R.string.devices_approve)
                        layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f).apply {
                            marginEnd = dimen(R.dimen.space_xs)
                        }
                        setOnClickListener {
                            // Seeing who is waiting is read-only; deciding is
                            // not. On a read-only visit the tap asks for the
                            // PIN first, and the same decision follows it.
                            if (canEdit) confirmApprove(device)
                            else requestUnlock { confirmApprove(device) }
                        }
                    },
                )
                addView(
                    Button(context).apply {
                        setText(R.string.devices_reject)
                        layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f)
                        setOnClickListener {
                            val reject = {
                                roster.reject(device.id)
                                render()
                            }
                            if (canEdit) reject() else requestUnlock { reject() }
                        }
                    },
                )
            },
        )
    }

    /**
     * A device the family turned away, and the way back.
     *
     * Rejecting is now permanent until undone, which is the point — but the
     * commonest stranger in that list is a family member who reinstalled, and a
     * mistake there must not be a phone that can never rejoin.
     */
    private fun refusedRow(id: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP)
        setPadding(0, dimen(R.dimen.space_sm), 0, dimen(R.dimen.space_sm))

        addView(
            TextView(context).apply {
                text = id
                styleAs(R.style.TextAppearance_Dementor_ListItem)
                layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f)
            },
        )
        addView(
            Button(context).apply {
                setText(R.string.devices_let_ask_again)
                visibility = if (canEdit) View.VISIBLE else View.GONE
                setOnClickListener {
                    roster.unrefuse(FamilyDevicesActivity.idOf(id))
                    render()
                }
            },
        )
    }

    private fun knownRow(device: KnownDevice): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP)
        setPadding(0, dimen(R.dimen.space_sm), 0, dimen(R.dimen.space_sm))
        isClickable = canEdit
        setOnClickListener { if (canEdit) manage(device) }

        addView(
            TextView(context).apply {
                text = device.name
                styleAs(R.style.TextAppearance_Dementor_ListItem)
            },
        )
        addView(
            TextView(context).apply {
                text = getString(
                    R.string.devices_row_detail,
                    roleName(device.role),
                    device.id.value,
                )
                styleAs(R.style.TextAppearance_Dementor_Caption)
            },
        )
        // The version is shown for every known device so the family can see
        // each phone's version; it is flagged only when it differs from this one.
        // A version we have never been told is not a mismatch, so nothing shows.
        if (device.appVersion != null) {
            addView(
                TextView(context).apply {
                    text = getString(R.string.devices_version_other, device.appVersion)
                    styleAs(R.style.TextAppearance_Dementor_Caption)
                    if (versionsDiffer(myVersion, device.appVersion)) {
                        setTextColor(ContextCompat.getColor(context, R.color.state_warning))
                    }
                },
            )
        }
        // Only the managed phone keeps the kind of log a crash would show up
        // in — a parent's own phone has never had a way to ask a family
        // member's phone what it has been doing without holding it.
        if (device.role == SyncRole.CHILD && canEdit) {
            addView(
                Button(context).apply {
                    setText(R.string.devices_view_diagnostics)
                    layoutParams = LinearLayout.LayoutParams(WRAP, WRAP).apply {
                        topMargin = dimen(R.dimen.space_xs)
                    }
                    // Its own click, not the row's — the row's own listener
                    // above still opens rename/remove for a tap elsewhere on it.
                    setOnClickListener { startActivity(RemoteDiagnosticsActivity.intent(context, device.id)) }
                },
            )
        }
    }

    /** Read once per render; it cannot change while the screen is open. */
    private val myVersion: String by lazy { appVersionName(this) }

    /**
     * Approving is a two-step because it is the security decision on this screen.
     * The confirmation restates the fingerprint, so the last thing seen before
     * tapping yes is the thing that was supposed to be checked.
     *
     * A CHILD candidate takes [confirmEnrolChild] instead.
     */
    private fun confirmApprove(device: PendingDevice) {
        if (device.role == SyncRole.CHILD) {
            confirmEnrolChild(device)
            return
        }

        val name = EditText(this).apply {
            hint = getString(R.string.devices_name_hint)
            setText(device.name)
        }
        val content = dialogColumn {
            addView(
                captionText(
                    getString(
                        R.string.devices_approve_body,
                        device.id.value,
                        roleName(device.role),
                    ),
                ),
            )
            addView(name)
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.devices_approve)
            .setView(content)
            .setPositiveButton(R.string.devices_approve) { _, _ ->
                val approved = roster.approve(device.id, name.text.toString())
                if (approved != null) {
                    HeartbeatStore(this@FamilyDevicesActivity).clearHistorySuspect(approved.id.value)
                    Audit.record(
                        context = this,
                        actor = AuditActor.PARENT,
                        action = AuditAction.DEVICE_APPROVED,
                        subject = approved.name,
                        after = approved.role.name,
                    )
                    // Tell the family, so nobody else has to do this again —
                    // this is what makes one parent's approval enough. Vouching
                    // for every parent this phone already knows, not only the
                    // one just approved, is what lets a freshly-joined parent
                    // pick up the rest of the family the moment it trusts even
                    // one of them, rather than approving each by hand.
                    revouchKnownParents()
                }
                render()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * A CHILD candidate's "Approve" button, kept apart from [confirmApprove]
     * because it admits the phone here and never vouches for it: each parent
     * approves a second managed phone on their own phone (see
     * [Enrolment.shouldAccept]). No rename field either, since a name typed
     * here would only ever apply to this phone's roster.
     */
    private fun confirmEnrolChild(device: PendingDevice) {
        val content = dialogColumn {
            addView(captionText(getString(R.string.devices_enrol_child_body, device.id.value)))
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.devices_approve)
            .setView(content)
            .setPositiveButton(R.string.devices_approve) { _, _ ->
                // Approved as a child, so enrolled only as one: a candidate
                // that re-announced as a parent while the dialog was open is
                // left pending rather than trusted as a parent.
                val approved = roster.approve(device.id, device.name, expectedRole = SyncRole.CHILD)
                if (approved != null) {
                    HeartbeatStore(this@FamilyDevicesActivity).clearHistorySuspect(approved.id.value)
                    Audit.record(
                        context = this,
                        actor = AuditActor.PARENT,
                        action = AuditAction.DEVICE_APPROVED,
                        subject = approved.name,
                        after = approved.role.name,
                    )
                }
                render()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun manage(device: KnownDevice) {
        AlertDialog.Builder(this)
            .setTitle(device.name)
            .setMessage(
                getString(
                    R.string.devices_manage_body,
                    device.id.value,
                    roleName(device.role),
                ),
            )
            .setPositiveButton(R.string.devices_rename) { _, _ -> rename(device) }
            .setNegativeButton(R.string.devices_revoke) { _, _ -> confirmRevoke(device) }
            .setNeutralButton(android.R.string.cancel, null)
            .show()
    }

    private fun rename(device: KnownDevice) {
        promptForText(R.string.devices_rename, R.string.devices_name_hint, prefill = device.name) { chosen ->
            roster.rename(device.id, chosen)
            render()
        }
    }

    private fun renameSelf(current: String) {
        promptForText(R.string.devices_rename, R.string.devices_name_hint, prefill = current) { chosen ->
            config.deviceName = chosen
            // The other phones only learn the new name from an announcement.
            sync.announceSelf(force = true)
            toast(R.string.devices_renamed)
            render()
        }
    }

    /**
     * Revoking is confirmed because it is silent when it goes wrong: the revoked
     * phone carries on publishing and nothing acts on any of it.
     *
     * Only a parent device's removal is told to the rest of the family — see
     * [Enrolment.shouldAcceptRevoke]. The child device is never revoked this
     * way at all: removing it is the local, PIN-gated action already reachable
     * from its own phone, not something one parent's tap can broadcast.
     */
    private fun confirmRevoke(device: KnownDevice) {
        confirmDialog(
            R.string.devices_revoke,
            getString(R.string.devices_revoke_body, device.name),
            R.string.devices_revoke,
        ) {
            roster.revoke(device.id)
            Audit.record(
                context = this,
                actor = AuditActor.PARENT,
                action = AuditAction.DEVICE_REVOKED,
                subject = device.name,
            )
            // Removing it here is immediate and local; telling the rest of the
            // family still has to reach them over sync, and until this toast
            // existed there was nothing here to say which one just happened.
            if (Enrolment.shouldAcceptRevoke(device.role)) {
                // Write replica tombstones at once alongside the one-shot revoke
                // so an offline parent converges via replica and this phone never
                // re-enrols them from stale rows in between.
                RosterReplication(this).push()
                sync.publishPendingOps()
                sync.publishRevoke(device)
                toast(getString(R.string.devices_revoked_told_family))
            } else {
                toast(getString(R.string.devices_revoked_local_only))
            }
            render()
        }
    }

    private fun role(): SyncRole = RoleStore(this).roleOrChild.toSyncRole()

    /**
     * Restates, to the family, every parent this phone already trusts.
     *
     * A vouch for a device the receiver already has is a no-op — [RosterStore.enrol]
     * skips anything already in the known list — so repeating the whole set costs
     * nothing on a phone that has heard it before. What it buys is for a phone that
     * has not: a newly-joined parent trusts nobody until it has compared a
     * fingerprint and approved one existing device by hand, and only from that
     * moment can it act on a vouch at all. There is no message telling this phone
     * *when* that happens on the other end, so instead every vouch this phone can
     * make is repeated on every approval and every time this screen is opened —
     * one of those two will land after the newcomer's one manual approval, without
     * either phone having to time it.
     *
     * Never the child: a vouch is refused for anything but a parent role, by
     * design — see [Enrolment.shouldAccept] for why extending the same shortcut
     * to the managed phone would be a real hole rather than a convenience.
     */
    private fun revouchKnownParents() {
        if (role() != SyncRole.PARENT) return
        roster.parents().forEach(sync::publishVouch)
    }

    private fun roleName(role: SyncRole): String = getString(
        when (role) {
            SyncRole.CHILD -> R.string.devices_role_child
            SyncRole.PARENT -> R.string.devices_role_parent
        },
    )

    companion object {
        fun intent(context: Context) = Intent(context, FamilyDevicesActivity::class.java)

        private fun idOf(value: String) = DeviceId(value)
    }
}
