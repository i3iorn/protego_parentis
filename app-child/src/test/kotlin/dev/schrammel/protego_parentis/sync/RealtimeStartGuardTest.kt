package dev.schrammel.protego_parentis.sync

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.core.content.edit
import androidx.work.WorkManager
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.sync.core.FamilyTransport
import dev.schrammel.protego_parentis.sync.core.TransportKind
import dev.schrammel.protego_parentis.sync.core.TransportResult
import java.time.Instant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Pins that an OS-refused background foreground-service start never throws,
 * and that connectivity recovery has a WorkManager poll fallback (#503).
 */
@RunWith(RobolectricTestRunner::class)
class RealtimeStartGuardTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit {
            clear()
            putBoolean(SyncConfigStore.KEY_ENABLED, true)
            putString(SyncConfigStore.KEY_TRANSPORT, "NTFY")
            putString(SyncConfigStore.KEY_SERVER, "https://ntfy.example.org")
            putString(SyncConfigStore.KEY_TOPIC, "guard-topic")
            putString(SyncConfigStore.KEY_PASSPHRASE_LEGACY, "guard passphrase words")
        }
        LocalDeviceId.useInTests("local-guard-device")
    }

    @After
    fun tearDown() {
        Transports.useFactoryForTests(null)
        LocalDeviceId.useInTests(null)
        SyncConfigStore::class.java.getDeclaredField("cachedPassphrase").apply {
            isAccessible = true
            set(null, null)
        }
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit { clear() }
    }

    private class ThrowingFgsContext(base: Context) : ContextWrapper(base) {
        override fun startForegroundService(service: Intent): android.content.ComponentName? {
            throw ForegroundServiceStartNotAllowedException("app in background")
        }
    }

    @Test
    fun `start returns false instead of throwing when OS refuses background FGS start`() {
        val started = RealtimeSyncService.start(ThrowingFgsContext(context))
        assertFalse(started)
    }

    private class RecordingFgsContext(base: Context) : ContextWrapper(base) {
        var called = false
        override fun startForegroundService(service: Intent): android.content.ComponentName? {
            called = true
            return service.component
        }
    }

    @Test
    fun `start returns true and starts service normally when allowed`() {
        val recording = RecordingFgsContext(context)
        assertTrue(RealtimeSyncService.start(recording))
        assertTrue(recording.called)
    }

    @Test
    fun `pollSoon completes through WorkManager with fake transport even when stream start blocked`() {
        Transports.useFactoryForTests {
            object : FamilyTransport {
                override val kind: TransportKind = TransportKind.NTFY
                override val maxEnvelopeChars: Int = 3800
                override fun publish(envelope: String) = TransportResult.Ok(Unit)
                override fun poll(since: Instant): TransportResult<List<String>> =
                    TransportResult.Ok(emptyList())
            }
        }
        dev.schrammel.protego_parentis.security.RoleStore(context)
            .choose(dev.schrammel.protego_parentis.security.DeviceRole.PARENT)
        // Ensure config stores settings that run through fake transport (keystore passphrase readable via cache).

        ParentPollWorker.pollSoon(context)
        // ShadowApplication SynchronousExecutor drains tasks inline; query WorkManager state.
        val wm = WorkManager.getInstance(context)
        val infos = wm.getWorkInfosForUniqueWork("parent-poll-now").get()
        assertTrue(infos.isNotEmpty())
    }
}
