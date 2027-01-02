package dev.schrammel.protego_parentis.sync

import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.sync.core.FamilyToken
import dev.schrammel.protego_parentis.sync.core.TransportKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Pins that a refused or unopenable passphrase seal writes nothing at all and
 * never deletes a previously working passphrase (#467), and that failed opens
 * are not cached as an empty passphrase for the process.
 */
@RunWith(RobolectricTestRunner::class)
class SyncConfigStoreJoinAtomicityTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private class FakeVault {
        var allowSeal = true
        var allowOpen = true
        private var counter = 0
        val blobs = mutableMapOf<String, String>()

        val seal: (String) -> String? = { plain ->
            if (!allowSeal) null else {
                counter++
                val key = "blob-$counter"
                blobs[key] = plain
                key
            }
        }

        val open: (String) -> String? = { sealed ->
            if (!allowOpen) null else blobs[sealed]
        }
    }

    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var vault: FakeVault

    @Before
    fun setup() {
        prefs = context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE)
        prefs.edit { clear() }
        resetPassphraseCache()
        vault = FakeVault()
    }

    private fun resetPassphraseCache() {
        val field = SyncConfigStore::class.java.getDeclaredField("cachedPassphrase")
        field.isAccessible = true
        field.set(null, null)
    }

    private fun store() = SyncConfigStore(context, vault.seal, vault.open)

    private fun token(topic: String) = FamilyToken(TransportKind.NTFY, "https://ntfy.example.com", topic)

    @Test
    fun `a failed seal on join writes nothing and keeps the old topic and passphrase`() {
        val config = store()
        assertTrue(config.join(token("old-topic"), "old family passphrase"))

        vault.allowSeal = false
        val joined = store().join(token("new-topic"), "new family passphrase")

        assertFalse(joined)
        assertEquals("old-topic", prefs.getString(SyncConfigStore.KEY_TOPIC, null))
        assertTrue(prefs.getBoolean(SyncConfigStore.KEY_ENABLED, false))
        // The previously working passphrase still opens.
        assertEquals("old family passphrase", store().load().passphrase)
    }

    @Test
    fun `a seal whose blob cannot be opened again is refused without touching prefs`() {
        val config = store()
        assertTrue(config.join(token("old-topic"), "old family passphrase"))
        val badOpenVault = FakeVault()
        val brokenOpen: (String) -> String? = { _ -> null }
        val brokenStore = SyncConfigStore(context, badOpenVault.seal, brokenOpen)

        assertFalse(brokenStore.join(token("new-topic"), "new family passphrase"))
        assertEquals("old-topic", prefs.getString(SyncConfigStore.KEY_TOPIC, null))
    }

    @Test
    fun `storePassphrase never removes an existing sealed passphrase on seal failure`() {
        val config = store()
        assertTrue(config.storePassphrase("original passphrase"))

        vault.allowSeal = false
        assertFalse(store().storePassphrase("replacement passphrase"))

        vault.allowSeal = true
        assertEquals("original passphrase", store().load().passphrase)
    }

    @Test
    fun `legacy plaintext is only removed after a verified seal succeeds`() {
        prefs.edit { putString(SyncConfigStore.KEY_PASSPHRASE_LEGACY, "legacy passphrase words") }
        vault.allowSeal = false

        // Migration still yields the passphrase for this session and keeps plaintext on disk.
        assertEquals("legacy passphrase words", store().load().passphrase)
        assertEquals("legacy passphrase words", prefs.getString(SyncConfigStore.KEY_PASSPHRASE_LEGACY, null))

        vault.allowSeal = true
        assertEquals("legacy passphrase words", store().load().passphrase)
        assertNull(prefs.getString(SyncConfigStore.KEY_PASSPHRASE_LEGACY, null))
        assertTrue(prefs.getString(SyncConfigStore.KEY_PASSPHRASE_SEALED, null) != null)
    }

    @Test
    fun `a transient open failure is not cached as empty passphrase for the process`() {
        assertTrue(store().join(token("topic-a"), "my secret passphrase"))
        // Simulate a later cold-cache read (new process) where keystore hiccups once.
        resetPassphraseCache()

        vault.allowOpen = false
        assertEquals("", store().load().passphrase)

        // Keystore recovers later in the same process: next read must succeed.
        vault.allowOpen = true
        assertEquals("my secret passphrase", store().load().passphrase)
    }
}
