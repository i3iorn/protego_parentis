package dev.schrammel.protego_parentis.sync

import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.model.AutoApproval
import dev.schrammel.protego_parentis.model.Condition
import dev.schrammel.protego_parentis.model.ContextRule
import dev.schrammel.protego_parentis.model.RuleEffect
import dev.schrammel.protego_parentis.model.RuleTarget
import dev.schrammel.protego_parentis.rules.ContextRuleCodec
import dev.schrammel.protego_parentis.rules.ContextRuleStore
import dev.schrammel.protego_parentis.rules.AutoApprovalStore
import dev.schrammel.protego_parentis.rules.ScheduleStore
import dev.schrammel.protego_parentis.rules.StoredSchedule
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.core.DeviceId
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
import dev.schrammel.protego_parentis.sync.core.Vouch
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration.Companion.minutes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PolicySubtreeIsolationTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val topic = "policy-isolation-topic"
    private val passphrase = "policy isolation passphrase words"
    private val key: SyncKey = MessageCrypto.deriveKey(passphrase, topic)
    private val selfId = DeviceId("C1")
    private lateinit var parentKeys: KeyPair
    private lateinit var parentId: String

    @Before
    fun setUp() {
        clearAll()
        RoleStore(context).choose(DeviceRole.CHILD)
        LocalDeviceId.useInTests(selfId.value)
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
    }

    @After
    fun tearDown() {
        LocalDeviceId.useInTests(null)
        clearAll()
        RoleStore(context).choose(DeviceRole.CHILD)
    }

    private fun clearAll() {
        FamilyData.forget(context)
        ContextRuleStore(context).rules = emptyList()
        ScheduleStore(context).schedules = emptyList()
        AutoApprovalStore(context).rules = emptyList()
        context.getSharedPreferences("policy_replication", Context.MODE_PRIVATE).edit { clear() }
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit { clear() }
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

    private fun deliverOps(ops: List<StateOp>): Boolean {
        val msg = SyncMessage(
            id = "ops-${UUID.randomUUID()}",
            type = SyncMessageType.STATE_OPS,
            sender = parentId,
            sentAt = Instant.now(),
            fields = mapOf("ops" to StateCodec.encodeOps(ops)),
            senderKey = Fingerprints.encodeKey(parentKeys.public.encoded),
            senderRole = SyncRole.PARENT,
            senderName = "Mum",
        )
        val signed = MessageSignatures.sign(RawSigner(parentKeys), SyncCodec.encode(msg))
        val envelope = MessageCrypto.seal(key, signed)
        return SyncReceiver(context, SyncPublisher(context)).receiveEnvelope(key, envelope)
    }

    private fun localR1() = ContextRule(
        id = "R1",
        name = "Original local rule",
        enabled = true,
        condition = Condition.Always,
        effect = RuleEffect.Block(),
        target = RuleTarget.Everything,
    )

    private fun localS1() = StoredSchedule(
        id = "S1",
        name = "Local schedule",
        days = setOf(1, 2, 3),
        startMinuteOfDay = 480,
        endMinuteOfDay = 600,
    )

    private fun localA1() = AutoApproval(
        id = "A1",
        name = "Local auto",
        enabled = true,
        maxAmount = 10.minutes,
        maxPerWindow = 2,
    )

    @Test
    fun `single webFilter field op never wipes local context rules schedules or auto approvals`() {
        val r1 = localR1()
        ContextRuleStore(context).rules = listOf(r1)
        val s1 = localS1()
        ScheduleStore(context).schedules = listOf(s1)
        val a1 = localA1()
        AutoApprovalStore(context).rules = listOf(a1)
        val state = ReplicatedStateStore(context)
        state.clearPending(state.pending)

        assertTrue(deliverOps(listOf(StateOp("policy/C1/webFilter/profile", "ADULT", 5L, parentId))))

        assertEquals("R1 must survive a webFilter-only policy op", listOf(r1), ContextRuleStore(context).rules)
        assertEquals("S1 must survive a webFilter-only policy op", listOf(s1), ScheduleStore(context).schedules)
        assertEquals("A1 must survive a webFilter-only policy op", listOf(a1), AutoApprovalStore(context).rules)
        assertFalse(state.pending.any { it.value == null })
    }

    @Test
    fun `sibling child policy ops never touch this child's local rule lists`() {
        val r1 = localR1()
        ContextRuleStore(context).rules = listOf(r1)
        val s1 = localS1()
        ScheduleStore(context).schedules = listOf(s1)
        val a1 = localA1()
        AutoApprovalStore(context).rules = listOf(a1)

        assertTrue(
            deliverOps(
                listOf(
                    StateOp("policy/C2/contextRules/other/name", "Sibling rule", 5L, parentId),
                    StateOp("policy/C2/schedules/other/name", "Sibling sched", 5L, parentId),
                ),
            ),
        )

        assertEquals(listOf(r1), ContextRuleStore(context).rules)
        assertEquals(listOf(s1), ScheduleStore(context).schedules)
        assertEquals(listOf(a1), AutoApprovalStore(context).rules)
    }

    @Test
    fun `half-arrived edit keeps existing local rule and batch straddling new rule only appears when complete`() {
        val r1 = localR1()
        ContextRuleStore(context).rules = listOf(r1)

        // Half 1: edit R1 missing target + new rule R2 missing name/target:
        assertTrue(
            deliverOps(
                listOf(
                    StateOp("policy/C1/contextRules/R1/name", "Updated name", 10L, parentId),
                    StateOp("policy/C1/contextRules/R2/condition", ContextRuleCodec.encodeConditionToString(Condition.Always), 11L, parentId),
                ),
            ),
        )
        // R1: decoded fields still complete? R1 had name, condition, effect, target already in replica? Only name in replica so far -> incomplete -> local R1 unchanged!
        assertEquals("incomplete R1 must keep complete local version", listOf(r1), ContextRuleStore(context).rules)
        assertFalse("incomplete R2 must not be enforced", ContextRuleStore(context).rules.any { it.id == "R2" })

        // Half 2: deliver remaining fields for R1 and R2:
        assertTrue(
            deliverOps(
                listOf(
                    StateOp("policy/C1/contextRules/R1/condition", ContextRuleCodec.encodeConditionToString(Condition.Always), 12L, parentId),
                    StateOp("policy/C1/contextRules/R1/effect", ContextRuleCodec.encodeEffectToString(RuleEffect.Block()), 12L, parentId),
                    StateOp("policy/C1/contextRules/R1/target", ContextRuleCodec.encodeTargetToString(RuleTarget.Everything), 12L, parentId),
                    StateOp("policy/C1/contextRules/R2/name", "Rule two", 12L, parentId),
                    StateOp("policy/C1/contextRules/R2/effect", ContextRuleCodec.encodeEffectToString(RuleEffect.Block()), 12L, parentId),
                    StateOp("policy/C1/contextRules/R2/target", ContextRuleCodec.encodeTargetToString(RuleTarget.Everything), 12L, parentId),
                ),
            ),
        )

        val rules = ContextRuleStore(context).rules
        assertEquals("Updated name", rules.first { it.id == "R1" }.name)
        assertEquals("Rule two", rules.first { it.id == "R2" }.name)
        assertTrue(rules.first { it.id == "R2" }.condition == Condition.Always)
        assertNull(ReplicatedStateStore(context).value("policy/C1/contextRules/R1/deleted"))
        assertFalse(ReplicatedStateStore(context).pending.any { it.path.endsWith("/deleted") })
    }

    @Test
    fun `explicit deleted marker removes only that record and keeps local-only siblings`() {
        val r1 = localR1()
        val keep = localR1().copy(id = "Rkeep", name = "Keep me")
        ContextRuleStore(context).rules = listOf(r1, keep)

        assertTrue(
            deliverOps(
                listOf(
                    StateOp("policy/C1/contextRules/R1/deleted", "1700000000", 20L, parentId),
                ),
            ),
        )
        assertEquals(listOf("Rkeep"), ContextRuleStore(context).rules.map { it.id })
    }
}
