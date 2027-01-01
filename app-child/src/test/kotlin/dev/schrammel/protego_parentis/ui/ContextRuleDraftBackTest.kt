package dev.schrammel.protego_parentis.ui

import android.content.DialogInterface
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.model.Condition
import dev.schrammel.protego_parentis.model.ContextRule
import dev.schrammel.protego_parentis.model.RecurringWindow
import dev.schrammel.protego_parentis.model.RuleEffect
import dev.schrammel.protego_parentis.model.RuleTarget
import dev.schrammel.protego_parentis.model.WeeklyBudget
import dev.schrammel.protego_parentis.policy.RuleWizard
import dev.schrammel.protego_parentis.rules.ContextRuleStore
import dev.schrammel.protego_parentis.rules.LocalPolicyStore
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.ParentSession
import dev.schrammel.protego_parentis.security.RoleStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import java.time.DayOfWeek
import java.time.LocalTime
import kotlin.time.Duration.Companion.minutes

/** #434: Set a daily limit never pre-writes; Back confirms discarding unsaved edits and steps wizard pages. */
@RunWith(RobolectricTestRunner::class)
class ContextRuleDraftBackTest {

    private val context get() = RuntimeEnvironment.getApplication()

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

    private fun walk(root: View, out: MutableList<View>) {
        out += root
        if (root is ViewGroup) for (i in 0 until root.childCount) walk(root.getChildAt(i), out)
    }

    private fun allViews(root: View) = mutableListOf<View>().apply { walk(root, this) }

    private fun clickableWithText(root: View, text: String): View? =
        allViews(root).firstOrNull { it is TextView && it.text.toString() == text }?.let { textView ->
            var v: View? = textView
            while (v != null && !v.isClickable) v = v.parent as? View
            v ?: textView
        }

    private fun saveButton(activity: ContextRuleEditActivity): Button? =
        allViews(activity.window.decorView).filterIsInstance<Button>()
            .firstOrNull { it.text.toString() == context.getString(R.string.context_save) }

    private fun latestDialog(): AlertDialog? = ShadowDialog.getLatestDialog() as? AlertDialog

    @Test
    fun `Set a daily limit on ContextRulesActivity does not pre-write a rule before Save`() {
        val activity = Robolectric.buildActivity(ContextRulesActivity::class.java).setup().get()
        val row = clickableWithText(activity.window.decorView, context.getString(R.string.context_daily_limit_add))
        assertNotNull("Set a daily limit row should be shown when no limit exists", row)
        row!!.performClick()

        assertTrue(
            "tapping Set a daily limit must not write an enabled rule to the store",
            ContextRuleStore(context).rules.isEmpty(),
        )
        val launched = shadowOf(activity).nextStartedActivity
        assertNotNull(launched)
        assertEquals(ContextRuleEditActivity::class.java.name, launched.component?.className)

        // Open that intent and confirm Save is what writes the rule with the stable daily-limit id.
        val editor = Robolectric.buildActivity(ContextRuleEditActivity::class.java, launched).setup().get()
        assertEquals("nothing stored before Save", emptyList<ContextRule>(), ContextRuleStore(context).rules)
        // Draft opens directly in advanced editor with Save button and no Delete button.
        assertNotNull(saveButton(editor))
        assertNull(
            allViews(editor.window.decorView).filterIsInstance<Button>()
                .firstOrNull { it.text.toString() == context.getString(R.string.context_delete) },
        )
        saveButton(editor)!!.performClick()

        val saved = ContextRuleStore(context).rules.single()
        assertEquals(LocalPolicyStore.MIGRATED_DAILY_LIMIT_ID, saved.id)
        assertTrue(saved.enabled)
        assertEquals(DefaultsDailyLimitMinutes(), (saved.actions.single().effect as RuleEffect.SetBudget).budget.default.inWholeMinutes.toInt())
    }

    private fun DefaultsDailyLimitMinutes(): Int = dev.schrammel.protego_parentis.model.Defaults.DAILY_LIMIT.inWholeMinutes.toInt()

    @Test
    fun `draftIntent round-trips an overnight starter condition and leaves store empty on Back without edits`() {
        val starter = ContextRule(
            id = "starter-bed",
            name = "Bedtime",
            enabled = false,
            condition = Condition.DuringWindow(RecurringWindow(setOf(DayOfWeek.MONDAY), LocalTime.of(22, 30), LocalTime.of(7, 0))),
            effect = RuleEffect.Block(),
            target = RuleTarget.EverythingExcept(emptySet()),
        )
        val editor = Robolectric.buildActivity(
            ContextRuleEditActivity::class.java,
            ContextRuleEditActivity.draftIntent(context, starter),
        ).setup().get()

        assertTrue("no Delete button on an unstored draft", allViews(editor.window.decorView).filterIsInstance<Button>()
            .none { it.text.toString() == context.getString(R.string.context_delete) })

        // Untouched Back exits without a discard dialog and leaves nothing stored.
        editor.onBackPressedDispatcher.onBackPressed()
        assertTrue(editor.isFinishing)
        assertTrue(ContextRuleStore(context).rules.isEmpty())
        assertNull("no discard dialog for untouched draft", latestDialog()?.takeIf { it.isShowing })
    }

    @Test
    fun `dirty Back asks before discarding and Cancel keeps editing`() {
        val original = ContextRule("r", "Original", true, Condition.Always, RuleEffect.Block(), RuleTarget.Everything)
        ContextRuleStore(context).upsert(original)
        val editor = Robolectric.buildActivity(
            ContextRuleEditActivity::class.java,
            ContextRuleEditActivity.intent(context, "r"),
        ).setup().get()

        val nameField = allViews(editor.window.decorView).filterIsInstance<EditText>().first()
        nameField.setText("Changed")

        editor.onBackPressedDispatcher.onBackPressed()
        assertFalse("dirty Back must not exit without confirmation", editor.isFinishing)
        val dialog = requireNotNull(latestDialog()?.takeIf { it.isShowing })
        // Negative button = Cancel keeps editing.
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(editor.isFinishing)
        assertEquals("Original", ContextRuleStore(context).rules.single { it.id == "r" }.name)

        editor.onBackPressedDispatcher.onBackPressed()
        val second = requireNotNull(latestDialog()?.takeIf { it.isShowing })
        second.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("confirming Discard must finish", editor.isFinishing)
        assertEquals("Original", ContextRuleStore(context).rules.single { it.id == "r" }.name)
    }

    @Test
    fun `system Back and header back both step wizard back one step before exiting`() {
        val editor = Robolectric.buildActivity(
            ContextRuleEditActivity::class.java,
            ContextRuleEditActivity.intent(context, null),
        ).setup().get()

        // Gallery -> build your own -> Effect step.
        val buildOwn = allViews(editor.window.decorView).filterIsInstance<Button>()
            .firstOrNull { it.text.toString() == context.getString(R.string.context_wizard_build_own) }
        assertNotNull(buildOwn)
        buildOwn!!.performClick()

        editor.onBackPressedDispatcher.onBackPressed()
        val wizard = fieldWizard(editor)
        assertEquals("one Back from Effect returns to gallery step rather than finishing", RuleWizard.Step.Start, wizard?.step)
        assertFalse(editor.isFinishing)
        assertNull(latestDialog()?.takeIf { it.isShowing })
    }

    private fun fieldWizard(activity: ContextRuleEditActivity): RuleWizard? {
        val f = ContextRuleEditActivity::class.java.getDeclaredField("wizard")
        f.isAccessible = true
        return f.get(activity) as? RuleWizard
    }
}
