package dev.schrammel.protego_parentis.sync

import android.content.Context
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.SyncRole as CoreSyncRole
import java.time.Instant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class TelemetryMixedVersionTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        clearAll()
        RoleStore(context).choose(DeviceRole.PARENT)
        LocalDeviceId.useInTests("PARENT_PHONE")
    }

    @After
    fun tearDown() {
        clearAll()
        LocalDeviceId.useInTests(null)
        RoleStore(context).choose(DeviceRole.CHILD)
    }

    private fun clearAll() {
        ReplicatedStateStore(context).forgetAll()
        LegacyTelemetryCache(context).forgetAll()
        DailySummaryStore(context).forget()
        context.getSharedPreferences("daily_summary", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `legacy child L keeps its own used value on every step despite sibling U flat mirror writes`() {
        val telemetry = TelemetryReplication(context)
        val state = ReplicatedStateStore(context)
        val L = DeviceId("L")

        // Step 1: legacy child L writes flat `used = 30` only (origin = L, role = CHILD):
        state.writeAll(mapOf("telemetry/used" to "30"), origin = "L", role = CoreSyncRole.CHILD)
        assertEquals("step 1", 30, telemetry.read(L).usedMinutes)

        // Step 2: updated child U (putBoth writes scoped U + flat mirror origin U) writes different `used = 50`:
        LocalDeviceId.useInTests("U")
        RoleStore(context).choose(DeviceRole.CHILD)
        telemetry.report(usedMinutes = 50)
        RoleStore(context).choose(DeviceRole.PARENT)
        LocalDeviceId.useInTests("PARENT_PHONE")

        val lAfterU50 = telemetry.read(L)
        assertEquals("L must still read 30 after U writes 50 to shared flat register", 30, lAfterU50.usedMinutes)
        assertEquals("U reads its own scoped 50", 50, telemetry.read(DeviceId("U")).usedMinutes)
        assertEquals("L dashboard DailySummary still non-null and shows 30", 30, DailySummaryStore(context).latestFor(L)?.usedMinutes)

        // Step 3: L changes to 30 (already 30) and U reports equal value 30 (putBoth equal-value skip behaviour):
        LocalDeviceId.useInTests("L")
        RoleStore(context).choose(DeviceRole.CHILD)
        state.writeAll(mapOf("telemetry/used" to "30"), origin = "L", role = CoreSyncRole.CHILD)
        LocalDeviceId.useInTests("U")
        telemetry.report(usedMinutes = 30)

        assertEquals("step 3 equal value never nulls L's card", 30, telemetry.read(L).usedMinutes)

        // Step 4: L moves to a new value 25, U reports 40 -> L still reads 25 (not null and not U's 40):
        LocalDeviceId.useInTests("L")
        state.writeAll(mapOf("telemetry/used" to "25"), origin = "L", role = CoreSyncRole.CHILD)
        LocalDeviceId.useInTests("U")
        telemetry.report(usedMinutes = 40)
        assertEquals(25, telemetry.read(L).usedMinutes)
        assertEquals(40, telemetry.read(DeviceId("U")).usedMinutes)
    }

    @Test
    fun `single scoped locate path never disables flat battery fallback and U cleanup never tombstones L flat apps`() {
        val telemetry = TelemetryReplication(context)
        val state = ReplicatedStateStore(context)
        val L = DeviceId("L")
        val U = DeviceId("U")

        // L has legacy flat battery and flat topApps only, plus one scoped locate path (e.g. locate report):
        state.writeAll(
            mapOf(
                "telemetry/battery" to "65",
                "telemetry/apps/Roblox/m" to "40",
                "telemetry/U_placeholder" to null,
            ).filterValues { it != null },
            origin = "L",
            role = CoreSyncRole.CHILD,
        )
        // Add L's flat app explicitly under L origin (above filter kept all non-null):
        state.writeAll(
            mapOf("telemetry/apps/Roblox/m" to "40"),
            origin = "L",
            role = CoreSyncRole.CHILD,
        )
        // One scoped locate key for L:
        state.writeAll(
            mapOf("telemetry/L/locate/result" to "ANSWERED", "telemetry/L/locate/at" to "1700000000"),
            origin = "L",
            role = CoreSyncRole.CHILD,
        )

        assertEquals("battery must still fall back to flat for L despite scoped locate path", 65, telemetry.read(L).batteryPercent)

        // U reports its own topApps (does not include Roblox) -> must NOT tombstone L's flat Roblox entry:
        LocalDeviceId.useInTests("U")
        RoleStore(context).choose(DeviceRole.CHILD)
        telemetry.report(topApps = listOf(AppTime("YouTube", 20)))
        RoleStore(context).choose(DeviceRole.PARENT)
        LocalDeviceId.useInTests("PARENT_PHONE")

        assertEquals("U report must not tombstone L's flat app register", "40", state.value("telemetry/apps/Roblox/m"))
        assertEquals(listOf("Roblox"), telemetry.topApps(L).map { it.label })
        assertEquals(listOf("YouTube"), telemetry.topApps(U).map { it.label })
    }

    @Test
    fun `lastHeardAt for known child never falls back to sibling global KEY_AT`() {
        val summaries = DailySummaryStore(context)
        val now = Instant.ofEpochMilli(Instant.now().toEpochMilli())
        // Sibling U reports just now (updates global KEY_AT and at:U, but not at:L):
        summaries.markHeardForChildren(listOf("U"), now)

        assertNull("lastHeardAt(L) must be null when L has no per-child heard record", summaries.lastHeardAt(DeviceId("L")))
        assertEquals(now, summaries.lastHeardAt(DeviceId("U")))
        assertEquals(now, summaries.lastHeardAt(null)) // unscoped legacy view still reads global KEY_AT

        summaries.markHeardForChildren(listOf("L"), now.minusSeconds(600))
        assertEquals(now.minusSeconds(600), summaries.lastHeardAt(DeviceId("L")))
    }

    @Test
    fun `legacy DAILY_SUMMARY message on parent materialises per authenticated sender into summary store`() {
        // Unauthenticated-role override on parent: role is PARENT, message.sender is L -> stored per L.
        val msg = dev.schrammel.protego_parentis.sync.core.SyncMessage(
            id = "summary-from-L",
            type = dev.schrammel.protego_parentis.sync.core.SyncMessageType.DAILY_SUMMARY,
            sender = "L",
            sentAt = Instant.now(),
            fields = mapOf(
                "allowed" to "120",
                "bonus" to "15",
                "used" to "45",
                "remaining" to "90",
                "level" to "1",
                "app0" to "25:Roblox",
            ),
            senderRole = CoreSyncRole.CHILD,
        )
        val handler = TelemetryInboundHandler(
            context,
            HeartbeatStore(context),
            NewAppStore(context),
            DailySummaryStore(context),
            FamilyEventStore(context),
            dev.schrammel.protego_parentis.enforcement.RequestNotifier(context),
        )
        assertTrue(handler.rememberSummary(msg))
        val summary = DailySummaryStore(context).latestFor(DeviceId("L"))
        assertEquals(45, summary?.usedMinutes)
        assertEquals(listOf("Roblox"), summary?.topApps?.map { it.label })
    }
}
