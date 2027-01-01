package dev.schrammel.protego_parentis.ui

import android.app.Activity
import android.content.DialogInterface
import android.content.Intent
import android.widget.Button
import androidx.activity.result.ActivityResultLauncher
import androidx.appcompat.app.AlertDialog
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.model.CategoryId
import dev.schrammel.protego_parentis.model.Condition
import dev.schrammel.protego_parentis.model.ContextRule
import dev.schrammel.protego_parentis.model.PackageName
import dev.schrammel.protego_parentis.model.RuleAction
import dev.schrammel.protego_parentis.model.RuleEffect
import dev.schrammel.protego_parentis.model.RuleTarget
import dev.schrammel.protego_parentis.rules.ContextRuleStore
import dev.schrammel.protego_parentis.rules.LocalPolicyStore
import dev.schrammel.protego_parentis.rules.StoredCategory
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.ParentSession
import dev.schrammel.protego_parentis.security.RoleStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast

/** #435: AppPicker cancels on Back/Cancel; target pickers never turn cancel or empty picks into Everything. */
@RunWith(RobolectricTestRunner::class)
class AppPickerTargetCancelTest {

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
        LocalPolicyStore(context).categories = emptyList()
        LocalDeviceId.useInTests(null)
        ParentSession.lock()
    }

    private fun findButton(root: android.view.View, label: String): Button? {
        if (root is Button && root.text.toString() == label) return root
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) findButton(root.getChildAt(i), label)?.let { return it }
        }
        return null
    }

    @Test
    fun `AppPicker delivers RESULT_CANCELED on system Back, Cancel button and plain finish`() {
        // Back
        val backPicker = Robolectric.buildActivity(
            AppPickerActivity::class.java,
            AppPickerActivity.intent(context, "Pick", listOf("com.a")),
        ).setup().get()
        backPicker.onBackPressedDispatcher.onBackPressed()
        assertEquals(Activity.RESULT_CANCELED, shadowOf(backPicker).resultCode)

        // Cancel button
        val cancelPicker = Robolectric.buildActivity(
            AppPickerActivity::class.java,
            AppPickerActivity.intent(context, "Pick", listOf("com.a")),
        ).setup().get()
        findButton(cancelPicker.window.decorView, context.getString(android.R.string.cancel))!!.performClick()
        assertEquals(Activity.RESULT_CANCELED, shadowOf(cancelPicker).resultCode)

        // Plain finish without pressing OK must not synthesize RESULT_OK.
        val plainPicker = Robolectric.buildActivity(
            AppPickerActivity::class.java,
            AppPickerActivity.intent(context, "Pick", listOf("com.a")),
        ).setup().get()
        plainPicker.finish()
        assertEquals(Activity.RESULT_CANCELED, shadowOf(plainPicker).resultCode)
    }

    @Test
    fun `AppPicker explicit OK delivers RESULT_OK with selection and selection survives recreation`() {
        val controller = Robolectric.buildActivity(
            AppPickerActivity::class.java,
            AppPickerActivity.intent(context, "Pick", listOf("com.a")),
        ).setup()
        val picker = controller.get()

        // Toggle a selection into private `selected` and recreate via config change.
        val selField = AppPickerActivity::class.java.getDeclaredField("selected").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (selField.get(picker) as MutableSet<String>) += "com.toggled"

        val recreated = controller.configurationChange().get()
        val ok = findButton(recreated.window.decorView, context.getString(android.R.string.ok))!!
        assertTrue("OK button must be enabled after unlock", ok.isEnabled)
        ok.performClick()

        assertEquals(Activity.RESULT_OK, shadowOf(recreated).resultCode)
        val returned = AppPickerActivity.resultFrom(shadowOf(recreated).resultIntent)
        assertTrue(returned.contains("com.a") && returned.contains("com.toggled"))
    }

    private fun readDraftTarget(activity: ContextRuleEditActivity): RuleTarget {
        val f = ContextRuleEditActivity::class.java.getDeclaredField("actions").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return (f.get(activity) as List<RuleAction>).first().target
    }

    @Test
    fun `cancelling AppPicker for exception target leaves existing target unchanged`() {
        val originalTarget = RuleTarget.EverythingExcept(setOf(PackageName("com.keep")))
        ContextRuleStore(context).upsert(ContextRule("r", "Rule", true, Condition.Always, RuleEffect.Block(), originalTarget))
        val activity = Robolectric.buildActivity(
            ContextRuleEditActivity::class.java,
            ContextRuleEditActivity.intent(context, "r"),
        ).setup().get()

        // Set pickingForAction/pickingExcept and launch the actual registered launcher.
        ContextRuleEditActivity::class.java.getDeclaredField("pickingForAction").apply { isAccessible = true }.setInt(activity, 0)
        ContextRuleEditActivity::class.java.getDeclaredField("pickingExcept").apply { isAccessible = true }.setBoolean(activity, true)
        @Suppress("UNCHECKED_CAST")
        val launcher = ContextRuleEditActivity::class.java.getDeclaredField("pickApps").apply { isAccessible = true }
            .get(activity) as ActivityResultLauncher<Intent>
        launcher.launch(AppPickerActivity.intent(context, "Except", listOf("com.keep")))

        val pending = shadowOf(activity).nextStartedActivityForResult
        shadowOf(activity).receiveResult(pending.intent, Activity.RESULT_CANCELED, null)

        assertEquals(originalTarget, readDraftTarget(activity))
    }

    @Test
    fun `empty RESULT_OK pick for exception or normal target warns and keeps prior target`() {
        val originalTarget = RuleTarget.EverythingExcept(setOf(PackageName("com.keep")))
        ContextRuleStore(context).upsert(ContextRule("r", "Rule", true, Condition.Always, RuleEffect.Block(), originalTarget))
        val activity = Robolectric.buildActivity(
            ContextRuleEditActivity::class.java,
            ContextRuleEditActivity.intent(context, "r"),
        ).setup().get()

        ContextRuleEditActivity::class.java.getDeclaredField("pickingForAction").apply { isAccessible = true }.setInt(activity, 0)
        ContextRuleEditActivity::class.java.getDeclaredField("pickingExcept").apply { isAccessible = true }.setBoolean(activity, true)
        @Suppress("UNCHECKED_CAST")
        val launcher = ContextRuleEditActivity::class.java.getDeclaredField("pickApps").apply { isAccessible = true }
            .get(activity) as ActivityResultLauncher<Intent>
        launcher.launch(AppPickerActivity.intent(context, "Except", listOf("com.keep")))

        val emptyData = Intent().putStringArrayListExtra(AppPickerActivity.EXTRA_SELECTED, arrayListOf())
        val pending = shadowOf(activity).nextStartedActivityForResult
        shadowOf(activity).receiveResult(pending.intent, Activity.RESULT_OK, emptyData)

        assertEquals(originalTarget, readDraftTarget(activity))
        assertEquals(context.getString(R.string.context_pick_at_least_one), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `empty category pick guard refuses widening categories to Everything`() {
        val catTarget = RuleTarget.Categories(setOf(CategoryId("cat1")))
        org.junit.Assert.assertFalse(isValidCategoryTargetPick(emptyList(), catTarget))
        org.junit.Assert.assertTrue(isValidCategoryTargetPick(listOf("cat1"), catTarget))
        assertTrue(isValidCategoryTargetPick(emptyList(), RuleTarget.Apps(setOf(PackageName("com.a")))))
        assertTrue(isValidCategoryTargetPick(emptyList(), RuleTarget.Everything))
    }

    @Test
    fun `Cancel on category chooser keeps target unchanged`() {
        LocalPolicyStore(context).categories = listOf(
            StoredCategory(id = "cat1", name = "Games", limitMinutes = 0, packages = emptySet()),
        )
        val catTarget = RuleTarget.Categories(setOf(CategoryId("cat1")))
        ContextRuleStore(context).upsert(ContextRule("c", "Cat", true, Condition.Always, RuleEffect.Block(), catTarget))
        val activity = Robolectric.buildActivity(
            ContextRuleEditActivity::class.java,
            ContextRuleEditActivity.intent(context, "c"),
        ).setup().get()

        ContextRuleEditActivity::class.java.getDeclaredMethods()
            .single { it.name == "chooseCategories" && it.parameterCount == 1 }
            .apply { isAccessible = true }
            .invoke(activity, 0)

        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertEquals(catTarget, readDraftTarget(activity))
        assertEquals(false, dialog.isShowing)
    }
}
