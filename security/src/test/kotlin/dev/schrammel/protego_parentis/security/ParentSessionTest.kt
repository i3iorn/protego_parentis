package dev.schrammel.protego_parentis.security

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
class ParentSessionTest {

    @Before
    fun lockBefore() = ParentSession.lock()

    @After
    fun lockAfter() = ParentSession.lock()

    @Test
    fun `an unlocked session expires after five minutes`() {
        ParentSession.unlock()

        ShadowSystemClock.advanceBy(Duration.ofMinutes(4).plusSeconds(59))
        assertTrue("still inside the window", ParentSession.isUnlocked)

        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        assertFalse("past the five-minute lifetime", ParentSession.isUnlocked)
    }

    @Test
    fun `touch extends an active session window`() {
        ParentSession.unlock()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(4))

        ParentSession.touch()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(4))

        assertTrue("touch resets the five-minute window", ParentSession.isUnlocked)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(2))
        assertFalse(ParentSession.isUnlocked)
    }

    @Test
    fun `lock clears an unlocked session immediately`() {
        ParentSession.unlock()

        ParentSession.lock()

        assertFalse(ParentSession.isUnlocked)
    }

    @Test
    fun `a pinned session stays unlocked past the lifetime until unpin restarts the ordinary window`() {
        ParentSession.pinForThisVisit()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(30))
        assertTrue("a pinned visit must not time out", ParentSession.isUnlocked)

        ParentSession.unpin()
        assertTrue("unpin restarts the ordinary window", ParentSession.isUnlocked)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(5).plusMillis(1))
        assertFalse("the ordinary window expires five minutes after unpin", ParentSession.isUnlocked)
    }

    @Test
    fun `unpin after an explicit lock does not resurrect the session`() {
        ParentSession.pinForThisVisit()
        ParentSession.lock()

        ParentSession.unpin()

        assertFalse(ParentSession.isUnlocked)
    }
}
