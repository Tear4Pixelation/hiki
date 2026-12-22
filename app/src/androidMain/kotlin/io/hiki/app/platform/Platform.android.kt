package io.hiki.app.platform

import androidx.compose.ui.input.pointer.PointerIcon
import android.animation.ValueAnimator
import io.hiki.app.properties.CalendarDate
import io.hiki.app.sidebar.InputKind
import java.time.LocalDate
import android.view.PointerIcon as AndroidPointerIcon

internal actual fun primaryInputKind(): InputKind = InputKind.Touch

internal actual val horizontalResizePointerIcon: PointerIcon =
    PointerIcon(AndroidPointerIcon.TYPE_HORIZONTAL_DOUBLE_ARROW)

internal actual fun isApplePlatform(): Boolean = false

internal actual fun isWebPlatform(): Boolean = false

internal actual fun preventMiddleClickAutoscroll() {}

internal actual fun prefersReducedMotion(): Boolean = !ValueAnimator.areAnimatorsEnabled()

internal actual fun localToday(): CalendarDate = LocalDate.now().let { CalendarDate(it.year, it.monthValue, it.dayOfMonth) }

internal actual fun millisUntilLocalMidnight(): Long {
    val now = java.time.ZonedDateTime.now()
    val midnight = now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
    return java.time.Duration.between(now, midnight).toMillis()
}

internal actual fun textInputHasDomFocus(): Boolean = true

internal actual fun focusComposeCanvas() {}

internal actual fun startFieldKeyHold() {}

internal actual fun takeHeldFieldKeys(): List<HeldKey> = emptyList()

internal actual fun replayKeysToPage(keys: List<HeldKey>) {}
