package dev.schrammel.protego_parentis.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Wraps the few secrets this app has to keep, using a key it cannot read itself.
 *
 * The family passphrase used to sit in plain text in a preferences file. Android's
 * per-app sandbox keeps that away from other apps, but it is one `adb pull` on a
 * rooted phone away from being read — and once read it is not just this device's
 * secret, it is the whole family's, usable from any phone in the world.
 *
 * Now the passphrase is stored encrypted under an AES key generated inside the
 * Android Keystore and marked non-exportable. On a phone with a secure element
 * that key never leaves the hardware. The improvement is specific and worth being
 * precise about: an attacker with root can still ask this app's identity to
 * decrypt, so they can still learn the passphrase *on that phone*. What they can
 * no longer do is take it away with them, which is what turns one compromised
 * handset into a permanent hole in the family.
 */
object SecretVault {

    /**
     * Encrypts [plaintext] for storage, or returns null if the keystore refuses.
     *
     * Null rather than an exception because the caller's sensible response is to
     * decline to store the secret at all, not to crash — some devices have a
     * keystore that fails after a lock-screen change, and losing a passphrase is
     * recoverable by typing it again.
     */
    fun seal(plaintext: String): String? = synchronized(LOCK) {
        try {
            return sealOnce(plaintext)
        } catch (failure: Throwable) {
            if (!isInvalidatedKeyFailure(failure)) return null
            // A key permanently invalidated by a lock-screen change stays in the
            // keystore and fails every Cipher.init on every later call. Delete and
            // regenerate it once so new secrets can be sealed again.
            return try {
                replaceKey()
                sealOnce(plaintext)
            } catch (_: Throwable) {
                null
            }
        }
    }

    /**
     * Opens a sealed secret.
     *
     * Null covers every way this legitimately fails: a value written before the
     * vault existed, a keystore key invalidated by a factory reset of credentials,
     * or a corrupted file. The caller treats all of them the same way — the
     * passphrase is gone and has to be typed again.
     */
    fun open(sealed: String): String? = synchronized(LOCK) {
        try {
            openOnce(sealed)
        } catch (failure: Throwable) {
            if (isInvalidatedKeyFailure(failure)) {
                // Old ciphertext cannot be opened under a new key, but the dead key
                // must not keep poisoning future seal() calls either.
                try {
                    replaceKey()
                } catch (_: Throwable) {
                    // Nothing else to do here; next call retries key access.
                }
            }
            null
        }
    }

    /**
     * Whether the keystore can actually seal and open a secret right now.
     *
     * Probed with a real seal/open round-trip of a canary string rather than only
     * loading a key handle: an invalidated key can still be returned by getKey()
     * while refusing every Cipher.init.
     */
    fun isAvailable(): Boolean = synchronized(LOCK) {
        try {
            val sealed = sealOnce(CANARY)
            openOnce(sealed) == CANARY
        } catch (_: Throwable) {
            false
        }
    }

    /** True when [failure] (or a cause above it) is a keystore key-invalidation error. */
    internal fun isInvalidatedKeyFailure(failure: Throwable): Boolean {
        var current: Throwable? = failure
        repeat(MAX_CAUSE_DEPTH) {
            val t = current ?: return false
            if (t is KeyPermanentlyInvalidatedException) return true
            current = t.cause
        }
        return false
    }

    private fun sealOnce(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val body = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val iv = cipher.iv

        val envelope = ByteArray(1 + iv.size + body.size)
        envelope[0] = iv.size.toByte()
        iv.copyInto(envelope, 1)
        body.copyInto(envelope, 1 + iv.size)

        return Base64.encodeToString(envelope, Base64.NO_WRAP)
    }

    private fun openOnce(sealed: String): String? {
        val envelope = Base64.decode(sealed, Base64.NO_WRAP)
        if (envelope.isEmpty()) return null
        val ivLength = envelope[0].toInt()
        if (ivLength <= 0 || envelope.size <= 1 + ivLength) return null

        val iv = envelope.copyOfRange(1, 1 + ivLength)
        val body = envelope.copyOfRange(1 + ivLength, envelope.size)

        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv))
        }
        return String(cipher.doFinal(body), Charsets.UTF_8)
    }

    private fun replaceKey() {
        val keyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }
        keyStore.deleteEntry(ALIAS)
        key()
    }

    private fun key(): SecretKey = synchronized(LOCK) {
        val keyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }

        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
            init(
                KeyGenParameterSpec.Builder(
                    ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    // The child device polls with the screen locked, so requiring
                    // authentication here would stop sync working exactly when it
                    // is needed. The protection sought is non-exportability.
                    .setUserAuthenticationRequired(false)
                    .build(),
            )
            generateKey()
        }
    }

    private const val PROVIDER = "AndroidKeyStore"
    private const val ALIAS = "dementor-secrets"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128
    private const val CANARY = "dementor-vault-canary"
    private const val MAX_CAUSE_DEPTH = 8

    private val LOCK = Any()
}
