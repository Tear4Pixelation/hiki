package io.hiki.app.platform

import androidx.compose.ui.input.pointer.PointerIcon
import io.hiki.app.properties.CalendarDate
import io.hiki.app.sidebar.InputKind
import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarUnitDay
import platform.Foundation.NSCalendarUnitMonth
import platform.Foundation.NSCalendarUnitYear
import platform.Foundation.NSCalendarIdentifierGregorian
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSinceDate
import platform.UIKit.UIAccessibilityIsReduceMotionEnabled

internal actual fun primaryInputKind(): InputKind = InputKind.Touch

internal actual val horizontalResizePointerIcon: PointerIcon = PointerIcon.Default

internal actual fun isApplePlatform(): Boolean = true

internal actual fun isWebPlatform(): Boolean = false

internal actual fun preventMiddleClickAutoscroll() {}

internal actual fun prefersReducedMotion(): Boolean = UIAccessibilityIsReduceMotionEnabled()

/** Gregorian whatever calendar the device shows (Buddhist, Japanese), in the device's time zone. */
private fun gregorianCalendar(): NSCalendar = NSCalendar(calendarIdentifier = NSCalendarIdentifierGregorian)

internal actual fun localToday(): CalendarDate {
    val parts = gregorianCalendar().components(NSCalendarUnitYear or NSCalendarUnitMonth or NSCalendarUnitDay, fromDate = NSDate())
    return CalendarDate(parts.year.toInt(), parts.month.toInt(), parts.day.toInt())
}

internal actual fun millisUntilLocalMidnight(): Long {
    val calendar = gregorianCalendar()
    val now = NSDate()
    val tomorrow = calendar.dateByAddingUnit(NSCalendarUnitDay, value = 1, toDate = calendar.startOfDayForDate(now), options = 0u) ?: return 60_000L
    return (tomorrow.timeIntervalSinceDate(now) * 1_000).toLong().coerceAtLeast(1)
}

internal actual fun textInputHasDomFocus(): Boolean = true

internal actual fun focusComposeCanvas() {}

internal actual fun startFieldKeyHold() {}

internal actual fun takeHeldFieldKeys(): List<HeldKey> = emptyList()

internal actual fun replayKeysToPage(keys: List<HeldKey>) {}
