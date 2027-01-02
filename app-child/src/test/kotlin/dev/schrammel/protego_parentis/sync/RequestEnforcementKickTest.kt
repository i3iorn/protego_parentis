package dev.schrammel.protego_parentis.sync

import android.content.Context
import dev.schrammel.protego_parentis.AppRegistry
import dev.schrammel.protego_parentis.enforcement.RequestNotifier
import dev.schrammel.protego_parentis.model.GrantTarget
import dev.schrammel.protego_parentis.model.Request
import dev.schrammel.protego_parentis.model.RequestId
import dev.schrammel.protego_parentis.model.RequestState
import dev.schrammel.protego_parentis.rules.GrantStore
import dev.schrammel.protego_parentis.rules.RequestCoordinator
import dev.schrammel.protego_parentis.rules.RequestStore
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_NOTE
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_REQUEST_ID
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_STATE
import dev.schrammel.protego_parentis.sync.core.SyncMessage
import dev.schrammel.protego_parentis.sync.core.SyncMessageType
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.RuleMutationSink
import java.time.Instant
import kotlin.time.Duration.Companion.minutes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class RequestEnforcementKickTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var originalSink: RuleMutationSink
    private val kicks = mutableListOf<Int>()

    @Before
    fun setUp() {
        LocalDeviceId.useInTests("kick-child-id")
        RoleStore(context).choose(DeviceRole.CHILD)
        RequestStore(context).clear()
        GrantStore(context).clearAll()
        ReplicatedStateStore(context).forgetAll()
        originalSink = AppRegistry.ruleMutationSink
        kicks.clear()
        val field = AppRegistry::class.java.getDeclaredField("ruleMutationSink")
        field.isAccessible = true
        field.set(AppRegistry, RuleMutationSink { kicks.add(1) })
    }

    @After
    fun tearDown() {
        val field = AppRegistry::class.java.getDeclaredField("ruleMutationSink")
        field.isAccessible = true
        field.set(AppRegistry, originalSink)
        LocalDeviceId.useInTests(null)
        RequestStore(context).clear()
        GrantStore(context).clearAll()
        ReplicatedStateStore(context).forgetAll()
    }

    private fun seedPending(id: String): Request {
        val now = Instant.now()
        val req = Request(
            id = RequestId(id),
            target = GrantTarget.Device,
            amount = 20.minutes,
            reason = "extra play",
            state = RequestState.PENDING,
            createdAt = now.minusSeconds(60),
            expiresAt = now.plusSeconds(3600),
        )
        RequestStore(context).save(req)
        return req
    }

    private fun writeReplicaDecision(entryId: String, localId: String, state: RequestState) {
        ReplicatedStateStore(context).writeAll(
            mapOf(
                "requests/$entryId/minutes" to "20",
                "requests/$entryId/expiresAt" to (Instant.now().epochSecond + 3600).toString(),
                "requests/$entryId/localId" to localId,
                "requests/$entryId/state" to state.name,
                "requests/$entryId/decidedAt" to Instant.now().epochSecond.toString(),
            ),
            origin = "parent-origin",
            role = SyncRole.PARENT,
        )
    }

    private fun handler(): RequestSyncHandler =
        RequestSyncHandler(context, RequestCoordinator(context), InboxStore(context), RequestNotifier(context))

    @Test
    fun `replica approval kicks enforcement once per batch and idempotently never kicks on redelivery`() {
        seedPending("req-a")
        writeReplicaDecision("entry-a", "req-a", RequestState.APPROVED)
        kicks.clear()

        handler().applyAnsweredRequests()

        val now = Instant.now()
        assertEquals(RequestState.APPROVED, RequestStore(context).find(RequestId("req-a"), now)?.state)
        assertEquals("grant must exist for approved request", 1, GrantStore(context).active(now).count { it.sourceRequestId == RequestId("req-a") })
        assertEquals("one batch -> one enforcement kick", 1, kicks.size)

        // Redelivery of same replica ops: nothing changes locally -> no redundant kick
        handler().applyAnsweredRequests()
        assertEquals(1, kicks.size)
        assertEquals(1, GrantStore(context).active(now).count { it.sourceRequestId == RequestId("req-a") })
    }

    @Test
    fun `replica denial kicks enforcement when local state transitions`() {
        seedPending("req-b")
        writeReplicaDecision("entry-b", "req-b", RequestState.DENIED)
        kicks.clear()

        handler().applyAnsweredRequests()

        assertEquals(RequestState.DENIED, RequestStore(context).find(RequestId("req-b"), Instant.now())?.state)
        assertEquals(1, kicks.size)
        handler().applyAnsweredRequests()
        assertEquals(1, kicks.size)
    }

    @Test
    fun `legacy REQUEST_DECIDED approval kicks enforcement only on real transition`() {
        seedPending("req-c")
        val msg = SyncMessage(
            id = "m-dec-1",
            type = SyncMessageType.REQUEST_DECIDED,
            sender = "parent-origin",
            sentAt = Instant.now(),
            fields = mapOf(FIELD_REQUEST_ID to "req-c", FIELD_STATE to RequestState.APPROVED.name, FIELD_NOTE to "ok"),
            senderRole = SyncRole.PARENT,
        )
        kicks.clear()

        val ok = handler().applyDecision(msg)
        assertTrue(ok)
        assertEquals(RequestState.APPROVED, RequestStore(context).find(RequestId("req-c"), Instant.now())?.state)
        assertTrue(GrantStore(context).active(Instant.now()).any { it.sourceRequestId == RequestId("req-c") })
        assertEquals(1, kicks.size)

        assertFalse(handler().applyDecision(msg))
        assertEquals(1, kicks.size)
    }
}
