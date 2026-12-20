package dev.schrammel.protego_parentis.ui

import android.content.ComponentName
import dev.schrammel.protego_parentis.security.ParentSession
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class DayDetailActivityExportTest {

    @After
    fun tearDown() = ParentSession.lock()

    @Test
    fun `DayDetailActivity is not exported to other apps`() {
        val context = RuntimeEnvironment.getApplication()
        val info = context.packageManager.getActivityInfo(
            ComponentName(context, DayDetailActivity::class.java),
            0,
        )

        assertFalse("per-day usage history must not be reachable by explicit intents from other apps", info.exported)
    }
}
