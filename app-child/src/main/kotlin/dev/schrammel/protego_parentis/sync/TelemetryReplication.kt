package dev.schrammel.protego_parentis.sync

import android.content.Context
import dev.schrammel.protego_parentis.enumOrNull
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.ReplicationRules
import dev.schrammel.protego_parentis.sync.core.StateOp
import java.time.Instant
import dev.schrammel.protego_parentis.security.LocalDeviceId

/**
 * What the managed phone reports about itself.
 *
 * The highest-churn thing this app replicates, and so the one where restraint
 * pays most. The enforcement tick runs every few seconds; a naive replica would
 * publish "used minutes" on every one of them and spend more on saying nothing
 * changed than on everything else combined.
 *
 * Three things keep it cheap:
 *
 * - **Coarse values.** Screen time is reported in whole minutes, battery in
 *   steps of five percent. A tick that moves neither writes nothing, and
 *   [ReplicatedStateStore.writeAll] then queues nothing and publishes nothing —
 *   so an idle phone is silent rather than chatty.
 * - **Latest-value only.** Each figure is one register, overwritten. There is no
 *   history here; the day's shape lives in the child's own local store, where it
 *   is not worth a byte of anybody's data allowance to duplicate.
 * - **Out of the digest.** Telemetry is [ReplicationRules.ReplicationMode.VOLATILE],
 *   so it is never compared and never repaired. It could not usefully be: by the
 *   time a repair arrived the value would already be stale, and the next tick
 *   replaces it anyway.
 *
 * Only the managed phone may write any of this — see [ReplicationRules.mayWrite].
 * A parent's phone inventing a quiet afternoon would be a lie the child had no
 * way to contradict.
 */
class TelemetryReplication(context: Context) {

    private val appContext = context.applicationContext
    private val state = ReplicatedStateStore(appContext)
    private val legacyCache = LegacyTelemetryCache(appContext)

    /**
     * Records the current picture, writing only what actually moved.
     *
     * Null figures are left alone rather than written as absent: a phone whose
     * usage access has been revoked should not appear to have reported zero
     * minutes, which reads as "a quiet day" instead of "we cannot see".
     */
    fun report(
        usedMinutes: Int? = null,
        allowedMinutes: Int? = null,
        remainingMinutes: Int? = null,
        bonusMinutes: Int? = null,
        level: Int? = null,
        batteryPercent: Int? = null,
        charging: Boolean? = null,
        place: String? = null,
        /**
         * The day's biggest few apps, or null to leave what is there.
         *
         * Minutes and label are separate registers because they change at
         * completely different rates: the minutes tick over all day, the label
         * never does. Splitting them means an app whose usage moved costs one
         * short op rather than re-sending its name with it.
         */
        topApps: List<AppTime>? = null,
    ): List<StateOp> {
        val origin = LocalDeviceId.current() ?: return emptyList()

        // Each figure goes to `telemetry/<thisChildId>/<field>` so two managed
        // phones never overwrite each other's registers in the shared replica,
        // and is mirrored to the legacy flat key so a parent phone still on an
        // older build keeps seeing telemetry during rolling upgrades (#415).
        // Newer parents read scoped keys per selected child and only use a
        // legacy value whose winning register was written by that same child.
        val values = buildMap<String, String?> {
            usedMinutes?.let { putBoth(this, origin, USED, it.toString()) }
            allowedMinutes?.let { putBoth(this, origin, ALLOWED, it.toString()) }
            remainingMinutes?.let { putBoth(this, origin, REMAINING, it.toString()) }
            bonusMinutes?.let { putBoth(this, origin, BONUS, it.toString()) }
            level?.let { putBoth(this, origin, LEVEL, it.toString()) }
            // Rounded, so a battery ticking down one percent at a time is one
            // write every five rather than five.
            batteryPercent?.let { putBoth(this, origin, BATTERY, coarseBattery(it).toString()) }
            charging?.let { putBoth(this, origin, CHARGING, it.toString()) }
            place?.let { putBoth(this, origin, PLACE, it) }

            topApps?.let { apps ->
                val scopedRoot = "${scopedPath(origin, APPS)}${ReplicationRules.SEPARATOR}"
                val legacyRoot = "${path(APPS)}${ReplicationRules.SEPARATOR}"
                apps.take(MAX_APPS).forEach { app ->
                    val suffix = "${key(app.label)}/m"
                    put("$scopedRoot$suffix", app.minutes.toString())
                    put("$legacyRoot$suffix", app.minutes.toString())
                }
                val live = apps.take(MAX_APPS).map { key(it.label) }.toSet()
                state.entries.forEach { (existing, entry) ->
                    // Only clean our OWN entries: never tombstone a sibling's flat apps
                    // just because they aren't in this child's top list (#520).
                    if (entry.origin != origin || entry.value == null) return@forEach
                    when {
                        existing.startsWith(scopedRoot) ->
                            if (existing.endsWith("/m") && existing.removePrefix(scopedRoot).removeSuffix("/m") !in live) {
                                put(existing, null)
                            }
                        existing.startsWith(legacyRoot) ->
                            if (existing.endsWith("/m") && existing.removePrefix(legacyRoot).removeSuffix("/m") !in live) {
                                put(existing, null)
                            }
                    }
                }
            }
        }
        // Snapshot any legacy flat values already held for their own children BEFORE
        // this report's flat mirror overwrites them (#520).
        legacyCache.captureCurrentFlatEntries(state.entries)
        val written = state.writeAll(values, origin, RoleStore(appContext).roleOrChild.toSyncRole())
        legacyCache.applyOps(written)
        return written
    }

    /**
     * Says how the last request for a position turned out.
     *
     * A locate that cannot be answered used to produce nothing at all — the
     * managed phone wrote a line to logcat and stayed quiet, so a parent saw
     * "Sent" and then waited on an answer that was never coming, unable to tell
     * that from one still on its way. Recording the outcome is what turns those
     * two apart.
     *
     * Telemetry rather than a message of its own: it is the managed phone
     * describing its own state, it is only ever the latest one that matters, and
     * it wants exactly the write rules this section already has.
     */
    fun reportLocate(outcome: LocateOutcome, at: Instant = Instant.now()): List<StateOp> {
        val origin = LocalDeviceId.current() ?: return emptyList()
        val values = mutableMapOf<String, String?>()
        putBoth(values, origin, LOCATE_RESULT, outcome.name)
        putBoth(values, origin, LOCATE_AT, at.epochSecond.toString())
        legacyCache.captureCurrentFlatEntries(state.entries)
        val written = state.writeAll(values, origin, RoleStore(appContext).roleOrChild.toSyncRole())
        legacyCache.applyOps(written)
        return written
    }

    /** Records inbound applied telemetry ops into this phone's per-child legacy cache (#520). */
    fun noteInboundTelemetry(applied: List<StateOp>) {
        legacyCache.applyOps(applied)
    }

    /** How the last request for a position turned out, and when. */
    fun lastLocate(childId: DeviceId? = null): Pair<LocateOutcome, Instant>? {
        val outcome = fieldValue(childId, LOCATE_RESULT)
            ?.let { name -> enumOrNull<LocateOutcome>(name) }
            ?: return null
        val at = fieldValue(childId, LOCATE_AT)?.toLongOrNull() ?: return null
        return outcome to Instant.ofEpochSecond(at)
    }

    /** The day's biggest few apps, as last reported for [childId] (legacy global view when null). */
    fun topApps(childId: DeviceId? = null): List<AppTime> {
        val entries = state.entries
        val root: String
        val filtered: List<Pair<String, dev.schrammel.protego_parentis.sync.core.StateEntry>>
        if (childId == null) {
            root = "${path(APPS)}${ReplicationRules.SEPARATOR}"
            filtered = entries.filter { (key, entry) -> key.startsWith(root) && key.endsWith("/m") }.toList()
        } else {
            val scopedRoot = "${scopedPath(childId.value, APPS)}${ReplicationRules.SEPARATOR}"
            val scopedKeys = entries.keys.filter { it.startsWith(scopedRoot) && it.endsWith("/m") }
            if (scopedKeys.isNotEmpty()) {
                // Per-section preference: only this child's scoped apps keys select
                // scoped topApps — unrelated scoped fields (locate, used) never
                // hide this child's legacy flat apps (#520).
                root = scopedRoot
                filtered = scopedKeys.mapNotNull { k -> entries[k]?.let { k to it } }
            } else {
                root = "${path(APPS)}${ReplicationRules.SEPARATOR}"
                val cached = legacyCache.topAppsFor(childId.value)
                if (cached != null) {
                    return cached
                }
                filtered = entries.filter { (key, entry) ->
                    key.startsWith(root) && key.endsWith("/m") &&
                        entry.origin == childId.value
                }.toList()
            }
        }
        return filtered
            .mapNotNull { (key, entry) ->
                val minutes = entry.value?.toIntOrNull() ?: return@mapNotNull null
                val label = key.removePrefix(root).removeSuffix("/m")
                AppTime(label = label, minutes = minutes)
            }
            .sortedByDescending { it.minutes }
    }

    /** The last figures the managed phone reported, for a parent's dashboard ([childId] scopes to one child). */
    fun read(childId: DeviceId? = null): Telemetry = Telemetry(
        usedMinutes = number(childId, USED),
        allowedMinutes = number(childId, ALLOWED),
        remainingMinutes = number(childId, REMAINING),
        bonusMinutes = number(childId, BONUS),
        level = number(childId, LEVEL),
        batteryPercent = number(childId, BATTERY),
        charging = fieldValue(childId, CHARGING)?.toBooleanStrictOrNull(),
        place = fieldValue(childId, PLACE),
    )

    private fun number(childId: DeviceId?, field: String): Int? = fieldValue(childId, field)?.toIntOrNull()

    private fun fieldValue(childId: DeviceId?, field: String): String? {
        if (childId == null) return state.value(path(field))
        val scoped = state.value(scopedPath(childId.value, field))
        if (scoped != null) return scoped

        // Per-field legacy fallback (#520): one scoped key (such as locate) never
        // cuts off legacy flat fallback for battery/used/etc.
        val flat = state.entries[path(field)]
        if (flat != null && flat.origin == childId.value) {
            return flat.value
        }
        // Flat register currently held by a sibling (or tombstoned): fall back to
        // this child's own last-seen legacy value so sibling reports never blank
        // or replace this child's card (#520).
        return legacyCache.flatField(childId.value, field)
    }

    private fun putBoth(values: MutableMap<String, String?>, owner: String, field: String, value: String) {
        values[path(field)] = value
        values[scopedPath(owner, field)] = value
    }

    private fun path(field: String) = "${ReplicationRules.TELEMETRY}${ReplicationRules.SEPARATOR}$field"

    private fun scopedPath(owner: String, field: String) =
        "${ReplicationRules.TELEMETRY}${ReplicationRules.SEPARATOR}$owner${ReplicationRules.SEPARATOR}$field"

    /**
     * An app label is chosen by the app, so it can contain anything — including
     * the path separator, which would silently graft a fake extra level onto the
     * state tree. Replaced rather than rejected: a mangled label on a dashboard
     * is a cosmetic problem, an injected path is not.
     */
    private fun key(label: String) = label
        .replace(ReplicationRules.SEPARATOR, ' ')
        // Bounded as well as sanitised. An app chooses its own label, and one
        // long enough to push the path over the limit would be dropped by the
        // local write guard and then silently missing from the dashboard.
        .take(MAX_LABEL)
        .ifBlank { UNNAMED }

    private fun coarseBattery(percent: Int): Int =
        (percent.coerceIn(0, 100) / BATTERY_STEP) * BATTERY_STEP

    private companion object {
        const val USED = "used"
        const val ALLOWED = "allowed"
        const val REMAINING = "remaining"
        const val BONUS = "bonus"
        const val LEVEL = "level"
        const val BATTERY = "battery"
        const val CHARGING = "charging"
        const val PLACE = "place"
        const val APPS = "apps"
        const val LOCATE_RESULT = "locate/result"
        const val LOCATE_AT = "locate/at"

        /** The same handful the old daily summary carried. */
        const val MAX_APPS = 10

        /** Longer than any real app name, short enough to keep the path legal. */
        const val MAX_LABEL = 64

        /** A label that sanitised away entirely still needs a key. */
        const val UNNAMED = "?"

        /** Five points. Finer than a parent can act on, coarser than it changes. */
        const val BATTERY_STEP = 5
    }
}

/**
 * How a request for a position turned out on the managed phone.
 *
 * A closed set, and deliberately a small one: it says whether an answer is
 * coming, and if not whose problem it is to fix. It carries nothing about where
 * the phone was — that travels as a position or not at all.
 */
enum class LocateOutcome {
    /** A position was found and sent. */
    ANSWERED,

    /** Locating is switched off for this family. Nothing will arrive. */
    SWITCHED_OFF,

    /**
     * Locating is on, but no position was available — permission refused, or no
     * fix yet. Worth asking again; the previous two are not.
     */
    UNAVAILABLE,
}

/** The last picture the managed phone reported of itself. */
data class Telemetry(
    val usedMinutes: Int?,
    val allowedMinutes: Int?,
    val remainingMinutes: Int?,
    val bonusMinutes: Int?,
    val level: Int?,
    val batteryPercent: Int?,
    val charging: Boolean?,
    /** The name of a saved place, never coordinates. */
    val place: String?,
) {
    /** Null until the managed phone has reported anything at all. */
    val hasReported: Boolean get() = usedMinutes != null
}
