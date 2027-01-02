package dev.schrammel.protego_parentis.ui

import android.view.View
import android.widget.TextView
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.model.Condition
import dev.schrammel.protego_parentis.model.ContextRule
import dev.schrammel.protego_parentis.model.PackageName
import dev.schrammel.protego_parentis.model.RuleEffect
import dev.schrammel.protego_parentis.model.RuleTarget
import dev.schrammel.protego_parentis.model.WeeklyBudget
import dev.schrammel.protego_parentis.rules.ContextRuleStore
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.ParentSession
import dev.schrammel.protego_parentis.security.RoleStore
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
import kotlin.time.Duration.Companion.minutes

/** #419 UI pins: editor blocks the EverythingExcept + SetBudget pairing at pick time and save time. */
@RunWith(RobolectricTestRunner::class)
class ContextRuleBudgetTargetTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val except = RuleTarget.EverythingExcept(setOf(PackageName("com.example.except")))

    @Before
    fun setUp() {
        RoleStore(context).choose(DeviceRole.CHILD)
        LocalDeviceId.useInTests("THISPHONE")
        ParentSession.unlock()
        ContextRuleStore(context).rules = emptyList()
    }

    @After
    fun tearDown() {
        ContextRuleStore(context).rules = emptyList()
        LocalDeviceId.useInTests(null)
        ParentSession.lock()
    }

    private fun launchWith(rule: ContextRule): ContextRuleEditActivity {
        ContextRuleStore(context).upsert(rule)
        return Robolectric.buildActivity(
            ContextRuleEditActivity::class.java,
            ContextRuleEditActivity.intent(context, rule.id),
        ).setup().get()
    }

    @Suppress("UNCHECKED_CAST")
    private fun privateCall(activity: ContextRuleEditActivity, name: String, vararg args: Any?) {
        val method = ContextRuleEditActivity::class.java.declaredMethods.single {
            it.name == name && it.parameterCount == args.size
        }
        method.isAccessible = true
        method.invoke(activity, *args)
    }

    private fun allText(root: View): List<String> {
        val out = mutableListOf<String>()
        if (root is TextView) out += root.text.toString()
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) out += allText(root.getChildAt(i))
        }
        return out
    }

    @Test
    fun `switching a rule's effect to SetBudget normalizes an EverythingExcept target to Everything`() {
        val activity = launchWith(ContextRule("r1", "Rule", true, Condition.Always, RuleEffect.Block(), except))
        val budget = RuleEffect.SetBudget(WeeklyBudget.flat(60.minutes))

        privateCall(activity, "setEffect", 0, budget)

        val savedDraft = activity.javaClass.getDeclaredField("actions").let {
            it.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            (it.get(activity) as List<dev.schrammel.protego_parentis.model.RuleAction>).single()
        }
        assertEquals(budget, savedDraft.effect)
        assertEquals(RuleTarget.Everything, savedDraft.target)
    }

    @Test
    fun `setting EverythingExcept on a budget rule is refused with a reason and keeps the old target`() {
        val budget = RuleEffect.SetBudget(WeeklyBudget.flat(60.minutes))
        val activity = launchWith(ContextRule("r2", "Budget", true, Condition.Always, budget, RuleTarget.Everything))

        privateCall(activity, "setTarget", 0, except)

        assertEquals(
            context.getString(R.string.context_budget_target_invalid),
            ShadowToast.getTextOfLatestToast(),
        )
        privateCall(activity, "saveAdvanced")
        val stored = ContextRuleStore(context).rules.single { it.id == "r2" }
        assertEquals(RuleTarget.Everything, stored.target)
    }

    @Test
    fun `chooseTarget menu offers Everything except for Block rules but not for budget rules`() {
        val optionLabel = context.getString(R.string.context_choose_everything_except)

        val blockActivity = launchWith(ContextRule("b", "B", true, Condition.Always, RuleEffect.Block(), RuleTarget.Everything))
        privateCall(blockActivity, "chooseTarget", 0)
        val blockDialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val blockItems = menuItemLabels(blockDialog)
        org.junit.Assert.assertTrue("Block rules must still offer $optionLabel: $blockItems", optionLabel in blockItems)
        blockDialog.dismiss()

        val budgetActivity = launchWith(
            ContextRule("c", "C", true, Condition.Always, RuleEffect.SetBudget(WeeklyBudget.flat(60.minutes)), RuleTarget.Everything),
        )
        privateCall(budgetActivity, "chooseTarget", 0)
        val budgetDialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val budgetItems = menuItemLabels(budgetDialog)
        assertTrue("budget rules must not offer $optionLabel: $budgetItems", optionLabel !in budgetItems)
    }

    private fun menuItemLabels(dialog: androidx.appcompat.app.AlertDialog): List<String> {
        val lv = dialog.listView
        if (lv != null && lv.adapter != null) {
            return (0 until lv.adapter.count).mapNotNull { i -> (lv.adapter.getItem(i) as? CharSequence)?.toString() }
        }
        return dialog.window?.decorView?.let { allText(it) } ?: emptyList()
    }

    @Test
    fun `legacy stored noop budget rule refuses to re-save silently and warns`() {
        val bad = ContextRule("legacy", "Legacy", true, Condition.Always, RuleEffect.SetBudget(WeeklyBudget.flat(60.minutes)), except)
        val activity = launchWith(bad)
        ContextRuleStore(context).upsert(bad.copy(name = "Original"))

        // Ensure name is non-blank (it is "Legacy"), trigger Save button.
        privateCall(activity, "saveAdvanced")

        assertEquals(context.getString(R.string.context_budget_target_invalid), ShadowToast.getTextOfLatestToast())
        assertFalse(activity.isFinishing)
        assertEquals("Original", ContextRuleStore(context).rules.single { it.id == "legacy" }.name)
    }
}
