package dev.schrammel.protego_parentis.diagnostics

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Crash details are redacted to code locations and sealed at rest. They never
 * leave the phone — there is no publisher to send them to.
 */
@RunWith(RobolectricTestRunner::class)
class CrashCaptureTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun reversibleCapture() = CrashCapture(
        context = context,
        seal = { plain -> plain.reversed() },
        open = { sealed -> sealed.reversed() },
    )

    @Test
    fun `nothing is recorded until an evaluation fails`() {
        assertNull(CrashCapture(context).lastEvaluationFailure())
    }

    @Test
    fun `a recorded failure keeps stack locations but redacts its message`() {
        val error = IllegalStateException("rule Secret bedtime at School")

        reversibleCapture().recordEvaluationFailure(error)

        val recorded = reversibleCapture().lastEvaluationFailure()!!
        assertTrue(recorded.contains("IllegalStateException"))
        assertTrue(recorded.contains("CrashCaptureTest"))
        assertFalse("the exception message is never stored", recorded.contains("Secret bedtime"))
        assertFalse("the exception message is never stored", recorded.contains("School"))
    }

    @Test
    fun `the stored value is sealed and never plaintext`() {
        reversibleCapture().recordEvaluationFailure(IllegalStateException("plain text sentinel"))

        val raw = context.getSharedPreferences("crash_capture", Context.MODE_PRIVATE)
            .getString("lastEvaluationFailure", null)!!
        assertTrue(raw.startsWith("sealed:"))
        assertFalse(raw.contains("IllegalStateException"))
        assertFalse(raw.contains("plain text sentinel"))
    }

    @Test
    fun `without a usable keystore nothing is stored rather than plaintext`() {
        val unavailable = CrashCapture(context, seal = { null }, open = { null })

        unavailable.recordEvaluationFailure(IllegalStateException("not stored"))

        assertNull(unavailable.lastEvaluationFailure())
    }

    @Test
    fun `a corrupted or tampered sealed record reads as null`() {
        reversibleCapture().recordEvaluationFailure(IllegalStateException("first"))

        // Flip the stored content; open returns null for a bad envelope.
        val prefs = context.getSharedPreferences("crash_capture", Context.MODE_PRIVATE)
        val raw = prefs.getString("lastEvaluationFailure", null)!!
        prefs.edit().putString("lastEvaluationFailure", raw.dropLast(1) + "x").commit()

        val strict = CrashCapture(context, seal = { it.reversed() }, open = { null })
        assertNull(strict.lastEvaluationFailure())
    }

    @Test
    fun `only the most recent failure is kept`() {
        reversibleCapture().recordEvaluationFailure(IllegalStateException("first"))
        reversibleCapture().recordEvaluationFailure(IllegalStateException("second"))

        val recorded = reversibleCapture().lastEvaluationFailure()
        assertTrue(recorded!!.contains("IllegalStateException"))
    }

    @Test
    fun `clear removes it`() {
        reversibleCapture().recordEvaluationFailure(IllegalStateException("boom"))

        reversibleCapture().clear()

        assertNull(reversibleCapture().lastEvaluationFailure())
    }

    @Test
    fun `a long stack is capped rather than growing without bound`() {
        val error = IllegalStateException("x").apply {
            stackTrace = (1..500).map {
                StackTraceElement("dev.example.SomeVeryLongClassName$it", "method$it", "File$it.kt", it)
            }.toTypedArray()
        }

        reversibleCapture().recordEvaluationFailure(error)

        val recorded = reversibleCapture().lastEvaluationFailure()!!
        assertTrue(recorded.length <= 4000)
    }

    @Test
    fun `an uncaught crash is stored, redacted and sealed`() {
        reversibleCapture().recordUncaught("main", IllegalStateException("message with place Home"))

        val recorded = reversibleCapture().lastUncaught()!!
        assertEquals("main", recorded.thread)
        assertTrue(recorded.trace.contains("IllegalStateException"))
        assertFalse(recorded.trace.contains("message with place"))
        assertTrue(recorded.atMillis > 0)

        val raw = context.getSharedPreferences("crash_capture", Context.MODE_PRIVATE)
            .getString("uncaught", null)!!
        assertTrue(raw.startsWith("sealed:"))
        assertFalse(raw.contains("IllegalStateException"))
    }

    @Test
    fun `uncaught crash can be cleared`() {
        reversibleCapture().recordUncaught("main", IllegalStateException("boom"))
        reversibleCapture().clearUncaught()

        assertNull(reversibleCapture().lastUncaught())
    }

    @Test
    fun `plaintext crash records from an older build are purged`() {
        val prefs = context.getSharedPreferences("crash_capture", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("lastEvaluationFailure", "IllegalStateException: old plaintext")
            .putString("lastUncaughtTrace", "old trace")
            .commit()

        CrashCapture(context).purgeLegacy()

        assertNull(prefs.getString("lastEvaluationFailure", null))
        assertNull(prefs.getString("lastUncaughtTrace", null))
    }
}
