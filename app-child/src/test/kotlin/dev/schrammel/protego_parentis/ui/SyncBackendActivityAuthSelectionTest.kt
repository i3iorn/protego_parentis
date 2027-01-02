package dev.schrammel.protego_parentis.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import androidx.core.content.edit
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.security.ParentSession
import dev.schrammel.protego_parentis.sync.SyncConfigStore
import dev.schrammel.protego_parentis.sync.core.FamilyToken
import dev.schrammel.protego_parentis.sync.core.TransportKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SyncBackendActivityAuthSelectionTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        ParentSession.unlock()
        // Robolectric has no AndroidKeyStore, so SecretVault.seal fails and join refuses
        // partial state. Seed the file directly with a dummy sealed value and prime
        // the process cache so every load() in the screen sees the family configured.
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE)
            .edit {
                putBoolean(SyncConfigStore.KEY_ENABLED, true)
                putString(SyncConfigStore.KEY_TRANSPORT, TransportKind.NTFY.name)
                putString(SyncConfigStore.KEY_SERVER, "https://127.0.0.1:1")
                putString(SyncConfigStore.KEY_TOPIC, "backend-test")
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

    private fun findRadio(root: View, label: String): RadioButton? {
        if (root is RadioButton && root.text.toString() == label) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findRadio(root.getChildAt(i), label)?.let { return it }
            }
        }
        return null
    }

    private fun findEditText(root: View, hint: String): EditText? {
        if (root is EditText && root.hint?.toString() == hint) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findEditText(root.getChildAt(i), hint)?.let { return it }
            }
        }
        return null
    }

    @Test
    fun `trying unsaved token credentials keeps bearer token selected`() {
        val activity = Robolectric.buildActivity(SyncBackendActivity::class.java).setup().get()
        val tokenLabel = activity.getString(R.string.backend_auth_token)
        requireNotNull(findRadio(activity.window.decorView, tokenLabel)) {
            "the auth choices should be rendered"
        }.performClick()
        val tokenField = requireNotNull(
            findEditText(activity.window.decorView, activity.getString(R.string.backend_token_hint)),
        ) { "selecting bearer token should show its input" }
        tokenField.setText("tk_test")

        requireNotNull(findButton(activity.window.decorView, activity.getString(R.string.backend_test)))
            .performClick()

        val after = requireNotNull(findRadio(activity.window.decorView, tokenLabel))
        assertTrue("Try it must not reset the selected auth mode", after.isChecked)
        val fieldAfter = requireNotNull(
            findEditText(activity.window.decorView, activity.getString(R.string.backend_token_hint)),
        )
        assertEquals(View.VISIBLE, fieldAfter.visibility)
        assertEquals("tk_test", fieldAfter.text.toString())
    }
}
