package dev.schrammel.protego_parentis.security

import android.security.keystore.KeyPermanentlyInvalidatedException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import javax.crypto.AEADBadTagException

@RunWith(RobolectricTestRunner::class)
class SecretVaultTest {

    @Test
    fun `key invalidation is recognised through wrapped causes`() {
        val direct = KeyPermanentlyInvalidatedException("key invalidated")
        assertTrue(SecretVault.isInvalidatedKeyFailure(direct))
        val wrapped = IllegalStateException("cipher init failed", IllegalArgumentException("wrap", direct))
        assertTrue(SecretVault.isInvalidatedKeyFailure(wrapped))
    }

    @Test
    fun `ordinary cipher and data failures are not mistaken for invalidation`() {
        assertFalse(SecretVault.isInvalidatedKeyFailure(AEADBadTagException("tag mismatch")))
        assertFalse(SecretVault.isInvalidatedKeyFailure(IllegalStateException("other")))
        assertFalse(SecretVault.isInvalidatedKeyFailure(Exception("x")))
    }

    @Test
    fun `seal and open fail cleanly rather than throwing when AndroidKeyStore is unavailable`() {
        // Under Robolectric AndroidKeyStore is absent: both must return null.
        assertNull(SecretVault.seal("secret"))
        assertNull(SecretVault.open("garbage"))
        assertFalse(SecretVault.isAvailable())
    }
}
