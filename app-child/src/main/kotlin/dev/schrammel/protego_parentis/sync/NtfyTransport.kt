package dev.schrammel.protego_parentis.sync

import android.util.Base64
import android.util.Log
import dev.schrammel.protego_parentis.sync.core.PollBatch
import dev.schrammel.protego_parentis.sync.core.PollCursor
import dev.schrammel.protego_parentis.sync.core.FamilyTransport
import dev.schrammel.protego_parentis.sync.core.TransportFailureKind
import dev.schrammel.protego_parentis.sync.core.TransportKind
import dev.schrammel.protego_parentis.sync.core.TransportResult
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.time.Instant
import java.util.concurrent.TimeUnit
import dev.schrammel.protego_parentis.sync.core.MessageCrypto

/**
 * Carries a family's messages over an ntfy topic.
 *
 * Deliberately thin, and deliberately unaware of what it is carrying: bodies are
 * already-sealed envelopes from `MessageCrypto`. The server is treated as a dumb
 * relay that can read nothing and is trusted with nothing.
 *
 * Polling rather than a streaming subscription. A held-open connection on a
 * child's phone is a battery and reconnection problem, and the app already wakes
 * on a schedule for enforcement — piggybacking on that is far simpler than
 * managing a socket across doze, network changes and process death.
 *
 * Every call blocks; callers must be off the main thread.
 */
class NtfyTransport(
    private val serverUrl: String,
    private val topic: String,
    private val credentials: NtfyCredentials = NtfyCredentials.None,
) : FamilyTransport {

    override val kind: TransportKind = TransportKind.NTFY

    override val maxEnvelopeChars: Int = MAX_ENVELOPE_CHARS

    /** Publishes one already-encrypted envelope. */
    override fun publish(envelope: String): TransportResult<Unit> = try {
        val connection = open("$serverUrl/$topic", method = "POST")
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "text/plain")
        // ntfy would otherwise try to render our ciphertext as a notification
        // title on any device that happens to be subscribed with its own app.
        connection.setRequestProperty("X-Title", "Dementor Watch")
        connection.outputStream.use { it.write(envelope.toByteArray(Charsets.UTF_8)) }

        val code = connection.responseCode
        record(connection, code, phase = "publish")
        connection.disconnect()

        if (code in 200..299) {
            TransportResult.Ok(Unit)
        } else {
            TransportResult.Failed("server returned $code", TransportFailureKind.HTTP_ERROR, code)
        }
    } catch (e: Exception) {
        // Offline is the normal case, not an error worth shouting about.
        Log.d(TAG, "Publish failed", e)
        recordException(e, "publish")
        TransportResult.Failed(e.message ?: "could not reach the server", classify(e))
    }

    /**
     * Fetches envelopes published since [since].
     *
     * Uses ntfy's poll mode, which returns everything available and closes rather
     * than streaming. Anything that is not a message body we recognise is skipped
     * — the topic is public and will contain other traffic.
     */
    override fun poll(since: Instant): TransportResult<List<String>> =
        when (val r = pollBatch(PollCursor(sinceTimeSeconds = since.epochSecond))) {
            is TransportResult.Failed -> r
            is TransportResult.Ok -> TransportResult.Ok(r.value.envelopes)
        }

    override fun pollBatch(cursor: PollCursor): TransportResult<PollBatch> = try {
        val sinceParam = cursor.afterMessageId?.takeIf(String::isNotBlank)?.let {
            java.net.URLEncoder.encode(it, "UTF-8")
        } ?: (cursor.sinceTimeSeconds ?: 0L).coerceAtLeast(0L).toString()
        val connection = open("$serverUrl/$topic/json?poll=1&since=$sinceParam", method = "GET")

        val code = connection.responseCode
        if (code !in 200..299) {
            record(connection, code, phase = "poll")
            connection.disconnect()
            TransportResult.Failed("server returned $code", TransportFailureKind.HTTP_ERROR, code)
        } else {
            val serverTimeSeconds = parseServerTimeSeconds(connection.getHeaderField("Date"))
            val serverTruncated = "true".equals(connection.getHeaderField("X-Messages-Truncated"), ignoreCase = true)
            val batch = connection.inputStream.bufferedReader().use { reader ->
                readPollBatch(reader, serverTruncated = serverTruncated, serverTimeSeconds = serverTimeSeconds)
            }
            record(connection, code, phase = "poll", body = "")
            connection.disconnect()
            TransportResult.Ok(batch)
        }
    } catch (e: Exception) {
        Log.d(TAG, "Poll failed", e)
        recordException(e, "poll")
        TransportResult.Failed(e.message ?: "could not reach the server", classify(e))
    }

    private fun parseServerTimeSeconds(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            java.time.ZonedDateTime.parse(raw, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant().epochSecond
        }.getOrNull()
    }

    /** Sorts a caught exception into one of the handful of kinds worth telling apart. */
    private fun classify(e: Exception): TransportFailureKind = when (e) {
        is SocketTimeoutException -> TransportFailureKind.TIMEOUT
        is UnknownHostException -> TransportFailureKind.UNREACHABLE
        else -> TransportFailureKind.OTHER
    }

    /**
     * Keeps the last response for the backend screen's "last server response"
     * view — see [LastServerResponse] for why. Never reads a 2xx body (a poll's
     * body can be enormous and its status says enough) and never stores an
     * Authorization header.
     */
    private fun record(
        connection: HttpURLConnection,
        code: Int,
        phase: String,
        body: String? = null,
    ) {
        val resolved = body ?: readBody(connection, code)
        LastServerResponse.record(
            LastServerResponse.Snapshot(
                at = Instant.now(),
                request = "${connection.requestMethod} ${connection.url}",
                status = code,
                headers = LastServerResponse.formatHeaders(connection.headerFields.orEmpty()),
                body = resolved,
                phase = phase,
            ),
        )
    }

    private fun recordException(e: Exception, phase: String) {
        LastServerResponse.record(
            LastServerResponse.Snapshot(
                at = Instant.now(),
                request = "$phase $serverUrl/$topic (no response arrived)",
                status = -1,
                headers = "",
                body = "${e.javaClass.simpleName}: ${e.message ?: "no message"}",
                phase = phase,
            ),
        )
    }

    /** Reads at most [LastServerResponse.MAX_BODY_CHARS] of an error body. */
    private fun readBody(connection: HttpURLConnection, code: Int): String = try {
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        stream?.bufferedReader()?.use { reader ->
            val buffer = StringBuilder()
            while (buffer.length < LastServerResponse.MAX_BODY_CHARS) {
                val next = reader.read()
                if (next < 0) break
                buffer.append(next.toChar())
            }
            LastServerResponse.body(buffer.toString())
        } ?: ""
    } catch (_: Exception) {
        ""
    }

    /**
     * ntfy streams newline-delimited JSON; one object per line.
     *
     * Lines longer than a family message could plausibly be are dropped without
     * being parsed. The topic is public and anyone who learns its name can publish
     * to it — they can read nothing, but a single enormous line would otherwise be
     * pulled into memory in full before anything looked at its size.
     *
     * Reads through [readBoundedLine] rather than [BufferedReader.readLine],
     * which has no length limit of its own — it keeps growing its buffer
     * until it finds a line terminator or the stream ends, so the previous
     * "drop anything over [MAX_LINE_CHARS]" filter only ever ran *after* an
     * oversized line was already fully in memory (#252). A line with no
     * terminator at all was bounded only by [TIMEOUT_MILLIS] and whatever
     * fit in that time, not by [MAX_LINE_CHARS]. [readBoundedLine] keeps the
     * buffer itself bounded regardless of how long the line turns out to be.
     *
     * Internal rather than private so a test can drive it directly with a
     * synthetic long line, without standing up a fake server for something
     * that is otherwise pure string handling.
     */
    internal fun readEnvelopes(reader: BufferedReader): List<String> =
        readPollBatch(reader).envelopes

    /** As [readEnvelopes], also carrying the last server message id/time read. */
    internal fun readPollBatch(
        reader: BufferedReader,
        serverTruncated: Boolean = false,
        serverTimeSeconds: Long? = null,
    ): PollBatch {
        val messages = mutableListOf<String>()
        var totalChars = 0
        var lastId: String? = null
        var lastTimeSeconds: Long? = null
        var localTruncated = false

        // Peek one valid message beyond the cap so exactly 200 messages is not
        // misreported as truncated, and when a 201st exists keep the cursor
        // anchored on the 200th INCLUDED message (never the dropped peek) so the
        // next page resumes exactly at that 201st rather than skipping over it.
        while (true) {
            val line = when (val result = readBoundedLine(reader, MAX_LINE_CHARS)) {
                LineResult.EndOfStream -> break
                LineResult.TooLong -> continue
                is LineResult.Ok -> result.line
            }
            if (line.isBlank()) continue
            val json = runCatching { JSONObject(line) }.getOrNull() ?: continue
            if (json.optString(FIELD_EVENT) != EVENT_MESSAGE) continue
            val message = json.optString(FIELD_MESSAGE).takeIf(String::isNotBlank) ?: continue
            if (messages.size >= MAX_MESSAGES_PER_POLL || totalChars + message.length > MAX_POLL_CHARS) {
                localTruncated = true
                break
            }
            totalChars += message.length
            messages += message
            val id = json.optString("id").takeIf(String::isNotBlank)
            if (id != null) lastId = id
            val timeNum = json.opt("time") as? Number
            if (timeNum != null && timeNum.toDouble() > 0.0) {
                lastTimeSeconds = timeNum.toDouble().toLong()
            }
        }
        return PollBatch(
            envelopes = messages,
            lastMessageId = lastId,
            lastMessageTimeSeconds = lastTimeSeconds,
            serverTimeSeconds = serverTimeSeconds,
            truncated = localTruncated || serverTruncated,
        )
    }

    /** What [readBoundedLine] found. */
    private sealed interface LineResult {
        data class Ok(val line: String) : LineResult
        /** A line existed but passed [maxChars] before its terminator. */
        data object TooLong : LineResult
        data object EndOfStream : LineResult
    }

    /**
     * Reads one line, holding at most [maxChars] characters in memory no
     * matter how long the actual line turns out to be — see [readEnvelopes]
     * for why that matters. Once the cap is passed, further characters up to
     * the next `\n` (or the stream ending) are read one at a time and
     * discarded rather than appended, so the line boundary is still found
     * correctly and reading can resume at the next line.
     */
    private fun readBoundedLine(reader: BufferedReader, maxChars: Int): LineResult {
        val builder = StringBuilder()
        var oversized = false
        while (true) {
            val next = reader.read()
            if (next < 0) {
                return when {
                    oversized -> LineResult.TooLong
                    builder.isEmpty() -> LineResult.EndOfStream
                    else -> LineResult.Ok(builder.toString())
                }
            }
            if (next == '\n'.code) {
                // A trailing \r (the common HTTP line ending) is not part of
                // the content.
                if (builder.isNotEmpty() && builder.last() == '\r') builder.setLength(builder.length - 1)
                return if (oversized) LineResult.TooLong else LineResult.Ok(builder.toString())
            }
            if (builder.length < maxChars) builder.append(next.toChar()) else oversized = true
        }
    }

    private fun open(url: String, method: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = TIMEOUT_MILLIS
            readTimeout = TIMEOUT_MILLIS
            // No redirects: a redirect off our configured host would send traffic
            // somewhere we did not choose.
            instanceFollowRedirects = false
            authorizationHeader(credentials)?.let { setRequestProperty("Authorization", it) }
        }

    // Internal rather than private so a test can reference MAX_LINE_CHARS
    // directly instead of duplicating the number.
    internal companion object {
        const val TAG = "DementorSync"

        /**
         * The Authorization header for [credentials], or null to send none.
         *
         * The one place the credential mode becomes a wire header — which is
         * also the only place a mode mix-up (a saved token while the screen
         * says basic, say) turns into publishes a deny-all relay silently
         * drops. Pulled out of [open] so a test can pin the mapping without
         * opening a socket.
         */
        internal fun authorizationHeader(credentials: NtfyCredentials): String? =
            credentials.authorizationHeader()

        val TIMEOUT_MILLIS = TimeUnit.SECONDS.toMillis(15).toInt()

        /** A bound, so a flooded topic cannot exhaust memory on the child's phone. */
        const val MAX_MESSAGES_PER_POLL = 200

        /**
         * The longest line worth reading.
         *
         * The real ceiling is a full app inventory (#85): every launchable app on
         * the phone, package name and label, one JSON object per app, nested
         * inside a signed [dev.schrammel.protego_parentis.sync.core.SyncMessage]
         * and then AES-GCM-sealed and base64'd — two layers of re-encoding on
         * top of the raw list. A phone with a couple hundred apps was clearing
         * the previous 16,384-character bound and having its reply silently
         * dropped right here, with nothing in any log to say so: the picker's
         * "request list" button looked wired up, the child's own Diagnostics
         * showed a normal successful publish, and the list simply never arrived
         * on the parent's side. 256 KiB comfortably covers a phone with several
         * thousand installed apps and is still far below anything that would
         * trouble the heap.
         */
        const val MAX_LINE_CHARS = 262_144

        /** Aggregate character budget for one poll's envelopes. */
        const val MAX_POLL_CHARS = 2 * 1024 * 1024

        /**
         * The budget [dev.schrammel.protego_parentis.sync.core.MessageFragments]
         * is told to keep every published wire message under.
         *
         * ntfy's own default `message-size-limit` is 4,096 bytes; a message
         * over that is not rejected but silently turned into a downloadable
         * attachment instead, which nothing on the reading side of this app
         * ever fetches — the real reason #85 kept resurfacing even after
         * [MAX_LINE_CHARS] was raised, since that only ever guarded how much
         * of an already-delivered message this app was willing to read, not
         * whether the relay delivered it as a message at all. Kept well under
         * 4,096 rather than flush against it: the family's own relay may not
         * be the public server, ntfy's docs call anything near that ceiling
         * "largely untested", and there is still the fragment header itself
         * to leave room for.
         */
        const val MAX_ENVELOPE_CHARS = 3_800

        const val FIELD_EVENT = "event"
        const val FIELD_MESSAGE = "message"
        const val EVENT_MESSAGE = "message"
    }
}
