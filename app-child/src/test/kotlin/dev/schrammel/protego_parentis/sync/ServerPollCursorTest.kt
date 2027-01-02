package dev.schrammel.protego_parentis.sync

import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.sync.core.FamilyTransport
import dev.schrammel.protego_parentis.sync.core.MessageCrypto
import dev.schrammel.protego_parentis.sync.core.PollBatch
import dev.schrammel.protego_parentis.sync.core.PollCursor
import dev.schrammel.protego_parentis.sync.core.TransportKind
import dev.schrammel.protego_parentis.sync.core.TransportResult
import java.io.BufferedReader
import java.io.StringReader
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ServerPollCursorTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        LocalDeviceId.useInTests("poll-cursor-phone")
        ReplicatedStateStore(context).forgetAll()
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit {
            clear()
            putBoolean(SyncConfigStore.KEY_ENABLED, true)
            putString(SyncConfigStore.KEY_TRANSPORT, "NTFY")
            putString(SyncConfigStore.KEY_SERVER, "https://ntfy.example.org")
            putString(SyncConfigStore.KEY_TOPIC, "server-cursor-topic")
            putString(SyncConfigStore.KEY_PASSPHRASE_LEGACY, "cursor passphrase words")
        }
    }

    @After
    fun tearDown() {
        Transports.useFactoryForTests(null)
        LocalDeviceId.useInTests(null)
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit { clear() }
        ReplicatedStateStore(context).forgetAll()
    }

    @Test
    fun `NtfyTransport pollBatch extracts server message id and time from JSON lines`() {
        val transport = NtfyTransport("https://example.invalid", "test-topic")
        val line1 = """{"event":"message","id":"ntfy-abc-1","time":1700000001,"message":"env1"}"""
        val line2 = """{"event":"message","id":"ntfy-abc-2","time":1700000005,"message":"env2"}"""
        val batch = transport.readPollBatch(BufferedReader(StringReader("$line1\n$line2\n")), serverTimeSeconds = 1700000010)

        assertEquals(listOf("env1", "env2"), batch.envelopes)
        assertEquals("ntfy-abc-2", batch.lastMessageId)
        assertEquals(1700000005L, batch.lastMessageTimeSeconds)
        assertEquals(1700000010L, batch.serverTimeSeconds)
    }

    @Test
    fun `pollNow resumes from server time rather than post-apply local completion time`() {
        val cursors = mutableListOf<PollCursor>()
        Transports.useFactoryForTests {
            object : FamilyTransport {
                override val kind: TransportKind = TransportKind.NTFY
                override val maxEnvelopeChars: Int = 3800
                override fun publish(envelope: String) = TransportResult.Ok(Unit)
                override fun poll(since: Instant): TransportResult<List<String>> = TransportResult.Ok(emptyList())
                override fun pollBatch(cursor: PollCursor): TransportResult<PollBatch> {
                    cursors += cursor
                    val n = cursors.size
                    return TransportResult.Ok(
                        PollBatch(
                            envelopes = emptyList(),
                            lastMessageId = "msg-server-$n",
                            lastMessageTimeSeconds = 1_700_000_000L + n * 10,
                        ),
                    )
                }
            }
        }

        val receiver = SyncReceiver(context, SyncPublisher(context))
        val latch1 = CountDownLatch(1)
        receiver.pollNow { latch1.countDown() }
        assertTrue(latch1.await(15, TimeUnit.SECONDS))

        SyncConfigStore(context).recordPolledAt(Instant.now().plusSeconds(600))

        val latch2 = CountDownLatch(1)
        receiver.pollNow { latch2.countDown() }
        assertTrue(latch2.await(15, TimeUnit.SECONDS))

        assertEquals(2, cursors.size)
        val secondSince = cursors[1].sinceTimeSeconds!!
        assertTrue(
            "second poll must resume from server time 1700000010 minus overlap, got $secondSince",
            secondSince in (1_700_000_000L + 10 - POLL_OVERLAP_SECONDS - 1)..(1_700_000_000L + 10),
        )
        assertEquals("msg-server-1", cursors[1].afterMessageId)
    }

    @Test
    fun `server cursor is ignored when topic changes`() {
        val store = SyncConfigStore(context)
        store.recordPollCursor("topic-A", serverTimeSeconds = 1700000000L, messageId = "id-A")
        assertEquals("id-A", store.serverPollCursor("topic-A").afterMessageId)
        assertNull(store.serverPollCursor("topic-B").afterMessageId)
        assertNull(store.serverPollCursor("topic-B").sinceTimeSeconds)
    }

    @Test
    fun `stream delivery still leaves server poll cursor untouched`() {
        val store = SyncConfigStore(context)
        store.recordPollCursor("server-cursor-topic", serverTimeSeconds = 1700000000L, messageId = "msg-1")
        val receiver = SyncReceiver(context, SyncPublisher(context))
        val key = MessageCrypto.deriveKey("pw-long-enough-passphrase", "topic")
        receiver.receiveEnvelope(key, "not-a-valid-envelope")

        assertEquals("msg-1", store.serverPollCursor("server-cursor-topic").afterMessageId)
        assertEquals(1700000000L, store.serverPollCursor("server-cursor-topic").sinceTimeSeconds)
    }
}
