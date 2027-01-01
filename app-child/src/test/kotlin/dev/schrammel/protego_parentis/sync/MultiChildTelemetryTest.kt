package dev.schrammel.protego_parentis.sync

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.ParentSession
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.StateOp
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.Vouch
import dev.schrammel.protego_parentis.ui.ParentHomeActivity
import dev.schrammel.protego_parentis.ui.formatLimit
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
import java.time.Instant

/** #415: two children's telemetry never overwrites each other, and Today card follows selected child. */
@RunWith(RobolectricTestRunner::class)
class MultiChildTelemetryTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        RoleStore(context).choose(DeviceRole.CHILD)
        LocalDeviceId.useInTests("CHILD_A")
        context.getSharedPreferences("daily_summary", Context.MODE_PRIVATE).edit().clear().commit()
        ReplicatedStateStore(context).forgetAll()
    }

    @After
    fun tearDown() {
        ReplicatedStateStore(context).forgetAll()
        context.getSharedPreferences("daily_summary", Context.MODE_PRIVATE).edit().clear().commit()
        RosterStore(context).forgetAll()
        LocalDeviceId.useInTests(null)
        ParentSession.lock()
        RoleStore(context).choose(DeviceRole.CHILD)
    }

    @Test
    fun `two children writing telemetry keep independent scoped values and top apps`() {
        val telemetry = TelemetryReplication(context)
        val now = Instant.now()

        LocalDeviceId.useInTests("CHILD_A")
        telemetry.report(usedMinutes = 90, allowedMinutes = 120, batteryPercent = 80, place = "Home",
            topApps = listOf(AppTime("YouTube", 60)))
        telemetry.reportLocate(LocateOutcome.ANSWERED, now)

        LocalDeviceId.useInTests("CHILD_B")
        telemetry.report(usedMinutes = 20, allowedMinutes = 100, batteryPercent = 40, place = "School",
            topApps = listOf(AppTime("TikTok", 15)))
        telemetry.reportLocate(LocateOutcome.UNAVAILABLE, now)

        val a = telemetry.read(DeviceId("CHILD_A"))
        assertEquals(90, a.usedMinutes)
        assertEquals(80, a.batteryPercent)
        assertEquals("Home", a.place)
        assertEquals(listOf("YouTube"), telemetry.topApps(DeviceId("CHILD_A")).map { it.label })
        assertEquals(LocateOutcome.ANSWERED, telemetry.lastLocate(DeviceId("CHILD_A"))?.first)

        val b = telemetry.read(DeviceId("CHILD_B"))
        assertEquals(20, b.usedMinutes)
        assertEquals(40, b.batteryPercent)
        assertEquals("School", b.place)
        assertEquals(listOf("TikTok"), telemetry.topApps(DeviceId("CHILD_B")).map { it.label })
        assertEquals(LocateOutcome.UNAVAILABLE, telemetry.lastLocate(DeviceId("CHILD_B"))?.first)
    }

    @Test
    fun `legacy flat telemetry only falls back to a reader when its winning entry was written by that child`() {
        val telemetry = TelemetryReplication(context)
        // Scoped child A.
        LocalDeviceId.useInTests("CHILD_A")
        telemetry.report(usedMinutes = 90)

        // Old child OLD1 writing legacy-only paths straight into state store.
        ReplicatedStateStore(context).writeAll(
            mapOf("telemetry/used" to "45", "telemetry/allowed" to "100"),
            origin = "OLD1",
            role = SyncRole.CHILD,
        )

        assertEquals(90, telemetry.read(DeviceId("CHILD_A")).usedMinutes)
        assertEquals(45, telemetry.read(DeviceId("OLD1")).usedMinutes)
        // A third child that never reported gets nothing rather than OLD1's 45.
        assertEquals(null, telemetry.read(DeviceId("CHILD_B")).usedMinutes)
    }

    private fun findChip(root: View, label: String): Button? {
        if (root is Button && root.text.toString() == label) return root
        if (root is ViewGroup) for (i in 0 until root.childCount) findChip(root.getChildAt(i), label)?.let { return it }
        return null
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

    @Test
    fun `ParentHomeActivity Today card follows the selected child chip`() {
        RoleStore(context).choose(DeviceRole.PARENT)
        LocalDeviceId.useInTests("PARENT1")
        RosterStore(context).enrol(Vouch(DeviceId("CHILD_A"), "Alice", SyncRole.CHILD, "k1"))
        RosterStore(context).enrol(Vouch(DeviceId("CHILD_B"), "Bob", SyncRole.CHILD, "k2"))

        val ops = listOf(
            StateOp("telemetry/CHILD_A/used", "80", 1, "CHILD_A"),
            StateOp("telemetry/CHILD_A/allowed", "120", 1, "CHILD_A"),
            StateOp("telemetry/CHILD_A/remaining", "40", 1, "CHILD_A"),
            StateOp("telemetry/CHILD_B/used", "15", 1, "CHILD_B"),
            StateOp("telemetry/CHILD_B/allowed", "120", 1, "CHILD_B"),
            StateOp("telemetry/CHILD_B/remaining", "105", 1, "CHILD_B"),
        )
        ReplicatedStateStore(context).receive(ops)
        DailySummaryStore(context).markHeardForChildren(listOf("CHILD_A", "CHILD_B"), Instant.now())

        val home = Robolectric.buildActivity(ParentHomeActivity::class.java).setup().get()
        val initial = texts(home.window.decorView)
        assertTrue("Alice (first child) figures shown initially", initial.contains(context.formatLimit(80)))
        assertFalse(initial.contains(context.formatLimit(15)))

        findChip(home.window.decorView, "Bob")!!.performClick()
        val afterBob = texts(home.window.decorView)
        assertTrue("Bob's figures shown after tapping Bob chip", afterBob.contains(context.formatLimit(15)))
        assertFalse("Alice's figures replaced", afterBob.contains(context.formatLimit(80)))
    }
}
