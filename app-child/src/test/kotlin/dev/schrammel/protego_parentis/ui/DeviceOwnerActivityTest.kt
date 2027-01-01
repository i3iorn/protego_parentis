package dev.schrammel.protego_parentis.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.setup.ComplianceActivity
import dev.schrammel.protego_parentis.setup.DisclosureRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * The device-owner onboarding step: the phone being limited must be walked to
 * the grant, because without it nothing this app enforces is backed by the
 * system — and the failure shape is invisible (limits look on, nothing applies
 * them). The screen cannot grant it (Android forbids self-appointment), so
 * what the tests pin is what it *can* do: show the exact command, offer a
 * re-check, and continue setup either way.
 */
@RunWith(RobolectricTestRunner::class)
class DeviceOwnerActivityTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `a phone without the grant shows the exact command and a recheck`() {
        // Robolectric's DevicePolicyManager has no device owner, so the plain
        // activity is the not-granted branch.
        val activity = Robolectric.buildActivity(DeviceOwnerActivity::class.java).setup().get()

        assertTrue(findText(activity, activity.getString(R.string.owner_status_no)))
        assertTrue(findText(activity, "adb shell dpm set-device-owner dev.schrammel.protego_parentis/.dpc.DementorDeviceAdminReceiver"))
        assertNotNull(findButton(activity, activity.getString(R.string.owner_recheck)))
        assertNotNull(findButton(activity, activity.getString(R.string.owner_continue)))
        assertFalse(findText(activity, activity.getString(R.string.owner_status_yes)))
    }

    @Test
    fun `a granted phone shows the green banner and no command`() {
        val activity = Robolectric.buildActivity(GrantedDeviceOwnerActivity::class.java).setup().get()

        assertTrue(findText(activity, activity.getString(R.string.owner_status_yes)))
        assertFalse(findText(activity, "adb shell dpm set-device-owner"))
        assertNull(findButton(activity, activity.getString(R.string.owner_recheck)))
        assertNotNull(findButton(activity, activity.getString(R.string.owner_continue)))
    }

    @Test
    fun `continue leads to the family-join step of onboarding`() {
        val activity = Robolectric.buildActivity(DeviceOwnerActivity::class.java).setup().get()

        findButton(activity, activity.getString(R.string.owner_continue))!!.performClick()

        assertEquals(
            JoinFamilyActivity::class.java.name,
            shadowOf(activity).nextStartedActivity.component?.className,
        )
    }

    @Test
    fun `adb onboarding shows the compliance disclosure before joining a family`() {
        val activity = Robolectric.buildActivity(
            DeviceOwnerActivity::class.java,
            DeviceOwnerActivity.intent(context, onboarding = true),
        ).setup().get()

        findButton(activity, activity.getString(R.string.owner_continue))!!.performClick()

        assertEquals(
            ComplianceActivity::class.java.name,
            shadowOf(activity).nextStartedActivity.component?.className,
        )
    }

    @Test
    fun `adb onboarding that already acknowledged disclosure goes straight to family join`() {
        DisclosureRecord(context).markAcknowledged()
        val activity = Robolectric.buildActivity(
            DeviceOwnerActivity::class.java,
            DeviceOwnerActivity.intent(context, onboarding = true),
        ).setup().get()

        findButton(activity, activity.getString(R.string.owner_continue))!!.performClick()

        assertEquals(
            JoinFamilyActivity::class.java.name,
            shadowOf(activity).nextStartedActivity.component?.className,
        )
    }

    /** Simulates the grant having succeeded, which Robolectric's DPM cannot do. */
    class GrantedDeviceOwnerActivity : DeviceOwnerActivity() {
        override fun isDeviceOwner(): Boolean = true
    }

    // ---------- helpers ----------

    private fun findText(activity: AppCompatActivity, contains: String): Boolean =
        find(activity) { it is TextView && it.text.toString().contains(contains) } != null

    private fun findButton(activity: AppCompatActivity, text: String): Button? =
        find(activity) { it is Button && it.text.toString() == text } as? Button

    private fun find(activity: AppCompatActivity, matches: (View) -> Boolean): View? = run {
        var found: View? = null
        walk(activity.window.decorView) { view -> if (matches(view)) found = view }
        found
    }

    private fun walk(view: View, visit: (View) -> Unit) {
        visit(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) walk(view.getChildAt(i), visit)
        }
    }
}
