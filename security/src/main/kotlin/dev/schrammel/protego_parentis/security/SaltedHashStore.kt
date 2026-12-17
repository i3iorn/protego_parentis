package dev.schrammel.protego_parentis.security

import android.content.Context
import androidx.core.content.edit
import java.util.Base64

/** The one preferences file both credentials live in, so a change can write both atomically. */
internal const val CREDENTIALS_PREFS_FILE = "security"

/**
 * The storage half of a salted-hash credential.
 *
 * [PinLock] and [RecoveryCode] hold different secrets and deliberately use
 * different KDF costs, but the choreography around them is one decision: a
 * preferences file, a salt and a hash, absent meaning unset, and both keys
 * cleared together so a half-deleted credential can never read as set.
 *
 * This class owns only that choreography. Which bytes the hash is computed
 * from, and how expensive that computation is, stays with the credential that
 * knows what it is protecting.
 */
internal class SaltedHashStore(
    context: Context,
    fileName: String,
    private val saltKey: String,
    private val hashKey: String,
) {

    private val prefs = context.applicationContext
        .getSharedPreferences(fileName, Context.MODE_PRIVATE)

    val isSet: Boolean get() = prefs.contains(hashKey) && prefs.contains(saltKey)

    fun salt(): ByteArray? = prefs.getString(saltKey, null)?.let(::decode)

    fun hash(): ByteArray? = prefs.getString(hashKey, null)?.let(::decode)

    fun write(salt: ByteArray, hash: ByteArray) {
        prefs.edit(commit = true) { stageWrite(this, salt, hash) }
    }

    /**
     * Stages a write into a caller's [android.content.SharedPreferences.Editor]
     * so the PIN and recovery code can be committed in one edit: either both
     * secrets are present or neither is.
     */
    fun stageWrite(editor: android.content.SharedPreferences.Editor, salt: ByteArray, hash: ByteArray) {
        editor.putString(saltKey, encode(salt))
        editor.putString(hashKey, encode(hash))
    }

    /** Removes both halves; returns whether either was there to remove. */
    fun clear(): Boolean {
        val removed = prefs.contains(hashKey) || prefs.contains(saltKey)
        prefs.edit(commit = true) {
            remove(saltKey)
            remove(hashKey)
        }
        return removed
    }

    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun decode(value: String): ByteArray? =
        runCatching { Base64.getDecoder().decode(value) }.getOrNull()
}
