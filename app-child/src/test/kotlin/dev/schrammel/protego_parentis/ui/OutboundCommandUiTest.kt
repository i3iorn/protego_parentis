package dev.schrammel.protego_parentis.ui

import android.content.Context
import android.content.DialogInterface
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.core.content.edit
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.audit.Audit
import dev.schrammel.protego_parentis.model.AuditAction
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.ParentSession
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.OneShotOutbox
import dev.schrammel.protego_parentis.sync.RosterStore
import dev.schrammel.protego_parentis.sync.SyncConfigStore
import dev.schrammel.protego_parentis.sync.SyncCoordinator
import dev.schrammel.protego_parentis.sync.SyncGraph
import dev.schrammel.protego_parentis.sync.SyncKeying
import dev.schrammel.protego_parentis.sync.Transports
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.FamilyTransport
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.TransportFailureKind
import dev.schrammel.protego_parentis.sync.core.TransportKind
import dev.schrammel.protego_parentis.sync.core.TransportResult
import dev.schrammel.protego_parentis.sync.core.Vouch
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
class OutboundCommandUiTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val childId = DeviceId("ui-child-1")

    @Before
    fun setUp() {
        cleanupState()
        RoleStore(context).choose(DeviceRole.PARENT)
        ParentSession.unlock()
        RosterStore(context).enrol(
            Vouch(id = childId, name = "Alice", role = SyncRole.CHILD, publicKey = "key-pub"),
            Instant.now(),
        )
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit {
            putBoolean(SyncConfigStore.KEY_ENABLED, true)
            putString(SyncConfigStore.KEY_TRANSPORT, "NTFY")
            putString(SyncConfigStore.KEY_SERVER, "https://ntfy.example.org")
            putString(SyncConfigStore.KEY_TOPIC, "ui-outcome-topic")
            putString(SyncConfigStore.KEY_PASSPHRASE_LEGACY, "ui outcome passphrase words")
        }
        SyncGraph.useCoordinatorForTests(SyncCoordinator(context, RawSigner(newKeyPair())))
    }

    private class RawSigner(private val keys: java.security.KeyPair) : dev.schrammel.protego_parentis.sync.core.Signer {
        override val publicKey: ByteArray get() = keys.public.encoded
        override fun sign(payload: ByteArray): ByteArray =
            java.security.Signature.getInstance("SHA256withECDSA").run {
                initSign(keys.private); update(payload); sign()
            }
    }

    private fun newKeyPair(): java.security.KeyPair = java.security.KeyPairGenerator.getInstance("EC").apply {
        initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    @After
    fun tearDown() {
        Transports.useFactoryForTests(null)
        cleanupState()
        ParentSession.lock()
        RoleStore(context).choose(DeviceRole.CHILD)
    }

    private fun cleanupState() {
        SyncGraph.useCoordinatorForTests(null)
        OneShotOutbox(context).clearAll()
        SyncConfigStore(context).clearRateLimit()
        RosterStore(context).forgetAll()
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit { clear() }
    }

    private fun installFakePublish(result: TransportResult<Unit>, publishLatch: CountDownLatch) {
        Transports.useFactoryForTests {
            object : FamilyTransport {
                override val kind: TransportKind = TransportKind.NTFY
                override val maxEnvelopeChars: Int = 3800
                override fun publish(envelope: String): TransportResult<Unit> {
                    try {
                        return result
                    } finally {
                        publishLatch.countDown()
                    }
                }
                override fun poll(since: Instant) = TransportResult.Ok(emptyList<String>())
            }
        }
    }

    private fun drainOutcomes() {
        val barrier = CountDownLatch(1)
        SyncKeying.execute { barrier.countDown() }
        assertTrue(barrier.await(15, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        Audit.awaitIdle()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun awaitCondition(description: String, condition: () -> Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + 10_000_000_000L
        val park = CountDownLatch(1)
        while (System.nanoTime() < deadline) {
            main.idle()
            Audit.awaitIdle()
            if (condition()) {
                main.idle()
                return
            }
            park.await(5, TimeUnit.MILLISECONDS)
        }
        main.idle()
        Audit.awaitIdle()
        assertTrue("Timed out waiting for: $description", condition())
    }

    private fun auditCount(action: AuditAction): Int {
        Audit.awaitIdle()
        return Audit.entries(context).count { it.action == action }
    }

    @Test
    fun `Lock Now failure records no DEVICE_LOCKED audit and no sent toast`() {
        val publishLatch = CountDownLatch(1)
        installFakePublish(
            TransportResult.Failed("forbidden", TransportFailureKind.HTTP_ERROR, 403),
            publishLatch,
        )
        val before = auditCount(AuditAction.DEVICE_LOCKED)

        val activity = Robolectric.buildActivity(ParentHomeActivity::class.java).setup().get()
        activity.open(HomeDestination.LOCK_NOW)
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()

        assertTrue(publishLatch.await(15, TimeUnit.SECONDS))
        drainOutcomes()

        awaitCondition("Lock Now failure toast") {
            ShadowToast.getTextOfLatestToast() == activity.getString(R.string.sync_command_not_sent)
        }
        assertEquals("failed Lock Now must not record success audit", before, auditCount(AuditAction.DEVICE_LOCKED))
        activity.finish()
    }

    @Test
    fun `Lock Now confirmed 2xx records DEVICE_LOCKED audit and sent toast`() {
        val publishLatch = CountDownLatch(1)
        installFakePublish(TransportResult.Ok(Unit), publishLatch)
        val before = auditCount(AuditAction.DEVICE_LOCKED)

        val activity = Robolectric.buildActivity(ParentHomeActivity::class.java).setup().get()
        activity.open(HomeDestination.LOCK_NOW)
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()

        assertTrue(publishLatch.await(15, TimeUnit.SECONDS))
        drainOutcomes()

        awaitCondition("Lock Now sent audit and toast") {
            auditCount(AuditAction.DEVICE_LOCKED) == before + 1 &&
                ShadowToast.getTextOfLatestToast() == activity.getString(R.string.parent_lock_sent)
        }
        activity.finish()
    }

    @Test
    fun `remote Bonus failure shows not-sent toast and records no BONUS_GRANTED audit`() {
        val publishLatch = CountDownLatch(1)
        installFakePublish(
            TransportResult.Failed("payload too large", TransportFailureKind.HTTP_ERROR, 413),
            publishLatch,
        )
        val before = auditCount(AuditAction.BONUS_GRANTED)

        val activity = Robolectric.buildActivity(
            BonusActivity::class.java,
            BonusActivity.intent(context, childId),
        ).setup().get()
        val button = findButtonByTag(activity.window.decorView, "bonus:device:10")
        assertTrue(button != null)
        button!!.performClick()

        assertTrue(publishLatch.await(15, TimeUnit.SECONDS))
        drainOutcomes()

        awaitCondition("Bonus failure toast") {
            ShadowToast.getTextOfLatestToast() == activity.getString(R.string.sync_command_not_sent)
        }
        assertEquals(before, auditCount(AuditAction.BONUS_GRANTED))
        assertFalse("activity stays open on failed bonus so parent can retry", activity.isFinishing)
        activity.finish()
    }

    @Test
    fun `remote Bonus 429 queues durably with queued toast and no false sent toast or audit`() {
        val publishLatch = CountDownLatch(1)
        installFakePublish(
            TransportResult.Failed("rate limited", TransportFailureKind.HTTP_ERROR, 429, retryAfterSeconds = 30),
            publishLatch,
        )
        val before = auditCount(AuditAction.BONUS_GRANTED)

        val activity = Robolectric.buildActivity(
            BonusActivity::class.java,
            BonusActivity.intent(context, childId),
        ).setup().get()
        val button = findButtonByTag(activity.window.decorView, "bonus:device:10")
        button!!.performClick()

        assertTrue(publishLatch.await(15, TimeUnit.SECONDS))
        drainOutcomes()

        awaitCondition("Bonus queued toast and outbox entry") {
            ShadowToast.getTextOfLatestToast() == activity.getString(R.string.sync_command_queued) &&
                OneShotOutbox(context).allEntries().size == 1
        }
        assertEquals(before, auditCount(AuditAction.BONUS_GRANTED))
        assertFalse(activity.isFinishing)
        activity.finish()
    }

    @Test
    fun `remote Bonus confirmed 2xx records BONUS_GRANTED audit and sent toast and finishes`() {
        val publishLatch = CountDownLatch(1)
        installFakePublish(TransportResult.Ok(Unit), publishLatch)
        val before = auditCount(AuditAction.BONUS_GRANTED)

        val activity = Robolectric.buildActivity(
            BonusActivity::class.java,
            BonusActivity.intent(context, childId),
        ).setup().get()
        val button = findButtonByTag(activity.window.decorView, "bonus:device:10")
        button!!.performClick()

        assertTrue(publishLatch.await(15, TimeUnit.SECONDS))
        drainOutcomes()

        val expectedToast = activity.resources.getQuantityString(R.plurals.parent_bonus_sent, 10, 10)
        awaitCondition("Bonus sent audit and toast") {
            auditCount(AuditAction.BONUS_GRANTED) == before + 1 &&
                ShadowToast.getTextOfLatestToast() == expectedToast
        }
        assertTrue(activity.isFinishing)
    }

    private fun findButtonByTag(root: View, tag: String): Button? {
        if (root is Button && root.tag?.toString() == tag) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findButtonByTag(root.getChildAt(i), tag)?.let { return it }
            }
        }
        return null
    }
}
