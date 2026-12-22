package io.hiki.app.reminders

import platform.Foundation.NSDate
import platform.Foundation.NSTimeZone
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.localTimeZone

internal actual fun deviceTimeZone(): String = NSTimeZone.localTimeZone.name

internal actual fun deviceUtcOffsetMinutes(epochMillis: Long): Int =
    (NSTimeZone.localTimeZone.secondsFromGMTForDate(NSDate.dateWithTimeIntervalSince1970(epochMillis / 1_000.0)) / 60).toInt()

/** v1, as on Android: no iOS notification; the snackbar and the Inbox show it. */
internal actual fun showSystemNotification(title: String, body: String, onClick: () -> Unit) = Unit

internal actual fun requestSystemNotificationPermission() = Unit
