package dev.schrammel.protego_parentis.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.edit
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.RosterStore
import dev.schrammel.protego_parentis.sync.SyncConfigStore
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.FamilyToken
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.TransportKind
import dev.schrammel.protego_parentis.sync.core.Vouch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class BonusActivityRemoteTargetTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        RoleStore(context).choose(DeviceRole.PARENT)
        RosterStore(context).enrol(
            Vouch(id = DeviceId("A"), name = "Alice", role = SyncRole.CHILD, publicKey = "key"),
        )
        // Seed config directly: join refuses to store unsealable passphrases under Robolectric.
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE)
            .edit {
                putBoolean(SyncConfigStore.KEY_ENABLED, true)
                putString(SyncConfigStore.KEY_TRANSPORT, TransportKind.NTFY.name)
                putString(SyncConfigStore.KEY_SERVER, "https://ntfy.sh")
                putString(SyncConfigStore.KEY_TOPIC, "bonus-target-test")
                putString(SyncConfigStore.KEY_PASSPHRASE_SEALED, "sealed-secret")
            }
        val cached = SyncConfigStore::class.java.getDeclaredField("cachedPassphrase")
        cached.isAccessible = true
        cached.set(null, "sealed-secret" to "secret")
    }

    @After
    fun tearDown() {
        RosterStore(context).forgetAll()
        RoleStore(context).choose(DeviceRole.CHILD)
        val cached = SyncConfigStore::class.java.getDeclaredField("cachedPassphrase")
        cached.isAccessible = true
        cached.set(null, null)
    }

    private fun activity(childId: DeviceId?) =
        Robolectric.buildActivity(
            BonusActivity::class.java,
            BonusActivity.intent(context, childId),
        ).setup().get()

    private fun findText(root: View, text: String): TextView? {
        if (root is TextView && root.text.toString() == text && root !is android.widget.Button) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findText(root.getChildAt(i), text)?.let { return it }
            }
        }
        return null
    }

    @Test
    fun `an explicit target resolves when that child is still enrolled`() {
        assertEquals(DeviceId("A"), activity(DeviceId("A")).targetChild)
    }

    @Test
    fun `a stale explicit target does not fall back to another child`() {
        assertNull(activity(DeviceId("REMOVED")).targetChild)
    }

    @Test
    fun `the remote bonus screen names the chosen recipient`() {
        RosterStore(context).enrol(
            Vouch(id = DeviceId("B"), name = "Bob", role = SyncRole.CHILD, publicKey = "key"),
        )
        val activity = activity(DeviceId("B"))
        val label = activity.getString(dev.schrammel.protego_parentis.R.string.parent_bonus_recipient, "Bob")

        assertNotNull("the chosen child should be named on the grant screen", findText(activity.window.decorView, label))
        assertEquals(DeviceId("B"), activity.targetChild)
    }
}
