package dev.schrammel.protego_parentis.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.audit.ActivitySeenTracker
import dev.schrammel.protego_parentis.audit.Audit
import dev.schrammel.protego_parentis.model.AuditAction
import dev.schrammel.protego_parentis.model.AuditActor
import dev.schrammel.protego_parentis.model.BudgetLevel
import dev.schrammel.protego_parentis.model.RequestState
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.sync.DailySummary
import dev.schrammel.protego_parentis.sync.DailySummaryStore
import dev.schrammel.protego_parentis.sync.InboxStore
import dev.schrammel.protego_parentis.sync.ParentPollWorker
import dev.schrammel.protego_parentis.sync.PolicyReplication
import dev.schrammel.protego_parentis.sync.RealtimeSyncService
import dev.schrammel.protego_parentis.sync.RosterStore
import dev.schrammel.protego_parentis.sync.SyncCoordinator
import dev.schrammel.protego_parentis.sync.SyncGraph
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.KnownDevice
import java.time.Instant

/**
 * The dashboard on a parent's own phone.
 *
 * Deliberately thin. This phone holds no usage data, no rules and no enforcement
 * state — everything it knows arrived encrypted over the family topic. So the
 * screen answers one question first, which is the only one a parent opens the app
 * for: is anybody waiting on me?
 *
 * Not PIN-gated, unlike the rules screens on the child's device. This is the
 * parent's own phone, already behind its own lock screen, and a second PIN in
 * front of "approve 15 minutes" is friction with nothing on the other side of it.
 * Switching the phone back to child mode *is* gated — see [RoleSwitchActivity].
 */
class ParentHomeActivity : ParentRoleActivity(), HomeDestinationHandler {

    /**
     * The dashboard is a root: there is nothing behind it to go back to, so the
     * back affordance its sub-screens carry would only offer to leave the app.
     */
    override val showsBackButton: Boolean = false

    private lateinit var sync: SyncCoordinator
    private lateinit var inbox: InboxStore
    private lateinit var summaries: DailySummaryStore
    private lateinit var column: LinearLayout
    private lateinit var menuButton: android.widget.TextView

    /** The managed children's disabled features, read once per render. */
    private var disabledByChild: List<Set<String>?> = emptyList()
    private lateinit var refresh: SwipeRefreshLayout

    /** Null until this phone has successfully reached the topic in this session. */
    private var lastCheckedAt: Instant? = null

    private var askedNotificationsOnCreate = false

    private val requestNotifications = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) {
        render()
    }

    /**
     * Which managed child's rules the dashboard's rows are about, when the
     * roster holds more than one. Single-child families never see the selector
     * — the constraint recorded on #43 — and a fresh render falls back to the
     * first child, so a child removed from the family cannot leave a dangling
     * selection behind.
     */
    private var selectedChildId: DeviceId? = null


    override fun onParentPhoneReady(savedInstanceState: Bundle?) {
        selectedChildId = savedInstanceState?.getString(STATE_SELECTED_CHILD)?.let(::DeviceId)
        sync = SyncGraph.get(this)
        inbox = InboxStore(this)
        summaries = DailySummaryStore(this)
        // Idempotent, and re-asserted here so a phone that was granted the family
        // connection after choosing its role still starts listening.
        ParentPollWorker.schedule(this)
        // The realtime stream ensures messages land as soon as they are published
        // rather than waiting for the next poll. Idempotent if already running.
        RealtimeSyncService.start(this)

        column = contentColumn()
        refresh = showRefreshableColumn(column)
        refresh.setOnRefreshListener { pollQuietly() }

        // A parent phone never asked for POST_NOTIFICATIONS anywhere, which
        // silently dropped requests and SOS on Android 13+ (#414). Ask once on
        // entry; if denied (or denied earlier), render() keeps a persistent
        // banner with direct routes to both the permission prompt and settings.
        if (!askedNotificationsOnCreate && !notificationsGranted(this)) {
            askedNotificationsOnCreate = true
            window.decorView.post {
                if (!isFinishing && !notificationsGranted(this)) {
                    requestNotifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }
    }

    override fun onParentPhoneResumed() {
        render()
        // Opening the app is the moment a parent expects to be up to date, so a
        // poll happens here rather than only on a timer.
        pollQuietly()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        selectedChildId?.let { outState.putString(STATE_SELECTED_CHILD, it.value) }
    }

    private fun render() {
        column.removeAllViews()

        val configured = sync.settings().isUsable
        val pending = inbox.pending().size
        // A quiet inbox and a quiet connection look identical here unless this is
        // checked separately — "nothing waiting" is also what a family whose sync
        // broke a week ago sees, forever, until someone happens to notice the
        // small "last checked" caption underneath a headline that keeps saying
        // everything is fine.
        val stale = configured && pending == 0 && isCheckInStale()

        // The menu carries the count of what is waiting: a menu hides what is in
        // it, and a badge is what says it is not empty. A parent whose child is
        // asking for more time should not have to open a menu to find out.
        menuButton = menuButton(waiting = pending) { openMenu() }
        column.addView(
            screenTitle(
                getString(R.string.parent_title),
                listOf(menuButton),
            ),
        )

        column.addView(
            card {
                addView(
                    TextView(this@ParentHomeActivity).apply {
                        text = when {
                            !configured -> getString(R.string.parent_not_connected)
                            stale -> getString(R.string.parent_stale_checkin)
                            pending == 0 -> getString(R.string.parent_nothing_waiting)
                            else -> resources.getQuantityString(
                                R.plurals.parent_waiting,
                                pending,
                                pending,
                            )
                        }
                        styleAs(R.style.TextAppearance_Dementor_Subtitle)
                        if (stale) setTextColor(ContextCompat.getColor(context, R.color.state_warning))
                    },
                )
                addView(
                    TextView(this@ParentHomeActivity).apply {
                        text = statusLine(configured)
                        styleAs(R.style.TextAppearance_Dementor_Caption)
                    },
                )
            },
        )

        if (!notificationsGranted(this)) {
            column.addView(
                infoBanner(getString(R.string.parent_notif_permission_off_body), ok = false).apply {
                    addView(
                        actionButton().apply {
                            setText(R.string.notify_permission_allow)
                            setOnClickListener {
                                requestNotifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                            }
                        },
                    )
                    addView(
                        actionButton().apply {
                            setText(R.string.notify_system_open)
                            setOnClickListener { openAppNotificationSettings(this@ParentHomeActivity) }
                        },
                    )
                },
            )
        } else if (!canBypassDnd(this)) {
            column.addView(
                infoBanner(getString(R.string.notify_dnd_access_missing), ok = false).apply {
                    addView(
                        actionButton().apply {
                            setText(R.string.notify_dnd_open_access)
                            setOnClickListener {
                                openNotificationPolicyAccessSettings(this@ParentHomeActivity)
                            }
                        },
                    )
                },
            )
        }

        // P2: a per-child selector, and only when the roster actually holds
        // more than one managed phone — the single-child family never sees a
        // hint that a second could exist (#43). The selection scopes Today
        // below and decides which child's Rules the menu rows open (#415).
        val children = RosterStore(this).children()
        if (children.none { it.id == selectedChildId }) {
            selectedChildId = children.firstOrNull()?.id
        }
        if (children.size > 1) {
            column.addView(childChips(children))
        }

        // P2 of the 1.9.0 UX plan: the two requests closest to expiring,
        // answerable right here. The dashboard's whole question is "is anybody
        // waiting on me?" — so when the answer is yes, the next thing on the
        // screen is the thing they are waiting with.
        val pendingRequests = inbox.pending().sortedBy { it.expiresAt }
        if (configured && pendingRequests.isNotEmpty()) {
            column.addView(sectionHeader(getString(R.string.parent_inbox_inline_header)))
            pendingRequests.take(INLINE_REQUESTS).forEach { request ->
                column.addView(
                    inboxQuickCard(
                        request,
                        onApprove = {
                            // A yes without a note is a yes.
                            val ok = settleRequest(inbox, sync, request, RequestState.APPROVED, note = null)
                            if (!ok) toast(R.string.inbox_already_answered)
                            render()
                        },
                        onDeny = {
                            // A denial is expected to carry a reason; the note
                            // dialog is shared with the inbox.
                            decisionDialog(R.string.inbox_deny) { note ->
                                val ok = settleRequest(
                                    inbox,
                                    sync,
                                    request,
                                    RequestState.DENIED,
                                    note = note.trim().takeIf(String::isNotEmpty),
                                )
                                if (!ok) toast(R.string.inbox_already_answered)
                                render()
                            }
                        },
                    ),
                )
            }
            val more = pendingRequests.size - INLINE_REQUESTS
            if (more > 0) {
                column.addView(captionText(getString(R.string.parent_inbox_more, more)))
            }
        }

        // A placeholder now, filled in when the answer arrives. Reading the
        // roster touches preference files, and the alternative — holding the
        // whole screen back until it returns — would make the common case, a
        // family that is fine, wait for news that there is nothing to report.
        val banner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(banner)
        Background.load(
            this,
            { FamilyStatus.read(this) to RuleVersionWarning.read(this) },
            onResult = { (snapshot, versions) ->
                ruleVersionBanner(versions) { startActivity(FamilyDevicesActivity.intent(this)) }
                    ?.let(banner::addView)
                familyBanner(snapshot) { startActivity(FamilyDevicesActivity.intent(this)) }
                    ?.let(banner::addView)
            },
        )

        val activityBannerHolder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(activityBannerHolder)
        Background.load(
            this,
            { 
                val entries = Audit.entries(this) 
                ActivitySeenTracker(this).unseen(entries).size 
            },
            onResult = { count ->
                activityBanner(count) { startActivity(AuditActivity.intent(this)) }
                    ?.let(activityBannerHolder::addView)
            },
        )

        column.addView(sectionHeader(getString(R.string.parent_today_header)))
        column.addView(todayCard())

        // Grouped the same way [HomeActivity] is now (#78): whatever this phone
        // was opened to do, unlabelled; then Rules; Family; Openness; Settings.
        // "Settings" being back on the dashboard rather than one tap inside
        // Family is the same fix as the managed phone's — reachable "only by
        // way of the family it configures" read well and meant nobody found it.
        val disabledByChild = disabledFeaturesByChild()
        this.disabledByChild = disabledByChild
    }

    /** The chips for a multi-child family: one per managed phone, one selected. */
    private fun childChips(children: List<KnownDevice>): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP)
        }
        children.forEach { child ->
            row.addView(
                android.widget.Button(this).apply {
                    text = child.name
                    styleAs(R.style.TextAppearance_Dementor_Caption)
                    isAllCaps = false
                    val selected = child.id == selectedChildId
                    setBackgroundColor(getColor(if (selected) R.color.state_ok else R.color.card))
                    setTextColor(getColor(if (selected) R.color.on_brand else R.color.text_primary))
                    isSelected = selected
                    contentDescription = if (selected) {
                        getString(R.string.parent_child_chip_selected, child.name)
                    } else {
                        child.name
                    }
                    layoutParams = LinearLayout.LayoutParams(WRAP, WRAP).apply {
                        marginEnd = dimen(R.dimen.space_xs)
                    }
                    setOnClickListener {
                        selectedChildId = child.id
                        render()
                    }
                },
            )
        }
        return row
    }

    /**
     * Where this screen leads, when the reader is in the menu.
     *
     * The same destinations the dashboard used to lay out inline, and the same
     * routing: [HomeDestination] names where a row goes, never how to get
     * there, and each home Activity maps its own destinations in its own
     * [open].
     */
    private fun openMenu() {
        showHomeDrawer(
            homeSections(DeviceRole.PARENT) { feature ->
                featureVisible(feature, disabledByChild)
            },
            this,
        )
    }


    override fun open(destination: HomeDestination) {
        when (destination) {
            HomeDestination.INBOX -> startActivity(InboxActivity.intent(this))
            HomeDestination.CHAT -> startActivity(ChatActivity.intent(this))
            HomeDestination.LOCK_NOW -> confirmLock()
            HomeDestination.LOCATE -> locate()
            // "Rules" opens the map: every control, its state, and the worked
            // examples one tap away (P2.6).
            HomeDestination.RULES -> RulesEntry.launchControl(this, destination)
            HomeDestination.CONTEXT_RULES -> startActivity(ContextRulesActivity.intent(this))
            HomeDestination.CATEGORIES,
            HomeDestination.APP_LIMITS,
            HomeDestination.APP_CONTROL,
            HomeDestination.WEB_FILTER,
            HomeDestination.PLACES,
            HomeDestination.NIGHTSCOUT,
            HomeDestination.GOAL,
            HomeDestination.BONUS,
            HomeDestination.REQUEST_INBOX,
            HomeDestination.AUTO_APPROVE,
            -> selectedChildId?.let {
                startActivity(RulesEntry.controlIntentFor(this, destination, it))
            } ?: RulesEntry.launchControl(this, destination)
            HomeDestination.THE_OTHER_PHONE -> startActivity(ParentDeviceActivity.intent(this))
            HomeDestination.FAMILY_DEVICES -> startActivity(FamilyDevicesActivity.intent(this))
            HomeDestination.AUDIT -> startActivity(AuditActivity.intent(this))
            HomeDestination.SETTINGS -> startActivity(SettingsActivity.intent(this))
            HomeDestination.REQUESTS,
            HomeDestination.WEEK,
            HomeDestination.WEB_ACTIVITY,
            HomeDestination.PRIVACY,
            -> error("$destination does not appear on a parent's home screen")
        }
    }

    /**
     * Every managed child's replicated `disabledFeatures`, read once per
     * [render] rather than once per feature checked.
     *
     * [featureVisible] used to call [PolicyReplication.read] itself, which
     * decodes this phone's entire replicated-state store from disk on every
     * call. [homeSections] checks more than one [dev.schrammel.protego_parentis.rules.Feature], so a screen with
     * two children and three feature checks meant six full-state decodes on
     * the UI thread every time this screen rendered — on every resume, and
     * again after every poll response — which is what made this dashboard
     * feel unresponsive as a family's replicated state grew. One pass here,
     * reused by every [featureVisible] call in [render], does the same reads
     * once.
     */
    private fun disabledFeaturesByChild(): List<Set<String>?> {
        val replication = PolicyReplication(this)
        return RosterStore(this).children().map { child -> replication.read(child.id)?.disabledFeatures }
    }

    /**
     * Today on the child's phone (RPT-1).
     *
     * The figures a parent opens the app for, in the order they are wanted: how
     * much is left, then how much has gone, then where. Identical to what the
     * child sees on their own dashboard — that symmetry is the product's central
     * promise, so this screen shows no more and no less.
     */
    private fun todayCard(): LinearLayout {
        val selectedId = selectedChildId
        val childName = selectedId?.let { id ->
            RosterStore(this).children().firstOrNull { it.id == id }?.name
        }
        val today = summaries.latestFor(selectedId)
        if (today == null) {
            return card {
                if (childName != null) addView(captionText(childName))
                addView(
                    TextView(context).apply {
                        setText(R.string.parent_today_none)
                        styleAs(R.style.TextAppearance_Dementor_Subtitle)
                    },
                )
                addView(captionText(getString(R.string.parent_today_none_hint)))
            }
        }

        // The level travels as an ordinal so a parent phone needs no copy of the
        // rules to colour it. An unrecognised value reads as normal rather than as
        // an alarm — a newer child build must not make this screen shout.
        val level = BudgetLevel.entries.getOrNull(today.level) ?: BudgetLevel.NORMAL
        val progress = if (today.hasLimit) {
            percentUsed(today.usedMinutes, today.allowedMinutes + today.bonusMinutes)
        } else {
            null
        }

        return budgetSummaryCard(headlineFor(today), level, progress).apply {
            if (childName != null) addView(captionText(childName))
            addView(
                statRow(
                    getString(R.string.parent_today_used),
                    formatLimit(today.usedMinutes),
                ),
            )

            if (today.topApps.isNotEmpty()) {
                addView(captionText(getString(R.string.parent_today_apps)))
                addCollapsibleRows(
                    this,
                    today.topApps.map { statRow(it.label, formatLimit(it.minutes)) })
            }

            addView(
                captionText(
                    getString(
                        R.string.parent_today_as_of,
                        formatTime(today.receivedAt),
                    ),
                ),
            )
        }
    }

    private fun headlineFor(today: DailySummary): String = when {
        !today.hasLimit -> getString(R.string.parent_today_no_limit)
        today.remainingMinutes <= 0 -> getString(R.string.home_used_up)
        else -> getString(R.string.parent_today_remaining) + " " + formatLimit(today.remainingMinutes)
    }

    /**
     * Confirmed, because it is the one button here that reaches across and changes
     * what the other phone is doing right now.
     */
    private fun confirmLock() {
        if (!reachable()) return
        confirmDialog(
            R.string.parent_lock_confirm_title,
            R.string.parent_lock_confirm_body,
            R.string.parent_row_lock,
        ) {
            sync.publishLockNow { outcome ->
                runOnUiThread {
                    when (outcome) {
                        dev.schrammel.protego_parentis.sync.PublishOutcome.SENT -> {
                            Audit.record(this, AuditActor.PARENT, AuditAction.DEVICE_LOCKED)
                            toast(R.string.parent_lock_sent)
                        }

                        dev.schrammel.protego_parentis.sync.PublishOutcome.QUEUED ->
                            toast(R.string.sync_command_queued, Toast.LENGTH_LONG)

                        dev.schrammel.protego_parentis.sync.PublishOutcome.FAILED ->
                            toast(R.string.sync_command_not_sent, Toast.LENGTH_LONG)
                    }
                }
            }
        }
    }

    /**
     * Asks where the phone is.
     *
     * No confirmation: asking is not the irreversible part, and the child is told
     * every time regardless — which is what makes it reasonable to ask at all.
     */
    private fun locate() {
        if (!reachable()) return
        sync.publishLocateRequest { outcome ->
            runOnUiThread {
                when (outcome) {
                    dev.schrammel.protego_parentis.sync.PublishOutcome.SENT -> {
                        Audit.record(this, AuditActor.PARENT, AuditAction.LOCATE_REQUESTED)
                        toast(R.string.parent_locate_sent)
                        startActivity(ParentDeviceActivity.intent(this))
                    }

                    dev.schrammel.protego_parentis.sync.PublishOutcome.QUEUED -> {
                        toast(R.string.sync_command_queued, Toast.LENGTH_LONG)
                        startActivity(ParentDeviceActivity.intent(this))
                    }

                    dev.schrammel.protego_parentis.sync.PublishOutcome.FAILED ->
                        toast(R.string.sync_command_not_sent, Toast.LENGTH_LONG)
                }
            }
        }
    }

    /**
     * Whether there is anywhere for a command to go.
     *
     * Both of these publish and forget — the other phone picks the message up when
     * it next checks in, so there is no synchronous answer to report. That is fine
     * as long as there is a family to publish to. Without one, publish() quietly
     * does nothing while the toast said "Sent", which is a lie about the one kind
     * of action a parent most needs to be able to trust.
     *
     * It cannot promise delivery, and does not try to. It only refuses to claim
     * something was sent when there was nobody to send it to.
     */
    private fun reachable(): Boolean {
        if (sync.settings().isUsable) return true
        toast(R.string.parent_not_connected_action, Toast.LENGTH_LONG)
        return false
    }

    /**
     * True once the managed phone was heard from at all, but not recently.
     *
     * [DailySummary.receivedAt] is this phone's own clock, stamped the moment
     * fresh telemetry last landed — see [DailySummaryStore.latest]'s own doc
     * comment — so it survives this activity being recreated, unlike
     * [lastCheckedAt] above, which only knows about a poll made in this
     * session.
     */
    private fun isCheckInStale(): Boolean {
        val heardAt = summaries.latestFor(selectedChildId)?.receivedAt ?: return false
        return java.time.Duration.between(heardAt, Instant.now()) > STALE_CHECKIN_THRESHOLD
    }

    private fun statusLine(configured: Boolean): String = when {
        !configured -> getString(R.string.parent_not_connected_hint)
        lastCheckedAt == null -> getString(R.string.parent_checking)
        else -> getString(
            R.string.parent_checked_at,
            formatTime(checkNotNull(lastCheckedAt)),
        )
    }

    /**
     * Refreshes in the background and re-renders with whatever arrived.
     *
     * The callback lands on the sync executor, so it hops back to the main thread
     * before touching a view.
     */
    private fun pollQuietly() {
        if (!sync.settings().isUsable) {
            // Nothing to poll, so a spinner a pull-to-refresh started must not
            // be left turning forever.
            refresh.isRefreshing = false
            return
        }
        sync.pollNow {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                lastCheckedAt = Instant.now()
                refresh.isRefreshing = false
                render()
            }
        }
    }

    companion object {
        /** Saved so a rotation keeps the selected child rather than snapping back to the first. */
        private const val STATE_SELECTED_CHILD = "selectedChildId"

        /** How long since the last telemetry before a quiet inbox stops looking like good news. */
        private val STALE_CHECKIN_THRESHOLD: java.time.Duration = java.time.Duration.ofHours(24)

        /** How many pending requests the dashboard answers inline; the rest wait in the inbox. */
        private const val INLINE_REQUESTS = 2

        fun intent(context: Context) = Intent(context, ParentHomeActivity::class.java)
    }
}
