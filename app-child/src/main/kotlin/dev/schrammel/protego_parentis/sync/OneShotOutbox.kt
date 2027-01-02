package dev.schrammel.protego_parentis.sync

import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.model.Defaults
import dev.schrammel.protego_parentis.sync.core.SyncMessageType
import org.json.JSONArray
import org.json.JSONObject

/**
 * Bounded durable outbox for critical one-shot commands whose first publish
 * attempt failed transiently (#501).
 *
 * Stores the already-encrypted (and signed) fragment chunks verbatim plus their
 * original message id, so a retry re-POSTs byte-identical ciphertext under the
 * SAME `message.id`. Receiver `ReplayGuard` dedups by message id, which makes
 * retrying after an ambiguous timeout safe — a bonus never granted twice even if
 * the first POST actually reached the relay. Fragment reassembly also ignores
 * identical duplicate chunks of the same group id, so re-sending all chunks of a
 * group whose first upload stopped part-way is safe.
 *
 * Strictly TTL-bounded per command type: a Lock Now never fires 3 hours late.
 * Cleared on leave() and on joining a new family so commands from one family can
 * never leak into another. Not a rule store.
 */
class OneShotOutbox(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    data class OutboxEntry(
        val id: String,
        val type: SyncMessageType,
        val chunks: List<String>,
        val createdAtEpochMs: Long,
        val expiresAtEpochMs: Long,
        val nextAttemptEpochMs: Long,
        val attempts: Int,
    )

    /**
     * Persists [entry], replacing any existing entry with the same message id.
     * Returns false if capacity or total stored bytes budget would be exceeded.
     */
    fun put(entry: OutboxEntry, nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(LOCK) {
        val current = readAll().filter { it.expiresAtEpochMs > nowMs && it.id != entry.id }
        if (current.size + 1 > MAX_ENTRIES) return@synchronized false
        val totalChars = current.sumOf { e -> e.chunks.sumOf { it.length } } + entry.chunks.sumOf { it.length }
        if (totalChars > MAX_TOTAL_CHARS) return@synchronized false
        writeAll(current + entry)
        true
    }

    fun dueEntries(nowMs: Long): List<OutboxEntry> = synchronized(LOCK) {
        val all = readAll()
        val unexpired = all.filter { it.expiresAtEpochMs > nowMs }
        if (unexpired.size != all.size) writeAll(unexpired)
        unexpired
            .filter { it.nextAttemptEpochMs <= nowMs }
            .sortedBy { it.nextAttemptEpochMs }
    }

    fun allEntries(nowMs: Long = System.currentTimeMillis()): List<OutboxEntry> = synchronized(LOCK) {
        readAll().filter { it.expiresAtEpochMs > nowMs }
    }

    fun remove(id: String) = synchronized(LOCK) {
        writeAll(readAll().filterNot { it.id == id })
    }

    fun reschedule(id: String, nextAttemptEpochMs: Long, attempts: Int, nowMs: Long) = synchronized(LOCK) {
        writeAll(
            readAll().map { entry ->
                if (entry.id == id) {
                    entry.copy(nextAttemptEpochMs = nextAttemptEpochMs, attempts = attempts)
                } else {
                    entry
                }
            }.filter { it.expiresAtEpochMs > nowMs },
        )
    }

    fun clearAll() = synchronized(LOCK) {
        prefs.edit(commit = true) { remove(KEY_ENTRIES) }
    }

    private fun readAll(): List<OutboxEntry> {
        val raw = prefs.getString(KEY_ENTRIES, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val type = runCatching { SyncMessageType.valueOf(o.getString("type")) }.getOrNull()
                        ?: continue
                    val chunksArr = o.getJSONArray("chunks")
                    val chunks = (0 until chunksArr.length()).map { chunksArr.getString(it) }
                    add(
                        OutboxEntry(
                            id = o.getString("id"),
                            type = type,
                            chunks = chunks,
                            createdAtEpochMs = o.getLong("createdAt"),
                            expiresAtEpochMs = o.getLong("expiresAt"),
                            nextAttemptEpochMs = o.getLong("nextAttemptAt"),
                            attempts = o.getInt("attempts"),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun writeAll(entries: List<OutboxEntry>) {
        if (entries.isEmpty()) {
            prefs.edit(commit = true) { remove(KEY_ENTRIES) }
            return
        }
        val arr = JSONArray()
        for (e in entries) {
            val chunks = JSONArray()
            e.chunks.forEach(chunks::put)
            arr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("type", e.type.name)
                    .put("chunks", chunks)
                    .put("createdAt", e.createdAtEpochMs)
                    .put("expiresAt", e.expiresAtEpochMs)
                    .put("nextAttemptAt", e.nextAttemptEpochMs)
                    .put("attempts", e.attempts),
            )
        }
        prefs.edit(commit = true) { putString(KEY_ENTRIES, arr.toString()) }
    }

    companion object {
        private val LOCK = Any()
        private const val FILE_NAME = "one_shot_outbox"
        private const val KEY_ENTRIES = "entries"
        internal const val MAX_ENTRIES = 32
        private const val MAX_TOTAL_CHARS = 512 * 1024

        private const val FIVE_MIN_MS = 5 * 60_000L
        private const val FIFTEEN_MIN_MS = 15 * 60_000L

        /** TTL in ms from original message sentAt for outbox-eligible critical commands, else null. */
        fun ttlMillisFor(type: SyncMessageType): Long? = when (type) {
            SyncMessageType.LOCK_NOW -> FIVE_MIN_MS
            SyncMessageType.LOCATE_REQUEST -> FIVE_MIN_MS
            SyncMessageType.BONUS_GRANTED -> FIFTEEN_MIN_MS
            SyncMessageType.PIN_RECOVERY_REQUESTED, SyncMessageType.PIN_RECOVERY_APPROVED ->
                minOf(Defaults.PIN_RECOVERY_REQUEST_TTL_MINUTES * 60_000L, FIFTEEN_MIN_MS)

            else -> null
        }
    }
}
