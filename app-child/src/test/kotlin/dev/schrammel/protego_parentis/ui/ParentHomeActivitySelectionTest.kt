package dev.schrammel.protego_parentis.ui

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.ParentSession
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.RosterStore
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.Vouch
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
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class ParentHomeActivitySelectionTest {

    private val context get() = RuntimeEnvironment.getApplication()

    private fun enrolChild(id: String, name: String) =
        RosterStore(context).enrol(
            Vouch(id = DeviceId(id), name = name, role = SyncRole.CHILD, publicKey = "key"),
        )

    @Before
    fun setUp() {
        RoleStore(context).choose(DeviceRole.PARENT)
        ParentSession.lock()
        enrolChild("A", "Alice")
        enrolChild("B", "Bob")
    }

    @After
    fun tearDown() {
        RosterStore(context).forgetAll()
        LocalDeviceId.useInTests(null)
        RoleStore(context).choose(DeviceRole.CHILD)
        ParentSession.lock()
    }

    private fun findChip(root: View, label: String): Button? {
        if (root is Button && root.text.toString() == label) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findChip(root.getChildAt(i), label)?.let { return it }
            }
        }
        return null
    }

    @Test
    fun `child chips expose selection to accessibility services`() {
        val activity = Robolectric.buildActivity(ParentHomeActivity::class.java).setup().get()
        val alice = requireNotNull(findChip(activity.window.decorView, "Alice"))
        val bob = requireNotNull(findChip(activity.window.decorView, "Bob"))
        assertTrue("the first child starts selected", alice.isSelected)
        assertEquals(
            activity.getString(dev.schrammel.protego_parentis.R.string.parent_child_chip_selected, "Alice"),
            alice.contentDescription,
        )
        assertFalse(bob.isSelected)
        assertEquals("Bob", bob.contentDescription)

        bob.performClick()

        val bobAfter = requireNotNull(findChip(activity.window.decorView, "Bob"))
        val aliceAfter = requireNotNull(findChip(activity.window.decorView, "Alice"))
        assertTrue(bobAfter.isSelected)
        assertFalse(aliceAfter.isSelected)
    }

    @Test
    fun `rotation keeps the selected child for rule actions`() {
        val controller = Robolectric.buildActivity(ParentHomeActivity::class.java).setup()
        val activity = controller.get()
        requireNotNull(findChip(activity.window.decorView, "Bob")) { "both child chips should render" }
            .performClick()

        controller.recreate()
        val recreated = controller.get()
        recreated.open(HomeDestination.BONUS)

        assertEquals(
            "the selected child must survive rotation recreation",
            "B",
            shadowOf(recreated).nextStartedActivity.getStringExtra(BonusActivity.EXTRA_TARGET_CHILD),
        )
    }

    @Test
    fun `a selection removed from the roster falls back to the remaining child`() {
        val controller = Robolectric.buildActivity(ParentHomeActivity::class.java).setup()
        val activity = controller.get()
        requireNotNull(findChip(activity.window.decorView, "Bob")) { "both child chips should render" }
            .performClick()

        RosterStore(context).revoke(DeviceId("B"))
        controller.pause().resume()
        activity.open(HomeDestination.BONUS)

        assertEquals(
            "a removed child must not remain the target",
            "A",
            shadowOf(activity).nextStartedActivity.getStringExtra(BonusActivity.EXTRA_TARGET_CHILD),
        )
    }
}
