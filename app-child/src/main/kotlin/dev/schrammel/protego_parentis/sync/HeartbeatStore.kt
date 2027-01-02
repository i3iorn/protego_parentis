package dev.schrammel.protego_parentis.sync

import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.instantOrNull
import dev.schrammel.protego_parentis.model.Heartbeat
import java.time.Instant

/**
 * The last thing a parent phone heard from each child device (TR-2).
 *
 * Heartbeats, audit-tamper suspicion, silence-alert latches and shutdown markers
 * are kept **per child** under `child:<deviceId>:` keys in one small store.
 * Historically they were global (`latest`, `historySuspect`, ...), which made one
 * child's audit chain or heartbeat masquerade as another's and let one child's
 * tamper flag or silence state leak onto every other child. Per-child state
 * keeps every comparison between two heartbeats on one device's own chain.
 *
 * Legacy un-prefixed keys are still read (and written only through the legacy
 * properties kept for compatibility) so old tests and pre-upgrade data continue
 * to read back cleanly. `latest = null` clears the whole file on leave.
 */
class HeartbeatStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    /**
     * Newest heartbeat from any child (legacy un-prefixed record included).
     * Production heartbeat intake writes per-child keys via [recordHeartbeatFor].
     */
    var latest: Heartbeat?
        get() = synchronized(LOCK) {
            val candidates = listOfNotNull(
                readHeartbeat(""),
                childIdsWithHeartbeats().mapNotNull { readHeartbeat(childPrefix(it)) }
                    .maxByOrNull { it.sentAt },
            )
            candidates.maxByOrNull { it.sentAt }
        }
        set(value) = synchronized(LOCK) {
            if (value == null) {
                prefs.edit(commit = true) { clear() }
                return@synchronized
            }
            val known = readHeartbeat("")
            if (known != null && value.sentAt.isBefore(known.sentAt)) return@synchronized
            writeHeartbeat("", value)
        }

    /** The newest stored heartbeat for [childId], or null if none stored for it. */
    fun latestFor(childId: String?): Heartbeat? =
        if (childId == null) latest else readHeartbeat(childPrefix(childId))

    /**
     * Stores [value] as [childId]'s latest heartbeat if not older than the one
     * already held for that same child.
     *
     * Returns true when stored, false when dropped as out-of-order. Callers use
     * that to avoid resetting a per-child alert latch on a heartbeat that was
     * never actually written.
     */
    fun recordHeartbeatFor(childId: String, value: Heartbeat): Boolean = synchronized(LOCK) {
        val known = readHeartbeat(childPrefix(childId))
        if (known != null && value.sentAt.isBefore(known.sentAt)) return@synchronized false
        writeHeartbeat(childPrefix(childId), value)
        true
    }

    /** Child device ids that have a stored per-child heartbeat. */
    fun childIdsWithHeartbeats(): Set<String> =
        prefs.all.keys.mapNotNull { key ->
            if (key.startsWith(CHILD_KEY_PREFIX) && key.endsWith(":$KEY_SENT_AT")) {
                key.removePrefix(CHILD_KEY_PREFIX).removeSuffix(":$KEY_SENT_AT")
            } else {
                null
            }
        }.toSet()

    fun setHistorySuspectFor(childId: String, suspect: Boolean) {
        prefs.edit(commit = true) {
            putBoolean(childPrefix(childId) + KEY_HISTORY_SUSPECT, suspect)
        }
    }

    /**
     * Clears [childId]'s audit-tamper suspicion on re-approval (and any legacy
     * global flag left by an older build).
     */
    fun clearHistorySuspect(childId: String) {
        prefs.edit(commit = true) {
            putBoolean(childPrefix(childId) + KEY_HISTORY_SUSPECT, false)
            remove(KEY_HISTORY_SUSPECT)
        }
    }

    fun historySuspectFor(childId: String): Boolean =
        prefs.getBoolean(childPrefix(childId) + KEY_HISTORY_SUSPECT, false)

    fun setSilenceAlertedFor(childId: String, alerted: Boolean) {
        prefs.edit(commit = true) {
            putBoolean(childPrefix(childId) + KEY_ALERTED, alerted)
        }
    }

    fun silenceAlertedFor(childId: String): Boolean =
        prefs.getBoolean(childPrefix(childId) + KEY_ALERTED, false)

    fun recordStoppedFor(childId: String, at: Instant) {
        prefs.edit(commit = true) { putLong(childPrefix(childId) + KEY_STOPPED_AT, at.toEpochMilli()) }
    }

    fun stoppedAtFor(childId: String): Instant? =
        prefs.instantOrNull(childPrefix(childId) + KEY_STOPPED_AT)
            ?: prefs.instantOrNull(KEY_STOPPED_AT)

    fun stoppedAfterLastHeartbeatFor(childId: String): Boolean {
        val stopped = stoppedAtFor(childId) ?: return false
        val heard = latestFor(childId)?.sentAt ?: return true
        return !stopped.isBefore(heard)
    }

    /**
     * Records that the phone said it was switching off (LOC-4). Kept for callers
     * that do not carry a device id; production intake uses [recordStoppedFor].
     */
    fun recordStopped(at: Instant) {
        prefs.edit { putLong(KEY_STOPPED_AT, at.toEpochMilli()) }
    }

    /** When any child last said it was switching off, if one did. */
    val stoppedAt: Instant?
        get() = prefs.instantOrNull(KEY_STOPPED_AT)
            ?: childIdsInAnyKey(KEY_STOPPED_AT)
                .mapNotNull { prefs.instantOrNull(childPrefix(it) + KEY_STOPPED_AT) }
                .maxOrNull()

    /**
     * Whether the last thing heard was a shutdown (legacy view).
     */
    fun stoppedAfterLastHeartbeat(): Boolean {
        val stopped = stoppedAt ?: return false
        val heard = latest?.sentAt ?: return true
        return !stopped.isBefore(heard)
    }

    /**
     * Legacy compatibility flag: reads true when the legacy key or any per-child
     * tamper flag is set. Setting false clears both; setting true sets the legacy
     * key (for tests).
     */
    var historySuspect: Boolean
        get() = prefs.getBoolean(KEY_HISTORY_SUSPECT, false) ||
            childIdsInAnyKey(KEY_HISTORY_SUSPECT)
                .any { prefs.getBoolean(childPrefix(it) + KEY_HISTORY_SUSPECT, false) }
        set(value) = prefs.edit(commit = true) {
            if (value) {
                putBoolean(KEY_HISTORY_SUSPECT, true)
            } else {
                remove(KEY_HISTORY_SUSPECT)
                childIdsInAnyKey(KEY_HISTORY_SUSPECT).forEach {
                    remove(childPrefix(it) + KEY_HISTORY_SUSPECT)
                }
            }
        }

    var silenceAlerted: Boolean
        get() = prefs.getBoolean(KEY_ALERTED, false)
        set(value) = prefs.edit(commit = true) {
            putBoolean(KEY_ALERTED, value)
            if (!value) {
                childIdsInAnyKey(KEY_ALERTED).forEach { remove(childPrefix(it) + KEY_ALERTED) }
            }
        }

    private fun childIdsInAnyKey(suffixKey: String): Set<String> {
        val tail = ":$suffixKey"
        val prefix = CHILD_KEY_PREFIX
        return prefs.all.keys.mapNotNull { key ->
            if (key.startsWith(prefix) && key.endsWith(tail)) {
                key.removePrefix(prefix).removeSuffix(tail)
            } else {
                null
            }
        }.toSet()
    }

    private fun childPrefix(childId: String) = "$CHILD_KEY_PREFIX$childId:"

    private fun readHeartbeat(prefix: String): Heartbeat? {
        val sentAt = prefs.getLong(prefix + KEY_SENT_AT, 0L).takeIf { it > 0L } ?: return null
        return Heartbeat(
            sentAt = Instant.ofEpochMilli(sentAt),
            policyVersion = prefs.getLong(prefix + KEY_VERSION, 0L),
            batteryPercent = prefs.getInt(prefix + KEY_BATTERY, UNKNOWN_BATTERY),
            managed = prefs.getBoolean(prefix + KEY_MANAGED, false),
            usageAccessGranted = prefs.getBoolean(prefix + KEY_USAGE_ACCESS, false),
            suspendedCount = prefs.getInt(prefix + KEY_SUSPENDED, 0),
            historyHead = prefs.getString(prefix + KEY_HISTORY_HEAD, "") ?: "",
            historyCount = prefs.getLong(prefix + KEY_HISTORY_COUNT, 0L),
        )
    }

    private fun writeHeartbeat(prefix: String, value: Heartbeat) {
        prefs.edit(commit = true) {
            putLong(prefix + KEY_SENT_AT, value.sentAt.toEpochMilli())
            putLong(prefix + KEY_VERSION, value.policyVersion)
            putInt(prefix + KEY_BATTERY, value.batteryPercent)
            putBoolean(prefix + KEY_MANAGED, value.managed)
            putBoolean(prefix + KEY_USAGE_ACCESS, value.usageAccessGranted)
            putInt(prefix + KEY_SUSPENDED, value.suspendedCount)
            putString(prefix + KEY_HISTORY_HEAD, value.historyHead)
            putLong(prefix + KEY_HISTORY_COUNT, value.historyCount)
        }
    }

    private companion object {
        /** Shared across instances: every screen constructs its own store. */
        val LOCK = Any()

        const val FILE_NAME = "heartbeat"
        const val CHILD_KEY_PREFIX = "child:"
        const val UNKNOWN_BATTERY = -1

        const val KEY_SENT_AT = "sentAt"
        const val KEY_VERSION = "policyVersion"
        const val KEY_BATTERY = "battery"
        const val KEY_MANAGED = "managed"
        const val KEY_USAGE_ACCESS = "usageAccess"
        const val KEY_SUSPENDED = "suspended"
        const val KEY_ALERTED = "silenceAlerted"
        const val KEY_STOPPED_AT = "stoppedAt"
        const val KEY_HISTORY_SUSPECT = "historySuspect"
        const val KEY_HISTORY_HEAD = "historyHead"
        const val KEY_HISTORY_COUNT = "historyCount"
    }
}
