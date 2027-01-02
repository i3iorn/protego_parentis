package dev.schrammel.protego_parentis.sync

import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.core.content.edit
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.ParentSession
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.ui.FamilyDevicesActivity
import dev.schrammel.protego_parentis.ui.FamilyState
import dev.schrammel.protego_parentis.ui.FamilyStatus
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.Fingerprints
import dev.schrammel.protego_parentis.sync.core.MessageCrypto
import dev.schrammel.protego_parentis.sync.core.MessageSignatures
import dev.schrammel.protego_parentis.sync.core.Signer
import dev.schrammel.protego_parentis.sync.core.StateCodec
import dev.schrammel.protego_parentis.sync.core.StateOp
import dev.schrammel.protego_parentis.sync.core.SyncCodec
import dev.schrammel.protego_parentis.sync.core.SyncKey
import dev.schrammel.protego_parentis.sync.core.SyncMessage
import dev.schrammel.protego_parentis.sync.core.SyncMessageType
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.Vouch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.UUID
import android.widget.TextView
import android.view.View
import android.view.ViewGroup

/**
 * Pins disband persistence and catch-up (#464):
 * - disband news survives >30m offline through the replica marker;
 * - child records persistent disband banner state and notifies once, while
 *   keeping membership/policy per Enrolment.shouldAcceptRevoke;
 * - parent leave stops realtime service and wipes topic;
 * - reserved `_family` meta path never enters device roster sets.
 */
@RunWith(RobolectricTestRunner::class)
class FamilyDisbandConvergenceTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val key: SyncKey = MessageCrypto.deriveKey("family passphrase words", "disband-topic")

    @Before
    fun setUp() {
        clearAll()
        LocalDeviceId.useInTests("receiving-phone-id")
    }

    @After
    fun tearDown() {
        LocalDeviceId.useInTests(null)
        ParentSession.lock()
        clearAll()
    }

    private fun clearAll() {
        RosterStore(context).forgetAll()
        ReplicatedStateStore(context).forgetAll()
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit { clear() }
        context.getSharedPreferences("family_disband", Context.MODE_PRIVATE).edit { clear() }
        context.getSharedPreferences("heartbeat", Context.MODE_PRIVATE).edit { clear() }
    }

    private fun seedTopic(topic: String) {
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit {
            putBoolean(SyncConfigStore.KEY_ENABLED, true)
            putString(SyncConfigStore.KEY_TRANSPORT, "NTFY")
            putString(SyncConfigStore.KEY_SERVER, "https://ntfy.example.org")
            putString(SyncConfigStore.KEY_TOPIC, topic)
        }
    }

    private fun keyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private class RawSigner(private val keys: KeyPair) : Signer {
        override val publicKey: ByteArray get() = keys.public.encoded
        override fun sign(payload: ByteArray): ByteArray =
            Signature.getInstance("SHA256withECDSA").run {
                initSign(keys.private); update(payload); sign()
            }
    }

    private fun enrol(keys: KeyPair, role: SyncRole, name: String) {
        RosterStore(context).enrol(
            Vouch(
                id = Fingerprints.of(keys.public.encoded),
                name = name,
                role = role,
                publicKey = Fingerprints.encodeKey(keys.public.encoded),
            ),
            Instant.now(),
        )
    }

    private fun deliver(keys: KeyPair, type: SyncMessageType, role: SyncRole, fields: Map<String, String>, sentAt: Instant = Instant.now()): Boolean {
        val msg = SyncMessage(
            id = "m-${UUID.randomUUID()}",
            type = type,
            sender = Fingerprints.of(keys.public.encoded).value,
            sentAt = sentAt,
            fields = fields,
            senderKey = Fingerprints.encodeKey(keys.public.encoded),
            senderRole = role,
            senderName = "Sender",
        )
        val signed = MessageSignatures.sign(RawSigner(keys), SyncCodec.encode(msg))
        val envelope = MessageCrypto.seal(key, signed)
        return SyncReceiver(context, SyncPublisher(context)).receiveEnvelope(key, envelope)
    }

    private fun notificationCount(): Int = shadowOf(
        context.getSystemService(NotificationManager::class.java),
    ).allNotifications.size

    @Test
    fun `child receiving one-shot disband records persistent banner state and notifies once but keeps membership`() {
        RoleStore(context).choose(DeviceRole.CHILD)
        seedTopic("disband-topic")
        val parent = keyPair()
        enrol(parent, SyncRole.PARENT, "Mum")
        val parentId = Fingerprints.of(parent.public.encoded).value

        assertTrue(deliver(parent, SyncMessageType.FAMILY_DISBANDED, SyncRole.PARENT, emptyMap()))
        assertEquals("disband-topic", SyncConfigStore(context).load().topic)
        assertNotNull(FamilyDisbandStore(context).disbandedAtMillis)
        assertEquals(FamilyState.DISBANDED, FamilyStatus.read(context).state)
        // Topic still holds passphrase? Seeded topic only (no passphrase in test) -> FamilyStatus checks disband before isUsable, good.
        assertTrue(RosterStore(context).devices.any { it.id.value == parentId })
        assertEquals(1, notificationCount())

        // Replayed/second disband notice does not re-alert.
        assertTrue(deliver(parent, SyncMessageType.FAMILY_DISBANDED, SyncRole.PARENT, emptyMap()))
        assertEquals(1, notificationCount())
    }

    @Test
    fun `child offline past 30 minutes learns disband from replicated marker without one-shot envelope`() {
        RoleStore(context).choose(DeviceRole.CHILD)
        seedTopic("disband-topic")
        val parent = keyPair()
        enrol(parent, SyncRole.PARENT, "Mum")
        val origin = Fingerprints.of(parent.public.encoded).value
        val disbandAt = Instant.now().minusSeconds(45 * 60).toEpochMilli()

        val op = StateOp("roster/_family/disbanded", disbandAt.toString(), lamport = 5L, origin = origin)
        val applied = deliver(
            parent,
            SyncMessageType.STATE_OPS,
            SyncRole.PARENT,
            mapOf(SyncWireFields.FIELD_OPS to StateCodec.encodeOps(listOf(op))),
        )
        assertTrue(applied)

        assertEquals(disbandAt, FamilyDisbandStore(context).disbandedAtMillis)
        assertEquals(FamilyState.DISBANDED, FamilyStatus.read(context).state)
        assertEquals("child membership still intact", "disband-topic", SyncConfigStore(context).load().topic)
        // Reserved _family id never treated as device in known/pending/revoked ledgers.
        assertFalse(RosterStore(context).devices.any { it.id.value == "_family" })
        assertFalse(RosterStore(context).pending.any { it.id.value == "_family" })
        assertFalse("_family" in RosterStore(context).revokedParentIds())
        assertEquals(1, notificationCount())

        // Idempotent re-delivery of replica state does not re-alert or change timestamp.
        ReplicatedStateStore(context).receive(listOf(op))
        assertEquals(1, notificationCount())
    }

    @Test
    fun `parent offline past 30 minutes learns disband from replica marker and leaves cleanly`() {
        RoleStore(context).choose(DeviceRole.PARENT)
        seedTopic("disband-topic")
        val otherParent = keyPair()
        enrol(otherParent, SyncRole.PARENT, "Dad")
        val origin = Fingerprints.of(otherParent.public.encoded).value

        val op = StateOp("roster/_family/disbanded", System.currentTimeMillis().toString(), lamport = 5L, origin = origin)
        assertTrue(
            deliver(
                otherParent,
                SyncMessageType.STATE_OPS,
                SyncRole.PARENT,
                mapOf(SyncWireFields.FIELD_OPS to StateCodec.encodeOps(listOf(op))),
            ),
        )

        assertEquals("", SyncConfigStore(context).load().topic)
        assertNotNull(FamilyDisbandStore(context).disbandedAtMillis)
    }

    private class StopRecordingContext(base: Context) : ContextWrapper(base) {
        val stoppedIntents = mutableListOf<Intent>()
        override fun getApplicationContext(): Context = this
        override fun stopService(service: Intent): Boolean {
            stoppedIntents.add(service)
            return super.stopService(service)
        }
    }

    @Test
    fun `publisher leave directly stops realtime service too`() {
        val recording = StopRecordingContext(context)
        SyncPublisher(recording).leave()
        assertTrue(
            "leave() must stop RealtimeSyncService even when called via publisher directly",
            recording.stoppedIntents.any { it.component?.className == RealtimeSyncService::class.java.name },
        )
    }

    @Test
    fun `family devices screen shows persistent disband card with local leave and dismiss`() {
        RoleStore(context).choose(DeviceRole.CHILD)
        seedTopic("disband-topic")
        FamilyDisbandStore(context).record(System.currentTimeMillis())
        ParentSession.unlock()

        val activity = Robolectric.buildActivity(FamilyDevicesActivity::class.java).setup().get()
        val root = activity.window.decorView
        val title = activity.getString(R.string.family_disbanded_banner_title)
        assertTrue("disband card title visible on Devices screen", containsText(root, title))
        assertTrue("leave button visible", containsText(root, activity.getString(R.string.family_disbanded_leave_action)))
        assertTrue("dismiss button visible", containsText(root, activity.getString(R.string.family_disbanded_dismiss_action)))
    }

    private fun containsText(view: View, text: String): Boolean {
        if (view is TextView && view.text.toString() == text) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (containsText(view.getChildAt(i), text)) return true
            }
        }
        return false
    }
}
