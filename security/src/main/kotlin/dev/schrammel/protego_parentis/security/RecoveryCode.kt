package dev.schrammel.protego_parentis.security

import android.content.Context
import androidx.core.content.edit
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * The break-glass recovery code, set alongside the first PIN.
 *
 * A parent who loses the PIN is locked out of every gated screen on that phone,
 * and the family's other recovery path — another parent approving over sync —
 * needs the relay to be reachable. This code is the path that needs neither:
 * typed once into the PIN screen's recovery mode, it unlocks the same session a
 * correct PIN would.
 *
 * Stored exactly like the PIN: a salted PBKDF2 hash, never reversible, in the
 * same `security` preferences file. The hash is deliberately several times more
 * expensive than the PIN's — the code is long, typed at most a handful of times
 * in the phone's life, and the attacker it must outlast is someone with
 * unlimited offline time on the file itself.
 *
 * The code is a standing capability, not a one-time token — unlocking a second
 * phone with it must not consume it. It is never consumed by a successful
 * verify; only rotation (which needs the current PIN) replaces it.
 */
class RecoveryCode(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    val isSet: Boolean get() = prefs.contains(KEY_HASH) && prefs.contains(KEY_SALT)

    /**
     * Generates and stores a fresh code, replacing any previous one. Returns the
     * code in display form — the only moment it exists in plain text; the caller
     * shows it once and it is never read back.
     */
    fun rotate(): String {
        val code = generate()
        set(code)
        return display(code)
    }

    fun verify(code: String): Boolean {
        val salt = prefs.getString(KEY_SALT, null)?.let(::decode) ?: return false
        val expected = prefs.getString(KEY_HASH, null)?.let(::decode) ?: return false
        // Constant-time by construction — never short-circuits on the first
        // differing byte, the same guarantee the PIN's comparison carries.
        return MessageDigest.isEqual(of(code, salt), expected)
    }

    private fun set(code: String) {
        require(code.length == CODE_LENGTH) { "recovery code must be $CODE_LENGTH characters" }
        require(code.all { it in ALPHABET }) { "recovery code is outside its alphabet" }
        val salt = ByteArray(SALT_BYTES).also(SecureRandom()::nextBytes)
        prefs.edit(commit = true) {
            putString(KEY_SALT, encode(salt))
            putString(KEY_HASH, encode(of(code, salt)))
        }
    }

    private fun of(code: String, salt: ByteArray): ByteArray {
        // Normalised before hashing: grouping dashes and case differences are
        // reading artifacts, not secrets. Lowercase, then the separators drop.
        val normalised = code
            .lowercase()
            .replace("-", "")
            .replace(" ", "")
        val spec = PBEKeySpec(
            normalised.toCharArray(),
            salt,
            ITERATIONS,
            KEY_BITS,
        )
        return SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).encoded
    }

    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun decode(value: String): ByteArray? =
        runCatching { Base64.getDecoder().decode(value) }.getOrNull()

    private companion object {
        const val FILE_NAME = "security"
        const val KEY_SALT = "recovery_salt"
        const val KEY_HASH = "recovery_hash"

        const val ALGORITHM = "PBKDF2WithHmacSHA256"
        const val ITERATIONS = 500_000
        const val KEY_BITS = 256
        const val SALT_BYTES = 16

        /**
         * Crockford base-32: no I, L, O or U, so a code read aloud or copied by
         * hand survives the classic mishearings. Grouped fours are for reading;
         * [verify] strips them.
         */
        const val CODE_LENGTH = 16
        const val GROUP_LENGTH = 4
        const val GROUP_SEPARATOR = "-"
        const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

        fun generate(): String {
            val random = SecureRandom()
            return buildString {
                repeat(CODE_LENGTH) { index ->
                    append(ALPHABET[random.nextInt(ALPHABET.length)])
                }
            }
        }

        /** 4-4-4-4, the form shown to the parent exactly once. */
        fun display(code: String): String = code
            .chunked(GROUP_LENGTH)
            .joinToString(GROUP_SEPARATOR)
    }
}
