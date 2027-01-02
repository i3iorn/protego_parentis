package dev.schrammel.protego_parentis.security

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * The PBKDF2 hashing [PinLock] stores against.
 *
 * Pulled out on its own so the cryptographic core — the part an attacker
 * actually has to defeat — can be exercised in a plain unit test. [PinLock]
 * itself needs a real Android `Context` for the `SharedPreferences` it stores
 * the result in, which this module's test setup has no way to fake.
 */
internal object PinHash {

    private const val ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val ITERATIONS = 1_200_000

    /**
     * PBKDF2 cost used by builds before commit 5c07ed5 ("SEC-3") raised PIN
     * iterations from 150_000 to 1_200_000. Stored hashes from before that raise
     * carry no iteration field, so [PinLock.verify] must also check this cost and
     * re-hash on success to upgrade it to [ITERATIONS].
     */
    const val LEGACY_ITERATIONS = 150_000

    private const val KEY_BITS = 256
    const val SALT_BYTES = 16

    fun newSalt(): ByteArray = ByteArray(SALT_BYTES).also(SecureRandom()::nextBytes)

    fun of(pin: String, salt: ByteArray, iterations: Int = ITERATIONS): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, KEY_BITS)
        return SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).encoded
    }

    /** Constant-time by construction — [MessageDigest.isEqual] never short-circuits. */
    fun matches(pin: String, salt: ByteArray, expected: ByteArray, iterations: Int = ITERATIONS): Boolean =
        MessageDigest.isEqual(of(pin, salt, iterations), expected)
}
