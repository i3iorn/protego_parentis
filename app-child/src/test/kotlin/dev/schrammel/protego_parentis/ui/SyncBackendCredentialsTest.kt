package dev.schrammel.protego_parentis.ui

import dev.schrammel.protego_parentis.sync.NtfyCredentials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The credential-mode selection behind the backend screen's Save button —
 * the decision whose failure shape is silent: a deny-all relay drops every
 * publish made under the wrong credentials, no error anywhere, and the
 * family then "never sees" the other phone while both Test buttons are green.
 *
 * Asserted as the arguments [SyncConfigStore.saveCredentials] would receive,
 * because the vault's sealing needs an AndroidKeyStore a unit test cannot
 * provide; the store's own clear-then-write semantics are its own contract.
 */
class SyncBackendCredentialsTest {

    @Test
    fun `token mode saves the token and nothing else`() {
        assertEquals(
            Triple("tk_value", null as String?, null as String?),
            credentialSaveArgs(NtfyCredentials.Token("tk_value")),
        )
    }

    @Test
    fun `basic mode saves the username and password and no token`() {
        assertEquals(
            Triple(null as String?, "parent", "correct horse"),
            credentialSaveArgs(NtfyCredentials.Basic("parent", "correct horse")),
        )
    }

    @Test
    fun `none mode saves nothing - and the store clears the previous mode`() {
        val (token, username, password) = credentialSaveArgs(NtfyCredentials.None)
        assertNull(token)
        assertNull(username)
        assertNull(password)
    }
}
