package io.hiki.app.icons

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.graphics.vector.group
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** Material Symbols use a 960 × 960 grid whose SVG viewBox starts at y = -960. */
private const val SymbolGridSize = 960f

/**
 * Builds an [ImageVector] from a Material Symbols SVG path (viewBox `0 -960 960 960`), 20 dp unless
 * [sizeDp] says otherwise (24 for glyphs fetched at optical size 24). The fill colour is irrelevant:
 * `Icon` tints with the current content colour.
 */
internal fun materialSymbol(name: String, pathData: String, sizeDp: Int = 20): ImageVector =
    ImageVector.Builder(
        name = name,
        defaultWidth = sizeDp.dp,
        defaultHeight = sizeDp.dp,
        viewportWidth = SymbolGridSize,
        viewportHeight = SymbolGridSize,
    ).apply {
        // Shift the SVG's negative y range into the viewport.
        addGroup(translationY = SymbolGridSize)
        addPath(pathData = addPathNodes(pathData), fill = SolidColor(Color.Black))
        clearGroup()
    }.build()

/**
 * The tree row chevron, exactly as in the approved mockup: a 2 dp stroked "v" (`M6 8l4 4l4-4` in a
 * 20 × 20 box). Its bounding box (x 6–14, y 8–12) is centred on the icon's centre (10, 10), so rotating
 * the whole icon by 180° turns it around its own visual centre without any vertical drift.
 */
internal val TreeChevron: ImageVector by lazy {
    ImageVector.Builder(
        name = "tree_chevron",
        defaultWidth = 20.dp,
        defaultHeight = 20.dp,
        viewportWidth = 20f,
        viewportHeight = 20f,
    ).apply {
        group {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(6f, 8f)
                lineToRelative(4f, 4f)
                lineToRelative(4f, -4f)
            }
        }
    }.build()
}

/** Maps a page's icon key (a Material Symbols name) to its outlined and filled glyph. */
internal object PageIcons {
    private class Glyphs(val outlined: ImageVector, val filled: ImageVector)

    private val glyphsByKey: Map<String, Glyphs> by lazy {
        mapOf(
            "inbox" to Glyphs(MaterialSymbols.Inbox, MaterialSymbols.InboxFilled),
            "folder" to Glyphs(MaterialSymbols.Folder, MaterialSymbols.FolderFilled),
            "book_2" to Glyphs(MaterialSymbols.Book2, MaterialSymbols.Book2Filled),
            "palette" to Glyphs(MaterialSymbols.Palette, MaterialSymbols.PaletteFilled),
            "sync_alt" to Glyphs(MaterialSymbols.SyncAlt, MaterialSymbols.SyncAltFilled),
            "lab_profile" to Glyphs(MaterialSymbols.LabProfile, MaterialSymbols.LabProfileFilled),
            "description" to Glyphs(MaterialSymbols.Description, MaterialSymbols.DescriptionFilled),
            "checklist" to Glyphs(MaterialSymbols.Checklist, MaterialSymbols.ChecklistFilled),
            "map" to Glyphs(MaterialSymbols.Map, MaterialSymbols.MapFilled),
            "route" to Glyphs(MaterialSymbols.Route, MaterialSymbols.RouteFilled),
            "dns" to Glyphs(MaterialSymbols.Dns, MaterialSymbols.DnsFilled),
            "auto_stories" to Glyphs(MaterialSymbols.AutoStories, MaterialSymbols.AutoStoriesFilled),
            "calendar_month" to Glyphs(MaterialSymbols.CalendarMonth, MaterialSymbols.CalendarMonthFilled),
            "skillet" to Glyphs(MaterialSymbols.Skillet, MaterialSymbols.SkilletFilled),
            "archive" to Glyphs(MaterialSymbols.Archive, MaterialSymbols.ArchiveFilled),
            CANVAS_KEY to Glyphs(CanvasSymbols.DashboardCustomize, CanvasSymbols.DashboardCustomizeFilled),
        )
    }

    /** A canvas page's icon (docs/canvas.md §1, decided 13). */
    const val CANVAS_KEY: String = "dashboard_customize"

    /** Icon key used for pages without an icon of their own and for unknown keys. */
    const val DEFAULT_KEY: String = "description"

    fun forKey(iconKey: String?, filled: Boolean): ImageVector {
        val glyphs = glyphsByKey[iconKey] ?: glyphsByKey.getValue(DEFAULT_KEY)
        return if (filled) glyphs.filled else glyphs.outlined
    }
}
