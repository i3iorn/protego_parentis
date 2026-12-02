package dev.schrammel.protego_parentis

import org.json.JSONArray
import org.json.JSONObject

/**
 * The app's persisted-list decoding policy, in one place: parse a JSON array of
 * objects, skip any row that will not decode, and never let a corrupt store
 * take the screen down with it.
 *
 * Before this existed the same six lines were copied into every store that
 * persisted a list. They all claimed the same defensive behaviour, which is
 * exactly the kind of policy that drifts once it has a dozen homes.
 */
internal fun <T> decodeJsonArray(raw: String?, decode: (JSONObject) -> T?): List<T> {
    if (raw.isNullOrBlank()) return emptyList()
    val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
    return (0 until array.length()).mapNotNull { index ->
        array.optJSONObject(index)?.let(decode)
    }
}

/** As [decodeJsonArray], for stores that do their own row decoding afterwards. */
internal fun decodeJsonObjects(raw: String?): List<JSONObject> {
    if (raw.isNullOrBlank()) return emptyList()
    val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
    return (0 until array.length()).mapNotNull(array::optJSONObject)
}

/** A JSON array of plain strings, skipping non-string entries. */
internal fun decodeJsonStrings(raw: String?): List<String> {
    if (raw.isNullOrBlank()) return emptyList()
    val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
    return (0 until array.length()).map(array::optString)
}

/**
 * Decodes an enum persisted by [Enum.name], returning null for a missing or
 * unknown value. A newer build can write a name this one does not know; that
 * must degrade to the caller's default rather than throw and lose the row.
 */
internal inline fun <reified E : Enum<E>> enumOrNull(raw: String?): E? =
    enumValues<E>().firstOrNull { it.name == raw }
