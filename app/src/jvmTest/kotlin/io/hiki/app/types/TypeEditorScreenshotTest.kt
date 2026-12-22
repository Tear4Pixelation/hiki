package io.hiki.app.types

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.properties.PropertyPrimitive
import io.hiki.app.properties.TypeChoiceKey
import io.hiki.app.shell.AppShell
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.TrackInputModality
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.app.sync.RegroupPreview
import io.hiki.app.sync.RejectedSubpropertyScenario
import io.hiki.app.sync.SubpropertyConflict
import io.hiki.app.sync.SubpropertyConflictDialog
import io.hiki.app.sync.SubpropertyConflictDialogState
import io.hiki.core.model.OperationId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId
import io.hiki.core.operations.Change
import io.hiki.core.properties.RetypePlan
import io.hiki.storage.SubmitResult
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Renders the type editor headlessly (Skia, 2x) in light and dark into build/types-screenshots/ for visual review
 * against the reference HTML (Protiki/properties_types/types.html). Not a pixel comparison: it only checks that the
 * images were written. Everything shown comes from a real session over a store seeded with the reference's data.
 */
class TypeEditorScreenshotTest {
    private val outputDirectory = File("build/types-screenshots").apply { mkdirs() }

    /** The whole app with the Types overview open (sidebar header selected, breadcrumb, FAB). */
    @Test
    fun overview() = forBothThemes { dark ->
        TypesFixture().open().use { fixture ->
            val navigation = TypeNavigation().apply { showOverview() }
            render("overview-${themeName(dark)}", widthDp = 1280, heightDp = 800, dark = dark) { App(fixture, navigation) }
            // The sidebar's header hovered: its `+` shows.
            render("sidebar-header-hovered-${themeName(dark)}", widthDp = 1280, heightDp = 400, dark = dark, hoverAt = Offset(140f, 94f)) { App(fixture, navigation) }
        }
    }

    /**
     * The whole app on Book's screen, tall enough for every section: its description (T1) in the block editor. Then
     * Person's, whose empty description shows the placeholder.
     */
    @Test
    fun typeScreen() = forBothThemes { dark ->
        TypesFixture().open().use { fixture ->
            val navigation = TypeNavigation().apply { showType(fixture.book) }
            // More frames: the description's editor opens after the first ones (a store read).
            render("type-screen-${themeName(dark)}", widthDp = 1280, heightDp = 1300, dark = dark, frames = 60) { App(fixture, navigation) }
            navigation.showType(fixture.person)
            render("type-screen-empty-description-${themeName(dark)}", widthDp = 1280, heightDp = 800, dark = dark, frames = 60) { App(fixture, navigation) }
        }
    }

    /** Book's content with `genre` expanded (Name + Type, choices, switches, default, footer). */
    @Test
    fun expandedProperty() = forBothThemes { dark ->
        TypesFixture().open().use { fixture ->
            val state = screen(fixture, fixture.book)
            state.openPropertyId = fixture.seeded("Book.genre")
            render("property-expanded-${themeName(dark)}", widthDp = 840, heightDp = 1500, dark = dark) { Content(state) }
            state.openPropertyId = fixture.seeded("Book.author")
            render("property-expanded-text-${themeName(dark)}", widthDp = 840, heightDp = 1300, dark = dark) { Content(state) }
        }
    }

    /**
     * Book's `ka` (Group) with its subproperties `num` and `issued` (in the store), the pointer on ka's row so its +
     * shows next to the chevron; then ka's add row open under it.
     */
    @Test
    fun subproperties() = forBothThemes { dark ->
        TypesFixture().open().use { fixture ->
            val nested = NestedTypes(fixture).open()
            val state = nested.screen()
            render("subproperties-hovered-${themeName(dark)}", widthDp = 840, heightDp = 900, dark = dark, hoverAt = KA_ROW) { Content(state) }
            state.startAddingSubproperty(state.properties.first { it.name == "ka" })
            render("subproperties-adding-${themeName(dark)}", widthDp = 840, heightDp = 900, dark = dark, frames = 30) { Content(state) }
        }
    }

    /** `num` expanded under ka: "Show in preview" on, then "Preview name" with "KA number". */
    @Test
    fun previewName() = forBothThemes { dark ->
        TypesFixture().open().use { fixture ->
            val nested = NestedTypes(fixture).open()
            val state = nested.screen()
            state.openPropertyId = nested.num.id
            render("property-expanded-preview-name-${themeName(dark)}", widthDp = 840, heightDp = 1300, dark = dark) { Content(state) }
        }
    }

    /** The icon picker open under Book's icon button ("Suggested for “Book”", then all icons). */
    @Test
    fun iconPicker() = forBothThemes { dark ->
        TypesFixture().open().use { fixture ->
            val state = screen(fixture, fixture.book)
            state.iconPickerOpen = true
            render("icon-picker-${themeName(dark)}", widthDp = 840, heightDp = 560, dark = dark, frames = 30) { Content(state) }
        }
    }

    /** The retype flow: `edition` (Text) → Number, two values won't convert. */
    @Test
    fun retypeDialog() = forBothThemes { dark ->
        TypesFixture().open().use { fixture ->
            val state = screen(fixture, fixture.book)
            state.requestRetype(fixture.property(fixture.book, "edition")!!, TypeChoiceKey.Primitive(PropertyPrimitive.Number))
            awaitDialog(state)
            render("retype-dialog-${themeName(dark)}", widthDp = 840, heightDp = 760, dark = dark, frames = 30) { Content(state) }
        }
    }

    /** Retyping `ka` (Group, two subproperties, a group on Dune) to Text: the dialog says num and issued go dormant. */
    @Test
    fun retypeGroupDialog() = forBothThemes { dark ->
        TypesFixture().open().use { fixture ->
            val nested = NestedTypes(fixture).open()
            nested.setKa("Dune", num = "K-17")
            val state = nested.screen()
            state.requestRetype(state.properties.first { it.name == "ka" }, TypeChoiceKey.Primitive(PropertyPrimitive.Text))
            awaitDialog(state)
            render("retype-group-dialog-${themeName(dark)}", widthDp = 840, heightDp = 760, dark = dark, frames = 30) { Content(state) }
        }
    }

    /** Converting `edition` (Text, 4 values) to Group: what happens to the values (the real store's dry run). */
    @Test
    fun convertToGroupDialog() = forBothThemes { dark ->
        TypesFixture().open().use { fixture ->
            val editing = fixture.types
            val state = runBlocking {
                withTimeout(5_000) { while (editing.registry == null) delay(5) }
                val screen = editing.screen(fixture.book, fixture.scope)
                withTimeout(5_000) { while (screen.pages == null || screen.type == null) delay(5) }
                screen
            }
            state.requestRetype(state.properties.first { it.name == "edition" }, TypeChoiceKey.Primitive(PropertyPrimitive.Group))
            awaitDialog(state)
            render("convert-to-group-dialog-${themeName(dark)}", widthDp = 840, heightDp = 900, dark = dark, frames = 30) { Content(state) }
            // The same content with a name that can't be used: the inline error, the confirm button disabled.
            val dialog = state.dialog as TypeDialog.ConvertToGroup
            val choice = GroupValuesChoiceState(dialog.defaultSubpropertyName, dialog.options).apply { name = "" }
            render("convert-to-group-name-error-${themeName(dark)}", widthDp = 840, heightDp = 900, dark = dark) {
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = {},
                    title = { androidx.compose.material3.Text("Change “edition” to Group?") },
                    text = { GroupValuesContent(choice, groupValuesIntro("edition", dialog.rows.size), dialog.rows) },
                    confirmButton = { DialogActions({}, "Change type" to {}, confirmEnabled = choice.choice != null) },
                )
            }
        }
    }

    /**
     * The sync conflict from a real rejection ([RejectedSubpropertyScenario]): its first dialog, then "Make “ka” a
     * Group again" with the value Dune got meanwhile (the store's dry run).
     */
    @Test
    fun subpropertyConflictDialog() = RejectedSubpropertyScenario().open(valueMeanwhile = true).use { scenario ->
        val conflict = scenario.first.sync.subpropertyConflicts.value.first()
        val preview = runBlocking { scenario.first.sync.conflictBackend!!.previewRegroup(conflict) }
        forBothThemes { dark -> renderSubpropertyConflict(conflict, preview, dark) }
    }

    private fun renderSubpropertyConflict(conflict: SubpropertyConflict, preview: RegroupPreview, dark: Boolean) {
        render("subproperty-conflict-dialog-${themeName(dark)}", widthDp = 840, heightDp = 480, dark = dark) {
            SubpropertyConflictDialog(SubpropertyConflictDialogState(conflict), onDiscard = {}, onMakeGroupAgain = {}, onConfirmValues = {}, onDismiss = {})
        }
        val values = SubpropertyConflictDialogState(conflict).apply {
            choice = GroupValuesChoiceState(preview.defaultSubpropertyName, preview.options, preview.takenNames, conflict.subpropertyName)
            regroup = preview
        }
        render("subproperty-conflict-values-${themeName(dark)}", widthDp = 840, heightDp = 900, dark = dark) {
            SubpropertyConflictDialog(values, onDiscard = {}, onMakeGroupAgain = {}, onConfirmValues = {}, onDismiss = {})
        }
        // The refused subproperty's own name typed: the inline error, "Make it a Group" disabled.
        val refused = SubpropertyConflictDialogState(conflict).apply {
            choice = GroupValuesChoiceState(preview.defaultSubpropertyName, preview.options, preview.takenNames, conflict.subpropertyName)
                .apply { name = conflict.subpropertyName }
            regroup = preview
        }
        render("subproperty-conflict-name-error-${themeName(dark)}", widthDp = 840, heightDp = 900, dark = dark) {
            SubpropertyConflictDialog(refused, onDiscard = {}, onMakeGroupAgain = {}, onConfirmValues = {}, onDismiss = {})
        }
    }

    /** Adding `isbn` to Book, which six pages use. */
    @Test
    fun addDialog() = forBothThemes { dark ->
        TypesFixture().open().use { fixture ->
            val state = screen(fixture, fixture.book)
            state.startAdding()
            state.addDraft!!.name.edit { append("isbn") }
            state.addDraft!!.choice = TypeChoiceKey.Primitive(PropertyPrimitive.Text)
            state.confirmAdding()
            awaitDialog(state)
            render("add-dialog-${themeName(dark)}", widthDp = 840, heightDp = 760, dark = dark, frames = 30) { Content(state) }
        }
    }

    /** Removing `series`, which has values. */
    @Test
    fun removeDialog() = forBothThemes { dark ->
        TypesFixture().open().use { fixture ->
            val state = screen(fixture, fixture.book)
            state.requestRemove(fixture.property(fixture.book, "series")!!)
            awaitDialog(state)
            render("remove-dialog-${themeName(dark)}", widthDp = 840, heightDp = 600, dark = dark, frames = 30) { Content(state) }
        }
    }

    /** Deleting Deadline (Task.review embeds it, four pages use it); Book (used, not embedded); Person (unused). */
    @Test
    fun deleteDialogs() = forBothThemes { dark ->
        TypesFixture().open().use { fixture ->
            for ((name, typeId) in listOf("embedded" to fixture.deadline, "used" to fixture.book, "unused" to fixture.person)) {
                val state = screen(fixture, typeId)
                state.requestDelete()
                awaitDialog(state)
                render("delete-dialog-$name-${themeName(dark)}", widthDp = 840, heightDp = 900, dark = dark, frames = 30) { Content(state) }
            }
        }
    }

    /** Compact width (360 dp): the top app bar, breadcrumbs above the title, 12 dp detail inset, the FAB 16 dp in. */
    @Test
    fun narrow() = forBothThemes { dark ->
        TypesFixture().open().use { fixture ->
            render("narrow-overview-${themeName(dark)}", widthDp = 360, heightDp = 800, dark = dark) {
                App(fixture, TypeNavigation().apply { showOverview() })
            }
            val state = screen(fixture, fixture.book)
            state.openPropertyId = fixture.seeded("Book.genre")
            render("narrow-type-screen-${themeName(dark)}", widthDp = 360, heightDp = 1700, dark = dark) { Content(state, compact = true) }
        }
    }

    // region Harness

    /** The app's shell over the fixture's session (as HikiApp composes it), on [navigation]'s destination. */
    @Composable
    private fun App(fixture: TypesFixture, navigation: TypeNavigation) {
        val session = fixture.session
        TrackInputModality {
            AppShell(
                store = session.pageTree,
                settings = session.settings,
                actions = session.controller,
                workspaceName = "My workspace",
                shortcuts = ShellShortcuts(),
                sync = session.sync,
                editing = session.editing,
                search = session.search,
                searchSettings = session.searchSettings,
                types = session.types,
                typeNavigation = navigation,
            )
        }
    }

    /** A type's screen as the wide content area shows it (40 dp sides), or the compact one (16 dp, 24 dp top). */
    @Composable
    private fun Content(state: TypeScreenState, compact: Boolean = false) {
        TrackInputModality {
            TypeScreen(
                state = state,
                focusName = false,
                onOpenPage = {},
                onOpenType = {},
                onGone = {},
                horizontalPadding = if (compact) 16.dp else 40.dp,
                topPadding = if (compact) 24.dp else 8.dp,
                compact = compact,
                touch = false,
            )
        }
    }

    private fun screen(fixture: TypesFixture, typeId: TypeId): TypeScreenState = runBlocking {
        val state = fixture.types.screen(typeId, fixture.scope)
        withTimeout(5_000) { while (state.pages == null || state.type == null) delay(5) }
        state
    }

    private fun awaitDialog(state: TypeScreenState) = runBlocking {
        withTimeout(5_000) { while (state.dialog == null) delay(5) }
    }

    private fun forBothThemes(block: (dark: Boolean) -> Unit) {
        block(false)
        block(true)
    }

    private fun render(
        name: String,
        widthDp: Int,
        heightDp: Int,
        dark: Boolean,
        frames: Int = 20,
        /** A pointer resting here (dp from the top left) while rendering. */
        hoverAt: Offset? = null,
        content: @Composable () -> Unit,
    ) {
        val scale = 2f
        val scene = ImageComposeScene(width = (widthDp * scale).toInt(), height = (heightDp * scale).toInt(), density = Density(scale)) {
            HikiTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) { content() }
                }
            }
        }
        try {
            // Each frame's image is native memory (≈20 MB at 2x) outside the JVM heap: close all but the last at once.
            var image = scene.render(0)
            if (hoverAt != null) scene.sendPointerEvent(PointerEventType.Move, Offset(hoverAt.x * scale, hoverAt.y * scale))
            for (frame in 1 until frames) {
                Thread.sleep(10)
                image.close()
                image = scene.render(frame * 16_000_000L)
            }
            try {
                val file = File(outputDirectory, "$name.png")
                file.writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
                assertTrue(file.length() > 0)
            } finally {
                image.close()
            }
        } finally {
            scene.close()
        }
    }

    private fun themeName(dark: Boolean) = if (dark) "dark" else "light"

    private companion object {
        /** On ka's collapsed row in [subproperties] (dp). */
        val KA_ROW = Offset(300f, 470f)
    }

    // endregion
}
