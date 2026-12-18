package dev.schrammel.protego_parentis.dpc

import dev.schrammel.protego_parentis.AppRegistry
import dev.schrammel.protego_parentis.enforcement.BlockingVpnService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * The Android seam of the block-tunnel rebuild (WF-4). A `VpnService` fixes its
 * captured app list at `establish()` and the platform has no call to change it
 * in place, so the reconciler's only lever is to start the service again — and
 * this pins that the adapter actually does so, rather than reporting success
 * while doing nothing.
 */
@RunWith(RobolectricTestRunner::class)
class AndroidDevicePolicyPortTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `restarting the blocking VPN starts the tunnel service again`() {
        AppRegistry.install(context)
        val port = AndroidDevicePolicyPort(context)

        assertTrue(port.restartBlockingVpn())

        val started = shadowOf(context).nextStartedService
        assertEquals(BlockingVpnService::class.java.name, started?.component?.className)
    }
}
