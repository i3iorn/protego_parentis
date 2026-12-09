package dev.schrammel.protego_parentis.ui

import android.content.Context
import dev.schrammel.protego_parentis.sync.RosterStore

/**
 * Where "which parts of the app" from a parent's phone actually goes (#91).
 *
 * The same shape as [RulesEntry] and for the same reason: with one managed
 * phone \u2014 every family today \u2014 this never shows a picker at all,
 * [FeatureSettingsActivity] opens directly, targeting that one child. With
 * several, [ChildPickerActivity] in FEATURES mode asks which one first.
 */
object FeatureSettingsEntry {
    fun launch(context: Context) {
        val children = RosterStore(context).children()
        if (children.size <= 1) {
            context.startActivity(FeatureSettingsActivity.intent(context, children.singleOrNull()?.id))
        } else {
            context.startActivity(ChildPickerActivity.featuresIntent(context))
        }
    }
}
