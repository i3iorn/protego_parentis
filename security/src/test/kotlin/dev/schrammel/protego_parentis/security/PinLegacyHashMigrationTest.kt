package dev.schrammel.protego_parentis.security

import android.content.Context
import java.security.MessageDigest
import java.util.Base64
import kotlin.time.Duration.Companion.minutes
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Regression tests for the lockout caused by commit 5c07ed5 ("SEC-3"), which
 * raised PinHash iterations 150_000 -> 1_200_000 and RecoveryCode iterations
 * 500_000 -> 1_200_000 while SaltedHashStore stores only salt and hash.
 */
@RunWith(RobolectricTestRunner::class)
class PinLegacyHashMigrationTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() = cleanPrefs()

    @After
    fun tearDown() = cleanPrefs()

    private fun cleanPrefs() {
        context.getSharedPreferences("security", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("pin_attempts", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun pbkdf2(raw: String, salt: ByteArray, iterations: Int): ByteArray =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(raw.toCharArray(), salt, iterations, 256)).encoded

    private fun seedPinHash(pin: String, iterations: Int): Pair<ByteArray, ByteArray> {
        val salt = ByteArray(16) { (it + 7).toByte() }
        val hash = pbkdf2(pin, salt, iterations)
        context.getSharedPreferences("security", Context.MODE_PRIVATE).edit()
            .putString("pin_salt", Base64.getEncoder().encodeToString(salt))
            .putString("pin_hash", Base64.getEncoder().encodeToString(hash))
            .commit()
        return salt to hash
    }

    private fun readPinPair(): Pair<ByteArray, ByteArray>? {
        val p = context.getSharedPreferences("security", Context.MODE_PRIVATE)
        val s = p.getString("pin_salt", null) ?: return null
        val h = p.getString("pin_hash", null) ?: return null
        return Base64.getDecoder().decode(s) to Base64.getDecoder().decode(h)
    }

    private fun seedRecoveryHash(code: String, iterations: Int): Pair<ByteArray, ByteArray> {
        val canonical = RecoveryCode.normalize(code) ?: error("bad test code")
        val salt = ByteArray(16) { (it + 19).toByte() }
        val hash = pbkdf2(canonical, salt, iterations)
        context.getSharedPreferences("security", Context.MODE_PRIVATE).edit()
            .putString("recovery_salt", Base64.getEncoder().encodeToString(salt))
            .putString("recovery_hash", Base64.getEncoder().encodeToString(hash))
            .commit()
        return salt to hash
    }

    private fun readRecoveryHashB64(): String? =
        context.getSharedPreferences("security", Context.MODE_PRIVATE).getString("recovery_hash", null)

    @Test
    fun `pin hashed at legacy 150000 iterations verifies and is upgraded on disk to 1200000`() {
        val pin = "4829"
        val (_, legacyHash) = seedPinHash(pin, 150_000)
        val lock = PinLock(context)
        assertTrue(lock.isSet)

        assertTrue("legacy PIN set before update must verify after update", lock.verify(pin))

        val (upgradedSalt, upgradedHash) = requireNotNull(readPinPair())
        assertFalse("stored hash must be replaced on upgrade", legacyHash.contentEquals(upgradedHash))
        // Stored hash now matches only the current 1_200_000 cost, with fresh salt:
        assertTrue(MessageDigest.isEqual(pbkdf2(pin, upgradedSalt, 1_200_000), upgradedHash))
        assertFalse(MessageDigest.isEqual(pbkdf2(pin, upgradedSalt, 150_000), upgradedHash))

        // Second login works straight away on current cost:
        assertTrue(lock.verify(pin))
    }

    @Test
    fun `short legacy 4-digit PIN still verifies because min length applies only to setting`() {
        seedPinHash("1234", 150_000)
        assertTrue(PinLock(context).verify("1234"))
    }

    @Test
    fun `wrong pin never rewrites legacy hash and fails verification`() {
        val (seedSalt, seedHash) = seedPinHash("4821", 150_000)
        val lock = PinLock(context)
        assertFalse(lock.verify("0000"))
        assertFalse(lock.verify("4822"))
        val (afterSalt, afterHash) = requireNotNull(readPinPair())
        assertTrue(seedSalt.contentEquals(afterSalt))
        assertTrue(seedHash.contentEquals(afterHash))
    }

    @Test
    fun `current cost PIN login leaves salt and hash untouched`() {
        val lock = PinLock(context)
        lock.set("987654")
        val before = readPinPair()
        assertTrue(lock.verify("987654"))
        val after = readPinPair()
        assertTrue(before!!.first.contentEquals(after!!.first))
        assertTrue(before.second.contentEquals(after.second))
    }

    @Test
    fun `upgrading PIN hash does not touch stored recovery code`() {
        seedPinHash("4821", 150_000)
        val shownCode = RecoveryCode(context).rotate()
        val recoveryHashBefore = readRecoveryHashB64()

        assertTrue(PinLock(context).verify("4821"))
        assertEquals(recoveryHashBefore, readRecoveryHashB64())
        assertTrue(RecoveryCode(context).verify(shownCode))
    }

    @Test
    fun `recovery code hashed at legacy 500000 iterations verifies keeps same code and upgrades`() {
        // Use a canonical code from generator so alphabet/length always valid:
        // Build a known valid 16-char Crockford code deterministically via display(rotate)-style alphabet:
        val rawCode = SAMPLE_CODE
        val shownWithDashes = rawCode.chunked(4).joinToString("-")
        seedRecoveryHash(rawCode, 500_000)
        val legacyHashB64 = readRecoveryHashB64()

        val store = RecoveryCode(context)
        // Mix case and use grouping dashes — normalisation must still match:
        assertTrue("legacy recovery code must unlock after update", store.verify(shownWithDashes.lowercase()))

        val upgradedB64 = readRecoveryHashB64()
        assertNotEquals("recovery hash must be upgraded on disk", legacyHashB64, upgradedB64)
        assertEquals(dev.schrammel.protego_parentis.model.Defaults.RECOVERY_CODE_LENGTH, SAMPLE_CODE.length)
        assertTrue("same recovery code (not a new random one) still verifies after upgrade", store.verify(shownWithDashes))
        // Second call reads upgraded hash (still true):
        assertTrue(store.verify(shownWithDashes))
        assertFalse(store.verify("0000000000000000"))
    }

    @Test
    fun `malformed recovery code returns false cleanly instead of throwing`() {
        seedRecoveryHash(SAMPLE_CODE, 500_000)
        assertFalse(RecoveryCode(context).verify("short"))
        assertFalse(RecoveryCode(context).verify("IIIIIIIIIIIIIIII"))
    }

    @Test
    fun `pin lockout never exceeds ten minutes even after many failures`() {
        val attempts = PinAttempts(context)
        repeat(50) { attempts.recordFailure() }
        assertTrue(attempts.isLockedOut)
        assertTrue(
            "max lockout must be <= 10 minutes, got ${attempts.lockoutRemaining()}",
            attempts.lockoutRemaining() <= 10.minutes,
        )
        attempts.recordSuccess()
        assertFalse(attempts.isLockedOut)
    }

    private companion object {
        // 16 valid Crockford base-32 characters (length matches Defaults.RECOVERY_CODE_LENGTH = 16):
        const val SAMPLE_CODE = "ABCDEFGHJKMNPQRS"
    }
}
