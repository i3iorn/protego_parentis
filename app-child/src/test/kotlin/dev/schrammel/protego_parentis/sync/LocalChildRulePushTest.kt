package dev.schrammel.protego_parentis.sync

import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.model.Condition
import dev.schrammel.protego_parentis.model.ContextRule
import dev.schrammel.protego_parentis.model.RuleEffect
import dev.schrammel.protego_parentis.model.RuleTarget
import dev.schrammel.protego_parentis.rules.ContextRuleCodec
import dev.schrammel.protego_parentis.rules.ContextRuleStore
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_BLOCKED
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_LATITUDE
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_LONGITUDE
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_PACKAGE
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_PLACE
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_RADIUS
import dev.schrammel.protego_parentis.ui.rules.LocalContextRuleRuleStore
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.FamilyTransport
import dev.schrammel.protego_parentis.sync.core.Fingerprints
import dev.schrammel.protego_parentis.sync.core.MessageCrypto
import dev.schrammel.protego_parentis.sync.core.MessageSignatures
import dev.schrammel.protego_parentis.sync.core.Signer
import dev.schrammel.protego_parentis.sync.core.StateCodec
import dev.schrammel.protego_parentis.sync.core.StateOp
import dev.schrammel.protego_parentis.sync.core.SyncCodec
import dev.schrammel.protego_parentis.sync.core.SyncKey
import dev.schrammel.protego_parentis.sync.core.SyncMessage
import dev.schrammel.protego_parentis.sync.core.SyncMessageType
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.TransportKind
import dev.schrammel.protego_parentis.sync.core.TransportResult
import dev.schrammel.protego_parentis.sync.core.Vouch
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
class LocalChildRulePushTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val topic = "local-child-push-topic"
    private val passphrase = "local child push passphrase words"
    private val key: SyncKey = MessageCrypto.deriveKey(passphrase, topic)
    private val selfId = DeviceId("C1")
    private lateinit var parentKeys: KeyPair
    private lateinit var parentId: String
    private val publishedEnvelopes = mutableListOf<String>()

    @Before
    fun setUp() {
        clearAll()
        LocalDeviceId.useInTests(selfId.value)
        RoleStore(context).choose(DeviceRole.CHILD)
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit {
            putBoolean(SyncConfigStore.KEY_ENABLED, true)
            putString(SyncConfigStore.KEY_TRANSPORT, "NTFY")
            putString(SyncConfigStore.KEY_SERVER, "https://ntfy.example.org")
            putString(SyncConfigStore.KEY_TOPIC, topic)
            putString(SyncConfigStore.KEY_PASSPHRASE_LEGACY, passphrase)
        }
        parentKeys = keyPair()
        parentId = Fingerprints.of(parentKeys.public.encoded).value
        RosterStore(context).enrol(
            Vouch(
                id = Fingerprints.of(parentKeys.public.encoded),
                name = "Mum",
                role = SyncRole.PARENT,
                publicKey = Fingerprints.encodeKey(parentKeys.public.encoded),
            ),
            Instant.now(),
        )
        SyncGraph.useCoordinatorForTests(SyncCoordinator(context, RawSigner(keyPair())))
        publishedEnvelopes.clear()
        Transports.useFactoryForTests {
            object : FamilyTransport {
                override val kind: TransportKind = TransportKind.NTFY
                override val maxEnvelopeChars: Int = 3800
                override fun publish(envelope: String): TransportResult<Unit> {
                    synchronized(publishedEnvelopes) { publishedEnvelopes.add(envelope) }
                    return TransportResult.Ok(Unit)
                }
                override fun poll(since: Instant) = TransportResult.Ok(emptyList<String>())
            }
        }
    }

    @After
    fun tearDown() {
        SyncGraph.useCoordinatorForTests(null)
        Transports.useFactoryForTests(null)
        LocalDeviceId.useInTests(null)
        clearAll()
    }

    private fun clearAll() {
        FamilyData.forget(context)
        ContextRuleStore(context).rules = emptyList()
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit { clear() }
        context.getSharedPreferences("policy_replication", Context.MODE_PRIVATE).edit { clear() }
    }

    private fun keyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private class RawSigner(private val keys: KeyPair) : Signer {
        override val publicKey: ByteArray get() = keys.public.encoded
        override fun sign(payload: ByteArray): ByteArray =
            Signature.getInstance("SHA256withECDSA").run {
                initSign(keys.private); update(payload); sign()
            }
    }

    private fun runSyncBarrier() {
        val latch = CountDownLatch(1)
        SyncKeying.execute { latch.countDown() }
        assertTrue("SyncKeying barrier timed out", latch.await(15, TimeUnit.SECONDS))
    }

    private fun deliverFromParent(type: SyncMessageType, fields: Map<String, String>): Boolean {
        val msg = SyncMessage(
            id = "m-${UUID.randomUUID()}",
            type = type,
            sender = parentId,
            sentAt = Instant.now(),
            fields = fields,
            senderKey = Fingerprints.encodeKey(parentKeys.public.encoded),
            senderRole = SyncRole.PARENT,
            senderName = "Mum",
        )
        val signed = MessageSignatures.sign(RawSigner(parentKeys), SyncCodec.encode(msg))
        val envelope = MessageCrypto.seal(key, signed)
        return SyncReceiver(context, SyncPublisher(context, RawSigner(keyPair()))).receiveEnvelope(key, envelope)
    }

    private fun rule(id: String, name: String) = ContextRule(
        id = id,
        name = name,
        enabled = true,
        condition = Condition.Always,
        effect = RuleEffect.Block(),
        target = RuleTarget.Everything,
    )

    @Test
    fun `local context rule edit on child queues replica ops and publishes immediately`() {
        val state = ReplicatedStateStore(context)
        val ok = LocalContextRuleRuleStore(context).write(listOf(rule("local-edit-1", "Local PIN edit")))
        assertTrue(ok)

        // Synchronously queued in replica pending before any poll:
        assertTrue(state.pending.any { it.path == "policy/C1/contextRules/local-edit-1/name" })
        runSyncBarrier()

        assertTrue(
            "publishPendingOps must flush local edit over transport immediately without waiting for poll",
            publishedEnvelopes.isNotEmpty(),
        )
        assertEquals("Local PIN edit", state.value("policy/C1/contextRules/local-edit-1/name"))
    }

    @Test
    fun `unpushed local edit survives inbound ops for other records and stale lower-Lamport same record`() {
        LocalContextRuleRuleStore(context).write(listOf(rule("local-edit-2", "Keep my local edit")))
        val state = ReplicatedStateStore(context)
        // Leave in state.pending (not yet acknowledged by relay — simulate offline window by not flushing):
        assertTrue(state.pending.isNotEmpty())
        publishedEnvelopes.clear()

        // Inbound higher-Lamport op touching a DIFFERENT record must not touch local edit:
        assertTrue(
            deliverFromParent(
                SyncMessageType.STATE_OPS,
                mapOf(
                    "ops" to StateCodec.encodeOps(
                        listOf(
                            StateOp("policy/C1/contextRules/OTHER/name", "Other rule", 999L, parentId),
                            StateOp("policy/C1/contextRules/OTHER/condition", ContextRuleCodec.encodeConditionToString(Condition.Always), 999L, parentId),
                            StateOp("policy/C1/contextRules/OTHER/effect", ContextRuleCodec.encodeEffectToString(RuleEffect.Block()), 999L, parentId),
                            StateOp("policy/C1/contextRules/OTHER/target", ContextRuleCodec.encodeTargetToString(RuleTarget.Everything), 999L, parentId),
                        ),
                    ),
                ),
            ),
        )
        // Inbound stale lower-Lamport op targeting our unpushed local record loses LWW (0 novel ops -> handler returns false):
        deliverFromParent(
            SyncMessageType.STATE_OPS,
            mapOf(
                "ops" to StateCodec.encodeOps(
                    listOf(StateOp("policy/C1/contextRules/local-edit-2/name", "Stale overwrite", 0L, parentId)),
                ),
            ),
        )

        val localRules = ContextRuleStore(context).rules
        assertEquals("Keep my local edit", localRules.first { it.id == "local-edit-2" }.name)
        assertTrue("unrelated record also merged in", localRules.any { it.id == "OTHER" && it.name == "Other rule" })
        assertEquals("Keep my local edit", state.value("policy/C1/contextRules/local-edit-2/name"))
        assertFalse(state.pending.any { it.value == "Stale overwrite" })
    }

    @Test
    fun `applyPlaceCreateRequest publishes queued place ref ops immediately`() {
        val ok = deliverFromParent(
            SyncMessageType.PLACE_CREATE_REQUESTED,
            mapOf(
                FIELD_PLACE to "Grandma's",
                FIELD_LATITUDE to "51.5074",
                FIELD_LONGITUDE to "-0.1278",
                FIELD_RADIUS to "150",
            ),
        )
        assertTrue(ok)
        runSyncBarrier()

        assertTrue(ContextRuleStore(context).places.any { it.name == "Grandma's" })
        assertTrue(
            "place refs must be flushed to relay right away, not left waiting for poll",
            publishedEnvelopes.isNotEmpty(),
        )
        assertTrue(ReplicatedStateStore(context).entries.keys.any { it.startsWith("policy/C1/places/") })
    }

    @Test
    fun `applyAppDecision flushes replica rule updates immediately`() {
        val ok = deliverFromParent(
            SyncMessageType.APP_DECIDED,
            mapOf(FIELD_PACKAGE to "com.example.unblockable", FIELD_BLOCKED to "true"),
        )
        assertTrue(ok)
        runSyncBarrier()

        assertTrue(publishedEnvelopes.isNotEmpty())
        assertTrue("com.example.unblockable" in ReplicatedStateStore(context).entries.keys.joinToString(" ") {
            ReplicatedStateStore(context).value(it).orEmpty()
        } || ReplicatedStateStore(context).entries.keys.any { it.startsWith("policy/C1/contextRules/") })
    }
}
