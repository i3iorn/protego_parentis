package dev.schrammel.protego_parentis.security

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class RoleStoreTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private val roles get() = RoleStore(context)

    @Before
    @After
    fun forgetTheRole() {
        context.applicationContext
            .getSharedPreferences("device_role", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun `an unset role reports null`() {
        assertNull(roles.role)
    }

    @Test
    fun `choosing a parent role is remembered`() {
        roles.choose(DeviceRole.PARENT)

        assertEquals(DeviceRole.PARENT, roles.role)
        assertTrue(roles.isParent)
        assertEquals(DeviceRole.PARENT, roles.roleOrChild)
    }

    @Test
    fun `the default assumption before the question is answered is the child`() {
        assertEquals(DeviceRole.CHILD, roles.roleOrChild)
    }

    @Test
    fun `choosing the other role overwrites the first`() {
        roles.choose(DeviceRole.PARENT)
        roles.choose(DeviceRole.CHILD)

        assertEquals(DeviceRole.CHILD, roles.role)
        assertFalse(roles.isParent)
    }

    @Test
    fun `an unreadable stored value falls back to null rather than crashing`() {
        context.applicationContext
            .getSharedPreferences("device_role", Context.MODE_PRIVATE)
            .edit()
            .putString("role", "not-a-real-role")
            .commit()

        assertNull(roles.role)
    }
}