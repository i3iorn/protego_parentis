package dev.schrammel.protego_parentis.enforcement

import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.Duration

/** Tests for [BootReceiver.BootTriggerCooldown]'s elapsed-reboot-window logic.
 * Uses SystemClock.elapsedRealtime() rather than wall-clock time so that a
 * real reboot (elapsed time goes down) is always handled, while a repeat
 * within the same boot (elapsed time only goes up) is throttled.
 */
@RunWith(RobolectricTestRunner::class)
class BootTriggerCooldownTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `the first call in a window is allowed`() {
        assertTrue(BootTriggerCooldown(context).tryAcquire(0L, Duration.ofMinutes(1)))
    }

    @Test
    fun `a repeat within the same boot is refused`() {
        val cooldown = BootTriggerCooldown(context)
        val first = 10_000L
        assertTrue(cooldown.tryAcquire(first, Duration.ofMinutes(1)))
        assertFalse(cooldown.tryAcquire(first + 30_000, Duration.ofMinutes(1)))
    }

    @Test
    fun `a new boot (elapsed time went backwards) is always handled`() {
        val cooldown = BootTriggerCooldown(context)
        val first = 10_000L
        assertTrue(cooldown.tryAcquire(first, Duration.ofMinutes(1)))

        // elapsed time went down -> new boot -> always handled
        assertTrue(cooldown.tryAcquire(first - 1_000, Duration.ofMinutes(1)))
    }

    @Test
    fun `a repeat after the window has passed is allowed again`() {
        val cooldown = BootTriggerCooldown(context)
        val first = 10_000L
        assertTrue(cooldown.tryAcquire(first, Duration.ofMinutes(1)))

        assertTrue(cooldown.tryAcquire(first + 2 * 60 * 1000, Duration.ofMinutes(1)))
    }

    @Test
    fun `a refused call does not push the recorded time forward`() {
        val cooldown = BootTriggerCooldown(context)
        val first = 10_000L
        cooldown.tryAcquire(first, Duration.ofMinutes(1))
        cooldown.tryAcquire(first + 30_000, Duration.ofMinutes(1)) // refused

        assertFalse(cooldown.tryAcquire(first + 45_000, Duration.ofMinutes(1))) // still refused

        // New boot -> elapsed time went backwards -> handled
        assertTrue(cooldown.tryAcquire(first - 1_000, Duration.ofMinutes(1)))
    }
}
