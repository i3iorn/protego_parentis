package dev.schrammel.protego_parentis.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.model.RequestState
import dev.schrammel.protego_parentis.sync.InboxStore
import dev.schrammel.protego_parentis.sync.IncomingRequest
import dev.schrammel.protego_parentis.sync.PinRecoveryHandler
import dev.schrammel.protego_parentis.sync.PinRecoveryStore
import dev.schrammel.protego_parentis.sync.SyncCoordinator
import dev.schrammel.protego_parentis.sync.SyncGraph
import java.time.Instant

/**
 * Answering requests from a parent's own phone.
 *
 * The counterpart of [RequestInboxActivity], which does the same job while
 * standing on the child's device. They are separate because the two situations
 * are genuinely different: that one holds the grant store and can apply the time
 * itself, this one can only say yes and let the child's phone do the applying.
 *
 * A decision here is published and then recorded locally as settled. If the
 * message never reaches the child the request simply expires unanswered, which is
 * the honest failure: better than a parent believing they granted time that the
 * child never received.
 */
class ParentInboxActivity : ParentRoleActivity() {

    private lateinit var sync: SyncCoordinator
    private lateinit var inbox: InboxStore
    private lateinit var pinRecovery: PinRecoveryHandler
    private lateinit var column: LinearLayout

    /** The recovery request being approved, held until the PIN re-entry returns. */
    private var pendingRecovery: PinRecoveryStore.IncomingRequest? = null

    private val pinVerified = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val request = pendingRecovery
        pendingRecovery = null
        if (result.resultCode != Activity.RESULT_OK || request == null) return@registerForActivityResult
        // The approving parent's own PIN just verified on this phone — that
        // re-entry is the human factor behind the approval being published
        // now (docs/PIN-RECOVERY.md).
        pinRecovery.approve(request) { nonce, target ->
            sync.publishPinRecoveryApproval(nonce, target)
        }
        decisionBanner = Banner(
            getString(R.string.inbox_recovery_approved),
            ok = true,
        )
        render()
    }

    override fun onParentPhoneReady(savedInstanceState: Bundle?) {
        sync = SyncGraph.get(this)
        inbox = InboxStore(this)
        pinRecovery = PinRecoveryHandler(this)

        column = contentColumn()
        showColumn(column)
    }

    override fun onParentPhoneResumed() {
        render()
        sync.pollNow {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) render()
            }
        }
    }

    private fun render() {
        column.removeAllViews()
        column.addView(screenTitle(getString(R.string.inbox_title)))

        decisionBanner?.let { column.addView(infoBanner(it.text, it.ok)) }

        pinRecoveryCard()?.let { column.addView(it) }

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
            TextView(this@ParentInboxActivity).apply {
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
                { decide(request, RequestState.APPROVED) },
                R.string.inbox_deny,
                { decide(request, RequestState.DENIED) },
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
     * Both answers offer a note, for the same reason the child's side does: a
     * denial with a reason is a conversation, a bare no is a wall. The record
     * itself — settle plus audit — is shared with the dashboard's quick cards,
     * so the two surfaces can never drift apart in what they record.
     */
    private fun decide(request: IncomingRequest, state: RequestState) {
        val label = if (state == RequestState.APPROVED) {
            R.string.inbox_approve
        } else {
            R.string.inbox_deny
        }

        decisionDialog(label) { text ->
            val note = text.trim().takeIf(String::isNotEmpty)
            settleRequest(inbox, sync, request, state, note = note)
            // Stays on screen until the next render is gone past: the answer
            // was acted on, and the words say where it went (P5.12).
            decisionBanner = Banner(
                if (state == RequestState.APPROVED) {
                    getString(R.string.inbox_answered_approved)
                } else {
                    getString(R.string.inbox_answered_denied)
                },
                ok = state == RequestState.APPROVED,
            )
            render()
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
    private fun pinRecoveryCard(): LinearLayout? {
        val request = pinRecovery.incomingRequest() ?: return null
        val name = request.childName.ifBlank {
            request.childDevice.take(DEVICE_ID_FALLBACK_LENGTH)
        }

        return card {
            addView(
                TextView(this@ParentInboxActivity).apply {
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
                        pinVerified.launch(PinActivity.intent(this@ParentInboxActivity))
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

        fun intent(context: Context) = Intent(context, ParentInboxActivity::class.java)
    }
}
