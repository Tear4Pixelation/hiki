package io.hiki.app.reminders

import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.image.BufferedImage

internal actual fun deviceTimeZone(): String = java.time.ZoneId.systemDefault().id

internal actual fun deviceUtcOffsetMinutes(epochMillis: Long): Int =
    java.time.ZoneId.systemDefault().rules.getOffset(java.time.Instant.ofEpochMilli(epochMillis)).totalSeconds / 60

/** The tray icon the desktop app adds on its first reminder (AWT: libnotify/DBus on Linux, native elsewhere). */
private object ReminderTray {
    private var icon: TrayIcon? = null
    private var onClick: (() -> Unit)? = null

    @Synchronized
    fun show(title: String, body: String, click: () -> Unit) {
        if (java.awt.GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) return
        val tray = runCatching { SystemTray.getSystemTray() }.getOrNull() ?: return
        val existing = icon ?: TrayIcon(BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB), "Hiki").also { created ->
            created.isImageAutoSize = true
            created.addActionListener { onClick?.invoke() }
            if (runCatching { tray.add(created) }.isFailure) return
            icon = created
        }
        onClick = click
        existing.displayMessage(title, body, TrayIcon.MessageType.NONE)
    }
}

internal actual fun showSystemNotification(title: String, body: String, onClick: () -> Unit) {
    runCatching { ReminderTray.show(title, body, onClick) }
}

internal actual fun requestSystemNotificationPermission() = Unit
