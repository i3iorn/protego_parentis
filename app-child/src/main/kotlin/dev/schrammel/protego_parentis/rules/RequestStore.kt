package dev.schrammel.protego_parentis.rules

import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.decodeJsonArray
import dev.schrammel.protego_parentis.model.Request
import dev.schrammel.protego_parentis.model.RequestId
import dev.schrammel.protego_parentis.model.RequestState
import dev.schrammel.protego_parentis.policy.request.RequestRules
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import kotlin.time.Duration.Companion.minutes

/**
 * The child's requests and their answers.
 *
 * Reads always run expiry first, so an unanswered request never lingers as
 * "pending" past its deadline no matter which screen happens to open next.
 */
class RequestStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    /**
     * Everything within the retention horizon, newest first, with lapsed
     * requests already closed.
     *
     * Synchronized on [prefs]: this both reads and, when something has expired
     * or aged out, writes back, and it runs from the UI thread and the
     * enforcement worker alike. Without a lock, a save() landing between the
     * read and the write here could be silently overwritten by the stale pass.
     */
    fun all(now: Instant): List<Request> = synchronized(prefs) {
        val stored = read()
        val current = RequestRules.prune(RequestRules.expire(stored, now), now)
        if (current != stored) write(current)
        current.sortedByDescending { it.createdAt }
    }

    fun pending(now: Instant): List<Request> = all(now).filter { it.state.isOpen }

    /**
     * Synchronized on [prefs]: a request being answered on the UI thread can race
     * a new request being raised from elsewhere, and without a lock one save()'s
     * read-modify-write could clobber the other's.
     */
    fun save(request: Request) = synchronized(prefs) {
        write(read().filterNot { it.id == request.id } + request)
    }

    fun find(id: RequestId, now: Instant): Request? = all(now).firstOrNull { it.id == id }

    /**
     * Non-mutating read of stored state for [id] without running lazy expiry or
     * persisting `EXPIRED`. Replica decisions decide by `decidedAt` against
     * `expiresAt` (with grace), never by when delivery happened to happen (#491).
     */
    fun findStored(id: RequestId): Request? = synchronized(prefs) {
        read().firstOrNull { it.id == id }
    }

    /**
     * Requests belong to the child; they leave with them.
     *
     * Synchronized on [prefs] like every other mutator here: without the lock, a
     * concurrent save() could interleave with this and either resurrect a request
     * this call meant to wipe, or have its own write silently undone.
     */
    fun clear() = synchronized(prefs) {
        prefs.edit { remove(KEY_REQUESTS) }
    }

    private fun read(): List<Request> =
        cache.get(prefs.getString(KEY_REQUESTS, null), ::decode)

    private fun decode(raw: String?): List<Request> =
        decodeJsonArray(raw) { json -> runCatching { fromJson(json) }.getOrNull() }

    private fun write(requests: List<Request>) {
        prefs.edit {
            putString(KEY_REQUESTS, JSONArray(requests.map(::toJson)).toString())
        }
    }

    private fun toJson(request: Request): JSONObject = JSONObject().apply {
        put(KEY_ID, request.id.value)
        TargetJson.write(this, request.target)
        put(KEY_MINUTES, request.amount.inWholeMinutes)
        put(KEY_REASON, request.reason)
        put(KEY_STATE, request.state.name)
        put(KEY_CREATED, request.createdAt.toEpochMilli())
        put(KEY_EXPIRES, request.expiresAt.toEpochMilli())
        request.decidedAt?.let { put(KEY_DECIDED_AT, it.toEpochMilli()) }
        request.decidedBy?.let { put(KEY_DECIDED_BY, it) }
        request.decisionNote?.let { put(KEY_NOTE, it) }
        request.autoApprovedBy?.let { put(KEY_AUTO_APPROVED_BY, it) }
    }

    private fun fromJson(json: JSONObject): Request? {
        val target = TargetJson.read(json) ?: return null
        val minutes = json.optLong(KEY_MINUTES, 0L)
        if (minutes <= 0L || minutes > Int.MAX_VALUE.toLong()) return null

        val state = runCatching { RequestState.valueOf(json.optString(KEY_STATE)) }.getOrNull()
            ?: return null
        val decidedAt = json.optLong(KEY_DECIDED_AT, 0L)
            .takeIf { it > 0L }
            ?.let(Instant::ofEpochMilli)

        // A settled request with no timestamp would fail the model's invariant;
        // dropping the row is better than crashing on a corrupt file.
        if (!state.isOpen && decidedAt == null) return null

        val created = json.optLong(KEY_CREATED, 0L)
        val expires = json.optLong(KEY_EXPIRES, 0L)
        if (created <= 0L || expires <= created) return null

        return Request(
            id = RequestId(json.optString(KEY_ID)),
            target = target,
            amount = minutes.toInt().minutes,
            reason = json.optString(KEY_REASON),
            state = state,
            createdAt = Instant.ofEpochMilli(created),
            expiresAt = Instant.ofEpochMilli(expires),
            decidedAt = decidedAt,
            decidedBy = json.optString(KEY_DECIDED_BY).takeIf(String::isNotBlank),
            decisionNote = json.optString(KEY_NOTE).takeIf(String::isNotBlank),
            autoApprovedBy = json.optString(KEY_AUTO_APPROVED_BY).takeIf(String::isNotBlank),
        )
    }

    private companion object {
        // Shared across instances (see DecodeCache): screens and the per-poll
        // replication classes each build their own store, so a cache held
        // per instance would almost never be warm.
        private val cache = DecodeCache<List<Request>>()

        const val FILE_NAME = "requests"
        const val KEY_REQUESTS = "requests"
        const val KEY_ID = "id"
        const val KEY_MINUTES = "minutes"
        const val KEY_REASON = "reason"
        const val KEY_STATE = "state"
        const val KEY_CREATED = "createdAt"
        const val KEY_EXPIRES = "expiresAt"
        const val KEY_DECIDED_AT = "decidedAt"
        const val KEY_DECIDED_BY = "decidedBy"
        const val KEY_NOTE = "note"
        const val KEY_AUTO_APPROVED_BY = "autoApprovedBy"
    }
}
