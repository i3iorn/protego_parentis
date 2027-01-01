package dev.schrammel.protego_parentis.ui

import android.app.Activity
import android.view.View
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.enforcement.EnforcementSnapshot
import dev.schrammel.protego_parentis.format.formatDuration
import dev.schrammel.protego_parentis.model.BudgetLevel
import dev.schrammel.protego_parentis.model.BudgetStatus
import dev.schrammel.protego_parentis.model.ChildId
import dev.schrammel.protego_parentis.model.Enforcement
import dev.schrammel.protego_parentis.model.PackageName
import dev.schrammel.protego_parentis.model.Policy
import dev.schrammel.protego_parentis.model.Reason
import dev.schrammel.protego_parentis.usage.CollectedUsage
import dev.schrammel.protego_parentis.model.UsageSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * Pins the [countdown] wording the lock-status card carries (HOME-UX phase 1):
 * a reader gets both the remaining time and the clock time it ends at, so the
 * answer is complete without arithmetic. The priority-order tests pin *which*
 * restriction the card names when several apply — the same order the
 * enforcement engine resolves, so the card can never disagree with the phone.
 */
@RunWith(RobolectricTestRunner::class)
class LockStatusCardTest {

    private val activity: Activity =
        Robolectric.buildActivity(Activity::class.java).setup().get()

    private val zone: ZoneId = ZoneId.systemDefault()

    // ---------- countdown wording ----------

    @Test
    fun countdownShowsRemainingTimeAndClockTime() {
        // The shape of the answer: "Opens again in 7 h 40 m — at 06:00". The
        // duration is the plan; the clock time is the confirmation a child
        // checks against the wall clock.
        val at = ZonedDateTime.now(zone).plusHours(7).plusMinutes(40).toInstant()
        val phrase = activity.countdown(at)
        assertTrue("countdown must carry both halves: $phrase", phrase.contains("—"))
    }

    @Test
    fun countdownForAPastMomentSaysTheClockTimeOnly() {
        // Already lifted: there is no remaining time to name, so the duration
        // half is omitted rather than showing a wrong "opens in -3 m", and the
        // clock time is not repeated in a trailing "— at".
        val at = ZonedDateTime.now(zone).minusMinutes(3).toInstant()
        val clock = formatTime(at)
        val phrase = activity.countdown(at)
        assertEquals(activity.getString(R.string.lock_status_opens_at, clock), phrase)
        assertEquals("clock time must appear once: $phrase", 1, phrase.split(clock).size - 1)
    }

    @Test
    fun countdownForNowSaysInZeroMinutes() {
        // "Right now" is a future moment of zero minutes, not a past one: the
        // card shows the duration form rather than flipping to a clock time
        // that would read as if the restriction had already lifted.
        val at = Instant.now()
        val phrase = activity.countdown(at)
        assertTrue(phrase.contains("0m"))
    }

    // ---------- priority order ----------

    @Test
    fun emergencyBeatsEveryOtherRestriction() {
        // Priority 1: a parent's answer beats every rule, and a countdown under
        // an emergency would be a lie about who decides when it lifts.
        val soon = ZonedDateTime.now(zone).plusHours(1).toInstant()
        val snapshot = snapshot(
            emergency = true,
            deviceBudget = exhaustedBudget(),
            suspend = mapOf(PackageName("com.game") to ruleReason("School hours", soon)),
        )
        val card = activity.lockStatusCard(snapshot)
        assertNotNull("an emergency must render the card", card)
        assertEquals(
            activity.getString(R.string.lock_status_emergency),
            headlineOf(card!!),
        )
    }

    @Test
    fun exhaustedBudgetBeatsAnActiveRule() {
        // Priority 2 over 3: the whole device is out of time — that is the
        // fact standing over everything else, rules included.
        val soon = ZonedDateTime.now(zone).plusHours(1).toInstant()
        val snapshot = snapshot(
            deviceBudget = exhaustedBudget(),
            suspend = mapOf(PackageName("com.game") to ruleReason("School hours", soon)),
        )
        val card = activity.lockStatusCard(snapshot)
        assertEquals(
            activity.getString(R.string.lock_status_budget),
            headlineOf(card!!),
        )
    }

    @Test
    fun severalApplyingRulesNameTheLastOneToLift() {
        // #413: the card promises when the phone opens again, so naming a rule
        // that lifts in 30m when another holds for 5h promises a release that
        // will not happen. It names the rule holding last and its real end.
        val soon = ZonedDateTime.now(zone).plusMinutes(30).toInstant()
        val later = ZonedDateTime.now(zone).plusHours(5).toInstant()
        val snapshot = snapshot(
            suspend = mapOf(
                PackageName("com.a") to ruleReason("Home wifi", later),
                PackageName("com.b") to ruleReason("School hours", soon),
            ),
        )
        val card = activity.lockStatusCard(snapshot)
        assertEquals(
            activity.getString(R.string.lock_status_rule, "Home wifi"),
            headlineOf(card!!),
        )
        assertTrue(texts(card).any { it.contains(formatTime(later)) })
        assertFalse(texts(card).any { it.contains(formatTime(soon)) })
    }

    @Test
    fun anIndefiniteRuleBeatsATimedOneSoNoFalseCountdownIsShown() {
        // An indefinite rule (liftsAt = null, e.g. a manual/Wi-Fi block) beats
        // any timed window in PolicyEngine.mostRestrictive — the card must not
        // promise an opening at the window's end while that block stays (#413).
        val soon = ZonedDateTime.now(zone).plusMinutes(30).toInstant()
        val snapshot = snapshot(
            suspend = mapOf(
                PackageName("com.a") to ruleReason("Home wifi", liftsAt = null),
                PackageName("com.b") to ruleReason("School hours", soon),
            ),
        )
        val card = activity.lockStatusCard(snapshot)
        assertEquals(
            activity.getString(R.string.lock_status_rule, "Home wifi"),
            headlineOf(card!!),
        )
        assertTrue(texts(card).any { it.contains(activity.getString(R.string.lock_status_rule_until_parent)) })
    }

    @Test
    fun exhaustedBudgetShowsItsDayBoundaryResetAndNeverGenericNextChangeAt() {
        // The exact bug on the child's phone (#413): nextChangeAt pointed at a
        // 22:00 window start edge 41m away, while the budget only resets at the
        // 04:00 (or configured) day boundary. The card must show dayEnd.
        val fixedNow = ZonedDateTime.of(2026, 1, 10, 21, 18, 0, 0, java.time.ZoneOffset.UTC).toInstant()
        val zoneUtc = ZoneId.of("UTC")
        val day = dev.schrammel.protego_parentis.policy.PolicyClock.policyDay(fixedNow, zoneUtc, 4)
        val dayEnd = dev.schrammel.protego_parentis.policy.PolicyClock.dayEnd(day, zoneUtc, 4)
        val edge22 = ZonedDateTime.of(2026, 1, 10, 22, 0, 0, 0, java.time.ZoneOffset.UTC).toInstant()

        val snapshot = snapshot(
            deviceBudget = exhaustedBudget(),
            suspend = mapOf(
                PackageName("com.game") to Reason.DeviceBudgetExhausted(dayEnd),
            ),
            policyOverride = Policy(version = 1, childId = ChildId("c1"), timeZone = zoneUtc, dayBoundaryHour = 4),
            evaluatedAt = fixedNow,
            nextChangeAtOverride = edge22,
        )
        val card = activity.lockStatusCard(snapshot)!!
        val body = texts(card)
        assertTrue("expected real dayEnd clock time ${formatTime(dayEnd)} in $body", body.any { it.contains(formatTime(dayEnd)) })
        assertFalse("must not show 22:00 window-start edge as reopen time: $body", body.any { it.contains("22:00") })
    }

    @Test
    fun aRuleWithoutAnEndStillNamesTheRuleWithoutACountdown() {
        // A lone Wi-Fi rule applying: the card still says which rule — the
        // reader deserves the name — it just keeps the countdown out rather
        // than showing a wrong one.
        val snapshot = snapshot(
            suspend = mapOf(
                PackageName("com.a") to ruleReason("Home wifi", liftsAt = null),
            ),
        )
        val card = activity.lockStatusCard(snapshot)
        assertEquals(
            activity.getString(R.string.lock_status_rule, "Home wifi"),
            headlineOf(card!!),
        )
        assertTrue(
            "no countdown may be invented for a rule with no end",
            texts(card).any { it.contains(activity.getString(R.string.lock_status_rule_until_parent)) },
        )
    }

    @Test
    fun aRestrictedPhoneStillSaysHowMuchTimeIsLeftToday() {
        // The dashboard shows one status card, not two: while a rule holds the
        // phone, that card carries the reason, the countdown and the day's
        // remaining time together. Merging the cards must not cost the reader
        // the time they have left.
        val soon = ZonedDateTime.now(zone).plusMinutes(30).toInstant()
        val snapshot = snapshot(
            suspend = mapOf(PackageName("com.game") to ruleReason("School hours", soon)),
        )
        val card = activity.lockStatusCard(snapshot)

        assertTrue(
            "the locked card must still carry the day's remaining time: ${texts(card!!)}",
            texts(card).any {
                it.contains(activity.getString(R.string.lock_status_remaining, activity.formatDuration(120.minutes)))
            },
        )
    }

    @Test
    fun anExhaustedBudgetDoesNotAlsoSayZeroTimeLeft() {
        // The headline already says the time is up; "0 h left" underneath it
        // would say the same thing a second time.
        val snapshot = snapshot(deviceBudget = exhaustedBudget())
        val card = activity.lockStatusCard(snapshot)

        assertFalse(
            "an exhausted budget must not add a time-left line: ${texts(card!!)}",
            texts(card).any { it.contains(activity.getString(R.string.lock_status_remaining, "")) },
        )
    }

    @Test
    fun nothingRestrictedRendersNoCardAtAll() {
        // Priority 5: a status card standing over "everything is fine" is
        // noise; the budget summary already carries the good news.
        val snapshot = snapshot()
        assertNull("nothing restricted must render nothing", activity.lockStatusCard(snapshot))
    }

    // ---------- fixtures ----------

    private fun exhaustedBudget() = BudgetStatus(
        allowed = kotlin.time.Duration.ZERO,
        used = 30.minutes,
        bonus = kotlin.time.Duration.ZERO,
        remaining = kotlin.time.Duration.ZERO,
        level = BudgetLevel.EXHAUSTED,
    )

    private fun ruleReason(name: String, liftsAt: Instant?) =
        Reason.ContextRuleActive(ruleId = "r-$name", ruleName = name, liftsAt = liftsAt)

    private fun snapshot(
        suspend: Map<PackageName, Reason> = emptyMap(),
        deviceBudget: BudgetStatus = BudgetStatus(
            allowed = 2.hours,
            used = kotlin.time.Duration.ZERO,
            bonus = kotlin.time.Duration.ZERO,
            remaining = 120.minutes,
            level = BudgetLevel.NORMAL,
        ),
        emergency: Boolean = false,
        policyOverride: Policy = Policy(version = 1, childId = ChildId("c1"), timeZone = zone),
        evaluatedAt: Instant = Instant.now(),
        nextChangeAtOverride: Instant? = null,
    ) = EnforcementSnapshot(
        policy = policyOverride,
        usage = CollectedUsage(UsageSnapshot.empty(LocalDate.now(zone)), foregroundPackage = null),
        enforcement = Enforcement(
            policyVersion = 1,
            suspend = suspend,
            hide = emptySet(),
            deferred = emptyMap(),
            deviceBudget = deviceBudget,
            appBudgets = emptyMap(),
            categoryBudgets = emptyMap(),
            emergency = emergency,
            nextChangeAt = nextChangeAtOverride ?: ZonedDateTime.now(zone).plusHours(8).toInstant(),
        ),
        reconcile = null,
        evaluatedAt = evaluatedAt,
    )

    private fun headlineOf(view: View): String = findFirstText(view)

    private fun texts(view: View): List<String> = buildList {
        if (view is android.widget.TextView && view.text.isNotEmpty()) add(view.text.toString())
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) addAll(texts(view.getChildAt(i)))
        }
    }

    private fun findFirstText(view: View): String = texts(view).first()
}
