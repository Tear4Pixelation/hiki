package io.hiki.app.types

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.properties.PropertyPrimitive
import io.hiki.app.properties.TypeChoiceKey
import io.hiki.app.shell.AppShell
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.TrackInputModality
import io.hiki.core.databases.StoredCode
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Computed properties rendered headlessly (Skia, 2x) in light and dark into build/types-screenshots/ for visual review
 * against Protiki/databases/types.html (`#Subject/grade`) and databases.html#physics: the formula section, its error
 * state, the Functions sheet, the retype dialog, and on a page the row, the preview item and the formula popover.
 * Book gets `double` (`this.pages * 2`, previewed): 620 on every page.
 */
class ComputedScreenshotTest {
    private val outputDirectory = File("build/types-screenshots").apply { mkdirs() }

    private val double = PropertyId.generate()

    /** Book's `double`, previewed, with [formula]. */
    private fun seed(fixture: TypesFixture, formula: String = "this.pages * 2") = runBlocking {
        val last = fixture.registry().liveProperties(fixture.book).maxOf { it.position }
        fixture.store.writer.submit(
            listOf(
                Change.PropertyCreate(double, fixture.book, "double", ValueType.Computed, position = FractionalIndex.between(last, null)),
                Change.PropertySetFormula(double, StoredCode(formula)),
                Change.PropertySetPreview(double, true),
            ),
        )
        fixture.awaitStore { fixture.registry().property(double)?.formula != null }
        withTimeout(5_000) { while (fixture.types.computedSchema?.resultType(double) == null) delay(10) }
    }

    /** `double` expanded: the formula, "Returns Number", "On The Hobbit ▾ → 620", Show in preview, the note. */
    @Test
    fun formulaSection() = forBothThemes { dark ->
        TypesFixture().open().use { fixture ->
            seed(fixture)
            val state = screen(fixture, fixture.book)
            state.openPropertyId = double
            render("computed-formula-${themeName(dark)}", widthDp = 840, heightDp = 1500, dark = dark, frames = 40) { Content(state) }
        }
    }

    /** A draft with an error: the wavy underline, the message and "Pages keep the last working formula.". */
    @Test
    fun formulaError() = forBothThemes { dark ->
        TypesFixture().open().use { fixture ->
            seed(fixture)
            fixture.types.formulaDrafts[double] = "this.pagez * 2"
            val state = screen(fixture, fixture.book)
            state.openPropertyId = double
            render("computed-formula-error-${themeName(dark)}", widthDp = 840, heightDp = 1500, dark = dark, frames = 40) { Content(state) }
        }
    }

    /** Book's screen (content area 1100 dp) with `double` open and the Functions sheet open, pushing the content. */
    @Test
    fun functionsSheet() = forBothThemes { dark ->
        TypesFixture().open().use { fixture ->
            seed(fixture)
            val state = screen(fixture, fixture.book)
            state.openPropertyId = double
            state.functionsOpen = true
            render("computed-functions-sheet-${themeName(dark)}", widthDp = 1100, heightDp = 1000, dark = dark, frames = 40) { Content(state) }
        }
    }

    /** `Make “edition” computed?` (six pages have values for it). */
    @Test
    fun retypeToComputedDialog() = forBothThemes { dark ->
        TypesFixture().open().use { fixture ->
            val state = screen(fixture, fixture.book)
            state.requestRetype(fixture.property(fixture.book, "edition")!!, TypeChoiceKey.Primitive(PropertyPrimitive.Computed))
            runBlocking { withTimeout(5_000) { while (state.dialog == null) delay(5) } }
            render("computed-retype-dialog-${themeName(dark)}", widthDp = 840, heightDp = 700, dark = dark, frames = 30) { Content(state) }
        }
    }

    /**
     * The Hobbit with its properties expanded: `double`'s row (`fx 620 read-only`); then collapsed, its preview line
     * ("double fx 620"); then expanded again with the formula popover open.
     */
    @Test
    fun pageRowPreviewAndPopover() = forBothThemes { dark ->
        TypesFixture().open().use { fixture ->
            seed(fixture)
            val navigation = TypeNavigation()
            runBlocking { fixture.store.setPropertiesExpanded(fixture.hobbit, true) }
            render("computed-page-row-${themeName(dark)}", widthDp = 1280, heightDp = 1000, dark = dark, frames = 60) { App(fixture, navigation) }
            runBlocking { fixture.store.setPropertiesExpanded(fixture.hobbit, false) }
            render("computed-page-preview-${themeName(dark)}", widthDp = 1280, heightDp = 600, dark = dark, frames = 60) { App(fixture, navigation) }
            runBlocking { fixture.store.setPropertiesExpanded(fixture.hobbit, true) }
            val path = ValuePath.of(PathSegment.Property(double))
            render("computed-page-popover-${themeName(dark)}", widthDp = 1280, heightDp = 1000, dark = dark, frames = 80, beforeFrame = { frame ->
                if (frame == 40) fixture.session.editing.current?.properties?.formulaPopoverPath = path
            }) { App(fixture, navigation) }
        }
    }

    // region Harness (as TypeEditorScreenshotTest's)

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

    @Composable
    private fun Content(state: TypeScreenState) {
        TrackInputModality {
            TypeScreen(
                state = state,
                focusName = false,
                onOpenPage = {},
                onOpenType = {},
                onGone = {},
                horizontalPadding = 40.dp,
                topPadding = 8.dp,
                compact = false,
                touch = false,
            )
        }
    }

    private fun screen(fixture: TypesFixture, typeId: TypeId): TypeScreenState = runBlocking {
        val state = fixture.types.screen(typeId, fixture.scope)
        withTimeout(5_000) { while (state.pages == null || state.type == null) delay(5) }
        state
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
        beforeFrame: (Int) -> Unit = {},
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
            var image = scene.render(0)
            for (frame in 1 until frames) {
                beforeFrame(frame)
                // Engine reads and store writes run on other threads: give them time between frames.
                Thread.sleep(20)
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
