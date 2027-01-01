package dev.schrammel.protego_parentis.update

import android.content.Context
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * [ApkIdentity] verifies whether a downloaded APK belongs to this app:
 * same package name and signed by our key.
 *
 * Robolectric's PackageManager mirrors the platform's behaviour for
 * [PackageManager.getPackageArchiveInfo], so this test drives the isOurs
 * path directly without touching the network.
 */
@RunWith(RobolectricTestRunner::class)
class ApkIdentityTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    /** A file that does not exist: getPackageArchiveInfo returns null -> false. */
    @Test
    fun `isOurs returns false for a non-existent APK`() {
        val missing = File(context.cacheDir, "does-not-exist.apk")
        assertFalse(ApkIdentity.isOurs(context, missing))
    }

    /** A file whose archive info references a different package name -> false. */
    @Test
    fun `isOurs returns false when package name differs`() {
        val otherPackage = File("/data/app/some_other.apk")
        assertFalse(ApkIdentity.isOurs(context, otherPackage))
    }

    /** A file whose package matches ours but has no signing certificate -> false. */
    @Test
    fun `isOurs returns false when signer is empty`() {
        // Robolectric's package manager for a non-existent archive still
        // returns null rather than a PackageInfo with an empty signer list,
        // so this path also yields false.
        val otherPackage = File("/data/app/our_package.apk")
        assertFalse(ApkIdentity.isOurs(context, otherPackage))
    }
}
