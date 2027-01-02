package dev.schrammel.protego_parentis.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import dev.schrammel.protego_parentis.AppRegistry
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.model.Request
import dev.schrammel.protego_parentis.model.RequestId
import dev.schrammel.protego_parentis.model.RequestState
import dev.schrammel.protego_parentis.rules.RequestCoordinator
import dev.schrammel.protego_parentis.rules.TargetLabels
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.InboxStore
import dev.schrammel.protego_parentis.sync.IncomingRequest
import dev.schrammel.protego_parentis.sync.PinRecoveryHandler
import dev.schrammel.protego_parentis.sync.PinRecoveryStore
import dev.schrammel.protego_parentis.sync.SyncCoordinator
import dev.schrammel.protego_parentis.sync.SyncGraph
import java.time.Instant

/**
 * Answering a child's requests for more time — one screen on either phone.
 *
 * What differs is only where the answer is acted on, and that follows from
 * whose phone this is:
 *
 * - On the managed phone the local request store and grant store are right
 *   here, so approving applies the time immediately — and the PIN guards it,
 *   because whoever holds that phone must not answer their own request.
 * - On a parent's own phone the requests arrived over sync, and a decision
 *   can only be published for the child's phone to apply. If the message
 *   never reaches it the request simply expires unanswered, which is the
 *   honest failure: better than a parent believing they granted time the
 *   child never received. No PIN here either (see [BonusActivity] for the
 *   same reasoning) — except approving a lost-PIN recovery, which re-enters
 *   the PIN on purpose, because that answer hands over control of a gate.
 *
 * [requiresPin] carries the split. These used to be two activities
 * (RequestInboxActivity locally, ParentInboxActivity remotely) answering
 * the same cards from two different stores.
 */
class InboxActivity : ParentGatedActivity() {

    private lateinit var column: LinearLayout
    private lateinit var sync: SyncCoordinator

    // Parent's phone only; initialised in onCreate when this is one.
    private lateinit var inbox: InboxStore
    private lateinit var pinRecovery: PinRecoveryHandler

    // Managed phone only; initialised in onCreate when this is one.
    private lateinit var coordinator: RequestCoordinator

    /** Whether this visit is on a parent's own phone — read once, lazily, for [requiresPin]. */
    private val isParentPhone: Boolean by lazy {
        RoleStore(this).roleOrChild == DeviceRole.PARENT
    }

    override fun requiresPin(): Boolean = !isParentPhone

    /** The recovery request being approved, held until the PIN re-entry returns. */
    private var pendingRecovery: PinRecoveryStore.IncomingRequest? = null

    private val pinVerified = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val request = pendingRecovery
        pendingRecovery = null
        if (result.resultCode != Activity.RESULT_OK || request == null) return@registerForActivityResult
        if (result.data?.getStringExtra(PinActivity.EXTRA_VERIFIED_BY) != PinActivity.METHOD_PIN) {
            // A biometric, recovery-code or untagged RESULT_OK never approves (#442).
            return@registerForActivityResult
        }
        // Rotation or a delayed result must not approve a nonce that was since
        // replaced, withdrawn or already used (#442).
        val stillCurrent = pinRecovery.incomingRequest(request.childDevice)
            ?.takeIf { it.nonce == request.nonce }
            ?: return@registerForActivityResult
        // The approving parent's own PIN just verified on this phone — that
        // re-entry is the human factor behind the approval being published
        // now (docs/PIN-RECOVERY.md).
        pinRecovery.approve(stillCurrent) { nonce, target ->
            sync.publishPinRecoveryApproval(nonce, target)
        }
        decisionBanner = Banner(
            getString(R.string.inbox_recovery_approved),
            ok = true,
        )
        renderParent()
    }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        sync = SyncGraph.get(this)
        if (isParentPhone) {
            inbox = InboxStore(this)
            pinRecovery = PinRecoveryHandler(this)
            pendingRecovery = savedInstanceState?.let(::incomingRecoveryFromBundle)
        } else {
            // So a second parent phone sees that this one has already answered.
            coordinator = RequestCoordinator(this, onDecided = sync::publishDecision)
        }
        column = contentColumn()
        showColumn(column)
    }

    override fun onSaveInstanceState(outState: android.os.Bundle) {
        super.onSaveInstanceState(outState)
        pendingRecovery?.let {
            outState.putString(KEY_PENDING_NONCE, it.nonce)
            outState.putString(KEY_PENDING_CHILD, it.childDevice)
            outState.putString(KEY_PENDING_NAME, it.childName)
            outState.putLong(KEY_PENDING_RECEIVED, it.receivedAt.toEpochMilli())
        }
    }

    private fun incomingRecoveryFromBundle(state: android.os.Bundle): PinRecoveryStore.IncomingRequest? {
        val nonce = state.getString(KEY_PENDING_NONCE) ?: return null
        val child = state.getString(KEY_PENDING_CHILD) ?: return null
        val name = state.getString(KEY_PENDING_NAME) ?: return null
        if (!state.containsKey(KEY_PENDING_RECEIVED)) return null
        return PinRecoveryStore.IncomingRequest(
            nonce = nonce,
            childDevice = child,
            childName = name,
            receivedAt = java.time.Instant.ofEpochMilli(state.getLong(KEY_PENDING_RECEIVED)),
        )
    }

    override fun onGatedContentVisible() {
        if (isParentPhone) {
            renderParent()
            lastPollUptimeMs = android.os.SystemClock.uptimeMillis()
            sync.pollNow {
                runOnUiThread { if (!isFinishing && !isDestroyed) refreshIfChanged() }
            }
        } else {
            renderLocal()
        }
        startLiveRefresh()
    }

    override fun onPause() {
        super.onPause()
        stopLiveRefresh()
    }

    // Live refresh while the screen is open: an open Inbox used to stay frozen
    // on stale cards until left and reopened (#416).
    private val liveHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var liveRunning = false
    private var lastFingerprint = ""
    private var lastPollUptimeMs = 0L

    private val liveTick = object : Runnable {
        override fun run() {
            refreshIfChanged()
            if (isParentPhone && !isFinishing) {
                val now = android.os.SystemClock.uptimeMillis()
                val pollEveryMs = resources.getInteger(R.integer.inbox_live_poll_interval_ms).toLong()
                if (now - lastPollUptimeMs >= pollEveryMs) {
                    lastPollUptimeMs = now
                    sync.pollNow {
                        runOnUiThread { if (!isFinishing && !isDestroyed) refreshIfChanged() }
                    }
                }
            }
            if (liveRunning) {
                liveHandler.postDelayed(this, refreshIntervalMs())
            }
        }
    }

    private fun refreshIntervalMs(): Long =
        resources.getInteger(R.integer.inbox_live_refresh_interval_ms).toLong()

    private fun startLiveRefresh() {
        liveRunning = true
        liveHandler.removeCallbacks(liveTick)
        liveHandler.postDelayed(liveTick, refreshIntervalMs())
    }

    private fun stopLiveRefresh() {
        liveRunning = false
        liveHandler.removeCallbacks(liveTick)
    }

    private fun currentFingerprint(): String {
        val now = Instant.now()
        return if (isParentPhone) {
            val requests = inbox.all(now).joinToString("|") {
                "${it.id}:${it.state}:${it.decisionNote}:${it.isOpenAt(now)}"
            }
            val recoveries = pinRecovery.incomingRequests().joinToString(",") { it.nonce }
            "$requests#$recoveries"
        } else {
            coordinator.all(now).joinToString("|") { "${it.id}:${it.state}:${now.isBefore(it.expiresAt)}" }
        }
    }

    private fun refreshIfChanged() {
        if (isFinishing || isDestroyed || !::column.isInitialized) return
        val fingerprint = currentFingerprint()
        if (fingerprint == lastFingerprint) return
        if (isParentPhone) renderParent() else renderLocal()
    }

    // ---------- on the managed phone: answers apply here, now ----------

    private fun renderLocal() {
        lastFingerprint = currentFingerprint()
        column.removeAllViews()
        column.addView(screenTitle(getString(R.string.inbox_title)))
        decisionBanner?.let { column.addView(infoBanner(it.text, it.ok)) }

        // Each render gets its own list container: a Background.load result from
        // an earlier render (for example the one the PIN callback starts right
        // before onResume starts another) writes into its detached container
        // instead of appending duplicate cards to the visible column.
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(rows)

        Background.load(
            this,
            { coordinator.pending().sortedBy { it.expiresAt } },
            onResult = { pending ->
                rows.removeAllViews()
                if (pending.isEmpty()) {
                    rows.addView(bodyText(getString(R.string.inbox_empty)))
                } else {
                    addCollapsibleRows(rows, pending.map(::localRequestCard))
                }
            },
        )
    }

    private fun localRequestCard(request: Request): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dimen(R.dimen.space_md), 0, dimen(R.dimen.space_md))

        addView(
            bodyText(
                resources.getQuantityString(
                    R.plurals.inbox_asking_for,
                    request.amount.inWholeMinutes.toInt(),
                    request.amount.inWholeMinutes.toInt(),
                    TargetLabels.describe(this@InboxActivity, request.target),
                ),
            ).styleAs(R.style.TextAppearance_Dementor_ListItem),
        )
        addView(bodyText(getString(R.string.requests_row_reason, request.reason)))
        addView(
            bodyText(
                getString(
                    R.string.inbox_expires_at,
                    formatTime(request.expiresAt),
                ),
            ).styleAs(R.style.TextAppearance_Dementor_Caption),
        )

        addView(
            twoButtonRow(
                R.string.inbox_approve,
                { decideLocal(request.id, approve = true) },
                R.string.inbox_deny,
                { decideLocal(request.id, approve = false) },
            ),
        )
    }

    /**
     * Both answers offer a note. A denial with a reason is a conversation; a bare
     * "no" is the thing that makes a teenager stop asking and start working around.
     */
    private fun decideLocal(id: RequestId, approve: Boolean) {
        decisionDialog(if (approve) R.string.inbox_approve else R.string.inbox_deny) { text ->
            val settled = if (approve) coordinator.approve(id, text) else coordinator.deny(id, text)
            decisionBanner = if (settled) {
                if (approve) {
                    // Apply at once so the extra time is usable immediately.
                    AppRegistry.ruleMutationSink.rulesChanged()
                    Banner(getString(R.string.inbox_answered_approved), ok = true)
                } else {
                    Banner(getString(R.string.inbox_answered_denied), ok = false)
                }
            } else {
                Banner(getString(R.string.inbox_already_answered), ok = false)
            }
            renderLocal()
        }
    }

    // ---------- on a parent's phone: answers are messages to the child's phone ----------

    private fun renderParent() {
        lastFingerprint = currentFingerprint()
        column.removeAllViews()
        column.addView(screenTitle(getString(R.string.inbox_title)))

        decisionBanner?.let { column.addView(infoBanner(it.text, it.ok)) }

        pinRecoveryCards().forEach { column.addView(it) }

        val now = Instant.now()
        val all = inbox.all(now)
        // Soonest to expire first: a request two minutes from lapsing sitting
        // below one just submitted is easy to miss on a longer list, and a
        // missed one reads to the child as having been ignored.
        val pending = all.filter { it.isOpenAt(now) }.sortedBy { it.expiresAt }

        if (pending.isEmpty()) {
            column.addView(
                emptyState(
                    getString(R.string.inbox_empty),
                    getString(R.string.inbox_empty_detail),
                ),
            )
        } else {
            addCollapsibleRows(column, pending.map(::pendingCard))
        }

        val settled = all.filterNot { it.isOpenAt(now) }
        if (settled.isNotEmpty()) {
            column.addView(sectionHeader(getString(R.string.inbox_answered_header)))
            column.addView(group(settled.take(HISTORY_ROWS).map(::settledRow)))
        }
    }

    private fun pendingCard(request: IncomingRequest): LinearLayout = card {
        addView(
            TextView(this@InboxActivity).apply {
                text = resources.getQuantityString(
                    R.plurals.inbox_asking_for,
                    request.minutes,
                    request.minutes,
                    label(request),
                )
                styleAs(R.style.TextAppearance_Dementor_Subtitle)
            },
        )
        addView(bodyText(getString(R.string.requests_row_reason, request.reason)))
        addView(
            captionText(
                getString(
                    R.string.inbox_expires_at,
                    formatTime(request.expiresAt),
                ),
            ),
        )
        addView(
            twoButtonRow(
                R.string.inbox_approve,
                { decideParent(request, RequestState.APPROVED) },
                R.string.inbox_deny,
                { decideParent(request, RequestState.DENIED) },
            ),
        )
    }

    private fun settledRow(request: IncomingRequest): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setPadding(0, dimen(R.dimen.space_sm), 0, dimen(R.dimen.space_sm))

            addView(
                TextView(context).apply {
                    text = resources.getQuantityString(
                        R.plurals.inbox_asking_for,
                        request.minutes,
                        request.minutes,
                        label(request),
                    )
                    styleAs(R.style.TextAppearance_Dementor_ListItem)
                },
            )
            addView(
                TextView(context).apply {
                    text = describeState(request)
                    styleAs(R.style.TextAppearance_Dementor_Caption)
                },
            )
        }

    private fun describeState(request: IncomingRequest): String {
        val state = when (request.state) {
            RequestState.APPROVED -> getString(R.string.requests_state_approved)
            RequestState.DENIED -> getString(R.string.requests_state_denied)
            RequestState.EXPIRED -> getString(R.string.requests_state_expired)
            RequestState.WITHDRAWN -> getString(R.string.requests_state_withdrawn)
            RequestState.PENDING -> getString(R.string.requests_state_pending)
        }
        return request.decisionNote?.let { "$state — $it" } ?: state
    }

    /** The child's phone sends a label; older builds send none. */
    private fun label(request: IncomingRequest): String =
        request.label.ifBlank { getString(R.string.requests_target_device) }

    /**
     * Both answers offer a note, for the same reason the managed phone's side
     * does: a denial with a reason is a conversation, a bare no is a wall. The
     * record itself — settle plus audit — is shared with the dashboard's quick
     * cards, so the two surfaces can never drift apart in what they record.
     */
    private fun decideParent(request: IncomingRequest, state: RequestState) {
        val label = if (state == RequestState.APPROVED) {
            R.string.inbox_approve
        } else {
            R.string.inbox_deny
        }

        decisionDialog(label) { text ->
            val note = text.trim().takeIf(String::isNotEmpty)
            val settled = settleRequest(inbox, sync, request, state, note = note)
            decisionBanner = if (settled) {
                // Stays on screen until the next render is gone past: the answer
                // was acted on, and the words say where it went (P5.12).
                Banner(
                    if (state == RequestState.APPROVED) {
                        getString(R.string.inbox_answered_approved)
                    } else {
                        getString(R.string.inbox_answered_denied)
                    },
                    ok = state == RequestState.APPROVED,
                )
            } else {
                // Another parent answered it first, or it expired: never claim
                // or record this parent's tap as the decision (#416).
                Banner(getString(R.string.inbox_already_answered), ok = false)
            }
            renderParent()
        }
    }

    /**
     * The lost-PIN card, when a child is asking (docs/PIN-RECOVERY.md).
     *
     * Sits above the ordinary requests: it is rarer, more urgent, and unlike
     * them its answer is a PIN re-entry rather than a dialog — approving it
     * hands over control of a gate, and the cost of tapping it must be the
     * same secret that guards everything else.
     */
    private fun pinRecoveryCards(): List<LinearLayout> =
        pinRecovery.incomingRequests().map(::pinRecoveryCard)

    private fun pinRecoveryCard(request: PinRecoveryStore.IncomingRequest): LinearLayout {
        val name = request.childName.ifBlank {
            request.childDevice.take(DEVICE_ID_FALLBACK_LENGTH)
        }

        return card {
            addView(
                TextView(this@InboxActivity).apply {
                    text = getString(R.string.inbox_recovery_title)
                    styleAs(R.style.TextAppearance_Dementor_Subtitle)
                },
            )
            addView(bodyText(getString(R.string.inbox_recovery_body, name)))
            addView(
                actionButton().apply {
                    setText(R.string.inbox_recovery_approve)
                    setOnClickListener {
                        pendingRecovery = request
                        pinVerified.launch(PinActivity.intent(this@InboxActivity, verifyOnly = true))
                    }
                },
            )
        }
    }

    /** What the last decision banner says, until the next render replaces it. */
    private data class Banner(val text: String, val ok: Boolean)
    private var decisionBanner: Banner? = null

    companion object {
        /** Enough to see this week's answers without becoming an archive. */
        private const val HISTORY_ROWS = 10

        /** When no name was announced, this much of the device id stands in. */
        private const val DEVICE_ID_FALLBACK_LENGTH = 8
        private const val KEY_PENDING_NONCE = "pendingPinRecoveryNonce"
        private const val KEY_PENDING_CHILD = "pendingPinRecoveryChild"
        private const val KEY_PENDING_NAME = "pendingPinRecoveryName"
        private const val KEY_PENDING_RECEIVED = "pendingPinRecoveryReceived"

        fun intent(context: Context) = Intent(context, InboxActivity::class.java)
    }
}
