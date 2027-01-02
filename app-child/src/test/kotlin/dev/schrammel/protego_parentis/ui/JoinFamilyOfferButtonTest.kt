package dev.schrammel.protego_parentis.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.core.content.edit
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.ParentSession
import dev.schrammel.protego_parentis.security.PinLock
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.SyncConfigStore
import dev.schrammel.protego_parentis.sync.core.FamilyToken
import dev.schrammel.protego_parentis.sync.core.TransportKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class JoinFamilyOfferButtonTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        RoleStore(context).choose(DeviceRole.CHILD)
        PinLock(context).set("123456")
        ParentSession.lock()
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE)
            .edit {
                putBoolean(SyncConfigStore.KEY_ENABLED, true)
                putString(SyncConfigStore.KEY_TRANSPORT, TransportKind.NTFY.name)
                putString(SyncConfigStore.KEY_SERVER, "https://ntfy.sh")
                putString(SyncConfigStore.KEY_TOPIC, "join-offer-test")
                putString(SyncConfigStore.KEY_PASSPHRASE_SEALED, "sealed-secret")
            }
        val cached = SyncConfigStore::class.java.getDeclaredField("cachedPassphrase")
        cached.isAccessible = true
        cached.set(null, "sealed-secret" to "secret")
    }

    @After
    fun tearDown() {
        ParentSession.lock()
        val cached = SyncConfigStore::class.java.getDeclaredField("cachedPassphrase")
        cached.isAccessible = true
        cached.set(null, null)
        RoleStore(context).choose(DeviceRole.CHILD)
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
    fun `a locked family screen hides the offer nearby action`() {
        val activity = Robolectric.buildActivity(JoinFamilyActivity::class.java).setup().get()
        val offer = activity.getString(R.string.join_offer_nearby)

        assertNull(findButton(activity.window.decorView, offer))
        assertNotNull(
            "the read-only screen should offer the unlock action",
            findButton(activity.window.decorView, activity.getString(R.string.rules_unlock_to_edit)),
        )
    }

    @Test
    fun `an unlocked family screen shows the offer nearby action`() {
        ParentSession.unlock()
        val activity = Robolectric.buildActivity(JoinFamilyActivity::class.java).setup().get()

        assertNotNull(
            findButton(activity.window.decorView, activity.getString(R.string.join_offer_nearby)),
        )
    }

    @Test
    fun `LanOfferActivity asks for the PIN before opening a locked visit`() {
        ParentSession.lock()
        val activity = Robolectric.buildActivity(LanOfferActivity::class.java).setup().get()

        assertEquals(
            PinActivity::class.java.name,
            shadowOf(activity).nextStartedActivity?.component?.className,
        )
    }
}
