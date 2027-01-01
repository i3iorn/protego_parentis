package dev.schrammel.protego_parentis.ui

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.security.ParentSession
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class WebActivityActivityPinTest {

    @Before
    fun lockSession() = ParentSession.lock()

    @After
    fun tearDown() = ParentSession.lock()

    private fun findCheckBox(root: View, label: String): CheckBox? {
        if (root is CheckBox && root.text.toString() == label) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findCheckBox(root.getChildAt(i), label)?.let { return it }
            }
        }
        return null
    }

    private fun findButton(root: View, label: String): Button? {
        if (root is Button && root.text.toString() == label) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findButton(root.getChildAt(i), label)?.let { return it }
            }
        }
        return null
    }

    @Test
    fun `locked web activity keeps the history readable but hides the logging switch`() {
        val activity = Robolectric.buildActivity(WebActivityActivity::class.java).setup().get()
        val label = activity.getString(R.string.web_activity_enable)

        assertNotNull(activity.getString(R.string.web_activity_title))
        assertNull("a locked visit must not offer the logging switch", findCheckBox(activity.window.decorView, label))
        val unlock = findButton(activity.window.decorView, activity.getString(R.string.rules_unlock_to_edit))
        requireNotNull(unlock) { "a locked visit should offer the unlock action" }

        unlock.performClick()
        assertTrue(
            "unlock must ask for the PIN",
            shadowOf(activity).nextStartedActivity?.component?.className == PinActivity::class.java.name,
        )
    }

    @Test
    fun `unlocked web activity shows the logging switch`() {
        ParentSession.unlock()
        val activity = Robolectric.buildActivity(WebActivityActivity::class.java).setup().get()

        assertNotNull(
            "an authenticated parent can change logging",
            findCheckBox(activity.window.decorView, activity.getString(R.string.web_activity_enable)),
        )
    }
}
