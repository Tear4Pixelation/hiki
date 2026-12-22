package io.hiki.app.properties

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TooltipState
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.ShareSymbols
import kotlinx.coroutines.launch

/*
 * The page's properties as seen by someone without workspace access (ui-properties.md "Restricted viewers", approved
 * 2026-11-21, Protiki/property-access/): guests, link holders, organization members outside the workspace, each as
 * their share's property access says (ui-share.md §1.10).
 *
 *  - Values hidden: type chips and tags show; the property rows don't: one segment "Properties are hidden" in their place.
 *  - Values read-only: plain text at full contrast; on a page they can edit, a 16 dp lock after each, always shown,
 *    with the hint "Read-only for you" (tooltip; a click on the value shows it too). On a page they can only view, no
 *    locks (the whole page is read-only).
 *  - Never "Add type", the ✕ on type chips, "Add property" or a row's ⋮; tags read-only unless they may edit values.
 */

/**
 * What the viewer may do with the page's properties, from `AccessPolicy.capabilitiesOn(page)` ([of]); local
 * workspaces and previews: [Member] (everything, as before).
 */
data class PropertyCapabilities(
    /** Can view properties: false shows "Properties are hidden" instead of the rows. */
    val viewPropertyValues: Boolean = true,
    /** Can edit properties: values and tags editable; false shows them read-only. */
    val editPropertyValues: Boolean = true,
    /** Adding and removing types and own properties: workspace members only. */
    val editPageTypes: Boolean = true,
    /** The page itself is editable (Can edit): read-only values then carry the lock. */
    val pageEditable: Boolean = true,
) {
    companion object {
        val Member = PropertyCapabilities()

        /** From the access policy's page capabilities (A16, 2026-11-21). */
        fun of(capabilities: io.hiki.core.access.PageCapabilities): PropertyCapabilities = PropertyCapabilities(
            viewPropertyValues = capabilities.viewPropertyValues,
            editPropertyValues = capabilities.editPropertyValues,
            editPageTypes = capabilities.editPageTypes,
            pageEditable = capabilities.edit,
        )
    }
}

/** The viewer's property capabilities for the open page; the shell provides them (default: a workspace member). */
val LocalPropertyCapabilities = staticCompositionLocalOf { PropertyCapabilities.Member }

/**
 * Debug only: previews a restricted viewer's page in the running app without a second account, overriding the real
 * capabilities: desktop `HIKI_DEBUG_PROPERTY_ACCESS=<state>`, web `?debugPropertyAccess=<state>`, with the mockup's
 * states: `member`, `editAll` (Can edit + all properties), `editView` (Can edit + view-only properties), `editNone`
 * (Can edit + no values), `viewView` (Can view + view properties), `viewNone` (Can view + no values). Unset: off.
 * It only changes what the page shows; the server still decides what can be read and written.
 */
object DebugPropertyAccess {
    var override: PropertyCapabilities? = null

    fun of(state: String?): PropertyCapabilities? = when (state) {
        "member" -> PropertyCapabilities.Member
        "editAll" -> PropertyCapabilities(editPageTypes = false)
        "editView" -> PropertyCapabilities(editPropertyValues = false, editPageTypes = false)
        "editNone" -> PropertyCapabilities(viewPropertyValues = false, editPropertyValues = false, editPageTypes = false)
        "viewView" -> PropertyCapabilities(editPropertyValues = false, editPageTypes = false, pageEditable = false)
        "viewNone" -> PropertyCapabilities(viewPropertyValues = false, editPropertyValues = false, editPageTypes = false, pageEditable = false)
        else -> null
    }
}

/** The hint of every read-only value and of read-only tags. */
const val READ_ONLY_HINT = "Read-only for you"

/** Test tags of the restricted view. */
object RestrictedPropertiesTags {
    const val HIDDEN = "properties-hidden"
    fun lock(name: String) = "properties-lock-$name"
    const val TAGS_LOCK = "properties-lock-tags"
}

/**
 * "Properties are hidden": one segment where the container would be, as tall as its header segment (8 dp padding, the
 * 40 dp line), `surfaceContainer`, 24 dp corners; `visibility_off` 18 dp and the text in the Properties line's style.
 */
@Composable
internal fun PropertiesHiddenLine(modifier: Modifier = Modifier) {
    val colorScheme = MaterialTheme.colorScheme
    Row(
        modifier
            .fillMaxWidth()
            .background(colorScheme.surfaceContainer, RoundedCornerShape(PropertiesMetrics.OuterCorner))
            .padding(PropertiesMetrics.SegmentPadding)
            .heightIn(min = PropertiesMetrics.LineHeight)
            .padding(start = PropertiesMetrics.LinePaddingStart)
            .testTag(RestrictedPropertiesTags.HIDDEN),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(ShareSymbols.VisibilityOff, contentDescription = null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
        Text("Properties are hidden", style = MaterialTheme.typography.labelLarge, color = colorScheme.onSurfaceVariant)
    }
}

/**
 * Wraps read-only [content] with its lock when [lock] (a page the viewer can edit): the 16 dp `lock` in `outline` after
 * it, its tooltip [READ_ONLY_HINT]; a click on the content shows the same hint. Without [lock]: [content] alone.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReadOnlyWithLock(lock: Boolean, lockTag: String, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    if (!lock) {
        Box(modifier) { content() }
        return
    }
    val tooltipState = rememberTooltipState()
    val scope = rememberCoroutineScope()
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.ValueGap)) {
        Box(
            Modifier
                .weight(1f, fill = false)
                .clickable(remember { MutableInteractionSource() }, indication = null) { scope.launch { tooltipState.show() } },
        ) { content() }
        LockIcon(tooltipState, lockTag)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LockIcon(tooltipState: TooltipState, tag: String) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(READ_ONLY_HINT) } },
        state = tooltipState,
    ) {
        Icon(
            ShareSymbols.Lock,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.outline,
            modifier = Modifier.size(16.dp).testTag(tag).semantics { contentDescription = READ_ONLY_HINT },
        )
    }
}

/**
 * A value the viewer may read but not change: plain text at full contrast (`onSurface`), no hover layer; a checkbox as
 * a read-only M3 checkbox; an instance its type tag and summary (its chevron still opens it); "Empty" in `outline`.
 */
@Composable
internal fun ReadOnlyValue(state: PagePropertiesState, row: PropertyRow, lock: Boolean) {
    val colorScheme = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyMedium
    ReadOnlyWithLock(lock, RestrictedPropertiesTags.lock(row.name)) {
        when (val display = row.display) {
            is RowDisplay.Checkbox -> CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides PropertiesMetrics.CheckboxTarget) {
                Checkbox(
                    checked = display.checked,
                    onCheckedChange = null,
                    // As the editable checkbox, pulled to the value column's start edge.
                    modifier = Modifier
                        .layout { measurable, constraints ->
                            val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                            val start = 11.dp.roundToPx()
                            val end = 6.dp.roundToPx()
                            val vertical = 10.dp.roundToPx()
                            layout(placeable.width - start - end, placeable.height - 2 * vertical) { placeable.place(-start, -vertical) }
                        }
                        // Not toggleable, so no minimum touch size of its own: the 40 dp target of the editable one.
                        .size(PropertiesMetrics.CheckboxTarget),
                )
            }
            is RowDisplay.Container -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.ValueButtonGap)) {
                if (display.typeName != null) {
                    Box(
                        Modifier
                            .height(PropertiesMetrics.TypeTagHeight)
                            .background(colorScheme.surfaceContainerHighest, RoundedCornerShape(PropertiesMetrics.TypeTagCorner))
                            .padding(horizontal = PropertiesMetrics.TypeTagPadding),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(display.typeName, style = MaterialTheme.typography.labelSmall, color = colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                }
                if (state.openPaths[row.path] != true && display.summary.isNotEmpty()) {
                    Text(display.summary, style = style, color = colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            RowDisplay.Empty, RowDisplay.Missing -> Text("Empty", style = style, color = colorScheme.outline, modifier = Modifier.padding(vertical = PropertiesMetrics.ValueFieldPaddingVertical))
            else -> Text(
                valueText(row) ?: "Empty",
                style = style,
                color = colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(vertical = PropertiesMetrics.ValueFieldPaddingVertical),
            )
        }
    }
}
