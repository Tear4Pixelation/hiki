package io.hiki.app.sharing

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.settings.SettingsDestination
import io.hiki.app.settings.SettingsOverApp
import io.hiki.app.settings.signedInSettingsStub
import io.hiki.app.settings.testSettingsHost
import io.hiki.app.theme.HikiTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Workspace settings → Sharing → Share links in the real Settings dialog (ui-share.md §7), and the ⋮ beside the level
 * button on every link row (§1.7 "Row menus"). Screenshots: light and dark, desktop and phone, into
 * `hiki/build/workspace-links-screenshots/` (HIKI_LINKS_SHOTS overrides).
 */
@OptIn(ExperimentalTestApi::class)
class WorkspaceLinksUiTest {
    private val shots = File(System.getenv("HIKI_LINKS_SHOTS") ?: "../build/workspace-links-screenshots").apply { mkdirs() }

    private fun ComposeUiTest.save(name: String) {
        waitForIdle()
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(shots, "$name.png"))
    }

    private fun ComposeUiTest.waitForTag(tag: String) {
        waitUntil(timeoutMillis = 10_000) { onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
    }

    private fun ComposeUiTest.click(tag: String) = runOnIdle { onNodeWithTag(tag, useUnmergedTree = true).performClick() }

    private fun ComposeUiTest.exists(text: String): Boolean = onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** Share links at [width] × [height]: the list, Revoked open, a ⋮, and Link settings. */
    private fun shoot(width: Int, height: Int, dark: Boolean, device: String) = runDesktopComposeUiTest(width = width, height = height) {
        val share = StubShareBackend()
        val mirasLink = share.withMirasLink()
        runBlockingRevoke(share)
        val host = testSettingsHost(SettingsDestination.WorkspaceLinks)
        setContent { HikiTheme(darkTheme = dark) { SettingsOverApp(host, backend = signedInSettingsStub(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default), shareBackend = share)) } }
        waitForTag("workspace-links-own")
        val theme = if (dark) "dark" else "light"
        save("$device-$theme-1-list")
        assertTrue(exists("Your links · 2"), "Jan's working links")
        assertTrue(exists("Mira Kovač · 1"), "then Mira's section")
        assertTrue(onAllNodes(hasTestTag("workspace-link-$mirasLink"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())

        click("workspace-links-revoked-head")
        waitForTag("workspace-link-restore-l2")
        save("$device-$theme-2-revoked")

        click("share-link-more-l1")
        waitForTag("workspace-link-menu-settings")
        save("$device-$theme-3-more-menu")
        click("workspace-link-menu-settings")
        waitForTag("share-link-editor")
        save("$device-$theme-4-link-settings")
    }

    /** Jan revokes his Projects link (l2) before the page opens, so Revoked has one. */
    private fun runBlockingRevoke(share: StubShareBackend) = kotlinx.coroutines.runBlocking { share.revokeLink("l2") }

    @Test
    fun desktopLight() = shoot(1280, 800, dark = false, device = "desktop")

    @Test
    fun desktopDark() = shoot(1280, 800, dark = true, device = "desktop")

    @Test
    fun phoneLight() = shoot(412, 892, dark = false, device = "phone")

    @Test
    fun phoneDark() = shoot(412, 892, dark = true, device = "phone")

    /**
     * The ⋮ sits right after the level button on every link row (the user, 2026-12-02); the level menu holds only
     * levels, the ⋮ the rest. Shown here on the page share dialog's Links zone.
     */
    @Test
    fun theOverflowFollowsTheLevelButtonAndTheLevelMenuHoldsOnlyLevels() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = stubDialogState()
        state.tab = ShareTab.Links
        setContent { ShareDialogForTest(state, dark = false) }
        waitForTag("share-link-more-l1")
        val level = boundsOf("share-link-level-l1")
        val more = boundsOf("share-link-more-l1")
        assertTrue(onAllNodes(hasTestTag("share-link-copy-l1"), useUnmergedTree = true).fetchSemanticsNodes().isEmpty(), "Copy link is in the ⋮, not a row icon")
        assertTrue(more.left >= level.right - 0.5f, "the ⋮ right after the level button")
        assertEquals(level.center.y, more.center.y, 0.5f, "on the level button's line")
        save("share-dialog-links-light")
        click("share-link-level-l1")
        waitForTag("share-link-menu-view")
        assertTrue(!exists("Revoke") && !exists("Link settings"), "the level menu holds only levels")
        save("share-dialog-level-menu-light")
        runOnIdle { state.openMenu = null }
        click("share-link-more-l1")
        waitForTag("share-link-revoke")
        assertTrue(exists("Link settings") && exists("Copy link") && exists("Reset link"))
        save("share-dialog-more-menu-light")
    }
}
