package dev.schrammel.protego_parentis.ui

import android.content.Context
import android.content.Intent
import dev.schrammel.protego_parentis.sync.RosterStore
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.ui.rules.RuleTargets

/**
 * Where "Rules" from a home screen actually goes (#43, rules-UX phase A).
 *
 * It opens the rules list ([ContextRulesActivity]) directly — "Rules" has
 * to mean rules, and the controls hub that used to sit in between was a level
 * with no meaning of its own ("Rules → Rules" before a rule was ever shown).
 * The controls that used to live behind that hub are in the home screen's menu
 * now, and [launchControl] opens them.
 *
 * With one managed phone — every family today — this never shows a picker at
 * all: [ContextRulesActivity] opens directly, targeting that one child. Nothing
 * here so much as constructs [ChildPickerActivity] unless the roster actually
 * holds a second one, which is what keeps a single-child family from ever
 * seeing a hint that a second could exist (the constraint recorded on #43).
 */
object RulesEntry {
    fun launch(context: Context) {
        val children = RosterStore(context).children()
        if (children.size <= 1) {
            context.startActivity(ContextRulesActivity.intent(context, children.singleOrNull()?.id))
        } else {
            context.startActivity(ChildPickerActivity.rulesIntent(context))
        }
    }

    /**
     * Opens one of the controls — categories, app limits, the web filter — for
     * the phone this screen is about.
     *
     * A parent's phone holds no rules of its own, so every one of these is
     * really about a child's phone: with one child it opens for that child
     * directly, and with several the reader picks which one first. A child's
     * own phone has no children in the roster at all, so every one of them
     * opens for this phone.
     */
    internal fun launchControl(context: Context, destination: HomeDestination) {
        val children = RosterStore(context).children()
        if (children.size <= 1) {
            context.startActivity(controlIntent(context, destination, children.singleOrNull()?.id))
        } else {
            context.startActivity(ChildPickerActivity.rulesIntent(context, destination))
        }
    }

    /** The control screen for [destination] on [childId]'s phone. */
    internal fun controlIntentFor(
        context: Context,
        destination: HomeDestination,
        childId: DeviceId,
    ): Intent = controlIntent(context, destination, childId)

    /**
     * The control screen for [destination], for [childId] - or for this phone
     * when [childId] is null, which is what a child's own phone means.
     */
    private fun controlIntent(
        context: Context,
        destination: HomeDestination,
        childId: DeviceId?,
    ): Intent = when (destination) {
        // The rules list itself: opens [ContextRulesActivity] for [childId]
        // (or this phone when [childId] is null).
        HomeDestination.RULES -> ContextRulesActivity.intent(context, childId)
        HomeDestination.CONTEXT_RULES -> ContextRulesActivity.intent(context, childId)
        HomeDestination.CATEGORIES ->
            RuleTargets.putExtra(Intent(context, CategoriesActivity::class.java), childId)
        HomeDestination.APP_LIMITS -> AppLimitsActivity.intent(context, childId)
        HomeDestination.APP_CONTROL -> AppControlActivity.intent(context, childId)
        HomeDestination.WEB_FILTER -> WebFilterActivity.intent(context, childId)
        HomeDestination.PLACES -> PlacesActivity.intent(context, childId)
        HomeDestination.NIGHTSCOUT -> NightscoutActivity.intent(context)
        HomeDestination.GOAL -> GoalActivity.intent(context, childId)
        // Bonus time is one screen on either phone: it applies locally where
        // the grant store lives and sends a message where it does not, and
        // which of those this is follows from whose phone this is — see
        // BonusActivity.
        HomeDestination.BONUS -> BonusActivity.intent(context, childId)
        HomeDestination.REQUEST_INBOX -> InboxActivity.intent(context)
        HomeDestination.AUTO_APPROVE -> AutoApprovalActivity.intent(context, childId)
        else -> error("$destination is not a control")
    }
}

