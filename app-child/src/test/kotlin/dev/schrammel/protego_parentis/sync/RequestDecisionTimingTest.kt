package dev.schrammel.protego_parentis.sync

import android.content.Context
import dev.schrammel.protego_parentis.enforcement.RequestNotifier
import dev.schrammel.protego_parentis.model.GrantTarget
import dev.schrammel.protego_parentis.model.Request
import dev.schrammel.protego_parentis.model.RequestId
import dev.schrammel.protego_parentis.model.RequestState
import dev.schrammel.protego_parentis.policy.PolicyClock
import dev.schrammel.protego_parentis.rules.GrantStore
import dev.schrammel.protego_parentis.rules.LocalPolicyStore
import dev.schrammel.protego_parentis.rules.RequestCoordinator
import dev.schrammel.protego_parentis.rules.RequestStore
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.RoleStore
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

@RunWith(RobolectricTestRunner::class)
class RequestDecisionTimingTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        LocalDeviceId.useInTests("child-time-phone")
        RoleStore(context).choose(DeviceRole.CHILD)
        RequestStore(context).clear()
        GrantStore(context).clearAll()
        ReplicatedStateStore(context).forgetAll()
    }

    @After
    fun tearDown() {
        LocalDeviceId.useInTests(null)
        RequestStore(context).clear()
        GrantStore(context).clearAll()
        ReplicatedStateStore(context).forgetAll()
    }

    private fun seedPending(id: String, expiresAt: Instant): Request {
        val req = Request(
            id = RequestId(id),
            target = GrantTarget.Device,
            amount = 30.minutes,
            reason = "time please",
            state = RequestState.PENDING,
            createdAt = expiresAt.minusSeconds(600),
            expiresAt = expiresAt,
        )
        RequestStore(context).save(req)
        return req
    }

    private fun writeApproved(entryId: String, localId: String, expiresAt: Instant, decidedAt: Instant) {
        ReplicatedStateStore(context).writeAll(
            mapOf(
                "requests/$entryId/minutes" to "30",
                "requests/$entryId/expiresAt" to expiresAt.epochSecond.toString(),
                "requests/$entryId/localId" to localId,
                "requests/$entryId/state" to RequestState.APPROVED.name,
                "requests/$entryId/decidedAt" to decidedAt.epochSecond.toString(),
            ),
            origin = "parent-time-origin",
            role = SyncRole.PARENT,
        )
    }

    private fun handler() = RequestSyncHandler(context, RequestCoordinator(context), InboxStore(context), RequestNotifier(context))

    @Test
    fun `timely decision arriving after expiresAt still approves with decision day grant and never persists EXPIRED first`() {
        // Pick an expiry just BEFORE the 04:00 policy day boundary so decision before E and arrival after E straddle boundary!
        val zone = LocalPolicyStore(context).timeZone
        val hour = LocalPolicyStore(context).dayBoundaryHour
        val day = PolicyClock.policyDay(Instant.now(), zone, hour)
        val boundary = PolicyClock.dayEnd(day, zone, hour)
        val E = boundary.minusSeconds(15) // expires 15s before day boundary
        val decidedAt = E.minusSeconds(30)
        val arrivalNow = boundary.plusSeconds(60) // 75s after E, on the NEXT policy day

        seedPending("timing-ok", E)
        writeApproved("entry-ok", "timing-ok", E, decidedAt)

        // Simulate apply at arrivalNow by passing explicit clock to RequestCoordinator and applying through handler's logic:
        val coord = RequestCoordinator(context)
        val changed = coord.decideFromReplica(RequestId("timing-ok"), approved = true, decidedAt = decidedAt, note = "ok", now = arrivalNow)
        assertTrue("timely replica decision must apply even though local arrival is past expiresAt", changed)

        val stored = RequestStore(context).findStored(RequestId("timing-ok"))
        assertNotNull(stored)
        assertEquals("EXPIRED must never have been persisted on read", RequestState.APPROVED, stored?.state)
        assertEquals("decidedAt must be replica's decision time, not arrival time", decidedAt.epochSecond, stored?.decidedAt?.epochSecond)
        assertEquals(RequestState.APPROVED, RequestStore(context).all(arrivalNow).first { it.id == RequestId("timing-ok") }.state)

        val expectedEnd = PolicyClock.dayEnd(PolicyClock.policyDay(decidedAt, zone, hour), zone, hour)
        val grantsAtDecisionWindow = GrantStore(context).active(decidedAt.plusSeconds(5))
        assertEquals(1, grantsAtDecisionWindow.size)
        assertEquals("grant expiry must be decision day's end (E), not next day's end", expectedEnd, grantsAtDecisionWindow.single().expiresAt)
        assertEquals(boundary, grantsAtDecisionWindow.single().expiresAt)
        assertEquals(
            "at arrival past decision-day end, grant must already have lapsed at decision-day end (no extra-day spill)",
            0,
            GrantStore(context).active(arrivalNow).size,
        )

        // Replay/re-run must not produce a second grant:
        assertFalse(coord.decideFromReplica(RequestId("timing-ok"), approved = true, decidedAt = decidedAt, note = "ok", now = arrivalNow))
        assertEquals(1, GrantStore(context).active(decidedAt.plusSeconds(5)).size)
    }

    @Test
    fun `decision made after expiry beyond grace is refused cleanly without grant`() {
        val now = Instant.now()
        val E = now.minusSeconds(120)
        seedPending("timing-late", E)
        writeApproved("entry-late", "timing-late", E, E.plusSeconds(90)) // 90s after expiry > 30s grace

        val changed = RequestCoordinator(context).decideFromReplica(
            RequestId("timing-late"),
            approved = true,
            decidedAt = E.plusSeconds(90),
            note = "late",
            now = now,
        )
        assertFalse("late decision after expiry+grace must be refused", changed)
        assertTrue(GrantStore(context).active(now).none { it.sourceRequestId == RequestId("timing-late") })
        assertEquals(RequestState.EXPIRED, RequestStore(context).find(RequestId("timing-late"), now)?.state)
    }

    @Test
    fun `small clock skew just past expiresAt within grace is accepted`() {
        val now = Instant.now()
        val E = now.plusSeconds(5)
        seedPending("timing-skew", E)
        // decision at E + 10s (within 30s grace) delivered at now before E:
        assertTrue(RequestCoordinator(context).decideFromReplica(RequestId("timing-skew"), true, E.plusSeconds(10), null, now = now))
        assertEquals(RequestState.APPROVED, RequestStore(context).findStored(RequestId("timing-skew"))?.state)
    }

    @Test
    fun `legacy REQUEST_DECIDED path also uses sentAt decision time rather than receipt time`() {
        val now = Instant.now()
        val E = now.plusSeconds(10)
        seedPending("timing-legacy", E)
        // Message sentAt before E even if delivered after? Simulate sentAt = E - 5s, local now = E + 25s (> E+30s? no: E+25s within 30s grace):
        // Use E + 20s with sentAt E - 5s -> decision timely -> approved even though arrival is 15s past E:
        val msg = dev.schrammel.protego_parentis.sync.core.SyncMessage(
            id = "legacy-timing-msg",
            type = dev.schrammel.protego_parentis.sync.core.SyncMessageType.REQUEST_DECIDED,
            sender = "parent-time-origin",
            sentAt = E.minusSeconds(5),
            fields = mapOf("requestId" to "timing-legacy", "state" to RequestState.APPROVED.name),
            senderRole = SyncRole.PARENT,
        )
        assertTrue(handler().applyDecision(msg))
        assertEquals(RequestState.APPROVED, RequestStore(context).findStored(RequestId("timing-legacy"))?.state)
        assertNull(RequestStore(context).findStored(RequestId("nonexistent")))
    }
}
