package dev.schrammel.protego_parentis.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM test for [decryptFailuresDominate], which needs no Android framework. */
class SyncHealthCheckTest {

    @Test
    fun `enough failures outnumber successes by more than the dominance ratio`() {
        assertTrue(decryptFailuresDominate(succeeded = 0, failed = 10))
        assertTrue(decryptFailuresDominate(succeeded = 3, failed = 10))
        assertTrue(decryptFailuresDominate(succeeded = 1, failed = 10))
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
}
