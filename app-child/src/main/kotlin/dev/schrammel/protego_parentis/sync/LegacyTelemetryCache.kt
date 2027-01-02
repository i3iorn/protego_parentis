package dev.schrammel.protego_parentis.sync

import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.sync.core.ReplicationRules
import dev.schrammel.protego_parentis.sync.core.StateEntry
import dev.schrammel.protego_parentis.sync.core.StateOp
import org.json.JSONObject

/**
 * Parent-local per-child memory of legacy flat telemetry values (#520).
 *
 * Shared flat registers `telemetry/<field>` are one LWW register per field for
 * the whole family: whenever child U writes a different value its `origin` wins
 * the flat register, and when U writes an equal value `writeAll` leaves `origin`
 * alone. Reading legacy child L's telemetry solely off that shared register by
 * `entry.origin == L` therefore flickers between L's numbers and "No summary yet"
 * purely on whether U's numbers differ from L's.
 *
 * This cache lives ONLY on the reading phone (never replicated) and records the
 * last flat telemetry values seen from each child id, keyed by that child id, so
 * one child overwriting a shared flat register can never erase or rewrite another
 * child's summary on this phone. Also stores summaries received via legacy
 * `DAILY_SUMMARY` messages attributed by authenticated `message.sender`.
 */
internal class LegacyTelemetryCache(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    fun applyOps(ops: List<StateOp>) {
        if (ops.isEmpty()) return
        synchronized(prefs) {
            val all = readAll()
            var changed = false
            for (op in ops) {
                val prefix = "${ReplicationRules.TELEMETRY}/"
                if (!op.path.startsWith(prefix)) continue
                val rest = op.path.removePrefix(prefix)
                val owner = op.origin.takeIf(String::isNotBlank) ?: continue
                val child = all.optJSONObject(owner) ?: JSONObject().also { all.put(owner, it) }
                when {
                    rest in SINGLE_FIELDS || rest in LOCATE_FLAT -> {
                        val fieldsObj = child.optJSONObject("f") ?: JSONObject().also { child.put("f", it) }
                        if (op.value == null) fieldsObj.remove(rest) else fieldsObj.put(rest, op.value)
                        changed = true
                    }

                    rest.startsWith("apps/") && rest.endsWith("/m") -> {
                        val label = rest.removePrefix("apps/").removeSuffix("/m")
                        if (label.isNotEmpty() && !label.contains(ReplicationRules.SEPARATOR)) {
                            val appsObj = child.optJSONObject("a") ?: JSONObject().also { child.put("a", it) }
                            val minutes = op.value?.toIntOrNull()
                            if (minutes == null) appsObj.remove(label) else appsObj.put(label, minutes)
                            child.put("hasApps", true)
                            changed = true
                        }
                    }
                }
            }
            if (changed) writeAllJson(bounded(all))
        }
    }

    /** Captures whatever flat registers currently belong to each child in replica state. */
    fun captureCurrentFlatEntries(entries: Map<String, StateEntry>) {
        if (entries.isEmpty()) return
        val flatOps = entries.mapNotNull { (path, entry) ->
            val owner = entry.origin.takeIf(String::isNotBlank) ?: return@mapNotNull null
            StateOp(path = path, value = entry.value, lamport = entry.lamport, origin = owner)
        }
        applyOps(flatOps)
    }

    fun flatField(owner: String, field: String): String? {
        val json = readAll().optJSONObject(owner) ?: return null
        return json.optJSONObject("f")?.optString(field)?.takeIf { it.isNotEmpty() }
    }

    /** Cached apps for [owner], or null if no app snapshot was ever captured for [owner]. */
    fun topAppsFor(owner: String): List<AppTime>? {
        val child = readAll().optJSONObject(owner) ?: return null
        if (!child.optBoolean("hasApps", false)) return null
        val appsJson = child.optJSONObject("a") ?: return emptyList()
        val out = mutableListOf<AppTime>()
        val keys = appsJson.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val m = appsJson.optInt(k, -1)
            if (m >= 0) out.add(AppTime(label = k, minutes = m))
        }
        return out.sortedByDescending { it.minutes }
    }

    /** Stores a legacy `DAILY_SUMMARY` payload received on this parent from authenticated [childId]. */
    fun recordLegacySummary(childId: String, fields: Map<String, String>, apps: List<AppTime>, heardAtEpochMs: Long) {
        if (childId.isBlank()) return
        synchronized(prefs) {
            val all = readAll()
            val obj = JSONObject()
                .put("f", JSONObject().apply { fields.forEach { (k, v) -> put(k, v) } })
                .put("a", JSONObject().apply { apps.forEach { put(it.label, it.minutes) } })
                .put("hasApps", true)
                .put("heard", heardAtEpochMs)
            all.put(childId, obj)
            writeAllJson(bounded(all))
        }
    }

    fun forgetAll() {
        prefs.edit(commit = true) { clear() }
    }

    private fun bounded(all: JSONObject): JSONObject {
        if (all.length() <= MAX_CHILDREN) return all
        val kept = JSONObject()
        val entries = mutableListOf<Pair<String, Long>>()
        val keys = all.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            entries.add(k to (all.optJSONObject(k)?.optLong("heard", 0L) ?: 0L))
        }
        entries.sortedByDescending { it.second }.take(MAX_CHILDREN).forEach { (k, _) -> kept.put(k, all.optJSONObject(k)) }
        return kept
    }

    private fun writeAllJson(all: JSONObject) {
        prefs.edit(commit = true) { putString(KEY_CACHE_JSON, all.toString()) }
    }

    private fun readAll(): JSONObject = runCatching {
        JSONObject(prefs.getString(KEY_CACHE_JSON, null) ?: "{}")
    }.getOrDefault(JSONObject())

    private companion object {
        const val FILE_NAME = "legacy_telemetry_cache"
        const val KEY_CACHE_JSON = "cache"
        const val MAX_CHILDREN = 32

        val SINGLE_FIELDS = setOf("used", "allowed", "remaining", "bonus", "level", "battery", "charging", "place")
        val LOCATE_FLAT = setOf("locate/result", "locate/at")
    }
}
