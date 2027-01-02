package dev.schrammel.protego_parentis.sync

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.enforcement.NotificationIds
import dev.schrammel.protego_parentis.rules.Feature
import dev.schrammel.protego_parentis.rules.FeatureFlags
import dev.schrammel.protego_parentis.rules.RequestCoordinator
import dev.schrammel.protego_parentis.model.GrantTarget
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.Fingerprints
import dev.schrammel.protego_parentis.sync.core.MessageCrypto
import dev.schrammel.protego_parentis.sync.core.MessageSignatures
import dev.schrammel.protego_parentis.sync.core.ReplicationRules
import dev.schrammel.protego_parentis.sync.core.Signer
import dev.schrammel.protego_parentis.sync.core.StateCodec
import dev.schrammel.protego_parentis.sync.core.StateOp
import dev.schrammel.protego_parentis.sync.core.SyncCodec
import dev.schrammel.protego_parentis.sync.core.SyncKey
import dev.schrammel.protego_parentis.sync.core.SyncMessage
import dev.schrammel.protego_parentis.sync.core.SyncMessageType
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.Vouch
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration.Companion.minutes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class ReplicaRequestNotificationTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val topic = "req-notify-topic"
    private val passphrase = "req notify passphrase words"
    private val key: SyncKey = MessageCrypto.deriveKey(passphrase, topic)
    private lateinit var childKeys: KeyPair
    private lateinit var childId: String

    @Before
    fun setUp() {
        clearAll()
        LocalDeviceId.useInTests("parent-phone-notify")
        RoleStore(context).choose(DeviceRole.PARENT)
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit {
            putBoolean(SyncConfigStore.KEY_ENABLED, true)
            putString(SyncConfigStore.KEY_TRANSPORT, "NTFY")
            putString(SyncConfigStore.KEY_SERVER, "https://ntfy.example.org")
            putString(SyncConfigStore.KEY_TOPIC, topic)
            putString(SyncConfigStore.KEY_PASSPHRASE_LEGACY, passphrase)
        }
        childKeys = keyPair()
        childId = Fingerprints.of(childKeys.public.encoded).value
        RosterStore(context).enrol(
            Vouch(
                id = Fingerprints.of(childKeys.public.encoded),
                name = "Child phone",
                role = SyncRole.CHILD,
                publicKey = Fingerprints.encodeKey(childKeys.public.encoded),
            ),
            Instant.now(),
        )
    }

    @After
    fun tearDown() {
        LocalDeviceId.useInTests(null)
        clearAll()
        RoleStore(context).choose(DeviceRole.CHILD)
    }

    private fun clearAll() {
        RosterStore(context).forgetAll()
        ReplicatedStateStore(context).forgetAll()
        context.getSharedPreferences("replica_request_notifications", Context.MODE_PRIVATE).edit { clear() }
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit { clear() }
        val nm = context.getSystemService(NotificationManager::class.java)
        nm?.cancelAll()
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

    private fun childRaiseOps(entryId: String, minutes: Int, reason: String, extraField: Pair<String, String>? = null): List<StateOp> {
        val root = "requests/$entryId"
        val fields = mutableMapOf(
            "minutes" to minutes.toString(),
            "reason" to reason,
            "target" to "device",
            "targetLabel" to "Phone",
            "expiresAt" to (Instant.now().epochSecond + 3600).toString(),
            "by" to childId,
        )
        extraField?.let { (k, v) -> fields[k] = v }
        return fields.entries.mapIndexed { idx, (k, v) -> StateOp("$root/$k", v, (Instant.now().epochSecond * 10) + idx, childId) }
    }

    private fun deliverFromChild(type: SyncMessageType, fields: Map<String, String>): Boolean {
        val msg = SyncMessage(
            id = "req-msg-${UUID.randomUUID()}",
            type = type,
            sender = childId,
            sentAt = Instant.now(),
            fields = fields,
            senderKey = Fingerprints.encodeKey(childKeys.public.encoded),
            senderRole = SyncRole.CHILD,
            senderName = "Child phone",
        )
        val signed = MessageSignatures.sign(RawSigner(childKeys), SyncCodec.encode(msg))
        val envelope = MessageCrypto.seal(key, signed)
        return SyncReceiver(context, SyncPublisher(context)).receiveEnvelope(key, envelope)
    }

    private fun shadowNm() = shadowOf(context.getSystemService(NotificationManager::class.java))

    private fun incomingNotifications(): List<Notification> =
        listOfNotNull(shadowNm().getNotification(NotificationIds.INCOMING))

    @Test
    fun `parent is notified on replica raised request over SSE and deduped on later updates to same request`() {
        val entryId = ReplicationRules.streamId(Instant.now().epochSecond, "abc12345")
        assertTrue(
            deliverFromChild(
                SyncMessageType.STATE_OPS,
                mapOf("ops" to StateCodec.encodeOps(childRaiseOps(entryId, 20, "Homework app"))),
            ),
        )

        val active1 = incomingNotifications()
        assertEquals("parent must get one incoming request notification", 1, active1.size)
        assertEquals("requests_incoming", active1.single().channelId)
        assertTrue(active1.single().extras.getString(Notification.EXTRA_TEXT).orEmpty().contains("Homework app"))

        // A subsequent unrelated request notifies with its own text (replaces fixed-id notification):
        val entry2 = ReplicationRules.streamId(Instant.now().epochSecond, "def67890")
        deliverFromChild(
            SyncMessageType.STATE_OPS,
            mapOf("ops" to StateCodec.encodeOps(childRaiseOps(entry2, 30, "Reading"))),
        )
        val active2 = incomingNotifications()
        assertEquals(1, active2.size)
        assertTrue(active2.single().extras.getString(Notification.EXTRA_TEXT).orEmpty().contains("Reading"))

        // Novel field op on FIRST request's entry (simulating repair/partial update) must NOT re-alert R1 over R2:
        deliverFromChild(
            SyncMessageType.STATE_OPS,
            mapOf(
                "ops" to StateCodec.encodeOps(
                    listOf(
                        StateOp(
                            "requests/$entryId/customTouch",
                            "1",
                            (Instant.now().epochSecond * 10 + 99L),
                            childId,
                        ),
                    ),
                ),
            ),
        )
        val active3 = incomingNotifications()
        assertEquals(1, active3.size)
        assertTrue(
            "already-notified request R1 must not re-notify over newer R2",
            active3.single().extras.getString(Notification.EXTRA_TEXT).orEmpty().contains("Reading"),
        )
    }

    @Test
    fun `child submitting a request never posts incoming heads-up notification on its own phone`() {
        RoleStore(context).choose(DeviceRole.CHILD)
        LocalDeviceId.useInTests("child-self-phone")
        FeatureFlags(context).setEnabled(Feature.REQUESTS, true)
        context.getSystemService(NotificationManager::class.java)?.cancelAll()

        var raisedCallback: dev.schrammel.protego_parentis.model.Request? = null
        val coordinator = RequestCoordinator(context, onRaised = { raisedCallback = it })
        val submitted = coordinator.submit(GrantTarget.Device, 15.minutes, "More game time")

        assertNotNull(submitted)
        assertNotNull("replica raise callback still invoked", raisedCallback)
        val channelNotifications = shadowOf(context.getSystemService(NotificationManager::class.java))
            .allNotifications.filter { it.channelId == "requests_incoming" }
        assertTrue("child must not notify itself on incoming requests channel", channelNotifications.isEmpty())
    }
}
