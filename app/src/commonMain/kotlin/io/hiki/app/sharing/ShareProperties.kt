package io.hiki.app.sharing

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.ui.menu.HikiMenuDefaults
import io.hiki.app.ui.menu.HikiMenuScope
import io.hiki.app.ui.menu.HikiPanelMenu
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.PropertyAccess

/*
 * The share dialog's property access (ui-share.md §1.10, approved 2026-11-21, Protiki/property-access/): the level
 * menu's Properties panel for people and links outside the workspace, and the note under the people list.
 */

/** Test tags of the Properties panel. */
object SharePropertiesTags {
    const val VIEW = "share-props-view"
    const val EDIT = "share-props-edit"
    const val NOTE = "share-props-note"

    /** The link editor's rows (§1.7 section 3). */
    const val EDITOR_VIEW = "share-link-props-view"
    const val EDITOR_EDIT = "share-link-props-edit"
}

/**
 * A checkbox row of the link editor (§1.7 section 3): the M3 checkbox in the leading slot, checked in the level menu's
 * selected colours ([HikiMenuDefaults.colors], as its Properties panel), the whole row toggles it. Disabled: the row
 * dims to 38 % and the box takes `onSurface`, as in the menu.
 */
@Composable
internal fun CheckboxListRow(
    index: Int,
    count: Int,
    headline: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    supporting: String? = null,
    enabled: Boolean = true,
    testTag: String? = null,
) {
    val colorScheme = MaterialTheme.colorScheme
    val menuColors = HikiMenuDefaults.colors()
    val boxColors = CheckboxDefaults.colors().copy(
        checkedCheckmarkColor = if (enabled) menuColors.selectedContent else colorScheme.surface,
        uncheckedCheckmarkColor = Color.Transparent,
        checkedBoxColor = menuColors.selectedContainer,
        uncheckedBoxColor = Color.Transparent,
        disabledCheckedBoxColor = colorScheme.onSurface,
        disabledUncheckedBoxColor = Color.Transparent,
        disabledIndeterminateBoxColor = colorScheme.onSurface,
        checkedBorderColor = menuColors.selectedContainer,
        uncheckedBorderColor = colorScheme.onSurface,
        disabledBorderColor = colorScheme.onSurface,
        disabledUncheckedBorderColor = colorScheme.onSurface,
        disabledIndeterminateBorderColor = colorScheme.onSurface,
    )
    ShareListRow(
        index = index,
        count = count,
        headline = headline,
        supporting = supporting?.let(::AnnotatedString),
        leading = {
            Box(Modifier.size(HikiMenuDefaults.IconSize), contentAlignment = Alignment.Center) {
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                    Checkbox(checked = checked, onCheckedChange = null, enabled = enabled, colors = boxColors)
                }
            }
        },
        onClick = { onChange(!checked) },
        enabled = enabled,
        role = Role.Checkbox,
        modifier = (if (testTag != null) Modifier.testTag(testTag) else Modifier).semantics { toggleableState = ToggleableState(checked) },
    )
}

/**
 * The level menu's Properties panel for [level] (null for No access: no panel): "Can view properties" (Off: only types
 * and tags show) and, with Can edit, "Can edit properties" (needs Can view properties; turning view off turns edit off,
 * turning view on leaves edit off). Full access: both checked and disabled, "Included in Full access".
 */
fun propertiesPanel(level: AccessLevel, access: PropertyAccess, onChange: (PropertyAccess) -> Unit): (HikiMenuScope.() -> Unit)? {
    if (level == AccessLevel.None) return null
    return {
        group(label = "Properties") {
            if (level == AccessLevel.Full) {
                checkboxItem("Can view properties", checked = true, onClick = {}, enabled = false, supportingText = "Included in Full access", modifier = Modifier.testTag(SharePropertiesTags.VIEW))
                checkboxItem("Can edit properties", checked = true, onClick = {}, enabled = false, supportingText = "Included in Full access", modifier = Modifier.testTag(SharePropertiesTags.EDIT))
                return@group
            }
            checkboxItem(
                "Can view properties",
                checked = access.canView,
                // Off takes edit with it; on again leaves edit off.
                onClick = { view -> onChange(propertyAccessOf(canView = view, canEdit = false)) },
                supportingText = "Off: only types and tags show",
                modifier = Modifier.testTag(SharePropertiesTags.VIEW),
            )
            if (level == AccessLevel.Edit) {
                checkboxItem(
                    "Can edit properties",
                    checked = access.canView && access.canEdit,
                    onClick = { edit -> onChange(propertyAccessOf(canView = true, canEdit = edit)) },
                    enabled = access.canView,
                    supportingText = if (access.canView) "Off: values are read-only" else "Needs Can view properties",
                    modifier = Modifier.testTag(SharePropertiesTags.EDIT),
                )
            }
        }
    }
}

/**
 * The picker's level menu with people outside the workspace picked (§1.10): the levels, and the Properties panel of the
 * chosen level beside (stacked on phones); a level pick keeps the menu open.
 */
@Composable
internal fun PanelLevelMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    label: String?,
    levels: List<AccessLevel>,
    selected: AccessLevel,
    onPick: (AccessLevel) -> Unit,
    access: PropertyAccess,
    onAccess: (PropertyAccess) -> Unit,
) {
    HikiPanelMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        main = {
            group(label = label) {
                levels.forEach { level ->
                    item(
                        text = levelLabel(level),
                        supportingText = levelDescription(level).takeIf { it.isNotEmpty() },
                        selected = level == selected,
                        onClick = { onPick(level) },
                        modifier = Modifier.testTag("share-level-${level.wire()}"),
                    )
                }
            }
        },
        side = propertiesPanel(selected, access, onAccess),
    )
}

/** The note under the people list, while the page has guests, links or people outside the workspace (§1.10). */
@Composable
internal fun PropertyAccessNote() {
    ShareNote(
        AnnotatedString("Guests, links and people outside this workspace see and change properties as set in their level menu"),
        ShareSymbols.Tune,
        modifier = Modifier.testTag(SharePropertiesTags.NOTE),
    )
}
