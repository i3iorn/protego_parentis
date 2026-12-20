package dev.schrammel.protego_parentis.ui

import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.rules.ContextRuleStore
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.ParentSession
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.RosterStore
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.Vouch
import dev.schrammel.protego_parentis.ui.PlacesActivity.Companion.TAG_ARRIVALS_TOGGLE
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

/**
 * The arrivals toggle that used to be a whole screen of its own,
 * now the top section of [PlacesActivity] on the managed phone itself (#86):
 * always local, always this phone's own store, and absent entirely when a
 * parent is editing a child's places from their own phone.
 */
@RunWith(RobolectricTestRunner::class)
class PlacesArrivalsTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private fun store() = ContextRuleStore(context)

    @Before
    fun setUp() {
        ParentSession.unlock()
        store().announceArrivals = false
    }

    @After
    fun tearDown() {
        ParentSession.lock()
        store().announceArrivals = false
        RosterStore(context).forgetAll()
        LocalDeviceId.useInTests(null)
        RoleStore(context).choose(DeviceRole.CHILD)
    }

    @Test
    fun `on its own phone the toggle writes this phone's store`() {
        RoleStore(context).choose(DeviceRole.CHILD)
        LocalDeviceId.useInTests("THISPHONE")

        val activity = Robolectric.buildActivity(
            PlacesActivity::class.java,
            PlacesActivity.intent(context),
        ).setup().get()

        val toggle = arrivalsToggle(activity)
        assertNotNull("the arrivals toggle must be on the places screen", toggle)
        assertFalse(toggle!!.isChecked)

        toggle.performClick()

        assertTrue(store().announceArrivals)
        assertTrue(toggle.isChecked)
    }

    @Test
    fun `before the PIN the toggle is shown but cannot be changed`() {
        RoleStore(context).choose(DeviceRole.CHILD)
        LocalDeviceId.useInTests("THISPHONE")
        ParentSession.lock()

        val activity = Robolectric.buildActivity(
            PlacesActivity::class.java,
            PlacesActivity.intent(context),
        ).setup().get()

        val toggle = arrivalsToggle(activity)
        assertNotNull("read-only scene must still show the toggle's state", toggle)
        assertFalse(toggle!!.isEnabled)
    }

    @Test
    fun `editing a child's places remotely offers no arrivals toggle`() {
        RoleStore(context).choose(DeviceRole.PARENT)
        RosterStore(context).enrol(
            Vouch(id = DeviceId("CHILD1"), name = "CHILD1", role = SyncRole.CHILD, publicKey = "key"),
        )

        val activity = Robolectric.buildActivity(
            PlacesActivity::class.java,
            PlacesActivity.intent(context, DeviceId("CHILD1")),
        ).setup().get()

        assertNull("arrivals are this phone's own announcement, never a remote setting", arrivalsToggle(activity))
        assertFalse(store().announceArrivals)
    }

    private fun arrivalsToggle(activity: PlacesActivity): CheckBox? {
        val label = activity.getString(R.string.places_alerts_enable)
        return findAll(activity.window.decorView)
            .filterIsInstance<CheckBox>()
            .firstOrNull { it.tag.toString().startsWith(TAG_ARRIVALS_TOGGLE) }
    }

    private fun findAll(view: View): List<View> {
        val found = mutableListOf<View>()
        fun walk(v: View) {
            found += v
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(view)
        return found
    }
}
