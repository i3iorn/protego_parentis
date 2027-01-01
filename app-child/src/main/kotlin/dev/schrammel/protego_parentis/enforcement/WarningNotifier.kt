package dev.schrammel.protego_parentis.enforcement

import android.app.NotificationManager
import dev.schrammel.protego_parentis.ensureNotificationChannel
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import dev.schrammel.protego_parentis.AppRegistry
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.model.BudgetLevel
import dev.schrammel.protego_parentis.model.BudgetStatus
import dev.schrammel.protego_parentis.model.Defaults
import dev.schrammel.protego_parentis.format.formatDuration
import dev.schrammel.protego_parentis.policy.PolicyClock
import java.time.LocalDate
import java.time.ZoneId

/**
 * Drives the warning ladder (ST-3).
 *
 * Fires once per level change, not once per evaluation — a notification every
 * minute for the last ten minutes of the day would train the teen to swipe them
 * away without reading, which defeats the point of warning at all.
 */
class WarningNotifier(context: Context) {

    private val appContext = context.applicationContext
    private val notifications =
        checkNotNull(appContext.getSystemService(NotificationManager::class.java))
    private val prefs = appContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    init {
        appContext.ensureNotificationChannel(
            id = CHANNEL_ID,
            name = R.string.warning_channel_name,
            description = R.string.warning_channel_description,
            // HIGH: a limit about to bite is the one thing that must be seen
            // before it happens, not discovered afterwards.
            importance = NotificationManager.IMPORTANCE_HIGH,
        )
    }

    fun onEvaluated(
        budget: BudgetStatus,
        policyDay: LocalDate,
        dayBoundaryHour: Int = Defaults.DAY_BOUNDARY_HOUR,
        timeZone: ZoneId = ZoneId.systemDefault(),
    ) {
        val level = budget.level
        val lastLevel = lastLevelFor(policyDay)
        val preferences = NotificationPreferences(appContext)

        // Reset upward (NORMAL, or bonus time stepping back up the ladder):
        // cancel the old countdown warning rather than leaving it in the shade (#413).
        if (level == BudgetLevel.NORMAL ||
            (lastLevel != null && level.ordinal < lastLevel.ordinal)
        ) {
            notifications.cancel(NOTIFICATION_ID)
            remember(level, policyDay)
            return
        }

        // Unchanged or same-day repeat on the same level: never re-notify.
        if (lastLevel != null && level.ordinal <= lastLevel.ordinal) {
            remember(level, policyDay)
            return
        }
        remember(level, policyDay)

        if (level == BudgetLevel.EXHAUSTED) {
            // Never stack two alerts on the same "warnings" channel at exhaustion.
            // BlockNotifier posts the single budget-exhausted alert when enabled (#413).
            notifications.cancel(NOTIFICATION_ID)
            if (preferences.isEnabled(NotificationKind.BLOCK_STARTED)) return
            if (!preferences.isEnabled(NotificationKind.TIME_WARNING)) return

            val resetAt = PolicyClock.dayEnd(policyDay, timeZone, dayBoundaryHour)
            val local = resetAt.atZone(timeZone).toLocalTime()
            val text = appContext.getString(
                R.string.warn_exhausted,
                "%02d:%02d".format(local.hour, local.minute),
            )
            notifications.notify(
                NOTIFICATION_ID,
                NotificationCompat.Builder(appContext, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(appContext.getString(R.string.warn_title))
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setAutoCancel(true)
                    .setContentIntent(AppRegistry.notificationUx.openHome(NOTIFICATION_ID))
                    .build(),
            )
            return
        }

        val text = when (level) {
            BudgetLevel.NORMAL, BudgetLevel.EXHAUSTED -> return
            BudgetLevel.NOTICE ->
                appContext.getString(R.string.warn_notice, appContext.formatDuration(budget.remaining))
            BudgetLevel.GRACE ->
                appContext.getString(R.string.warn_grace, appContext.formatDuration(budget.remaining))
        }

        // Silenced by choice rather than by not being built: a family that would
        // rather not be warned still gets the limit, just not the countdown.
        if (!preferences.isEnabled(NotificationKind.TIME_WARNING)) return

        notifications.notify(
            NOTIFICATION_ID,
            NotificationCompat.Builder(appContext, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(appContext.getString(R.string.warn_title))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(AppRegistry.notificationUx.openHome(NOTIFICATION_ID))
                .build(),
        )
    }

    private fun lastLevelFor(day: LocalDate): BudgetLevel? {
        if (prefs.getString(KEY_DAY, null) != day.toString()) return null
        val name = prefs.getString(KEY_LEVEL, null) ?: return null
        return runCatching { BudgetLevel.valueOf(name) }.getOrNull()
    }

    private fun remember(level: BudgetLevel, day: LocalDate) {
        prefs.edit {
            putString(KEY_DAY, day.toString())
            putString(KEY_LEVEL, level.name)
        }
    }

    private companion object {
        const val FILE_NAME = "warnings"
        const val KEY_DAY = "day"
        const val KEY_LEVEL = "level"
        const val CHANNEL_ID = "warnings"
        const val NOTIFICATION_ID = NotificationIds.WARNING
    }
}
