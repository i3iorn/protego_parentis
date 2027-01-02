package dev.schrammel.protego_parentis.sync

import android.app.NotificationManager
import dev.schrammel.protego_parentis.audit.Audit
import dev.schrammel.protego_parentis.diagnostics.DiagnosticEvent
import dev.schrammel.protego_parentis.diagnostics.Diagnostics
import dev.schrammel.protego_parentis.enforcement.EnforcementService
import dev.schrammel.protego_parentis.enforcement.RequestNotifier
import dev.schrammel.protego_parentis.model.AuditAction
import dev.schrammel.protego_parentis.model.Condition
import dev.schrammel.protego_parentis.model.GrantTarget
import dev.schrammel.protego_parentis.model.PackageName
import dev.schrammel.protego_parentis.model.RuleEffect
import dev.schrammel.protego_parentis.model.RuleTarget
import dev.schrammel.protego_parentis.rules.ContextRuleStore
import dev.schrammel.protego_parentis.rules.GrantStore
import dev.schrammel.protego_parentis.rules.LocalPolicyStore
import dev.schrammel.protego_parentis.rules.MigratedRuleIds
import dev.schrammel.protego_parentis.rules.snapshot
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_BLOCKED
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_MINUTES
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_PACKAGE
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_POLICY_JSON
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_TARGET
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_RECIPIENT_DEVICE
import dev.schrammel.protego_parentis.sync.core.SyncMessage
import dev.schrammel.protego_parentis.sync.core.SyncMessageType
import java.time.Instant
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * The child's phone acts on what a parent tells it directly — these handlers
 * replace the whole rule set, lock the screen and grant time, so each one's
 * write and its enforcement kick are pinned here (#281).
 *
 * The kick is counted through the started-service intents the installed
 * [dev.schrammel.protego_parentis.AppRegistry.ruleMutationSink] produces: a
 * duplicate kick costs a needless enforcement pass on every delivery, and a
 * missing one leaves the child's screen stale until the next tick. #277
 * removed duplicate kicks from these paths; these tests keep them out.
 */
@RunWith(RobolectricTestRunner::class)
class ChildCommandHandlerTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        LocalDeviceId.useInTests("receiving-device")
    }

    @After
    fun tearDown() {
        LocalDeviceId.useInTests(null)
    }

    private fun handler() = ChildCommandHandler(context, SyncPublisher(context), RequestNotifier(context))

    private fun enforcementStarts(): Int = shadowOf(context).allStartedServices.count {
        it.component?.className == EnforcementService::class.java.name
    }

    private fun command(type: SyncMessageType, fields: Map<String, String>) = SyncMessage(
        id = "m-${UUID.randomUUID()}",
        type = type,
        sender = "parent-phone",
        sentAt = Instant.now(),
        fields = fields,
    )

    private fun bonusMessage() = command(
        SyncMessageType.BONUS_GRANTED,
        mapOf(
            FIELD_MINUTES to "15",
            FIELD_TARGET to SyncTargets.encode(GrantTarget.Device),
        ),
    )

    private fun appDecisionMessage(blocked: Boolean, recipient: String? = null) = command(
        SyncMessageType.APP_DECIDED,
        buildMap {
            put(FIELD_PACKAGE, "com.example.new")
            put(FIELD_BLOCKED, blocked.toString())
            recipient?.let { put(FIELD_RECIPIENT_DEVICE, it) }
        },
    )

    private fun policyUpdateMessage(json: String) = command(
        SyncMessageType.POLICY_UPDATED,
        mapOf(FIELD_POLICY_JSON to json),
    )

    @Test
    fun `a lock command starts the enforcement service and records who did it`() {
        assertTrue(handler().applyLockNow())

        assertTrue(
            "the lock must reach the enforcement service, not end at the notification",
            shadowOf(context).allStartedServices.any {
                it.component?.className == EnforcementService::class.java.name &&
                    it.action == "dev.schrammel.protego_parentis.LOCK_NOW"
            },
        )
        Audit.awaitIdle()
        assertTrue(Audit.entries(context).any { it.action == AuditAction.DEVICE_LOCKED })
    }

    @Test
    fun `bonus time is granted, announced, and kicks enforcement exactly once`() {
        val kicksBefore = enforcementStarts()

        assertTrue(handler().applyBonus(bonusMessage()))

        assertEquals(
            "exactly one re-evaluation kick per grant",
            kicksBefore + 1,
            enforcementStarts(),
        )
        val granted = GrantStore(context).active(Instant.now())
            .filter { it.target == GrantTarget.Device }
            .sumOf { it.amount.inWholeMinutes }
        assertTrue("the grant must have been written", granted >= 15)
        val notifications = shadowOf(
            checkNotNull(context.getSystemService(NotificationManager::class.java)),
        ).allNotifications
        assertEquals("the child must be told, once", 1, notifications.size)
        Audit.awaitIdle()
        assertTrue(Audit.entries(context).any { it.action == AuditAction.BONUS_GRANTED })
    }

    @Test
    fun `an app decision writes the block and the ContextRule, and kicks enforcement exactly once`() {
        val kicksBefore = enforcementStarts()

        assertTrue(handler().applyAppDecision(appDecisionMessage(blocked = true)))

        assertEquals(
            "exactly one re-evaluation kick per decision",
            kicksBefore + 1,
            enforcementStarts(),
        )
        assertTrue("com.example.new" in LocalPolicyStore(context).blockedPackages)
        val rule = ContextRuleStore(context).rules
            .firstOrNull { it.id == MigratedRuleIds.appBlock(PackageName("com.example.new")) }
        assertNotNull("PolicyEngine enforces the block via ContextRules", rule)
        assertEquals(true, rule?.enabled)
        assertEquals(Condition.Always, rule?.condition)
        assertEquals(RuleEffect.Block(hidden = false), rule?.effect)
        val target = rule?.target
        if (target is RuleTarget.Apps) {
            assertEquals(setOf(PackageName("com.example.new")), target.packages)
        } else {
            throw AssertionError("expected an Apps target")
        }
        Audit.awaitIdle()
        assertTrue(Audit.entries(context).any { it.action == AuditAction.APP_BLOCK_CHANGED })
    }

    @Test
    fun `an app decision addressed to another child is not applied`() {
        val kicksBefore = enforcementStarts()

        assertFalse(
            handler().applyAppDecision(
                appDecisionMessage(blocked = true, recipient = "other-child"),
            ),
        )
        // Nothing changed on this phone: no block, no kick.
        assertEquals(kicksBefore, enforcementStarts())
        assertFalse("com.example.new" in LocalPolicyStore(context).blockedPackages)
    }

    @Test
    fun `a policy update based on any other version is refused and changes nothing`() {
        val store = LocalPolicyStore(context)
        store.dailyLimitMinutes = 20
        val stale = store.snapshot().copy(version = store.version + 1, dailyLimitMinutes = 999)
        val kicksBefore = enforcementStarts()

        val applied = handler().applyPolicyUpdate(policyUpdateMessage(stale.encode()))

        assertFalse("a stale push must not silently discard local edits", applied)
        assertEquals(20, store.dailyLimitMinutes)
        assertEquals("a refused update kicks nothing", kicksBefore, enforcementStarts())
        assertTrue(
            "the conflict must be diagnosable",
            Diagnostics.raw(context).contains(DiagnosticEvent.POLICY_UPDATE_CONFLICT.name),
        )
    }

    @Test
    fun `a policy update based on the current version is applied and kicks enforcement exactly once`() {
        val store = LocalPolicyStore(context)
        val current = store.snapshot().copy(version = store.version, dailyLimitMinutes = 45)
        val kicksBefore = enforcementStarts()

        assertTrue(handler().applyPolicyUpdate(policyUpdateMessage(current.encode())))

        assertEquals(45, store.dailyLimitMinutes)
        assertEquals(
            "applySnapshot is a transaction that kicks enforcement itself; the handler must not kick again",
            kicksBefore + 1,
            enforcementStarts(),
        )
        Audit.awaitIdle()
        assertTrue(Audit.entries(context).any { it.action == AuditAction.RULES_REPLACED })
    }
}
