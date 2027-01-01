package dev.schrammel.protego_parentis.ui

import android.app.Activity
import android.content.DialogInterface
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.format.formatDuration
import kotlin.time.Duration.Companion.minutes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog

/**
 * #418: a budget/threshold slider cannot be dragged to a position that formats
 * as "No limit" yet saves 0 (which encodes as a 1-minute budget, or an
 * always-true AllowanceSpent threshold).
 */
@RunWith(RobolectricTestRunner::class)
class SliderDialogTest {

    private fun findSeekBar(root: android.view.View): SeekBar? {
        if (root is SeekBar) return root
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                findSeekBar(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun sliderValueLabel(root: android.view.View): String? {
        if (root is android.widget.LinearLayout) {
            val kids = (0 until root.childCount).map { root.getChildAt(it) }
            if (kids.any { it is SeekBar }) {
                kids.filterIsInstance<TextView>().firstOrNull()?.let { return it.text.toString() }
            }
        }
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                sliderValueLabel(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    @Test
    fun `sliderDialog with minProgress clamps dragging to 0 and never calls onChosen with 0`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        var chosen: Int? = null
        activity.sliderDialog(
            title = "Limit",
            max = LimitSlider.MAX_STEPS,
            initialProgress = 10,
            minProgress = LimitSlider.progressFor(LimitSlider.MIN_BUDGET_MINUTES),
            format = { LimitSlider.minutesFor(it).toString() },
        ) { chosen = it }

        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val bar = findSeekBar(dialog.window!!.decorView)!!
        shadowOf(bar).onSeekBarChangeListener!!.onProgressChanged(bar, 0, true)

        assertTrue("bar must clamp to minProgress, got ${bar.progress}", bar.progress >= 1)
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val result = requireNotNull(chosen)
        assertTrue(result >= 1)
        assertTrue(LimitSlider.minutesFor(result) >= LimitSlider.MIN_BUDGET_MINUTES)
    }

    @Test
    fun `sliderDialog with minProgress displays snapped duration rather than No limit`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.sliderDialog(
            title = "Limit",
            max = LimitSlider.MAX_STEPS,
            initialProgress = LimitSlider.progressFor(1),
            minProgress = LimitSlider.progressFor(LimitSlider.MIN_BUDGET_MINUTES),
            format = { activity.formatDuration(LimitSlider.minutesFor(it).minutes) },
        ) { }

        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val label = sliderValueLabel(dialog.window!!.decorView)
        assertEquals(activity.formatDuration(5.minutes), label)
    }

    @Test
    fun `goal limitSliderBlock clamps to a positive target and labels the initial thumb position`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        var changed: Int? = null
        val block = activity.limitSliderBlock(
            initialMinutes = 23,
            minMinutes = LimitSlider.MIN_BUDGET_MINUTES,
            showNoLimitAtZero = false,
            onChanged = { changed = it },
        )
        val bar = findSeekBar(block)!!
        assertEquals(LimitSlider.progressFor(23), bar.progress)
        assertTrue(bar.minimumHeight >= activity.dimen(R.dimen.touch_target))
        shadowOf(bar).onSeekBarChangeListener!!.onProgressChanged(bar, 0, true)
        assertEquals(5, changed)

        val noLimit = activity.getString(R.string.format_no_limit_capitalized)
        val firstText = sliderValueLabel(block)
        assertTrue(firstText != noLimit)
        assertFalse(firstText.isNullOrBlank())
    }
}
