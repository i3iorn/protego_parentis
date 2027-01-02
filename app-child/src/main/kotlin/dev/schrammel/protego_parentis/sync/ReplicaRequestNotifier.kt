package dev.schrammel.protego_parentis.sync

import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.enforcement.RequestNotifier
import dev.schrammel.protego_parentis.model.RequestState
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.sync.core.ReplicationRules
import dev.schrammel.protego_parentis.sync.core.StateOp
import org.json.JSONObject
import java.time.Instant

/**
 * Fires `RequestNotifier.notifyIncomingRequest` on a PARENT phone for newly seen
 * pending requests in the replica `requests` section (#487).
 *
 * Current-build children raise requests exclusively as replica ops, never as
 * the legacy `REQUEST_RAISED` message. Watching novel request ops on the parent
 * (which covers both SSE and poll through ReplicaMaintainer.onStateChanged)
 * ensures parents actually get alerted, while a persisted set of notified entry
 * ids prevents re-alerting on poll overlap, SSE reconnects or later field updates
 * to the same request.
 */
internal class ReplicaRequestNotifier(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    fun onStateApplied(applied: List<StateOp>) {
        val touchedIds = applied.mapNotNull { op ->
            val prefix = "${ReplicationRules.REQUESTS}${ReplicationRules.SEPARATOR}"
            if (op.path.startsWith(prefix)) {
                op.path.removePrefix(prefix).substringBefore(ReplicationRules.SEPARATOR)
                    .takeIf(String::isNotEmpty)
            } else {
                null
            }
        }.toSet()
        if (touchedIds.isEmpty()) return

        val selfId = LocalDeviceId.current()
        val now = Instant.now()
        val nowMs = now.toEpochMilli()
        val cutoffMs = nowMs - ReplicationRules.RECENT_WINDOW_SECONDS * 1000L

        val seen = readSeen().toMutableMap()
        seen.entries.removeAll { it.value < cutoffMs }

        var changedSeen = false
        val notifier = RequestNotifier(appContext)
        val pending = RequestReplication(appContext).all()
            .filter { it.id in touchedIds }
            .filter { it.state == RequestState.PENDING }
            .filter { it.expiresAt.isAfter(now) }
            .filter { selfId == null || it.by != selfId }
            .sortedBy { it.at }

        for (item in pending) {
            if (item.id in seen) continue
            seen[item.id] = nowMs
            changedSeen = true
            notifier.notifyIncomingRequest(
                IncomingRequest(
                    id = item.id,
                    label = item.targetLabel,
                    minutes = item.minutes,
                    reason = item.reason,
                    raisedAt = item.at,
                    expiresAt = item.expiresAt,
                    state = RequestState.PENDING,
                ),
            )
        }

        if (changedSeen) {
            writeSeen(seen)
        }
    }

    private fun readSeen(): Map<String, Long> {
        val raw = prefs.getString(KEY_SEEN, null) ?: return emptyMap()
        return runCatching {
            val json = JSONObject(raw)
            buildMap {
                val keys = json.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    put(k, json.optLong(k, 0L))
                }
            }
        }.getOrDefault(emptyMap())
    }

    private fun writeSeen(seen: Map<String, Long>) {
        // Bounded map: keep at most MAX_TRACKED newest entries.
        val trimmed = seen.entries.sortedByDescending { it.value }.take(MAX_TRACKED)
            .associate { it.key to it.value }
        val json = JSONObject()
        trimmed.forEach { (k, v) -> json.put(k, v) }
        prefs.edit(commit = true) { putString(KEY_SEEN, json.toString()) }
    }

    private companion object {
        const val FILE_NAME = "replica_request_notifications"
        const val KEY_SEEN = "seen_entry_ids"
        const val MAX_TRACKED = 256
    }
}
