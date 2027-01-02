package dev.schrammel.protego_parentis.sync

import android.content.Context
import androidx.core.content.edit
import android.app.NotificationManager
import dev.schrammel.protego_parentis.audit.Audit
import dev.schrammel.protego_parentis.enforcement.RequestNotifier
import dev.schrammel.protego_parentis.model.AuditAction
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.FamilyToken
import dev.schrammel.protego_parentis.sync.core.Fingerprints
import dev.schrammel.protego_parentis.sync.core.SyncMessage
import dev.schrammel.protego_parentis.sync.core.SyncMessageType
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.TransportKind
import dev.schrammel.protego_parentis.sync.core.Vouch
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_REVOKED_ID
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_TARGET_LABEL
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_VOUCHED_ID
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_VOUCHED_KEY
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_VOUCHED_ROLE
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * Device trust is the one message family both sides dispatch identically, and
 * its handlers decide who is in the family at all — so the roster effects and
 * the family-ending asymmetry are pinned at handler level here (#281). The
 * sender-role admission around them is [dev.schrammel.protego_parentis.sync.core.Enrolment]'s,
 * covered by `RosterRulesTest` and `SyncReceiverTest`.
 */
@RunWith(RobolectricTestRunner::class)
class DeviceTrustHandlerTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        LocalDeviceId.useInTests("receiving-device")
    }

    @After
    fun tearDown() {
        LocalDeviceId.useInTests(null)
    }

    private fun handler() = DeviceTrustHandler(
        context,
        RosterStore(context),
        RoleStore(context),
        SyncConfigStore(context),
        SyncPublisher(context),
        RequestNotifier(context),
    )

    private fun keyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private fun vouchMessage(device: KeyPair, name: String = "Dad's phone") = SyncMessage(
        id = "m-${UUID.randomUUID()}",
        type = SyncMessageType.DEVICE_VOUCHED,
        sender = "parent-phone",
        sentAt = Instant.now(),
        fields = mapOf(
            FIELD_VOUCHED_ID to Fingerprints.of(device.public.encoded).value,
            FIELD_VOUCHED_ROLE to SyncRole.PARENT.name,
            FIELD_VOUCHED_KEY to Fingerprints.encodeKey(device.public.encoded),
            FIELD_TARGET_LABEL to name,
        ),
    )

    private fun revokeMessage(revokedId: String) = SyncMessage(
        id = "m-${UUID.randomUUID()}",
        type = SyncMessageType.DEVICE_REVOKED,
        sender = "parent-phone",
        sentAt = Instant.now(),
        fields = mapOf(FIELD_REVOKED_ID to revokedId),
    )

    private fun disbandMessage() = SyncMessage(
        id = "m-${UUID.randomUUID()}",
        type = SyncMessageType.FAMILY_DISBANDED,
        sender = "parent-phone",
        sentAt = Instant.now(),
    )

    private fun enrol(id: String, role: SyncRole, name: String) {
        RosterStore(context).enrol(
            Vouch(id = DeviceId(id), name = name, role = role, publicKey = "stored-key"),
            Instant.now(),
        )
    }

    private fun connectFamily() {
        // Seed topic directly: join under Robolectric cannot seal so refuses to commit.
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit {
            putBoolean(SyncConfigStore.KEY_ENABLED, true)
            putString(SyncConfigStore.KEY_TRANSPORT, TransportKind.NTFY.name)
            putString(SyncConfigStore.KEY_SERVER, "https://ntfy.example.org")
            putString(SyncConfigStore.KEY_TOPIC, "trust-topic")
        }
    }

    private fun notificationCount(): Int = shadowOf(
        checkNotNull(context.getSystemService(NotificationManager::class.java)),
    ).allNotifications.size

    @Test
    fun `a vouch for a new parent device enrolls it and says so`() {
        RoleStore(context).choose(DeviceRole.CHILD)
        val newDevice = keyPair()

        val applied = handler().applyVouch(vouchMessage(newDevice))

        assertTrue(applied)
        assertTrue(
            RosterStore(context).devices.any { it.id == Fingerprints.of(newDevice.public.encoded) },
        )
        assertEquals("the enrolment must be obvious even with no screen open", 1, notificationCount())
    }

    @Test
    fun `a second vouch for a device already on the roster changes nothing`() {
        RoleStore(context).choose(DeviceRole.CHILD)
        val newDevice = keyPair()
        enrol(Fingerprints.of(newDevice.public.encoded).value, SyncRole.PARENT, "Already there")

        val applied = handler().applyVouch(vouchMessage(newDevice, name = "Again"))

        assertFalse(applied)
        assertEquals(
            1,
            RosterStore(context).devices.count { it.id == Fingerprints.of(newDevice.public.encoded) },
        )
    }

    @Test
    fun `a revoke removes an enrolled parent from the roster`() {
        RoleStore(context).choose(DeviceRole.PARENT)
        enrol("grandmas-phone", SyncRole.PARENT, "Grandma's phone")

        val applied = handler().applyRevoke(revokeMessage("grandmas-phone"))

        assertTrue(applied)
        assertTrue(RosterStore(context).devices.none { it.id.value == "grandmas-phone" })
        assertEquals(1, notificationCount())
    }

    @Test
    fun `a revoke naming a child device is refused, on every phone`() {
        RoleStore(context).choose(DeviceRole.PARENT)
        enrol("the-managed-phone", SyncRole.CHILD, "The managed phone")

        val applied = handler().applyRevoke(revokeMessage("the-managed-phone"))

        assertFalse(applied)
        assertTrue(
            "un-enrolling the managed phone is never something a message may cause",
            RosterStore(context).devices.any { it.id.value == "the-managed-phone" },
        )
    }

    @Test
    fun `the managed phone refuses a revoke naming itself`() {
        RoleStore(context).choose(DeviceRole.CHILD)
        connectFamily()

        val applied = handler().applyRevoke(revokeMessage("receiving-device"))

        assertFalse(applied)
        assertEquals(
            "a forged self-revoke must not disconnect the child's phone",
            "trust-topic",
            SyncConfigStore(context).load().topic,
        )
    }

    @Test
    fun `disbanding ends the family on a parent's phone`() {
        RoleStore(context).choose(DeviceRole.PARENT)
        connectFamily()

        val applied = handler().applyDisband(disbandMessage())

        assertTrue(applied)
        assertEquals(
            "the parent's phone leaves outright, the same as tapping leave",
            "",
            SyncConfigStore(context).load().topic,
        )
        Audit.awaitIdle()
        assertTrue(Audit.entries(context).any { it.action == AuditAction.FAMILY_DISBANDED })
        assertEquals(1, notificationCount())
    }

    @Test
    fun `disbanding leaves the child's membership alone`() {
        RoleStore(context).choose(DeviceRole.CHILD)
        connectFamily()

        val applied = handler().applyDisband(disbandMessage())

        assertTrue(applied)
        assertEquals(
            "ending it for real stays a local, PIN-gated action on the child's phone",
            "trust-topic",
            SyncConfigStore(context).load().topic,
        )
        assertEquals("the child is told, even though nothing is wiped", 1, notificationCount())
    }
}
