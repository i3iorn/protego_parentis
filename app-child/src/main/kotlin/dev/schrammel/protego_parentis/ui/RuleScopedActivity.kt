package dev.schrammel.protego_parentis.ui

import android.os.Bundle
import android.widget.LinearLayout
import dev.schrammel.protego_parentis.ui.rules.RuleScope
import dev.schrammel.protego_parentis.ui.rules.RuleTargets

/**
 * The lifecycle every rules screen shares.
 *
 * Each of these screens resolves the ruleset it edits from its `Intent`, shows
 * one scrolling column, and re-renders that column after the PIN is entered.
 * That sequence was copied into every rule screen by hand; what differs is only
 * [prepare] and [render].
 *
 * This is deliberately not the base for every gated screen. [AppPickerActivity]
 * resolves lazily after its list is built, [CategoryEditActivity] replaces the
 * whole column with a freshly built layout, and the goal and device-control
 * screens edit no ruleset at all — those stay on [ParentGatedActivity].
 */
abstract class RuleScopedActivity : ParentGatedActivity() {

    protected lateinit var target: RuleScope
    protected lateinit var column: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        target = RuleTargets.resolve(this) ?: return finish()
        column = contentColumn()
        prepare()
        showColumn(column)
    }

    /** Build the parts that must exist before the column is shown. */
    protected open fun prepare() = Unit

    override fun onGatedContentVisible() {
        if (!requireStillInFamily(target)) return
        render()
    }

    /** Draw the screen for [target]. Called on every visit, not just the first. */
    protected abstract fun render()
}
