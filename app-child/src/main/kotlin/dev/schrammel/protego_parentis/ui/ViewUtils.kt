package dev.schrammel.protego_parentis.ui

import android.content.Context
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import androidx.annotation.DimenRes
import androidx.annotation.StyleRes
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import dev.schrammel.protego_parentis.model.Defaults

/**
 * Resolves a dimension resource to pixels.
 *
 * These screens are built in code rather than XML, so every padding would
 * otherwise be a bare number repeated across a dozen files. Going through
 * `res/values/dimens.xml` keeps the spacing scale in one editable place.
 */
internal fun Context.dimen(@DimenRes id: Int): Int = resources.getDimensionPixelSize(id)

/** Applies one of the roles from `res/values/styles.xml`. */
internal fun TextView.styleAs(@StyleRes appearance: Int): TextView = apply {
    setTextAppearance(appearance)
}

/**
 * Makes a slider announce [spoken] rather than its raw percentage.
 *
 * A bare `SeekBar` reports its value to TalkBack as "50 percent" — useless for a
 * control whose whole purpose is choosing minutes. The delegate replaces both the
 * node's text (what focus announces) and its event text (what a change announces)
 * with the same string the visible label shows.
 */
internal fun View.bindAccessibleValue(spoken: () -> String) {
    ViewCompat.setAccessibilityDelegate(this, accessibleValueDelegate(spoken))
}

/**
 * The delegate [bindAccessibleValue] installs, exposed so its two overrides can
 * be tested directly without a live accessibility service — Robolectric will not
 * call them on its own.
 */
internal fun accessibleValueDelegate(spoken: () -> String): AccessibilityDelegateCompat =
    object : AccessibilityDelegateCompat() {
        override fun onInitializeAccessibilityNodeInfo(
            host: View,
            info: AccessibilityNodeInfoCompat
        ) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.text = spoken()
            info.contentDescription = spoken()
        }

        override fun onPopulateAccessibilityEvent(host: View, event: AccessibilityEvent) {
            super.onPopulateAccessibilityEvent(host, event)
            event.text.clear()
            event.text.add(spoken())
        }
    }

/**
 * The shared configuration of every "how many minutes?" slider.
 *
 * A [android.widget.SeekBar] only counts in whole steps from zero, so a limit in
 * minutes has to be divided by the step size going in and multiplied coming out.
 * Doing that inline in three screens meant three chances to use a different step
 * size and quietly produce different rounding in each.
 */
internal object LimitSlider {
    const val STEP_MINUTES = 5
    private const val FINE_STEPS = 48
    private const val COARSE_STEP_MINUTES = 30

    val MAX_MINUTES: Int get() = Defaults.MAX_DAILY_LIMIT.inWholeMinutes.toInt()

    /** 48 five-minute steps up to 4 hours, then 30-minute steps up to MAX_DAILY_LIMIT. */
    val MAX_STEPS: Int get() = FINE_STEPS + (MAX_MINUTES - FINE_STEPS * STEP_MINUTES) / COARSE_STEP_MINUTES

    /** Minimum step a budget or allowance slider may save (0 would mean 1m after codec clamping, or an always-true threshold). */
    const val MIN_BUDGET_MINUTES = STEP_MINUTES

    fun minutesFor(progress: Int): Int {
        val p = progress.coerceIn(0, MAX_STEPS)
        return if (p <= FINE_STEPS) {
            p * STEP_MINUTES
        } else {
            FINE_STEPS * STEP_MINUTES + (p - FINE_STEPS) * COARSE_STEP_MINUTES
        }
    }

    /** Nearest step for [minutes]; any positive value lands on at least 1 step so a budget never rounds to 0. */
    fun progressFor(minutes: Int): Int {
        val m = minutes.coerceIn(0, MAX_MINUTES)
        val fineMax = FINE_STEPS * STEP_MINUTES
        return when {
            m == 0 -> 0
            m <= fineMax -> ((m + STEP_MINUTES / 2) / STEP_MINUTES).coerceIn(1, FINE_STEPS)
            else -> (FINE_STEPS + (m - fineMax + COARSE_STEP_MINUTES / 2) / COARSE_STEP_MINUTES).coerceIn(FINE_STEPS + 1, MAX_STEPS)
        }
    }

    fun snapMinutes(minutes: Int): Int = minutesFor(progressFor(minutes))
}
