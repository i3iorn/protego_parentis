package dev.schrammel.protego_parentis.ui

import android.content.Context
import android.content.DialogInterface
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.audit.Audit
import dev.schrammel.protego_parentis.model.AuditAction
import dev.schrammel.protego_parentis.model.RequestState
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.ParentSession
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.InboxStore
import dev.schrammel.protego_parentis.sync.IncomingRequest
import dev.schrammel.protego_parentis.sync.ReplicatedStateStore
import dev.schrammel.protego_parentis.sync.RequestReplication
import dev.schrammel.protego_parentis.sync.SyncGraph
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.time.Instant

/** #416: refused/already-settled/expired Inbox decisions never report approval or write success audit, and open Inbox refreshes. */
@RunWith(RobolectricTestRunner::class)
class InboxSettleTruthTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        Background.useDirectDispatcherForTests()
        ReplicatedStateStore(context).forgetAll()
        Audit.awaitIdle()
        RoleStore(context).choose(DeviceRole.PARENT)
        LocalDeviceId.useInTests("PARENT1")
        ParentSession.unlock()
    }

    @After
    fun tearDown() {
        Audit.awaitIdle()
        ReplicatedStateStore(context).forgetAll()
        Background.restoreDispatcherForTests()
        LocalDeviceId.useInTests(null)
        ParentSession.lock()
        RoleStore(context).choose(DeviceRole.CHILD)
    }

    private fun raiseChildRequest(expiresInSeconds: Long = 600): String {
        LocalDeviceId.useInTests("CHILD1")
        RoleStore(context).choose(DeviceRole.CHILD)
        val id = RequestReplication(context).raise(
            minutes = 15,
            reason = "Game",
            target = "",
            targetLabel = "Game",
            expiresAt = Instant.now().plusSeconds(expiresInSeconds),
        )
        LocalDeviceId.useInTests("PARENT1")
        RoleStore(context).choose(DeviceRole.PARENT)
        return requireNotNull(id)
    }

    private fun approvedAuditCount(): Int {
        Audit.awaitIdle()
        return Audit.entries(context).count { it.action == AuditAction.REQUEST_APPROVED }
    }

    private fun texts(root: View): List<String> {
        val out = mutableListOf<String>()
        fun walk(v: View) {
            if (v is TextView) out += v.text.toString()
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return out
    }

    private fun latestAlertDialog(): AlertDialog? = ShadowDialog.getLatestDialog() as? AlertDialog

    @Test
    fun `second settle of an already-approved request returns false and writes no extra audit`() {
        val id = raiseChildRequest()
        val activity = Robolectric.buildActivity(InboxActivity::class.java, InboxActivity.intent(context)).setup().get()
        val inbox = InboxStore(context)
        val sync = SyncGraph.get(context)

        val req = inbox.all().single { it.id == id }
        val before = approvedAuditCount()
        assertTrue(with(activity) { settleRequest(inbox, sync, req, RequestState.APPROVED, null) })
        assertEquals(before + 1, approvedAuditCount())

        val afterFirst = inbox.all().single { it.id == id }
        assertFalse(with(activity) { settleRequest(inbox, sync, afterFirst, RequestState.APPROVED, null) })
        assertEquals("refused second settle must not write another REQUEST_APPROVED audit entry", before + 1, approvedAuditCount())
    }

    @Test
    fun `lapsed request cannot be settled as approved`() {
        val id = raiseChildRequest(expiresInSeconds = 10)
        val inbox = InboxStore(context)
        val future = Instant.now().plusSeconds(60)
        assertFalse(inbox.settle(id, RequestState.APPROVED, null, "PARENT1", now = future))
        assertEquals(RequestState.EXPIRED, inbox.all(now = future).single { it.id == id }.state)
    }

    @Test
    fun `Inbox decideParent on already-answered request shows refusal banner and records no approval audit`() {
        val id = raiseChildRequest()
        val inbox = InboxStore(context)
        assertTrue(inbox.settle(id, RequestState.APPROVED, "first", "PARENT2"))

        val activity = Robolectric.buildActivity(InboxActivity::class.java, InboxActivity.intent(context)).setup().get()
        shadowOf(Looper.getMainLooper()).idle()

        val incoming = inbox.all().first { it.id == id }
        val before = approvedAuditCount()

        val m = InboxActivity::class.java.getDeclaredMethod(
            "decideParent",
            IncomingRequest::class.java,
            RequestState::class.java,
        )
        m.isAccessible = true
        m.invoke(activity, incoming.copy(state = RequestState.PENDING, decidedAt = null, decisionNote = null), RequestState.APPROVED)

        val dialog = requireNotNull(latestAlertDialog()?.takeIf { it.isShowing })
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("refused Inbox approval must not write REQUEST_APPROVED audit", before, approvedAuditCount())
        val allTexts = texts(activity.window.decorView)
        assertTrue("refusal banner shown instead of 'Approved': $allTexts",
            context.getString(R.string.inbox_already_answered) in allTexts)
        assertFalse(context.getString(R.string.inbox_answered_approved) in allTexts)
    }

    @Test
    fun `open Inbox refreshes when an external decision settles a visible request`() {
        raiseChildRequest()
        val activity = Robolectric.buildActivity(InboxActivity::class.java, InboxActivity.intent(context)).setup().get()
        shadowOf(Looper.getMainLooper()).idle()

        val buttonsInitially = mutableListOf<android.widget.Button>()
        fun findB(v: View) {
            if (v is android.widget.Button) buttonsInitially += v
            if (v is ViewGroup) for (i in 0 until v.childCount) findB(v.getChildAt(i))
        }
        findB(activity.window.decorView)
        assertTrue(buttonsInitially.any { it.text.toString() == context.getString(R.string.inbox_approve) })

        val inbox = InboxStore(context)
        val target = inbox.all().single()
        assertTrue(inbox.settle(target.id, RequestState.APPROVED, null, "OTHER_PARENT"))

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2500))

        val buttonsAfter = mutableListOf<android.widget.Button>()
        fun findB2(v: View) {
            if (v is android.widget.Button) buttonsAfter += v
            if (v is ViewGroup) for (i in 0 until v.childCount) findB2(v.getChildAt(i))
        }
        findB2(activity.window.decorView)
        assertFalse("open Inbox must drop the answered card's buttons without reopening", buttonsAfter.any { it.text.toString() == context.getString(R.string.inbox_approve) })
        assertTrue(context.getString(R.string.requests_state_approved) in texts(activity.window.decorView))
    }
}
