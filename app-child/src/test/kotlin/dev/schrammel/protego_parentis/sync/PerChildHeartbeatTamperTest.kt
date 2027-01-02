package dev.schrammel.protego_parentis.sync

import android.app.NotificationManager
import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.enforcement.RequestNotifier
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_HISTORY_COUNT
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_HISTORY_HEAD
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_TARGET_LABEL
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_VOUCHED_ID
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_VOUCHED_KEY
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_VOUCHED_ROLE
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.Fingerprints
import dev.schrammel.protego_parentis.sync.core.SyncMessage
import dev.schrammel.protego_parentis.sync.core.SyncMessageType
import dev.schrammel.protego_parentis.sync.core.SyncRole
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
import org.robolectric.Shadows.shadowOf
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.Instant

/**
 * Pins per-child heartbeat storage and tamper-flag behaviour: cross-child
 * chain differences are normal, only a device's own chain rewrite is suspect,
 * and re-approving a device clears its suspect flag (#483).
 */
@RunWith(RobolectricTestRunner::class)
class PerChildHeartbeatTamperTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var store: HeartbeatStore

    @Before
    fun setUp() {
        store = HeartbeatStore(context)
        store.latest = null // clears whole heartbeat file
        RosterStore(context).forgetAll()
        LocalDeviceId.useInTests("parent-local")
    }

    @After
    fun tearDown() {
        LocalDeviceId.useInTests(null)
        store.latest = null
        RosterStore(context).forgetAll()
    }

    private fun heartbeatMessage(
        sender: String,
        sentAt: Instant,
        head: String,
        count: Long,
    ) = SyncMessage(
        id = "hb-${sender}-${sentAt.toEpochMilli()}-$head",
        type = SyncMessageType.HEARTBEAT,
        sender = sender,
        sentAt = sentAt,
        fields = mapOf(
            FIELD_HISTORY_HEAD to head,
            FIELD_HISTORY_COUNT to count.toString(),
        ),
    )

    private fun handler(notifier: RequestNotifier = RequestNotifier(context)) = TelemetryInboundHandler(
        context = context,
        heartbeats = store,
        newApps = NewAppStore(context),
        summaries = DailySummaryStore(context),
        family = FamilyEventStore(context),
        notifier = notifier,
    )

    private fun notificationCount(): Int = shadowOf(
        context.getSystemService(NotificationManager::class.java),
    ).allNotifications.size

    @Test
    fun `two children with different audit counts or heads never trigger cross-child tamper`() {
        val now = Instant.now()
        val h = handler()

        assertTrue(h.rememberHeartbeat(heartbeatMessage("child-A", now, "head-A", 120L)))
        assertTrue(h.rememberHeartbeat(heartbeatMessage("child-B", now.plusSeconds(10), "head-B", 5L)))
        assertTrue(h.rememberHeartbeat(heartbeatMessage("child-B", now.plusSeconds(20), "head-B2", 120L)))

        assertFalse(store.historySuspectFor("child-A"))
        assertFalse(store.historySuspectFor("child-B"))
        assertFalse(store.historySuspect)
        assertEquals(0, notificationCount())
        assertEquals("head-B2", store.latestFor("child-B")?.historyHead)
        assertEquals("head-A", store.latestFor("child-A")?.historyHead)
    }

    @Test
    fun `a genuine same-child history rewrite is sticky per child and cleared on re-approval vouch`() {
        val now = Instant.now()
        val h = handler()
        h.rememberHeartbeat(heartbeatMessage("child-A", now, "head-A", 50L))
        h.rememberHeartbeat(heartbeatMessage("child-B", now.plusSeconds(1), "head-B", 5L))

        // Child A's count drops and child B's head also advances — only child A is rewritten.
        h.rememberHeartbeat(heartbeatMessage("child-B", now.plusSeconds(5), "head-B-next", 6L))
        h.rememberHeartbeat(heartbeatMessage("child-A", now.plusSeconds(10), "different-head", 10L))

        assertTrue("child A tamper flag set", store.historySuspectFor("child-A"))
        assertFalse("child B untouched", store.historySuspectFor("child-B"))
        assertTrue(store.historySuspect)
        assertEquals("one tamper notification", 1, notificationCount())

        // Subsequent heartbeats from A do not clear it and do not spam more alerts.
        h.rememberHeartbeat(heartbeatMessage("child-A", now.plusSeconds(20), "head-later", 20L))
        assertTrue(store.historySuspectFor("child-A"))
        assertEquals(1, notificationCount())

        // A trusted parent's vouch for child A is a fresh approval and clears it.
        val keys = keyPair()
        val childAId = Fingerprints.of(keys.public.encoded).value
        // Use childAId as the device id on heartbeat so it matches vouch id:
        // clear for child-A directly then simulate vouch on that real id.
        store.setHistorySuspectFor(childAId, true)
        val pubKey = Fingerprints.encodeKey(keys.public.encoded)
        val vouchMessage = SyncMessage(
            id = "vouch-1",
            type = SyncMessageType.DEVICE_VOUCHED,
            sender = "another-parent",
            sentAt = Instant.now(),
            fields = mapOf(
                FIELD_VOUCHED_ID to childAId,
                FIELD_VOUCHED_ROLE to SyncRole.PARENT.name,
                FIELD_VOUCHED_KEY to pubKey,
                FIELD_TARGET_LABEL to "Child A",
            ),
        )
        val trustHandler = DeviceTrustHandler(
            context = context,
            roster = RosterStore(context),
            roles = dev.schrammel.protego_parentis.security.RoleStore(context),
            config = SyncConfigStore(context),
            publisher = SyncPublisher(context),
            notifier = RequestNotifier(context),
        )
        assertTrue(trustHandler.applyVouch(vouchMessage))
        assertFalse("re-approval via vouch clears suspect flag", store.historySuspectFor(childAId))

        // Also store-level clear works for local manual approval.
        store.clearHistorySuspect("child-A")
        assertFalse(store.historySuspectFor("child-A"))
        assertFalse(store.historySuspect)
    }

    @Test
    fun `a dropped older heartbeat does not clear the per-child silenceAlerted latch`() {
        val t2 = Instant.now()
        val t1 = t2.minusSeconds(60)
        val h = handler()

        assertTrue(h.rememberHeartbeat(heartbeatMessage("child-A", t2, "h2", 5L)))
        store.setSilenceAlertedFor("child-A", true)
        assertTrue(store.silenceAlertedFor("child-A"))

        // Out-of-order older heartbeat is rejected by recordHeartbeatFor and must
        // not reset silenceAlerted.
        h.rememberHeartbeat(heartbeatMessage("child-A", t1, "h1", 4L))

        assertTrue("latch must stay set on dropped heartbeat", store.silenceAlertedFor("child-A"))
        assertEquals("h2", store.latestFor("child-A")?.historyHead)

        // A newer stored heartbeat DOES re-arm the latch.
        h.rememberHeartbeat(heartbeatMessage("child-A", t2.plusSeconds(60), "h3", 6L))
        assertFalse(store.silenceAlertedFor("child-A"))
    }

    @Test
    fun `stopping and rebooting is tracked per child`() {
        val now = Instant.now()
        store.recordStoppedFor("child-A", now)
        assertTrue(store.stoppedAfterLastHeartbeatFor("child-A"))
        assertFalse(store.stoppedAfterLastHeartbeatFor("child-B"))

        // Child A heartbeats after stopping -> switched back on.
        assertTrue(store.recordHeartbeatFor("child-A", dev.schrammel.protego_parentis.model.Heartbeat(
            sentAt = now.plusSeconds(5),
            policyVersion = 1L,
            batteryPercent = 50,
            managed = true,
            usageAccessGranted = true,
            suspendedCount = 0,
        )))
        assertFalse(store.stoppedAfterLastHeartbeatFor("child-A"))
        assertNull(store.latestFor("child-C"))
        assertEquals(setOf("child-A"), store.childIdsWithHeartbeats())
    }

    private fun keyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()
}
