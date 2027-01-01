package dev.schrammel.protego_parentis.ui

import android.app.Activity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.enforcement.EnforcementSnapshot
import dev.schrammel.protego_parentis.format.formatDuration
import dev.schrammel.protego_parentis.model.Reason
import java.time.Duration
import java.time.Instant
import kotlin.time.Duration.Companion.minutes

/**
 * The dashboard's first answer: *why is my phone locked, and when does it
 * open again?*
 *
 * One card above the summary, standing over everything else, because a phone
 * that will not open an app is the fact a reader needs first — before "how much
 * time is left", before the navigation, before anything that assumes the phone
 * is usable. The budget summary already answers the second question well; this
 * card answers the first, which until now sat in small text in the blocked
 * list below the fold.
 *
 * Priority order of what it says (first match wins) — the same order the
 * enforcement engine itself resolves, so the card can never disagree with the
 * behaviour the phone is showing:
 *
 * 1. **Emergency active** — a parent's answer beats every rule, and the
 *    countdown the card would otherwise show would be a lie about who decides.
 * 2. **Device budget exhausted** — "time's up for today", with the budget's
 *    actual day-boundary reset (`PolicyClock.dayEnd`, carried on
 *    `Reason.DeviceBudgetExhausted.liftsAt`) as the countdown. Never the
 *    engine's generic `nextChangeAt`, which also includes window *starts* and
 *    grant expiries that do not replenish the day's budget (#413).
 * 3. **A contextual rule is applying** — the rule's name + when it lifts
 *    (`Reason.ContextRuleActive.liftsAt`). When several rules apply, the
 *    countdown promises when the phone actually opens again: the last lifting
 *    of the binding rules, and no promised clock time if an indefinite reason
 *    holds it — matching `PolicyEngine.mostRestrictive` rather than naming a
 *    rule whose end still leaves another block standing.
 * 4. **Bedtime window active** — same shape as any other rule; the window's
 *    own end is its countdown.
 * 5. **Nothing restricted** — the card does not render at all. A status card
 *    standing over "everything is fine" is noise; the budget summary already
 *    carries the good news.
 *
 * While the card is showing, it is the dashboard's only status card: the day's
 * remaining time rides along underneath it, so the reason, the countdown and
 * the time left are one answer rather than two cards saying the same thing in
 * different shapes.
 *
 * The countdown re-renders with the dashboard on `onResume` — a ticking timer
 * would need a loop the screen's other content does not otherwise run, and a
 * minute-stale countdown that corrects on the next open beats a foreground
 * service for a label.
 */
internal fun Activity.lockStatusCard(snapshot: EnforcementSnapshot): View? {
    val enforcement = snapshot.enforcement

    val headline: String
    val subline: String
    when {
        enforcement.emergency -> {
            headline = getString(R.string.lock_status_emergency)
            subline = getString(R.string.lock_status_emergency_body)
        }

        enforcement.deviceBudget.isExhausted -> {
            headline = getString(R.string.lock_status_budget)
            subline = countdown(budgetResetAt(snapshot))
        }

        else -> {
            val rules = enforcement.suspend.values
                .filterIsInstance<Reason.ContextRuleActive>()
                .distinctBy { it.ruleId }
            val rule = rules.maxWithOrNull(compareBy(nullsLast<Instant>()) { it.liftsAt })
                ?: return null
            headline = getString(R.string.lock_status_rule, rule.ruleName)
            subline = rule.liftsAt?.let { countdown(it) }
                ?: getString(R.string.lock_status_rule_until_parent)
        }
    }

    // The day's remaining time rides along in the same card. The dashboard
    // shows one status card, not two, and a phone that a rule is holding shut
    // still has a day left to spend — the fact is not lost by merging the
    // cards, only moved. It stays a quiet line under the answer rather than a
    // second answer competing with it.
    val budget = enforcement.deviceBudget
    val timeLeft = if (budget.isUnlimited || budget.isExhausted) {
        // No limit set has no number to give, and an exhausted budget is the
        // headline above — "0 h left" under "time's up" says it twice.
        null
    } else {
        getString(R.string.lock_status_remaining, formatDuration(budget.remaining))
    }

    return card {
        addView(
            TextView(context).apply {
                text = headline
                styleAs(R.style.TextAppearance_Dementor_Display)
                setTextColor(ContextCompat.getColor(context, R.color.state_critical))
            },
        )
        addView(
            TextView(context).apply {
                text = subline
                styleAs(R.style.TextAppearance_Dementor_Body)
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply {
                    topMargin = dimen(R.dimen.space_xxs)
                }
            },
        )
        timeLeft?.let { left ->
            addView(
                TextView(context).apply {
                    text = left
                    styleAs(R.style.TextAppearance_Dementor_Caption)
                    setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                    layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply {
                        topMargin = dimen(R.dimen.space_xxs)
                    }
                },
            )
        }
    }
}

/** The instant the exhausted device budget actually resets (#413). */
internal fun budgetResetAt(snapshot: EnforcementSnapshot): Instant {
    snapshot.enforcement.suspend.values
        .filterIsInstance<Reason.DeviceBudgetExhausted>()
        .firstOrNull()
        ?.let { return it.liftsAt }
    val policy = snapshot.policy
    val day = dev.schrammel.protego_parentis.policy.PolicyClock.policyDay(
        snapshot.evaluatedAt,
        policy.timeZone,
        policy.dayBoundaryHour,
    )
    return dev.schrammel.protego_parentis.policy.PolicyClock.dayEnd(day, policy.timeZone, policy.dayBoundaryHour)
}

/**
 * "Opens again in 7h 40m — at 06:00". Both halves matter: the duration is the
 * plan, the clock time is the confirmation a child checks against the wall
 * clock, and a countdown alone makes the reader do the arithmetic to learn
 * whether it ends before or after dinner.
 */
internal fun Activity.countdown(at: Instant): String {
    val minutes = Duration.between(Instant.now(), at).toMinutes()
    if (minutes < 0) return getString(R.string.lock_status_opens_at, formatTime(at))
    // "Right now" is a future moment of zero minutes, so it must stay in
    // the duration form ("opens in 0m") — `formatDuration` would call it
    // "under a minute", which reads as if the restriction had already
    // lifted rather than about to.
    val duration = getString(
        R.string.lock_status_opens_in,
        if (minutes == 0L) getString(dev.schrammel.protego_parentis.format.R.string.format_minutes, 0)
        else formatDuration(minutes.minutes),
    )
    return getString(R.string.lock_status_countdown, duration, formatTime(at))
}
