package dev.schrammel.protego_parentis.ui

import android.os.Bundle
import android.os.Looper
import android.widget.TextView
import dev.schrammel.protego_parentis.security.ParentSession
import org.junit.Before
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
class PinnedParentGatedActivityTest {

    private class PinnedScreen : ParentGatedActivity() {
        override val keepsSessionPinned: Boolean = true

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            setContentView(TextView(this))
        }
    }

    @Before
    fun directBackground() {
        Background.useDirectDispatcherForTests()
        try {
            val field = ParentGatedActivity::class.java.getDeclaredField("pinnedActivities")
            field.isAccessible = true
            field.set(null, 0)
        } catch (_: Exception) {}
    }

    @After
    fun tearDown() {
        Background.restoreDispatcherForTests()
        ParentSession.lock()
    }

    @Test
    fun `closing one pinned screen keeps the pin and the last close restarts the ordinary window`() {
        ParentSession.unlock()
        val first = Robolectric.buildActivity(PinnedScreen::class.java).setup()
        val second = Robolectric.buildActivity(PinnedScreen::class.java).setup()

        ShadowSystemClock.advanceBy(Duration.ofMinutes(30))
        assertTrue("pinned visit must outlast the five-minute window", ParentSession.isUnlocked)

        first.pause().stop().destroy()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(30))
        assertTrue("one pinned screen still open keeps the pin", ParentSession.isUnlocked)

        second.pause().stop().destroy(); shadowOf(Looper.getMainLooper()).idle();
        assertTrue("closing the last pinned screen starts a fresh ordinary window", ParentSession.isUnlocked)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(5).plusMillis(1))
        assertFalse("the ordinary window then expires normally", ParentSession.isUnlocked)
    }
}
