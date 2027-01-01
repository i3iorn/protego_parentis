package dev.schrammel.protego_parentis.sync

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class RealtimeSyncServiceFailureTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `a failure recorded after an intentional stop does not count toward the stream window`() {
        val controller = Robolectric.buildService(RealtimeSyncService::class.java).create()
        val service = controller.get()
        controller.destroy() // sets stopped and disconnects the stream

        service.noteStreamFailure(RuntimeException("socket closed by onDestroy"))

        val snapshot = SyncHealthCheck(context).snapshot(SyncHealthCheck.Stage.STREAM)
        assertEquals("intentional stop must not record a stream failure", 0L, snapshot.failed)
    }
}
