package dev.schrammel.protego_parentis.sync

import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.Fingerprints
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.Vouch
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.Instant

/**
 * Pins that pushing local roster state never tombstones self or unpushed child
 * entries and never churns with another parent's roster (#462).
 */
@RunWith(RobolectricTestRunner::class)
class RosterPushTombstoneTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val now = Instant.now()

    private val parent1Keys = keyPair()
    private val parent2Keys = keyPair()
    private val childKeys = keyPair()

    @Before
    fun setUp() {
        RoleStore(context).choose(DeviceRole.PARENT)
        LocalDeviceId.useInTests("local-parent-default")
        resetLocal()
    }

    @After
    fun tearDown() {
        LocalDeviceId.useInTests(null)
        resetLocal()
    }

    private fun resetLocal() {
        RosterStore(context).forgetAll()
        ReplicatedStateStore(context).forgetAll()
        context.getSharedPreferences("heartbeat", Context.MODE_PRIVATE).edit { clear() }
    }

    private fun keyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private fun vouch(keys: KeyPair, role: SyncRole, name: String) = Vouch(
        id = Fingerprints.of(keys.public.encoded),
        name = name,
        role = role,
        publicKey = Fingerprints.encodeKey(keys.public.encoded),
    )

    @Test
    fun `a parent push never tombstones or writes self even after another parent pushed self`() {
        val v1 = vouch(parent1Keys, SyncRole.PARENT, "Parent One")
        val v2 = vouch(parent2Keys, SyncRole.PARENT, "Parent Two")

        // P2 holds P1 in its local roster and pushes replica rows for P1.
        LocalDeviceId.useInTests(v2.id.value)
        RosterStore(context).enrol(v1, now)
        val opsFromP2 = RosterReplication(context).push()
        assertTrue(opsFromP2.any { it.path == "roster/${v1.id.value}/key" && it.value == v1.publicKey })

        // Now run on P1's phone, which has P2 in its local roster and NOT itself.
        resetLocal()
        LocalDeviceId.useInTests(v1.id.value)
        RosterStore(context).enrol(v2, now)
        ReplicatedStateStore(context).receive(opsFromP2)
        RosterReplication(context).pullIntoRoster()

        val opsFromP1 = RosterReplication(context).push()
        val selfTombstones = opsFromP1.filter {
            it.path.startsWith("roster/${v1.id.value}/") && it.value == null
        }
        assertTrue("P1 must never emit tombstones for self: $selfTombstones", selfTombstones.isEmpty())
        assertTrue(
            "P1 must never overwrite shared roster/<P1> fields either",
            opsFromP1.none { it.path.startsWith("roster/${v1.id.value}/") },
        )
        assertTrue("P1 still pushes its vouch for P2", opsFromP1.any { it.path == "roster/${v2.id.value}/key" })

        // Feed P1's ops back into a replica holding P2's rows and pull: P2's copy still trusts P1.
        resetLocal()
        LocalDeviceId.useInTests(v2.id.value)
        RosterStore(context).enrol(v1, now)
        ReplicatedStateStore(context).receive(opsFromP2)
        ReplicatedStateStore(context).receive(opsFromP1)
        RosterReplication(context).pullIntoRoster()

        assertTrue("P2 still trusts P1 after full exchange", RosterStore(context).devices.any { it.id == v1.id })
        assertFalse("P1 not duplicated or re-noticed", RosterStore(context).pending.any { it.id == v1.id })
    }

    @Test
    fun `push emits no child roster rows and never tombstones a child another parent approved`() {
        val vChild = vouch(childKeys, SyncRole.CHILD, "Child phone")
        RosterStore(context).enrol(vChild, now)
        // Seed replica with child roster paths a different parent might have left.
        ReplicatedStateStore(context).writeAll(
            mapOf(
                "roster/${vChild.id.value}/name" to vChild.name,
                "roster/${vChild.id.value}/role" to "CHILD",
                "roster/${vChild.id.value}/key" to vChild.publicKey,
            ),
            origin = "another-parent",
            role = SyncRole.PARENT,
        )

        val ops = RosterReplication(context).push()

        assertTrue("child rows are never pushed to shared replica", ops.none { it.path.startsWith("roster/${vChild.id.value}/") })
        assertTrue(
            "child rows left by another parent are not tombstoned on absence",
            ReplicatedStateStore(context).value("roster/${vChild.id.value}/key") == vChild.publicKey,
        )
        // Local roster still holds child untouched by pull.
        RosterReplication(context).pullIntoRoster()
        assertTrue(RosterStore(context).devices.any { it.id == vChild.id })
        assertTrue(RosterStore(context).pending.none { it.id == vChild.id })
    }
}
