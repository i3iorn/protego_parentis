package dev.schrammel.protego_parentis.glucose

import dev.schrammel.protego_parentis.model.GlucoseReading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.OutputStream
import java.net.ServerSocket
import java.time.Instant
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** Status, size and error mapping of [NightscoutClient] via the #308 fetch seam. */
@RunWith(RobolectricTestRunner::class)
class NightscoutClientTest {

    private val readingBody =
        """[{"type":"sgv","sgv":112,"date":1790000000000},{"type":"cal","sgv":1,"date":1790000005000}]"""

    private fun clientReturning(code: Int, body: String = "", onUrl: (String) -> Unit = {}): NightscoutClient =
        NightscoutClient("https://ns.example.org", "reader secret", { url ->
            onUrl(url)
            RawResponse(code, body)
        })

    @Test
    fun `200 with sensor readings returns the newest sgv reading and passes the token as query`() {
        var seenUrl = ""
        val result = clientReturning(200, readingBody) { seenUrl = it }.latestReading()

        assertEquals(NightscoutClient.Result.Read(GlucoseReading(112, Instant.ofEpochMilli(1_790_000_000_000L))), result)
        assertTrue("token must ride as query param", seenUrl.contains("token=reader+secret") || seenUrl.contains("token=reader%20secret"))
        assertFalse("userinfo token form must not be used", seenUrl.contains("reader secret@") || seenUrl.contains("reader+secret@"))
    }

    @Test
    fun `200 with an empty list is NO_READINGS`() {
        assertEquals(
            NightscoutClient.Result.Failed(NightscoutProblem.NO_READINGS),
            clientReturning(200, "[]").latestReading(),
        )
    }

    @Test
    fun `401 and 403 are NOT_ALLOWED while 500 and other codes are UNREACHABLE`() {
        assertEquals(
            NightscoutClient.Result.Failed(NightscoutProblem.NOT_ALLOWED),
            clientReturning(401).latestReading(),
        )
        assertEquals(
            NightscoutClient.Result.Failed(NightscoutProblem.NOT_ALLOWED),
            clientReturning(403).latestReading(),
        )
        assertEquals(
            NightscoutClient.Result.Failed(NightscoutProblem.UNREACHABLE),
            clientReturning(500).latestReading(),
        )
        assertEquals(
            NightscoutClient.Result.Failed(NightscoutProblem.UNREACHABLE),
            clientReturning(404).latestReading(),
        )
    }

    @Test
    fun `a redirect status is refused rather than followed`() {
        assertEquals(
            NightscoutClient.Result.Failed(NightscoutProblem.UNREACHABLE),
            clientReturning(302, "redirect body").latestReading(),
        )
    }

    @Test
    fun `an oversize body fails UNREACHABLE rather than being parsed`() {
        val huge = "[{\"type\":\"sgv\",\"sgv\":120,\"date\":1790000000000}]" + " ".repeat(65 * 1024)
        assertEquals(
            NightscoutClient.Result.Failed(NightscoutProblem.UNREACHABLE),
            clientReturning(200, huge).latestReading(),
        )
    }

    @Test
    fun `a throwing transport is UNREACHABLE and units parses status json`() {
        val failing = NightscoutClient("https://ns.example.org", "tok", { throw java.net.SocketTimeoutException("slow") })
        assertEquals(NightscoutClient.Result.Failed(NightscoutProblem.UNREACHABLE), failing.latestReading())

        val withUnits = NightscoutClient("https://ns.example.org", "tok", { url ->
            if (url.contains("status.json")) RawResponse(200, """{"settings":{"units":"mmol"}}""") else RawResponse(200, readingBody)
        })
        assertEquals(GlucoseUnit.MMOL_L, withUnits.units())
    }

    @Test
    fun `the default HttpURLConnection transport refuses redirects against a loopback server`() {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val server = ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val redirectHits = AtomicInteger(0)
        val acceptThread = Thread {
            try {
                while (!server.isClosed) {
                    val socket = server.accept()
                    Thread {
                        socket.use { s ->
                            val output: OutputStream = s.getOutputStream()
                            val reader = s.getInputStream().bufferedReader(java.nio.charset.StandardCharsets.US_ASCII)
                            val requestLine = reader.readLine() ?: return@use
                            val path = requestLine.split(" ").getOrElse(1) { "" }
                            // Drain headers so the client can finish writing.
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            requests.add(path)
                            val body = readingBody.toByteArray(Charsets.UTF_8)
                            val head = if (path.startsWith("/redirect")) {
                                redirectHits.incrementAndGet()
                                "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:${server.localPort}/api/v1/entries/sgv.json\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            } else {
                                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                            }
                            output.write(head.toByteArray(Charsets.US_ASCII))
                            if (!path.startsWith("/redirect")) output.write(body)
                            output.flush()
                        }
                    }.start()
                }
            } catch (_: Exception) {
                // Server closed at the end of the test.
            }
        }
        acceptThread.isDaemon = true
        acceptThread.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.localPort}"
            // Direct hit works.
            assertEquals(
                NightscoutClient.Result.Read(GlucoseReading(112, Instant.ofEpochMilli(1_790_000_000_000L))),
                NightscoutClient(baseUrl, "tok").latestReading(),
            )
            // Redirect target returns a body that would parse — only NOT following it proves the rule.
            val redirected = NightscoutClient("$baseUrl/redirect", "tok")
            assertEquals(NightscoutClient.Result.Failed(NightscoutProblem.UNREACHABLE), redirected.latestReading())
        } finally {
            server.close()
        }
    }
}
