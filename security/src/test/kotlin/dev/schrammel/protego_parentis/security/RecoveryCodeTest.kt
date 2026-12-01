package dev.schrammel.protego_parentis.security

import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * The break-glass code's own contract: it unlocks like the PIN, it is never
 * consumed by a success, and its grouping dashes and case are reading
 * artifacts rather than secrets.
 */
@RunWith(RobolectricTestRunner::class)
class RecoveryCodeTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `a rotated code verifies and unlocks`() {
        val code = RecoveryCode(context)

        val shown = code.rotate()

        assertTrue(code.isSet)
        assertTrue(code.verify(shown))
    }

    @Test
    fun `a wrong code does not unlock`() {
        val code = RecoveryCode(context)
        code.rotate()

        assertFalse(code.verify("0123456789ABCDEF"))
    }

    @Test
    fun `grouping dashes and case are not secrets`() {
        val code = RecoveryCode(context)

        val shown = code.rotate()
        val flat = shown.replace("-", "").lowercase()

        assertTrue(code.verify(flat))
    }

    @Test
    fun `a success is not consumed - the code keeps working`() {
        val code = RecoveryCode(context)
        val shown = code.rotate()
        assertTrue(code.verify(shown))

        // A second phone, a second emergency: the standing capability is
        // still there, because a successful verify changed nothing.
        assertTrue(code.isSet)
        assertTrue(code.verify(shown))
    }

    @Test
    fun `rotation replaces the previous code`() {
        val code = RecoveryCode(context)
        val first = code.rotate()
        val second = code.rotate()

        assertFalse(code.verify(first))
        assertTrue(code.verify(second))
    }

    @Test
    fun `no code is set before the first rotation`() {
        assertFalse(RecoveryCode(context).isSet)
    }
}
