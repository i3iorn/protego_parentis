package dev.schrammel.protego_parentis

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.annotation.StringRes

/**
 * Registers a notification channel, or updates the one already registered.
 *
 * Every notifier in this app builds the same object: an id, a localised name and
 * description, an importance, and sometimes one or two flags on top. Six copies
 * of that meant a new channel could quietly forget its description, and a second
 * channel could be created for a story the child already had a switch for.
 *
 * Re-creating an existing channel with identical settings is a no-op, so every
 * notifier can call this in its constructor without checking first.
 */
internal fun Context.ensureNotificationChannel(
    id: String,
    @StringRes name: Int,
    @StringRes description: Int,
    importance: Int,
    configure: NotificationChannel.() -> Unit = {},
) {
    val notifications = checkNotNull(getSystemService(NotificationManager::class.java))
    notifications.createNotificationChannel(
        NotificationChannel(id, getString(name), importance).apply {
            this.description = getString(description)
            configure()
        },
    )
}
