package dev.schrammel.protego_parentis.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM test for [decryptFailuresDominate] and friends, needing no Android framework. */
class SyncHealthCheckTest {

    @Test
    fun `enough failures outnumber successes by more than the dominance ratio`() {
        assertTrue(decryptFailuresDominate(succeeded = 0, failed = 10))
        assertTrue(decryptFailuresDominate(succeeded = 3, failed = 10))
        assertTrue(decryptFailuresDominate(succeeded = 1, failed = 10))
    }

    @Test
    fun `the generalised rule the other stages use agrees with the decrypt one`() {
        assertTrue(failuresDominate(succeeded = 0, failed = 10))
        assertFalse(failuresDominate(succeeded = 30, failed = 10))
        assertFalse(failuresDominate(succeeded = 0, failed = 9))
    }

    @Test
    fun `a bare minority of failures does not dominate`() {
        assertFalse(decryptFailuresDominate(succeeded = 100, failed = 10))
        assertFalse(decryptFailuresDominate(succeeded = 30, failed = 10))
    }

    @Test
    fun `exactly three times as many failures is not enough (strictly greater)`() {
        assertFalse(decryptFailuresDominate(succeeded = 3, failed = 9))
    }

    @Test
    fun `too few failures to be meaningful`() {
        assertFalse(decryptFailuresDominate(succeeded = 0, failed = 9))
        assertFalse(decryptFailuresDominate(succeeded = 0, failed = 0))
    }

    @Test
    fun `a success is stale only once the age passes the limit`() {
        val day = 24L * 60 * 60 * 1000
        assertFalse(successIsStale(lastSuccessMillis = 0, nowMillis = day, maxAgeMillis = day))
        assertTrue(successIsStale(lastSuccessMillis = 0, nowMillis = day + 1, maxAgeMillis = day))
        assertFalse(successIsStale(lastSuccessMillis = 500, nowMillis = 500, maxAgeMillis = 0))
    }
}
