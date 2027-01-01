package dev.schrammel.protego_parentis.enforcement

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import dev.schrammel.protego_parentis.AppRegistry
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.format.formatDuration
import dev.schrammel.protego_parentis.model.BudgetLevel
import dev.schrammel.protego_parentis.model.BudgetStatus
import dev.schrammel.protego_parentis.model.ChildId
import dev.schrammel.protego_parentis.model.Enforcement
import dev.schrammel.protego_parentis.model.PackageName
import dev.schrammel.protego_parentis.model.Policy
import dev.schrammel.protego_parentis.model.Reason
import dev.schrammel.protego_parentis.model.UsageSnapshot
import dev.schrammel.protego_parentis.policy.PolicyClock
import dev.schrammel.protego_parentis.ui.formatTime
import dev.schrammel.protego_parentis.usage.CollectedUsage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toKotlinDuration

/** #413: one budget-exhaustion alert with real reset time, no hardcoded 4am, and stale alerts cleared on lift/emergency. */
@RunWith(RobolectricTestRunner::class)
class BudgetAlertTruthTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val zone = ZoneId.of("UTC")

    private val nm get() = context.getSystemService(NotificationManager::class.java)
    private val posted get() = shadowOf(nm).allNotifications

    @Before
    fun setUp() {
        AppRegistry.install(context)
        NotificationPreferences(context).setEnabled(NotificationKind.BLOCK_STARTED, true)
        NotificationPreferences(context).setEnabled(NotificationKind.TIME_WARNING, true)
    }

    private fun budget(level: BudgetLevel) = BudgetStatus(
        allowed = 2.hours,
        used = if (level == BudgetLevel.NORMAL) 30.minutes else 2.hours,
        bonus = kotlin.time.Duration.ZERO,
        remaining = if (level == BudgetLevel.NORMAL) 90.minutes else kotlin.time.Duration.ZERO,
        level = level,
    )

    private fun snapshot(
        level: BudgetLevel = BudgetLevel.EXHAUSTED,
        boundaryHour: Int = 4,
        now: Instant = Instant.now(),
        nextChangeAt: Instant? = now.plusSeconds(42 * 60),
        suspend: Map<PackageName, Reason> = emptyMap(),
        emergency: Boolean = false,
    ): EnforcementSnapshot {
        val day = PolicyClock.policyDay(now, zone, boundaryHour)
        val dayEnd = PolicyClock.dayEnd(day, zone, boundaryHour)
        val reasons = if (level == BudgetLevel.EXHAUSTED && suspend.isEmpty()) {
            mapOf(PackageName("com.a") to Reason.DeviceBudgetExhausted(dayEnd))
        } else {
            suspend
        }
        return EnforcementSnapshot(
            policy = Policy(version = 1, childId = ChildId("c1"), timeZone = zone, dayBoundaryHour = boundaryHour),
            usage = CollectedUsage(UsageSnapshot.empty(LocalDate.now(zone)), null),
            enforcement = Enforcement(
                policyVersion = 1,
                suspend = reasons,
                hide = emptySet(),
                deferred = emptyMap(),
                deviceBudget = budget(level),
                appBudgets = emptyMap(),
                categoryBudgets = emptyMap(),
                nextChangeAt = nextChangeAt,
                emergency = emergency,
            ),
            reconcile = null,
            evaluatedAt = now,
        )
    }

    private fun Notification.text(): String = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()

    @Test
    fun `budget exhaustion fires one alert and BlockNotifier uses real reset time rather than nextChangeAt`() {
        val fixedNow = Instant.parse("2026-01-10T21:18:00Z")
        val snap = snapshot(level = BudgetLevel.EXHAUSTED, boundaryHour = 4, now = fixedNow)
        val day = PolicyClock.policyDay(fixedNow, zone, 4)
        val dayEnd = PolicyClock.dayEnd(day, zone, 4)
        val expectedText = context.getString(
            R.string.lock_status_opens_in,
            context.formatDuration(java.time.Duration.between(fixedNow, dayEnd).toKotlinDuration()),
        )
        val wrongEdgeText = context.getString(
            R.string.lock_status_opens_in,
            context.formatDuration(java.time.Duration.between(fixedNow, snap.enforcement.nextChangeAt!!).toKotlinDuration()),
        )

        WarningNotifier(context).onEvaluated(snap.enforcement.deviceBudget, LocalDate.of(2026, 1, 10), 4, zone)
        BlockNotifier(context).onEvaluated(snap)

        assertEquals("only one exhaustion alert must be posted", 1, posted.size)
        assertEquals(expectedText, posted.single().text())
        assertFalse("must not show the 42m/22:00 nextChangeAt countdown", posted.single().text().contains(wrongEdgeText))
    }

    @Test
    fun `warn_exhausted fallback when block alerts silenced interpolates configured reset time not hardcoded 4am`() {
        NotificationPreferences(context).setEnabled(NotificationKind.BLOCK_STARTED, false)
        WarningNotifier(context).onEvaluated(budget(BudgetLevel.EXHAUSTED), LocalDate.of(2026, 1, 10), dayBoundaryHour = 2, timeZone = zone)

        assertEquals(1, posted.size)
        val text = posted.single().text()
        assertTrue("reset hour 02:00 expected in '$text'", text.contains("02:00"))
        assertFalse(text.contains("4am") || text.contains("04:00"))
    }

    @Test
    fun `lifting the budget block clears the lock alert and cancelling warning clears stale countdown`() {
        val blocks = BlockNotifier(context)
        val warnings = WarningNotifier(context)
        val day = LocalDate.of(2026, 1, 10)

        blocks.onEvaluated(snapshot(level = BudgetLevel.EXHAUSTED))
        assertEquals(1, posted.size)

        // Bonus time lifts budget exhaustion while no rule blocks: block alert must disappear.
        blocks.onEvaluated(snapshot(level = BudgetLevel.GRACE))
        assertEquals("lifted block alert must be cancelled from shade", 0, posted.size)

        // Warning at GRACE shows in shade; rising to NORMAL (or stepping back up ladder) clears it.
        warnings.onEvaluated(budget(BudgetLevel.GRACE), day)
        assertEquals(1, posted.size)
        warnings.onEvaluated(budget(BudgetLevel.NORMAL), day)
        assertEquals("NORMAL must cancel lingering WARNING notification", 0, posted.size)
    }

    @Test
    fun `stepping back up the warning ladder on bonus grant clears stale warning and emergency clears both`() {
        val warnings = WarningNotifier(context)
        val blocks = BlockNotifier(context)
        val day = LocalDate.of(2026, 1, 10)

        warnings.onEvaluated(budget(BudgetLevel.GRACE), day)
        assertEquals(1, posted.size)
        // Bonus moves GRACE back up to NOTICE: no new knock, and stale "Only 5m left" is pulled down.
        val noticeBudget = BudgetStatus(2.hours, 110.minutes, kotlin.time.Duration.ZERO, 10.minutes, BudgetLevel.NOTICE)
        warnings.onEvaluated(noticeBudget, day)
        assertEquals(0, posted.size)

        blocks.onEvaluated(snapshot(level = BudgetLevel.EXHAUSTED))
        assertEquals(1, posted.size)
        blocks.onEvaluated(snapshot(level = BudgetLevel.EXHAUSTED, emergency = true))
        assertEquals("emergency clears any lingering block/warning alert", 0, posted.size)
    }
}
