# Page export (Markdown, HTML, PDF)

Backend for exporting one page, optionally with its subpages, and the Export dialog (built 2026-11-20, see "Export
dialog"). Code: `core/src/commonMain/kotlin/io/hiki/core/export/` (pure, every platform), app side in
`app/.../export/` (gathers the page, renders math, saves the file).

## Weight budget

No libraries were added; the web download grows only by the exporter code itself.

- **Compression**: one small DEFLATE encoder (`codec/Deflate.kt`, LZ77 + fixed Huffman codes) serves PDF streams,
  ZIP entries and PNG. It compresses only, and gets within a few percent of a full encoder on text and fonts.
- **PDF**: Hiki's own writer (`pdf/PdfWriter.kt`) and layout (`PdfExport.kt`). It uses no PDFBox or browser print.
  Fonts are the TTFs the app already ships (Inter Regular, SemiBold and Bold; JetBrains Mono Regular and Bold),
  embedded as **subsets** (`pdf/TrueTypeFont.kt`). A typical page is 50–100 KB.
- **Math**: the app's LaTeX renderer (already in the bundle) draws each formula offscreen to pixels. The PDF embeds
  them as images, and HTML as PNG data URIs.

## Pipeline

1. The app resolves the page into an `ExportPage`:
   - title and properties as display text, with groups as children;
   - blocks as their Markdown;
   - database blocks as the table their active view shows (`ExportBlock.Database`);
   - inline formulas replaced by their values (optional);
   - subpages (optional).
2. `PageExport.mathSources(page)` lists the formulas to render. A missing render falls back to the LaTeX source.
3. `PageExport.export(ExportInput(page, math, paperSize), format, fonts)` returns `ExportFile(name, mimeType, bytes)`.

## Formats

| | One page | With subpages |
|---|---|---|
| Markdown | `Title.md` | `Title.zip`: `Title.md` plus a folder `Title/` per level, recursively |
| HTML | `Title.html`, self-contained (inline CSS, no scripts, light/dark) | the same file, subpages as sections after the page |
| PDF | `Title.pdf`, A4 or Letter | the same file, each subpage on a new sheet |

**Markdown**
- Blocks keep their own text. List items are one line apart, other blocks a blank line apart.
- The title becomes `# Title`.
- Properties become YAML front matter, with every scalar double-quoted.
- A database view becomes a GFM table, with its title in bold.

**Links**
- `hiki:page/…` links to pages in the same export become relative links (Markdown), anchors (HTML) or PDF links.
- Links to other pages keep only their label: outside Hiki the target doesn't exist.

**Images** (docs/images.md "Export")
- `PageExport.imageSources(page)` lists the uploaded files; the caller resolves them into `ExportInput.images`.
- Markdown: a page with images becomes a zip with `files/<id>.<ext>`; HTML embeds the original as a `data:` URI;
  PDF draws the decoded pixels the caller passes. An unresolved image exports as "Image not available: alt".

**Tables** (docs/ui-tables.md)
- Column alignment carries over.
- `\|` and `<br>` are decoded.
- Lists inside cells stay lists.
- In a PDF, columns are sized from their natural and minimum widths, and the header row repeats on every sheet.

**PDF details**
- Page numbers appear when there is more than one sheet.
- Bookmarks cover each page, with its headings under it.
- Text is selectable and searchable through ToUnicode maps.
- Italic is slanted, because the fonts have no italic cut.
- Characters missing from both fonts (emoji, CJK) print as the missing-glyph box but copy as their real text (`ActualText`).

**File names**
- Characters no file system accepts are replaced, and names are capped at 80 characters.
- Siblings with the same title get " (2)".

## Options

- **Properties**: `ExportOptions.includeProperties` keeps or removes them (front matter, the property list). The dialog
  starts with them **off** (2026-12-02; the preference key changed, so everyone starts off once).
- **Header**: `ExportOptions.header`:
  - `ExportHeader()` is the page title;
  - `ExportHeader("…")` is another text;
  - `null` leaves the title out (the file starts with the first block).
  - Only the exported page is affected: subpages keep their titles, and the file name stays the page's.
- **Reading order** (`ExportPage.allPages`): the exported page first and complete, then its subpages depth first (each
  complete before the next, a PDF sheet each), then the linked pages. Nothing is ever interleaved; PDF, HTML and the
  Markdown ZIP follow the same order.
- **Linked pages** (`ExportOptions.includeLinkedPages`, off by default): the pages the exported page and its exported
  subpages link to (`hiki:page/` links), appended after everything else.
  - Each once, in the order the links appear, never one already in the export; one level deep (without their own
    subpages or links).
  - Only pages this device holds: filtered sync gives a device exactly the pages its user can read, so an unreadable
    target (and a deleted one, a type description) is left out.
  - Links to an appended page become internal (PDF link, HTML anchor, relative Markdown link); others keep their label.
  - Markdown: linked pages are files next to `Page.md` in the ZIP. Publishing never appends them.
- **PDF options** (`ExportInput.pdf: PdfOptions`, docs/pdf-export-options.md "As decided"): smart page breaks, one long
  page, a table of contents with its depth, header and footer slots, image captions; the fonts are `PdfFonts`.

**PDF options in detail**
- **Smart page breaks** (on): a heading moves to the next sheet with the start of what follows (the whole next block
  when short or unsplittable, else three of its lines; headings in a row move together); paragraphs and list items of
  ≤ 4 lines, code of ≤ 12 lines and quotes or callouts of ≤ ⅓ sheet never split; a block that splits leaves ≥ 2 lines on
  each side; a list's first item never stays alone. Blocks are measured by laying them out on a scratch sheet. Off:
  sheets fill to the bottom margin (headings keep two lines after them).
- **One long page**: one sheet as wide as A4 and as tall as the content, cropped below it (MediaBox); subpages and linked
  pages follow after a rule. Over 14,400 pt (the viewers' limit) the content continues on another such sheet. No page
  numbers; the ToC has links but no numbers.
- **Table of contents**: after the exported page's title and properties, "Contents" with the headings down to the depth
  (H1, H1–H2, H1–H3, all), subpage titles (their headings under them) and linked page titles; each entry is a link with
  its page number right-aligned after a dotted leader (numbers drawn once the layout is done). The content starts on
  the next sheet.
- **Header and footer**: three slots each (left, centre, right): None, Date (the current date, or one chosen
  in the dialog; the user's date format), Text (a custom text, empty until written), Organization (the server's name and icon, an initials badge without one; full members only, never
  guests or local use), Page number ("2 / 5", from two sheets). The header has a rule under it and can skip the first
  page. Text that doesn't fit its third is shortened with "…".
- **Images**: centred, 9 pt corners (the editor's 12 dp; a clipping path), the alt text as a centred caption under them
  (switchable), kept on the image's sheet. The size is the block's, as the same share of the column as in the editor's
  720 dp column, times `PdfOptions.imageScale` (default 1, kept within 0.25–2); never wider than the column and at most half
  a sheet's text height × the scale (2026-12-14: images came out much bigger than in Hiki, a portrait photo filled a sheet).
- **Images submenu** (Layout › Images, decided 2026-12-14, mockups/pdf-export-images.html with the starred alternatives):
  - **Size**: the M3 Expressive slider (the Weights slider's look), 25–200 %, continuous, with a light catch at 100 %
    ("As in Hiki"); ← → 5 %, Page Up/Down 25 %. Stored per device (`export.pdf.imagePercent`).
  - **Wrap text around images** (off by default, `export.pdf.wrapText`): an image at most half the column wide that a
    paragraph follows goes to the column's end (right), its caption under it, end-aligned. That paragraph and the next
    ones flow beside it 12 pt away, then under it at full width; any other block starts 12 pt below the image. Lines
    beside the image never move to another sheet (the image fits on its sheet). Wider images keep their own lines.
  - The Image descriptions switch stays in Content.
- **Fonts**: Default (Inter static instances + JetBrains Mono), the editor's font theme, or Custom (a preset, or own
  heading, body and code families with their weights). Theme fonts are variable files, instanced at export time for
  the glyphs used (`pdf/GlyphVariations.kt`: fvar/avar/gvar, IUP, composites, phantom-point advances; matches fontTools'
  static instances within a unit). Body bold is the body weight + 300, table headers + 200; characters the body font
  lacks fall back to Inter, then the code font. A system font can't be embedded: Inter stands in, and the menu says so.
- **Preview**: `PageExport.renderPdf` returns the file with a display list per sheet (`PdfSheet`); the dialog draws every
  sheet from it (text in the same family and weight), so the preview is the real layout.

Mockup: `mockups/export.html`. It has three header alternatives (1: title switch plus text, 2: one title field, 3: 1 plus a
running header and page numbers), a layout with or without a live preview, and desktop and phone views.

## Export dialog: approved 2026-11-20

The user approved the mockup as screenshotted, with these defaults:
- **layout A**: the options on the left as segmented groups, and a live preview of the file on the right (on phone, a
  full-screen dialog with the preview on top);
- **header 1**: a Title switch, plus an editable title text with an undo button back to the page title;
- **Properties**: a switch;
- **other options**: Subpages and Formulas as values switches, and Paper (A4 | Letter) for PDF only;
- **entry points**: the page menu (⋮ → Export…) and the command palette;
- **actions**: Cancel (text) and Export (FilledTonal, `download`), with the file name and its size estimate at the start.

Option changes never re-animate the dialog: only the options and the preview update. Frozen reference copy:
`Protiki/export/export.html`.

**As built** (`app/.../export/ExportDialog.kt`, `ExportDialogState.kt`, `ExportPreview.kt`):
- Opens from the page's "More" menu in the sidebar (Export… in its own group before Move to trash) and from the command
  palette (Ctrl+/): **Page: Export…** (keywords download, pdf, markdown, html, save, print), for the open page,
  view-only pages included. Shortcut: **Ctrl+Shift+E** (Cmd+Shift+E on macOS), anywhere a page is open; the editor's
  Ctrl+E (inline code) ignores it.
- The last used format, paper and switches are kept per device (`DevicePreferences.export`); the title text is not.
- The preview is drawn in Compose from the export model (Markdown: the real exported text); the size estimate exports
  in the background 300 ms after the last change. A PDF shows "1 / N" when the estimate has more than one sheet.
- Export failures show a snackbar inside the dialog (as Settings); a cancelled save dialog keeps it open silently.

## PDF options in the dialog: decided 2026-12-02, built

Spec and decisions: docs/pdf-export-options.md "As decided"; mockup `mockups/pdf-export.html` (Alternatives set to the
decided ones). In `ExportDialog.kt` (options pane), `ExportDialogState.kt`, `PdfSheetPreview.kt`, `ExportFonts.kt`,
`fonts/ExportFontPanels.kt`:
- **Content** adds **Linked pages** (every format, off), and for PDF **Table of contents** (with a **Contents levels**
  button group H1 | H1–H2 | H1–H3 | All under the group, default H1–H2) and **Image descriptions** (on).
- **Layout** (PDF only) replaces Paper: A4 | Letter | One long page, then **Font** (a menu: Default · Inter, Editor
  theme · its name and fonts, Custom › its choice), **Smart page breaks** (hidden for one long page) and **Header &
  footer** (opens its submenu).
- **Submenus** replace the options pane's content: `AnimatedContent` over the pane's levels, the old level sliding out
  to the left and the new in from the right (back reversed), `MotionScheme.defaultSpatialSpec()` with a fast-effects
  fade; only a fade with reduced motion. A 48 dp ← (its glyph on the groups' start edge) and the title in Title Medium
  head each. Escape goes back a level first, then closes. Another format returns to the main options.
- **Custom font**: Choose theme | Custom theme at the top. Choose theme: the theme presets' cards. Custom theme: Headings,
  Body and Code rows (each opening its family cards, bundled families only) and Weights (headings, body text, code).
- **Header & footer**: Header Left / Centre / Right and "On the first page"; Footer Left / Centre / Right; each slot a
  menu (None, Date, Custom text, Organization, Page number; Organization only for members). While a Date slot is used,
  a Date row: Current date (the day of the export) or Choose a date… (the docked date picker). While a Text slot is used,
  a Custom text field.
- **Preview**: the PDF's real sheets, all of them, one under another; the bar names the file and its pages. The old
  approximation shows only until the first layout is in.
- Kept per device: format, paper, switches, contents depth, slots, first-page header, font choice, the custom font and
  the custom text (`ExportPreferences`); the title text and a chosen date aren't.
- Tests: core `PdfLayoutTest`, `pdf/FontInstanceTest`; app `ExportPdfOptionsUiTest`, `ExportPageBuilderTest`
  (linked pages), `ExportDialogUiTest`; screenshots `ExportPdfOptionsScreenshotTest` → `hiki/build/pdf-export-screenshots/`.

## Open

- Emoji and CJK in PDFs would need a fallback font, which is not bundled (weight). Decide whether that matters.
- Whole-workspace export (VISION "no lock-in") can reuse the Markdown ZIP with every top-level page.
