package dev.schrammel.protego_parentis.setup

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import dev.schrammel.protego_parentis.R
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ComplianceActivityTest {

    private val context get() = RuntimeEnvironment.getApplication()

    private fun findButton(root: View, text: String): Button? {
        if (root is Button && root.text.toString() == text) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findButton(root.getChildAt(i), text)?.let { return it }
            }
        }
        return null
    }

    @Test
    fun `acknowledging the compliance disclosure records the timestamp`() {
        val activity = Robolectric.buildActivity(ComplianceActivity::class.java).setup().get()
        val continueButton = requireNotNull(findButton(activity.window.decorView, activity.getString(R.string.compliance_continue)))

        continueButton.performClick()

        assertNotNull(
            "the disclosure acknowledgement must be recorded as compliance evidence",
            DisclosureRecord(context).acknowledgedAt(),
        )
    }
}
