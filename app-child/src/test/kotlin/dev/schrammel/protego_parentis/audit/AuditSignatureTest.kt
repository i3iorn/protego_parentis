package dev.schrammel.protego_parentis.audit

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.security.Key
import java.security.Provider
import java.security.spec.AlgorithmParameterSpec
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.MacSpi

/**
 * No Android Keystore exists in this test environment — the same is true of
 * a real device with a keystore that refuses (see [SecretVault]'s own doc
 * comment for when that happens). Either way, #84's signing is meant to
 * degrade rather than crash: an unsigned entry falls back to the plain hash
 * chain exactly as if this feature did not exist, never to a failed build or
 * a lost history entry.
 */
class AuditSignatureTest {

    private val field = AuditSignature::class.java.getDeclaredField("mac").apply { isAccessible = true }

    @After
    fun tearDown() {
        field.set(AuditSignature, null)
    }

    @Test
    fun `signing without a usable keystore returns null rather than throwing`() {
        assertNull(AuditSignature.sign("anything"))
    }

    @Test
    fun `concurrent signing serialises doFinal instead of sharing a live Mac`() {
        val fake = TestMac(ConcurrentSpi()).apply {
            init(javax.crypto.spec.SecretKeySpec(ByteArray(32), "HmacSHA256"))
        }
        field.set(AuditSignature, fake)
        val pool = Executors.newFixedThreadPool(8)
        val ready = CountDownLatch(8)
        val go = CountDownLatch(1)
        try {
            val futures = (1..8).map { index ->
                pool.submit<String?> {
                    ready.countDown()
                    go.await(5, TimeUnit.SECONDS)
                    AuditSignature.sign("entry-$index")
                }
            }
            ready.await(5, TimeUnit.SECONDS)
            go.countDown()

            futures.forEach { future ->
                val signature = future.get(5, TimeUnit.SECONDS)
                assertNotNull("a concurrent sign must not fail", signature)
                assertEquals("00".repeat(32), signature)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private class ConcurrentSpi : MacSpi() {
        private val active = AtomicInteger()

        override fun engineGetMacLength(): Int = 32
        override fun engineInit(key: Key?, params: AlgorithmParameterSpec?) = Unit
        override fun engineUpdate(input: Byte) = Unit
        override fun engineUpdate(input: ByteArray?, offset: Int, len: Int) = Unit
        override fun engineReset() = Unit

        override fun engineDoFinal(): ByteArray {
            val now = active.incrementAndGet()
            if (now > 1) {
                active.decrementAndGet()
                throw IllegalStateException("MAC not initialized")
            }
            try {
                Thread.sleep(25)
                return ByteArray(32)
            } finally {
                active.decrementAndGet()
            }
        }
    }

    private class TestProvider : Provider("test", 1.0, "test")

    private class TestMac(spi: MacSpi) : Mac(spi, TestProvider(), "HmacSHA256")
}
