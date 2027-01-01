package dev.schrammel.protego_parentis.policy

import dev.schrammel.protego_parentis.model.Condition
import dev.schrammel.protego_parentis.model.ContextRule
import dev.schrammel.protego_parentis.model.DeviceContext
import dev.schrammel.protego_parentis.model.PackageName
import dev.schrammel.protego_parentis.model.RuleAction
import dev.schrammel.protego_parentis.model.RuleEffect
import dev.schrammel.protego_parentis.model.RuleTarget
import dev.schrammel.protego_parentis.model.WeeklyBudget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZonedDateTime
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** #419: a SetBudget on EverythingExcept must never be offered, saved or shown as actively enforcing. */
class BudgetTargetValidationTest {

    private val at: ZonedDateTime = ZonedDateTime.parse("2026-10-12T15:00:00Z")
    private val installed = setOf(PackageName("com.example.a"), PackageName("com.example.b"))
    private val except = RuleTarget.EverythingExcept(setOf(PackageName("com.example.a")))

    private fun budget(minutes: Int = 60) = RuleEffect.SetBudget(WeeklyBudget.flat(minutes.minutes))

    private fun eval(rules: List<ContextRule>) = ContextRules.evaluate(
        rules = rules,
        context = DeviceContext(),
        hierarchy = CategoryHierarchy.resolve(emptyList()),
        installedPackages = installed,
        now = at,
        deviceUsage = Duration.ZERO,
    )

    @Test
    fun `SetBudget on EverythingExcept sets no pool and is not reported in activeRules`() {
        val rule = ContextRule("b1", "Bad budget", true, Condition.Always, budget(), except)
        val outcome = eval(listOf(rule))

        assertNull(outcome.deviceBudget)
        assertTrue(outcome.appBudgets.isEmpty())
        assertTrue(outcome.categoryBudgets.isEmpty())
        assertTrue("a budget that limits nothing must not light up 'Active now'", outcome.activeRules.isEmpty())
        assertTrue(ContextRuleAuthoring.hasUnsupportedBudgetTarget(rule))
    }

    @Test
    fun `SetBudget on named apps sets the app pool and stays in activeRules`() {
        val target = RuleTarget.Apps(setOf(PackageName("com.example.a")))
        val rule = ContextRule("ok", "Good budget", true, Condition.Always, budget(45), target)
        val outcome = eval(listOf(rule))

        assertEquals(45, outcome.appBudgets[PackageName("com.example.a")]?.default?.inWholeMinutes?.toInt())
        assertEquals(listOf("ok"), outcome.activeRules.map { it.id })
        assertFalse(ContextRuleAuthoring.hasUnsupportedBudgetTarget(rule))
    }

    @Test
    fun `a rule with a block action and a noop budget action still counts its block`() {
        val rule = ContextRule(
            id = "mixed",
            name = "Mixed",
            enabled = true,
            condition = Condition.Always,
            actions = listOf(RuleAction(RuleEffect.Block(), RuleTarget.Apps(installed.take(1).toSet())), RuleAction(budget(), except)),
        )
        val outcome = eval(listOf(rule))
        assertTrue(outcome.blocked.isNotEmpty())
        assertEquals(listOf("mixed"), outcome.activeRules.map { it.id })
    }

    @Test
    fun `RuleWizard refuses EverythingExcept with a budget in both orderings`() {
        // Effect chosen before target: choosing EverythingExcept is refused.
        val w1 = RuleWizard()
            .chooseEffect(budget())
            .chooseTarget(except)
            .chooseCondition(Condition.Always)
        assertEquals(null, w1.target)
        assertNull(w1.toRule("id", "Name", true))

        // Target chosen before effect: choosing SetBudget normalizes target to Everything.
        val w2 = RuleWizard()
            .chooseTarget(except)
            .chooseEffect(budget())
            .chooseCondition(Condition.Always)
        assertEquals(RuleTarget.Everything, w2.target)
        val built = requireNotNull(w2.toRule("id", "Name", true))
        assertEquals(RuleTarget.Everything, built.target)

        // Non-budget effect still allows EverythingExcept.
        val w3 = RuleWizard().chooseEffect(RuleEffect.Block()).chooseTarget(except)
        assertEquals(except, w3.target)
    }
}
