package dev.schrammel.protego_parentis.sync

import android.content.Context
import org.json.JSONObject

/**
 * Causal stamp of a replica request `state` register winner: the exact
 * `(lamport, origin)` pair StateMerge LWW uses to pick the winning register.
 * Comparing by lamport then origin orders two competing parent decisions
 * deterministically and identically on every replica.
 */
data class DecisionToken(val lamport: Long, val origin: String) : Comparable<DecisionToken> {
    override fun compareTo(other: DecisionToken): Int {
        val byLamport = lamport.compareTo(other.lamport)
        return if (byLamport != 0) byLamport else origin.compareTo(other.origin)
    }
}

/**
 * Records the last replica decision token applied to each local request id on
 * this child phone (#490). Persisted so restarts, poll overlap, SSE redelivery
 * and late-arriving stale decisions never roll a converged child back or replay
 * grants/notifications for an already-applied decision.
 */
class AppliedRequestDecisions(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    fun token(localId: String): DecisionToken? = synchronized(prefs) {
        val raw = prefs.getString(localId, null) ?: return@synchronized null
        val idx = raw.indexOf('\t')
        if (idx <= 0) return@synchronized null
        val lamport = raw.substring(0, idx).toLongOrNull() ?: return@synchronized null
        DecisionToken(lamport = lamport, origin = raw.substring(idx + 1))
    }

    fun record(localId: String, token: DecisionToken) = synchronized(prefs) {
        val map = HashMap<String, String>()
        for ((k, v) in prefs.all) {
            if (v is String) map[k] = v
        }
        map[localId] = "${token.lamport}\t${token.origin}"
        val pruned: Map<String, String> = if (map.size > MAX_ENTRIES) {
            map.entries
                .sortedByDescending { entry -> entry.value.substringBefore('\t').toLongOrNull() ?: 0L }
                .take(MAX_ENTRIES)
                .associate { entry -> entry.key to entry.value }
        } else {
            map
        }
        val editor = prefs.edit()
        for (k in map.keys) {
            if (k !in pruned) editor.remove(k)
        }
        editor.putString(localId, pruned.getValue(localId))
        editor.commit()
        Unit
    }

    private companion object {
        const val FILE_NAME = "applied_request_decisions"
        const val MAX_ENTRIES = 512
    }
}
