package dev.schrammel.protego_parentis.ui

import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.sync.SyncConfigStore
import dev.schrammel.protego_parentis.sync.core.FamilyExport
import dev.schrammel.protego_parentis.sync.core.FamilyExports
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
 * Restore-from-export behaviour (#399): what lands on the phone for valid
 * token and basic-auth exports, glucose present/empty, blank fields, and that
 * a failed open or a failed apply leaves existing config unchanged.
 */
@RunWith(RobolectricTestRunner::class)
class FamilyRestoreTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private class FakeEffects(initial: MutableMap<String, Any?> = linkedMapOf("topic" to "old-topic", "deviceName" to "Old phone")) :
        FamilyRestore.Effects {
        val state: MutableMap<String, Any?> = LinkedHashMap(initial)
        var canKeepSecretsValue = true
        var joinFailure: Exception? = null
        var failSaveCredentials = false
        var failSaveGlucose = false
        var auditCount = 0
        var announcedCount = 0
        var startedRealtimeCount = 0
        var healthResetCount = 0

        override fun canKeepSecrets(): Boolean = canKeepSecretsValue

        @Suppress("UNCHECKED_CAST")
        override fun snapshot(): Map<String, Map<String, Any?>> =
            mapOf("store" to LinkedHashMap(state))

        override fun restoreSnapshot(snapshot: Map<String, Map<String, Any?>>) {
            state.clear()
            state.putAll(snapshot.getValue("store"))
        }

        override fun joinFamily(token: FamilyToken, passphrase: String) {
            // Simulate a partial write before failing so rollback has real work to do.
            state["topic"] = token.topic
            joinFailure?.let { throw it }
            state["passphrase"] = passphrase
        }

        override fun saveCredentials(token: String?, username: String?, password: String?): Boolean {
            state.remove("relayToken")
            state.remove("relayUser")
            if (failSaveCredentials) return false
            if (token != null) state["relayToken"] = token
            if (username != null && password != null) {
                state["relayUser"] = username to password
            }
            return true
        }

        override fun saveDeviceName(name: String) {
            state["deviceName"] = name
        }

        override fun saveGlucose(baseUrl: String, token: String): Boolean {
            if (failSaveGlucose) return false
            state["glucose"] = baseUrl to token
            return true
        }

        override fun clearGlucose() {
            state.remove("glucose")
        }

        override fun resetSyncHealth() {
            healthResetCount++
        }

        override fun recordConfiguredAudit() {
            auditCount++
        }

        override fun announceSelf() {
            announcedCount++
        }

        override fun startRealtime() {
            startedRealtimeCount++
        }
    }

    private fun token(topic: String = "new-family") =
        FamilyToken(kind = TransportKind.NTFY, serverUrl = "https://ntfy.example.com", topic = topic)

    private fun export(
        relayToken: String = "",
        relayUsername: String = "",
        relayPassword: String = "",
        deviceName: String = "Kitchen phone",
        glucoseBaseUrl: String = "",
        glucoseToken: String = "",
    ) = FamilyExport(
        token = token(),
        passphrase = "family passphrase 123",
        relayToken = relayToken,
        relayUsername = relayUsername,
        relayPassword = relayPassword,
        deviceName = deviceName,
        glucoseBaseUrl = glucoseBaseUrl,
        glucoseToken = glucoseToken,
    )

    private val exportPassphrase = "export passphrase 456"

    @Before
    fun resetAndroidPrefs() {
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit { clear() }
        context.getSharedPreferences("nightscout", Context.MODE_PRIVATE).edit { clear() }
    }

    @Test
    fun `a valid export restores token credentials name glucose audit and announces`() {
        val effects = FakeEffects()
        effects.state["glucose"] = "https://old.example" to "old-token"

        val body = FamilyExports.seal(
            export(
                relayToken = "relay-bearer",
                deviceName = "  Elsa's phone  ",
                glucoseBaseUrl = "https://night.example",
                glucoseToken = "ns-token",
            ),
            exportPassphrase,
        )
        val outcome = FamilyRestore(effects).openAndApply(body, exportPassphrase)

        assertEquals(FamilyRestore.Outcome.RESTORED, outcome)
        assertEquals("new-family", effects.state["topic"])
        assertEquals("family passphrase 123", effects.state["passphrase"])
        assertEquals("relay-bearer", effects.state["relayToken"])
        assertNull(effects.state["relayUser"])
        assertEquals("Elsa's phone", effects.state["deviceName"])
        assertEquals("https://night.example" to "ns-token", effects.state["glucose"])
        assertEquals(1, effects.healthResetCount)
        assertEquals(1, effects.auditCount)
        assertEquals(1, effects.announcedCount)
        assertEquals(1, effects.startedRealtimeCount)
    }

    @Test
    fun `a basic-auth export stores username and password pair`() {
        val effects = FakeEffects()

        val body = FamilyExports.seal(
            export(relayUsername = "alice", relayPassword = "wonderland"),
            exportPassphrase,
        )
        val outcome = FamilyRestore(effects).openAndApply(body, exportPassphrase)

        assertEquals(FamilyRestore.Outcome.RESTORED, outcome)
        assertEquals("alice" to "wonderland", effects.state["relayUser"])
        assertNull(effects.state["relayToken"])
    }

    @Test
    fun `an export with empty glucose fields clears an existing glucose config`() {
        val effects = FakeEffects()
        effects.state["glucose"] = "https://old.example" to "old-token"

        val outcome = FamilyRestore(effects).apply(export(glucoseBaseUrl = "", glucoseToken = ""))

        assertEquals(FamilyRestore.Outcome.RESTORED, outcome)
        assertNull(effects.state["glucose"])
    }

    @Test
    fun `blank relay credentials and a blank device name leave them unapplied`() {
        val effects = FakeEffects()
        effects.state["relayToken"] = "old-token"

        val outcome = FamilyRestore(effects).apply(
            export(relayToken = "   ", deviceName = "   "),
        )

        assertEquals(FamilyRestore.Outcome.RESTORED, outcome)
        assertNull("a blank relay token must not be saved", effects.state["relayToken"])
        assertEquals("a blank device name must not overwrite the name", "Old phone", effects.state["deviceName"])
    }

    @Test
    fun `failed decrypt leaves existing config completely unchanged`() {
        val effects = FakeEffects()
        effects.state["relayToken"] = "old-token"
        effects.state["glucose"] = "https://old.example" to "old-token"
        val before = LinkedHashMap(effects.state)

        val sealed = FamilyExports.seal(export(), exportPassphrase)
        val wrongPass = FamilyRestore(effects).openAndApply(sealed, "wrong export passphrase")
        val garbage = FamilyRestore(effects).openAndApply("not an export at all", exportPassphrase)
        val tampered = FamilyRestore(effects).openAndApply(sealed.dropLast(4) + "AAAA", exportPassphrase)

        assertEquals(FamilyRestore.Outcome.CANNOT_OPEN, wrongPass)
        assertEquals(FamilyRestore.Outcome.CANNOT_OPEN, garbage)
        assertEquals(FamilyRestore.Outcome.CANNOT_OPEN, tampered)
        assertEquals(before, effects.state)
        assertEquals(0, effects.auditCount)
        assertEquals(0, effects.announcedCount)
        assertEquals(0, effects.startedRealtimeCount)
    }

    @Test
    fun `a phone that cannot keep secrets applies nothing`() {
        val effects = FakeEffects()
        effects.canKeepSecretsValue = false
        val before = LinkedHashMap(effects.state)

        val outcome = FamilyRestore(effects).openAndApply(FamilyExports.seal(export(), exportPassphrase), exportPassphrase)

        assertEquals(FamilyRestore.Outcome.NO_KEYSTORE, outcome)
        assertEquals(before, effects.state)
        assertEquals(0, effects.announcedCount)
    }

    @Test
    fun `a sync join failure rolls back partial writes to the previous config`() {
        val effects = FakeEffects()
        effects.state["relayToken"] = "old-token"
        effects.state["glucose"] = "https://old.example" to "old-token"
        effects.joinFailure = IllegalStateException("relay unreachable")
        val before = LinkedHashMap(effects.state)

        val outcome = FamilyRestore(effects).apply(export(deviceName = "New name", glucoseBaseUrl = "https://new", glucoseToken = "tok"))

        assertEquals(FamilyRestore.Outcome.ROLLED_BACK, outcome)
        assertEquals("failed join must not leave partial config behind", before, effects.state)
        assertEquals(0, effects.auditCount)
        assertEquals(0, effects.announcedCount)
        assertEquals(0, effects.startedRealtimeCount)
    }

    @Test
    fun `a refused join result rolls back partial writes even without an exception`() {
        val base = FakeEffects(mutableMapOf<String, Any?>("topic" to "old-topic", "passphrase" to "old pass"))
        val effects = object : FamilyRestore.Effects by base {
            override fun joinFamilyChecked(token: FamilyToken, passphrase: String): Boolean {
                base.joinFamily(token, passphrase)
                return false
            }
        }
        val before = LinkedHashMap(base.state)

        val outcome = FamilyRestore(effects).apply(export())

        assertEquals(FamilyRestore.Outcome.ROLLED_BACK, outcome)
        assertEquals(before, base.state)
        assertEquals(0, base.announcedCount)
        assertEquals(0, base.startedRealtimeCount)
    }

    @Test
    fun `refused relay credential sealing rolls back the join and reports failure`() {
        val effects = FakeEffects()
        effects.state["relayToken"] = "old-token"
        effects.failSaveCredentials = true
        val before = LinkedHashMap(effects.state)

        val outcome = FamilyRestore(effects).apply(export(relayToken = "new-token"))

        assertEquals(FamilyRestore.Outcome.ROLLED_BACK, outcome)
        assertEquals(before, effects.state)
        assertEquals(0, effects.startedRealtimeCount)
    }

    @Test
    fun `refused glucose sealing rolls back rather than keeping old glucose under new config`() {
        val effects = FakeEffects()
        effects.state["glucose"] = "https://old.example" to "old-token"
        effects.failSaveGlucose = true
        val before = LinkedHashMap(effects.state)

        val outcome = FamilyRestore(effects).apply(export(glucoseBaseUrl = "https://new.example", glucoseToken = "new-token"))

        assertEquals(FamilyRestore.Outcome.ROLLED_BACK, outcome)
        assertEquals(before, effects.state)
        assertEquals(0, effects.announcedCount)
    }

    @Test
    fun `AndroidEffects snapshot restores sync and glucose SharedPreferences on disk`() {
        val syncPrefs = context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE)
        val glucosePrefs = context.getSharedPreferences("nightscout", Context.MODE_PRIVATE)
        syncPrefs.edit {
            putString("topic", "before-topic")
            putLong("version", 42L)
            putBoolean("enabled", false)
            putInt("limit", 30)
            putStringSet("seen", setOf("a", "b"))
        }
        glucosePrefs.edit { putString("url", "https://old.example") }

        val effects = FamilyRestore.AndroidEffects(
            context,
            SyncConfigStore(context),
            dev.schrammel.protego_parentis.sync.SyncGraph.get(context),
            dev.schrammel.protego_parentis.glucose.NightscoutStore(context),
        )
        val snapshot = effects.snapshot()

        // Wipe and overwrite both stores the way a half-applied restore would.
        syncPrefs.edit { clear(); putString("topic", "after-topic"); putString("new-only", "junk") }
        glucosePrefs.edit { clear(); putString("url", "https://after.example") }
        effects.restoreSnapshot(snapshot)

        assertEquals("before-topic", syncPrefs.getString("topic", null))
        assertEquals(42L, syncPrefs.getLong("version", 0L))
        assertFalse(syncPrefs.getBoolean("enabled", true))
        assertEquals(30, syncPrefs.getInt("limit", 0))
        assertEquals(setOf("a", "b"), syncPrefs.getStringSet("seen", null))
        assertFalse("keys added after the snapshot must be removed on rollback", syncPrefs.contains("new-only"))
        assertEquals("https://old.example", glucosePrefs.getString("url", null))
    }

    @Test
    fun `saveCredentials seals before clearing so a failed seal keeps old credentials`() {
        val prefs = context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE)
        prefs.edit { putString(SyncConfigStore.KEY_NTFY_TOKEN_SEALED, "existing-sealed-token") }

        // Under Robolectric AndroidKeyStore is absent, so sealing always fails.
        val saved = SyncConfigStore(context).saveCredentials(username = "user", password = "pass")

        assertFalse(saved)
        assertEquals("a refused seal must not wipe working credentials", "existing-sealed-token", prefs.getString(SyncConfigStore.KEY_NTFY_TOKEN_SEALED, null))
        assertTrue(prefs.getString(SyncConfigStore.KEY_NTFY_USERNAME_SEALED, null) == null)
    }
}
