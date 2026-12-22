package io.hiki.app.select

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Below this window width the colour palette and the icon picker are bottom sheets (ui-select.md; the app's phone breakpoint). */
internal val PickerSheetBelowWidth: Dp = 600.dp

/** Tests: true or false forces the sheets on or off; null (the default) follows the window width. */
internal val LocalChoicePickersAsSheets = compositionLocalOf<Boolean?> { null }

@Composable
internal fun rememberPickersAsSheets(): Boolean {
    LocalChoicePickersAsSheets.current?.let { return it }
    val windowWidth = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
    return windowWidth < PickerSheetBelowWidth
}

/** The phone form of both pickers: a modal bottom sheet (drag handle, 28 dp top corners), opened fully expanded like the presence sheet. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChoiceBottomSheet(containerColor: Color, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded)),
        containerColor = containerColor,
        modifier = Modifier.testTag(SelectTestTags.SHEET),
        content = { content() },
    )
}

/** Keeps sheet content clear of the system navigation bar. */
internal fun Modifier.sheetInsets(): Modifier = navigationBarsPadding()
