package dev.schrammel.protego_parentis.security

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * The PIN and break-glass code are written together, and a PIN change keeps
 * the existing code unless a replacement is explicitly supplied.
 */
@RunWith(RobolectricTestRunner::class)
class PinCredentialsTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        context.getSharedPreferences(CREDENTIALS_PREFS_FILE, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun `first pin generates and stores both secrets`() {
        val shown = PinCredentials(context).setNewPin("123456", generateRecovery = true)

        assertTrue(shown != null)
        assertTrue(PinLock(context).verify("123456"))
        assertTrue(RecoveryCode(context).verify(shown!!))
        assertEquals("4-4-4-4 display form", 16 + 3, shown.length)
    }

    @Test
    fun `changing the pin keeps the existing recovery code by default`() {
        val first = PinCredentials(context).setNewPin("123456", generateRecovery = true)!!

        val shown = PinCredentials(context).setNewPin("654321", generateRecovery = false)

        assertNull("no new code should be shown or written", shown)
        assertTrue(PinLock(context).verify("654321"))
        assertTrue("the old recovery code still works", RecoveryCode(context).verify(first))
    }

    @Test
    fun `a blank replacement keeps the existing code rather than removing it`() {
        val first = PinCredentials(context).setNewPin("123456", generateRecovery = true)!!

        val shown = PinCredentials(context).setNewPin(
            "654321",
            generateRecovery = false,
            replacementRecoveryCode = "   ",
        )

        assertNull(shown)
        assertTrue(RecoveryCode(context).verify(first))
    }

    @Test
    fun `an explicit replacement code replaces the old one with the new pin`() {
        val old = PinCredentials(context).setNewPin("123456", generateRecovery = true)
        val replacement = "abcd-efgh-jkmn-pqrs"

        val shown = PinCredentials(context).setNewPin(
            "654321",
            generateRecovery = false,
            replacementRecoveryCode = replacement,
        )

        assertEquals("ABCD-EFGH-JKMN-PQRS", shown)
        assertFalse(RecoveryCode(context).verify(old!!))
        assertTrue(RecoveryCode(context).verify(shown!!))
        assertTrue(PinLock(context).verify("654321"))
    }

    @Test
    fun `an invalid replacement refuses the whole change, leaving both secrets intact`() {
        val oldCode = PinCredentials(context).setNewPin("123456", generateRecovery = true)!!

        val failed = runCatching {
            PinCredentials(context).setNewPin(
                "654321",
                generateRecovery = false,
                replacementRecoveryCode = "not-a-valid-code",
            )
        }.isFailure

        assertTrue(failed)
        assertTrue("old PIN must still verify", PinLock(context).verify("123456"))
        assertTrue("old recovery code must still verify", RecoveryCode(context).verify(oldCode))
    }

    @Test
    fun `normalize accepts grouped lowercase and rejects ambiguous or short codes`() {
        assertEquals("ABCDEFGHJKMNPQRS", RecoveryCode.normalize("abcd-efgh-jkmn-pqrs"))
        assertNull(RecoveryCode.normalize("ABCD-EFGH-JKMN-PQRI"))
        assertNull(RecoveryCode.normalize("ABCD-EFGH-JKMN-PQ"))
        assertNull(RecoveryCode.normalize("ABCD-EFGH-JKMN-PQRO"))
    }
}
