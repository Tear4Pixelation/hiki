package io.hiki.app.databases

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.hiki.app.code.AppLanguage
import io.hiki.app.code.CodeTestSchema
import io.hiki.app.code.HikiCodeField
import io.hiki.app.code.HikiCodeFieldState
import io.hiki.core.databases.BuilderQuery
import io.hiki.core.databases.RowMode
import io.hiki.core.lang.FormulaPlace
import io.hiki.app.editor.PageEditor
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.TrackInputModality
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Renders the database block, its menus and dialogs, and the code field headlessly (Skia, 2x) in light and dark into
 * build/databases-screenshots/ for review against the approved mockup (Protiki/databases/databases.html). Everything
 * comes from a real session over a store seeded with the mockup's "Grades" example.
 */
class DatabasesScreenshotTest {
    private val outputDirectory = File("build/databases-screenshots").apply { mkdirs() }

    @Test
    fun table() = forBothThemes { dark ->
        DatabasesFixture().open().use { fixture ->
            fixture.primeBlock()
            render("table-grouped-${themeName(dark)}", 1280, 1000, dark) { Editor(fixture) }
            // Group footers (D6.3) with a date preset and a Split by footer.
            val dateField = fixture.field(fixture.assessment, fixture.date)
            val gradeField = fixture.field(fixture.assessment, fixture.grade)
            fixture.block.updateView {
                it.copy(groupFooter = true)
                    .withFooterCell(dateField, io.hiki.core.databases.FooterCell.Preset(io.hiki.core.databases.AggregateKind.Latest))
            }
            render("table-group-footers-${themeName(dark)}", 1280, 1100, dark) { Editor(fixture) }
            fixture.block.selectView(fixture.allSlot)
            fixture.block.updateView {
                it.copy(footer = true).withFooterCell(gradeField, io.hiki.core.databases.FooterCell.Preset(io.hiki.core.databases.AggregateKind.Average, splitBy = fixture.field(fixture.assessment, fixture.kind)))
            }
            render("table-split-footer-${themeName(dark)}", 1280, 900, dark) { Editor(fixture) }
            // A kept row (D7.2): "All" filtered to grade < 2.4, then Algebra test's grade set to 2.8 in this view.
            fixture.block.updateQuery {
                it.copy(conditions = listOf(io.hiki.core.databases.Condition(gradeField, io.hiki.core.databases.ConditionOp.Less, io.hiki.core.databases.Operand.Literal(io.hiki.core.lang.LangValue.Number(2.4)))))
            }
            val algebra = fixture.pages.getValue("Algebra test")
            kotlinx.coroutines.runBlocking {
                val path = io.hiki.core.model.ValuePath.of(io.hiki.core.model.PathSegment.Property(fixture.grade))
                fixture.store.writer.submit(io.hiki.core.properties.planSetValue(algebra, path, io.hiki.core.model.PropertyValue.Number("2.8"), fixture.backend.pageRows(algebra)))
                fixture.store.awaitIdle()
            }
            fixture.block.keep(algebra)
            render("table-kept-row-${themeName(dark)}", 1280, 900, dark) { Editor(fixture) }
            fixture.block.selectView(fixture.tableSlot)
            fixture.block.selectView(fixture.allSlot)
            fixture.block.updateQuery { it.copy(conditions = emptyList()) }
            render("table-all-${themeName(dark)}", 1280, 900, dark) { Editor(fixture) }
            fixture.block.updateView { it.copy(showIncomplete = true) }
            fixture.block.updateQuery { it.copy(sorts = emptyList()) }
            render("table-incomplete-shown-${themeName(dark)}", 1280, 900, dark) { Editor(fixture) }
        }
    }

    @Test
    fun instances() = forBothThemes { dark ->
        DatabasesFixture().open().use { fixture ->
            fixture.primeBlock()
            fixture.block.selectView(fixture.allSlot)
            fixture.block.updateQuery { BuilderQuery(listOf(fixture.task, fixture.deadline)) }
            fixture.block.updateView {
                it.copy(rowMode = RowMode.PerInstance, columns = emptyMap()).withColumns(
                    listOf(fixture.field(fixture.task, fixture.status), fixture.field(fixture.task, fixture.due), fixture.field(fixture.deadline, fixture.owner), fixture.field(fixture.deadline, fixture.deadlineDue)),
                ) { 140 }
            }
            render("table-per-instance-${themeName(dark)}", 1280, 900, dark) { Editor(fixture) }
        }
    }

    @Test
    fun board() = forBothThemes { dark ->
        DatabasesFixture().open().use { fixture ->
            fixture.block.selectView(fixture.boardSlot)
            render("board-${themeName(dark)}", 1280, 900, dark) { Editor(fixture) }
        }
    }

    /** "+ New" with two source types: the menu "New subpage of “Grades”" (D7.3 `newPageTypes`). */
    @Test
    fun newMenu() = forBothThemes { dark ->
        DatabasesFixture().open().use { fixture ->
            fixture.primeBlock()
            fixture.block.selectView(fixture.allSlot)
            fixture.block.updateQuery { it.copy(sources = listOf(fixture.assessment, fixture.task)) }
            render("new-menu-warmup-${themeName(dark)}", 400, 300, dark, frames = 30) { Editor(fixture) }
            fixture.block.overlay = DatabaseOverlay.NewMenu
            render("new-menu-${themeName(dark)}", 1280, 900, dark) { Editor(fixture) }
            File(outputDirectory, "new-menu-warmup-${themeName(dark)}.png").delete()
        }
    }

    @Test
    fun menus() = forBothThemes { dark ->
        DatabasesFixture().open().use { fixture ->
            fixture.primeBlock()
            fixture.block.overlay = DatabaseOverlay.ViewMenu
            render("view-menu-${themeName(dark)}", 1280, 900, dark) { Editor(fixture) }
            fixture.block.overlay = DatabaseOverlay.AddViewMenu
            render("add-view-menu-${themeName(dark)}", 1280, 900, dark) { Editor(fixture) }
            fixture.block.overlay = DatabaseOverlay.FilterMenu
            render("quick-filter-menu-${themeName(dark)}", 1280, 900, dark) { Editor(fixture) }
            fixture.block.overlay = DatabaseOverlay.FilterPopover(0, null)
            render("filter-popover-${themeName(dark)}", 1280, 900, dark) { Editor(fixture) }
            val grade = fixture.field(fixture.assessment, fixture.grade)
            fixture.block.overlay = DatabaseOverlay.HeaderMenu(grade)
            render("header-menu-${themeName(dark)}", 1280, 900, dark) { Editor(fixture) }
            fixture.block.overlay = DatabaseOverlay.FooterMenu(grade, null)
            render("footer-menu-${themeName(dark)}", 1280, 1000, dark) { Editor(fixture) }
            fixture.block.overlay = DatabaseOverlay.CustomFooter(grade)
            render("custom-footer-${themeName(dark)}", 1280, 1100, dark) { Editor(fixture) }
        }
    }

    @Test
    fun settingsDialog() = forBothThemes { dark ->
        DatabasesFixture().open().use { fixture ->
            fixture.primeBlock()
            fixture.block.openSettings()
            render("settings-${themeName(dark)}", 1280, 1000, dark) { Editor(fixture) }
            fixture.block.cancelSettings()
            fixture.block.openSettings(SettingsSection.EditAsText)
            render("settings-edit-as-text-${themeName(dark)}", 1280, 1000, dark) { Editor(fixture) }
            fixture.block.cancelSettings()
            fixture.block.selectView(fixture.boardSlot)
            fixture.block.openSettings()
            render("settings-board-${themeName(dark)}", 1280, 1000, dark) { Editor(fixture) }
            fixture.block.cancelSettings()
            fixture.block.openSettings()
            render("settings-narrow-${themeName(dark)}", 840, 1000, dark) { Editor(fixture) }
            fixture.block.cancelSettings()
            fixture.block.openSettings()
            render("settings-phone-${themeName(dark)}", 400, 860, dark) { Editor(fixture) }
        }
    }

    @Test
    fun savedViews() = forBothThemes { dark ->
        DatabasesFixture().open().use { fixture ->
            fixture.block.saveDialogOpen = true
            render("save-view-dialog-${themeName(dark)}", 1280, 800, dark) { Editor(fixture) }
            fixture.block.saveDialogOpen = false
            // D11 on the store: saved here, inserted on a second page ("Used on 2 pages"), a second saved view deleted.
            val saved = fixture.block.saveActiveAsReusable("Class tests")
            kotlinx.coroutines.runBlocking { saved?.await() }
            fixture.awaitWrites()
            val savedViewId = fixture.block.activeSavedId!!
            val second = fixture.openSecondPage()
            kotlinx.coroutines.runBlocking { second.insertSavedView(savedViewId, "Class tests")?.await() }
            fixture.block.selectView(fixture.boardSlot)
            kotlinx.coroutines.runBlocking { fixture.block.saveActiveAsReusable("Open tasks")?.await() }
            fixture.awaitWrites()
            val openTasks = fixture.block.activeSavedId!!
            kotlinx.coroutines.runBlocking {
                fixture.block.loadSavedRows()
                fixture.block.loadSavedSummaries()
                fixture.block.deleteSavedView(openTasks, "Open tasks")?.await()
            }
            fixture.awaitWrites()
            kotlinx.coroutines.runBlocking {
                fixture.block.loadSavedRows()
                fixture.block.loadSavedSummaries()
            }
            render("saved-view-deleted-placeholder-${themeName(dark)}", 1280, 800, dark) { Editor(fixture) }
            fixture.block.selectView(fixture.tableSlot)
            render("saved-view-tab-${themeName(dark)}", 1280, 800, dark) { Editor(fixture) }
            fixture.block.manageSavedOpen = true
            render("manage-saved-views-${themeName(dark)}", 1280, 800, dark) { Editor(fixture) }
        }
    }

    /** The tag picker (G30): a Tag cell's, and a page's Tag value and `[Tag]` list (their picker is the same menu). */
    @Test
    fun tagPicker() = forBothThemes { dark ->
        DatabasesFixture().open().use { fixture ->
            val subject = fixture.addTagColumn()
            fixture.block.selectView(fixture.allSlot)
            val algebra = fixture.pages.getValue("Algebra test")
            fixture.block.overlay = DatabaseOverlay.TagCell(algebra.value, fixture.field(fixture.assessment, subject), 0)
            render("tag-picker-cell-${themeName(dark)}", 1280, 760, dark) { Editor(fixture) }
        }
        val tags = listOf(
            io.hiki.app.properties.WorkspaceTag("school", 6),
            io.hiki.app.properties.WorkspaceTag("physics", 2),
            io.hiki.app.properties.WorkspaceTag("maths", 1),
            io.hiki.app.properties.WorkspaceTag("german", 1),
        )
        render("tag-picker-menu-${themeName(dark)}", 420, 420, dark) {
            Box(Modifier.padding(24.dp)) {
                io.hiki.app.properties.TagPickerMenu(expanded = true, onDismiss = {}, loadTags = { tags }, onPick = {}, selected = "physics", onEmpty = {})
            }
        }
        val subjectProperty = io.hiki.core.model.PropertyId.generate()
        val topicsProperty = io.hiki.core.model.PropertyId.generate()
        io.hiki.app.properties.PropertiesFixture(expanded = true, extraChanges = { page ->
            val last = io.hiki.core.ordering.FractionalIndex.between(io.hiki.core.ordering.FractionalIndex.between(null, null), null)
            val topicsPath = io.hiki.core.model.ValuePath.of(io.hiki.core.model.PathSegment.Property(topicsProperty))
            val elementPositions = io.hiki.core.ordering.FractionalIndex.nBetween(null, null, 2)
            listOf(
                io.hiki.core.operations.Change.PropertyCreate(subjectProperty, page.book, "subject", io.hiki.core.model.ValueType.Tag, mayBeEmpty = true, position = io.hiki.core.ordering.FractionalIndex.between(last, null)),
                io.hiki.core.operations.Change.PropertyCreate(topicsProperty, page.book, "topics", io.hiki.core.model.ValueType.ListOf(io.hiki.core.model.ValueType.Tag), mayBeEmpty = true, position = io.hiki.core.ordering.FractionalIndex.between(io.hiki.core.ordering.FractionalIndex.between(last, null), null)),
                io.hiki.core.operations.Change.ValueSet(page.pageId, page.path(subjectProperty), io.hiki.core.model.PropertyValue.Tag("fantasy")),
                io.hiki.core.operations.Change.ValueSet(page.pageId, topicsPath, io.hiki.core.model.PropertyValue.ListValue),
                io.hiki.core.operations.Change.ValueSet(page.pageId, topicsPath.child(io.hiki.core.model.PathSegment.Element(io.hiki.core.model.ElementId.generate())), io.hiki.core.model.PropertyValue.Tag("dragons"), position = elementPositions[0]),
                io.hiki.core.operations.Change.ValueSet(page.pageId, topicsPath.child(io.hiki.core.model.PathSegment.Element(io.hiki.core.model.ElementId.generate())), io.hiki.core.model.PropertyValue.Tag("bookclub"), position = elementPositions[1]),
            )
        }).open().use { page ->
            render("tag-values-page-${themeName(dark)}", 760, 1000, dark) {
                Box(Modifier.padding(horizontal = 40.dp, vertical = 24.dp)) { io.hiki.app.properties.PagePropertiesSection(page.properties) }
            }
        }
    }

    @Test
    fun newBlock() = forBothThemes { dark ->
        DatabasesFixture(withBlock = false).open().use { fixture ->
            val newId = io.hiki.core.model.BlockId.generate()
            fixture.editor.databases!!.markNew(newId)
            val state = fixture.editor.databases!!.state(newId)
            render("new-block-settings-${themeName(dark)}", 1280, 900, dark) { Box(Modifier.padding(24.dp).width(1000.dp)) { DatabaseBlock(state) } }
        }
    }

    @Test
    fun phone() = forBothThemes { dark ->
        DatabasesFixture().open().use { fixture ->
            render("phone-table-${themeName(dark)}", 380, 900, dark) { Editor(fixture, padding = 16) }
            fixture.block.selectView(fixture.boardSlot)
            render("phone-board-${themeName(dark)}", 380, 900, dark) { Editor(fixture, padding = 16) }
        }
    }

    /** The code field alone on the real language (D3): colouring, its suggestions, and a real error. */
    @Test
    fun codeField() = forBothThemes { dark ->
        val context = CodeTestSchema.context()
        val withSuggestions = HikiCodeFieldState("pages(Assessment)\n  .where(\"school\" in it.tags() && it.grade >= 2.5) // written\n  .")
        render("code-field-suggestions-${themeName(dark)}", 720, 560, dark) {
            Box(Modifier.padding(24.dp)) {
                HikiCodeField(withSuggestions, AppLanguage, context, Modifier.width(560.dp), label = "Query", autofocus = true, preview = { Text("preview slot") })
            }
            androidx.compose.runtime.LaunchedEffect(Unit) {
                kotlinx.coroutines.delay(50)
                withSuggestions.suggest(manual = true)
            }
        }
        val withError = HikiCodeFieldState("pages(Assessment).where(it.kind = \"oral\").count()")
        render("code-field-error-${themeName(dark)}", 720, 300, dark) {
            Box(Modifier.padding(24.dp)) {
                HikiCodeField(withError, AppLanguage, CodeTestSchema.context(FormulaPlace.Computed), Modifier.width(560.dp), multiline = false, label = "Formula", errorNote = "Pages keep the last working formula.")
            }
        }
        val withSubjectSuggestions = HikiCodeFieldState("pages(Assessment).where(it.")
        render("code-field-properties-${themeName(dark)}", 720, 520, dark) {
            Box(Modifier.padding(24.dp)) {
                HikiCodeField(withSubjectSuggestions, AppLanguage, context, Modifier.width(560.dp), label = "Query", autofocus = true)
            }
            androidx.compose.runtime.LaunchedEffect(Unit) {
                kotlinx.coroutines.delay(50)
                withSubjectSuggestions.suggest(manual = false)
            }
        }
    }

    /** The height handle on the block's bottom edge (ui-databases.md "Height"), shown by hovering the block. */
    @Test
    fun heightHandle() = forBothThemes { dark ->
        DatabasesFixture().open().use { fixture ->
            fixture.primeBlock()
            val hover = androidx.compose.ui.geometry.Offset(640f, 300f)
            render("height-handle-table-${themeName(dark)}", 1280, 900, dark, hoverDp = hover) { Editor(fixture) }
            fixture.block.selectView(fixture.allSlot)
            fixture.block.setHeight(io.hiki.core.databases.BlockHeight.Fixed(400))
            render("height-handle-fixed-${themeName(dark)}", 1280, 900, dark, hoverDp = hover) { Editor(fixture) }
            fixture.block.setHeight(io.hiki.core.databases.BlockHeight.Fit)
            fixture.block.selectView(fixture.boardSlot)
            render("height-handle-board-${themeName(dark)}", 1280, 900, dark, hoverDp = hover) { Editor(fixture) }
            fixture.block.selectView(fixture.tableSlot)
            render("height-handle-phone-${themeName(dark)}", 380, 900, dark, hoverDp = androidx.compose.ui.geometry.Offset(190f, 300f)) { Editor(fixture, padding = 16) }
        }
    }

    @Composable
    private fun Editor(fixture: DatabasesFixture, padding: Int = 48) {
        PageEditor(
            editor = fixture.editor,
            pageTitle = { "Grades" },
            onOpenPage = {},
            onHistoryShortcut = { false },
            contentPadding = PaddingValues(start = padding.dp, end = padding.dp, top = 24.dp, bottom = 24.dp),
            linkablePages = emptyList(),
            storedTitle = "Grades",
            header = {},
        )
    }

    // region Rendering

    private fun forBothThemes(block: (dark: Boolean) -> Unit) {
        block(false)
        block(true)
    }

    private fun render(name: String, widthDp: Int, heightDp: Int, dark: Boolean, frames: Int = 60, hoverDp: androidx.compose.ui.geometry.Offset? = null, content: @Composable () -> Unit) {
        val scale = 2f
        val scene = ImageComposeScene(width = (widthDp * scale).toInt(), height = (heightDp * scale).toInt(), density = Density(scale)) {
            HikiTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    TrackInputModality {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) { content() }
                    }
                }
            }
        }
        try {
            // Each frame's image is native memory (≈20 MB at 2x) outside the JVM heap: close all but the last at once.
            var image = scene.render(0)
            // The mouse over [hoverDp] (hover-only parts such as the height handle).
            if (hoverDp != null) scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Move, hoverDp * scale)
            for (frame in 1 until frames) {
                Thread.sleep(15)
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

    // endregion
}
