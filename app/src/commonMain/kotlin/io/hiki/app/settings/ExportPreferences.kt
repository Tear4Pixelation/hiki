package io.hiki.app.settings

import io.hiki.app.data.KeyValueStorage

/**
 * The Export dialog's last used choices on this device (docs/export.md "Export dialog"): the format, the paper and the
 * switches, and the PDF options (docs/pdf-export-options.md "As decided"). The title text and the header's text are not
 * kept (they belong to a page). Unknown or missing values fall back to the defaults.
 */
class ExportPreferences(private val storage: KeyValueStorage) {
    /** `md`, `html` or `pdf` (the formats' extensions); null: never chosen. */
    var format: String?
        get() = storage.read(FORMAT)
        set(value) = storage.write(FORMAT, value)

    /** `a4`, `letter` or `long` (one long page); null: never chosen. */
    var paper: String?
        get() = storage.read(PAPER)
        set(value) = storage.write(PAPER, value)

    var title: Boolean
        get() = storage.read(TITLE)?.toBooleanStrictOrNull() ?: true
        set(value) = storage.write(TITLE, value.toString())

    /** Off by default (the user, 2026-12-02). */
    var properties: Boolean
        get() = storage.read(PROPERTIES)?.toBooleanStrictOrNull() ?: false
        set(value) = storage.write(PROPERTIES, value.toString())

    var subpages: Boolean
        get() = storage.read(SUBPAGES)?.toBooleanStrictOrNull() ?: false
        set(value) = storage.write(SUBPAGES, value.toString())

    var linkedPages: Boolean
        get() = storage.read(LINKED)?.toBooleanStrictOrNull() ?: false
        set(value) = storage.write(LINKED, value.toString())

    var formulaValues: Boolean
        get() = storage.read(FORMULAS)?.toBooleanStrictOrNull() ?: true
        set(value) = storage.write(FORMULAS, value.toString())

    var smartBreaks: Boolean
        get() = storage.read(SMART_BREAKS)?.toBooleanStrictOrNull() ?: true
        set(value) = storage.write(SMART_BREAKS, value.toString())

    var imageCaptions: Boolean
        get() = storage.read(CAPTIONS)?.toBooleanStrictOrNull() ?: true
        set(value) = storage.write(CAPTIONS, value.toString())

    /** Images' size in percent of the size in Hiki (25–200, 100: as in Hiki). */
    var imagePercent: Int
        get() = storage.read(IMAGE_PERCENT)?.toIntOrNull()?.coerceIn(25, 200) ?: 100
        set(value) = storage.write(IMAGE_PERCENT, value.toString())

    var wrapText: Boolean
        get() = storage.read(WRAP_TEXT)?.toBooleanStrictOrNull() ?: false
        set(value) = storage.write(WRAP_TEXT, value.toString())

    /** The table of contents: `off` or a depth's name (`H1`, `H2`, `H3`, `All`); null: never chosen. */
    var contents: String?
        get() = storage.read(CONTENTS)
        set(value) = storage.write(CONTENTS, value)

    /** The depth last chosen, kept while the table of contents is off. */
    var contentsDepth: String?
        get() = storage.read(CONTENTS_DEPTH)
        set(value) = storage.write(CONTENTS_DEPTH, value)

    /** The header's slots as `start,center,end` slot names; null: never chosen. */
    var header: String?
        get() = storage.read(HEADER)
        set(value) = storage.write(HEADER, value)

    var footer: String?
        get() = storage.read(FOOTER)
        set(value) = storage.write(FOOTER, value)

    var headerOnFirstPage: Boolean
        get() = storage.read(HEADER_FIRST)?.toBooleanStrictOrNull() ?: true
        set(value) = storage.write(HEADER_FIRST, value.toString())

    /** A Text slot's custom text; null: never written. */
    var slotText: String?
        get() = storage.read(SLOT_TEXT)
        set(value) = storage.write(SLOT_TEXT, value)

    /** `default`, `editor` or `custom`; null: never chosen. */
    var font: String?
        get() = storage.read(FONT)
        set(value) = storage.write(FONT, value)

    /** Custom: `theme` (a preset) or `custom` (own fonts). */
    var customFontMode: String?
        get() = storage.read(CUSTOM_MODE)
        set(value) = storage.write(CUSTOM_MODE, value)

    /** Custom › Choose theme: the preset's id. */
    var customPreset: String?
        get() = storage.read(CUSTOM_PRESET)
        set(value) = storage.write(CUSTOM_PRESET, value)

    /** Custom › Custom theme: the selection, encoded as the font theme setting is (`FontThemeSetting.encode`). */
    var customSelection: String?
        get() = storage.read(CUSTOM_SELECTION)
        set(value) = storage.write(CUSTOM_SELECTION, value)

    private companion object {
        const val FORMAT = "export.format"
        const val PAPER = "export.paper"
        const val TITLE = "export.title"

        // A new key: the old one was on by default and kept whenever toggled; properties start off for everyone now.
        const val PROPERTIES = "export.properties2"
        const val SUBPAGES = "export.subpages"
        const val LINKED = "export.linkedPages"
        const val FORMULAS = "export.formulaValues"
        const val SMART_BREAKS = "export.pdf.smartBreaks"
        const val CAPTIONS = "export.pdf.imageCaptions"
        const val IMAGE_PERCENT = "export.pdf.imagePercent"
        const val WRAP_TEXT = "export.pdf.wrapText"
        const val CONTENTS = "export.pdf.contents"
        const val CONTENTS_DEPTH = "export.pdf.contentsDepth"
        const val HEADER = "export.pdf.header"
        const val FOOTER = "export.pdf.footer"
        const val HEADER_FIRST = "export.pdf.headerOnFirstPage"
        const val SLOT_TEXT = "export.pdf.slotText"
        const val FONT = "export.pdf.font"
        const val CUSTOM_MODE = "export.pdf.customFontMode"
        const val CUSTOM_PRESET = "export.pdf.customPreset"
        const val CUSTOM_SELECTION = "export.pdf.customSelection"
    }
}
