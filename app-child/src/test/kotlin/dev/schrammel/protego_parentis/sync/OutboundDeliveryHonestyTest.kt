package dev.schrammel.protego_parentis.sync

import android.content.Context
import androidx.core.content.edit
import com.sun.net.httpserver.HttpServer
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.core.FamilyTransport
import dev.schrammel.protego_parentis.sync.core.MessageCrypto
import dev.schrammel.protego_parentis.sync.core.MessageFragments
import dev.schrammel.protego_parentis.sync.core.MessageSignatures
import dev.schrammel.protego_parentis.sync.core.Signer
import dev.schrammel.protego_parentis.sync.core.SyncCodec
import dev.schrammel.protego_parentis.sync.core.SyncKey
import dev.schrammel.protego_parentis.sync.core.SyncMessageType
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.TransportFailureKind
import dev.schrammel.protego_parentis.sync.core.TransportKind
import dev.schrammel.protego_parentis.sync.core.TransportResult
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class OutboundDeliveryHonestyTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val topic = "outbox-honesty-topic"

    @Before
    fun setUp() {
        clearAll()
        LocalDeviceId.useInTests("outbox-parent-id")
        RoleStore(context).choose(DeviceRole.PARENT)
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit {
            putBoolean(SyncConfigStore.KEY_ENABLED, true)
            putString(SyncConfigStore.KEY_TRANSPORT, "NTFY")
            putString(SyncConfigStore.KEY_SERVER, "https://ntfy.example.org")
            putString(SyncConfigStore.KEY_TOPIC, topic)
            putString(SyncConfigStore.KEY_PASSPHRASE_LEGACY, "outbox passphrase words")
        }
    }

    @After
    fun tearDown() {
        Transports.useFactoryForTests(null)
        LocalDeviceId.useInTests(null)
        clearAll()
    }

    private fun clearAll() {
        OneShotOutbox(context).clearAll()
        ReplicatedStateStore(context).forgetAll()
        SyncConfigStore(context).clearRateLimit()
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit { clear() }
    }

    private fun runSyncBarrier() {
        val latch = CountDownLatch(1)
        SyncKeying.execute { latch.countDown() }
        assertTrue("SyncKeying barrier timed out", latch.await(15, TimeUnit.SECONDS))
    }

    private class RawSigner(private val keys: KeyPair) : Signer {
        override val publicKey: ByteArray get() = keys.public.encoded
        override fun sign(payload: ByteArray): ByteArray =
            Signature.getInstance("SHA256withECDSA").run {
                initSign(keys.private); update(payload); sign()
            }
    }

    private fun keyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    @Test
    fun `NtfyTransport over loopback HTTP parses 429 Retry-After and detects 200 attachment conversion`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val mode = AtomicReference("rate_limit")
        server.createContext("/") { exchange ->
            val body: String
            val code: Int
            when (mode.get()) {
                "rate_limit" -> {
                    code = 429
                    exchange.responseHeaders.set("Retry-After", "30")
                    body = """{"code":42901,"http":429,"error":"limit reached for visitor"}"""
                }
                "attachment" -> {
                    code = 200
                    body = """{"id":"abc","time":1700000000,"event":"message","topic":"t","message":"http://127.0.0.1/f","attachment":{"name":"f","url":"http://127.0.0.1/f","size":20}}"""
                }
                else -> {
                    code = 200
                    body = """{"id":"abc","time":1700000000,"event":"message","topic":"t","message":"env-ciphertext"}"""
                }
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val port = server.address.port
            val transport = NtfyTransport("http://127.0.0.1:$port", "t")

            val r429 = transport.publish("ciphertext-envelope")
            assertTrue(r429 is TransportResult.Failed)
            val failed = r429 as TransportResult.Failed
            assertEquals(429, failed.httpStatus)
            assertEquals(30L, failed.retryAfterSeconds)
            assertEquals(42901, failed.ntfyErrorCode)

            mode.set("attachment")
            val rAttachment = transport.publish("oversized-envelope")
            assertTrue("200 with attachment object must be reported as failure, not Ok", rAttachment is TransportResult.Failed)
            assertEquals(200, (rAttachment as TransportResult.Failed).httpStatus)

            mode.set("normal")
            val rOk = transport.publish("normal-envelope")
            assertTrue("normal 200 message body is Ok", rOk is TransportResult.Ok)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `buildHttpFailure parses HTTP-date Retry-After and Retry-After header on poll`() {
        val futureDate = DateTimeFormatter.RFC_1123_DATE_TIME.format(
            ZonedDateTime.now(ZoneOffset.UTC).plusSeconds(40),
        )
        val transport = NtfyTransport("https://example.invalid", "t")
        val failed = transport.buildHttpFailure(429, futureDate, null, """{"code":42905}""")
        assertEquals(429, failed.httpStatus)
        assertEquals(42905, failed.ntfyErrorCode)
        assertNotNull(failed.retryAfterSeconds)
        assertTrue(failed.retryAfterSeconds!! in 20..40)
    }

    @Test
    fun `poll and SSE skip attachment messages rather than treating URL as envelope`() {
        val line = """{"event":"message","id":"m1","time":1700000000,"message":"http://example.invalid/a.bin","attachment":{"url":"http://example.invalid/a.bin"}}"""
        val batch = NtfyTransport("https://example.invalid", "t").readPollBatch(
            java.io.BufferedReader(java.io.StringReader("$line\n")),
        )
        assertTrue(batch.envelopes.isEmpty())
        assertNull(RealtimeSseEnvelope.parse("data: $line"))
    }

    @Test
    fun `publishOps keeps pending ops uncleared on 429 and attachment failure and clears on confirmed Ok`() {
        val state = ReplicatedStateStore(context)
        state.write("policy/package.test/blocked", "true", "outbox-parent-id", SyncRole.PARENT)
        assertTrue(state.pending.isNotEmpty())

        val resultRef = AtomicReference<TransportResult<Unit>>(
            TransportResult.Failed("rate limited", TransportFailureKind.HTTP_ERROR, 429, retryAfterSeconds = 30),
        )
        val publishCount = AtomicInteger(0)
        val onSentCalls = AtomicInteger(0)
        Transports.useFactoryForTests {
            object : FamilyTransport {
                override val kind: TransportKind = TransportKind.NTFY
                override val maxEnvelopeChars: Int = 3800
                override fun publish(envelope: String): TransportResult<Unit> {
                    publishCount.incrementAndGet()
                    return resultRef.get()
                }
                override fun poll(since: Instant) = TransportResult.Ok(emptyList<String>())
            }
        }

        val publisher = SyncPublisher(context, RawSigner(keyPair()))
        publisher.publishOps(state.pending, onSent = { state.clearPending(state.pending); onSentCalls.incrementAndGet() })
        runSyncBarrier()
        assertEquals("onSent never called on 429", 0, onSentCalls.get())
        assertTrue("pending ops kept on 429", state.pending.isNotEmpty())
        assertNotNull("429 persists rate limit backoff", SyncConfigStore(context).rateLimitedUntil())

        // While rate-limited a Lock Now is queued without touching network.
        val lockOutcomes = mutableListOf<PublishOutcome>()
        val lockLatch = CountDownLatch(1)
        publisher.publishLockNow {
            lockOutcomes += it
            lockLatch.countDown()
        }
        assertTrue(lockLatch.await(15, TimeUnit.SECONDS))
        assertEquals(listOf(PublishOutcome.QUEUED), lockOutcomes)
        val postsWhileLimited = publishCount.get()
        assertEquals("only STATE_OPS attempted before rate limit", 1, postsWhileLimited)

        // Simulate attachment-conversion failure (HTTP 200 but transport Failed) after clearing rate limit:
        SyncConfigStore(context).clearRateLimit()
        resultRef.set(TransportResult.Failed("attachment conversion", TransportFailureKind.HTTP_ERROR, 200))
        publisher.publishOps(state.pending, onSent = { state.clearPending(state.pending); onSentCalls.incrementAndGet() })
        runSyncBarrier()
        assertEquals(0, onSentCalls.get())
        assertTrue("pending ops kept on attachment failure", state.pending.isNotEmpty())

        // Clear pending before leaving so flushOutbox in poll cannot retry leftover lock in later asserts.
        OneShotOutbox(context).clearAll()

        resultRef.set(TransportResult.Ok(Unit))
        publisher.publishOps(state.pending, onSent = { state.clearPending(state.pending); onSentCalls.incrementAndGet() })
        runSyncBarrier()
        assertEquals(1, onSentCalls.get())
        assertTrue("pending cleared only on confirmed Ok", state.pending.isEmpty())
    }

    @Test
    fun `outbox retry after 429 waits for Retry-After and re-sends identical ciphertext with same message id`() {
        val base = Instant.now().minusSeconds(5)
        val virtualNow = AtomicReference(base)
        val attempted = mutableListOf<String>()
        val firstFailed = AtomicBoolean(true)

        val fake = object : FamilyTransport {
            override val kind: TransportKind = TransportKind.NTFY
            override val maxEnvelopeChars: Int = 3800
            override fun publish(envelope: String): TransportResult<Unit> {
                attempted += envelope
                if (firstFailed.get()) {
                    firstFailed.set(false)
                    return TransportResult.Failed("rate limited", TransportFailureKind.HTTP_ERROR, 429, retryAfterSeconds = 30)
                }
                return TransportResult.Ok(Unit)
            }
            override fun poll(since: Instant) = TransportResult.Ok(emptyList<String>())
        }
        Transports.useFactoryForTests { fake }

        val config = SyncConfigStore(context)
        val outbox = OneShotOutbox(context)
        val transmitter = MessageTransmitter(
            context = context,
            config = config,
            roles = RoleStore(context),
            signer = RawSigner(keyPair()),
            now = { virtualNow.get() },
            outbox = outbox,
            scheduleRetry = { _, _ -> }, // test drives virtual time explicitly
        )

        val outcomes = mutableListOf<PublishOutcome>()
        val latch = CountDownLatch(1)
        transmitter.send(SyncMessageType.LOCK_NOW, emptyMap(), id = "lock-fixed-123") { o ->
            outcomes += o
            latch.countDown()
        }
        assertTrue(latch.await(15, TimeUnit.SECONDS))
        assertEquals(listOf(PublishOutcome.QUEUED), outcomes)
        assertEquals(1, attempted.size)
        assertEquals(1, outbox.allEntries(virtualNow.get().toEpochMilli()).size)

        // At t+10s (< Retry-After 30s) flush must NOT hit network:
        virtualNow.set(base.plusSeconds(10))
        transmitter.flushDueOutbox()
        runSyncBarrier()
        assertEquals("no publish before Retry-After elapsed", 1, attempted.size)

        // At t+31s retry fires with byte-identical ciphertext:
        virtualNow.set(base.plusSeconds(31))
        transmitter.flushDueOutbox()
        runSyncBarrier()
        assertEquals(2, attempted.size)
        assertEquals("retry sends byte-identical ciphertext (same id and signature)", attempted[0], attempted[1])
        assertTrue("outbox cleared after confirmed delivery", outbox.allEntries(virtualNow.get().toEpochMilli()).isEmpty())

        // Decode sealed plaintext to prove message id preserved:
        val key: SyncKey = MessageCrypto.deriveKey("outbox passphrase words", topic)
        val opened = (MessageCrypto.open(key, attempted[1]) as dev.schrammel.protego_parentis.sync.core.DecryptResult.Opened).plaintext
        val payload = MessageSignatures.split(opened)!!
        val decoded = SyncCodec.decode(payload.body)
        assertEquals("lock-fixed-123", decoded?.id)
    }

    @Test
    fun `expired Lock Now in outbox is never delivered late`() {
        val base = Instant.now().minusSeconds(10)
        val virtualNow = AtomicReference(base)
        val attempted = AtomicInteger(0)
        Transports.useFactoryForTests {
            object : FamilyTransport {
                override val kind: TransportKind = TransportKind.NTFY
                override val maxEnvelopeChars: Int = 3800
                override fun publish(envelope: String): TransportResult<Unit> {
                    attempted.incrementAndGet()
                    return TransportResult.Failed("unreachable", TransportFailureKind.UNREACHABLE, null)
                }
                override fun poll(since: Instant) = TransportResult.Ok(emptyList<String>())
            }
        }
        val transmitter = MessageTransmitter(
            context = context,
            config = SyncConfigStore(context),
            roles = RoleStore(context),
            signer = RawSigner(keyPair()),
            now = { virtualNow.get() },
            scheduleRetry = { _, _ -> },
        )
        val latch = CountDownLatch(1)
        transmitter.send(SyncMessageType.LOCK_NOW, emptyMap(), id = "lock-ttl-test") { latch.countDown() }
        assertTrue(latch.await(15, TimeUnit.SECONDS))
        assertEquals(1, attempted.get())

        // Advance 6 minutes — past LOCK_NOW's 5-minute TTL:
        virtualNow.set(base.plusSeconds(370))
        transmitter.flushDueOutbox()
        runSyncBarrier()
        assertEquals("expired Lock Now never delivered", 1, attempted.get())
        assertTrue(OneShotOutbox(context).allEntries(virtualNow.get().toEpochMilli()).isEmpty())
    }

    @Test
    fun `fragment loop stops remaining chunks on failure and non-durable type reports FAILED`() {
        val calls = mutableListOf<String>()
        val succeed = AtomicBoolean(false)
        val fake = object : FamilyTransport {
            override val kind: TransportKind = TransportKind.NTFY
            override val maxEnvelopeChars: Int = 120
            override fun publish(envelope: String): TransportResult<Unit> {
                calls += envelope
                if (!succeed.get() && calls.size >= 2) {
                    return TransportResult.Failed("server error", TransportFailureKind.HTTP_ERROR, 503)
                }
                return TransportResult.Ok(Unit)
            }
            override fun poll(since: Instant) = TransportResult.Ok(emptyList<String>())
        }
        Transports.useFactoryForTests { fake }

        val outbox = OneShotOutbox(context)
        val virtualNow = java.util.concurrent.atomic.AtomicReference(Instant.now())
        val transmitter = MessageTransmitter(
            context = context,
            config = SyncConfigStore(context),
            roles = RoleStore(context),
            signer = RawSigner(keyPair()),
            now = { virtualNow.get() },
            outbox = outbox,
            scheduleRetry = { _, _ -> },
        )

        // Non-outbox type HEARTBEAT reports FAILED immediately, never QUEUED:
        val hbLatch = CountDownLatch(1)
        val hbOutcomes = mutableListOf<PublishOutcome>()
        transmitter.send(SyncMessageType.HEARTBEAT, mapOf("pad" to "x".repeat(500)), id = "hb-frag-1") {
            hbOutcomes += it
            hbLatch.countDown()
        }
        assertTrue(hbLatch.await(15, TimeUnit.SECONDS))
        assertEquals(listOf(PublishOutcome.FAILED), hbOutcomes)
        assertEquals("chunk 1 and failing chunk 2 attempted, chunk 3 never attempted", 2, calls.size)
        val totalPieces = MessageFragments.parse(calls.first())!!.total
        assertTrue(totalPieces > 2)
        assertTrue(outbox.allEntries().isEmpty())

        // Durable type BONUS_GRANTED with multi-chunk partial failure queues for whole-group retry:
        succeed.set(false)
        calls.clear()
        val bonusLatch = CountDownLatch(1)
        val bonusOutcomes = mutableListOf<PublishOutcome>()
        transmitter.send(SyncMessageType.BONUS_GRANTED, mapOf("minutes" to "20", "pad" to "y".repeat(500)), id = "bonus-frag-1") {
            bonusOutcomes += it
            bonusLatch.countDown()
        }
        assertTrue(bonusLatch.await(15, TimeUnit.SECONDS))
        assertEquals(listOf(PublishOutcome.QUEUED), bonusOutcomes)
        assertEquals(2, calls.size)
        val bonusGroupTotal = MessageFragments.parse(calls.first())!!.total
        assertTrue(bonusGroupTotal > 2)

        // Now let retry succeed and check full group re-sent:
        calls.clear()
        succeed.set(true)
        virtualNow.set(virtualNow.get().plusSeconds(10))
        transmitter.flushDueOutbox()
        runSyncBarrier()
        assertEquals("whole group of $bonusGroupTotal chunks re-sent on retry", bonusGroupTotal, calls.size)
        assertTrue(outbox.allEntries().isEmpty())
        assertFalse(outbox.allEntries().any { it.id == "bonus-frag-1" })
    }
}
