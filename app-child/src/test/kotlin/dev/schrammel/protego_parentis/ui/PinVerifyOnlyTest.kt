package dev.schrammel.protego_parentis.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.PinLock
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.PinRecoveryStore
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
import org.robolectric.shadows.ShadowToast
import java.time.Instant

/** #442: PIN-recovery approval uses a PIN-only PinActivity mode, and Inbox checks method + nonce. */
@RunWith(RobolectricTestRunner::class)
class PinVerifyOnlyTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        Background.useDirectDispatcherForTests()
        context.getSharedPreferences("security", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("pin_attempts", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("pin_recovery", Context.MODE_PRIVATE).edit().clear().commit()
        RoleStore(context).choose(DeviceRole.PARENT)
        PinLock(context).set("123456")
    }

    @After
    fun tearDown() {
        Background.restoreDispatcherForTests()
        context.getSharedPreferences("security", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("pin_attempts", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("pin_recovery", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun walk(root: View): List<View> {
        val out = mutableListOf(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) out += walk(root.getChildAt(i))
        return out
    }

    private fun buttonTexts(activity: Activity): List<String> =
        walk(activity.window.decorView).filterIsInstance<Button>().map { it.text.toString() }

    private fun allTexts(activity: Activity): List<String> =
        walk(activity.window.decorView).filterIsInstance<TextView>().map { it.text.toString() }

    private fun submitPin(activity: Activity, pin: String) {
        walk(activity.window.decorView).filterIsInstance<EditText>().first().setText(pin)
        walk(activity.window.decorView).filterIsInstance<Button>()
            .first { it.text.toString() == activity.getString(R.string.pin_continue) }
            .performClick()
        shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    @Test
    fun `verifyOnly hides biometric retry, recovery code and ask-parents buttons and uses approval prompt`() {
        val activity = Robolectric.buildActivity(
            PinActivity::class.java,
            PinActivity.intent(context, verifyOnly = true),
        ).setup().get()

        assertTrue("prompt should say approve with PIN: ${allTexts(activity)}", activity.getString(R.string.inbox_recovery_approve) in allTexts(activity))
        val buttons = buttonTexts(activity)
        assertFalse("no biometric retry button", activity.getString(R.string.pin_biometric_retry) in buttons)
        assertFalse("no recover-with-code button", activity.getString(R.string.pin_recover_code) in buttons)
        assertFalse("no ask-parents button", activity.getString(R.string.pin_lost_pin) in buttons)
    }

    @Test
    fun `verifyOnly rejects wrong PIN without finishing and accepts right PIN with METHOD_PIN extra`() {
        val wrong = Robolectric.buildActivity(
            PinActivity::class.java,
            PinActivity.intent(context, verifyOnly = true),
        ).setup().get()
        submitPin(wrong, "000000")
        assertFalse(wrong.isFinishing)
        assertEquals(context.getString(R.string.pin_wrong), ShadowToast.getTextOfLatestToast())

        val right = Robolectric.buildActivity(
            PinActivity::class.java,
            PinActivity.intent(context, verifyOnly = true),
        ).setup().get()
        submitPin(right, "123456")
        assertTrue(right.isFinishing)
        assertEquals(Activity.RESULT_OK, shadowOf(right).resultCode)
        assertEquals(PinActivity.METHOD_PIN, shadowOf(right).resultIntent.getStringExtra(PinActivity.EXTRA_VERIFIED_BY))
    }

    @Test
    fun `ordinary unlock still tags METHOD_PIN`() {
        val ordinary = Robolectric.buildActivity(
            PinActivity::class.java,
            PinActivity.intent(context),
        ).setup().get()
        submitPin(ordinary, "123456")
        assertTrue(ordinary.isFinishing)
        assertEquals(Activity.RESULT_OK, shadowOf(ordinary).resultCode)
        assertEquals(PinActivity.METHOD_PIN, shadowOf(ordinary).resultIntent.getStringExtra(PinActivity.EXTRA_VERIFIED_BY))
    }

    @Test
    fun `Inbox ignores non-PIN approvals and stale nonces, and approves a matching PIN result`() {
        val store = PinRecoveryStore(context)
        store.saveIncomingRequest("nonce-1", "CHILD1", "Kid", Instant.now())

        val controller = Robolectric.buildActivity(InboxActivity::class.java, InboxActivity.intent(context)).setup()
        val inbox = controller.get()

        fun deliverResult(method: String?, nonceOnStore: String = "nonce-1") {
            store.saveIncomingRequest(nonceOnStore, "CHILD1", "Kid", Instant.now())
            val req = PinRecoveryStore.IncomingRequest("nonce-1", "CHILD1", "Kid", Instant.now())
            InboxActivity::class.java.getDeclaredField("pendingRecovery").apply { isAccessible = true }.set(inbox, req)

            @Suppress("UNCHECKED_CAST")
            val launcher = InboxActivity::class.java.getDeclaredField("pinVerified").apply { isAccessible = true }
                .get(inbox) as ActivityResultLauncher<Intent>
            launcher.launch(PinActivity.intent(context, verifyOnly = true))
            val pending = shadowOf(inbox).nextStartedActivityForResult
            val data = method?.let { Intent().putExtra(PinActivity.EXTRA_VERIFIED_BY, it) }
            shadowOf(inbox).receiveResult(pending.intent, Activity.RESULT_OK, data)
        }

        // Biometric-tagged RESULT_OK is ignored (request stays on store, banner not set).
        deliverResult("biometric")
        assertTrue(store.incomingRequests().isNotEmpty())

        // Untagged RESULT_OK is ignored.
        deliverResult(null)
        assertTrue(store.incomingRequests().isNotEmpty())

        // Correct METHOD_PIN with a nonce that is no longer current on the store is ignored.
        deliverResult(PinActivity.METHOD_PIN, nonceOnStore = "replaced-nonce")
        assertEquals("stale result must not consume or approve the replacement request", "replaced-nonce", store.incomingRequests().single().nonce)

        // Correct METHOD_PIN and still-current nonce approves (clears incoming card from store).
        deliverResult(PinActivity.METHOD_PIN, nonceOnStore = "nonce-1")
        assertTrue("approved incoming request must be consumed", store.incomingRequests().isEmpty())
    }
}
