package dev.schrammel.protego_parentis.ui

import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.model.AutoApproval
import dev.schrammel.protego_parentis.model.Condition
import dev.schrammel.protego_parentis.model.ContextRule
import dev.schrammel.protego_parentis.model.RuleEffect
import dev.schrammel.protego_parentis.model.RuleTarget
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.ParentSession
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.PolicyReplication
import dev.schrammel.protego_parentis.sync.RosterStore
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.Vouch
import dev.schrammel.protego_parentis.ui.rules.autoApprovalRuleStore
import dev.schrammel.protego_parentis.ui.rules.delete
import dev.schrammel.protego_parentis.ui.rules.deleteCategory
import dev.schrammel.protego_parentis.ui.rules.policyRuleStore
import dev.schrammel.protego_parentis.ui.rules.RuleScope
import dev.schrammel.protego_parentis.ui.rules.contextRuleRuleStore
import dev.schrammel.protego_parentis.ui.rules.upsert
import kotlin.time.Duration.Companion.minutes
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
import org.robolectric.shadows.ShadowToast

/** #417: a refused remote write must never be toasted 'Sent', audited as done, or close the editor. */
@RunWith(RobolectricTestRunner::class)
class RuleWriteRefusalTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val childId = DeviceId("CHILD1")

    @Before
    fun setUp() {
        LocalDeviceId.useInTests("PARENTPHONE")
        RoleStore(context).choose(DeviceRole.PARENT)
        RosterStore(context).enrol(
            Vouch(id = childId, name = "Kid", role = SyncRole.CHILD, publicKey = "key"),
        )
        ParentSession.unlock()
        PolicyReplication(context).writeContextRules(
            listOf(ContextRule("r1", "Before", true, Condition.Always, RuleEffect.Block(), RuleTarget.Apps(setOf(dev.schrammel.protego_parentis.model.PackageName("com.example.app"))))),
            childId,
        )
        PolicyReplication(context).writeAutoApprovals(
            listOf(AutoApproval(id = "a1", name = "Auto", enabled = true, maxAmount = 15.minutes, maxPerWindow = 2)),
            childId,
        )
    }

    @After
    fun tearDown() {
        LocalDeviceId.useInTests(null)
        RosterStore(context).forgetAll()
        ParentSession.lock()
        RoleStore(context).choose(DeviceRole.CHILD)
    }

    @Test
    fun `context rule upsert and delete return false when identity is missing and leave the ruleset untouched`() {
        LocalDeviceId.useInTests(null)
        val store = contextRuleRuleStore(context, RuleScope(childId, isOwnDevice = false))
        assertFalse(store.upsert(ContextRule("r2", "New", true, Condition.Always, RuleEffect.Block(), RuleTarget.Everything)))
        assertFalse(store.delete("r1"))
        assertEquals(listOf("r1"), PolicyReplication(context).readContextRules(childId).map { it.id })
        assertEquals("Before", PolicyReplication(context).readContextRules(childId).single().name)
    }

    @Test
    fun `ContextRuleEditActivity keeps the editor open and shows failure toast when save is refused`() {
        LocalDeviceId.useInTests(null)
        val activity = Robolectric.buildActivity(
            ContextRuleEditActivity::class.java,
            ContextRuleEditActivity.intent(context, "r1", childId),
        ).setup().get()

        val m = ContextRuleEditActivity::class.java.declaredMethods.single { it.name == "saveAdvanced" }
        m.isAccessible = true
        m.invoke(activity)

        assertFalse("refused save must not close the editor", activity.isFinishing)
        assertEquals(context.getString(R.string.app_limits_save_failed), ShadowToast.getTextOfLatestToast())
        assertEquals("Before", PolicyReplication(context).readContextRules(childId).single { it.id == "r1" }.name)

        val d = ContextRuleEditActivity::class.java.declaredMethods.single { it.name == "delete" }
        d.isAccessible = true
        d.invoke(activity)
        assertFalse("refused delete must not close the editor", activity.isFinishing)
        assertTrue(PolicyReplication(context).readContextRules(childId).any { it.id == "r1" })
    }

    @Test
    fun `ContextRulesActivity toggleEnabled does not persist a refused toggle`() {
        LocalDeviceId.useInTests(null)
        val activity = Robolectric.buildActivity(
            ContextRulesActivity::class.java,
            ContextRulesActivity.intent(context, childId),
        ).setup().get()

        val rule = PolicyReplication(context).readContextRules(childId).single { it.id == "r1" }
        val m = ContextRulesActivity::class.java.declaredMethods.single { it.name == "toggleEnabled" }
        m.isAccessible = true
        m.invoke(activity, rule, false)

        assertTrue(PolicyReplication(context).readContextRules(childId).single { it.id == "r1" }.enabled)
        assertEquals(context.getString(R.string.app_limits_save_failed), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `AutoApprovalRuleStore refuses remote writes without identity and AutoApprovalActivity does not report them as saved`() {
        LocalDeviceId.useInTests(null)
        val scope = RuleScope(childId, isOwnDevice = false)
        val store = autoApprovalRuleStore(context, scope)
        assertFalse(store.upsert(AutoApproval(id = "a2", name = "New", enabled = true, maxAmount = 20.minutes, maxPerWindow = 1)))
        assertFalse(store.delete("a1"))
        assertEquals(listOf("a1"), PolicyReplication(context).readAutoApprovals(childId).map { it.id })

        val activity = Robolectric.buildActivity(
            AutoApprovalEditActivity::class.java,
            AutoApprovalEditActivity.intent(context, "a1", childId),
        ).setup().get()
        val m = AutoApprovalEditActivity::class.java.declaredMethods.single { it.name == "save" }
        m.isAccessible = true
        m.invoke(activity)
        assertFalse(activity.isFinishing)
        assertEquals(context.getString(R.string.app_limits_save_failed), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `remote category delete refuses both writes when identity is missing`() {
        LocalDeviceId.useInTests(null)
        val scope = RuleScope(childId, isOwnDevice = false)
        assertFalse(policyRuleStore(context, scope).deleteCategory("games"))
        assertFalse(contextRuleRuleStore(context, scope).delete("migrated-category-budget-games"))
    }

    @Test
    fun `a valid remote write still returns true and stores`() {
        // Sanity control: with identity intact, writes succeed so refusals above are not vacuous.
        assertTrue(contextRuleRuleStore(context, RuleScope(childId, isOwnDevice = false)).upsert(
            ContextRule("r3", "Allowed", true, Condition.Always, RuleEffect.Block(), RuleTarget.Everything),
        ))
        assertTrue(autoApprovalRuleStore(context, RuleScope(childId, isOwnDevice = false)).delete("a1"))
    }
}
