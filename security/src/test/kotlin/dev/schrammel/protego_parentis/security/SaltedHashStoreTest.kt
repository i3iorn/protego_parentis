package dev.schrammel.protego_parentis.security

import android.content.Context
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * The storage contract both credentials rely on: a credential exists only when
 * both halves do, and clearing takes both or neither.
 */
@RunWith(RobolectricTestRunner::class)
class SaltedHashStoreTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun store(fileName: String = "salted_hash_test") =
        SaltedHashStore(context, fileName, "salt", "hash")

    @Test
    fun `both halves read back exactly as written`() {
        val store = store()
        val salt = ByteArray(16) { it.toByte() }
        val hash = ByteArray(32) { (it * 7).toByte() }

        store.write(salt, hash)

        assertTrue(store.isSet)
        assertArrayEquals(salt, store.salt())
        assertArrayEquals(hash, store.hash())
    }

    @Test
    fun `a salt without its hash is not a credential`() {
        context.getSharedPreferences("salted_hash_half", Context.MODE_PRIVATE)
            .edit()
            .putString("salt", "AQID")
            .commit()

        assertFalse(store("salted_hash_half").isSet)
    }

    @Test
    fun `clearing removes both halves and reports whether anything was there`() {
        val store = store("salted_hash_clear")
        store.write(ByteArray(16), ByteArray(32))

        assertTrue(store.clear())
        assertFalse(store.isSet)
        assertFalse(store.clear())
    }
}
