package dev.schrammel.protego_parentis.ui

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.model.GrantTarget
import dev.schrammel.protego_parentis.model.Request
import dev.schrammel.protego_parentis.model.RequestId
import dev.schrammel.protego_parentis.model.RequestState
import dev.schrammel.protego_parentis.rules.RequestStore
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.ParentSession
import dev.schrammel.protego_parentis.security.RoleStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.time.Instant
import kotlin.time.Duration.Companion.minutes

@RunWith(RobolectricTestRunner::class)
class InboxActivityLocalRenderTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        RoleStore(context).choose(DeviceRole.CHILD)
        LocalDeviceId.useInTests("THISPHONE")
        ParentSession.unlock()
        val now = Instant.now()
        RequestStore(context).save(
            Request(
                id = RequestId("req-1"),
                target = GrantTarget.Device,
                amount = 15.minutes,
                reason = "homework",
                state = RequestState.PENDING,
                createdAt = now,
                expiresAt = now.plusSeconds(600),
            ),
        )
    }

    @After
    fun tearDown() {
        LocalDeviceId.useInTests(null)
        ParentSession.lock()
        RoleStore(context).choose(DeviceRole.CHILD)
    }

    private fun findButtons(root: View, label: String): List<Button> {
        val out = mutableListOf<Button>()
        if (root is Button && root.text.toString() == label) out.add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) out.addAll(findButtons(root.getChildAt(i), label))
        }
        return out
    }

    @Test
    fun `two overlapping local renders show one request card, not two`() {
        val controller = Robolectric.buildActivity(
            InboxActivity::class.java,
            InboxActivity.intent(context),
        ).setup()
        // onResume scheduled the first Background.load; a second pass before the
        // main looper drains schedules another one — the post-unlock race shape.
        controller.pause().resume()
        val activity = controller.get()
        val approve = activity.getString(R.string.inbox_approve)
        val main = shadowOf(Looper.getMainLooper())

        var buttons: List<Button> = emptyList()
        var attempts = 0
        while (attempts < 500 && buttons.isEmpty()) {
            main.idle()
            buttons = findButtons(activity.window.decorView, approve)
            if (buttons.isEmpty()) Thread.sleep(10)
            attempts++
        }
        assertTrue("the pending request should render an approve action", buttons.isNotEmpty())

        // Give any overlapping result a chance to land, then count again.
        Thread.sleep(50)
        main.idle()
        buttons = findButtons(activity.window.decorView, approve)
        assertEquals("the request card must appear once", 1, buttons.size)
    }
}
