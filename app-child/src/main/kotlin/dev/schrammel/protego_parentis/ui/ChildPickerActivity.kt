package dev.schrammel.protego_parentis.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.LinearLayout
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.enumOrNull
import dev.schrammel.protego_parentis.sync.RosterStore

/**
 * Which managed phone to open a screen for — only ever reached when a parent's
 * family has more than one.
 *
 * One picker for every door that used to have its own: "Rules" and each of its
 * controls, and "which parts of the app", all land here, told apart by the
 * [ChildPickerMode] in the intent. The two pickers this replaces were the same
 * screen twice (list the children, tap one, open the target for it) — they
 * differed only in where a tap went and in the title above the list, which is
 * not a reason to maintain two activities, two manifest entries and two tests.
 *
 * With one managed phone — every family today — no picker shows at all: the
 * callers ([RulesEntry], [FeatureSettingsEntry]) open the target directly for
 * that one child. Nothing here so much as hints that a second phone could
 * exist, which is the constraint recorded on #43.
 */
class ChildPickerActivity : ParentRoleActivity() {

    private lateinit var column: LinearLayout
    private var mode: ChildPickerMode = ChildPickerMode.RULES
    private var destination: HomeDestination? = null

    override fun onParentPhoneReady(savedInstanceState: Bundle?) {
        mode = intent.getStringExtra(EXTRA_MODE)?.let { enumOrNull<ChildPickerMode>(it) }
            ?: ChildPickerMode.RULES
        destination = intent.getStringExtra(EXTRA_DESTINATION)?.let { enumOrNull<HomeDestination>(it) }
        column = contentColumn()
        showColumn(column)
        render()
    }

    override fun onParentPhoneResumed() = render()

    private fun render() {
        column.removeAllViews()
        column.addView(
            screenTitle(
                getString(
                    if (mode == ChildPickerMode.FEATURES) {
                        R.string.features_picker_title
                    } else {
                        R.string.rules_picker_title
                    },
                ),
            ),
        )
        column.addView(
            captionText(
                getString(
                    if (mode == ChildPickerMode.FEATURES) {
                        R.string.features_picker_hint
                    } else {
                        R.string.rules_picker_hint
                    },
                ),
            ),
        )

        val children = RosterStore(this).children()
        column.addView(
            group(
                children.map { child ->
                    navigationRow(title = child.name, subtitle = "") {
                        startActivity(targetIntent(child.id))
                    }
                },
            ),
        )
    }

    private fun targetIntent(childId: dev.schrammel.protego_parentis.sync.core.DeviceId): Intent = when (mode) {
        ChildPickerMode.FEATURES -> FeatureSettingsActivity.intent(this, childId)
        ChildPickerMode.RULES -> {
            val chosen = destination
            if (chosen == null) {
                ContextRulesActivity.intent(this, childId)
            } else {
                RulesEntry.controlIntentFor(this, chosen, childId)
            }
        }
    }

    companion object {
        private const val EXTRA_MODE = "childPickerMode"
        private const val EXTRA_DESTINATION = "childPickerDestination"

        internal fun rulesIntent(context: Context, destination: HomeDestination? = null): Intent =
            Intent(context, ChildPickerActivity::class.java)
                .apply {
                    putExtra(EXTRA_MODE, ChildPickerMode.RULES.name)
                    destination?.let { putExtra(EXTRA_DESTINATION, it.name) }
                }

        internal fun featuresIntent(context: Context): Intent =
            Intent(context, ChildPickerActivity::class.java)
                .apply { putExtra(EXTRA_MODE, ChildPickerMode.FEATURES.name) }
    }
}

/** What the picker is choosing a phone *for*. */
internal enum class ChildPickerMode {
    RULES,
    FEATURES,
}
