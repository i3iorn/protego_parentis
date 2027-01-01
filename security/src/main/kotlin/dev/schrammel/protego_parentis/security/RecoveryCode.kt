package dev.schrammel.protego_parentis.security

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dev.schrammel.protego_parentis.model.Defaults
import java.security.MessageDigest
import java.security.SecureRandom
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

    private val stored = SaltedHashStore(context, FILE_NAME, KEY_SALT, KEY_HASH)
    private val prefs = context.applicationContext
        .getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    val isSet: Boolean get() = stored.isSet

    /**
     * Generates and stores a fresh code, replacing any previous one. Returns the
     * code in display form — the only moment it exists in plain text; the caller
     * shows it once and it is never read back.
     */
    fun rotate(): String {
        val code = generate()
        val material = material(code)
        prefs.edit(commit = true) {
            stored.stageWrite(this, material.first, material.second)
        }
        return display(code)
    }

    /**
     * Stages a freshly generated code into [editor] and returns its display
     * form. Used with [PinLock.stageSet] when the first PIN and recovery code
     * have to be committed together.
     */
    internal fun stageGenerate(editor: SharedPreferences.Editor): String {
        val code = generate()
        val material = material(code)
        stored.stageWrite(editor, material.first, material.second)
        return display(code)
    }

    /** Stages a caller-supplied replacement code (reading dashes/case forgiven). */
    internal fun stageReplace(editor: SharedPreferences.Editor, entered: String): String {
        val code = normalize(entered)
            ?: throw IllegalArgumentException("recovery code must be ${Defaults.RECOVERY_CODE_LENGTH} valid characters")
        val material = material(code)
        stored.stageWrite(editor, material.first, material.second)
        return display(code)
    }

    fun verify(code: String): Boolean {
        val salt = stored.salt() ?: return false
        val expected = stored.hash() ?: return false
        // Constant-time by construction — never short-circuits on the first
        // differing byte, the same guarantee the PIN's comparison carries.
        return MessageDigest.isEqual(of(code, salt), expected)
    }

    /** Salt and PBKDF2 hash for an already-validated, normalised code. */
    private fun material(code: String): Pair<ByteArray, ByteArray> {
        val canonical = normalize(code) ?: error("recovery code is malformed")
        val salt = ByteArray(SALT_BYTES).also(SecureRandom()::nextBytes)
        return salt to of(canonical, salt)
    }

    private fun of(code: String, salt: ByteArray): ByteArray {
        // Normalised before hashing: grouping dashes and case differences are
        // reading artifacts, not secrets. Lowercase, then the separators drop.
        val normalised = normalize(code) ?: error("recovery code is malformed")
        val spec = PBEKeySpec(
            normalised.toCharArray(),
            salt,
            ITERATIONS,
            KEY_BITS,
        )
        return SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).encoded
    }

    companion object {
        const val ITERATIONS = 1_200_000
        private const val FILE_NAME = CREDENTIALS_PREFS_FILE
        private const val KEY_SALT = "recovery_salt"
        private const val KEY_HASH = "recovery_hash"

        private const val ALGORITHM = "PBKDF2WithHmacSHA256"
        private const val KEY_BITS = 256
        private const val SALT_BYTES = 16

        /**
         * Crockford base-32: no I, L, O or U, so a code read aloud or copied by
         * hand survives the classic mishearings. Grouped fours are for reading;
         * [normalize] strips them and upper-cases the rest.
         */
        private const val GROUP_SEPARATOR = "-"
        private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

        /**
         * Canonical uppercase code without grouping separators, or null if it is
         * the wrong length or contains a character outside the alphabet.
         */
        fun normalize(entered: String): String? {
            val flat = entered.trim().lowercase()
                .replace(GROUP_SEPARATOR, "")
                .replace(" ", "")
                .uppercase()
            if (flat.length != Defaults.RECOVERY_CODE_LENGTH) return null
            if (!flat.all { it in ALPHABET }) return null
            return flat
        }

        fun generate(): String {
            val random = SecureRandom()
            return buildString {
                repeat(Defaults.RECOVERY_CODE_LENGTH) { index ->
                    append(ALPHABET[random.nextInt(ALPHABET.length)])
                }
            }
        }

        /** 4-4-4-4, the form shown to the parent exactly once. */
        fun display(code: String): String = code
            .chunked(Defaults.RECOVERY_CODE_GROUP)
            .joinToString(GROUP_SEPARATOR)
    }
}
