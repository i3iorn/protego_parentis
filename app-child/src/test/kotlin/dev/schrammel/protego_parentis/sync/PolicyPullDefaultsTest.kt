package dev.schrammel.protego_parentis.sync

import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.model.BrowserPolicy
import dev.schrammel.protego_parentis.model.Condition
import dev.schrammel.protego_parentis.model.ContextRule
import dev.schrammel.protego_parentis.model.DailyGoal
import dev.schrammel.protego_parentis.model.RuleEffect
import dev.schrammel.protego_parentis.model.RuleTarget
import dev.schrammel.protego_parentis.rules.ContextRuleCodec
import dev.schrammel.protego_parentis.rules.DnsProfile
import dev.schrammel.protego_parentis.rules.Feature
import dev.schrammel.protego_parentis.rules.LocalPolicyStore
import dev.schrammel.protego_parentis.rules.snapshot
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.FamilyTransport
import dev.schrammel.protego_parentis.sync.core.Fingerprints
import dev.schrammel.protego_parentis.sync.core.MessageCrypto
import dev.schrammel.protego_parentis.sync.core.MessageSignatures
import dev.schrammel.protego_parentis.sync.core.PollBatch
import dev.schrammel.protego_parentis.sync.core.PollCursor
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
import kotlin.time.Duration.Companion.minutes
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
class PolicyPullDefaultsTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val topic = "policy-pull-safe"
    private val passphrase = "policy pull passphrase words"
    private val key: SyncKey = MessageCrypto.deriveKey(passphrase, topic)
    private val childId = DeviceId("THISPHONE")
    private lateinit var parentKeys: KeyPair
    private lateinit var parentId: String

    @Before
    fun setUp() {
        clearAll()
        RoleStore(context).choose(DeviceRole.CHILD)
        LocalDeviceId.useInTests(childId.value)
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
        Transports.useFactoryForTests(null)
        LocalDeviceId.useInTests(null)
        clearAll()
        RoleStore(context).choose(DeviceRole.CHILD)
    }

    private fun clearAll() {
        FamilyData.forget(context)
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

    private fun seedNonDefaultLocal(): LocalPolicyStore {
        val store = LocalPolicyStore(context)
        store.dailyLimitMinutes = 120
        store.blockedPackages = setOf("com.example.blocked")
        store.webFilterProfile = DnsProfile.ADULT
        store.browserPolicy = BrowserPolicy(forceSafeSearch = true, restrictYouTube = true)
        store.goal = DailyGoal(enabled = true, maxUsage = 45.minutes, prize = "Cinema", effectiveFrom = java.time.LocalDate.now())
        store.disabledFeatures = setOf(Feature.CHAT)
        return store
    }

    private fun deliverOps(ops: List<StateOp>) {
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
        val ok = SyncReceiver(context, SyncPublisher(context)).receiveEnvelope(key, envelope)
        assertTrue("STATE_OPS envelope should be admitted and applied", ok)
    }

    private fun runEndOfPollKeepReplicaCurrent() {
        Transports.useFactoryForTests {
            object : FamilyTransport {
                override val kind: TransportKind = TransportKind.NTFY
                override val maxEnvelopeChars: Int = 3800
                override fun publish(envelope: String) = TransportResult.Ok(Unit)
                override fun poll(since: Instant) = TransportResult.Ok(emptyList<String>())
                override fun pollBatch(cursor: PollCursor) = TransportResult.Ok(PollBatch(emptyList()))
            }
        }
        val latch = CountDownLatch(1)
        SyncReceiver(context, SyncPublisher(context, RawSigner(keyPair()))).pollNow { latch.countDown() }
        assertTrue(latch.await(15, TimeUnit.SECONDS))
    }

    @Test
    fun `partial replica op never overwrites untouched local policy with defaults or tombstones them back`() {
        val store = seedNonDefaultLocal()
        val beforeVersion = store.version
        val state = ReplicatedStateStore(context)
        state.clearPending(state.pending)

        val rule = ContextRule(
            id = "rule-from-parent",
            name = "Homework",
            enabled = true,
            condition = Condition.Always,
            effect = RuleEffect.Block(),
            target = RuleTarget.Everything,
        )
        // Deliver ONLY contextRules ops — replica has NO dailyLimit/webFilter/goal/blockedPackages registers.
        deliverOps(
            listOf(
                StateOp("policy/THISPHONE/contextRules/rule-from-parent/name", rule.name, 5L, parentId),
                StateOp("policy/THISPHONE/contextRules/rule-from-parent/enabled", "true", 5L, parentId),
                StateOp(
                    "policy/THISPHONE/contextRules/rule-from-parent/condition",
                    ContextRuleCodec.encodeConditionToString(rule.condition),
                    5L,
                    parentId,
                ),
                StateOp(
                    "policy/THISPHONE/contextRules/rule-from-parent/effect",
                    ContextRuleCodec.encodeEffectToString(RuleEffect.Block()),
                    5L,
                    parentId,
                ),
                StateOp(
                    "policy/THISPHONE/contextRules/rule-from-parent/target",
                    ContextRuleCodec.encodeTargetToString(RuleTarget.Everything),
                    5L,
                    parentId,
                ),
            ),
        )

        assertEquals(120, store.dailyLimitMinutes)
        assertEquals(DnsProfile.ADULT, store.webFilterProfile)
        assertTrue(store.goal.enabled)
        assertEquals(setOf("com.example.blocked"), store.blockedPackages)
        assertTrue(Feature.CHAT in store.disabledFeatures)
        assertEquals("untouched local snapshot fields never bump local version", beforeVersion, store.version)

        runEndOfPollKeepReplicaCurrent()

        assertEquals(120, store.dailyLimitMinutes)
        assertEquals(DnsProfile.ADULT, store.webFilterProfile)
        assertTrue(store.goal.enabled)
        assertEquals(setOf("com.example.blocked"), store.blockedPackages)
        // End-of-poll push must not tombstone replica policy paths or push defaults:
        val postPushOps = state.pending
        assertFalse("no tombstone wipe-back from pull-driven version bump", postPushOps.any { it.value == null && it.path.startsWith("policy/THISPHONE/") })
        assertFalse("default dailyLimitMinutes=0 never pushed back", postPushOps.any { it.path == "policy/THISPHONE/dailyLimitMinutes" && it.value == "0" })
    }

    @Test
    fun `present dailyLimit scalar applies while absent webFilter and goal stay local`() {
        val store = seedNonDefaultLocal()
        deliverOps(listOf(StateOp("policy/THISPHONE/dailyLimitMinutes", "45", 5L, parentId)))

        assertEquals(45, store.dailyLimitMinutes)
        assertEquals("absent webFilter/profile must not reset local profile to OFF", DnsProfile.ADULT, store.webFilterProfile)
        assertTrue("absent goal/enabled must not set goalEnabled=false", store.goal.enabled)
    }

    @Test
    fun `identical replica snapshot pull leaves version unchanged and push queues zero ops`() {
        val store = seedNonDefaultLocal()
        val policy = PolicyReplication(context)
        policy.pushFromLocalPolicy(childId)
        val state = ReplicatedStateStore(context)
        state.clearPending(state.pending)

        val versionBefore = store.version
        policy.pullIntoLocalPolicy(childId)

        assertEquals("identical pull must not bump LocalPolicyStore.version", versionBefore, store.version)
        assertTrue("push after identical pull must queue zero ops", policy.pushFromLocalPolicy(childId).isEmpty())
        assertTrue(state.pending.isEmpty())
    }
}
