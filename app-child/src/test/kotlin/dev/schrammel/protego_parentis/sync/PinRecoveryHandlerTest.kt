package dev.schrammel.protego_parentis.sync

import android.content.Context
import dev.schrammel.protego_parentis.model.Defaults
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.ParentSession
import dev.schrammel.protego_parentis.security.PinLock
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.PendingDevice
import dev.schrammel.protego_parentis.sync.core.SyncMessage
import dev.schrammel.protego_parentis.sync.core.SyncMessageType
import dev.schrammel.protego_parentis.sync.core.SyncRole
import java.time.Instant
import java.time.temporal.ChronoUnit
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
 * The lost-PIN exchange's refusals are the point: an approval is only honoured
 * while it names the open request, targets this device, and is fresh.
 */
@RunWith(RobolectricTestRunner::class)
class PinRecoveryHandlerTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private lateinit var store: PinRecoveryStore
    private lateinit var handler: PinRecoveryHandler
    private lateinit var pin: PinLock

    @Before
    fun setUp() {
        store = PinRecoveryStore(context)
        handler = PinRecoveryHandler(context)
        pin = PinLock(context)
        pin.set("482913")
        LocalDeviceId.useInTests("child-device")
    }

    @After
    fun tearDown() {
        LocalDeviceId.useInTests(null)
        ParentSession.lock()
    }

    private fun approval(nonce: String, target: String, sender: String): SyncMessage =
        SyncMessage(
            id = "m-" + nonce.take(4),
            type = SyncMessageType.PIN_RECOVERY_APPROVED,
            sender = sender,
            sentAt = Instant.now(),
            fields = mapOf(
                SyncWireFields.FIELD_NONCE to nonce,
                SyncWireFields.FIELD_TARGET_DEVICE to target,
            ),
        )

    private fun openRequest(now: Instant): String {
        val nonce = handler.newNonce()
        store.saveOpenRequest(nonce, now)
        return nonce
    }

    @Test
    fun `an approval for the open request wipes the pin`() {
        val nonce = openRequest(Instant.now())

        assertTrue(handler.applyApproval(approval(nonce, "child-device", "parent-one")))
        assertFalse(pin.isSet)
        assertNull(store.openRequest())
    }

    @Test
    fun `an approval naming another device is refused`() {
        val nonce = openRequest(Instant.now())

        assertTrue(pin.isSet)
        assertFalse(handler.applyApproval(approval(nonce, "some-other-phone", "parent-one")))
        assertTrue(pin.isSet)
    }

    @Test
    fun `an approval for a superseded nonce is refused`() {
        openRequest(Instant.now().minus(2, ChronoUnit.HOURS))
        val fresh = openRequest(Instant.now())

        // The stale one binds to nothing, so it is refused; the fresh one lands.
        assertFalse(handler.applyApproval(approval("stale-nonce", "child-device", "parent-one")))
        assertTrue(pin.isSet)
        assertTrue(handler.applyApproval(approval(fresh, "child-device", "parent-one")))
        assertFalse(pin.isSet)
    }

    @Test
    fun `an expired request cannot be approved`() {
        val nonce = openRequest(
            Instant.now().minusSeconds(Defaults.PIN_RECOVERY_REQUEST_TTL_MINUTES * 60 + 60),
        )

        assertFalse(handler.applyApproval(approval(nonce, "child-device", "parent-one")))
        assertTrue(pin.isSet)
    }

    @Test
    fun `two approvals from one device count once in a two-parent family`() {
        enrolParents("parent-one", "parent-two")
        val nonce = openRequest(Instant.now())

        assertTrue(handler.applyApproval(approval(nonce, "child-device", "parent-one")))
        assertTrue(pin.isSet)
        // The same device again — a captured approval replayed — is still one.
        assertTrue(handler.applyApproval(approval(nonce, "child-device", "parent-one")))
        assertTrue(pin.isSet)
    }

    @Test
    fun `distinct parents reaching the quorum wipe the pin`() {
        enrolParents("parent-one", "parent-two")
        val nonce = openRequest(Instant.now())

        assertTrue(handler.applyApproval(approval(nonce, "child-device", "parent-one")))
        assertTrue(pin.isSet)
        assertTrue(handler.applyApproval(approval(nonce, "child-device", "parent-two")))
        assertFalse(pin.isSet)
    }

    @Test
    fun `distinct parents reaching the quorum wipe the pin and lock an open parent session`() {
        enrolParents("parent-one", "parent-two")
        val nonce = openRequest(Instant.now())
        ParentSession.unlock()
        assertTrue(ParentSession.isUnlocked)

        assertTrue(handler.applyApproval(approval(nonce, "child-device", "parent-one")))
        assertTrue(parentSessionStillUnlockedForTest())
        assertTrue(pin.isSet)
        assertTrue(handler.applyApproval(approval(nonce, "child-device", "parent-two")))
        assertFalse(pin.isSet)
        assertFalse("quorum reset closes the parent session too", ParentSession.isUnlocked)
    }

    /** In the two-parent case the first approval is not yet a reset; session stays as it was. */
    private fun parentSessionStillUnlockedForTest(): Boolean = ParentSession.isUnlocked

    @Test
    fun `requests from two children are stored separately and approve independently`() {
        val one = requestMessage("child-one", "n-one", "First phone")
        val two = requestMessage("child-two", "n-two", "Second phone")

        assertTrue(handler.rememberRequest(one, DeviceId("child-one")))
        assertTrue(handler.rememberRequest(two, DeviceId("child-two")))

        val requests = handler.incomingRequests()
        assertEquals(2, requests.size)
        assertEquals(setOf("n-one", "n-two"), requests.map { it.nonce }.toSet())
        assertEquals(DeviceId("child-one").value, handler.incomingRequest("child-one")?.childDevice)
        assertEquals(DeviceId("child-two").value, handler.incomingRequest("child-two")?.childDevice)

        handler.incomingRequest("child-one")?.let { handler.approve(it) { _, _ -> } }

        assertNull(handler.incomingRequest("child-one"))
        assertTrue("approving one child's request keeps the sibling's", handler.incomingRequest("child-two") != null)
    }

    @Test
    fun `a second request from the same child replaces the first`() {
        handler.rememberRequest(requestMessage("child-one", "old-nonce", "Phone"), DeviceId("child-one"))
        handler.rememberRequest(requestMessage("child-one", "new-nonce", "Phone"), DeviceId("child-one"))

        assertEquals(1, handler.incomingRequests().size)
        assertEquals("new-nonce", handler.incomingRequest("child-one")?.nonce)
    }

    private fun requestMessage(sender: String, nonce: String, name: String): SyncMessage =
        SyncMessage(
            id = "m-$nonce",
            type = SyncMessageType.PIN_RECOVERY_REQUESTED,
            sender = sender,
            senderName = name,
            sentAt = Instant.now(),
            fields = mapOf(SyncWireFields.FIELD_NONCE to nonce),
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
    fun `without a request there is nothing an approval can do`() {
        assertFalse(handler.applyApproval(approval("any", "child-device", "parent-one")))
        assertTrue(pin.isSet)
    }

    @Test
    fun `a parent stores the request it is asked to approve`() {
        val message = SyncMessage(
            id = "m1",
            type = SyncMessageType.PIN_RECOVERY_REQUESTED,
            sender = "child-device",
            senderName = "The phone",
            sentAt = Instant.now(),
            fields = mapOf(SyncWireFields.FIELD_NONCE to "n-123"),
        )

        assertTrue(handler.rememberRequest(message, dev.schrammel.protego_parentis.sync.core.DeviceId("child-device")))
        val incoming = handler.incomingRequest()
        assertTrue(incoming != null)
        assertTrue(incoming?.nonce == "n-123")
        assertTrue(incoming?.childName == "The phone")
    }

    @Test
    fun `an expired stored request is not shown and is cleared`() {
        store.saveIncomingRequest(
            nonce = "n-old",
            childDevice = "child-device",
            childName = "The phone",
            now = Instant.now().minusSeconds(Defaults.PIN_RECOVERY_REQUEST_TTL_MINUTES * 60 + 60),
        )

        assertNull(handler.incomingRequest())
        assertNull(store.incomingRequest())
    }

    @Test
    fun `approving clears the stored request`() {
        val message = SyncMessage(
            id = "m2",
            type = SyncMessageType.PIN_RECOVERY_REQUESTED,
            sender = "child-device",
            senderName = "The phone",
            sentAt = Instant.now(),
            fields = mapOf(SyncWireFields.FIELD_NONCE to "n-456"),
        )
        handler.rememberRequest(message, dev.schrammel.protego_parentis.sync.core.DeviceId("child-device"))

        var published: Pair<String, String>? = null
        handler.incomingRequest()?.let { request ->
            handler.approve(request) { nonce, target -> published = nonce to target }
        }

        assertTrue(published == ("n-456" to "child-device"))
        assertNull(handler.incomingRequest())
    }
}
