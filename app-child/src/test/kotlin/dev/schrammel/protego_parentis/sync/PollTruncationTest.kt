package dev.schrammel.protego_parentis.sync

import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_BATTERY
import dev.schrammel.protego_parentis.sync.SyncWireFields.FIELD_POLICY_VERSION
import dev.schrammel.protego_parentis.sync.core.FamilyTransport
import dev.schrammel.protego_parentis.sync.core.Fingerprints
import dev.schrammel.protego_parentis.sync.core.MessageCrypto
import dev.schrammel.protego_parentis.sync.core.MessageFragments
import dev.schrammel.protego_parentis.sync.core.MessageSignatures
import dev.schrammel.protego_parentis.sync.core.PollBatch
import dev.schrammel.protego_parentis.sync.core.PollCursor
import dev.schrammel.protego_parentis.sync.core.Signer
import dev.schrammel.protego_parentis.sync.core.SyncCodec
import dev.schrammel.protego_parentis.sync.core.SyncKey
import dev.schrammel.protego_parentis.sync.core.SyncMessage
import dev.schrammel.protego_parentis.sync.core.SyncMessageType
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.TransportKind
import dev.schrammel.protego_parentis.sync.core.TransportResult
import dev.schrammel.protego_parentis.sync.core.Vouch
import java.io.BufferedReader
import java.io.StringReader
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Pins poll pagination and truncation handling (#496): backlog past 200
 * envelopes is fetched in pages and never skipped by advancing `since` past
 * unread tail, and fragment groups straddling a page boundary still reassemble.
 */
@RunWith(RobolectricTestRunner::class)
class PollTruncationTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val topic = "truncation-topic"
    private val key: SyncKey = MessageCrypto.deriveKey("truncation passphrase words", topic)
    private lateinit var childKeys: KeyPair
    private lateinit var childId: String

    @Before
    fun setUp() {
        clearAll()
        LocalDeviceId.useInTests("parent-phone")
        RoleStore(context).choose(DeviceRole.PARENT)
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit {
            putBoolean(SyncConfigStore.KEY_ENABLED, true)
            putString(SyncConfigStore.KEY_TRANSPORT, "NTFY")
            putString(SyncConfigStore.KEY_SERVER, "https://ntfy.example.org")
            putString(SyncConfigStore.KEY_TOPIC, topic)
            putString(SyncConfigStore.KEY_PASSPHRASE_LEGACY, "truncation passphrase words")
        }
        childKeys = keyPair()
        childId = Fingerprints.of(childKeys.public.encoded).value
        RosterStore(context).enrol(
            Vouch(
                id = Fingerprints.of(childKeys.public.encoded),
                name = "Child",
                role = SyncRole.CHILD,
                publicKey = Fingerprints.encodeKey(childKeys.public.encoded),
            ),
            Instant.now(),
        )
    }

    @After
    fun tearDown() {
        Transports.useFactoryForTests(null)
        LocalDeviceId.useInTests(null)
        clearAll()
    }

    private fun clearAll() {
        RosterStore(context).forgetAll()
        ReplicatedStateStore(context).forgetAll()
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit { clear() }
        context.getSharedPreferences("heartbeat", Context.MODE_PRIVATE).edit { clear() }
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

    private fun sealHeartbeat(battery: Int, policyVersion: Long = battery.toLong(), sentAt: Instant = Instant.now()): String {
        val msg = SyncMessage(
            id = UUID.randomUUID().toString(),
            type = SyncMessageType.HEARTBEAT,
            sender = childId,
            sentAt = sentAt,
            fields = mapOf(FIELD_BATTERY to battery.toString(), FIELD_POLICY_VERSION to policyVersion.toString()),
            senderKey = Fingerprints.encodeKey(childKeys.public.encoded),
            senderRole = SyncRole.CHILD,
            senderName = "Child",
        )
        val signed = MessageSignatures.sign(RawSigner(childKeys), SyncCodec.encode(msg))
        return MessageCrypto.seal(key, signed)
    }

    private class CacheItem(val id: String, val timeSeconds: Long, val wire: String)

    private class SimulatedNtfy(val items: List<CacheItem>) : FamilyTransport {
        override val kind: TransportKind = TransportKind.NTFY
        override val maxEnvelopeChars: Int = 3800
        val requestedCursors = mutableListOf<PollCursor>()

        override fun publish(envelope: String) = TransportResult.Ok(Unit)

        override fun poll(since: Instant): TransportResult<List<String>> =
            TransportResult.Ok(items.filter { it.timeSeconds >= since.epochSecond }.map { it.wire })

        override fun pollBatch(cursor: PollCursor): TransportResult<PollBatch> {
            requestedCursors += cursor
            val after: List<CacheItem> = cursor.afterMessageId?.let { lastId ->
                val idx = items.indexOfFirst { it.id == lastId }
                if (idx >= 0) items.drop(idx + 1) else items.filter { it.timeSeconds > (cursor.sinceTimeSeconds ?: 0L) }
            } ?: items.filter { it.timeSeconds > (cursor.sinceTimeSeconds ?: 0L) }
            val page = after.take(200)
            return TransportResult.Ok(
                PollBatch(
                    envelopes = page.map { it.wire },
                    lastMessageId = page.lastOrNull()?.id,
                    lastMessageTimeSeconds = page.lastOrNull()?.timeSeconds,
                    truncated = after.size > 200,
                ),
            )
        }
    }

    @Test
    fun `readPollBatch reports truncation only when a real extra message exists and anchors on 200th included`() {
        val lines200 = (0 until 200).joinToString("\n") { i ->
            """{"event":"message","id":"m$i","time":${1700000000 + i},"message":"env$i"}"""
        }
        val exact = NtfyTransport("https://example.invalid", "t")
            .readPollBatch(BufferedReader(StringReader("$lines200\n")))
        assertEquals(200, exact.envelopes.size)
        assertTrue("exactly 200 messages is not truncated when EOF follows", !exact.truncated)
        assertEquals("m199", exact.lastMessageId)

        val extraLine = """{"event":"message","id":"m200","time":1700000200,"message":"env200"}"""
        val over = NtfyTransport("https://example.invalid", "t")
            .readPollBatch(BufferedReader(StringReader("$lines200\n$extraLine\n")))
        assertEquals(200, over.envelopes.size)
        assertTrue("201st message means truncated", over.truncated)
        assertEquals("anchor must stay on last INCLUDED message so page 2 resumes at m200", "m199", over.lastMessageId)
        assertEquals(1700000199L, over.lastMessageTimeSeconds)
    }

    @Test
    fun `pollNow fetches all pages past 200 so messages beyond position 200 and 400 are applied`() {
        val baseTime = Instant.now().epochSecond - 100
        val cache = (0 until 450).map { i ->
            CacheItem("id-$i", baseTime + i, sealHeartbeat(battery = i, sentAt = Instant.ofEpochSecond(baseTime + i)))
        }
        val relay = SimulatedNtfy(cache)
        Transports.useFactoryForTests { relay }

        val receiver = SyncReceiver(context, SyncPublisher(context))
        val summaries = mutableListOf<String>()
        val latch = CountDownLatch(1)
        receiver.pollNow { s -> summaries += s; latch.countDown() }
        assertTrue(latch.await(30, TimeUnit.SECONDS))

        assertEquals(listOf("450 applied"), summaries)
        assertEquals("all 3 pages (200 + 200 + 50) fetched", 3, relay.requestedCursors.size)
        val latest = HeartbeatStore(context).latestFor(childId)
        assertEquals("heartbeat past position 400 applied", 449, latest?.batteryPercent)
        assertEquals("durable cursor ends at final relay message id, not mid-list", "id-449", SyncConfigStore(context).serverPollCursor(topic).afterMessageId)
    }

    @Test
    fun `fragments straddling the 200-message page boundary reassemble and apply in one poll`() {
        val baseTime = Instant.now().epochSecond - 200
        val specialBattery = 777
        val specialEnvelope = sealHeartbeat(battery = specialBattery, sentAt = Instant.now())
        val pieces = MessageFragments.split("frag-group-1", specialEnvelope, maxWireChars = 90)
        assertTrue("test envelope must produce multiple fragments", pieces.size >= 2)

        // Place pieces at indices 198, 199, 200, 201 (straddling page 1 / page 2 boundary).
        val fillerSentAt = Instant.now().minusSeconds(60)
        val items = mutableListOf<CacheItem>()
        for (i in 0 until 198) items.add(CacheItem("pre-$i", baseTime + i, sealHeartbeat(battery = 10, sentAt = fillerSentAt)))
        pieces.forEachIndexed { pIdx, piece ->
            items.add(CacheItem("frag-piece-$pIdx", baseTime + 198 + pIdx, piece))
        }
        while (items.size < 260) {
            val i = items.size
            items.add(CacheItem("post-$i", baseTime + i, sealHeartbeat(battery = 20, sentAt = fillerSentAt)))
        }

        val relay = SimulatedNtfy(items)
        Transports.useFactoryForTests { relay }

        val receiver = SyncReceiver(context, SyncPublisher(context))
        val summaries = mutableListOf<String>()
        val latch = CountDownLatch(1)
        receiver.pollNow { s -> summaries += s; latch.countDown() }
        assertTrue(latch.await(30, TimeUnit.SECONDS))

        assertEquals(1, summaries.size)
        assertEquals("two pages fetched to straddle 200", 2, relay.requestedCursors.size)
        assertEquals(
            "fragmented message spanning pages 1 and 2 must reassemble and apply",
            specialBattery,
            HeartbeatStore(context).latestFor(childId)?.batteryPercent,
        )
    }
}
