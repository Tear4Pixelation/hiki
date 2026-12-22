package io.hiki.app.ui.menu

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.core.access.PropertyAccess
import io.hiki.app.sharing.SharePropertiesTags
import io.hiki.app.sharing.propertiesPanel
import io.hiki.app.theme.HikiTheme
import io.hiki.core.access.AccessLevel
import androidx.compose.runtime.CompositionLocalProvider
import kotlin.test.Test
import kotlin.test.assertEquals

/** The two connected panels of the level menu (ui-share.md §1.10): corners from measured heights, the checkboxes. */
@OptIn(ExperimentalTestApi::class)
class HikiPanelMenuTest {
    private val outer = HikiMenuDefaults.OuterCorner
    private val inner = HikiMenuDefaults.InnerGroupCorner

    @Test
    fun levelsTallerGetTheFreeBottomCornerOnTheSharedSide() {
        val (main, side) = panelGroupCorners(stacked = false, mainGroups = 2, sideGroups = 1, mainHeight = 400, sideHeight = 160)
        assertEquals(GroupCorners(outer, inner, inner, inner), main[0])
        assertEquals(GroupCorners(inner, inner, outer, outer), main[1])
        // The shorter panel's bottom corner on the shared side stays inner.
        assertEquals(GroupCorners(inner, outer, outer, inner), side[0])
    }

    @Test
    fun propertiesTallerMirrorIt() {
        val (main, side) = panelGroupCorners(stacked = false, mainGroups = 1, sideGroups = 1, mainHeight = 150, sideHeight = 200)
        assertEquals(GroupCorners(outer, inner, inner, outer), main[0])
        assertEquals(GroupCorners(inner, outer, outer, outer), side[0])
    }

    @Test
    fun levelPanelsKeepBothSharedCornersInner() {
        val (main, side) = panelGroupCorners(stacked = false, mainGroups = 1, sideGroups = 1, mainHeight = 200, sideHeight = 201)
        assertEquals(GroupCorners(outer, inner, inner, outer), main[0])
        assertEquals(GroupCorners(inner, outer, outer, inner), side[0])
    }

    @Test
    fun stackedRoundsOnlyTheTopAndTheBottom() {
        val (main, side) = panelGroupCorners(stacked = true, mainGroups = 2, sideGroups = 1, mainHeight = 400, sideHeight = 160)
        assertEquals(GroupCorners(outer, outer, inner, inner), main[0])
        assertEquals(GroupCorners(inner, inner, inner, inner), main[1])
        assertEquals(GroupCorners(inner, inner, outer, outer), side[0])
    }

    @Test
    fun viewOffDisablesEditAndTheSidePanelSitsBesideTheLevels() = runComposeUiTest {
        var access by mutableStateOf(PropertyAccess.Read)
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    PanelMenuContent(
                        main = { group { item("Can edit", onClick = {}, selected = true); item("Can view", onClick = {}) } },
                        side = propertiesPanel(AccessLevel.Edit, access) { access = it },
                        stacked = false,
                        stackedWidth = 320.dp,
                    )
                }
            }
        }
        onNodeWithTag(SharePropertiesTags.VIEW).assertIsOn()
        onNodeWithTag(SharePropertiesTags.EDIT).assertIsOff()
        onNodeWithTag(SharePropertiesTags.EDIT).performClick()
        waitForIdle()
        assertEquals(PropertyAccess.Edit, access)
        onNodeWithTag(SharePropertiesTags.VIEW).performClick()
        waitForIdle()
        assertEquals(PropertyAccess.Hidden, access)
        onNodeWithTag(SharePropertiesTags.EDIT).assertIsNotEnabled()
        // View on again leaves edit off.
        onNodeWithTag(SharePropertiesTags.VIEW).performClick()
        waitForIdle()
        assertEquals(PropertyAccess.Read, access)
        val mainBounds = onNodeWithTag(PANEL_MENU_MAIN_TAG).getUnclippedBoundsInRoot()
        val sideBounds = onNodeWithTag(PANEL_MENU_SIDE_TAG).getUnclippedBoundsInRoot()
        assertEquals(HikiPanelMenuDefaults.MainWidth, mainBounds.right - mainBounds.left)
        assertEquals(HikiPanelMenuDefaults.SideWidth, sideBounds.right - sideBounds.left)
        assertEquals(HikiMenuDefaults.GroupGap, sideBounds.left - mainBounds.right)
        assertEquals(mainBounds.top, sideBounds.top)
    }
}
