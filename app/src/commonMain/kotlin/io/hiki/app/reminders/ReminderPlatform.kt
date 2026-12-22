package io.hiki.app.reminders

/** The device's IANA time zone ("Europe/Berlin"; "UTC" where none is known). docs/scheduler.md §2.10. */
internal expect fun deviceTimeZone(): String

/** The device zone's offset from UTC at [epochMillis], in minutes east (DST-correct for that instant). */
internal expect fun deviceUtcOffsetMinutes(epochMillis: Long): Int

/**
 * An OS notification while the app runs (docs/scheduler.md §2.5): the desktop tray's message, the web Notification API
 * when permitted. Android: none in v1 (S4 brings background delivery). [onClick] opens the reminder where the platform
 * reports clicks.
 */
internal expect fun showSystemNotification(title: String, body: String, onClick: () -> Unit)

/**
 * Asks for permission to show OS notifications where the platform asks (web: once, the first time someone sets a
 * reminder; never on load). Elsewhere a no-op.
 */
internal expect fun requestSystemNotificationPermission()
