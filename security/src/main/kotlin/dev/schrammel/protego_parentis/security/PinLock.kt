package dev.schrammel.protego_parentis.security

import android.content.Context

/**
 * The parent's PIN.
 *
 * Stored as a salted PBKDF2 hash, never in plain text. The threat here is not a
 * remote attacker — it is a bright teenager with a rooted phone and a file
 * browser, and a plain-text PIN or a bare SHA-256 would not survive either.
 *
 * Verification is constant-time so the check cannot be attacked by timing.
 */
class PinLock(context: Context) {

    private val stored = SaltedHashStore(context, FILE_NAME, KEY_SALT, KEY_HASH)

    val isSet: Boolean get() = stored.isSet

    fun set(pin: String) {
        require(pin.length >= MIN_LENGTH) { "PIN must be at least $MIN_LENGTH digits" }
        val salt = PinHash.newSalt()
        stored.write(salt, PinHash.of(pin, salt))
    }

    internal fun stageSet(editor: android.content.SharedPreferences.Editor, pin: String) {
        require(pin.length >= MIN_LENGTH) { "PIN must be at least $MIN_LENGTH digits" }
        val salt = PinHash.newSalt()
        stored.stageWrite(editor, salt, PinHash.of(pin, salt))
    }

    fun verify(pin: String): Boolean {
        val salt = stored.salt() ?: return false
        val expected = stored.hash() ?: return false
        return PinHash.matches(pin, salt, expected)
    }

    /**
     * Wipes the PIN, but only once [pin] itself has been checked.
     *
     * Not two separate calls — a standalone `clear()` relied on every caller
     * remembering to check [verify] first, which is a rule that lives only in
     * a doc comment and a bug three modules away from silently defeating.
     * Baking the check into this call's own signature means there is no way
     * to reach it without one.
     */
    fun clearIfVerified(pin: String): Boolean {
        if (!verify(pin)) return false
        stored.clear()
        return true
    }

    /**
     * Removes the stored PIN salt and hash from SharedPreferences. This is a
     * non-verifying, single-shot operation intended for recovery (e.g. a forgotten
     * PIN on a device-owner phone). Callers MUST verify the current PIN first —
     * this does not re-enter any lockout counter. Returns true if the keys were
     * present and removed.
     */
    fun clear(): Boolean = stored.clear()

    companion object {
        const val MIN_LENGTH = 6

        private const val FILE_NAME = CREDENTIALS_PREFS_FILE
        private const val KEY_SALT = "pin_salt"
        private const val KEY_HASH = "pin_hash"
    }
}
