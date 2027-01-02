package dev.schrammel.protego_parentis.sync

import android.content.Context
import dev.schrammel.protego_parentis.model.Condition
import dev.schrammel.protego_parentis.model.ContextRule
import dev.schrammel.protego_parentis.model.PlaceId
import dev.schrammel.protego_parentis.model.PlaceRef
import dev.schrammel.protego_parentis.model.RuleEffect
import dev.schrammel.protego_parentis.model.RuleTarget
import dev.schrammel.protego_parentis.rules.ContextRuleStore
import dev.schrammel.protego_parentis.rules.ScheduleStore
import dev.schrammel.protego_parentis.rules.StoredSchedule
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.model.AutoApproval
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.StateCodec
import dev.schrammel.protego_parentis.sync.core.StateEntry
import dev.schrammel.protego_parentis.sync.core.StateMerge
import dev.schrammel.protego_parentis.sync.core.StateOp
import dev.schrammel.protego_parentis.sync.core.SyncRole
import java.time.Instant
import kotlin.time.Duration.Companion.minutes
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

/**
 * Pins #473: write -> delete -> write again with the SAME deterministic id clears
 * the `deleted` register and converges across replicas (also after wire codec
 * round-trip and out-of-order delivery).
 */
@RunWith(RobolectricTestRunner::class)
class DeletedMarkerClearTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val childId = DeviceId("THISPHONE")

    @Before
    fun setUp() {
        FamilyData.forget(context)
        ContextRuleStore(context).let {
            it.rules = emptyList()
        }
        ScheduleStore(context).schedules = emptyList()
        RoleStore(context).choose(DeviceRole.PARENT)
        LocalDeviceId.useInTests("parent-editing-phone")
    }

    @After
    fun tearDown() {
        FamilyData.forget(context)
        LocalDeviceId.useInTests(null)
        RoleStore(context).choose(DeviceRole.CHILD)
    }

    private fun convergedRemoteMap(ops: List<StateOp>, shuffleSeed: Long = 7L): Map<String, StateEntry> {
        // Wire encode/decode round-trip, then apply out of order to a clean replica map.
        val wireOps = StateCodec.decodeOps(StateCodec.encodeOps(ops))
        val shuffled = wireOps.shuffled(java.util.Random(shuffleSeed))
        return StateMerge.apply(emptyMap<String, StateEntry>(), shuffled)
    }

    private fun rule(id: String) = ContextRule(
        id = id,
        name = "Daily limit",
        enabled = true,
        condition = Condition.Always,
        effect = RuleEffect.Block(),
        target = RuleTarget.Everything,
    )

    @Test
    fun `context rule with deterministic daily-limit id can be re-created after deletion and converges`() {
        val cr = ContextRuleReplication(context)
        val ruleId = dev.schrammel.protego_parentis.rules.LocalPolicyStore.MIGRATED_DAILY_LIMIT_ID
        val allOps = mutableListOf<StateOp>()
        val r = rule(ruleId)

        allOps += cr.writeContextRules(listOf(r), childId)
        assertEquals(1, cr.readContextRules(childId).size)

        allOps += cr.writeContextRules(emptyList(), childId)
        assertTrue(cr.readContextRules(childId).isEmpty())
        val deletedPath = "policy/THISPHONE/contextRules/$ruleId/deleted"
        assertNotNull(ReplicatedStateStore(context).value(deletedPath))

        allOps += cr.writeContextRules(listOf(r), childId)
        assertEquals("re-created rule must be readable again", listOf(ruleId), cr.readContextRules(childId).map { it.id })
        assertNull(ReplicatedStateStore(context).value(deletedPath))

        val remote = convergedRemoteMap(allOps)
        assertEquals(ReplicatedStateStore(context).entries, remote)
    }

    @Test
    fun `bedtime schedule with deterministic id can be re-created after deletion`() {
        val sr = ScheduleReplication(context)
        val scheduleId = ScheduleStore.BEDTIME_ID
        val s = StoredSchedule(
            id = scheduleId,
            name = "Bedtime",
            days = setOf(1, 2, 3, 4, 5),
            startMinuteOfDay = 21 * 60,
            endMinuteOfDay = 7 * 60,
            packages = setOf("com.example.app"),
        )
        val allOps = mutableListOf<StateOp>()

        allOps += sr.writeSchedules(listOf(s), childId)
        allOps += sr.writeSchedules(emptyList(), childId)
        assertTrue(sr.readSchedules(childId).isEmpty())
        val deletedPath = "policy/THISPHONE/schedules/$scheduleId/deleted"
        assertNotNull(ReplicatedStateStore(context).value(deletedPath))

        allOps += sr.writeSchedules(listOf(s), childId)
        assertEquals(listOf(scheduleId), sr.readSchedules(childId).map { it.id })
        assertNull(ReplicatedStateStore(context).value(deletedPath))
        assertEquals(ReplicatedStateStore(context).entries, convergedRemoteMap(allOps))
    }

    @Test
    fun `auto-approval rule can be re-created with same id after deletion`() {
        val ar = AutoApprovalReplication(context)
        val ruleId = "auto-standing-bedtime"
        val a = AutoApproval(
            id = ruleId,
            name = "Late homework",
            enabled = true,
            maxAmount = 15.minutes,
            maxPerWindow = 1,
        )
        val allOps = mutableListOf<StateOp>()
        allOps += ar.writeAutoApprovals(listOf(a), childId)
        allOps += ar.writeAutoApprovals(emptyList(), childId)
        assertTrue(ar.readAutoApprovals(childId).isEmpty())

        val deletedPath = "policy/THISPHONE/autoApproval/$ruleId/deleted"
        assertNotNull(ReplicatedStateStore(context).value(deletedPath))

        allOps += ar.writeAutoApprovals(listOf(a), childId)
        assertEquals(listOf(ruleId), ar.readAutoApprovals(childId).map { it.id })
        assertNull(ReplicatedStateStore(context).value(deletedPath))
        assertEquals(ReplicatedStateStore(context).entries, convergedRemoteMap(allOps))
    }

    @Test
    fun `place ref can be re-created with same id after deletion and never resurrects on concurrent order`() {
        val pr = PlaceRefReplication(context)
        val ref = PlaceRef(id = PlaceId("place-home-fixed"), name = "Home", radiusMetres = 150)
        val allOps = mutableListOf<StateOp>()

        allOps += pr.writePlaceRefs(listOf(ref), childId)
        allOps += pr.writePlaceRefs(emptyList(), childId)
        assertTrue(pr.readPlaceRefs(childId).isEmpty())

        allOps += pr.writePlaceRefs(listOf(ref), childId)
        assertEquals(listOf(ref.id.value), pr.readPlaceRefs(childId).map { it.id.value })
        val deletedPath = "policy/THISPHONE/places/${ref.id.value}/deleted"
        assertNull(ReplicatedStateStore(context).value(deletedPath))
        assertEquals(ReplicatedStateStore(context).entries, convergedRemoteMap(allOps))

        // And an already-deleted id NOT re-added is still excluded (untouched writes still skip deleted):
        allOps.clear()
        allOps += pr.writePlaceRefs(emptyList(), childId)
        assertFalse(pr.readPlaceRefs(childId).any { it.id == ref.id })
        assertTrue(pr.readPlaceRefs(childId).isEmpty())
        assertEquals(SyncRole.PARENT, RoleStore(context).roleOrChild.toSyncRole())
    }
}
