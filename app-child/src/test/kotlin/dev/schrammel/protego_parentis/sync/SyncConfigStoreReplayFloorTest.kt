package dev.schrammel.protego_parentis.sync

import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.sync.core.Admission
import dev.schrammel.protego_parentis.sync.core.RejectReason
import dev.schrammel.protego_parentis.sync.core.ReplayGuard
import dev.schrammel.protego_parentis.sync.core.SeenMessage
import dev.schrammel.protego_parentis.sync.core.SyncMessage
import dev.schrammel.protego_parentis.sync.core.SyncMessageType
import dev.schrammel.protego_parentis.sync.core.TransportKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.Instant

/**
 * Pins the anti-ratchet bound and leave/family-change reset on the persisted
 * replay floor (#494). The pure guard's wind-back behaviour (#273) stays intact
 * — covered by ReplayGuardTest in core-sync.
 */
@RunWith(RobolectricTestRunner::class)
class SyncConfigStoreReplayFloorTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val now: Instant = Instant.parse("2027-01-02T12:00:00Z")

    @Before
    fun clearPrefs() {
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit { clear() }
    }

    private fun message(id: String, sentAt: Instant, type: SyncMessageType = SyncMessageType.BONUS_GRANTED) =
        SyncMessage(id = id, type = type, sender = "parent", sentAt = sentAt)

    @Test
    fun `a chain of small future offsets cannot ratchet the persisted floor ahead of skew allowance`() {
        val store = SyncConfigStore(context)
        var seen = emptyList<SeenMessage>()
        for (step in 1..20) {
            val sentAt = now.plusSeconds(step * 4 * 60L)
            val floor = store.replayFloor(now)
            val admitted = ReplayGuard.admit(message("m$step", sentAt), now, seen, floor)
            if (admitted.isAccepted) {
                seen = ReplayGuard.remember(message("m$step", sentAt), now, seen).seen
                store.rememberSeen(seen, now)
            }
        }

        val floor = store.replayFloor(now)!!
        assertTrue(
            "floor must never exceed real now + clock skew allowance, was $floor",
            !floor.isAfter(now.plusSeconds(ReplayGuard.CLOCK_SKEW_ALLOWANCE.inWholeSeconds)),
        )
        // Once real time advances to match the messages, ordinary fresh traffic is admitted.
        val laterNow = now.plusSeconds(30 * 60)
        val verdict = ReplayGuard.admit(
            message("fresh", laterNow),
            laterNow,
            store.seenMessages(),
            store.replayFloor(laterNow),
        )
        assertEquals(Admission.Accept, verdict)
    }

    @Test
    fun `a poisoned floor already on disk is clamped and heals without wiping app data`() {
        val prefs = context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE)
        prefs.edit { putLong(SyncConfigStore.KEY_REPLAY_FLOOR, now.plusSeconds(2 * 3600).epochSecond) }

        val store = SyncConfigStore(context)
        val floor = store.replayFloor(now)
        assertEquals(now, floor)
        // A fresh real-time command at now is accepted rather than TOO_OLD against floor.
        assertTrue(
            ReplayGuard.admit(message("fresh-cmd", now), now, emptyList(), store.replayFloor(now)).isAccepted,
        )
    }

    @Test
    fun `legitimate floor behind real now is not reset`() {
        val prefs = context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE)
        val earlier = now.minusSeconds(3600)
        prefs.edit { putLong(SyncConfigStore.KEY_REPLAY_FLOOR, earlier.epochSecond) }

        assertEquals(earlier, SyncConfigStore(context).replayFloor(now))
        assertEquals(
            dev.schrammel.protego_parentis.sync.core.Admission.Reject(RejectReason.TOO_OLD),
            ReplayGuard.admit(
                message("old", earlier.minusSeconds(3600)),
                earlier.plusSeconds(60),
                emptyList(),
                SyncConfigStore(context).replayFloor(earlier.plusSeconds(60)),
            ),
        )
    }

    @Test
    fun `leave and forget clear persisted seen ids and replay floor`() {
        val store = SyncConfigStore(context)
        store.rememberSeen(listOf(SeenMessage("id-1", now)), now)
        assertTrue(store.seenMessages().isNotEmpty())
        assertTrue(store.replayFloor(now) != null)

        FamilyData.forget(context)

        assertTrue(SyncConfigStore(context).seenMessages().isEmpty())
        assertTrue(SyncConfigStore(context).replayFloor(now) == null)
    }

    @Test
    fun `changing topic clears replay floor and seen ids from the previous family`() {
        val store = SyncConfigStore(context)
        val first = dev.schrammel.protego_parentis.sync.core.FamilyToken(
            TransportKind.NTFY, "https://ntfy.example.com", "topic-one",
        )
        val second = dev.schrammel.protego_parentis.sync.core.FamilyToken(
            TransportKind.NTFY, "https://ntfy.example.com", "topic-two",
        )
        // join uses keystore sealing (unavailable under Robolectric), seed topic directly.
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE)
            .edit { putString(SyncConfigStore.KEY_TOPIC, first.topic) }
        store.rememberSeen(listOf(SeenMessage("id-1", now)), now)

        store.save(true, TransportKind.NTFY, first.serverUrl, second.topic, "")

        assertTrue(store.seenMessages().isEmpty())
        assertTrue(store.replayFloor(now) == null)
    }
}
