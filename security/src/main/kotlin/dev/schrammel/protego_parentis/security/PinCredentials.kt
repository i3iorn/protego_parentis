package dev.schrammel.protego_parentis.security

import android.content.Context
import androidx.core.content.edit

/**
 * Writes the PIN and the break-glass recovery code together.
 *
 * The two credentials live in one preferences file (`security`) and must never
 * be half-present: a crash between setting a new PIN and writing its recovery
 * code would leave a phone whose PIN has no escape hatch, or whose recovery
 * code belongs to a PIN that was never stored. Both writes are staged into one
 * `commit = true` editor here.
 */
class PinCredentials(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(CREDENTIALS_PREFS_FILE, Context.MODE_PRIVATE)
    private val pin = PinLock(appContext)
    private val recovery = RecoveryCode(appContext)

    /**
     * Stores [pinValue] and the recovery code in one synchronous edit.
     *
     * - [generateRecovery] is true for the first PIN (including after a recovery
     *   reset): a fresh code is generated and returned in display form.
     * - [replacementRecoveryCode], when non-blank, replaces the existing code
     *   without touching the PIN's verification requirement.
     * - Otherwise an existing recovery code is left untouched and null is
     *   returned. There is no path that removes a code while a PIN exists.
     *
     * Callers must hash off the main thread and must have verified the current
     * PIN before changing one. Validation of [replacementRecoveryCode] happens
     * before the editor commits, so an invalid code cannot leave a partial write.
     */
    fun setNewPin(
        pinValue: String,
        generateRecovery: Boolean,
        replacementRecoveryCode: String? = null,
    ): String? {
        val replacement = replacementRecoveryCode?.takeIf { it.isNotBlank() }
        var shown: String? = null
        prefs.edit(commit = true) {
            pin.stageSet(this, pinValue)
            when {
                generateRecovery -> shown = recovery.stageGenerate(this)
                // An old install can have a PIN but no recovery code yet; set
                // one the next time the PIN is written.
                !recovery.isSet -> shown = recovery.stageGenerate(this)
                replacement != null -> shown = recovery.stageReplace(this, replacement)
                else -> Unit
            }
        }
        return shown
    }
}
