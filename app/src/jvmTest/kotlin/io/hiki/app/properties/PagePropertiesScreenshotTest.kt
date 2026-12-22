package io.hiki.app.properties

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.remember
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import io.hiki.core.properties.OrphanedValues
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Renders the page properties headlessly (Skia, 2x) in light and dark into build/properties-screenshots/ for visual
 * review against the reference HTML (Protiki/properties_types/properties.html). Not a pixel comparison: it only checks
 * that the images were written. Everything shown comes from a real store seeded with the mockup's data (types and
 * their icons, preview flags, tags, the expanded state), read through [StorePageProperties] as in the app.
 */
class PagePropertiesScreenshotTest {
    private val outputDirectory = File("build/properties-screenshots").apply { mkdirs() }

    @Test
    fun collapsed() = forBothThemes { dark ->
        PropertiesFixture().open().use { fixture ->
            render("collapsed-${themeName(dark)}", widthDp = 760, heightDp = 380, dark = dark) { Page(fixture) }
        }
    }

    @Test
    fun expanded() = forBothThemes { dark ->
        PropertiesFixture(expanded = true).open().use { fixture ->
            fixture.properties.openPaths[fixture.path(fixture.review)] = true
            render("expanded-${themeName(dark)}", widthDp = 760, heightDp = 1080, dark = dark) { Page(fixture) }
        }
    }

    @Test
    fun narrowExpanded() = forBothThemes { dark ->
        PropertiesFixture(expanded = true).open().use { fixture ->
            render("narrow-expanded-${themeName(dark)}", widthDp = 360, heightDp = 1160, dark = dark, sidePadding = 16) { Page(fixture) }
        }
    }

    @Test
    fun narrowCollapsed() = forBothThemes { dark ->
        PropertiesFixture().open().use { fixture ->
            render("narrow-collapsed-${themeName(dark)}", widthDp = 360, heightDp = 360, dark = dark, sidePadding = 16) { Page(fixture) }
        }
    }

    @Test
    fun addRowWithTheTypeDropdown() = forBothThemes { dark ->
        PropertiesFixture(expanded = true).open().use { fixture ->
            kotlinx.coroutines.runBlocking { fixture.properties.startAdding().join() }
            val draft = fixture.properties.addDraft!!
            draft.name.edit { append("rating") }
            draft.typeMenuOpen = true
            render("add-row-dropdown-${themeName(dark)}", widthDp = 760, heightDp = 1460, dark = dark, frames = 30) { Page(fixture) }
        }
    }

    @Test
    fun addRowFilled() = forBothThemes { dark ->
        PropertiesFixture(expanded = true).open().use { fixture ->
            kotlinx.coroutines.runBlocking { fixture.properties.startAdding().join() }
            val draft = fixture.properties.addDraft!!
            draft.name.edit { append("rating") }
            draft.choice = TypeChoiceKey.Primitive(PropertyPrimitive.Number)
            render("add-row-filled-${themeName(dark)}", widthDp = 760, heightDp = 1000, dark = dark, frames = 30) { Page(fixture) }
        }
    }

    /** A page without tags, types or properties: the light row, hidden until the title is hovered (proposed). */
    @Test
    fun emptyPage() = forBothThemes { dark ->
        PropertiesFixture(content = PropertiesFixture.Content.Bare).open().use { fixture ->
            render("empty-page-${themeName(dark)}", widthDp = 760, heightDp = 220, dark = dark) { Page(fixture) }
            render("empty-page-hovered-${themeName(dark)}", widthDp = 760, heightDp = 220, dark = dark, hoverAt = TitleHover) { Page(fixture) }
        }
    }

    /** "+ Add property" on an empty page: the add row in the light row's place. */
    @Test
    fun emptyPageAdding() = forBothThemes { dark ->
        PropertiesFixture(content = PropertiesFixture.Content.Bare).open().use { fixture ->
            kotlinx.coroutines.runBlocking { fixture.properties.startAdding().join() }
            render("empty-page-adding-${themeName(dark)}", widthDp = 760, heightDp = 220, dark = dark, frames = 30) { Page(fixture) }
        }
    }

    /** Types but no tags: no tags line; "# Add tags" after "+ Add type" while the title is hovered. */
    @Test
    fun typesWithoutTags() = forBothThemes { dark ->
        PropertiesFixture(content = PropertiesFixture.Content.NoTags).open().use { fixture ->
            render("no-tags-${themeName(dark)}", widthDp = 760, heightDp = 340, dark = dark) { Page(fixture) }
            render("no-tags-hovered-${themeName(dark)}", widthDp = 760, heightDp = 340, dark = dark, hoverAt = TitleHover) { Page(fixture) }
        }
    }

    /** "Add subproperty" on the untyped group `loan`: the add row inside the group, at the children's indentation. */
    @Test
    fun groupAddRow() = forBothThemes { dark ->
        PropertiesFixture(expanded = true).open().use { fixture ->
            val loan = fixture.properties.view!!.own.first { it.name == "loan" }
            kotlinx.coroutines.runBlocking { fixture.properties.addSubproperty(loan).join() }
            fixture.properties.addDraft!!.name.edit { append("returned") }
            render("group-add-row-${themeName(dark)}", widthDp = 760, heightDp = 1080, dark = dark, frames = 30) { Page(fixture) }
        }
    }

    @Test
    fun chooseTypeDialog() = forBothThemes { dark ->
        PropertiesFixture(expanded = true).open().use { fixture ->
            val choices = fixture.properties.view!!.typeChoices
            render("choose-type-dialog-${themeName(dark)}", widthDp = 760, heightDp = 760, dark = dark, frames = 30) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f))) {
                    Box(Modifier.padding(top = 40.dp, start = 76.dp)) {
                        ChooseTypeDialog(choices, selected = null, onPick = {}, onDismiss = {}, inDialogWindow = false)
                    }
                }
            }
        }
    }

    @Test
    fun removeTypeDialog() = forBothThemes { dark ->
        PropertiesFixture().open().use { fixture ->
            fixture.properties.requestRemoveType(fixture.task)
            render("remove-type-dialog-${themeName(dark)}", widthDp = 760, heightDp = 600, dark = dark, frames = 30) { Page(fixture) }
            // Keep afterwards (so the fixture's state is consistent; not rendered).
            fixture.properties.confirmRemoveType(OrphanedValues.Keep)
        }
    }

    @Test
    fun datePicker() = forBothThemes { dark ->
        render("date-picker-${themeName(dark)}", widthDp = 400, heightDp = 540, dark = dark, sidePadding = 0) {
            Box(Modifier.padding(24.dp)) {
                DatePickerCard(
                    selected = CalendarDate(2026, 11, 21),
                    allowsEmpty = true,
                    onPick = {},
                    onDismiss = {},
                    today = CalendarDate(2026, 11, 14),
                )
            }
        }
    }

    /**
     * The column of a page: the title as the mockup draws it (45/52), then the properties; hovering the column counts
     * for the properties' hover-only actions, as in the editor.
     */
    @Composable
    private fun Page(fixture: PropertiesFixture) {
        val hover = remember { MutableInteractionSource() }
        Column(Modifier.hoverable(hover)) {
            Text("The Hobbit", style = MaterialTheme.typography.displayMedium, color = MaterialTheme.colorScheme.onSurface)
            PagePropertiesSection(fixture.properties, areaHoverSource = hover)
            Text(
                "Borrowed for the book club. Finish before the meeting, then write the review.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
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
        sidePadding: Int = 40,
        /** A pointer resting here (dp from the top left) while rendering. */
        hoverAt: Offset? = null,
        content: @Composable () -> Unit,
    ) {
        val scale = 2f
        val scene = ImageComposeScene(width = (widthDp * scale).toInt(), height = (heightDp * scale).toInt(), density = Density(scale)) {
            HikiTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).padding(horizontal = sidePadding.dp, vertical = 24.dp)) {
                        content()
                    }
                }
            }
        }
        try {
            var image = scene.render(0)
            if (hoverAt != null) scene.sendPointerEvent(PointerEventType.Move, Offset(hoverAt.x * scale, hoverAt.y * scale))
            for (frame in 1 until frames) {
                Thread.sleep(5)
                image.close()
                image = scene.render(frame * 16_000_000L)
            }
            val file = File(outputDirectory, "$name.png")
            file.writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
            image.close()
            assertTrue(file.length() > 0)
        } finally {
            scene.close()
        }
    }

    private fun themeName(dark: Boolean) = if (dark) "dark" else "light"

    private companion object {
        /** Over the title's text. */
        val TitleHover = Offset(120f, 50f)
    }
}
