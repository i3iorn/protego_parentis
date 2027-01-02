package dev.schrammel.protego_parentis.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

class SyncReceiverPollCursorTest {

    @Test
    fun `a future poll cursor is ignored so catch-up still fetches messages`() {
        val now = Instant.parse("2026-12-20T12:00:00Z")
        val future = now.plus(Duration.ofDays(1))

        val since = pollSince(future, now)

        assertFalse("since must not ask for messages in the future", since.isAfter(now))
        assertTrue(since >= now.minusSeconds(POLL_OVERLAP_SECONDS + POLL_CURSOR_FUTURE_TOLERANCE_SECONDS))
        assertTrue("should re-fetch from just before now", since.isBefore(now))
    }

    @Test
    fun `a normal poll cursor keeps the ordinary overlap`() {
        val now = Instant.parse("2026-12-20T12:00:00Z")
        val last = now.minusSeconds(300)

        val since = pollSince(last, now)

        assertTrue(since == last.minusSeconds(POLL_OVERLAP_SECONDS))
    }

    @Test
    fun `even a small future cursor inside old 60s tolerance never produces a future since`() {
        val now = Instant.parse("2026-12-20T12:00:00Z")
        for (offsetSeconds in listOf(1L, 6L, 30L, 59L, 60L, 61L)) {
            val since = pollSince(now.plusSeconds(offsetSeconds), now)
            assertFalse("offset $offsetSeconds must not ask server for future messages", since.isAfter(now))
            assertTrue("offset $offsetSeconds must not leave blind window before now", !since.isAfter(now.minusSeconds(POLL_OVERLAP_SECONDS)))
        }
    }
}
