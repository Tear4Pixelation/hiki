@file:OptIn(ExperimentalWasmJsInterop::class)

package io.hiki.app.reminders

private fun browserTimeZone(): String = js("(Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC')")

private fun browserOffsetMinutes(epochMillis: Double): Int = js("-new Date(epochMillis).getTimezoneOffset()")

internal actual fun deviceTimeZone(): String = browserTimeZone()

internal actual fun deviceUtcOffsetMinutes(epochMillis: Long): Int = browserOffsetMinutes(epochMillis.toDouble())

private fun notificationsGranted(): Boolean = js("(typeof Notification !== 'undefined' && Notification.permission === 'granted')")

private fun notify(title: String, body: String, onClick: () -> Unit): Unit = js(
    "{ const shown = new Notification(title, { body: body, tag: 'hiki-reminder-' + title }); shown.onclick = () => { window.focus(); onClick(); shown.close(); }; }",
)

private fun askPermission(): Unit = js("{ if (typeof Notification !== 'undefined' && Notification.permission === 'default') Notification.requestPermission(); }")

internal actual fun showSystemNotification(title: String, body: String, onClick: () -> Unit) {
    if (notificationsGranted()) runCatching { notify(title, body, onClick) }
}

internal actual fun requestSystemNotificationPermission() {
    runCatching { askPermission() }
}
