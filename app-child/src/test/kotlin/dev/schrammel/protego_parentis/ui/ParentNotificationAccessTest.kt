package dev.schrammel.protego_parentis.ui

import android.Manifest
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.RoleStore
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

/** #414: parent phone requests POST_NOTIFICATIONS, surfaces missing notification/DND access, and manifests policy access. */
@RunWith(RobolectricTestRunner::class)
class ParentNotificationAccessTest {

    private val context get() = RuntimeEnvironment.getApplication()

    private val nm: NotificationManager get() = context.getSystemService(NotificationManager::class.java)

    @Before
    fun setUp() {
        RoleStore(context).choose(DeviceRole.PARENT)
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(nm).setNotificationPolicyAccessGranted(false)
    }

    private fun texts(root: View): List<String> {
        val out = mutableListOf<String>()
        fun walk(v: View) {
            if (v is TextView) out += v.text.toString()
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return out
    }

    private fun findButton(root: View, label: String): Button? {
        if (root is Button && root.text.toString() == label) return root
        if (root is ViewGroup) for (i in 0 until root.childCount) findButton(root.getChildAt(i), label)?.let { return it }
        return null
    }

    @Test
    fun `AndroidManifest declares ACCESS_NOTIFICATION_POLICY`() {
        val info = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()),
        )
        assertTrue(
            info.requestedPermissions.orEmpty().contains("android.permission.ACCESS_NOTIFICATION_POLICY"),
        )
    }

    @Test
    fun `notificationsGranted and canBypassDnd reflect platform state`() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(notificationsGranted(context))
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(notificationsGranted(context))

        shadowOf(nm).setNotificationPolicyAccessGranted(false)
        assertFalse(canBypassDnd(context))
        shadowOf(nm).setNotificationPolicyAccessGranted(true)
        assertTrue(canBypassDnd(context))
    }

    @Test
    fun `ParentHomeActivity shows notification permission banner when denied, DND banner when only DND missing, neither when both ok`() {
        val offText = context.getString(R.string.parent_notif_permission_off_body)
        val dndText = context.getString(R.string.notify_dnd_access_missing)

        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(nm).setNotificationPolicyAccessGranted(true)
        val deniedHome = Robolectric.buildActivity(ParentHomeActivity::class.java).setup().get()
        assertTrue(offText in texts(deniedHome.window.decorView))
        assertFalse(dndText in texts(deniedHome.window.decorView))

        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(nm).setNotificationPolicyAccessGranted(false)
        val dndMissingHome = Robolectric.buildActivity(ParentHomeActivity::class.java).setup().get()
        val all = texts(dndMissingHome.window.decorView)
        assertFalse("notification banner hidden once granted", offText in all)
        assertTrue("DND banner shown when policy access missing", dndText in all)
        findButton(dndMissingHome.window.decorView, context.getString(R.string.notify_dnd_open_access))!!.performClick()
        assertEquals(
            Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS,
            shadowOf(dndMissingHome).nextStartedActivity?.action,
        )

        shadowOf(nm).setNotificationPolicyAccessGranted(true)
        val healthyHome = Robolectric.buildActivity(ParentHomeActivity::class.java).setup().get()
        val healthyTexts = texts(healthyHome.window.decorView)
        assertFalse(offText in healthyTexts)
        assertFalse(dndText in healthyTexts)
    }

    @Test
    fun `NotificationSettingsActivity shows DND row with live status and SOS row warns while DND access missing`() {
        val dndTitle = context.getString(R.string.notify_dnd_access_title)
        val grantedDetail = context.getString(R.string.notify_dnd_access_granted)
        val missingDetail = context.getString(R.string.notify_dnd_access_missing)
        val sosWarning = context.getString(R.string.notify_dnd_missing_sos)

        shadowOf(nm).setNotificationPolicyAccessGranted(false)
        val missing = Robolectric.buildActivity(NotificationSettingsActivity::class.java).setup().get()
        val missingTexts = texts(missing.window.decorView)
        assertTrue(dndTitle in missingTexts)
        assertTrue(missingDetail in missingTexts)
        assertTrue(sosWarning in missingTexts)

        // Find the DND row (LinearLayout containing the title TextView) and click it.
        var dndRow: ViewGroup? = null
        fun search(v: View) {
            if (dndRow != null) return
            if (v is ViewGroup) {
                if ((0 until v.childCount).any { (v.getChildAt(it) as? TextView)?.text?.toString() == dndTitle }) {
                    dndRow = v
                    return
                }
                for (i in 0 until v.childCount) search(v.getChildAt(i))
            }
        }
        search(missing.window.decorView)
        val row = requireNotNull(dndRow)
        assertTrue(row.isClickable)
        row.performClick()
        assertEquals(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS, shadowOf(missing).nextStartedActivity?.action)

        shadowOf(nm).setNotificationPolicyAccessGranted(true)
        val granted = Robolectric.buildActivity(NotificationSettingsActivity::class.java).setup().get()
        val grantedTexts = texts(granted.window.decorView)
        assertTrue(grantedDetail in grantedTexts)
        assertFalse(sosWarning in grantedTexts)
    }
}
