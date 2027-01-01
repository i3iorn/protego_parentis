package dev.schrammel.protego_parentis.update

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

class UpdateClientBoundsTest {

    @Test
    fun `an oversized manifest body is rejected before parsing`() {
        val body = ByteArray(MAX_MANIFEST_BYTES + 1)

        assertNull(readBounded(ByteArrayInputStream(body), MAX_MANIFEST_BYTES))
    }

    @Test
    fun `a manifest at the cap is returned intact`() {
        val body = ByteArray(MAX_MANIFEST_BYTES) { it.toByte() }

        assertArrayEquals(body, readBounded(ByteArrayInputStream(body), MAX_MANIFEST_BYTES))
    }

    @Test
    fun `an apk stream larger than the declared size is stopped before writing past the limit`() {
        val out = ByteArrayOutputStream()
        val digest = MessageDigest.getInstance("SHA-256")

        val total = copyWithLimit(
            ByteArrayInputStream(ByteArray(11) { 1 }),
            out,
            digest,
            10,
        )

        assertNull(total)
        assertEquals("no bytes beyond the declared size should be written", 0, out.size())
    }

    @Test
    fun `an apk stream at the declared size copies and hashes`() {
        val bytes = ByteArray(10) { it.toByte() }
        val out = ByteArrayOutputStream()
        val digest = MessageDigest.getInstance("SHA-256")

        val total = copyWithLimit(ByteArrayInputStream(bytes), out, digest, 10)

        assertEquals(10L, total)
        assertArrayEquals(bytes, out.toByteArray())
    }
}
