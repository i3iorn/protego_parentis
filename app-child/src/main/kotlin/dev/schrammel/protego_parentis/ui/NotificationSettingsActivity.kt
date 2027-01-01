package dev.schrammel.protego_parentis.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.LinearLayout
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.enforcement.NotificationKind
import dev.schrammel.protego_parentis.enforcement.NotificationPreferences
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.RoleStore

/**
 * What this phone tells you about.
 *
 * Not PIN-gated. These are this phone's own notifications, and a child deciding
 * they would rather not be pinged ten minutes before their time runs out is not a
 * rule change — it is the same category of choice as the ringtone. The four that
 * cannot be silenced are the ones a child turning things off might most want gone,
 * and those are exactly the ones that are not theirs to remove.
 *
 * Only the kinds this phone can actually send are listed. A parent's phone has no
 * use for a switch about time warnings it will never show, and a list padded with
 * settings that do nothing is a list nobody trusts.
 */
class NotificationSettingsActivity : DementorActivity() {
    override val showsBackButton = true

    private lateinit var preferences: NotificationPreferences
    private lateinit var column: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        preferences = NotificationPreferences(this)
        column = contentColumn()
        showColumn(column)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        column.removeAllViews()
        column.addView(screenTitle(getString(R.string.notify_title)))
        column.addView(bodyText(getString(R.string.notify_intro)))

        if (!notificationsGranted(this)) {
            column.addView(
                infoBanner(getString(R.string.parent_notif_permission_off_body), ok = false).apply {
                    addView(
                        actionButton().apply {
                            setText(R.string.notify_system_open)
                            setOnClickListener { openSystemSettings() }
                        },
                    )
                },
            )
        }

        val onChild = RoleStore(this).roleOrChild == DeviceRole.CHILD
        val mine = NotificationKind.entries.filter { belongsHere(it, onChild) }

        val (optional, fixed) = mine.partition { it.optional }

        column.addView(sectionHeader(getString(R.string.notify_choose_header)))
        column.addView(group(optional.map(::switchRow)))

        column.addView(sectionHeader(getString(R.string.notify_always_header)))
        column.addView(captionText(getString(R.string.notify_always_hint)))
        column.addView(group(fixed.map(::fixedRow)))

        column.addView(sectionHeader(getString(R.string.notify_system_header)))
        column.addView(captionText(getString(R.string.notify_system_hint)))
        val dndRow = fixedSettingRow(
            R.string.notify_dnd_access_title,
            if (canBypassDnd(this)) R.string.notify_dnd_access_granted else R.string.notify_dnd_access_missing,
        ).apply {
            isClickable = true
            setOnClickListener { openNotificationPolicyAccessSettings(this@NotificationSettingsActivity) }
        }
        column.addView(group(listOf(dndRow)))
        column.addView(
            actionButton().apply {
                setText(R.string.notify_system_open)
                setOnClickListener { openSystemSettings() }
            },
        )
    }

    /**
     * Which side of the family a kind is for.
     *
     * The permanent monitoring notice is deliberately absent from both lists. It
     * is not a notification anybody chose and not one anybody may remove — Android
     * requires it for a foreground service and the product requires it for a
     * monitored phone — so a row about it would be a row that does nothing.
     */
    private fun belongsHere(kind: NotificationKind, onChild: Boolean): Boolean = when (kind) {
        NotificationKind.TIME_WARNING,
        NotificationKind.REQUEST_ANSWERED,
        NotificationKind.REQUEST_EXPIRED,
        NotificationKind.BONUS_GRANTED,
        NotificationKind.GOAL_EARNED,
        NotificationKind.LOCATED,
        NotificationKind.LOCKED,
        NotificationKind.RULE_CHANGED,
        NotificationKind.APP_DECIDED,
        // A restriction beginning is the child's news to read: it lands on the
        // phone whose apps just went dark.
        NotificationKind.BLOCK_STARTED,
        -> onChild

        NotificationKind.REQUEST_RECEIVED,
        NotificationKind.NEW_APP,
        // A conversation has two ends, so this one is offered at both.
        NotificationKind.CHAT_MESSAGE,
        // So does approving a phone: a parent lets in the managed phone, and
        // whoever sets that phone up lets in the founding parent.
        NotificationKind.DEVICE_PENDING,
        // And so does hearing that one was added, or removed, or that the
        // whole family ended — all three including silently, in the
        // background, which is the case each of them exists for.
        NotificationKind.DEVICE_ADDED,
        NotificationKind.DEVICE_REMOVED,
        NotificationKind.FAMILY_DISBANDED,
        -> true

        NotificationKind.AUTO_APPROVED,
        NotificationKind.DEVICE_HEALTH,
        NotificationKind.PLACE_TRANSITION,
        NotificationKind.EMERGENCY,
        NotificationKind.AUDIT_TAMPER,
        // Only ever posted on a phone without silent-install privilege —
        // in practice a parent's, never the managed phone's own.
        NotificationKind.UPDATE_AVAILABLE,
        // A managed phone asking a parent to approve a PIN reset: it only
        // ever arrives on a parent's phone, and recovery is never silent.
        NotificationKind.PIN_RECOVERY_REQUESTED,
        -> !onChild
    }

    private fun switchRow(kind: NotificationKind): LinearLayout =
        switchSettingRow(titleOf(kind), detailOf(kind), preferences.isEnabled(kind)) { wanted ->
            preferences.setEnabled(kind, wanted)
        }

    private fun fixedRow(kind: NotificationKind): LinearLayout =
        fixedSettingRow(
            titleOf(kind),
            if (kind == NotificationKind.EMERGENCY && !canBypassDnd(this)) {
                R.string.notify_dnd_missing_sos
            } else {
                reasonOf(kind)
            },
        )

    /**
     * Android's own controls, which can silence a whole channel.
     *
     * Linked to rather than duplicated. This app cannot override what the system
     * settings do, and a screen that implied otherwise would be lying about who is
     * in charge — better to point at the real thing.
     */
    private fun openSystemSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        try { startActivity(intent) } catch (_: Exception) {}
    }

    private fun titleOf(kind: NotificationKind): Int = when (kind) {
        NotificationKind.TIME_WARNING -> R.string.notify_time_warning
        NotificationKind.REQUEST_ANSWERED -> R.string.notify_request_answered
        NotificationKind.REQUEST_EXPIRED -> R.string.notify_request_expired
        NotificationKind.BONUS_GRANTED -> R.string.notify_bonus_granted
        NotificationKind.GOAL_EARNED -> R.string.notify_goal
        NotificationKind.LOCATED -> R.string.notify_located
        NotificationKind.LOCKED -> R.string.notify_locked
        NotificationKind.RULE_CHANGED -> R.string.notify_rule_changed
        NotificationKind.APP_DECIDED -> R.string.notify_app_decided
        NotificationKind.BLOCK_STARTED -> R.string.notify_block_started
        NotificationKind.REQUEST_RECEIVED -> R.string.notify_request_received
        NotificationKind.AUTO_APPROVED -> R.string.notify_auto
        NotificationKind.NEW_APP -> R.string.notify_new_app
        NotificationKind.DEVICE_HEALTH -> R.string.notify_health
        NotificationKind.PLACE_TRANSITION -> R.string.notify_place
        NotificationKind.EMERGENCY -> R.string.notify_emergency
        NotificationKind.AUDIT_TAMPER -> R.string.notify_audit_tamper
        NotificationKind.CHAT_MESSAGE -> R.string.chat_title
        NotificationKind.DEVICE_PENDING -> R.string.notify_device_pending
        NotificationKind.DEVICE_ADDED -> R.string.notify_device_added
        NotificationKind.DEVICE_REMOVED -> R.string.notify_device_removed
        NotificationKind.FAMILY_DISBANDED -> R.string.notify_family_disbanded
        NotificationKind.UPDATE_AVAILABLE -> R.string.notify_update_available
        NotificationKind.PIN_RECOVERY_REQUESTED -> R.string.notify_pin_recovery
    }

    private fun detailOf(kind: NotificationKind): Int = when (kind) {
        NotificationKind.TIME_WARNING -> R.string.notify_time_warning_detail
        NotificationKind.REQUEST_ANSWERED -> R.string.notify_request_answered_detail
        NotificationKind.REQUEST_EXPIRED -> R.string.notify_request_expired_detail
        NotificationKind.BONUS_GRANTED -> R.string.notify_bonus_granted_detail
        NotificationKind.GOAL_EARNED -> R.string.notify_goal_detail
        NotificationKind.RULE_CHANGED -> R.string.notify_rule_changed_detail
        NotificationKind.APP_DECIDED -> R.string.notify_app_decided_detail
        NotificationKind.BLOCK_STARTED -> R.string.notify_block_started_detail
        NotificationKind.REQUEST_RECEIVED -> R.string.notify_request_received_detail
        NotificationKind.AUTO_APPROVED -> R.string.notify_auto_detail
        NotificationKind.NEW_APP -> R.string.notify_new_app_detail
        NotificationKind.DEVICE_HEALTH -> R.string.notify_health_detail
        NotificationKind.PLACE_TRANSITION -> R.string.notify_place_detail
        NotificationKind.CHAT_MESSAGE -> R.string.notify_chat_detail
        NotificationKind.DEVICE_PENDING -> R.string.notify_device_pending_detail
        NotificationKind.UPDATE_AVAILABLE -> R.string.notify_update_available_detail
        // Not reachable: these eight are never shown with a switch.
        NotificationKind.LOCATED,
        NotificationKind.LOCKED,
        NotificationKind.EMERGENCY,
        NotificationKind.AUDIT_TAMPER,
        NotificationKind.DEVICE_ADDED,
        NotificationKind.DEVICE_REMOVED,
        NotificationKind.FAMILY_DISBANDED,
        NotificationKind.PIN_RECOVERY_REQUESTED,
        -> R.string.notify_always_hint
    }

    private fun reasonOf(kind: NotificationKind): Int = when (kind) {
        NotificationKind.LOCATED -> R.string.notify_located_reason
        NotificationKind.LOCKED -> R.string.notify_locked_reason
        NotificationKind.EMERGENCY -> R.string.notify_emergency_reason
        NotificationKind.AUDIT_TAMPER -> R.string.notify_audit_tamper_reason
        NotificationKind.DEVICE_ADDED -> R.string.notify_device_added_reason
        NotificationKind.DEVICE_REMOVED -> R.string.notify_device_removed_reason
        NotificationKind.FAMILY_DISBANDED -> R.string.notify_family_disbanded_reason
        else -> R.string.notify_always_hint
    }

    companion object {
        fun intent(context: Context) = Intent(context, NotificationSettingsActivity::class.java)
    }
}
