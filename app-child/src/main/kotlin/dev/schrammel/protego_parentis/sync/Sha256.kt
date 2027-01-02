package dev.schrammel.protego_parentis.sync

import java.security.MessageDigest

/** Return a short hex digest (24 chars) of the given string, safe to use as a path segment. */
internal fun String.sha256ShortHash(): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(this.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }.take(24)
}
