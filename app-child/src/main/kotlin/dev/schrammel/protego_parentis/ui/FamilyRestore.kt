package dev.schrammel.protego_parentis.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dev.schrammel.protego_parentis.audit.Audit
import dev.schrammel.protego_parentis.glucose.NightscoutStore
import dev.schrammel.protego_parentis.model.AuditAction
import dev.schrammel.protego_parentis.model.AuditActor
import dev.schrammel.protego_parentis.sync.RealtimeSyncService
import dev.schrammel.protego_parentis.sync.SyncConfigStore
import dev.schrammel.protego_parentis.sync.SyncCoordinator
import dev.schrammel.protego_parentis.sync.SyncHealthCheck
import dev.schrammel.protego_parentis.sync.core.FamilyExport
import dev.schrammel.protego_parentis.sync.core.FamilyExports
import dev.schrammel.protego_parentis.sync.core.FamilyToken

/**
 * Applies a family export to this phone — the half of restore that used to live
 * inside a dialog callback where nothing could test it (#399).
 *
 * Either the whole export lands or the phone keeps what it had: every write
 * runs after [Effects.canKeepSecrets], with a snapshot of the config and
 * glucose stores taken first and put back if joining, sealing relay
 * credentials or saving glucose fails. An export that cannot be decrypted is
 * refused before a snapshot is even taken, so nothing on the phone moves.
 *
 * Identical in effect to typing the code and the passphrase by hand: the phone
 * arrives as a new device — the export carries no signing key — and waits in
 * the enrolment queue like any other newcomer.
 */
internal class FamilyRestore(private val effects: Effects) {

    interface Effects {
        fun canKeepSecrets(): Boolean
        fun snapshot(): Map<String, Map<String, Any?>>
        fun restoreSnapshot(snapshot: Map<String, Map<String, Any?>>)
        fun joinFamily(token: FamilyToken, passphrase: String)

        /**
         * Joins with a success/failure result. Defaults to calling [joinFamily]
         * and reporting true so existing test fakes stay source-compatible;
         * [AndroidEffects] overrides it with the real Boolean from SyncCoordinator.
         */
        fun joinFamilyChecked(token: FamilyToken, passphrase: String): Boolean {
            joinFamily(token, passphrase)
            return true
        }
        fun saveCredentials(token: String?, username: String?, password: String?): Boolean
        fun saveDeviceName(name: String)
        fun saveGlucose(baseUrl: String, token: String): Boolean
        fun clearGlucose()
        fun resetSyncHealth()
        fun recordConfiguredAudit()
        fun announceSelf()
        fun startRealtime()
    }

    enum class Outcome {
        /** The export opened and was applied; the phone has been announced. */
        RESTORED,

        /** Not an export, wrong export passphrase, or a damaged file: nothing was touched. */
        CANNOT_OPEN,

        /** This phone's keystore cannot store secrets, so nothing was written. */
        NO_KEYSTORE,

        /**
         * Applying the export failed part-way and was rolled back to what the
         * phone had before. Also covers a relay-credential or glucose-token
         * seal that the keystore refused — the toast must not claim success.
         */
        ROLLED_BACK,
    }

    /** Opens [body] with [exportPassphrase] and applies it, or leaves config untouched. */
    fun openAndApply(body: String, exportPassphrase: String): Outcome {
        val export = runCatching { FamilyExports.open(body, exportPassphrase) }.getOrNull()
            ?: return Outcome.CANNOT_OPEN
        return apply(export)
    }

    fun apply(export: FamilyExport): Outcome {
        if (!effects.canKeepSecrets()) return Outcome.NO_KEYSTORE

        val snapshot = effects.snapshot()
        return try {
            if (!effects.joinFamilyChecked(export.token, export.passphrase)) {
                effects.restoreSnapshot(snapshot)
                return Outcome.ROLLED_BACK
            }

            val credentialsSaved = effects.saveCredentials(
                token = export.relayToken.takeIf { it.isNotBlank() },
                username = export.relayUsername.takeIf { it.isNotBlank() },
                password = export.relayPassword.takeIf { it.isNotBlank() },
            )
            if (!credentialsSaved) {
                effects.restoreSnapshot(snapshot)
                return Outcome.ROLLED_BACK
            }

            export.deviceName.trim().takeIf { it.isNotBlank() }?.let(effects::saveDeviceName)

            // The glucose entry is sealed with the device key on this phone, so
            // it cannot simply be restored — the token has to come from the
            // export and be re-sealed here. An empty pair means the old phone
            // had none.
            if (export.glucoseBaseUrl.isNotBlank() && export.glucoseToken.isNotBlank()) {
                if (!effects.saveGlucose(export.glucoseBaseUrl, export.glucoseToken)) {
                    effects.restoreSnapshot(snapshot)
                    return Outcome.ROLLED_BACK
                }
            } else {
                effects.clearGlucose()
            }

            // Same reason as connect(): a fresh family gets fresh failure
            // counters rather than the previous family's suppressed alerts.
            effects.resetSyncHealth()
            effects.recordConfiguredAudit()
            effects.announceSelf()
            effects.startRealtime()
            Outcome.RESTORED
        } catch (failure: Exception) {
            effects.restoreSnapshot(snapshot)
            Outcome.ROLLED_BACK
        }
    }

    class AndroidEffects(
        context: Context,
        private val config: SyncConfigStore,
        private val sync: SyncCoordinator,
        private val glucose: NightscoutStore,
    ) : Effects {
        private val appContext = context.applicationContext

        override fun canKeepSecrets(): Boolean = config.canKeepSecrets()

        override fun snapshot(): Map<String, Map<String, Any?>> =
            SNAPSHOT_FILES.associateWith { file -> prefs(file).all.mapValues { it.value } }

        override fun restoreSnapshot(snapshot: Map<String, Map<String, Any?>>) {
            snapshot.forEach { (file, entries) -> writeAll(prefs(file), entries) }
        }

        override fun joinFamily(token: FamilyToken, passphrase: String) {
            sync.join(token, passphrase)
        }

        override fun joinFamilyChecked(token: FamilyToken, passphrase: String): Boolean =
            sync.join(token, passphrase)

        override fun saveCredentials(token: String?, username: String?, password: String?): Boolean =
            config.saveCredentials(token = token, username = username, password = password)

        override fun saveDeviceName(name: String) {
            config.deviceName = name
        }

        override fun saveGlucose(baseUrl: String, token: String): Boolean = glucose.save(baseUrl, token)

        override fun clearGlucose() = glucose.clear()

        override fun resetSyncHealth() = SyncHealthCheck(appContext).reset()

        override fun recordConfiguredAudit() {
            Audit.record(
                context = appContext,
                actor = AuditActor.PARENT,
                action = AuditAction.SYNC_CONFIGURED,
                after = Audit.flag(true),
            )
        }

        override fun announceSelf() = sync.announceSelf(force = true)

        override fun startRealtime() {
            RealtimeSyncService.start(appContext)
        }

        private fun prefs(file: String): SharedPreferences =
            appContext.getSharedPreferences(file, Context.MODE_PRIVATE)

        companion object {
            private val SNAPSHOT_FILES = listOf(SyncConfigStore.FILE_NAME, NightscoutStore.FILE_NAME)

            internal fun writeAll(prefs: SharedPreferences, entries: Map<String, Any?>) {
                prefs.edit(commit = true) {
                    clear()
                    entries.forEach { (key, value) ->
                        when (value) {
                            is String -> putString(key, value)
                            is Boolean -> putBoolean(key, value)
                            is Int -> putInt(key, value)
                            is Long -> putLong(key, value)
                            is Float -> putFloat(key, value)
                            is Set<*> -> @Suppress("UNCHECKED_CAST")
                            putStringSet(key, value as Set<String>)
                        }
                    }
                }
            }
        }
    }
}
