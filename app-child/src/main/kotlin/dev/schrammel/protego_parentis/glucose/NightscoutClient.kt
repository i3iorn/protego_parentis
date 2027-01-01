package dev.schrammel.protego_parentis.glucose

import android.util.Log
import dev.schrammel.protego_parentis.model.GlucoseReading
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** One raw HTTP reply from a Nightscout server, before status mapping. */
internal data class RawResponse(val code: Int, val body: String = "")

/**
 * The two reads the app makes from a Nightscout server, with a read-only
 * token passed as `?token=`, the form Nightscout still accepts
 * (`https://token@host` stopped working in 2024).
 *
 * Blocking: call off the main thread. Never logs a URL, since the token is
 * in it.
 *
 * [transport] is the HTTP seam (#308): production passes none and gets the
 * HttpURLConnection implementation below (redirects refused, 10s timeouts,
 * 64 KB stream cap); tests pass a fake `(url) -> RawResponse` to exercise
 * status and size mapping.
 */
internal class NightscoutClient(
    private val baseUrl: String,
    private val token: String,
    private val transport: (url: String) -> RawResponse = { url -> httpGet(url) },
) {

    sealed interface Result {
        data class Read(val reading: GlucoseReading) : Result
        data class Failed(val problem: NightscoutProblem) : Result
    }

    fun latestReading(): Result {
        val body = when (val response = get("/api/v1/entries/sgv.json?count=$ENTRIES")) {
            is Response.Body -> response.text
            is Response.Error -> return Result.Failed(response.problem)
        }
        val reading = NightscoutParser.latestReading(body) ?: return Result.Failed(NightscoutProblem.NO_READINGS)
        return Result.Read(reading)
    }

    fun units(): GlucoseUnit? = (get("/api/v1/status.json") as? Response.Body)?.let { NightscoutParser.units(it.text) }

    private sealed interface Response {
        data class Body(val text: String) : Response
        data class Error(val problem: NightscoutProblem) : Response
    }

    private fun get(pathAndQuery: String): Response = runCatching {
        val separator = if ('?' in pathAndQuery) '&' else '?'
        val url = "$baseUrl$pathAndQuery${separator}token=${URLEncoder.encode(token, "UTF-8")}"
        val raw = transport(url)
        when {
            raw.code in 200..299 -> {
                if (raw.body.toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
                    Response.Error(NightscoutProblem.UNREACHABLE)
                } else {
                    Response.Body(raw.body)
                }
            }
            raw.code == 401 || raw.code == 403 -> Response.Error(NightscoutProblem.NOT_ALLOWED)
            // Includes 3xx: transport is set not to follow redirects, so a
            // redirect is a refusal here rather than a detour with the token.
            else -> Response.Error(NightscoutProblem.UNREACHABLE)
        }
    }.getOrElse {
        Log.d(TAG, "Nightscout request failed: ${it.javaClass.simpleName}")
        Response.Error(NightscoutProblem.UNREACHABLE)
    }

    private companion object {
        const val TAG = "DementorGlucose"
        const val ENTRIES = 3
        const val MAX_BYTES = 64 * 1024
        const val TIMEOUT_MILLIS = 10_000

        fun httpGet(url: String): RawResponse {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                // A redirect could only lead somewhere the token wasn't meant for.
                instanceFollowRedirects = false
                connectTimeout = TIMEOUT_MILLIS
                readTimeout = TIMEOUT_MILLIS
                setRequestProperty("Accept", "application/json")
            }
            try {
                val code = connection.responseCode
                return RawResponse(code, if (code in 200..299) readCapped(connection) else "")
            } finally {
                connection.disconnect()
            }
        }

        /** Bounded, so a misbehaving server can't hand the enforcement process a huge body. */
        fun readCapped(connection: HttpURLConnection): String {
            val bytes = connection.inputStream.use { stream ->
                val buffer = ByteArray(MAX_BYTES + 1)
                var total = 0
                while (total < buffer.size) {
                    val read = stream.read(buffer, total, buffer.size - total)
                    if (read < 0) break
                    total += read
                }
                require(total <= MAX_BYTES) { "response too large" }
                buffer.copyOf(total)
            }
            return String(bytes, Charsets.UTF_8)
        }
    }
}
