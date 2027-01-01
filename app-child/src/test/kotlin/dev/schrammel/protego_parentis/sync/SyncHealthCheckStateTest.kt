package dev.schrammel.protego_parentis.sync

import android.content.Context
import dev.schrammel.protego_parentis.diagnostics.Diagnostics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.Instant
import kotlin.time.Duration.Companion.hours

@RunWith(RobolectricTestRunner::class)
class SyncHealthCheckStateTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private fun health() = SyncHealthCheck(context)

    @Before
    fun setUp() {
        health().reset()
        Diagnostics.clear(context)
    }

    private fun alerts(event: String): Int =
        Diagnostics.raw(context).lines().count { it.split('|').getOrNull(1) == event }

    @Test
    fun `a full window halves both success and failure counters`() {
        repeat(99) { health().record(SyncHealthCheck.Stage.PUBLISH, success = true) }
        assertEquals(SyncHealthCheck.Snapshot(99, 0), health().snapshot(SyncHealthCheck.Stage.PUBLISH))

        health().record(SyncHealthCheck.Stage.PUBLISH, success = false)

        assertEquals(SyncHealthCheck.Snapshot(49, 0), health().snapshot(SyncHealthCheck.Stage.PUBLISH))
    }

    @Test
    fun `dominant failures alert once and recovery allows a later alert`() {
        val stage = SyncHealthCheck.Stage.POLL
        repeat(10) { health().record(stage, success = false) }
        repeat(10) { health().record(stage, success = false) }
        assertEquals("still dominant: must not alert repeatedly", 1, alerts(stage.alert.name))

        // failed=20; 7 successes makes 20 > 21 false, clearing the flag.
        repeat(7) { health().record(stage, success = true) }
        repeat(10) { health().record(stage, success = false) }

        assertEquals("a fresh regression after recovery must alert again", 2, alerts(stage.alert.name))
    }

    @Test
    fun `stages keep separate counters and last-success timestamps`() {
        health().record(SyncHealthCheck.Stage.POLL, success = false)
        assertNull("a failure must not stamp lastSuccessAt", health().lastSuccessAt(SyncHealthCheck.Stage.POLL))

        health().record(SyncHealthCheck.Stage.POLL, success = true)
        val pollSuccess = health().lastSuccessAt(SyncHealthCheck.Stage.POLL)
        health().record(SyncHealthCheck.Stage.STREAM, success = true)

        assertTrue(pollSuccess != null)
        assertEquals(pollSuccess, health().lastSuccessAt(SyncHealthCheck.Stage.POLL))
        assertEquals(SyncHealthCheck.Snapshot(1, 1), health().snapshot(SyncHealthCheck.Stage.POLL))
        assertEquals(SyncHealthCheck.Snapshot(1, 0), health().snapshot(SyncHealthCheck.Stage.STREAM))
        assertEquals(SyncHealthCheck.Snapshot(0, 0), health().snapshot(SyncHealthCheck.Stage.DECRYPT))
    }

    @Test
    fun `success staleness uses the latest success and ignores a never-attempted stage`() {
        fun healthWithAttempt() = health().apply {
            record(SyncHealthCheck.Stage.PUBLISH, success = false)
            record(SyncHealthCheck.Stage.PUBLISH, success = true)
        }
        val health = healthWithAttempt()
        val last = requireNotNull(health.lastSuccessAt(SyncHealthCheck.Stage.PUBLISH))

        assertFalse(health.isStale(SyncHealthCheck.Stage.DECRYPT, 6.hours, last.plusMillis(24 * 60 * 60 * 1000L)))
        assertFalse(health.isStale(SyncHealthCheck.Stage.PUBLISH, 6.hours, last.plusMillis(6 * 60 * 60 * 1000L)))
        assertTrue(health.isStale(SyncHealthCheck.Stage.PUBLISH, 6.hours, last.plusMillis(6 * 60 * 60 * 1000L + 1)))
    }

    @Test
    fun `reset clears counters timestamps and alert flags for every stage`() {
        SyncHealthCheck.Stage.entries.forEach { stage ->
            repeat(10) { health().record(stage, success = false) }
            health().record(stage, success = true)
        }
        val before = alerts(SyncHealthCheck.Stage.DECRYPT.alert.name)
        assertEquals(1, before)

        health().reset()

        SyncHealthCheck.Stage.entries.forEach { stage ->
            assertEquals(SyncHealthCheck.Snapshot(0, 0), health().snapshot(stage))
            assertNull(health().lastSuccessAt(stage))
        }
        repeat(10) { health().record(SyncHealthCheck.Stage.DECRYPT, success = false) }
        assertEquals("flag must not survive reset", 2, alerts(SyncHealthCheck.Stage.DECRYPT.alert.name))
    }
}
