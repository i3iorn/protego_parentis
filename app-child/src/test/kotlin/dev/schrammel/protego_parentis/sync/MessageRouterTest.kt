package dev.schrammel.protego_parentis.sync

import android.content.Context
import dev.schrammel.protego_parentis.AppRegistry
import dev.schrammel.protego_parentis.audit.Audit
import dev.schrammel.protego_parentis.diagnostics.DiagnosticEvent
import dev.schrammel.protego_parentis.diagnostics.Diagnostics
import dev.schrammel.protego_parentis.enforcement.RequestNotifier
import dev.schrammel.protego_parentis.model.AuditAction
import dev.schrammel.protego_parentis.model.GrantTarget
import dev.schrammel.protego_parentis.model.RequestState
import dev.schrammel.protego_parentis.rules.ContextRuleStore
import dev.schrammel.protego_parentis.rules.Feature
import dev.schrammel.protego_parentis.rules.GrantStore
import dev.schrammel.protego_parentis.rules.LocalPolicyStore
import dev.schrammel.protego_parentis.rules.PolicySnapshot
import dev.schrammel.protego_parentis.rules.RequestCoordinator
import dev.schrammel.protego_parentis.rules.StoredCategory
import dev.schrammel.protego_parentis.rules.snapshot
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.PinLock
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.core.Admittance
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.FamilyToken
import dev.schrammel.protego_parentis.sync.core.Fingerprints
import dev.schrammel.protego_parentis.sync.core.KnownDevice
import dev.schrammel.protego_parentis.sync.core.ReplicationRules
import dev.schrammel.protego_parentis.sync.core.Signer
import dev.schrammel.protego_parentis.sync.core.StateCodec
import dev.schrammel.protego_parentis.sync.core.StateDigest
import dev.schrammel.protego_parentis.sync.core.StateOp
import dev.schrammel.protego_parentis.sync.core.SyncMessage
import dev.schrammel.protego_parentis.sync.core.SyncMessageType
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.TransportKind
import dev.schrammel.protego_parentis.sync.core.Vouch
import dev.schrammel.protego_parentis.sync.SyncWireFields.APP_SEPARATOR
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_ALLOWED
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_APPS_JSON
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_ARRIVED
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_BLOCKED
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_BLOCKED_COUNT
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_BONUS
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_BUCKETS
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_DIGEST
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_DIAGNOSTICS_LOG
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_DOMAIN_PREFIX
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_LEVEL
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_LATITUDE
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_LONGITUDE
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_MINUTES
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_NONCE
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_NOTE
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_OPS
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_PACKAGE
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_PLACE
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_POLICY_JSON
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_RADIUS
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_REMAINING
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_REQUEST_ID
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_REASON
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_REVOKED_ID
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_RULE_NAME
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_STATE
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_TARGET
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_TARGET_DEVICE
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_TARGET_LABEL
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_TEXT
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_USED
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_VOUCHED_ID
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_VOUCHED_KEY
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_VOUCHED_ROLE
import androidx.core.content.edit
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
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration.Companion.minutes

/**
 * Every [SyncMessageType] must land somewhere deliberate on each side, or be
 * explicitly ignored there — a mistyped route fails silently into `unhandled`,
 * which is indistinguishable from "the other phone never sent anything" (#281).
 *
 * The router takes the concrete handler classes, so instead of recording fakes
 * behind interfaces that do not exist, each case dispatches a well-formed
 * message into the *real* handlers — built exactly as [dev.schrammel.protego_parentis.sync.SyncReceiver]
 * builds them — and asserts the effect that handler leaves behind (a store
 * entry, an audit line, a started service) or that the type is ignored. That
 * covers both halves of the risk at once: the route fired, and the handler
 * did the thing the route promised.
 *
 * The coverage guard fails the moment a [SyncMessageType] is added without an
 * expectation for both sides, so a new type cannot quietly skip dispatch.
 */
@RunWith(RobolectricTestRunner::class)
class MessageRouterTest {

    private val context get() = RuntimeEnvironment.getApplication()

    private val parentSenderId = "parent-sender"
    private val childSenderId = "child-sender"

    /** The action only a LOCK_NOW delivery carries — see EnforcementService. */
    private val lockNowAction = "dev.schrammel.protego_parentis.LOCK_NOW"

    @Before
    fun setUp() {
        LocalDeviceId.useInTests("receiving-device")
        ReplicatedStateStore(context).forgetAll()
        RosterStore(context).forgetAll()
        enrol(parentSenderId, SyncRole.PARENT, "Mum's phone")
        enrol(childSenderId, SyncRole.CHILD, "Kid's phone")
    }

    @After
    fun tearDown() {
        LocalDeviceId.useInTests(null)
        RosterStore(context).forgetAll()
        ReplicatedStateStore(context).forgetAll()
    }

    private fun enrol(id: String, role: SyncRole, name: String) {
        RosterStore(context).enrol(
            Vouch(id = DeviceId(id), name = name, role = role, publicKey = "stored-key"),
            Instant.now(),
        )
    }

    /**
     * One row of a dispatch table: a well-formed message of [type] from an
     * enrolled [sender], the result dispatch must return, and what must have
     * changed afterwards.
     */
    private class Case(
        val type: SyncMessageType,
        val sender: String,
        val senderRole: SyncRole,
        val expectApplied: Boolean,
        val prepare: () -> Unit = {},
        val fields: () -> Map<String, String> = { emptyMap() },
        val verify: () -> Unit = {},
    )

    private fun routerFor(role: DeviceRole): MessageRouter {
        RoleStore(context).choose(role)
        val roles = RoleStore(context)
        val roster = RosterStore(context)
        val config = SyncConfigStore(context)
        val publisher = SyncPublisher(context)
        val notifier = RequestNotifier(context)
        // The real collaborators, wired exactly as SyncReceiver wires them —
        // the tables under test are only honest when the handlers are real.
        val deviceTrust = DeviceTrustHandler(context, roster, roles, config, publisher, notifier)
        val childCommand = ChildCommandHandler(context, publisher, notifier)
        val requestSync = RequestSyncHandler(context, RequestCoordinator(context), InboxStore(context), notifier)
        val telemetry = TelemetryInboundHandler(
            context,
            HeartbeatStore(context),
            NewAppStore(context),
            DailySummaryStore(context),
            FamilyEventStore(context),
            notifier,
        )
        val chat = ChatInboundHandler(context, roster, notifier, anonymousSigner())
        val replica = ReplicaMaintainer(
            context,
            roles,
            publisher,
            ReplicatedStateStore(context),
            config,
            chat,
            requestSync,
            telemetry,
            notifier,
        )
        return MessageRouter(context, roles, deviceTrust, childCommand, requestSync, telemetry, chat, publisher, replica)
    }

    private fun anonymousSigner() = object : Signer {
        override val publicKey: ByteArray get() = ByteArray(0)
        override fun sign(payload: ByteArray): ByteArray = ByteArray(0)
    }

    private fun MessageRouter.dispatchFrom(
        type: SyncMessageType,
        senderId: String,
        senderRole: SyncRole,
        fields: Map<String, String> = emptyMap(),
    ): Boolean = dispatch(
        SyncMessage(
            id = "m-${UUID.randomUUID()}",
            type = type,
            sender = senderId,
            sentAt = Instant.now(),
            fields = fields,
        ),
        Admittance.Accepted(
            KnownDevice(
                id = DeviceId(senderId),
                name = "Sender",
                role = senderRole,
                publicKey = "stored-key",
                approvedAt = Instant.now(),
            ),
        ),
    )

    private fun keyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    // ---------- the child's table ----------

    @Test
    fun `on the child, every type reaches its handler or is explicitly ignored`() {
        val router = routerFor(DeviceRole.CHILD)
        childCases().forEach { case ->
            case.prepare()
            val applied = router.dispatchFrom(case.type, case.sender, case.senderRole, case.fields())
            assertEquals("child side, ${case.type.name}", case.expectApplied, applied)
            case.verify()
        }
    }

    private fun childCases(): List<Case> {
        val vouched = keyPair()
        val vouchedId = Fingerprints.of(vouched.public.encoded)
        val probePath = "${ReplicationRules.POLICY}${ReplicationRules.SEPARATOR}router-probe"
        val repairPath = "${ReplicationRules.POLICY}${ReplicationRules.SEPARATOR}router-repair-probe"

        return listOf(
            // A parent's answer to a request this phone raised.
            Case(
                SyncMessageType.REQUEST_DECIDED, parentSenderId, SyncRole.PARENT,
                expectApplied = true,
                fields = {
                    val request = RequestCoordinator(context)
                        .submit(GrantTarget.Device, 10.minutes, "Please")
                    mapOf(
                        FIELD_REQUEST_ID to checkNotNull(request).id.value,
                        FIELD_STATE to RequestState.APPROVED.name,
                    )
                },
                verify = {
                    assertTrue(
                        RequestCoordinator(context).all().any { it.state == RequestState.APPROVED },
                    )
                },
            ),
            Case(
                SyncMessageType.BONUS_GRANTED, parentSenderId, SyncRole.PARENT,
                expectApplied = true,
                fields = {
                    mapOf(
                        FIELD_MINUTES to "15",
                        FIELD_TARGET to SyncTargets.encode(GrantTarget.Device),
                    )
                },
                verify = {
                    val granted = GrantStore(context).active(Instant.now())
                        .filter { it.target == GrantTarget.Device }
                        .sumOf { it.amount.inWholeMinutes }
                    assertTrue("the grant must have been written", granted >= 15)
                },
            ),
            Case(
                SyncMessageType.APP_DECIDED, parentSenderId, SyncRole.PARENT,
                expectApplied = true,
                fields = { mapOf(FIELD_PACKAGE to "com.example.new", FIELD_BLOCKED to "true") },
                verify = {
                    assertTrue(
                        "the block must reach the policy store",
                        "com.example.new" in LocalPolicyStore(context).blockedPackages,
                    )
                },
            ),
            Case(
                SyncMessageType.LOCK_NOW, parentSenderId, SyncRole.PARENT,
                expectApplied = true,
                verify = {
                    assertTrue(
                        "the lock must reach the enforcement service",
                        shadowOf(context).allStartedServices.any { it.action == lockNowAction },
                    )
                    Audit.awaitIdle()
                    assertTrue(Audit.entries(context).any { it.action == AuditAction.DEVICE_LOCKED })
                },
            ),
            Case(
                SyncMessageType.LOCATE_REQUEST, parentSenderId, SyncRole.PARENT,
                expectApplied = true,
                prepare = { AppRegistry.childStores.featureFlags.setEnabled(Feature.LOCATION, false) },
                verify = {
                    // Locating switched off still answers, with the outcome named.
                    assertEquals(
                        LocateOutcome.SWITCHED_OFF,
                        TelemetryReplication(context).lastLocate()?.first,
                    )
                    Audit.awaitIdle()
                    assertTrue(Audit.entries(context).any { it.action == AuditAction.LOCATE_REQUESTED })
                },
            ),
            Case(
                SyncMessageType.DEVICE_VOUCHED, parentSenderId, SyncRole.PARENT,
                expectApplied = true,
                fields = {
                    mapOf(
                        FIELD_VOUCHED_ID to vouchedId.value,
                        FIELD_VOUCHED_ROLE to SyncRole.PARENT.name,
                        FIELD_VOUCHED_KEY to Fingerprints.encodeKey(vouched.public.encoded),
                        FIELD_TARGET_LABEL to "Dad's phone",
                    )
                },
                verify = {
                    assertTrue(
                        "the vouched device must be on this phone's roster",
                        RosterStore(context).devices.any { it.id == vouchedId },
                    )
                },
            ),
            Case(
                SyncMessageType.FAMILY_DISBANDED, parentSenderId, SyncRole.PARENT,
                expectApplied = true,
                verify = {
                    Audit.awaitIdle()
                    assertTrue(Audit.entries(context).any { it.action == AuditAction.FAMILY_DISBANDED })
                },
            ),
            Case(
                SyncMessageType.CHAT_MESSAGE, parentSenderId, SyncRole.PARENT,
                expectApplied = true,
                fields = { mapOf(FIELD_TEXT to "hello from mum") },
                verify = {
                    assertTrue(
                        ChatReplication(context).messages().any { it.text == "hello from mum" },
                    )
                },
            ),
            // Publish-on-receive: the child answers a parent's ask. The
            // transmitter is unconfigured here, so the publish is a silent
            // no-op and the applied result is the observable.
            Case(SyncMessageType.POLICY_REQUESTED, parentSenderId, SyncRole.PARENT, expectApplied = true),
            Case(SyncMessageType.APP_INVENTORY_REQUESTED, parentSenderId, SyncRole.PARENT, expectApplied = true),
            Case(SyncMessageType.DIAGNOSTICS_REQUESTED, parentSenderId, SyncRole.PARENT, expectApplied = true),
            Case(
                SyncMessageType.POLICY_UPDATED, parentSenderId, SyncRole.PARENT,
                expectApplied = true,
                fields = {
                    val store = LocalPolicyStore(context)
                    mapOf(
                        FIELD_POLICY_JSON to
                            store.snapshot().copy(version = store.version, dailyLimitMinutes = 45).encode(),
                    )
                },
                verify = { assertEquals(45, LocalPolicyStore(context).dailyLimitMinutes) },
            ),
            Case(
                SyncMessageType.PLACE_CREATE_REQUESTED, parentSenderId, SyncRole.PARENT,
                expectApplied = true,
                fields = {
                    mapOf(
                        FIELD_PLACE to "Grandma's",
                        FIELD_LATITUDE to "51.5074",
                        FIELD_LONGITUDE to "-0.1278",
                        FIELD_RADIUS to "150",
                    )
                },
                verify = {
                    assertTrue(ContextRuleStore(context).places.any { it.name == "Grandma's" })
                },
            ),
            Case(
                SyncMessageType.STATE_OPS, parentSenderId, SyncRole.PARENT,
                expectApplied = true,
                fields = {
                    mapOf(
                        FIELD_OPS to StateCodec.encodeOps(
                            listOf(
                                StateOp(path = probePath, value = "1", lamport = 1L, origin = parentSenderId),
                            ),
                        ),
                    )
                },
                verify = {
                    assertTrue(
                        "the op must land in this phone's replica",
                        ReplicatedStateStore(context).entries.containsKey(probePath),
                    )
                },
            ),
            Case(
                SyncMessageType.STATE_DIGEST, parentSenderId, SyncRole.PARENT,
                expectApplied = true,
                fields = {
                    // A digest that disagrees in one bucket, whatever this
                    // replica currently holds.
                    val mine = ReplicatedStateStore(context).digest()
                    val theirs = mine.toMutableList().also { it[0] = it[0] + 1L }
                    mapOf(FIELD_DIGEST to StateCodec.encodeDigest(theirs))
                },
                verify = {
                    assertTrue(
                        "a disagreeing digest must ask for a repair",
                        Diagnostics.raw(context).contains(DiagnosticEvent.STATE_REPAIR_REQUESTED.name),
                    )
                },
            ),
            Case(
                SyncMessageType.STATE_REPAIR, parentSenderId, SyncRole.PARENT,
                expectApplied = true,
                fields = {
                    ReplicatedStateStore(context).receive(
                        listOf(StateOp(path = repairPath, value = "1", lamport = 1L, origin = "elsewhere")),
                    )
                    mapOf(FIELD_BUCKETS to StateCodec.encodeBuckets(setOf(StateDigest.bucketOf(repairPath))))
                },
            ),
            Case(
                SyncMessageType.PIN_RECOVERY_APPROVED, parentSenderId, SyncRole.PARENT,
                expectApplied = true,
                prepare = {
                    // quorumRequired() reads the live roster, and the
                    // DEVICE_VOUCHED case above has added a second parent —
                    // reset to a single-parent family so one approval is a quorum.
                    RosterStore(context).forgetAll()
                    enrol(parentSenderId, SyncRole.PARENT, "Mum's phone")
                    enrol(childSenderId, SyncRole.CHILD, "Kid's phone")
                    PinLock(context).set("482913")
                    PinRecoveryStore(context).saveOpenRequest("router-nonce", Instant.now())
                },
                fields = {
                    mapOf(
                        FIELD_NONCE to "router-nonce",
                        FIELD_TARGET_DEVICE to "receiving-device",
                    )
                },
                verify = {
                    assertFalse(
                        "the approved request must have wiped the stored PIN",
                        PinLock(context).isSet,
                    )
                },
            ),

            // Deliberately absent from the child's route table: a revoke of
            // another device reaches the child's roster through ROSTER
            // replication ops instead, and a revoke naming the managed phone
            // is refused outright. Pinned so the omission stays a decision.
            Case(
                SyncMessageType.DEVICE_REVOKED, parentSenderId, SyncRole.PARENT,
                expectApplied = false,
                prepare = { enrol("revoked-parent", SyncRole.PARENT, "Grandma's phone") },
                verify = {
                    assertTrue(
                        "a revoke message must not change the child's roster",
                        RosterStore(context).devices.any { it.id.value == "revoked-parent" },
                    )
                },
            ),

            // A child phone is the only source of these; hearing one back means
            // a second child device shares the topic, which is not supported.
            // Each must be refused here, not mistaken for a parent's word.
            Case(
                SyncMessageType.REQUEST_RAISED, childSenderId, SyncRole.CHILD, expectApplied = false,
            ),
            Case(
                SyncMessageType.HEARTBEAT, childSenderId, SyncRole.CHILD, expectApplied = false,
                verify = { assertFalse("a heartbeat must not be recorded", HeartbeatStore(context).latest != null) },
            ),
            Case(SyncMessageType.APP_INSTALLED, childSenderId, SyncRole.CHILD, expectApplied = false),
            Case(SyncMessageType.DAILY_SUMMARY, childSenderId, SyncRole.CHILD, expectApplied = false),
            Case(SyncMessageType.DEVICE_STOPPING, childSenderId, SyncRole.CHILD, expectApplied = false),
            Case(SyncMessageType.DEVICE_ANNOUNCE, childSenderId, SyncRole.CHILD, expectApplied = false),
            Case(SyncMessageType.REQUEST_AUTO_APPROVED, childSenderId, SyncRole.CHILD, expectApplied = false),
            Case(
                SyncMessageType.LOCATION_REPORT, childSenderId, SyncRole.CHILD, expectApplied = false,
                verify = {
                    assertFalse(
                        "a position must not be recorded",
                        FamilyEventStore(context).lastPosition != null,
                    )
                },
            ),
            Case(SyncMessageType.PLACE_TRANSITION, childSenderId, SyncRole.CHILD, expectApplied = false),
            Case(
                SyncMessageType.SOS_RAISED, childSenderId, SyncRole.CHILD, expectApplied = false,
                verify = {
                    assertFalse("an SOS must not be recorded", FamilyEventStore(context).sosRaisedAt != null)
                },
            ),
            Case(SyncMessageType.SOS_CLEARED, childSenderId, SyncRole.CHILD, expectApplied = false),
            Case(SyncMessageType.WEB_SUMMARY, childSenderId, SyncRole.CHILD, expectApplied = false),
            Case(SyncMessageType.POLICY_SNAPSHOT, childSenderId, SyncRole.CHILD, expectApplied = false),
            Case(SyncMessageType.APP_INVENTORY, childSenderId, SyncRole.CHILD, expectApplied = false),
            Case(SyncMessageType.DIAGNOSTICS_REPORT, childSenderId, SyncRole.CHILD, expectApplied = false),
            Case(SyncMessageType.PIN_RECOVERY_REQUESTED, childSenderId, SyncRole.CHILD, expectApplied = false),
        )
    }

    // ---------- the parent's table ----------

    @Test
    fun `on the parent, every type reaches its handler or is explicitly ignored`() {
        val router = routerFor(DeviceRole.PARENT)
        parentCases().forEach { case ->
            case.prepare()
            val applied = router.dispatchFrom(case.type, case.sender, case.senderRole, case.fields())
            assertEquals("parent side, ${case.type.name}", case.expectApplied, applied)
            case.verify()
        }
    }

    private fun parentCases(): List<Case> {
        val vouched = keyPair()
        val vouchedId = Fingerprints.of(vouched.public.encoded)
        val probePath = "${ReplicationRules.TELEMETRY}${ReplicationRules.SEPARATOR}router-probe"
        val repairPath = "${ReplicationRules.POLICY}${ReplicationRules.SEPARATOR}router-repair-probe"

        return listOf(
            // A child's ask, folded into the parents' inbox.
            Case(
                SyncMessageType.REQUEST_RAISED, childSenderId, SyncRole.CHILD,
                expectApplied = true,
                fields = {
                    mapOf(
                        FIELD_REQUEST_ID to "router-request",
                        FIELD_MINUTES to "20",
                        FIELD_REASON to "Homework app",
                        FIELD_TARGET to "com.example.homework",
                        FIELD_TARGET_LABEL to "Homework",
                    )
                },
                verify = {
                    assertTrue(InboxStore(context).pending().any { it.label == "Homework" })
                },
            ),
            // Another parent answered first; recording that stops a double answer.
            Case(
                SyncMessageType.REQUEST_DECIDED, parentSenderId, SyncRole.PARENT,
                expectApplied = true,
                prepare = {
                    RequestReplication(context).raise(
                        minutes = 10,
                        reason = "Answer me",
                        target = "com.example.a",
                        targetLabel = "Answer me",
                        expiresAt = Instant.now().plusSeconds(600),
                    )
                },
                fields = {
                    mapOf(
                        FIELD_REQUEST_ID to
                            InboxStore(context).pending().single { it.label == "Answer me" }.id,
                        FIELD_STATE to RequestState.APPROVED.name,
                        FIELD_NOTE to "me first",
                    )
                },
                verify = {
                    val settled = InboxStore(context).all().single { it.label == "Answer me" }
                    assertEquals(RequestState.APPROVED, settled.state)
                },
            ),
            Case(
                SyncMessageType.HEARTBEAT, childSenderId, SyncRole.CHILD,
                expectApplied = true,
                verify = { assertTrue(HeartbeatStore(context).latest != null) },
            ),
            Case(
                SyncMessageType.APP_INSTALLED, childSenderId, SyncRole.CHILD,
                expectApplied = true,
                fields = { mapOf(FIELD_PACKAGE to "com.example.fresh", FIELD_TARGET_LABEL to "Fresh App") },
                verify = {
                    assertTrue(
                        NewAppStore(context).all().any {
                            it.packageName == "com.example.fresh" && it.label == "Fresh App"
                        },
                    )
                },
            ),
            Case(
                SyncMessageType.DEVICE_VOUCHED, parentSenderId, SyncRole.PARENT,
                expectApplied = true,
                fields = {
                    mapOf(
                        FIELD_VOUCHED_ID to vouchedId.value,
                        FIELD_VOUCHED_ROLE to SyncRole.PARENT.name,
                        FIELD_VOUCHED_KEY to Fingerprints.encodeKey(vouched.public.encoded),
                        FIELD_TARGET_LABEL to "Dad's phone",
                    )
                },
                verify = {
                    assertTrue(RosterStore(context).devices.any { it.id == vouchedId })
                },
            ),
            Case(
                SyncMessageType.DEVICE_REVOKED, parentSenderId, SyncRole.PARENT,
                expectApplied = true,
                prepare = {
                    enrol("revoked-parent", SyncRole.PARENT, "Grandma's phone")
                },
                fields = { mapOf(FIELD_REVOKED_ID to "revoked-parent") },
                verify = {
                    assertTrue(
                        RosterStore(context).devices.none { it.id.value == "revoked-parent" },
                    )
                },
            ),
            Case(
                SyncMessageType.DAILY_SUMMARY, childSenderId, SyncRole.CHILD,
                expectApplied = true,
                fields = {
                    mapOf(
                        FIELD_ALLOWED to "120",
                        FIELD_USED to "30",
                        FIELD_BONUS to "0",
                        FIELD_REMAINING to "90",
                        FIELD_LEVEL to "2",
                    )
                },
                // The summary is folded into replicated telemetry and the
                // "as of" mark, neither of which has a reader this test can
                // reach; returning true is the route firing.
            ),
            Case(
                SyncMessageType.DEVICE_STOPPING, childSenderId, SyncRole.CHILD,
                expectApplied = true,
                verify = { assertTrue(HeartbeatStore(context).stoppedAt != null) },
            ),
            Case(
                SyncMessageType.REQUEST_AUTO_APPROVED, childSenderId, SyncRole.CHILD,
                expectApplied = true,
                fields = {
                    mapOf(
                        FIELD_REQUEST_ID to "auto-router",
                        FIELD_RULE_NAME to "Standing rule",
                        FIELD_TARGET_LABEL to "Homework",
                    )
                },
                verify = {
                    Audit.awaitIdle()
                    assertTrue(Audit.entries(context).any { it.action == AuditAction.REQUEST_APPROVED })
                },
            ),
            Case(
                SyncMessageType.LOCATION_REPORT, childSenderId, SyncRole.CHILD,
                expectApplied = true,
                fields = {
                    mapOf(
                        FIELD_LATITUDE to "51.5074",
                        FIELD_LONGITUDE to "-0.1278",
                    )
                },
                verify = {
                    val position = FamilyEventStore(context).lastPosition
                    assertTrue("the position must be recorded", position != null)
                    // The store keeps positions as floats; compare with slack.
                    assertEquals(51.5074, position?.latitude ?: 0.0, 0.001)
                },
            ),
            Case(
                SyncMessageType.PLACE_TRANSITION, childSenderId, SyncRole.CHILD,
                expectApplied = true,
                fields = { mapOf(FIELD_PLACE to "School", FIELD_ARRIVED to "true") },
                verify = {
                    assertTrue(FamilyEventStore(context).transitions().any { it.place == "School" })
                },
            ),
            Case(
                SyncMessageType.SOS_RAISED, childSenderId, SyncRole.CHILD,
                expectApplied = true,
                verify = { assertTrue(FamilyEventStore(context).sosRaisedAt != null) },
            ),
            Case(
                SyncMessageType.SOS_CLEARED, childSenderId, SyncRole.CHILD,
                expectApplied = true,
                verify = {
                    assertFalse(
                        "the cleared SOS must have been lifted again",
                        FamilyEventStore(context).sosRaisedAt != null,
                    )
                },
            ),
            Case(
                SyncMessageType.WEB_SUMMARY, childSenderId, SyncRole.CHILD,
                expectApplied = true,
                fields = {
                    mapOf(
                        FIELD_BLOCKED_COUNT to "2",
                        "$FIELD_DOMAIN_PREFIX$0" to "3${APP_SEPARATOR}example.com",
                    )
                },
                verify = {
                    assertTrue(
                        FamilyEventStore(context).webSummary()?.domains
                            ?.any { it.first == "example.com" } == true,
                    )
                },
            ),
            Case(
                SyncMessageType.CHAT_MESSAGE, childSenderId, SyncRole.CHILD,
                expectApplied = true,
                fields = { mapOf(FIELD_TEXT to "hi from the kid") },
                verify = {
                    assertTrue(ChatReplication(context).messages().any { it.text == "hi from the kid" })
                },
            ),
            // A whole-policy answer from a phone still on the older protocol:
            // written under the sender's own subtree, and only for a rostered child.
            Case(
                SyncMessageType.POLICY_SNAPSHOT, childSenderId, SyncRole.CHILD,
                expectApplied = true,
                fields = { mapOf(FIELD_POLICY_JSON to blankSnapshotJson()) },
                verify = {
                    assertTrue(
                        "the snapshot must be written under the sender's own subtree",
                        ReplicatedStateStore(context).entries.keys.any {
                            it.startsWith("${ReplicationRules.POLICY}${ReplicationRules.SEPARATOR}$childSenderId")
                        },
                    )
                },
            ),
            Case(
                SyncMessageType.APP_INVENTORY, childSenderId, SyncRole.CHILD,
                expectApplied = true,
                fields = {
                    mapOf(
                        FIELD_APPS_JSON to AppInventoryCodec.encode(
                            listOf(AppInventoryEntry("com.example.kid", "Kid App")),
                        ),
                    )
                },
                verify = {
                    assertTrue(
                        AppInventoryStore(context).apps(DeviceId(childSenderId))
                            .any { it.packageName == "com.example.kid" },
                    )
                },
            ),
            Case(
                SyncMessageType.DIAGNOSTICS_REPORT, childSenderId, SyncRole.CHILD,
                expectApplied = true,
                fields = { mapOf(FIELD_DIAGNOSTICS_LOG to "the child's diagnostic log") },
                verify = {
                    assertEquals(
                        "the child's diagnostic log",
                        RemoteDiagnosticsStore(context).log(DeviceId(childSenderId)),
                    )
                },
            ),
            Case(
                SyncMessageType.STATE_OPS, childSenderId, SyncRole.CHILD,
                expectApplied = true,
                fields = {
                    mapOf(
                        FIELD_OPS to StateCodec.encodeOps(
                            listOf(
                                StateOp(path = probePath, value = "1", lamport = 1L, origin = childSenderId),
                            ),
                        ),
                    )
                },
                verify = {
                    assertTrue(ReplicatedStateStore(context).entries.containsKey(probePath))
                },
            ),
            Case(
                SyncMessageType.STATE_DIGEST, childSenderId, SyncRole.CHILD,
                expectApplied = true,
                fields = {
                    val mine = ReplicatedStateStore(context).digest()
                    val theirs = mine.toMutableList().also { it[0] = it[0] + 1L }
                    mapOf(FIELD_DIGEST to StateCodec.encodeDigest(theirs))
                },
                verify = {
                    assertTrue(
                        "a disagreeing digest must ask for a repair",
                        Diagnostics.raw(context).contains(DiagnosticEvent.STATE_REPAIR_REQUESTED.name),
                    )
                },
            ),
            Case(
                SyncMessageType.STATE_REPAIR, childSenderId, SyncRole.CHILD,
                expectApplied = true,
                fields = {
                    ReplicatedStateStore(context).receive(
                        listOf(StateOp(path = repairPath, value = "1", lamport = 1L, origin = "elsewhere")),
                    )
                    mapOf(FIELD_BUCKETS to StateCodec.encodeBuckets(setOf(StateDigest.bucketOf(repairPath))))
                },
            ),
            Case(
                SyncMessageType.PIN_RECOVERY_REQUESTED, childSenderId, SyncRole.CHILD,
                expectApplied = true,
                fields = { mapOf(FIELD_NONCE to "router-n-77") },
                verify = {
                    assertEquals(
                        "router-n-77",
                        PinRecoveryStore(context).incomingRequest()?.nonce,
                    )
                },
            ),

            // Runs last of the routed cases: leaving wipes this phone's copy
            // of the family (roster, replica, heartbeats, chat) through
            // FamilyData.forget, and everything routed above it must have
            // already had its state to act on.
            Case(
                SyncMessageType.FAMILY_DISBANDED, parentSenderId, SyncRole.PARENT,
                expectApplied = true,
                prepare = {
                    context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit {
                        putBoolean(SyncConfigStore.KEY_ENABLED, true)
                        putString(SyncConfigStore.KEY_TRANSPORT, TransportKind.NTFY.name)
                        putString(SyncConfigStore.KEY_SERVER, "https://ntfy.example.org")
                        putString(SyncConfigStore.KEY_TOPIC, "router-topic")
                    }
                },
                verify = {
                    assertEquals(
                        "the parent's phone leaves outright: nothing to reconnect to",
                        "",
                        SyncConfigStore(context).load().topic,
                    )
                    Audit.awaitIdle()
                    assertTrue(Audit.entries(context).any { it.action == AuditAction.FAMILY_DISBANDED })
                },
            ),

            // Sent by a parent, including possibly this one — nothing to do
            // with it on the parent's own receiver.
            Case(SyncMessageType.BONUS_GRANTED, parentSenderId, SyncRole.PARENT, expectApplied = false),
            Case(SyncMessageType.APP_DECIDED, parentSenderId, SyncRole.PARENT, expectApplied = false),
            Case(SyncMessageType.DEVICE_ANNOUNCE, parentSenderId, SyncRole.PARENT, expectApplied = false),
            Case(SyncMessageType.LOCK_NOW, parentSenderId, SyncRole.PARENT, expectApplied = false),
            Case(SyncMessageType.LOCATE_REQUEST, parentSenderId, SyncRole.PARENT, expectApplied = false),
            Case(SyncMessageType.POLICY_REQUESTED, parentSenderId, SyncRole.PARENT, expectApplied = false),
            Case(SyncMessageType.POLICY_UPDATED, parentSenderId, SyncRole.PARENT, expectApplied = false),
            Case(SyncMessageType.APP_INVENTORY_REQUESTED, parentSenderId, SyncRole.PARENT, expectApplied = false),
            Case(SyncMessageType.PLACE_CREATE_REQUESTED, parentSenderId, SyncRole.PARENT, expectApplied = false),
            Case(SyncMessageType.DIAGNOSTICS_REQUESTED, parentSenderId, SyncRole.PARENT, expectApplied = false),
            Case(SyncMessageType.PIN_RECOVERY_APPROVED, parentSenderId, SyncRole.PARENT, expectApplied = false),
        )
    }

    /** A snapshot a child could send, in the shape [PolicySnapshot.encode] produces. */
    private fun blankSnapshotJson(): String = PolicySnapshot(
        version = 0L,
        dailyLimitMinutes = 120,
        categories = listOf(StoredCategory(id = "games", name = "Games", limitMinutes = 60, packages = setOf("com.example.a"))),
        appLimits = mapOf("com.example.a" to 30),
        exemptPackages = setOf("com.example.school"),
        blockedPackages = setOf("com.example.bad"),
        hiddenPackages = setOf("com.example.hidden"),
        networkBlockedPackages = setOf("com.example.offline"),
        installPolicy = "GATED",
        installWindowUntil = 1_700_000_000_000L,
        webFilterProfile = "ADULT",
        webFilterCustomHost = "",
        webFilterSafeSearch = true,
        webFilterYoutube = true,
        webFilterIncognito = false,
        webFilterBlockedUrls = setOf("example.com"),
        webFilterAllowedUrls = setOf("homework.example.com"),
        webFilterSuspendBrowsers = false,
        webFilterCountVisits = true,
        goalEnabled = true,
        goalMaxMinutes = 90,
        goalPrize = "Extra bonus time",
        disabledFeatures = setOf("WEB_ACTIVITY"),
    ).encode()

    // ---------- the guard: a new type cannot skip dispatch ----------

    @Test
    fun `every message type has an expectation on both sides`() {
        val all = SyncMessageType.entries.toSet()
        assertEquals("the child-side table must cover every type", all, childCases().map { it.type }.toSet())
        assertEquals("the parent-side table must cover every type", all, parentCases().map { it.type }.toSet())
    }
}
