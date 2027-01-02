package dev.schrammel.protego_parentis.sync

import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.rules.SosStore
import dev.schrammel.protego_parentis.sync.FamilyData
import dev.schrammel.protego_parentis.sync.NtfyCredentials
import dev.schrammel.protego_parentis.sync.core.FamilyToken
import dev.schrammel.protego_parentis.sync.core.TransportKind
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * Leaving a family has to leave nothing behind that could reconnect, decrypt
 * or get approved after the family is gone.
 *
 * The first two (SOS, PIN recovery) are the interesting ones: both are
 * child-scoped state that arrived from the family, and both have a failure
 * mode that is silent — an active emergency lifts every restriction, and a
 * forwarded PIN-recovery request keeps a nonce some other family's parent can
 * still approve.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FamilyForgetLeaveTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun forgetAnythingLeftBehind() = FamilyData.forget(context)

    @After
    fun forgetAgain() = FamilyData.forget(context)

    private fun seedTopic(topic: String) {
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit {
            putBoolean(SyncConfigStore.KEY_ENABLED, true)
            putString(SyncConfigStore.KEY_TRANSPORT, TransportKind.NTFY.name)
            putString(SyncConfigStore.KEY_SERVER, "https://ntfy.example.org")
            putString(SyncConfigStore.KEY_TOPIC, topic)
        }
    }

    @Test
    fun leavingAFamilyEndsAnActiveEmergency() {
        SosStore(context).raise()

        FamilyData.forget(context)

        assertFalse(SosStore(context).isActive)
    }

    @Test
    fun leavingAFamilyClearsAnOpenPinRecoveryRequest() {
        PinRecoveryStore(context).saveOpenRequest("nonce-a", Instant.parse("2026-12-01T10:00:00Z"))

        FamilyData.forget(context)

        assertNull(PinRecoveryStore(context).openRequest())
    }

    @Test
    fun leavingAFamilyClearsAnIncomingPinRecoveryRequest() {
        PinRecoveryStore(context).saveIncomingRequest(
            nonce = "nonce-b",
            childDevice = "CHILD",
            childName = "Child",
            now = Instant.parse("2026-12-01T10:00:00Z"),
        )

        FamilyData.forget(context)

        assertNull(PinRecoveryStore(context).incomingRequest())
    }

    @Test
    fun leavingAFamilyDropsTheSealedRelayCredential() {
        seedTopic("a-test-topic")
        SyncConfigStore(context).saveCredentials(token = "sealed-token")

        SyncPublisher(context).leave()

        // The relay sign-in is sealed, but it is not family data that is being
        // protected from a stranger — it is the one piece of what the family
        // handed over that could still be replayed at the old server after the
        // phone has walked away.
        assertNull((SyncConfigStore(context).load().credentials as? NtfyCredentials.Token)?.token)
    }

    @Test
    fun leavingAFamilyLeavesNoTopicBehindToReconnect() {
        seedTopic("a-test-topic")

        SyncPublisher(context).leave()

        assertTrue(SyncConfigStore(context).load().topic.isEmpty())
        assertFalse(SyncConfigStore(context).load().isUsable)
    }
}