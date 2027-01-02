package dev.schrammel.protego_parentis.sync

import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.model.Defaults
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.PinLock
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.PendingDevice
import dev.schrammel.protego_parentis.sync.core.SyncMessage
import dev.schrammel.protego_parentis.sync.core.SyncMessageType
import dev.schrammel.protego_parentis.sync.core.SyncRole
import java.time.Instant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Pins that PIN recovery quorum cannot be reached with leftover approvals from
 * a superseded or expired nonce, or lowered by roster churn mid-request (#481).
 */
@RunWith(RobolectricTestRunner::class)
class PinRecoveryNonceQuorumTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var store: PinRecoveryStore
    private lateinit var handler: PinRecoveryHandler
    private lateinit var pin: PinLock

    @Before
    fun setUp() {
        RosterStore(context).forgetAll()
        context.getSharedPreferences("pin_recovery", Context.MODE_PRIVATE).edit { clear() }
        store = PinRecoveryStore(context)
        handler = PinRecoveryHandler(context)
        pin = PinLock(context)
        pin.set("482913")
        LocalDeviceId.useInTests("child-device")
    }

    @After
    fun tearDown() {
        LocalDeviceId.useInTests(null)
        RosterStore(context).forgetAll()
        context.getSharedPreferences("pin_recovery", Context.MODE_PRIVATE).edit { clear() }
        context.getSharedPreferences("security", Context.MODE_PRIVATE).edit { clear() }
    }

    private fun approval(nonce: String, sender: String) = SyncMessage(
        id = "m-${nonce}-$sender",
        type = SyncMessageType.PIN_RECOVERY_APPROVED,
        sender = sender,
        sentAt = Instant.now(),
        fields = mapOf(
            SyncWireFields.FIELD_NONCE to nonce,
            SyncWireFields.FIELD_TARGET_DEVICE to "child-device",
        ),
    )

    private fun enrolParents(vararg ids: String) {
        val roster = RosterStore(context)
        ids.forEach { id ->
            roster.notice(
                PendingDevice(
                    id = DeviceId(id),
                    name = id,
                    role = SyncRole.PARENT,
                    publicKey = "pk-$id",
                    firstHeardAt = Instant.now(),
                ),
            )
            roster.approve(DeviceId(id), name = id, expectedRole = SyncRole.PARENT)
        }
    }

    @Test
    fun `a vote from a superseded nonce never carries over into a new nonce's quorum`() {
        enrolParents("parent-one", "parent-two")
        val t0 = Instant.now()

        store.saveOpenRequest("nonce-A", t0)
        assertTrue(handler.applyApproval(approval("nonce-A", "parent-one")))
        assertTrue("1 of 2 on nonce-A keeps PIN", pin.isSet)

        // Child raises a fresh nonce (or taps Ask parents again).
        store.saveOpenRequest("nonce-B", t0.plusSeconds(30))

        assertTrue(
            "old vote from P1 on nonce-A must not combine with P2's vote on nonce-B",
            handler.applyApproval(approval("nonce-B", "parent-two")),
        )
        assertTrue("PIN must still be locked after only 1 vote for nonce-B", pin.isSet)

        // Now a second distinct parent approves nonce-B itself: quorum of 2 reached.
        assertTrue(handler.applyApproval(approval("nonce-B", "parent-one")))
        assertFalse(pin.isSet)
        assertNull(store.openRequest())
    }

    @Test
    fun `approvals from another nonce are ignored at the store level too`() {
        val now = Instant.now()
        store.saveOpenRequest("current-nonce", now)
        store.recordApproval("p1", nonce = "current-nonce", now = now)

        val countAfterOtherNonce = store.recordApproval("p2", nonce = "other-nonce", now = now)
        assertEquals(1, countAfterOtherNonce)
    }

    @Test
    fun `an expired open request is cleared on touch along with its approvals`() {
        val past = Instant.now().minusSeconds(Defaults.PIN_RECOVERY_REQUEST_TTL_MINUTES * 60 + 120)
        store.saveOpenRequest("expired-nonce", past)
        store.recordApproval("p1", nonce = "expired-nonce", now = past.plusSeconds(60))

        assertEquals(0, store.recordApproval("p1", nonce = "expired-nonce", now = Instant.now()))
        assertNull(store.openRequest())

        // And an expired open request cannot be approved via the handler either.
        store.saveOpenRequest("expired-2", past)
        assertFalse(handler.applyApproval(approval("expired-2", "p1")))
        assertNull(store.openRequest())
        assertTrue(pin.isSet)
    }

    @Test
    fun `removing a parent mid-request does not lower the quorum snapshotted at creation`() {
        enrolParents("parent-one", "parent-two")
        store.saveOpenRequest("nonce-stable", Instant.now())

        RosterStore(context).revoke(DeviceId("parent-two"))

        assertTrue(handler.applyApproval(approval("nonce-stable", "parent-one")))
        assertTrue(
            "removing parent-two from local roster mid-request must not reduce quorum to 1",
            pin.isSet,
        )
    }

    @Test
    fun `adding a parent mid-request does not raise the quorum snapshotted at creation`() {
        enrolParents("parent-one", "parent-two")
        store.saveOpenRequest("nonce-stable", Instant.now())

        enrolParents("parent-three")

        assertTrue(handler.applyApproval(approval("nonce-stable", "parent-one")))
        assertTrue(handler.applyApproval(approval("nonce-stable", "parent-two")))
        assertFalse("quorum of 2 from creation still resets PIN even after P3 added", pin.isSet)
    }
}
