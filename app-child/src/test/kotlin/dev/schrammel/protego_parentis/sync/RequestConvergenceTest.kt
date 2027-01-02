package dev.schrammel.protego_parentis.sync

import android.content.Context
import dev.schrammel.protego_parentis.AppRegistry
import dev.schrammel.protego_parentis.audit.Audit
import dev.schrammel.protego_parentis.model.AuditAction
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class RequestConvergenceTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var originalSink: RuleMutationSink
    private var kicks = 0

    @Before
    fun setUp() {
        LocalDeviceId.useInTests("conv-child-phone")
        RoleStore(context).choose(DeviceRole.CHILD)
        RequestStore(context).clear()
        GrantStore(context).clearAll()
        ReplicatedStateStore(context).forgetAll()
        context.getSharedPreferences("applied_request_decisions", Context.MODE_PRIVATE)
            .edit().clear().commit()
        originalSink = AppRegistry.ruleMutationSink
        kicks = 0
        val field = AppRegistry::class.java.getDeclaredField("ruleMutationSink")
        field.isAccessible = true
        field.set(AppRegistry, RuleMutationSink { kicks++ })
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
        context.getSharedPreferences("applied_request_decisions", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun seed(id: String): Request {
        val now = Instant.now()
        val req = Request(
            id = RequestId(id),
            target = GrantTarget.Device,
            amount = 20.minutes,
            reason = "play",
            state = RequestState.PENDING,
            createdAt = now.minusSeconds(30),
            expiresAt = now.plusSeconds(3600),
        )
        RequestStore(context).save(req)
        return req
    }

    private fun writeReplicaState(entryId: String, localId: String, state: RequestState, decidedAtEpoch: Long, decidedBy: String) {
        ReplicatedStateStore(context).writeAll(
            mapOf(
                "requests/$entryId/minutes" to "20",
                "requests/$entryId/expiresAt" to (Instant.now().epochSecond + 3600).toString(),
                "requests/$entryId/localId" to localId,
                "requests/$entryId/state" to state.name,
                "requests/$entryId/decidedAt" to decidedAtEpoch.toString(),
            ),
            origin = decidedBy,
            role = SyncRole.PARENT,
        )
    }

    private fun handler() = RequestSyncHandler(context, RequestCoordinator(context), InboxStore(context), RequestNotifier(context))

    private fun auditCount(action: AuditAction): Int {
        Audit.awaitIdle()
        return Audit.entries(context).count { it.action == action }
    }

    private fun decisionMsg(id: String, state: RequestState, sentAt: Instant = Instant.now()): SyncMessage = SyncMessage(
        id = "legacy-${System.nanoTime()}-${id}",
        type = SyncMessageType.REQUEST_DECIDED,
        sender = "parentA",
        sentAt = sentAt,
        fields = mapOf(FIELD_REQUEST_ID to id, FIELD_STATE to state.name, FIELD_NOTE to "note"),
        senderRole = SyncRole.PARENT,
    )

    @Test
    fun `first arrival APPROVED then replica winner DENIED revokes grant and updates local state with kick`() {
        seed("race-deny")
        val t0 = Instant.now().epochSecond
        writeReplicaState("e-deny", "race-deny", RequestState.APPROVED, t0, "parentA")

        handler().applyAnsweredRequests()
        val now = Instant.now()
        assertEquals(RequestState.APPROVED, RequestStore(context).findStored(RequestId("race-deny"))?.state)
        assertEquals(1, GrantStore(context).active(now).count { it.sourceRequestId == RequestId("race-deny") })
        assertEquals(1, kicks)

        // Parent B's later decision (higher Lamport in replica) flips winner to DENIED:
        writeReplicaState("e-deny", "race-deny", RequestState.DENIED, t0 + 20, "parentB")
        kicks = 0
        val denyAuditBefore = auditCount(AuditAction.REQUEST_DENIED)

        handler().applyAnsweredRequests()
        assertEquals(RequestState.DENIED, RequestStore(context).findStored(RequestId("race-deny"))?.state)
        assertEquals("approval grant must be revoked on replica APPROVED->DENIED convergence", 0, GrantStore(context).active(Instant.now()).count { it.sourceRequestId == RequestId("race-deny") })
        assertEquals(1, kicks)
        assertEquals(denyAuditBefore + 1, auditCount(AuditAction.REQUEST_DENIED))

        // Re-poll same replica state -> idempotent (no extra kick, no extra audit):
        handler().applyAnsweredRequests()
        assertEquals(1, kicks)
        assertEquals(denyAuditBefore + 1, auditCount(AuditAction.REQUEST_DENIED))
    }

    @Test
    fun `first arrival DENIED then replica winner APPROVED grants bonus once and stays converged`() {
        seed("race-approve")
        val t0 = Instant.now().epochSecond
        writeReplicaState("e-ok", "race-approve", RequestState.DENIED, t0, "parentA")

        handler().applyAnsweredRequests()
        assertEquals(RequestState.DENIED, RequestStore(context).findStored(RequestId("race-approve"))?.state)
        assertEquals(0, GrantStore(context).active(Instant.now()).count { it.sourceRequestId == RequestId("race-approve") })

        writeReplicaState("e-ok", "race-approve", RequestState.APPROVED, t0 + 25, "parentB")
        kicks = 0
        handler().applyAnsweredRequests()

        assertEquals(RequestState.APPROVED, RequestStore(context).findStored(RequestId("race-approve"))?.state)
        assertEquals(1, GrantStore(context).active(Instant.now()).count { it.sourceRequestId == RequestId("race-approve") })
        assertEquals(1, kicks)

        // Repeated apply never stacks a second grant:
        kicks = 0
        handler().applyAnsweredRequests()
        assertEquals(1, GrantStore(context).active(Instant.now()).count { it.sourceRequestId == RequestId("race-approve") })
        assertEquals(0, kicks)
    }

    @Test
    fun `legacy REQUEST_DECIDED first arrival never pins child against later replica winner`() {
        seed("cross-path")
        // Legacy message arrives first and approves locally:
        assertTrue(handler().applyDecision(decisionMsg("cross-path", RequestState.APPROVED)))
        assertEquals(RequestState.APPROVED, RequestStore(context).findStored(RequestId("cross-path"))?.state)
        assertEquals(1, GrantStore(context).active(Instant.now()).count { it.sourceRequestId == RequestId("cross-path") })

        // Replica converges on DENIED from higher-Lamport parent decision:
        val t0 = Instant.now().epochSecond
        writeReplicaState("e-cross", "cross-path", RequestState.DENIED, t0 + 40, "parentB")
        handler().applyAnsweredRequests()

        assertEquals(RequestState.DENIED, RequestStore(context).findStored(RequestId("cross-path"))?.state)
        assertEquals(0, GrantStore(context).active(Instant.now()).count { it.sourceRequestId == RequestId("cross-path") })
    }

    @Test
    fun `repeated replica APPROVED for both parents never creates duplicate grants`() {
        seed("double-approve")
        val t0 = Instant.now().epochSecond
        writeReplicaState("e-da", "double-approve", RequestState.APPROVED, t0, "parentA")
        handler().applyAnsweredRequests()
        // Parent B writes same APPROVED with higher Lamport token:
        writeReplicaState("e-da", "double-approve", RequestState.APPROVED, t0 + 5, "parentB")
        handler().applyAnsweredRequests()
        handler().applyAnsweredRequests()

        assertEquals(1, GrantStore(context).active(Instant.now()).count { it.sourceRequestId == RequestId("double-approve") })
        assertEquals(RequestState.APPROVED, RequestStore(context).findStored(RequestId("double-approve"))?.state)
    }
}
