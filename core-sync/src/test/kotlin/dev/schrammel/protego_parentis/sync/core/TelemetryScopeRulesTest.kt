package dev.schrammel.protego_parentis.sync.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #415: telemetry scopes each child to telemetry/<its own id>/ while keeping legacy paths for older builds. */
class TelemetryScopeRulesTest {

    private val childA = DeviceId("CHILD_A")
    private val childB = DeviceId("CHILD_B")

    @Test
    fun `a child may write its own scoped subtree but never another childs`() {
        assertTrue(ReplicationRules.mayWrite(SyncRole.CHILD, "telemetry/CHILD_A/used", childA))
        assertTrue(ReplicationRules.mayWrite(SyncRole.CHILD, "telemetry/CHILD_A/apps/YouTube/m", childA))
        assertTrue(ReplicationRules.mayWrite(SyncRole.CHILD, "telemetry/CHILD_A/locate/result", childA))

        assertFalse(ReplicationRules.mayWrite(SyncRole.CHILD, "telemetry/CHILD_B/used", childA))
        assertFalse(ReplicationRules.mayWrite(SyncRole.CHILD, "telemetry/CHILD_B/apps/YouTube/m", childA))
        assertFalse("bare owner path with no field is refused", ReplicationRules.mayWrite(SyncRole.CHILD, "telemetry/CHILD_A", childA))

        val crossOp = StateOp("telemetry/CHILD_B/used", "999", 1, childA.value)
        assertFalse(ReplicationRules.accepts(SyncRole.CHILD, crossOp, childA))
        assertFalse("parents still may not write telemetry", ReplicationRules.mayWrite(SyncRole.PARENT, "telemetry/CHILD_A/used", DeviceId("P1")))
    }

    @Test
    fun `legacy flat telemetry paths still work for children on older builds`() {
        for (path in listOf(
            "telemetry/used", "telemetry/allowed", "telemetry/remaining", "telemetry/bonus",
            "telemetry/level", "telemetry/battery", "telemetry/charging", "telemetry/place",
            "telemetry/apps/YouTube/m", "telemetry/locate/result", "telemetry/locate/at",
            "telemetry/x",
        )) {
            assertTrue(path, ReplicationRules.mayWrite(SyncRole.CHILD, path, childA))
            assertFalse(path, ReplicationRules.mayWrite(SyncRole.PARENT, path, DeviceId("P1")))
        }
    }
}
