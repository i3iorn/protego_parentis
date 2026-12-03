package dev.schrammel.protego_parentis.ui

import android.app.Activity
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import dev.schrammel.protego_parentis.R

/**
 * The two rows every "what this phone does" screen is made of.
 *
 * The features screen and the notification screen had each built the same
 * padding, the same caption line and the same always-on variant by hand. The
 * parts that differ — where a title comes from, what a switch writes — stay in
 * each screen; what a row looks like is decided here.
 */

/** A row with a switch, a title, and the line explaining what the switch does. */
internal fun Activity.switchSettingRow(
    @StringRes title: Int,
    @StringRes detail: Int,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
): LinearLayout = settingRow {
    addView(
        CheckBox(context).apply {
            setText(title)
            isChecked = checked
            setOnCheckedChangeListener { _, wanted -> onCheckedChange(wanted) }
        },
    )
    addView(
        TextView(context).apply {
            setText(detail)
            styleAs(R.style.TextAppearance_Dementor_Caption)
        },
    )
}

/**
 * A row for something that cannot be switched off: the title and the reason it
 * stays, without a control that would only pretend to offer a choice.
 */
internal fun Activity.fixedSettingRow(
    @StringRes title: Int,
    @StringRes detail: Int,
): LinearLayout = settingRow {
    addView(
        TextView(context).apply {
            setText(title)
            styleAs(R.style.TextAppearance_Dementor_ListItem)
        },
    )
    addView(
        TextView(context).apply {
            setText(detail)
            styleAs(R.style.TextAppearance_Dementor_Caption)
        },
    )
}

private fun Activity.settingRow(build: LinearLayout.() -> Unit): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP)
        setPadding(0, dimen(R.dimen.space_sm), 0, dimen(R.dimen.space_sm))
        build()
    }
