package io.hiki.app.commands

import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import io.hiki.core.markdown.TextRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The palette's list: "<scope>: <action>" commands in scope order, ranked matches with highlights per part. */
class CommandPaletteModelTest {
    private val icon = ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f).build()

    private fun command(id: String, scope: CommandScope, action: String, keywords: List<String> = emptyList()) =
        PaletteCommand(id, scope, action, icon, keywords = keywords) {}

    private val commands = listOf(
        command("settings.open", CommandScope.Settings, "Open"),
        command("trash.open", CommandScope.Trash, "Open"),
        command("page.share", CommandScope.Page, "Share"),
        command("page.trash", CommandScope.Page, "Move to trash", keywords = listOf("delete")),
        command("edit.undo", CommandScope.Edit, "Undo"),
    )

    private fun ids(items: List<PaletteListItem>): List<String> = items.filterIsInstance<PaletteListItem.Command>().map { it.command.id }

    @Test
    fun theNameIsScopeColonAction() {
        assertEquals("Page: Move to trash", commands[3].label)
    }

    @Test
    fun theInviteCommandsHaveTheirOwnScopesAndStayListedWhileDisabled() {
        // guest-accounts.md §13 ★D3/★D4: "Share: Invite a guest" and "People: Invite someone"; disabled ones match too.
        val invites = commands + listOf(
            PaletteCommand("share.inviteGuest", CommandScope.Share, "Invite a guest", icon, disabledReason = "You've reached the limit of 20 guests") {},
            PaletteCommand("people.invite", CommandScope.People, "Invite someone", icon) {},
        )
        assertEquals("Share: Invite a guest", invites[5].label)
        assertEquals("People: Invite someone", invites[6].label)
        assertEquals(listOf("share.inviteGuest", "people.invite"), ids(buildPaletteList(invites, "invite")))
    }

    @Test
    fun anEmptyQueryListsEverythingInScopeOrder() {
        val items = buildPaletteList(commands, "  ")
        assertEquals(PaletteListItem.Header("Commands", 5), items.first())
        assertEquals(listOf("page.share", "page.trash", "edit.undo", "trash.open", "settings.open"), ids(items))
    }

    @Test
    fun aQueryMatchesTheScopeTheActionOrBothAndRanksPrefixesFirst() {
        // "Trash: Open" starts with it; "Page: Move to trash" only has a word that does.
        assertEquals(listOf("trash.open", "page.trash"), ids(buildPaletteList(commands, "trash")))
        assertEquals(listOf("page.share", "page.trash"), ids(buildPaletteList(commands, "page")))
        assertEquals(listOf("page.share"), ids(buildPaletteList(commands, "page share")))
        // "sh" also occurs in "trash"; the action starting with it ranks first.
        assertEquals(listOf("page.share", "page.trash"), ids(buildPaletteList(commands, "Page: sh")))
        assertEquals(listOf("trash.open", "settings.open"), ids(buildPaletteList(commands, "open")))
        assertEquals(listOf("page.trash"), ids(buildPaletteList(commands, "delete")))
        assertNull(CommandMatching.rank(commands[2], "share settings"))
    }

    @Test
    fun aQuotedPhraseStaysTogether() {
        // Through search's query engine: "to trash" as a phrase only occurs in "Move to trash".
        assertEquals(listOf("page.trash"), ids(buildPaletteList(commands, "\"to trash\"")))
        assertEquals(emptyList(), ids(buildPaletteList(commands, "\"trash move\"")))
    }

    @Test
    fun noMatchShowsTheMessage() {
        assertEquals(listOf(PaletteListItem.Message("No commands match “zzz”")), buildPaletteList(commands, " zzz "))
    }

    @Test
    fun highlightsAreKeptPerPartAndShiftedIntoTheLabel() {
        val row = buildPaletteList(commands, "page tra").filterIsInstance<PaletteListItem.Command>().single()
        assertEquals(listOf(TextRange(0, 4)), row.scopeHighlights)
        assertEquals(listOf(TextRange(8, 11)), row.actionHighlights)
        // "Page: " is 6 characters.
        assertEquals(listOf(TextRange(0, 4), TextRange(14, 17)), row.labelHighlights)
        assertEquals(listOf(TextRange(0, 4), TextRange(8, 13)), CommandMatching.highlights("Move to trash", "move tra trash"))
    }

    @Test
    fun shortcutLabelsFollowThePlatform() {
        assertEquals("Ctrl+K", commandShortcutLabel("K", isApple = false))
        assertEquals("Ctrl+Shift+S", commandShortcutLabel("S", isApple = false, shift = true))
        assertEquals("⌘K", commandShortcutLabel("K", isApple = true))
        assertEquals("⇧⌘S", commandShortcutLabel("S", isApple = true, shift = true))
    }

    @Test
    fun typingCanvasOrWhiteboardFindsNewCanvas() {
        // The shell's command (AppShell: "page.newCanvas", Page: New canvas).
        val newCanvas = command("page.newCanvas", CommandScope.Page, "New canvas", keywords = listOf("add", "create", "board", "whiteboard"))
        for (query in listOf("canvas", "new canvas", "whiteboard", "board")) {
            kotlin.test.assertNotNull(CommandMatching.rank(newCanvas, query), "\"$query\" finds Page: New canvas")
        }
    }
}
