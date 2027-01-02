package dev.schrammel.protego_parentis.rules

import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.decodeJsonArray
import dev.schrammel.protego_parentis.model.Grant
import dev.schrammel.protego_parentis.model.GrantId
import dev.schrammel.protego_parentis.model.GrantTarget
import dev.schrammel.protego_parentis.model.RequestId
import dev.schrammel.protego_parentis.policy.PolicyClock
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlin.time.Duration.Companion.minutes

/**
 * Bonus time granted by a parent.
 *
 * Grants never modify the underlying limit — they sit alongside it and expire at
 * the next day boundary. That separation is what lets a report distinguish a week
 * that genuinely went well from one that was topped up every evening.
 */
class GrantStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    /** Grants that have not yet expired. Expired ones are dropped on read. */
    fun active(now: Instant): List<Grant> =
        all().filter { it.isActiveAt(now) }

    /**
     * Stores a grant built elsewhere, such as by approving a request.
     *
     * Synchronized on [prefs]: a parent approving a request on the UI thread can
     * race the enforcement worker granting bonus time from an auto-approval rule,
     * and without a lock the second writer's read would miss the first's grant,
     * silently dropping it.
     */
    fun add(grant: Grant) = synchronized(prefs) {
        // At most one grant per source request (#490): adding a grant for a
        // request replaces any earlier grant from that same request rather than
        // stacking bonus time on re-approval or racing parents.
        write(
            all().filter { g ->
                g.isActiveAt(grant.grantedAt) &&
                    (grant.sourceRequestId == null || g.sourceRequestId != grant.sourceRequestId)
            } + grant,
        )
    }

    /**
     * Revokes grants that came from [requestId] — used when a converged replica
     * decision changes an approval to a denial (#490). Returns true when a grant
     * was actually removed.
     */
    fun removeForRequest(requestId: RequestId): Boolean = synchronized(prefs) {
        val existing = all()
        val kept = existing.filterNot { it.sourceRequestId == requestId }
        if (kept.size == existing.size) return@synchronized false
        write(kept)
        true
    }

    fun add(
        target: GrantTarget,
        minutes: Int,
        now: Instant,
        zone: ZoneId,
        dayBoundaryHour: Int,
    ) {
        val day = PolicyClock.policyDay(now, zone, dayBoundaryHour)
        add(
            Grant(
                id = GrantId(UUID.randomUUID().toString()),
                target = target,
                amount = minutes.minutes,
                grantedAt = now,
                // Bonus time is for today only; tomorrow starts from the normal limit.
                expiresAt = PolicyClock.dayEnd(day, zone, dayBoundaryHour),
                grantedBy = GRANTED_BY_LOCAL,
            ),
        )
    }

    /**
     * Drops every grant for today — the "I changed my mind" path.
     *
     * Synchronized for the same reason [add] is: without it, a grant [add]
     * read state for just before this runs could still be written back
     * afterward, silently undoing the clear — or a clear taken just before
     * [add] reads could be overwritten right back by that read's now-stale
     * copy. Either way a parent's own action would be the thing that
     * disappears, not a rule doing what was asked.
     */
    fun clearAll() = synchronized(prefs) {
        write(emptyList())
    }

    private fun all(): List<Grant> {
        val raw = prefs.getString(KEY_GRANTS, null) ?: return emptyList()
        return decodeJsonArray(raw) { json -> runCatching { fromJson(json) }.getOrNull() }
    }

    private fun write(grants: List<Grant>) {
        val array = JSONArray(grants.map(::toJson))
        prefs.edit(commit = true) { putString(KEY_GRANTS, array.toString()) }
    }

    private fun toJson(grant: Grant): JSONObject = JSONObject().apply {
        put(KEY_ID, grant.id.value)
        put(KEY_MINUTES, grant.amount.inWholeMinutes)
        put(KEY_GRANTED_AT, grant.grantedAt.toEpochMilli())
        put(KEY_EXPIRES_AT, grant.expiresAt.toEpochMilli())
        grant.sourceRequestId?.let { put(KEY_SOURCE_REQUEST, it.value) }
        TargetJson.write(this, grant.target)
    }

    private fun fromJson(json: JSONObject): Grant? {
        val minutes = json.optLong(KEY_MINUTES, 0L)
        if (minutes <= 0L || minutes > Int.MAX_VALUE.toLong()) return null
        val target = TargetJson.read(json) ?: return null

        val grantedAt = json.optLong(KEY_GRANTED_AT, 0L)
        val expiresAt = json.optLong(KEY_EXPIRES_AT, 0L)
        if (expiresAt <= grantedAt) return null

        return Grant(
            id = GrantId(json.optString(KEY_ID).ifBlank { UUID.randomUUID().toString() }),
            target = target,
            amount = minutes.toInt().minutes,
            grantedAt = Instant.ofEpochMilli(grantedAt),
            expiresAt = Instant.ofEpochMilli(expiresAt),
            grantedBy = GRANTED_BY_LOCAL,
            sourceRequestId = json.optString(KEY_SOURCE_REQUEST).takeIf(String::isNotBlank)?.let(::RequestId),
        )
    }

    private companion object {
        const val FILE_NAME = "grants"
        const val KEY_GRANTS = "grants"
        const val KEY_ID = "id"
        const val KEY_MINUTES = "minutes"
        const val KEY_GRANTED_AT = "grantedAt"
        const val KEY_EXPIRES_AT = "expiresAt"
        const val KEY_SOURCE_REQUEST = "sourceRequestId"

        /** Until the server exists, every grant comes from the person holding the PIN. */
        const val GRANTED_BY_LOCAL = "local-parent"
    }
}
