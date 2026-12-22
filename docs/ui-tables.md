# Tables in the editor

> Status: **approved 2026-11-20** with every recommendation (one block per table, header A, editing cell A,
> content-sized columns, no header column). Built 2026-11-20 (see "Built" at the end). Mockup: `mockups/table.html` (switches for the open
> alternatives). Source: the Features page, "Markdown table editor": M3 Expressive segmented design, every cell its
> own item, the Markdown source only on request (right-click), never by default.

## Storage (proposed)

A table is **one block whose text is a GFM pipe table** (header row, delimiter row, body rows). Its kind is read from
the text like every other block (editor.md §1): the first line starts with `|` and the second is a valid delimiter
row. Nothing new is stored and no operation kinds are added; every edit is a `block.editText` of the whole table text.

Why Markdown although it isn't required: search, copy and paste, conflict copies, export and the MCP agents
(`read_page` returns Markdown) all work with no extra code, and agents can write tables.

- The editor always writes the canonical form: pipes padded so columns line up, `:---`, `:---:`, `---:` for alignment.
  Hand-written tables (no outer pipes, ragged rows) are read leniently and rewritten canonically on the first edit.
- `|` in a cell is stored as `\|`; a line break in a cell (Shift+Enter) as `<br>`.
- GFM always has a header row, so the first row is always the header (it may be left empty).
- Cell edits are debounced like block text (500 ms), so typing in a cell is one `block.editText` per pause.

**Trade-off:** conflicts are per block. Two devices editing *different* cells of the same table at the same time
produce a conflict copy of the whole table (operations.md §6.5). A conflict copy of a table needs the label-block
form (like fenced blocks), since a prefix would break the first row. Alternative: one block per row (fewer
conflicts, more complex moves and Markdown export). **Open question 1.**

## Look

- **Grid:** every cell is its own surface; 2 dp gaps; 4 dp inner corners; 12 dp on the table's four outer corners.
  Body cells `surfaceContainer`. Hover: `onSurface` 8 % state layer.
- **Cells:** min 96 dp, max 320 dp wide (text wraps), min 44 dp high, padding 12 dp vertical / 16 dp horizontal,
  `bodyMedium` 14/20 sp. Columns size to their content; a wider table scrolls sideways inside the page column (the
  page never scrolls sideways). Inline Markdown (bold, italic, code, `[[links]]`, math) renders in cells.
- **Header row** (open question 2): **A** `surfaceContainerHighest` + SemiBold (recommended), **B** `secondaryContainer`
  + SemiBold, **C** body tone, SemiBold, 4 dp extra gap below.
- **Cell being edited:** all four corners morph to 12 dp (fast spatial spring), like a selected segmented item.
  Open question 3: **A** `surfaceContainerLowest` + 2 dp `primary` inner outline (recommended: reads as a text
  field), **B** `secondaryContainer` fill. That cell shows its Markdown exactly as an active text block does (see
  "Markdown in cells").
- **Selected cells** (Esc, Shift+click, Shift+arrows): `secondaryContainer`, 12 dp corners.

## Handles and adding

- **Row handle:** a 16 × 28 dp `surfaceContainerHighest` pill with `drag_indicator`, centred on the table's start edge
  at the hovered row. **Column handle:** 28 × 16 dp, centred on the top edge at the hovered column. Hover: `primary`.
  Click opens the row or column menu; drag moves the row or column with a 3 dp `primary` drop line (the dragged
  cells dim to 40 %). The header row cannot be moved or deleted.
- **Add row / Add column:** 20 dp slim `surfaceContainerLow` bars with `add` along the bottom and end edges, shown
  while the table is hovered (always on touch). Tab in the last cell also adds a row.
- The block handle (editor.md §14) stays in the gutter, level with the header row; its menu: Add block above,
  View Markdown source, Copy as Markdown, Delete table (danger, snackbar with Undo).

## Menus (M3 Expressive vibrant vertical menu, ui-properties.md "Row menu")

- **Row:** Insert row above / below · Duplicate row, Clear row, Delete row (danger).
- **Column:** Insert column left / right · alignment as a connected three-way segment (left, centre, right), Sort A → Z,
  Sort Z → A (natural order, header stays) · Clear column, Delete column (danger).
- **Right-click on a cell** (long press on touch): Cut, Copy, Paste (+ Clear cells with a range) · Insert row
  above / below, Insert column left / right · Delete row, Delete column · **View Markdown source**, Copy as Markdown.
- Deletes show a snackbar with Undo.

## Lists in cells (user, 2026-11-20)

A GFM cell is one line, so a cell's lines are joined with `<br>`. Lines starting with list syntax (`- `, `* `, `+ `,
`1. `, `- [ ] ` / `- [x] `, indented by two spaces per level) render as a list inside the cell, with the same bullets,
numbers and checkboxes as list blocks (scaled to the cell's 14 sp). While editing, Enter at the end of a list line
continues the list (an empty item ends it, like list blocks); elsewhere in a list cell Enter still goes to the cell
below only on a non-list line. Tab inside a list line indents it (Shift+Tab outdents) instead of moving cells;
Tab at the line's end moves to the next cell when the item is empty or not a list. Checkboxes are clickable in
the inactive table.

## Keys

| Key | In a cell being edited |
|---|---|
| Tab / Shift+Tab | next / previous cell (row-major); Tab in the last cell adds a row |
| Enter | cell below (adds a row at the end) |
| Shift+Enter | line break in the cell |
| Ctrl+Enter | leave the table, caret in the block below |
| Arrows | move the caret; at the cell's edge, into the neighbouring cell |
| Esc | stop editing, the cell becomes selected |

With cells selected: arrows move, Shift+arrows extend, Enter edits, typing replaces, Backspace/Delete clears.
Copy of a range puts TSV and a Markdown table on the clipboard; pasting TSV or a Markdown table into a cell fills
cells from there, adding rows and columns as needed (**proposed**, not in the mockup).

## Source view

Only on request (cell context menu or block menu). The table is replaced by the code-block box with the canonical
Markdown (JetBrains Mono 14/20, `surfaceContainerHighest`, 8 dp corners) and a header line "Markdown source" with a
tonal **Show table** button. Edits are parsed live; invalid text shows the error line (as ui-math.md) and Show table
keeps the last valid version (snackbar). The view is per device and not stored; leaving the page closes it.

## Inserting

- Slash menu, *Basic blocks*: **Table** (icon `table`): a 3 × 3 table with an empty header row, caret in the first
  header cell.
- Typing or pasting a Markdown table makes a table block.

## Decided (2026-11-20)

1. Storage: one block per table.
2. Header row: A (`surfaceContainerHighest` + SemiBold).
3. Editing cell: A (`surfaceContainerLowest` + 2 dp `primary` inner outline).
4. Column widths: content-sized, nothing extra stored.
5. No header column.
6. Lists inside cells (above).

## Markdown in cells (approved 2026-12-13)

Mockup: `mockups/table-cell-markdown.html`. The user chose **B** and the formatting bar (both recommended).

- A cell takes the same inline Markdown as a text block: bold, italic, strikethrough, inline code, page and web links,
  `{= }` formulas, dates, mentions, and inline math `$…$` (ui-math.md). Block syntax means nothing in a cell (except
  the list lines above); the stored cell text is the Markdown as typed (`|` escaped as `\|`).
- **Not edited:** each line renders like an inactive text block (built 2026-11-20, see "Built").
- **Edited (B, like a text block):** the field shows its Markdown as the active text block does, through the same output
  transformation (`showActiveMarkdown`, `ActiveFieldStyling.kt`): markers in the marker colour, the text they mark
  already formatted, inline code on its background, links and chips as in the active block; inline math rendered unless
  the caret is in it, then its LaTeX highlighted with the preview bubble above it (the text block's card in a popup,
  `MathPreviewCard`). ←/→ step into a rendered formula and over chips; a click on a formula puts the caret at the end of
  its LaTeX; with rendered math the caret is text-sized. Copy and cut take the raw Markdown.
- **Formatting:** Ctrl/⌘+B, I, E, Shift+X and K act on the cell as in a text block (K: the link picker for selected
  text). Selecting text in a cell shows the **formatting bar** above it (as in a text block): Bold, Italic,
  Strikethrough, Inline code, Link, Copy as Markdown and the More menu's formatting work on the cell; Turn into, Select
  block and Comment are disabled there. Each command is one table edit and its own undo step.
- How: while a cell is edited the editor's formatting commands target it (`PageEditorState.editingCell`, a
  `TableCellText` set by the table); everything else stays the text block's code.
- **Export** (MD / HTML / PDF): cells keep their Markdown in MD (pipes still escaped); HTML and PDF render bold, italic,
  strikethrough, code, links, lists and inline math as in text blocks (math without a rendered image falls back to its
  `$…$` source, as in text blocks). Tests: `PageExportTest.formattedAndMathCellsExport`,
  `PdfLayoutTest.cellsRenderInlineFormattingAndMath`; editing: `TableCellMarkdownUiTest`.
- Known: the edited cell's rendered formulas are placed from the layout of the frame before (the field's layout is taken
  when it draws: read during layout it never settles in the grid's two measures).

## Built (2026-11-20)

Code: `core/…/markdown/TableMarkdown.kt` (`Table`, `TableMarkdown`, `TableCellLists`), `BlockKind.Table` in
`BlockSyntax.kt`; app: `editor/TableBlock.kt`, the table region of `PageEditorState` (`typeInTable`, `replaceTable`,
`leaveTable`, `tableFocusRequest`), wiring in `PageEditor`. Tests: `core/…/markdown/TableMarkdownTest`.

- A table is atomic in the text editor like a database block: it is never the active block; drag-select, right-click
  and long press of the editor leave it alone (it handles its own). ↑/↓ from the blocks around it enter its last /
  first row; ↑ in its first row and ↓ in its last row leave it; Ctrl+Enter leaves it below (a new paragraph if none).
- Backspace at the start of the block below a table does not merge (as code blocks); "Turn into" never offers Table.
- Pasting Markdown keeps consecutive `|` lines in one block, so a pasted table becomes a table block.
- Conflict copies of a table use the label-block form.

Differences from the mockup (**proposed**, for review):

- Column alignment is an **Align ▸** submenu (Left / Centre / Right, current one selected) instead of the three-way
  segment inside the menu: the app's menu component has no segmented row.
- The header row has no row handle (it can't be moved or deleted, and its handle would sit on the block handle);
  its menu is on right-click.
- A click on a cell puts the caret at the end of the cell's text, not at the clicked character.
- Cell lines render like inactive text blocks: page links, inline math rendered over its placeholders (ui-math.md)
  and `{= }` formulas as chips. Ctrl/Cmd+click on a link opens the page (the hand shows while Ctrl/Cmd is held over
  it); a plain click edits the cell, which shows its Markdown like an active block ("Markdown in cells"). Formula
  chips don't open their popover from a cell.
- Not built yet: Shift+F10 on a cell; numbered lists in cells use the written numbers.
