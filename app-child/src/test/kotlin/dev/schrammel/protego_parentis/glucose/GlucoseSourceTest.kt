package dev.schrammel.protego_parentis.glucose

import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.model.GlucoseReading
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.Instant
import java.util.ArrayDeque
import java.util.concurrent.Executor

/** [GlucoseSource] gap, one-in-flight, keep-old-on-failure and units refresh behaviour (#308). */
@RunWith(RobolectricTestRunner::class)
class GlucoseSourceTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val store: NightscoutStore get() = NightscoutStore(context)
    private val start: Instant = Instant.parse("2026-10-01T12:00:00Z")

    @Before
    fun setUp() {
        GlucoseSource.resetForTest()
        store.clear()
        store.lastAttemptAt = null
        store.lastProblem = null
    }

    @After
    fun tearDown() {
        GlucoseSource.resetForTest()
        store.clear()
        store.lastAttemptAt = null
        store.lastProblem = null
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    /** Robolectric has no keystore, so seed the store file directly (isConfigured reads these two keys). */
    private fun configureNightscout(url: String = "https://ns.example.org") {
        context.getSharedPreferences(NightscoutStore.FILE_NAME, Context.MODE_PRIVATE)
            .edit { putString("url", url); putString("token_sealed", "sealed-in-test") }
    }

    private fun fakeClientFactory(
        responses: MutableList<NightscoutClient.Result>,
        onCall: (() -> Unit)? = null,
        statusBody: String = """{"settings":{"units":"mg/dL"}}""",
        statusCalls: MutableList<Int>? = null,
    ): (String, String) -> NightscoutClient = { url, _ ->
        onCall?.invoke()
        NightscoutClient(url, "test-token", { requestUrl ->
            if (requestUrl.contains("status.json")) {
                statusCalls?.add(1)
                RawResponse(200, statusBody)
            } else {
                val next = if (responses.isEmpty()) responses.lastOrNull() ?: NightscoutClient.Result.Failed(NightscoutProblem.UNREACHABLE) else responses.removeAt(0)
                when (next) {
                    is NightscoutClient.Result.Read ->
                        RawResponse(200, """[{"type":"sgv","sgv":${next.reading.mgdl},"date":${next.reading.at.toEpochMilli()}}]""")
                    is NightscoutClient.Result.Failed -> when (next.problem) {
                        NightscoutProblem.NOT_ALLOWED -> RawResponse(403)
                        NightscoutProblem.NO_READINGS -> RawResponse(200, "[]")
                        NightscoutProblem.UNREACHABLE -> throw java.io.IOException("offline")
                    }
                }
            }
        })
    }

    private fun directExecutor(): Executor = Executor { it.run() }

    @Test
    fun `an unconfigured phone never fetches`() {
        var calls = 0
        GlucoseSource.refreshIfDue(context, start, fakeClientFactory(mutableListOf(), { calls++ }), directExecutor()) { "tok" }
        assertEquals(0, calls)
        assertNull(store.lastAttemptAt)
    }

    @Test
    fun `fetches at most once per four-minute gap even when the fetch fails`() {
        configureNightscout()
        var calls = 0
        val factory = fakeClientFactory(mutableListOf(NightscoutClient.Result.Failed(NightscoutProblem.UNREACHABLE)), { calls++ })

        GlucoseSource.refreshIfDue(context, start, factory, directExecutor()) { "tok" }
        GlucoseSource.refreshIfDue(context, start.plusSeconds(60), factory, directExecutor()) { "tok" }
        assertEquals("a failed fetch still starts the four-minute clock", 1, calls)

        GlucoseSource.refreshIfDue(context, start.plusSeconds(4 * 60), factory, directExecutor()) { "tok" }
        assertEquals(2, calls)
    }

    @Test
    fun `only one fetch runs at a time even after the gap has elapsed`() {
        configureNightscout()
        val queued = ArrayDeque<Runnable>()
        val manualExecutor = Executor { queued.add(it) }
        val factory = fakeClientFactory(mutableListOf(NightscoutClient.Result.Failed(NightscoutProblem.UNREACHABLE)))

        GlucoseSource.refreshIfDue(context, start, factory, manualExecutor) { "tok" }
        assertEquals(1, queued.size)
        assertEquals(start, store.lastAttemptAt)

        // Six minutes later the first fetch is still queued (in flight): no second one starts.
        GlucoseSource.refreshIfDue(context, start.plusSeconds(6 * 60), factory, manualExecutor) { "tok" }
        assertEquals("second fetch must not start while the first is still in flight", 1, queued.size)

        // Once it finishes, the in-flight flag releases and the next due refresh runs.
        queued.removeFirst().run()
        assertEquals("the finished fetch must leave the queue empty", 0, queued.size)
        GlucoseSource.refreshIfDue(context, start.plusSeconds(7 * 60), factory, manualExecutor) { "tok" }
        assertEquals(1, queued.size)
        assertEquals(start.plusSeconds(7 * 60), store.lastAttemptAt)
    }

    @Test
    fun `a failed fetch keeps the previous reading and records the problem`() {
        configureNightscout()
        val old = GlucoseReading(95, start.minusSeconds(600))
        store.latest = old

        val factory = fakeClientFactory(
            mutableListOf(
                NightscoutClient.Result.Failed(NightscoutProblem.NOT_ALLOWED),
                NightscoutClient.Result.Read(GlucoseReading(130, start.plusSeconds(60))),
            ),
        )

        GlucoseSource.fetch(context, start, factory) { "tok" }
        assertEquals("the old reading must stay for staleness to judge", old, store.latest)
        assertEquals(NightscoutProblem.NOT_ALLOWED, store.lastProblem)

        val later = start.plusSeconds(60)
        GlucoseSource.fetch(context, later, factory) { "tok" }
        assertEquals(GlucoseReading(130, later), store.latest)
        assertNull(store.lastProblem)
    }

    @Test
    fun `units are refreshed once a day rather than on every fetch`() {
        configureNightscout()
        val statusCalls = mutableListOf<Int>()
        val factory = fakeClientFactory(
            MutableList(3) { NightscoutClient.Result.Read(GlucoseReading(100, start)) },
            statusCalls = statusCalls,
        )

        GlucoseSource.fetch(context, start, factory) { "tok" }
        GlucoseSource.fetch(context, start.plusSeconds(60 * 60), factory) { "tok" }
        assertEquals("a 2h gap is inside the 24h units window", 1, statusCalls.size)

        GlucoseSource.fetch(context, start.plusSeconds(24 * 60 * 60), factory) { "tok" }
        assertEquals(2, statusCalls.size)
    }
}
