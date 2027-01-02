package dev.schrammel.protego_parentis.sync

import android.app.NotificationManager
import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_REVOKED_ID
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.Fingerprints
import dev.schrammel.protego_parentis.sync.core.PendingDevice
import dev.schrammel.protego_parentis.sync.core.StateOp
import dev.schrammel.protego_parentis.sync.core.SyncMessage
import dev.schrammel.protego_parentis.sync.core.SyncMessageType
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.Vouch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 * Pins that an explicit parent revocation persists and cannot be undone by
 * stale live replica rows before push or at a higher Lamport from a peer (#463).
 */
@RunWith(RobolectricTestRunner::class)
class RosterRevocationPersistenceTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val now: Instant = Instant.now()

    @Before
    fun setUp() {
        RosterStore(context).forgetAll()
        ReplicatedStateStore(context).forgetAll()
        context.getSharedPreferences("heartbeat", Context.MODE_PRIVATE).edit { clear() }
        LocalDeviceId.useInTests("local-parent-id")
        RoleStore(context).choose(DeviceRole.PARENT)
    }

    @After
    fun tearDown() {
        LocalDeviceId.useInTests(null)
        RosterStore(context).forgetAll()
        ReplicatedStateStore(context).forgetAll()
    }

    private fun keyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private fun vouchFor(keys: KeyPair, role: SyncRole, name: String) = Vouch(
        id = Fingerprints.of(keys.public.encoded),
        name = name,
        role = role,
        publicKey = Fingerprints.encodeKey(keys.public.encoded),
    )

    private fun notificationCount(): Int = shadowOf(
        context.getSystemService(NotificationManager::class.java),
    ).allNotifications.size

    private fun liveRosterOps(vouch: Vouch, baseLamport: Long, origin: String): List<StateOp> {
        val root = "roster/${vouch.id.value}"
        return listOf(
            StateOp("$root/name", vouch.name, baseLamport, origin),
            StateOp("$root/role", vouch.role.name, baseLamport, origin),
            StateOp("$root/key", vouch.publicKey, baseLamport, origin),
        )
    }

    @Test
    fun `local revoke tombstones replica immediately and stale live rows cannot re-enrol`() {
        val p2 = keyPair()
        val vouch2 = vouchFor(p2, SyncRole.PARENT, "Grandma")
        RosterStore(context).enrol(vouch2, now)

        // Seed live roster rows in replica as if another parent already pushed them.
        ReplicatedStateStore(context).writeAll(
            mapOf(
                "roster/${vouch2.id.value}/name" to vouch2.name,
                "roster/${vouch2.id.value}/role" to "PARENT",
                "roster/${vouch2.id.value}/key" to vouch2.publicKey,
            ),
            origin = "other-parent",
            role = SyncRole.PARENT,
        )

        RosterStore(context).revoke(vouch2.id)
        // Replica tombstones queued right after revoke push (as UI now does).
        RosterReplication(context).push()

        val store = RosterStore(context)
        assertFalse(store.devices.any { it.id == vouch2.id })
        assertTrue("revocation recorded in durable ledger", vouch2.id.value in store.revokedParentIds())
        assertNull(ReplicatedStateStore(context).value("roster/${vouch2.id.value}/key"))

        // Simulate a slower peer P3 pushing higher-Lamport live rows for P2 that
        // overwrite tombstones in LWW replica state.
        val higherLamport = 100_000L
        ReplicatedStateStore(context).receive(
            liveRosterOps(vouch2, higherLamport, origin = "peer-p3"),
        )
        assertNotNull("test setup: live replica register won LWW", ReplicatedStateStore(context).value("roster/${vouch2.id.value}/key"))

        val beforeNotifications = notificationCount()
        RosterReplication(context).pullIntoRoster()

        assertFalse(
            "pullIntoRoster must not re-enrol a locally revoked parent from higher-Lamport live rows",
            RosterStore(context).devices.any { it.id == vouch2.id },
        )
        assertEquals("no spurious device-added alert for refused re-enrolment", beforeNotifications, notificationCount())

        // Survives a fresh store instance (persisted across process death).
        assertTrue(vouch2.id.value in RosterStore(context).revokedParentIds())
    }

    @Test
    fun `replica tombstone for a not-locally-held parent also blocks later higher-Lamport live writes`() {
        val p4 = keyPair()
        val vouch4 = vouchFor(p4, SyncRole.PARENT, "Aunt")
        // Tombstones arrive for P4 while this phone never had P4 in local RosterStore.
        ReplicatedStateStore(context).receive(
            listOf(
                StateOp("roster/${vouch4.id.value}/name", null, 10, "peer-p1"),
                StateOp("roster/${vouch4.id.value}/role", null, 10, "peer-p1"),
                StateOp("roster/${vouch4.id.value}/key", null, 10, "peer-p1"),
            ),
        )
        RosterReplication(context).pullIntoRoster()
        assertTrue(vouch4.id.value in RosterStore(context).revokedParentIds())

        // Stale peer pushes live P4 rows at much higher Lamports.
        ReplicatedStateStore(context).receive(
            liveRosterOps(vouch4, 5_000L, origin = "stale-peer"),
        )
        RosterReplication(context).pullIntoRoster()

        assertFalse(RosterStore(context).devices.any { it.id == vouch4.id })
    }

    @Test
    fun `explicit human re-approval lifts the revocation mark`() {
        val p2 = keyPair()
        val vouch2 = vouchFor(p2, SyncRole.PARENT, "Grandma")
        RosterStore(context).enrol(vouch2, now)
        RosterStore(context).revoke(vouch2.id)
        assertTrue(vouch2.id.value in RosterStore(context).revokedParentIds())

        // Human approves from pending.
        RosterStore(context).notice(
            PendingDevice(
                id = vouch2.id,
                name = vouch2.name,
                role = SyncRole.PARENT,
                publicKey = vouch2.publicKey,
                firstHeardAt = Instant.now(),
            ),
        )
        val approved = RosterStore(context).approve(vouch2.id, name = "Grandma")
        assertNotNull(approved)
        assertFalse(vouch2.id.value in RosterStore(context).revokedParentIds())

        // Push + pull cycle keeps P2 trusted on all peers and emits no tombstone for P2.
        RosterReplication(context).push()
        assertEquals(vouch2.publicKey, ReplicatedStateStore(context).value("roster/${vouch2.id.value}/key"))
        RosterReplication(context).pullIntoRoster()
        assertTrue(RosterStore(context).devices.any { it.id == vouch2.id })
    }

    @Test
    fun `applyRevoke from another enrolled parent records ledger and queues replica tombstones`() {
        val p1 = keyPair()
        val p2 = keyPair()
        val vouch1 = vouchFor(p1, SyncRole.PARENT, "Mum")
        val vouch2 = vouchFor(p2, SyncRole.PARENT, "Grandma")
        RosterStore(context).enrol(vouch1, now)
        RosterStore(context).enrol(vouch2, now)

        val handler = DeviceTrustHandler(
            context = context,
            roster = RosterStore(context),
            roles = RoleStore(context),
            config = SyncConfigStore(context),
            publisher = SyncPublisher(context),
            notifier = dev.schrammel.protego_parentis.enforcement.RequestNotifier(context),
        )
        val message = SyncMessage(
            id = "revoke-msg-1",
            type = SyncMessageType.DEVICE_REVOKED,
            sender = vouch1.id.value,
            sentAt = now,
            fields = mapOf(FIELD_REVOKED_ID to vouch2.id.value),
        )

        assertTrue(handler.applyRevoke(message))
        assertTrue(vouch2.id.value in RosterStore(context).revokedParentIds())
        assertNull(ReplicatedStateStore(context).value("roster/${vouch2.id.value}/key"))
        assertTrue(ReplicatedStateStore(context).pending.isNotEmpty())
    }
}
