package dev.schrammel.protego_parentis.ui

import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import dev.schrammel.protego_parentis.security.ParentSession
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ParentGatedActivityLockTest {

    private class PinnedEditor : ParentGatedActivity() {
        override val keepsSessionPinned = true

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            setContentView(TextView(this))
        }
    }

    @Before
    fun lockSession() = ParentSession.lock()

    @After
    fun tearDown() = ParentSession.lock()

    private fun clickLock(activity: ParentGatedActivity) {
        val wrapper = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        val lock = wrapper.getChildAt(1) as Button
        lock.performClick()
    }

    @Test
    fun `Lock on a pinned editor ends the session and destroying it does not unlock it again`() {
        ParentSession.unlock()
        val controller = Robolectric.buildActivity(PinnedEditor::class.java).setup()
        val activity = controller.get()
        assertTrue("opening a pinned editor keeps the session open", ParentSession.isUnlocked)

        clickLock(activity)
        controller.pause().stop().destroy()

        assertFalse("an explicit Lock must survive the activity's onDestroy", ParentSession.isUnlocked)
    }

    @Test
    fun `Lock on a pinned editor stays locked when another pinned editor is also torn down`() {
        ParentSession.unlock()
        val first = Robolectric.buildActivity(PinnedEditor::class.java).setup()
        val second = Robolectric.buildActivity(PinnedEditor::class.java).setup()

        clickLock(first.get())
        first.pause().stop().destroy()
        assertFalse("still pinned elsewhere, but the session was explicitly locked", ParentSession.isUnlocked)

        second.pause().stop().destroy()
        assertFalse("tearing down the last pinned editor must not undo Lock", ParentSession.isUnlocked)
    }

    @Test
    fun `closing the last pinned editor normally leaves the ordinary session window open`() {
        ParentSession.unlock()
        val controller = Robolectric.buildActivity(PinnedEditor::class.java).setup()

        controller.pause().stop().destroy()

        assertTrue(ParentSession.isUnlocked)
    }
}
