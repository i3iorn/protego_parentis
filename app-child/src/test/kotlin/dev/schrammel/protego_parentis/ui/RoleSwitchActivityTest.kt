package dev.schrammel.protego_parentis.ui

import android.content.DialogInterface
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.ParentSession
import dev.schrammel.protego_parentis.security.RoleStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
class RoleSwitchActivityTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        ParentSession.lock()
        RoleStore(context).choose(DeviceRole.PARENT)
    }

    @After
    fun tearDown() = ParentSession.lock()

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
    fun `switching to child mode locks the parent session before opening home`() {
        ParentSession.unlock()
        val activity = Robolectric.buildActivity(RoleSwitchActivity::class.java).setup().get()
        val label = activity.getString(R.string.parent_settings_become_child)
        val button = requireNotNull(findButton(activity.window.decorView, label)) {
            "the switch action should be rendered"
        }

        button.performClick()
        val dialog = ShadowDialog.getLatestDialog() as? androidx.appcompat.app.AlertDialog
        requireNotNull(dialog) { "switching role should ask for confirmation" }
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(DeviceRole.CHILD, RoleStore(context).role)
        assertFalse("the managed phone must not inherit an unlocked parent session", ParentSession.isUnlocked)
    }
}
