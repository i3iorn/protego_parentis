package dev.schrammel.protego_parentis.ui

import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.RosterStore
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.Vouch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class BonusActivityRemoteTargetTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        RoleStore(context).choose(DeviceRole.PARENT)
        RosterStore(context).enrol(
            Vouch(id = DeviceId("A"), name = "Alice", role = SyncRole.CHILD, publicKey = "key"),
        )
    }

    @After
    fun tearDown() {
        RosterStore(context).forgetAll()
        RoleStore(context).choose(DeviceRole.CHILD)
    }

    private fun activity(childId: DeviceId?) =
        Robolectric.buildActivity(
            BonusActivity::class.java,
            BonusActivity.intent(context, childId),
        ).setup().get()

    @Test
    fun `an explicit target resolves when that child is still enrolled`() {
        assertEquals(DeviceId("A"), activity(DeviceId("A")).targetChild)
    }

    @Test
    fun `a stale explicit target does not fall back to another child`() {
        assertNull(activity(DeviceId("REMOVED")).targetChild)
    }
}
