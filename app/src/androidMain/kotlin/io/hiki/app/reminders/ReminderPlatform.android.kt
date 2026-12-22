package io.hiki.app.reminders

internal actual fun deviceTimeZone(): String = java.time.ZoneId.systemDefault().id

internal actual fun deviceUtcOffsetMinutes(epochMillis: Long): Int =
    java.time.ZoneId.systemDefault().rules.getOffset(java.time.Instant.ofEpochMilli(epochMillis)).totalSeconds / 60

/** v1: no Android notification (no context here, and S4 brings background delivery); the snackbar and Inbox show it. */
internal actual fun showSystemNotification(title: String, body: String, onClick: () -> Unit) = Unit

internal actual fun requestSystemNotificationPermission() = Unit
