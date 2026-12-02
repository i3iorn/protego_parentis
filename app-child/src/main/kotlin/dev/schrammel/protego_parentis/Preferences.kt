package dev.schrammel.protego_parentis

import android.content.SharedPreferences
import java.time.Instant

/**
 * The persisted-instant convention: absent is stored as `0`, never a real
 * instant, and is read back as null.
 *
 * Twelve stores hand-wrote this pair. They agreed by convention only, so a
 * store that used a different sentinel or forgot the null case would silently
 * report 1970 as a real heartbeat, deadline or acknowledgement time.
 */
internal fun SharedPreferences.instantOrNull(key: String): Instant? =
    getLong(key, 0L).takeIf { it > 0L }?.let(Instant::ofEpochMilli)

/** As [instantOrNull], for the few stores that persist whole seconds. */
internal fun SharedPreferences.instantSecondsOrNull(key: String): Instant? =
    getLong(key, 0L).takeIf { it > 0L }?.let(Instant::ofEpochSecond)

internal fun SharedPreferences.Editor.putInstant(key: String, value: Instant?) {
    if (value == null) remove(key) else putLong(key, value.toEpochMilli())
}

internal fun SharedPreferences.Editor.putInstantSeconds(key: String, value: Instant?) {
    if (value == null) remove(key) else putLong(key, value.epochSecond)
}
