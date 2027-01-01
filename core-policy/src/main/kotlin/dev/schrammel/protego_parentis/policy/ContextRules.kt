package dev.schrammel.protego_parentis.policy

import dev.schrammel.protego_parentis.model.CategoryId
import dev.schrammel.protego_parentis.model.Condition
import dev.schrammel.protego_parentis.model.ContextRule
import dev.schrammel.protego_parentis.model.DeviceContext
import dev.schrammel.protego_parentis.model.GlucoseReading
import dev.schrammel.protego_parentis.model.PackageName
import dev.schrammel.protego_parentis.model.RecurringWindow
import dev.schrammel.protego_parentis.model.RuleEffect
import dev.schrammel.protego_parentis.model.RuleTarget
import dev.schrammel.protego_parentis.model.WeeklyBudget
import java.time.Instant
import java.time.ZonedDateTime
import java.time.Duration as JavaDuration
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * What the active contextual rules add up to.
 *
 * Internal: [PolicyEngine.evaluate] is this module's one public entry point,
 * and it folds this into the [dev.schrammel.protego_parentis.model.Enforcement]
 * it returns rather than handing the intermediate shape to callers.
 */
internal data class ContextOutcome(
    /**
     * Blocked outright while their rule applies, with the rule that did it —
     * of several, the one lifting last (see [ContextRules.evaluate]).
     */
    val blocked: Map<PackageName, ContextRule>,
    /**
     * Of [blocked], the ones any active blocking rule hides. Kept apart from
     * the one rule [blocked] names, since the rule lifting last need not be
     * the one that asked for hiding.
     */
    val hidden: Set<PackageName> = emptySet(),
    /** Exempt from every limit while their rule applies. */
    val allowed: Set<PackageName>,
    /**
     * Exempt from everything while their rule applies — the same tier as the
     * built-in safety allowlist, not just the other contextual rules [allowed]
     * settles. See [RuleEffect.SafetyExempt].
     */
    val safetyExempt: Set<PackageName>,
    /** Replaces the device budget when present. */
    val deviceBudget: WeeklyBudget?,
    /**
     * Replaces one app's own daily allowance, for every app a [RuleEffect.SetBudget]
     * rule named directly (via [RuleTarget.Apps] or the app half of a
     * [RuleTarget.Mixed]). What `AppRule.Budgeted` used to mean before a
     * per-app limit became a rule like any other.
     */
    val appBudgets: Map<PackageName, WeeklyBudget>,
    /**
     * Replaces one category's own daily allowance, the same way [appBudgets]
     * does for an app. What `Category.budget` used to mean.
     */
    val categoryBudgets: Map<CategoryId, WeeklyBudget>,
    /** The rules that are currently applying, for showing on screen. */
    val activeRules: List<ContextRule>,
)

/**
 * Works out which contextual rules apply, and what they add up to.
 *
 * Pure, and given only a resolved [DeviceContext] — no coordinates, no scan
 * results. Everything awkward about "where am I" is settled before this point,
 * which is what lets the interesting part be tested exhaustively without a phone.
 *
 * Three resolution rules, chosen so a parent cannot accidentally create a hole
 * — nor accidentally lose the one deliberate exception to that:
 *
 *  - **Allow beats block.** An explicit "this app is fine here" is a more
 *    deliberate act than a broad block, and the safety allowlist already works
 *    this way, so the two behave alike.
 *  - **Except an explicit override still beats allow.** [RuleEffect.AlwaysBlock]
 *    exists for exactly the case a plain block cannot express: "block this
 *    one, no matter what else the ruleset says" — a family reaches for it
 *    when some other rule's "fine here" is the hole they want closed, not
 *    the app it protects.
 *  - **The tightest budget wins.** Several rules setting the same device,
 *    app, or category's budget resolve to the smallest of that group. A rule
 *    can tighten, never loosen past another rule for the same target.
 *
 * Internal: reached only through [PolicyEngine.evaluate].
 */
internal object ContextRules {

    /**
     * How deep a nested condition may go before it is treated as malformed.
     *
     * Conditions come from storage and could be corrupted or hand-edited; without
     * a bound, a deeply nested or self-referential structure would recurse until
     * the stack gave out inside the enforcement service.
     */
    const val MAX_DEPTH = 12

    fun evaluate(
        rules: List<ContextRule>,
        context: DeviceContext,
        hierarchy: ResolvedHierarchy,
        installedPackages: Set<PackageName>,
        /**
         * The moment to evaluate at (#101).
         *
         * Required rather than defaulted, and passed rather than read from a
         * clock: [Condition.DuringWindow] is the one condition [DeviceContext]
         * cannot answer, and a default would let a caller silently evaluate
         * every time-window rule as inactive. A restriction that disappears
         * because somebody forgot an argument is exactly the failure this
         * module's fail-closed conventions exist to prevent, so it is a
         * compile error instead.
         */
        now: ZonedDateTime,
        /**
         * How much of the device's daily allowance is already spent (#102).
         *
         * Same requirement as [now]: [Condition.AllowanceSpent] cannot be
         * answered from [DeviceContext] alone, and a defaulted usage figure
         * would let a caller silently evaluate every allowance condition as
         * never met. Net of bonus time, exactly like the dedicated
         * `Policy.deviceBudget` comparison this condition is meant to match —
         * see `PolicyEngine`'s call site for where that netting happens.
         */
        deviceUsage: Duration,
    ): ContextOutcome {
        val active = rules.filter { rule ->
            val paused = rule.pausedUntil
            val enabled = rule.enabled && (paused == null || paused.isAfter(now.toInstant()))
            if (!enabled) return@filter false
            val loosens = rule.actions.any { action ->
                action.effect is RuleEffect.Allow || action.effect is RuleEffect.SafetyExempt
            }
            if (loosens) {
                // A loosening rule must not fire on a missing/unknown signal,
                // even under a negation: Not(AtPlace(school)) with location off
                // must not become an allowance. Restrictive rules keep the
                // existing fail-closed boolean behaviour (and exceptWhen).
                triState(rule.activeWhen, context, now, deviceUsage) == true
            } else {
                holds(rule.activeWhen, context, now, deviceUsage)
            }
        }

        val blocked = LinkedHashMap<PackageName, ContextRule>()
        val alwaysBlocked = LinkedHashMap<PackageName, ContextRule>()
        val blockHidden = mutableSetOf<PackageName>()
        val alwaysHidden = mutableSetOf<PackageName>()
        val allowed = mutableSetOf<PackageName>()
        val safetyExempt = mutableSetOf<PackageName>()
        var deviceBudget: WeeklyBudget? = null
        val appBudgets = HashMap<PackageName, WeeklyBudget>()
        val categoryBudgets = HashMap<CategoryId, WeeklyBudget>()

        for (rule in active) for (action in rule.actions) {
            when (val effect = action.effect) {
                is RuleEffect.Block ->
                    resolve(action.target, hierarchy, installedPackages).forEach { pkg ->
                        blocked[pkg] = liftingLast(blocked[pkg], rule, now)
                        if (effect.hidden) blockHidden += pkg
                    }

                is RuleEffect.AlwaysBlock ->
                    resolve(action.target, hierarchy, installedPackages).forEach { pkg ->
                        alwaysBlocked[pkg] = liftingLast(alwaysBlocked[pkg], rule, now)
                        if (effect.hidden) alwaysHidden += pkg
                    }

                is RuleEffect.Allow ->
                    allowed += resolve(action.target, hierarchy, installedPackages)

                is RuleEffect.SafetyExempt ->
                    safetyExempt += resolve(action.target, hierarchy, installedPackages)

                is RuleEffect.SetBudget ->
                    // Everything means the shared device-wide pool, exactly as
                    // it always has; an app or category named directly gets
                    // its own pool instead. EverythingExcept has no budget
                    // reading of its own (refused by ContextRuleAuthoring).
                    if (action.target is RuleTarget.EverythingExcept) {
                        // Defensive: legacy rules authored before #419 set no pool.
                    } else if (action.target is RuleTarget.Everything) {
                        deviceBudget = tightest(deviceBudget, effect.budget, now.dayOfWeek)
                    } else {
                        val (apps, categories) = namedIn(action.target)
                        apps.forEach { pkg ->
                            appBudgets[pkg] = tightest(appBudgets[pkg], effect.budget, now.dayOfWeek)
                        }
                        categories.forEach { id ->
                            categoryBudgets[id] = tightest(categoryBudgets[id], effect.budget, now.dayOfWeek)
                        }
                    }
            }
        }

        // Allow wins over a plain block, but never over an override — see the
        // class doc. alwaysBlocked is applied second, over the
        // allow-filtered plain blocks, which is what lets an override
        // re-claim a package the allow set just freed — a plain Block could
        // never do that.
        val effectiveBlocked = LinkedHashMap<PackageName, ContextRule>()
        blocked.forEach { (pkg, rule) -> if (pkg !in allowed && pkg !in safetyExempt) effectiveBlocked[pkg] = rule }
        alwaysBlocked.forEach { (pkg, rule) -> if (pkg !in safetyExempt) effectiveBlocked[pkg] = rule }

        val hidden = blockHidden.filterTo(mutableSetOf()) { it !in allowed && it !in safetyExempt } +
            alwaysHidden.filter { it !in safetyExempt }

        return ContextOutcome(
            blocked = effectiveBlocked,
            hidden = hidden,
            allowed = allowed,
            safetyExempt = safetyExempt,
            deviceBudget = deviceBudget,
            appBudgets = appBudgets,
            categoryBudgets = categoryBudgets,
            // A rule whose only effect is a no-op budget on EverythingExcept
            // changes nothing in this pass; do not report it as actively
            // enforcing ("Active now") on a rule card.
            activeRules = active.filterNot { rule ->
                rule.actions.isNotEmpty() && rule.actions.all {
                    ContextRuleAuthoring.isUnsupportedBudgetTarget(it.effect, it.target)
                }
            },
        )
    }

    /**
     * Whether [condition] holds in [context].
     *
     * An empty [Condition.AllOf] is true and an empty [Condition.AnyOf] is false,
     * following the usual reading of "all of nothing" and "any of nothing". The
     * practical effect is that a half-built rule with no conditions chosen yet does
     * not silently start blocking things.
     */
    fun holds(
        condition: Condition,
        context: DeviceContext,
        now: ZonedDateTime,
        deviceUsage: Duration,
        depth: Int = 0,
    ): Boolean {
        if (depth > MAX_DEPTH) return false

        return when (condition) {
            is Condition.Always -> true

            // Exact match. A missing permission leaves the SSID null, which fails
            // every Wi-Fi condition rather than passing them.
            is Condition.OnWifi -> context.wifiSsid == condition.ssid

            // A Bluetooth address, typed by a parent in whatever case they
            // copied it, compared with one the platform reports in upper case.
            is Condition.NearDevice -> context.nearbyDevices.any { it.value.equals(condition.tag.value, ignoreCase = true) }

            is Condition.AtPlace -> condition.place in context.insidePlaces

            // Same fail-closed convention as Wi-Fi: an unreadable battery level
            // must not be indistinguishable from "plenty of charge left".
            is Condition.BatteryBelow ->
                context.batteryPercent?.let { it <= condition.percent } ?: false

            // Resolved by the same arithmetic a schedule is (#101), so a rule
            // written this way and a schedule written the old way cannot
            // disagree about midnight or an alternating week.
            is Condition.DuringWindow -> ScheduleResolver.isActive(condition.window, now)

            is Condition.AllowanceSpent -> deviceUsage >= condition.minutes.minutes

            // Fail closed like every other sensor: no fresh reading, no level.
            is Condition.GlucoseBelow -> freshGlucose(context, now)?.let { it < condition.mgdl } ?: false
            is Condition.GlucoseAbove -> freshGlucose(context, now)?.let { it > condition.mgdl } ?: false
            is Condition.GlucoseStale -> {
                val reading = context.glucose
                reading == null ||
                    JavaDuration.between(reading.at, now.toInstant()).toMinutes() >= condition.minutes
            }

            is Condition.AllOf ->
                condition.conditions.all { holds(it, context, now, deviceUsage, depth + 1) }

            is Condition.AnyOf ->
                condition.conditions.any { holds(it, context, now, deviceUsage, depth + 1) }

            is Condition.AtLeast ->
                condition.conditions.count { holds(it, context, now, deviceUsage, depth + 1) } >= condition.count

            is Condition.Not -> !holds(condition.condition, context, now, deviceUsage, depth + 1)
        }
    }

    /**
     * Three-valued evaluation used only for rules that can loosen restrictions.
     *
     * true/false are known; null means a signal needed to answer is missing
     * (no Wi-Fi, no location, no battery, no nearby-device permission, no fresh
     * glucose). Unknown propagates through Not/AllOf/AnyOf/AtLeast, and the
     * caller treats null as "not active" — so revoking a permission can never
     * turn an Allow or SafetyExempt rule on through a negation.
     */
    private fun triState(
        condition: Condition,
        context: DeviceContext,
        now: ZonedDateTime,
        deviceUsage: Duration,
        depth: Int = 0,
    ): Boolean? {
        if (depth > MAX_DEPTH) return false

        fun all(values: List<Boolean?>): Boolean? = when {
            values.any { it == false } -> false
            values.any { it == null } -> null
            else -> true
        }

        fun any(values: List<Boolean?>): Boolean? = when {
            values.any { it == true } -> true
            values.any { it == null } -> null
            else -> false
        }

        return when (condition) {
            is Condition.Always -> true
            is Condition.OnWifi -> context.wifiSsid?.let { it == condition.ssid }
            is Condition.NearDevice ->
                if (!context.nearbyDevicesKnown) null
                else context.nearbyDevices.any { it.value.equals(condition.tag.value, ignoreCase = true) }
            is Condition.AtPlace ->
                if (!context.locationKnown) null
                else condition.place in context.insidePlaces
            is Condition.BatteryBelow -> context.batteryPercent?.let { it <= condition.percent }
            is Condition.DuringWindow -> ScheduleResolver.isActive(condition.window, now)
            is Condition.AllowanceSpent -> deviceUsage >= condition.minutes.minutes
            is Condition.GlucoseBelow -> freshGlucose(context, now)?.let { it < condition.mgdl }
            is Condition.GlucoseAbove -> freshGlucose(context, now)?.let { it > condition.mgdl }
            is Condition.GlucoseStale -> {
                val reading = context.glucose
                reading == null ||
                    JavaDuration.between(reading.at, now.toInstant()).toMinutes() >= condition.minutes
            }
            is Condition.AllOf -> all(condition.conditions.map { triState(it, context, now, deviceUsage, depth + 1) })
            is Condition.AnyOf -> any(condition.conditions.map { triState(it, context, now, deviceUsage, depth + 1) })
            is Condition.AtLeast -> {
                val values = condition.conditions.map { triState(it, context, now, deviceUsage, depth + 1) }
                val trues = values.count { it == true }
                when {
                    trues >= condition.count -> true
                    trues + values.count { it == null } >= condition.count -> null
                    else -> false
                }
            }
            is Condition.Not -> triState(condition.condition, context, now, deviceUsage, depth + 1)?.not()
        }
    }

    /**
     * When [condition] stops holding, or null if this app cannot say (#103).
     *
     * Only meaningful for a condition that holds at [now] — the caller has
     * already decided the rule is active, and "when does a thing that is not
     * happening stop happening" has no answer worth showing anyone.
     *
     * Null means "no end this app can promise", and is deliberately not the
     * same claim as "never ends". Both are unshowable, so both are null; the
     * block screen simply names the rule and says nothing about when.
     *
     * The rule throughout is that under-promising is safe and over-promising is
     * not. A block that lifts earlier than announced is a pleasant surprise; one
     * that is still there at the time the phone promised it would end is the
     * app having lied to a child about its own rules, which is the one thing
     * this product cannot afford.
     *
     *  - [Condition.DuringWindow] knows its own end exactly.
     *  - [Condition.AllOf] holds only while every branch does, so it stops when
     *    the first branch stops: the earliest known end. Branches that cannot
     *    say drop out of the comparison, which is safe — they can only make the
     *    real end earlier than the one reported, never later.
     *  - [Condition.AnyOf] reports nothing, even when every branch knows its
     *    own end. It holds while *any* branch does, so a branch that is not
     *    holding now can start later and extend the block past any time
     *    computed from the branches that are. That is precisely the
     *    over-promise above. (An earlier note of mine on #103 claimed an OR
     *    has a knowable end whenever all its branches do — that is wrong for
     *    exactly this reason, and the issue has been corrected.)
     *  - [Condition.Not] reports nothing. "Not at school" stops when school
     *    starts, which is a question about when a condition *begins* — a
     *    different traversal from this one, and not one anything needs yet.
     */
    /**
     * Of two rules blocking the same app, the one to report: whichever lifts
     * last, with no known end beating any end. Only one rule per app reaches
     * PolicyEngine, which then answers "when can I use this again" from it,
     * so keeping the first match told a child a parent's standing block
     * would lift when the bedtime it overlapped with did.
     */
    private fun liftingLast(current: ContextRule?, candidate: ContextRule, now: ZonedDateTime): ContextRule {
        if (current == null) return candidate
        val currentLifts = liftsAt(current.activeWhen, now) ?: return current
        val candidateLifts = liftsAt(candidate.activeWhen, now) ?: return candidate
        return if (candidateLifts.isAfter(currentLifts)) candidate else current
    }

    fun liftsAt(condition: Condition, now: ZonedDateTime, depth: Int = 0): Instant? {
        if (depth > MAX_DEPTH) return null

        return when (condition) {
            is Condition.DuringWindow -> ScheduleResolver.endOfActiveWindow(condition.window, now)

            is Condition.AllOf ->
                condition.conditions.mapNotNull { liftsAt(it, now, depth + 1) }.minOrNull()

            // Same reason as AnyOf: a branch not holding now can start later
            // and keep the count met past any end computed from the others.
            is Condition.AnyOf, is Condition.AtLeast -> null
            is Condition.Not -> null

            // The day boundary is the real end, but this function has no policy
            // to ask for one (see the class doc on under- vs over-promising) —
            // guessing here would risk disagreeing with `PolicyEngine`'s own
            // answer for the dedicated device-budget path this mirrors.
            is Condition.AllowanceSpent -> null

            // A level can change on the next reading; nothing here can promise when.
            is Condition.GlucoseBelow, is Condition.GlucoseAbove, is Condition.GlucoseStale -> null

            is Condition.Always,
            is Condition.OnWifi,
            is Condition.NearDevice,
            is Condition.AtPlace,
            is Condition.BatteryBelow,
            -> null
        }
    }

    /**
     * Every time window anywhere in [condition], however deeply nested (#103).
     *
     * Enforcement sets an exact alarm at the next moment its answer could
     * change, rather than polling. A schedule's edges already fed that; a rule
     * carrying a window would otherwise stay blocked until something unrelated
     * woke the service, which on a quiet phone can be hours. Collected from the
     * whole tree — including under a [Condition.Not] or an [Condition.AnyOf],
     * whose *ends* this module will not promise but whose edges are still
     * exactly when the answer changes.
     */
    fun windowsIn(condition: Condition, depth: Int = 0): List<RecurringWindow> {
        if (depth > MAX_DEPTH) return emptyList()

        return when (condition) {
            is Condition.DuringWindow -> listOf(condition.window)
            is Condition.AllOf -> condition.conditions.flatMap { windowsIn(it, depth + 1) }
            is Condition.AnyOf -> condition.conditions.flatMap { windowsIn(it, depth + 1) }
            is Condition.AtLeast -> condition.conditions.flatMap { windowsIn(it, depth + 1) }
            is Condition.Not -> windowsIn(condition.condition, depth + 1)

            is Condition.Always,
            is Condition.OnWifi,
            is Condition.NearDevice,
            is Condition.AtPlace,
            is Condition.BatteryBelow,
            is Condition.AllowanceSpent,
            is Condition.GlucoseBelow,
            is Condition.GlucoseAbove,
            is Condition.GlucoseStale,
            -> emptyList()
        }
    }

    /** The reading's level if it is recent enough to be the level now, else null. */
    private fun freshGlucose(context: DeviceContext, now: ZonedDateTime): Int? {
        val reading = context.glucose ?: return null
        val age = JavaDuration.between(reading.at, now.toInstant())
        // A reading dated ahead of this phone's clock is not trusted either.
        if (age.isNegative && age.abs().toMinutes() > GlucoseReading.FRESH_FOR_MINUTES) return null
        return reading.mgdl.takeIf { age.toMinutes() < GlucoseReading.FRESH_FOR_MINUTES }
    }

    /** The packages a target covers, following category nesting. */
    private fun resolve(
        target: RuleTarget,
        hierarchy: ResolvedHierarchy,
        installedPackages: Set<PackageName>,
    ): Set<PackageName> = when (target) {
        is RuleTarget.Everything -> installedPackages
        is RuleTarget.Apps -> target.packages
        is RuleTarget.Categories -> target.categories.flatMapTo(mutableSetOf()) { id: CategoryId ->
            hierarchy.packagesIn(id)
        }
        is RuleTarget.Mixed -> target.packages + target.categories.flatMapTo(mutableSetOf()) { id: CategoryId ->
            hierarchy.packagesIn(id)
        }
        is RuleTarget.EverythingExcept -> installedPackages - target.packages
    }

    /**
     * The apps and categories a target names directly, without following
     * category nesting or resolving against what is installed.
     *
     * Unlike [resolve], this is not "which packages does this rule cover" —
     * it is "which budget pools does this rule's [RuleEffect.SetBudget] add
     * to". A category names its own pool, not the flattened packages inside
     * it, which is why [RuleTarget.Categories] answers with the category id
     * itself here and with every nested package there.
     */
    private fun namedIn(target: RuleTarget): Pair<Set<PackageName>, Set<CategoryId>> = when (target) {
        is RuleTarget.Apps -> target.packages to emptySet()
        is RuleTarget.Categories -> emptySet<PackageName>() to target.categories
        is RuleTarget.Mixed -> target.packages to target.categories
        is RuleTarget.Everything, is RuleTarget.EverythingExcept -> emptySet<PackageName>() to emptySet()
    }

    /**
     * The smaller of two budgets, comparing [today]'s value of each.
     *
     * Comparing weekly peaks would let a budget with a low peak but a high value
     * on the day actually being evaluated win over one that is genuinely tighter
     * today — violating "a rule can tighten, never loosen past another rule".
     */
    private fun tightest(
        existing: WeeklyBudget?,
        candidate: WeeklyBudget,
        today: java.time.DayOfWeek,
    ): WeeklyBudget {
        if (existing == null) return candidate
        return if (candidate.forDay(today) < existing.forDay(today)) candidate else existing
    }
}
