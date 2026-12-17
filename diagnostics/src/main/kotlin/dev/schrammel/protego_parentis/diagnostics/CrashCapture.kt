package dev.schrammel.protego_parentis.diagnostics

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dev.schrammel.protego_parentis.security.SecretVault
import org.json.JSONObject

/**
 * The one exception [DiagnosticEvent.EVALUATION_FAILED] itself cannot say, and
 * the crash [CrashRecovery] recovers from.
 *
 * [Diagnostics] is deliberately a closed set of events with no free text — see
 * its own doc comment — so it stays safe to hand to a stranger. That is also
 * exactly why it cannot answer "what actually threw". Android's own log reaches
 * a computer only with USB debugging on, which a managed phone's device owner
 * is free to switch off.
 *
 * Crash details stay on the phone. They are redacted to code locations and
 * exception class names (exception messages, arguments and suppressed details
 * are never kept), sealed with [SecretVault] before storage, and read through
 * one small preferences file. Writing them is synchronous: this class runs
 * inside a crash handler, before the process is killed, so an asynchronous
 * `apply()` could lose the record the next start needs.
 */
class CrashCapture(
    context: Context,
    private val seal: (String) -> String? = SecretVault::seal,
    private val open: (String) -> String? = SecretVault::open,
) {

    private val prefs: SharedPreferences = context.applicationContext
        .getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    /**
     * Records the exception behind an evaluation failure. The stack trace is
     * redacted before sealing so a rule, category or place name carried in an
     * exception message never reaches disk.
     */
    fun recordEvaluationFailure(error: Throwable) {
        val sealed = seal(CrashRedactor.redact(error))
        prefs.edit(commit = true) {
            remove(KEY_LEGACY_EVALUATION_FAILURE)
            if (sealed == null) remove(KEY_EVALUATION_FAILURE)
            else putString(KEY_EVALUATION_FAILURE, SEALED_PREFIX + sealed)
        }
    }

    /** The most recent evaluation failure's redacted trace, or null if none is on record. */
    fun lastEvaluationFailure(): String? = readSealed(KEY_EVALUATION_FAILURE)

    /**
     * Remembers an uncaught exception — the crash [CrashRecovery] recovers from —
     * in one sealed record holding the thread, redacted trace and timestamp.
     */
    fun recordUncaught(thread: String, error: Throwable) {
        val payload = JSONObject().apply {
            put(KEY_THREAD, thread.take(MAX_THREAD_CHARS))
            put(KEY_TRACE, CrashRedactor.redact(error))
            put(KEY_AT, System.currentTimeMillis())
        }.toString()
        val sealed = seal(payload)
        prefs.edit(commit = true) {
            remove(KEY_LEGACY_UNCAUGHT_THREAD)
            remove(KEY_LEGACY_UNCAUGHT_TRACE)
            remove(KEY_LEGACY_UNCAUGHT_AT)
            if (sealed == null) remove(KEY_UNCAUGHT)
            else putString(KEY_UNCAUGHT, SEALED_PREFIX + sealed)
        }
    }

    /** The most recent uncaught exception, or null if none is on record. */
    fun lastUncaught(): UncaughtCrash? {
        val raw = readSealed(KEY_UNCAUGHT) ?: return null
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val trace = json.optString(KEY_TRACE).takeIf { it.isNotBlank() } ?: return null
        val thread = json.optString(KEY_THREAD).ifBlank { "?" }
        return UncaughtCrash(thread = thread, trace = trace, atMillis = json.optLong(KEY_AT, 0L))
    }

    fun clearUncaught() = prefs.edit(commit = true) {
        remove(KEY_UNCAUGHT)
        remove(KEY_LEGACY_UNCAUGHT_THREAD)
        remove(KEY_LEGACY_UNCAUGHT_TRACE)
        remove(KEY_LEGACY_UNCAUGHT_AT)
    }

    fun clear() = prefs.edit(commit = true) {
        remove(KEY_EVALUATION_FAILURE)
        remove(KEY_LEGACY_EVALUATION_FAILURE)
    }

    /**
     * Removes plaintext crash records left by an older build. Called once at
     * application start; sealed records are left in place.
     */
    fun purgeLegacy() {
        prefs.edit(commit = true) {
            prefs.getString(KEY_EVALUATION_FAILURE, null)?.let { stored ->
                if (!stored.startsWith(SEALED_PREFIX)) remove(KEY_EVALUATION_FAILURE)
            }
            prefs.getString(KEY_UNCAUGHT, null)?.let { stored ->
                if (!stored.startsWith(SEALED_PREFIX)) remove(KEY_UNCAUGHT)
            }
            remove(KEY_LEGACY_EVALUATION_FAILURE)
            remove(KEY_LEGACY_UNCAUGHT_THREAD)
            remove(KEY_LEGACY_UNCAUGHT_TRACE)
            remove(KEY_LEGACY_UNCAUGHT_AT)
        }
    }

    private fun readSealed(key: String): String? {
        val stored = prefs.getString(key, null) ?: return null
        if (!stored.startsWith(SEALED_PREFIX)) return null
        return open(stored.removePrefix(SEALED_PREFIX))
    }

    private companion object {
        const val FILE_NAME = "crash_capture"
        const val SEALED_PREFIX = "sealed:"
        const val KEY_EVALUATION_FAILURE = "lastEvaluationFailure"
        const val KEY_UNCAUGHT = "uncaught"
        const val KEY_THREAD = "thread"
        const val KEY_TRACE = "trace"
        const val KEY_AT = "at"
        const val MAX_THREAD_CHARS = 128

        // Keys written by builds before redaction + encryption existed. Cleared
        // on first use so old plaintext traces do not linger.
        const val KEY_LEGACY_EVALUATION_FAILURE = "lastEvaluationFailureLegacy"
        const val KEY_LEGACY_UNCAUGHT_THREAD = "lastUncaughtThread"
        const val KEY_LEGACY_UNCAUGHT_TRACE = "lastUncaughtTrace"
        const val KEY_LEGACY_UNCAUGHT_AT = "lastUncaughtAtMillis"
    }
}

/** One uncaught exception as recorded by [CrashCapture.recordUncaught]. */
data class UncaughtCrash(
    val thread: String,
    val trace: String,
    val atMillis: Long,
)

/**
 * Turns a throwable into code-only diagnostic text: exception class names and
 * stack frames, never exception messages, arguments, suppressed exceptions or
 * cause messages. Rule, category and place names tend to live in messages, not
 * frame names, so the stack still tells an engineer where it threw without
 * carrying family content off the phone.
 */
internal object CrashRedactor {

    private const val MAX_CHARS = 4000
    private const val MAX_FRAMES = 64
    private const val MAX_CAUSE_DEPTH = 4

    fun redact(error: Throwable): String {
        val out = StringBuilder()
        appendThrowable(out, error, prefix = "")
        var cause = error.cause
        var depth = 0
        while (cause != null && depth < MAX_CAUSE_DEPTH && cause !== error) {
            appendThrowable(out, cause, prefix = "Caused by: ")
            cause = cause.cause
            depth++
        }
        return out.toString().take(MAX_CHARS)
    }

    private fun appendThrowable(out: StringBuilder, error: Throwable, prefix: String) {
        if (out.length >= MAX_CHARS) return
        out.append(prefix).append(error.javaClass.name)
        error.stackTrace.take(MAX_FRAMES).forEach { frame ->
            if (out.length >= MAX_CHARS) return
            out.append("\n\tat ")
                .append(frame.className)
                .append('.')
                .append(frame.methodName)
                .append('(')
            if (frame.fileName != null) {
                out.append(frame.fileName)
                if (frame.lineNumber >= 0) out.append(':').append(frame.lineNumber)
            } else {
                out.append("Unknown Source")
            }
            out.append(')')
        }
    }
}
