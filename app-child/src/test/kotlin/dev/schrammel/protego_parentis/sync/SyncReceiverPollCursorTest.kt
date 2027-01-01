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
}
