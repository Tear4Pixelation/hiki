# Databases: UI spec

> Status: mockup approved by the user 2026-11-15. **Reference HTML: `Protiki/databases/databases.html`** (a frozen copy of `mockups/databases.html`, which is served on 18733 and may keep changing; the frozen folder also holds `types.html`, `code-field.js`, `code-field.css` and `hiki-lang.js`). Open it in a browser (`databases.html`, `databases.html#grades`, `databases.html#physics`; hash routes work on a fresh load only). Its **Alternatives** panel (bottom right) at its defaults is the approved design. This document is the hiki-side contract; **where it and the HTML disagree, this document wins.** Not built yet. Model: VISION.md §4 ("Databases", "Databases UI prototype decisions", "Computation, reuse and embedding"); backend: [databases.md](databases.md) (written in parallel; same D-numbers as below); code field: [ui-code-field.md](ui-code-field.md); computed properties in the type editor: [ui-types.md](ui-types.md) "Computed properties (2026-11-15)"; on pages: [ui-properties.md](ui-properties.md).

> **Menus and fonts in the mockup are approximations.** Menus: use the app's `HikiMenu` (ui-sidebar.md "Menus"; vibrant, 2 dp group gaps, 16 / 8 dp corners), not the mockup's CSS. Fonts: the app's Inter and its M3 type scale; page titles 32/40 sp SemiBold (ui-sidebar.md "Typography"); code in the app's monospace font. Sizes below are the mockup's CSS px converted 1:1 to dp (text px to sp).

> **Proposed 2026-11-24 (not approved yet):** "View kinds, creating and editing views" below changes the creation flow, the add-view flow, the view menu and the board's columns vs grouping. Reference: `mockups/database-views.html`. Until it is approved, the sections it names as superseded stay in force.

Values marked *(default)* were the mockup's choice and the user didn't object (approved with the mockup). Values marked **proposed** were decided while building the mockup or this spec and were never explicitly confirmed by the user; they are collected in "Proposed (for user review)" at the end. Everything else is a user decision recorded in VISION.md §4.

## ⚠ Backend required

The UI needs these pieces from core / storage / sync (spec: [databases.md](databases.md), which uses the same IDs). Per the parallel-work rule the UI may be built first against `// TEMPORARY` stubs behind a thin seam (`DatabaseBackend`, **proposed** name, like `TypeEditorBackend`); never fake them in UI state that would ship.

| # | What | UI parts that depend on it | Wired (W) or TEMPORARY stub until it lands |
|---|---|---|---|
| D1 | **Database block + view config model** (block content: views, kinds, columns and widths, row mode, options, footer config, height; operations for every change) | everything in the block: view bar, view menu, columns, settings dialog, options, footer config, height handle | **W** (2026-11-15): the config is the block text (`parseDatabaseBlock`, `liveSlots`, `isDatabaseBlockText`, `BlockSyntax.isDatabase`); `/database` writes `newDatabaseBlock`; changes are `Change.DatabaseSet` from `planAddView`, `planDuplicateView`, `planRemoveSlot`, `planSetHeight`, `fieldValue(…)` and, for the dialog's Done, the filter popover and drags, `diffViewConfig(blockId, slotId, opened, edited)`; the editor applies a set to the block text at once (`withField` + `renderDatabaseBlock`); active view: `store.activeSlot` / `setActiveSlot` |
| D2 | **Query model / AST shared by builder and text** (source types, conditions, sort, group; the "this page" binding; which queries the builder can show) | settings Query column, filter button count, quick filter menu and popover, summary line, Edit as text (both directions, text-only lock), "this page" chips, + New's plan | **W**: the builder reads `BuilderQuery.fromAst(analysis.program, registry)` (null: text-only) and writes `BuilderQuery.toCode(registry, hostTypes)`; ops `operatorsFor`, kinds `fieldKind`; Edit as text applies text that checks |
| D3 | **Language core**: tokenizer, parser, checker, evaluator, completion; syntax as data tables; sandboxed (no side effects, bounded work) | every code field (Edit as text, footer Custom…, computed formula in the type editor, inline formulas), read-only highlighted code in popovers, the Functions reference | **W**: the code field calls `hikiLanguage()` (`tokenize`, `analyze` → diagnostics, `resultType` → "Returns" via `typeLabel`, `complete` → the menu) with `LangContext(LangSchema(registry, pageCounts), thisTypes = host page's types, place)`; the app's syntax tables and stub language are gone |
| D4 | **Query engine + per-device type-instance index, reactive results** | table and board rows, group membership, counts, "N incomplete pages hidden", "this page" resolution, live updates when another page changes | **W** (2026-11-15): `DatabaseBackend.observeRows(ViewRequest)` = `engine.observeView` (the dialog's draft while open; `keepVisible` = the block's kept pages), evaluated and converted (`DatabaseResult.of`) on `Dispatchers.Default`; rows, groups (board: proposed 62), `hiddenIncomplete`, `unboundThis`, `warnings`, `boardNeedsSelect` from the engine; cell edits plan from `engine.pageRows`; D8 holders from `engine.catalogue` |
| D5 | **Computed properties on types** (formula, result type, dependencies, caching, cycles, previews on a page) | type editor's Computed kind; fx values in cells, page properties, group headers, embedded chips; the formula popover's value and inputs; preview picker | computed values show "–"; the type editor stores the formula text without checking |
| D6 | **Aggregations** (footer presets, Split by, Custom formula over `rows`, group footers, group header values) | footer and group footers, group header fx chips and stats | **W** (2026-11-15): footers and group footers are the engine's `FooterResult` (`Single` / `Split` / `Custom`); the menu offers `presetsFor`; Custom… starts from `footerExample` and previews through `backend.evaluate` (debounced 150 ms). Group header values (computed fx chips) wait for D5 |
| D7 | **Edits through a database** (cell and instance edits, board drag, + New plan with types / defaults / equality values, not-matching detection) | every editable cell, several instances per cell, board drops (and refusals), + New, "Doesn't match this view" marker | **W** (2026-11-15): cells plan with `planCellEdit(cell, value, registry, engine.pageRows)` (title and tags stay `page.rename` / `planSetTags`); board drops with `planBoardMove` (`Refused(name)` → snackbar "‹name› can’t be empty"); + New: `newPageTypes` (one type: at once; several: the menu) and `engine.planNewInView(request, typeId, presets)` (a board column passes `FieldRef.Property(type, [boardProperty]) to Select(choice)` or `PropertyValue.Empty`), submitted as one operation, the page added to `keepVisible`; the marker: the engine's `RowResult.matches` / `mismatch` |
| D8 | **Property catalogue for a view** (the source types' properties incl. nested instances, computed ones, ambiguity labels) | settings Properties picker, header labels and type labels, every property menu (filter, sort, group, Split by), completion schema | **W**: `propertyCatalogue(sources, registry)` (no holders until D4's index gives them), `columnLabel`, `FieldRef` / `fieldKey` / `parseFieldKey`; new views' columns from `planAddView` / `newView` (`defaultColumns`) |
| D9 | **Embedded property references and inline formulas in block text** (storage format, by page ID + property path) | `[[Page.` → property chip, inline formula chips, their popovers | feature off (no `.` step in the `[[` picker) |
| D10 | **Undo grouping** (settings Done, filter popover, + New with its fills, footer Custom… Done, each one step) | undo behaviour of the dialog and popovers | **W** (2026-11-15): the dialog, the filter popover and the drags (height, column width) keep a draft and submit `diffViewConfig(…) + diffBlockHeight(…)` as one operation when they end (Cancel: nothing); every step is labelled (`recordLocal(…, label)`), and Ctrl+Z / redo show "Undone: ‹label›" / "Redone: ‹label›" from `UndoOutcome.Done.label`. `UndoGrouping.Editing` has no user here (no database field saves while typing; proposed 34) |
| D11 | **Saved views as synced entities + sync conflicts** | link icon in the view button, "Used on N pages", Save as reusable view, Insert saved view, Remove from this page, the settings dialog's saved notice | **W** (2026-11-16, "Wiring of D11" below) |
| D12 | **Formulas surviving renames** (references stored by ID, shown by name) **and breaking changes** (a deleted property → formula error, shown where?) | every place showing code or a computed value | **W**: the type editor's submit runs `schemaRenamesOf(changes, registryBefore)` and adds `planFormulaRewrites(store.loadDatabaseBlocks(), registryBefore, renames).changes` to the same operation (type, property and choice renames); a query with an error shows "Formula error" in the summary and is text-only |

## Anatomy

```
┌ database block (surfaceContainer, 24 dp corners) ─────────────────────────────────────┐
│ ( ▤ By subject ▾ │ ▤ Subjects ) +                         [⏷ 3]  [⚙]  [ + New ▾ ]     │  view bar
│ ◫ Assessment · tags has school · ⇅ grade ↓ · ⧉ by Subject                              │  summary line → settings
│ ┌─────────────────────────────────────────────────────────────────────────────────────┐│
│ │ T Title          ⌄ kind      # grade   # tags                         +             ││  header row (higher container)
│ │ ▣ Maths  3  [fx grade 2.1]  written 2.17 · oral 2.00 · weight 0.5                   ││  group header segment
│ │ ▢ Algebra test   written     1.7      #school #maths                               ││  rows (segmented)
│ │ 10 pages         Count 10    written ⌀ 2.17 / oral ⌀ 2.23                           ││  footer (higher container)
│ └─────────────────────────────────────────────────────────────────────────────────────┘│
│ ⚠ 1 incomplete page hidden (Snow Crash)  Show                                           │  notes
└───────────────────────────────────── ═══ ──────────────────────────────────────────────┘  height handle
```

## The database block

A database is a **block inside a page** (VISION §4). The page text continues below it.

| Part | Value |
|---|---|
| Container | `surfaceContainer`, **24 dp corners**, padding 4 dp top, 8 dp sides and bottom (24 / 8 → rows 16 dp, concentric) |
| Spacing | 20 dp above, 24 dp below |
| Width | the mockup's database spans a wider column (up to 1120 dp) than the text (720 dp). **Proposed:** the block may use the content area's full width up to 1120 dp while text stays at 720 dp; on narrower windows the same width as the text |
| Phones (< 600 dp) | the block bleeds 8 dp into the side margins |
| Inserting a block | **not in the mockup.** **Proposed:** slash menu item "Database" inserts a block with one Table view and opens the settings dialog with the Source section empty (a "+ Type" chip focused); Cancel removes the empty block again |

## View bar

A row of min **52 dp**, 4 dp start padding, 4 dp gaps: the views, `+` (add view), a flexible gap, then the tools.

### Views: connected button group

**Views are an M3 Expressive connected button group** (VISION §4), not tabs.

| Part | Value |
|---|---|
| Group | 2 dp gaps, 6 dp vertical padding; scrolls horizontally without a scrollbar when it overflows |
| Button | **40 dp** high, 16 dp horizontal padding, 8 dp icon → label; 20 dp icon; Label Large (14 sp medium, 0.1 tracking); `surfaceContainerHighest` / `onSurface` |
| Corners | **8 dp** inner; the first button's start and the last button's end **20 dp** |
| Selected | `secondaryContainer` / `onSecondaryContainer`, morphs to **fully round (20 dp)** (fast spatial); a trailing `arrow_drop_down` 18 dp shows only on the selected button (its menu) |
| Hover | 8 % state layer |
| Icon | `table_rows` (table), `view_kanban` (board); a **saved view** shows `dataset_linked` instead *(default: "Linked icon")*, tooltip "Saved view, used on N pages" |
| Click | an unselected button switches to it (and drops the "doesn't match" rows, see below); the **selected** one opens the view menu |
| Add view | 32 dp icon button `add` (20 dp icon), 2 dp after the group: the add-view menu |

**Rename** replaces the button with an inline field: 120 dp wide, Label Large, `surfaceContainerHighest`, 4 dp top corners, 2 dp `primary` indicator, padding 4 / 8 dp. Enter or blur renames (an empty name keeps the old one); Esc cancels. One undo step.

### Add-view menu

| Group | Items |
|---|---|
| 1 | **Table** (`table_rows`, hint "grid of pages") · **Board** (`view_kanban`, hint "cards by a select") |
| 2 (only if saved views exist) | **Insert saved view ▸** (`dataset_linked`): submenu "Saved views", one item per saved view, hint "on N pages", or "already here" (disabled) |

A new view copies the active view's source, conditions and sort; it is named "Table 2" / "Board 2" (count of that kind + 1); its **columns start minimal: Title plus the source types' preview properties** *(default)*; footer: Count on Title only; no Split by / Custom; tables keep the active view's grouping. A board groups by the first select property of the source types; without one: snackbar "A board needs a select property in the source" and nothing is created. Snackbar "Added the view “Table 2”" with Undo. Inserting a saved view: snackbar "Inserted the saved view “Class tests”" with Undo.

### View menu

Opened by clicking the selected view. `HikiMenu`:

| Group | Item | When / effect |
|---|---|---|
| "Saved view" (section label) | **Used on N pages ▸** (`dataset_linked`, hint: the page names) | saved views: a menu "“Class tests” is on" lists the pages; picking one opens that page (the current page disabled, hint "this page") |
| 2 | **Rename view** (`edit`; hint "on every page" for a saved view) | inline field, see above |
| | **Duplicate view** (`content_copy`) / **Duplicate as a page view** for a saved view | a copy after it named "… copy", not saved; switches to it; snackbar "Duplicated as “… copy”" with Undo |
| | **Save as reusable view…** (`bookmark_add`) | not-saved views: the save dialog (see "Saved views") |
| | **Database settings…** (`settings`) | the settings dialog |
| | **Reset height** (`height`, hint "up to ½ screen") | only when the block has a height set |
| 3 | **Delete view** (`delete`, danger) | not-saved views; disabled when it is the block's only view; snackbar "Deleted view “…”" with Undo |
| | **Remove from this page** (`remove_circle_outline`, hint "stays saved") | saved views; disabled when it is the only view; snackbar "Removed “…” from this page. It stays saved." with Undo |

## Toolbar

`tools`: 4 dp gaps, at the end of the view bar.

| Tool | Value |
|---|---|
| **Filter** | 40 dp icon button `filter_list`, tooltip "Filters and sort"; opens the quick filter menu |
| Count badge | on the filter button: top 2 dp, end 0; min 16 × 16 dp, 8 dp corners, 4 dp padding; `primary` / `onPrimary`; 11 sp semibold; **the number of conditions + sorts**; "fx" when the query is text-only; hidden at 0 |
| **Settings** | 40 dp icon button `settings`, tooltip "Database settings": the settings dialog |
| **New** | filled tonal button, 40 dp, 20 dp corners, 12 dp start / 16 dp end padding, `add` 20 dp + "New"; `secondaryContainer`. A table whose source has **more than one type** shows a trailing `arrow_drop_down` and opens a menu (see "+ New") |

### Quick filter menu

`HikiMenu`, aligned to the button's end, min 300 dp wide:

| Group | Content |
|---|---|
| "Filters" | one item per condition: `filter_alt` + its text ("status is not Done"); a trailing ✕ removes it (one undo step); clicking the item opens the **filter popover** for it |
| "Sort" | one item per sort: `arrow_upward` / `arrow_downward`, the property, hint "ascending"/"descending"; clicking flips the direction and keeps the menu open; ✕ removes |
| (none of both) | disabled "No filters or sort" (`filter_list_off`) |
| "Query" (text-only query) | instead of the above: "Edited as text" (`code`, hint "in settings") → settings dialog at Edit as text |
| last | **Add filter** (not for text-only queries) → property menu → adds the condition (first operator of its kind; a date starts at "today") and opens its popover · **All settings…** → the settings dialog, scrolled to Conditions |

### Filter popover

Edits one condition without the dialog.

| Part | Value |
|---|---|
| Surface | `surfaceContainerHigh`, 20 dp corners, level 3, width min(620 dp, window − 32 dp), padding 4 / 8 / 8 dp; anchored under the filter button (or the column header for "Filter by this…"), end-aligned |
| Content | header "Filter" + note "applies right away"; one **condition row** (as in the dialog); footer: "All settings…" (`settings`, small text button), Done |
| Behaviour | applies live; **closing records everything since it opened as one undo step** ("Add filter" includes the add) |

## Summary line

**A one-line summary of the setup under the views; clicking it opens the settings dialog** (VISION §4).

| Part | Value |
|---|---|
| Line | min 32 dp, padding 2 / 12 / 6 dp, Body Small-ish 13 / 18 sp `onSurfaceVariant`, wraps with 4 / 8 dp gaps; 12 dp corners, 4 dp outset on the sides; hover 8 %; focus ring 2 dp `primary` inset; role button, Enter opens |
| Source | per type: its icon 16 dp (`onSurfaceVariant`) + name (`onSurface`, medium) |
| Separators | "·" in `outline` |
| Conditions | "status **is not** Done" (operator in `primary`, medium), joined by "and"; a "this page" value reads "this page’s subjectTag" |
| Sort | `swap_vert` 16 dp + "grade ↓, title ↑" |
| Group | `workspaces` (board: `view_kanban`) + "by Subject" |
| Flags | `segment` "one row per instance"; `warning` "incomplete shown" |
| Text-only query | the source, then the query text in the monospace font, 12 sp, wrapping |

## Notes under the body

Under the table/board, padding 8 / 8 / 0 / 12 dp, 13 sp `onSurfaceVariant`, 18 dp icon:
- `warning` (`error`): "2 incomplete pages hidden (Snow Crash, Tax return)" + small text button **Show** (turns on "Show incomplete pages"; one undo step). Counts pages that match everything except completeness.
- `info` (`onSurfaceVariant`): "This view filters on “this page”, but Inbox has no subjectTag, so nothing matches here."

## Table

**The grid is a segmented list laid out as a grid** (VISION §4).

### Grid and scrolling

| Part | Value |
|---|---|
| Scroller | scrolls both ways inside the block; 16 dp corners; thin overlay scrollbar (`outlineVariant`); overscroll contained; its height is the block's height (see "Height") |
| Width | columns at their stored widths; a trailing fill cell takes the rest; **scrolls horizontally** (VISION §4) |
| Sticky title column | the Title column stays at the start while scrolling horizontally; once scrolled, it casts a 6 dp shadow on its end edge (`rgba(0,0,0,.35)`, spread −6) |
| Scroll position | kept per view while switching views |

### Header row

**The header row sits on a higher container: it is the grid's first segment** (VISION §4; Alternatives "Higher container").

| Part | Value |
|---|---|
| Row | min **40 dp**, sticky at the top, `surfaceContainerHighest`, corners **16 dp top / 4 dp bottom**; 2 dp gap to the first row (the first row's top corners then 4 dp) |
| Header cell | padding 4 / 12 dp; 13 sp medium, 0.1 tracking, `onSurface`; 6 dp gaps; 18 dp kind icon (`title`, `notes`, `tag`, `arrow_drop_down_circle`, `calendar_today`, `sell`); 12 dp corners, hover 8 %; number columns end-aligned |
| Name | ellipsized; a **type label** after it when the name is ambiguous (see below); `fx` marker for computed properties |
| Sort indicator | `arrow_upward` / `arrow_downward` 16 dp `primary` on sorted columns |
| Trailing cell | a 32 dp `add` icon button "Properties shown" → settings dialog at Properties; when only Title is shown, a small text button "+ Add property" instead *(default)* |

**Type labels for ambiguous names:** a property of the same name on two source types, when not shared, is two columns, each labelled with its type (VISION §4: `due [Book]`, `due [Task]`). Label: 20 dp, 6 dp horizontal padding, 6 dp corners, 11 sp medium 0.5 tracking, `onSurfaceVariant` on `surfaceContainerHighest`. On the higher header row this chip has the same colour as the row; **proposed:** use `surfaceContainerHigh` (or a 1 dp `outlineVariant` outline) there so it reads as a chip. In menus the label takes `onTertiaryContainer` 12 %.

### Columns: reorder, resize, hide

| Action | Behaviour |
|---|---|
| **Reorder** | drag a header (not Title) after 6 dp: a ghost of the cell (`surfaceContainerHighest`, level 3, 12 dp corners, 95 % opacity), the source at 35 %, a **3 dp `primary` drop line** (4 dp inset top and bottom) between columns; auto-scrolls within 48 dp of the end edge (and of the start edge beyond the sticky title); Title always stays first. One undo step "Move column …" |
| **Resize** | a 12 dp handle centred on each header cell's end edge: a 4 dp pill (10 dp inset) in `outline`, hidden, 35 % while the header row is hovered, 100 % on its own hover or while dragging; width clamped **72–560 dp** (**proposed**); one undo step |
| **Hide** | header menu "Hide property", or the settings Properties picker |
| Default widths | Title 260 dp, numbers 110 dp, tags 180 dp, everything else 140 dp (**proposed**) |

### Header menu

Click on a header cell (not a drag): `HikiMenu`.

| Group | Items |
|---|---|
| (computed only) | **Show formula** (`function`, hint "read-only") → formula popover for the type's property |
| 1 | **Sort ascending**, **Sort descending** (puts this sort first, replacing an existing sort on the column) · **Filter by this…** (`filter_list`; not on instance-only columns): adds a condition and opens the filter popover under the header |
| "Footer" | the footer presets of the column (see "Footer"), selected = current; picking one also turns the footer on |
| last | **Hide property** (`visibility_off`; not on Title) |

Each action is one undo step.

### Title cell

| Part | Value |
|---|---|
| Cell | sticky, takes the row's surface and start corners; 8 dp start padding, 8 dp gaps |
| Icon | the page's first type's icon, 20 dp, `onSurfaceVariant` |
| Title | the value button (below), medium weight; "Untitled" in `outline` when empty |
| Incomplete | the "!" badge (16 dp, `error` / `onError`, 11 sp semibold) with tooltip "Incomplete: missing author, …" |
| Open | 32 dp icon button `open_in_full` "Open page" at the end, visible on row hover or focus (always on touch); opens the page |

### Rows

| Part | Value |
|---|---|
| Row | min **44 dp**, `surfaceContainerHigh`, **4 dp corners**, 2 dp gaps; hover `onSurface` 6 % over the row colour (fast effects) |
| Segment ends | the first row's top corners and the last row's bottom corners **16 dp**; 4 dp where they meet the header row or the footer |
| Cell | padding 4 / 12 dp, Body Medium 14 / 20 sp |
| Flash | after an edit, a + New, an undo or redo of a row: a 2 dp `primary` inset ring that fades over 1.4 s |

### Values: every cell is editable

**Every cell is editable** (VISION §4), in one-row-per-page mode too. A value is a borderless button filling its cell (min 32 dp, 8 dp horizontal padding, 8 dp corners, hover/focus 8 %), text ellipsized; numbers end-aligned.

| Kind | Display | Editing |
|---|---|---|
| Text, Number, Title | the value | the button becomes a filled field in place: 32 dp, `surfaceContainerHighest`, 4 dp top corners, 2 dp `primary` indicator, caret `primary`, text selected. **Enter or blur commits, Esc reverts.** Numbers accept a comma; a non-number: snackbar "“abc” isn’t a number", reverted. Cleared: *Empty* if the property may be empty, else *missing* (as on pages) |
| Tags | `#a #b` in `onSurfaceVariant` | the same field, space separated, placeholder "tags, space separated"; leading `#` optional, lower-cased |
| Select | the choice + `arrow_drop_down` 20 dp on hover | menu of the choices (as wide as the cell, min 180 dp); a second group "Empty" (`block`) when the property may be empty |
| Date | `21 Nov 2026` | the docked date picker of ui-properties.md ("Set empty" when allowed, Today, Cancel) |
| Computed | `fx` + value, "–" when empty | not editable: opens the **formula popover** |
| Empty | placeholder "Empty" (or "No tags") in `outline`, **visible only on hover/focus** | |
| Missing (required) | `warning` 18 dp + "Missing" in `error` | |

An edit is one undo step, without a snackbar (**proposed**, see "Undo and redo"). The edited row stays even if it stops matching (see "Doesn't match this view").

### Several instances in one cell

In **one row per page**, a cell can hold several instances' values (`review.due`, `shipping.due`, plus the page's own `due`): **each is shown and edited separately** (VISION §4). *(default: "Stacked lines")*:
- one line per value: a label (12 sp medium, 0.3 tracking, `onSurfaceVariant`, min 56 dp): the instance name, or "page" for the page-level value; then the value button;
- each line edits its own instance like a normal cell.

### One row per page vs one row per instance

**Per-view toggle** (settings → Options → Rows: One per page / One per instance; VISION §4). Rows stay visually grouped by page.

One row per instance *(default: "Nested in the page")*:
- the page's row, then its instance rows **inside the page's segment**: the segment is `surfaceContainerHigh` with 4 dp corners and 4 dp bottom padding; instance rows are `surfaceContainerHighest`, min **40 dp**, 2 dp apart, inset 4 dp at the sides, 4 dp corners, the last one 12 dp at the bottom (concentric);
- instance title cell: 20 dp start padding, `subdirectory_arrow_right` 18 dp, the instance name (medium, `onSurface`) and its type label;
- an instance row is hidden when it fails a condition on its own type's properties (**proposed**); the page row stays if the page matches.

In one row per page, a page matches a condition on a multi-valued property when **any** of its values matches (**proposed**).

### Incomplete pages

Hidden by default; **per-view toggle** "Show incomplete pages" (VISION §4). When hidden, the note under the body says how many and offers **Show**. When shown, the summary line says "incomplete shown" and incomplete rows carry the "!" badge.

### "Doesn't match this view"

A page created or edited in this view that no longer matches **stays visible with a marker until you leave the view** (switching views, opening another page; VISION §4). *(default: "Chip")*:

| Part | Value |
|---|---|
| Chip | under the title: 20 dp, padding 0 6 0 4 dp, 6 dp corners, `tertiaryContainer` / `onTertiaryContainer`, 11 sp medium 0.3 tracking, `filter_alt_off` 14 dp + "Doesn’t match this view" |
| Tooltip | the failing conditions ("incomplete, status is not Done") + ". Shown until you leave this view." |
| Board | the same chip under the card's fields (6 dp above, 26 dp start) |

### + New

**Pages land in databases; + New is only a shortcut** (VISION §4).
- **One source type** (or a board): creates the page at once. **Several** (table): a menu "New subpage of “Reading & work”" with "New Book", "New Task", … (type icons), end-aligned, min 240 dp.
- The page is a **subpage of the page holding the block**; it gets the type, the type's defaults, the **values of equality conditions** (`status = Todo` → Todo; a "this page" value resolved on the host; a date "today" → today's date), the other conditioned properties of that type added empty where allowed, and the tags that `tags has …` conditions ask for (**proposed** details beyond VISION's "types and equality values"). A board's per-column New also sets the column's value.
- It does not guarantee a match (`due > today`): it then shows with "Doesn't match this view".
- Table: the row flashes and **its title opens for editing**; the sidebar shows the new page with a 1.2 s `tertiaryContainer` flash. Board: snackbar "Created a Task page in Work" with Undo.
- Creating (with its fills) is **one undo step**; typing the title afterwards is another (D10).

**+ New opens the page** (user decision 2026-11-25: a new page can get lost in the view, e.g. with grouping):
- **Plain click** (table "+ New", board column and lane "+ New"; with several types, the menu's pick): creates the page as above, then **opens it** and shows the snackbar **"Added “Untitled” to ‹view name›"** with the action **Go back**, which opens the page holding the database again (no scroll to the block yet). The snackbar is posted from the shell, so it outlives the block leaving the screen. The table's flash and title edit, and the board's "Created a …" snackbar, belong to the Shift case. The creation stays one undo step on the host page (Ctrl+Z, from the page).
- **Shift+click** creates the page and **stays on the database**: exactly the behaviour above (table flash and title edit; board "Created a Task page in Work" with Undo). The type menu's items don't read Shift (a popup): they always open.
- **The tip:** when the host page shows its database again within 2 minutes of such an opening (Go back, or back navigation), the snackbar **"Tip: Shift+click New to add without opening the page"** follows (no action). Shown at most **3 times per device** (`DatabaseTips`, key `databases.shiftNewTipShown` in the device preferences' storage), so it doesn't nag.

### Empty table

"No pages match this view.": centred, padding 28 / 16 dp, 14 sp `onSurfaceVariant`, on `surfaceContainerHigh` with 16 dp corners, 2 dp below the header row.

### Grouping (tables)

**Grouping** comes from the settings (Sort section → Group) or the text form (`.group(…)`). *(default: group headers as "Segment")*:

| Part | Value |
|---|---|
| Group | its header segment, its rows, its footer (optional); **8 dp between groups** (2 dp before the first) |
| Header segment | min **48 dp**, `surfaceContainerHighest`, corners **16 dp top / 4 dp bottom** (the first group's 4 dp top, under the header row); content sticky at the start, padding 6 / 12 / 6 / 10 dp, 6 / 10 dp gaps, wraps |
| Content | icon 20 dp `onSurfaceVariant` · name (14 / 20 sp **semibold**; a **button that opens the page** when the group is a page: 8 dp corners, 8 % hover) · count (12 sp medium `onSurfaceVariant`) · values (below) |
| Order | a select: its choices' order; text: sorted values; tags: one group per tag (a page can be in several), alphabetical; then **"No value"** / "No tags" / "No subject" (`block` icon) last; empty groups are left out |

**Group headers can show values** (VISION §4, e.g. each Subject's `grade`): when the group is a page, its **computed properties as fx chips**: 28 dp, 8 dp corners, padding 0 10 0 6 dp, `secondaryContainer` / `onSecondaryContainer`, 13 sp, `fx` marker + name + **bold value**; click → formula popover. The mockup adds a stats line for Subject ("written **2.17** · oral **2.00** · weight 0.5", 12 / 16 sp `onSurfaceVariant`); that line is hard-coded for the example. **Proposed:** the header shows the group page's computed preview properties as fx chips, nothing else.

**What a table can group by** (settings menu, min 280 dp): "Don’t group"; "Page": **Tags** (hint "a group per tag"); "Matching page": **Subject** (hint "its subjectTag is in tags"); per source type: its select and text properties (not computed). (The mockup hard-codes this as `group(subject)`; the doc wins.) **Decided 2026-11-15 (VISION §4):** "Matching page" grouping is offered for every type with a **`Tag` property** (new value type): "Subject (whose subjectTag is in tags)". It generates `.group(pages(Subject).filter(s -> s.subjectTag in it.tags()))`; a row matching several subjects appears in each group; rows with no match are left out unless a fallback label is set ("Rows without a match: Leave out / Group as …", generating `?: "No subject"`).

## Footer

**Each footer cell has a menu (click or right-click) with presets, Split by ▸ and Custom…; groups can have their own footers; no extra footer rows** (VISION §4).

| Part | Value |
|---|---|
| Footer | the grid's **last segment, on the higher container** (`surfaceContainerHighest`), min 40 dp, 4 dp corners, the last one **16 dp at the bottom**; sticky at the bottom; 2 dp gap above |
| Footer cell | padding 4 / 12 dp, 12 sp `onSurfaceVariant`, 12 dp corners, hover 8 %; values **13 sp semibold `onSurface`**; numbers end-aligned; focusable, role button |
| Title column | "**10** pages" (Count) |
| Preset | "Average **2.25**", "Sum **2,138**", "Count **4**", "Empty **1**", "Earliest **20 Nov 2026**" |
| None | placeholder "Calculate", visible on hover/focus only |
| Group footers | after each group's rows, `onSurface` 3 % over `surfaceContainerHighest`; the last group's footer joins the table footer (4 dp corners between them) |
| Turned on/off | settings → Options → **Column footer**; **Footer per group** (nested, only while grouped and the footer is on) |

**Presets per kind:** Title: Count, None. Number: Count, Count empty, Sum, Average, Min, Max, None. Date: Count, Count empty, Earliest, Latest, None. Others: Count, Count empty, None. Formats (**proposed**): Average with 2 decimals for properties shown with decimals, else rounded; Sum / Min / Max in the property's format; dates as `20 Nov 2026`; nothing to aggregate: "–". **Narrow columns (proposed, 31):** a footer line never cuts its value: the label before it ("Average", "written ⌀") shortens first with an ellipsis, 4 dp before the value, and a line that is cut shows the whole line as its tooltip.

**Split by ▸ a select** (VISION §4): one labelled line per choice in one cell, plus "no ‹property›" for rows without a value; lines 18 sp line height, aligned like the cell: "written ⌀ **2.17**" / "oral ⌀ **2.23**" (label `onSurfaceVariant`, operator sign in `outline`: Σ ⌀ min max earliest latest empty; none for Count). Choices without rows are left out.

**Custom…:** `fx` marker + the optional label (`onSurfaceVariant`) + the bold result; on an error, `error` 16 dp + "Formula error" in `error`, the message as tooltip.

### Footer cell menu

**Click** opens the menu (a Custom cell's click opens its formula popover instead); **right-click always opens the menu** (VISION §4). `HikiMenu`, min 240 dp:

| Group | Items |
|---|---|
| "Calculate" | the presets of the column's kind; selected = current (none while Custom) |
| 2 | **Split by ▸** (`call_split`, hint: the current split property) — only with a preset other than None and when the source types have a select property: submenu "One line per value of" with each select (hint: its choices "written · oral"), then "Don’t split" |
| 3 | **Custom…** (`function`; "Edit custom…" and selected when the cell is custom) · **Remove custom** (only when custom) |

Picking a preset turns the footer on and replaces a Custom. Every pick is one undo step.

### Custom footer popover

| Part | Value |
|---|---|
| Surface | `surfaceContainerHigh`, 20 dp corners, level 3, width min(520 dp, window − 32 dp), padding 12 / 12 / 8 dp; anchored under the cell |
| Header | "Custom footer · grade" ("title column" for Title) + note "rows = the rows of the table (a group’s rows in its footer)" |
| Label | M3 filled text field "Label", placeholder "e.g. oral ⌀" |
| Formula | the **shared code field**, single-line, label "Formula", `rows` in scope (ui-code-field.md). Starts with an example that works in the view: `rows.where(it.kind == "written").avg(it.grade)` for a number column with a select in the source, else `….count()` (**proposed**) |
| Status | "Returns Number" and the live preview: `fx` **3** "over 10 rows here, and per group in the group footers" |
| Actions | Cancel (text), **Done** (tonal). Done (or Enter in either field) does nothing while the formula is empty or has an error (focuses it); otherwise one undo step |

## Board

**Board (Kanban) groups by one select property of one of the queried types**; columns are its choices plus "No value"; **dragging a card changes the value** (VISION §4).

**"No value" of a required select** (one that may not be empty) shows **only while it has cards** (incomplete pages lacking the value), whatever the board's Empty columns setting; for a select that may be empty it follows Empty columns as the other columns do. The same holds for swimlanes: a "No value" lane appears only with cards (decided by the user on 2026-11-25; databases.md proposal 62).

| Part | Value |
|---|---|
| Scroller | horizontal, 16 dp corners, thin scrollbar |
| Columns | 8 dp apart; **272 dp** wide (240 dp on phones); `surfaceContainerHigh`, **16 dp corners**, 4 dp padding (16 / 4 → cards 12, concentric) |
| Column header | 40 dp, padding 0 8 0 12 dp: the choice (14 sp medium) + count (`onSurfaceVariant`, regular); "No value" in `onSurfaceVariant` |
| Cards | 2 dp apart; `surfaceContainerHighest`, **4 dp corners, 12 dp** at the column's first top and last bottom; padding 10 / 12 dp; hover 8 % |
| Card title | 14 / 20 sp medium, 18 dp page icon, ellipsized, "!" badge when incomplete |
| Card properties | **the view's shown properties except Title and the grouping property** (settings: "Card properties"); 13 / 18 sp, wrapping (2 / 10 dp gaps), 26 dp start inset: name in `onSurfaceVariant` then the value; instance values as `review.due`; missing in `error`; empty values left out (**proposed**) |
| Empty column | "Drop cards here", 13 sp `outline`, padding 10 / 12 dp |
| Per-column New | small text button "+ New" across the column's width, after the cards: a new page with that column's value |
| Height | the block's height applies to each column: its cards scroll inside the column (header and New stay) |
| Click | a card opens its page |

Which pages: those matching the view **that implement the grouping property's type** (a page with the type only as an instance doesn't show). Order: the view's sort.

**Drag** (6 dp threshold): a ghost of the card (level 3, 12 dp corners, rotated 1.5°, 96 % opacity), the source at 35 %; the column under the pointer is tinted `primary` 10 % with a 2 dp `primary` inset outline; auto-scroll within 40 dp of the scroller's edges. Dropping:
- on another column: sets the value (one undo step); snackbar "“Write Q4 report”: status → Done" with Undo; the card stays with "Doesn't match this view" if it no longer matches;
- on **No value** for a property that **may not be empty**: refused, snackbar "status can’t be empty" (**proposed**);
- on its own column: nothing.

## Database settings dialog

**Database setup lives in a "Database settings" dialog** (gear button, the summary line, the view menu, or "All settings…"): source types, conditions, sort/group, shown properties and their order, per-view options, "Edit as text". Not edited inline in the page (VISION §4).

### Layout

| Part | Value |
|---|---|
| Scrim | `scrim` (32 % black; 50 % in dark), 24 dp padding |
| Dialog | width min(**1000 dp**, available), max height window − 48 dp; `surfaceContainerHigh`, **28 dp corners**, level 3; default spatial motion in |
| Head | padding 20 / 24 / 8 dp: "Database settings" (Headline Small 24 / 32 sp); under it (14 / 20 sp `onSurfaceVariant`): the kind icon 18 dp + "View “By subject” on Grades"; for a saved view also, in `primary` medium: `dataset_linked` + "Saved view: changes apply on 2 pages (Physics, Maths)" |
| Body | scrolls; padding 8 / 24 dp |
| Columns | ***two columns** (default)*: Query (1.1 fr) and Properties + Options (1 fr), 16 dp apart; **one column at ≤ 900 dp** |
| Column heads | min 40 dp, padding 4 4 0 8 dp: title 16 / 24 sp semibold ("Query"; "Properties" or "Card properties" for a board; "Options"); Query's head ends with the **Edit as text** switch, Properties' with "N shown" (12 sp `onSurfaceVariant`) |
| Sections | `surfaceContainer`, **20 dp corners**, padding 4 / 8 / 8 dp (20 / 8 → rows 12, concentric), 8 dp apart; section header: min 36 dp, padding 8 / 8 / 4 dp, 12 sp medium 0.5 tracking `onSurfaceVariant`, with an optional note in regular weight |
| Actions | a bar with a 1 dp `outlineVariant` top line, padding 12 / 24 / 20 dp: **Cancel** (text), **Done** (tonal) |
| Phones (≤ 600 dp) | **full screen**: no scrim padding, no corners, full height; head padding 8 / 8 / 4 / 4 dp with a **✕ (Cancel)** icon button before the title; title 22 / 28 sp; body padding 4 / 12 dp |

### Live apply, Done and Cancel

- Every change **applies at once** to the block behind the dialog (the table updates while you edit).
- **Done** records the whole dialog as **one undo step** ("Database settings (By subject)"), only if something changed (VISION §4).
- **Cancel**, ✕, Esc or a click on the scrim **restore** the view and the block height as they were; nothing is recorded.
- While the dialog is open, Ctrl+Z / Ctrl+Shift+Z don't undo; snackbar "Finish or cancel the database settings first" (**proposed**). Text fields keep their own text undo.
- Implementation (**proposed**): the dialog edits a draft of the view config and the block renders from the draft while it is open; Done submits one operation (this needs no D10 support for the dialog).

### Query column

**Source** (note "pages that implement a type, and instances of it embedded in pages"): the source types as input chips (32 dp, 8 dp corners, `secondaryContainer`, 18 dp type icon; ✕ only when there is more than one type) and an outlined assist chip "+ Type" (menu of the other types). Adding a type adds its preview properties as columns; removing one removes its columns, conditions, sorts and grouping (a board falls back to another select, or refuses: snackbar "The board groups by a property of Task").

**Conditions** (note "all must match" from two conditions on). Each condition is a row of a segmented list: min **52 dp**, padding 6 / 4 / 6 / 8 dp, `surfaceContainerHighest`, 4 dp corners (12 dp at the list's ends), 2 dp gaps, wrapping, 8 dp between fields:

| Field | Value |
|---|---|
| Compact filled fields | 40 dp, `surfaceContainerHigh`, 1 dp `onSurfaceVariant` indicator, 4 dp top corners, padding 0 4 0 12 dp, 14 sp; open/focused: 2 dp `primary` indicator |
| Property | 170–230 dp: kind icon + name (+ type label, fx) + `arrow_drop_down`; menu grouped "Page" (Title, Tags) and per source type |
| Operator | min 96 dp; menu with the symbol and its words (below) |
| Value | text / number: a field + a 32 dp `link` button "Use a value of this page"; select: menu of choices ("Choose…"); date: the date picker with **"Today (relative)"** instead of Today ("Pick a date"); tags: menu of the workspace's tags plus the "This page" group ("Choose a tag"); none for "is empty" / "is not empty"; a **"this page" chip** when bound (see below) |
| Remove | 32 dp ✕ "Remove filter" |
| Empty | "No conditions: every page of the source types shows." |
| Add | small text button "+ Add condition" → the property menu; the new condition takes the kind's first operator (a date "today") |

Operators (**proposed** set and words): Text: is, is not, contains, is empty, is not empty. Title: contains, is. Number: is, is not, greater than, less than, at least, at most, empty, not empty. Select: is, is not, empty, not empty. Date: is, after, before, on or after, on or before, empty, not empty. Tags: has, doesn’t have, empty, not empty.

**Sort:** rows with the property field, a small **connected button group** Ascending (`arrow_upward`) / Descending (`arrow_downward`) (40 dp, 20 / 8 dp corners, `surfaceContainerHigh`, selected `secondaryContainer` and fully round), and ✕. "Not sorted." / "+ Add sort". Ties fall back to the title; empty values last.

**Group** (in the Sort section): a table: one row with the grouping field (`workspaces`) and ✕ "Don’t group", or "Not grouped." and "+ Group by". A board: "Columns by" (note "a select property of one queried type") with a field limited to select properties. *(Since 2026-11-24 a board's columns are a kind setting and this part is "Swimlanes"; since 2026-11-25 a grouped table or board has the groups' **Order** as a connected button group in the group row (since 2026-11-25 in the row, before under it): "Order of groups and swimlanes". The sort rows sort the rows, which stay sorted within groups: the code writes that `.sort(…)` before `.group(…)`.)*

### Edit as text

**The filter builder and a text form are two views of the same query** (VISION §4). *(default: a "Switch", not a Builder | Text segmented control.)*

| Part | Value |
|---|---|
| Control | "Edit as text" + an M3 switch (52 × 32 dp) in a 40 dp pill button at the end of the Query head; role switch |
| On | the Query sections are replaced by one section with the **shared code field** (multi-line, 4 lines, label "Query", `this` = the host page; ui-code-field.md), focused |
| Generated text | the builder's query in the language, one call per line, e.g. `pages(Assessment)` / `  .where("school" in it.tags())` / `  .group(pages(Subject).filter(s -> s.subjectTag in it.tags()))` / `  .sort(desc(it.grade))` |
| Status line | 12 / 16 sp, padding 4 / 8 / 0 / 16 dp: `sync` "Same query as the builder: changes apply as you type" · `error` "‹message›. Not applied yet." (`error`) · `lock` "This query can only be edited as text" (`tertiary`, medium) + small text button "Back to the builder’s query" |
| Help line | examples in code chips (`pages(Type)`, `.where(a && b)`, `"school" in it.tags()`, `this.subjectTag in it.tags()`, `it.due > today()`, `it.author == null`, `.group(it.kind)`, `.sort(desc(it.grade))`), "Ctrl+Space for suggestions. With `||`, `!`, `val` or a formula the query can only be edited as text." |
| Text → builder | while the text parses into conditions the builder can show (an `&&` chain of comparisons, `in`, `== null`), it **applies as you type** and the builder shows it when switched off |
| Text-only | **a query the builder can't represent stays text-only and the builder says so** (VISION §4): the switch is locked on (38 %), toggling it gives the snackbar "This query can only be edited as text"; the filter button's badge shows "fx"; the summary line shows the text |
| Broken text | not applied; the view keeps the last working query |

The mockup cannot run text-only queries (it keeps showing the last builder query); the app runs them through D2 / D4.

### Properties column (properties picker)

**Columns are chosen per view** (VISION §4). A database only shows information; the types define it.

| Part | Value |
|---|---|
| Search | 48 dp, fully rounded, `surfaceContainerHighest`, `search` 20 dp, "Search properties"; filters both lists by property or type name |
| "Shown" (note "click to hide · drag to reorder") | a segmented list: **Title** first, pinned (`lock`, `title`, note "always first" / "card title"); then each shown property: `drag_indicator`, kind icon, name + type label + `fx`, and a `visibility` eye in `primary`. Rows 44 dp, padding 4 / 8 dp, 10 dp gaps, hover 6 %. **Click hides**; **drag reorders the columns** (6 dp threshold, ghost at level 3 with 12 dp corners, 3 dp `primary` drop line) |
| "Hidden" (note "click to show") | **grouped by type**: a "Page" group (Tags) then one per source type: header (min 40 dp, 13 sp semibold: type icon 18 dp, name, "1 of 4 shown" in `onSurfaceVariant`, and small text buttons **Hide all** / **Show all**); rows: kind icon, name, `fx`, `visibility_off`. **Click shows** (appended at the end) |
| Nested instances | properties of named instances (`review.due`) under their type, 20 dp in, `subdirectory_arrow_right` 18 dp, note "only “review”" |
| Empty states | "All shown"; "No shown property matches."; "No hidden property matches." |

**New views start with Title plus the source types' preview properties** *(default)*; adding a source type adds its preview properties.

### Options column

A segmented list (rows 44 dp):

| Row | Control |
|---|---|
| Rows (`segment`; tables) | connected group **One per page** / **One per instance** |
| Show incomplete pages (`warning`) | switch |
| Column footer (`functions`; tables) | switch |
| Footer per group (nested, 20 dp in; tables, while grouped and the footer is on) | switch, note "each group’s rows" |
| Height (`height`, note "this block, every view") | connected group **Up to ½ screen** / **Fixed · 480 px** / **All rows** (wraps) |

## "This page" in conditions

**Filters can be relative to the page holding the block** (VISION §4), so one view works on every Subject page.

- Bound from a text or number condition's `link` button, or the tags value menu's group "This page (Physics here)": the host page's title and its properties of a matching kind, each with its current value as hint (computed ones with `fx`). **Proposed:** select and date conditions can't bind (the mockup offers it for text, number and tags only).
- The bound value is a chip: 32 dp, 8 dp corners, padding 0 4 0 8 dp, `secondaryContainer`: the host page's icon 18 dp, "This page · subjectTag", then "= physics" (80 % opacity) or "not on this page" in `error`, and ✕ "Use a fixed value instead".
- When the host page has no such value, nothing matches; the note under the body says so.
- In text: `this.subjectTag in it.tags()`.

## Saved views

**Saved views are shared, named definitions; a block shows a saved view with "this page" bound to its host page; change it once and every page using it updates** (VISION §4).

| Part | Value |
|---|---|
| Save | view menu "Save as reusable view…": dialog (Headline Small) "Save as reusable view", body "Other pages can insert it from **+** next to their tabs. It stays one shared definition: changing its properties, conditions or sort on any page changes it everywhere. Conditions on **this page** follow the page each block is on.", a filled field "Name" (selected), Cancel / **Save** (tonal; Enter saves; empty name refused). Snackbar "Saved “Class tests”. Other pages can insert it from +" with Undo |
| In the view bar | the `dataset_linked` icon *(default)* |
| Insert | add-view menu "Insert saved view ▸" |
| Editing | rename, settings, columns, footer and height changes edit the shared definition (the dialog says so); **height is per block** (**proposed**: the mockup stores it on the block) |
| Leave | "Remove from this page" (stays saved); "Duplicate as a page view" makes an unlinked copy |
| Type templates | a type template can contain a saved view (VISION §4); no UI in the mockup (later, with templates) |

**Managing saved views (decided 2026-11-15; not in the mockup):** no sidebar entry (rarely needed). The add-view menu ends with **"Manage saved views…"**, also in a saved view's own menu. It opens a dialog listing every saved view (name, icon, "Used on N pages") with rename, **Delete everywhere** (confirmation dialog naming the affected pages; blocks keep a placeholder with Restore / Remove, D11) and open a page using it. Ctrl+K search finds saved views by name.

## Height

**A database block's rows are limited to half the screen height by default and scroll inside the block (header row and footer stay put); a drag handle at the bottom changes the height (stored per block, undoable)** (VISION §4).

| Part | Value |
|---|---|
| Modes | **Up to ½ screen** (fit the content, at most 50 % of the window height; default) · **Fixed** (a stored height in dp) · **All rows** (never scrolls inside) |
| Sticky | the header row (top) and the footer (bottom) stay while the rows scroll; board: each column's cards scroll inside the column |
| Handle | centred on the block's bottom edge, overlapping it by 10 dp: a 72 × 20 dp hit area, a 32 × 4 dp pill (`onSurfaceVariant` 40 %; 40 dp wide and 80 % on hover or while dragging, fast spatial); visible while the block is hovered or focused, always on touch; role separator; tooltip "Drag to change the height · double-click to reset" |
| Drag | after 3 dp; sets Fixed, clamped 120–2400 dp (**proposed**); one undo step "Resize database" |
| Reset | double-click, Enter on the focused handle, or view menu "Reset height": back to ½ screen; snackbar "Height reset: up to half the screen" |
| Keys | ↑ / ↓ on the focused handle: −40 / +40 dp (**proposed**), one undo step each |

## Computed values and the formula popover

**Computed properties live on types and are read-only** (VISION §4; type editor: ui-types.md "Computed properties"). Wherever a computed value shows (cells, page properties, group headers, embedded chips), it carries the **`fx` marker** and opens the formula popover instead of an editor.

| Part | Value |
|---|---|
| `fx` marker | 16 dp high, 4 dp horizontal padding, 4 dp corners, `primary` 14 % over transparent, text `primary`, monospace 10 sp bold "fx" |

**Formula popover** (one component, also used for inline formulas and on pages):

| Part | Value |
|---|---|
| Surface | `surfaceContainerHigh`, 20 dp corners, level 3, width min(460 dp, window − 32 dp), padding 14 / 16 / 8 dp; anchored under what was clicked; role dialog |
| Head | the page's icon 20 dp + "Physics · grade `fx`" (14 / 20 sp semibold) |
| Sub | 12 / 16 sp `onSurfaceVariant`, 28 dp start: "Computed by the Subject type, read-only. Defined once on the type, so every Subject page has it." (inline formula: "Part of this page’s text. The result updates live.") |
| Code | read-only, highlighted by the code field's highlighter (ui-code-field.md); `surfaceContainerHighest`, 12 dp corners, padding 10 / 12 dp, monospace 12.5 / 19 sp, scrolls |
| Inputs (**proposed**) | a segmented list (36 dp rows, 12 / 4 dp corners) of the formula's named values on this page: the name in monospace 12 sp (min 120 dp) and what it is ("**2.17** average of 3 written"). The mockup hard-codes these for Subject.grade; needs D5 to report each `val`'s value |
| Result | "Value **2.33** shown as 2.3" (13 / 18 sp; the value 16 sp semibold) |
| Actions | **Edit in type Subject** (`edit_note`) → the type editor at that property; **Open Physics** (`open_in_new`) when the page isn't the current one; **Close** |

Header menu "Show formula" uses the same popover without a page (title "Subject · grade", no result).

## Properties and formulas in page text

**Embedding in page text** (VISION §4).

### Property chips

An embedded property shows the **live value** of another page's property (not a link to it). **Decided 2026-11-15:** it is inserted with **`/link-property`** (page → property → optional label) and stored as a plain-text inline formula, `{= "Physics grade: " + page("<pageId>").getProperty("<propertyId>") }`: page and property by id, so renames never break it (D9). The chip shows the label (if any) and the value.

`/link-property` (or, **proposed**, `[[Physics` then `.` in the link picker), pick `grade` → a **live inline chip** "Physics · grade 2.3". It references the page by ID (renames don't break it; D9). *(default: "Outlined chip")*:

| Part | Value |
|---|---|
| Chip | 28 dp, aligned to the text line, 8 dp corners, 1 dp `outlineVariant`, padding 0 10 0 6 dp, 4 dp gaps, Body Medium: the page's icon 18 dp in `primary`, the page title (medium), "·" (`outline`), the property name (`onSurfaceVariant`), `fx` when computed, the value (semibold; "–" when empty); hover 8 % |
| Click | a stored value: **edits it on the source page** in place (a 110 dp inline field / menu / date picker as in cells; one undo step); a computed value: the formula popover with "Open Physics" (VISION: computed values open the page) |
| Autocomplete | `[[` + text lists pages (`HikiMenu` section "Link to a page, then . for a property", hint: the page's types); picking writes `[[Physics.`; after `.`: section "Physics · embed a property" with each property of the page's types (kind icon, name, `fx`, hint: its current value or "empty"), filtered by what follows the dot; picking replaces `[[Physics.gr` with the chip. ↑ / ↓, Enter or Tab |

**Proposed:** this is the app's existing `[[` link picker; typing `.` right after a page it resolves switches it to property mode (the mockup's demo input only lists pages with types).

### Inline formulas

An inline formula in the same language, e.g. `{= pages(Subject).where("school" in it.tags()).avg(it.grade) }` (VISION §4). Shown as a chip like the property chip with only `fx` + the bold value; click → the formula popover ("Inline formula `fx`", sub "Part of this page’s text. The result updates live.", the code, "Value **2.25** average grade of 2 subjects (Maths, Physics)").

**Not in the mockup (decided 2026-11-15; details proposed):** typing `{=` starts the formula: the single-line code field opens inline (`this` = the page holding the text; ui-code-field.md "Where it is used"); Enter / Ctrl+Enter or leaving the field stores it and shows the chip; the popover gets an "Edit formula" action; Backspace before a chip deletes it as one unit.

## Undo and redo

**Undo/redo covers everything in a database**: cell edits, board drags, new pages, column changes, view changes, and the settings dialog's Done as one step (VISION §4). Ctrl/Cmd+Z undoes; Ctrl/Cmd+Shift+Z and Ctrl+Y redo. Text fields and cell editors keep their own text undo while focused.

| One undo step | Snackbar with Undo |
|---|---|
| a cell / instance / title / tags edit; a page property edit | no (**proposed**) |
| board drag | "“…”: status → Done" |
| + New (with its fills) | board with Shift+click: "Created a Task page in Work" with Undo; plain click: "Added “Untitled” to ‹view›" with Go back (see "+ New opens the page") |
| column move, resize, hide; header-menu sort / filter / footer preset | no |
| quick filter menu: remove a condition, flip or remove a sort | no |
| filter popover (from open to close) | no |
| footer menu picks; Custom… Done | no |
| "Show" incomplete pages | no |
| block height (drag, keys, reset) | reset only: "Height reset: up to half the screen" (no Undo) |
| settings dialog Done | no |
| view add / duplicate / delete / remove from page / insert saved / save as reusable | yes, each |
| view rename | no |

**Proposed:**
- Ctrl+Z shows "Undone: Edit grade" with **Redo**; redo shows "Redone: …" with **Undo** (labels from the step).
- An undo or redo flashes the affected row; a plain change keeps the views the user is looking at, while undoing a view add/remove brings the active view back too.
- A snackbar's Undo only acts while its change is still the newest step, else "Newer changes came after this one: use Ctrl+Z" (as ui-types.md / ui-properties.md).
- The mockup's undo/redo buttons in the breadcrumb line are mockup-only.

## Keyboard and Esc

| Where | Keys |
|---|---|
| Anywhere (outside text fields) | Ctrl/Cmd+Z undo; Ctrl/Cmd+Shift+Z, Ctrl+Y redo |
| Summary line | Enter opens the settings |
| Cell editor | Enter commits; Esc reverts; blur commits |
| Height handle | ↑ / ↓ resize; Enter resets |
| Menus | `HikiMenu` keys (↑ / ↓, Enter, Esc) |
| Code fields | ui-code-field.md "Keys" |
| `[[` autocomplete | ↑ / ↓, Enter or Tab picks |

**Esc closes one thing at a time, topmost first:** the code field's suggestions → a submenu → a menu → a popover (filter, custom footer, formula) → the settings dialog (= Cancel). A cell editor's Esc only reverts it. **Inconsistency in the mockup:** Esc in a code field with no suggestions open leaves the field *and* closes the popover or dialog around it (it is not stopped), so one Esc in Edit as text cancels the whole settings dialog. **Proposed:** in the settings dialog the first Esc leaves the field and a second one cancels; in the footer popover one Esc may close it (nothing is lost but the draft).

**Not keyboard-reachable in the mockup (proposed fixes):** header cells (make them focusable; Enter / Space / Shift+F10 open the header menu; Ctrl+← / → move a focused column, Ctrl+Shift+← / → resize by 8 dp); footer cells are focusable but Enter does nothing (Enter / Space open the menu or the custom popover, Shift+F10 the menu); board cards (Enter opens; moving a card by keyboard: a "Move to ▸" item in a card menu opened with Shift+F10).

## Narrow windows and touch

- ≤ 900 dp: the view bar wraps; the tools move to the end of their own line; the settings dialog has one column.
- ≤ 600 dp: the block bleeds 8 dp; the views take a full line; board columns 240 dp; the settings dialog is full screen with ✕.
- Touch (no hover): the open-page button, the height handle and other hover-only controls are always visible; footer "Calculate" and "Empty" placeholders show on focus.

## Not chosen (still switchable in the mockup)

- Views as M3 primary **tabs** (Alternatives "Tabs").
- A **plain** header row (not on the higher container).
- Settings dialog in **one column** on wide windows.
- Edit as text as a **Builder | Text** segmented control.
- Group headers as a **label above** the group's segment.
- Saved view marked with the **kind icon + a link badge**.
- Property chips in text as a **tonal chip** or **inline text**.
- One row per instance as **separate grouped segments** (8 dp between pages).
- Several values in a cell as **inline chips**.
- "Doesn't match" as a **tinted row with the reason** (`tertiaryContainer` 55 %).
- Removed earlier (commit 105b0ce): extra footer rows with conditions, and a footer alternative without Split by.

## Proposed (for user review)

Collected from above; none of these were explicitly confirmed by the user.

1. **Query text syntax** generated and read by Edit as text: sort as `.sort(desc(it.grade), it.title())` with `asc(…)` / `desc(…)` wrappers; grouping as `.group(it.kind)` / `.group(pages(Subject).filter(s -> s.subjectTag in it.tags()))` (decided); one call per line.
2. **Ambiguous names in code:** `it.Book.due` (type between `it` and the property); a bare ambiguous name is an error naming both types.
3. **Contains for text:** `"x" in it.title()` (`in` on text means "contains"); `has` on tags is `"x" in it.tags()`, `doesn’t have` is `!in`.
4. ~~Group by a matching page~~ decided 2026-11-15, see "What a table can group by".
5. **Undo snackbars:** none for cell edits, column, filter, footer and settings changes; yes for view-level changes, board drags and board + New; "Undone: … / Redo" snackbars on Ctrl+Z.
6. Undo/redo blocked while the settings dialog is open (snackbar).
7. Settings dialog as a draft rendered live, submitted as one operation on Done.
8. Group header values: the group page's computed preview properties as fx chips (the mockup's written/oral stats line is example-specific).
9. Formula popover "inputs" (the values of the formula's `val`s on this page).
10. Operator sets and words per kind; new conditions start with the first operator, dates at "today".
11. "This page" binding only for text, number and tags conditions.
12. + New fills beyond equality values: other conditioned properties added empty, tags from `tags has` conditions.
13. Instance rows hidden when they fail a condition on their own type; a page matches a multi-valued condition when any value matches.
14. Board: dropping on "No value" refused for required properties; cards leave out empty values.
15. Footer number formats (Average 2 decimals, "–" for nothing); the Custom footer's starting example.
16. Column widths: defaults 260 / 140 / 110 / 180 dp, bounds 72–560 dp. Height bounds 120–2400 dp, keys ±40 dp.
17. Block width up to 1120 dp (wider than text).
18. Height per block also for saved views.
19. Type label chip on the header row in `surfaceContainerHigh` (the mockup's is invisible there).
20. `[[` picker's property mode in the existing link picker; inline formula creation with `{=`.
21. Inserting a database block from the slash menu.
22. Esc in a code field inside the settings dialog: two steps.
23. Keyboard access for header cells, footer cells and board cards.
24. Deleting / listing saved views.

## Implementation notes

Built 2026-11-15 in `app/…/databases/` (block, table, board, settings dialog, popovers, saved-view dialogs) and `app/…/code/` (the code field), behind `DatabaseBackend` with the TEMPORARY stubs of databases.md §14. Decisions taken while building, all **proposed**:

1. **Block text of a new block** is ```` ```hiki-database ```` + `{}` + closing fence (D1's canonical empty config); the view config lives in the backend's in-memory map until D1's codec reads and writes it in the block. After a restart a block shows one empty Table view again.
2. **`/database` on a non-empty line** keeps the line's text and inserts the database block after it; on an empty line the line becomes the block and an empty paragraph follows for the caret. Both are one undo step.
3. **"+ Type" is focused, not opened**, in a new block's dialog (the spec says focused); Cancel of that first dialog removes the block (one more undo step, not merged with the insertion).
4. **The database block is atomic** in the editor before D1's `BlockKind.Database`: activating it (click, ↑/↓ into it) leaves the text editing instead of showing its fence; ↑/↓ therefore stop at it.
5. **Edit as text with the stub language**: text edits are kept in the field but not applied; the status line says "Text edits apply once the language core is in. Not applied yet." (until D2/D3).
6. **The code field's Esc** is consumed by the field (leave the field; a second Esc closes the dialog or popover around it), as proposed in "Keyboard and Esc".
7. **Code shows no ligatures** (JetBrains Mono's `==` and `>=` stay two characters) in the field, the read-only highlight, the summary and the help chips.
8. **The stub language offers table-driven suggestions** (functions, methods, keywords, types inside `pages(`, context variables) so the menu is usable before D3; databases.md §14 says "no completion" for the stub.
9. **Condition row widths** follow the mockup's flex bases (property 170 dp growing to 230, operator 96, value 140) and wrap below that.
10. **Checkbox cells** show a checkbox and toggle on click (not in the spec's cell table).
11. **List cells** show their elements joined with ", " and aren't editable in the table yet.
12. **The summary line of a block without sources** reads "No source yet: choose the types to show"; its empty table "Choose the source types in the settings."
13. **Ctrl+Z after a configuration change** (views, columns, settings Done, height) does nothing yet: config changes aren't operations until D1 / D10. Snackbar Undo works for view add / duplicate / delete / remove / insert / save (restores the previous in-memory config while it is still the newest).
14. **"Doesn't match this view"** can't happen with the stub (conditions are ignored, D4), so the marker isn't drawn yet.

### Wiring of D1, D2, D3, D8, D12 (2026-11-15)

Notes 1, 4, 5, 8 and 13 above are superseded: the block text is D1's config; the database block is atomic by
`BlockSyntax.isDatabase` and ↑/↓ **skip over it** (as over a divider) to the next text block; Edit as text applies
as you type; suggestions come from D3; config changes are operations, so Ctrl+Z undoes them (each one step until
D10; the snackbars' Undo undoes the operation while it is the newest step). Decisions taken, all **proposed**:

15. **Title's width** is stored as the `title` entry of `ViewConfig.columns` (its position unused); D1 keeps Title
    implicit and had no field for its width.
16. **Conditions without a value** (a new "kind is …") stay in the builder only, after the query's conditions, until
    they have one: written as code, `== null` would read back as "is empty". A new text condition starts as `""`, a
    date one as `today()`; a number applies once the typed text reads as a number. Closing the filter popover drops a
    condition still without a value.
17. **Add view** copies the active view with `planAddView` (query, columns, footer; named by `defaultViewName`, so
    "Board", then "Board 2"); a board over a query without a group gets the first select of its sources in the same
    operation. A saved active view is copied as a local one.
18. **"Update Hiki"**: a config the strict parser rejects shows the block's container with an `info` icon, "Made with
    a newer version of Hiki" and "Update Hiki to see and change this database."; nothing is editable. A query of a
    newer language version (`StoredCode.v`) shows as text-only with the error "This query was written by a newer
    Hiki: update Hiki to read it".
19. **A config without a live view** (`{}`, e.g. written by the stubbed UI) shows one empty Table view; its first
    change writes that view as a whole slot.
20. **Warnings** of the language (D2.3 "This page has no …") show under the code field in the status colour with a
    `warning` icon, without the red indicator.
21. **"Back to the builder’s query"** (text-only status) restores the query the dialog opened with, when the builder
    could show it; it isn't offered otherwise.
22. **The rename rewrite** waits for `loadDatabaseBlocks()` before submitting, so a rename with formulas to rewrite
    is submitted asynchronously (still one operation); the open page editor shows the rewritten text after its next
    reload from the store (a rebase or undo; a local commit doesn't reload).

Remaining stubs (phase B): D4 rows (`findInstances`, conditions and sorts ignored, the stub doesn't group by
matching pages), D5 computed values ("–"), D6 footer values (Count only), D7.1 "+ New" (equality values only for
written literals), D9 embeds (title and name), D10 grouping (the drafts above), D11 saved views (in memory; a block's
saved slot is real and shows the deleted-view placeholder after a restart).

### Wiring of D4 and D6 (2026-11-15)

The D4 rows stub and the D6 footer stub are gone (note 14 is superseded: the marker is drawn). The block observes
`engine.observeView(ViewRequest(blockId, host, view, keepVisible))` through `DatabaseBackend.observeRows`; the
engine (`DatabaseEngine`) is **one per session** (`startDatabaseEngine` in `HikiSession`, closed with it), runs on
`Dispatchers.Default`, gets the device's local date (`localToday().iso`) and is refreshed at each local midnight
(`millisUntilLocalMidnight`, plus its own minute check); `followRenames = true` runs the D12.3 follow-ups after
rebases. Decisions taken, all **proposed**:

23. **The result is converted for the screens** (`DatabaseResult`, `RowGroup`, `DatabaseRow`, `CellItem`) off the
    main thread: cells keep `PropertyValue` at their slot (`CellValue.ref`), so the editors and the planners are
    unchanged. A number shows as the engine reads it (`2.0` → "2"): the index keeps numbers as doubles.
24. **Cell edits plan from the stored rows** (`engine.pageRows`, D4.7 proposed 58), one edit after another (each waits
    for the previous one's commit), on the block's composition scope. The row no longer carries the page's rows.
25. **Kept rows** (D7.2): every page edited or created through the view (cell, title, tags, board drop, + New) joins
    `keepVisible`; switching views (or leaving the page) drops them all. A kept row that no longer matches shows the
    chip under its title (cards: under the fields) with the tooltip "Doesn’t match: ‹reasons›. Shown until you leave
    this view."; a failing condition reads as the builder's summary when it has one, else as written. Kept rows are
    left out of the Title count and the presets (the engine's footer counts matching rows only).
26. **The settings dialog's draft is the request** while it is open: the table and board preview every change; the
    previous result stays shown until the next one arrives (no loading flash).
27. **Footer formats**: counts whole; Average with 2 decimals when the column shows a decimal value, else rounded;
    Sum / Min / Max up to 2 decimals; dates "20 Nov 2026"; nothing: "–". Title without a configured cell shows
    "‹n› pages". A Custom error shows `error` + "Formula error" with the message as tooltip.
28. **Notes under the body**: the hidden-incomplete note names `hiddenIncomplete`; `unboundThis` gives "This view
    filters on “this page”, but ‹host› has no ‹names›, so nothing matches here."; other query warnings show as info
    notes. An empty body says the query's error when the status is `QueryError` / `Failed`.
29. **Summary line and filter count (G25)** stay built in the app from `BuilderQuery` (no core helper exists).

Remaining stubs: D5 computed values ("–"), D7.1 "+ New" and D7 planners (`planNewInView`, `planCellEdit`,
`planBoardMove` not wired yet), D9 embeds, D10 grouping, D11 saved views. (D7 and D10: wired, see below.)

### Wiring of D7 and D10 (2026-11-15)

The + New stub (`planNewPage`), the app's own cell planning and the board's own empty check are gone. "+ New" asks
`newPageTypes` (`DatabaseResult.newTypes`) whether to create at once or show the menu, and plans with
`engine.planNewInView` on the shown request (the settings draft while open) — a board column passes its value as a
preset; the plan is one operation ("New ‹Type›"; undo deletes the page) and the page joins `keepVisible`. Cells plan
with `planCellEdit` over the engine's `CellValue` (`CellItem.cell`), board drops with `planBoardMove`. Drafts end with
`diffViewConfig + diffBlockHeight` as one operation. Steps are labelled for the undo snackbars (ui "Undo and redo",
D10.1 proposed 67): the editor's submit passes the label to `recordLocal`, `HistoryOutcome.Applied.label` carries
`UndoOutcome.Done.label` back, and the shell shows "Undone: ‹label›" with Redo / "Redone: ‹label›" with Undo
(`labelledHistorySnackbar`). Decisions taken, all **proposed**:

30. **Numbers show as entered** ("2.0", like the page's properties): the backend reads the stored text of the numbers
    a result shows (`engine.pageRows`) and uses it when it reads as the same number; otherwise the index's value.
    Supersedes note 23's "`2.0` → 2".
31. **Footers in narrow columns**: the value is never cut; the label shortens first (ellipsis), 4 dp before the
    value; a cut line shows the whole line as tooltip. Dates keep `20 Nov 2026`. A line is one text for screen readers
    ("Average 2.25").
32. **Step labels**: a cell "Edit ‹property›", title "Rename “…”", tags "Edit tags", board drag "Move “‹title›” to
    ‹choice›", + New "New ‹Type›", settings Done "Database settings (‹view›)", filter popover "Filter", column
    "Move column ‹name›" / "Resize column ‹name›", height "Resize database", views "Add view “…”" / "Duplicate view “…”" /
    "Delete view “…”" / "Rename view". Other config edits (footer picks, sorts, hiding a column) have no label yet, so
    their undo shows no snackbar. Only Ctrl+Z / Ctrl+Shift+Z and the undo buttons show "Undone: …"; a snackbar's own
    Undo doesn't.
33. **Kept rows only on a write**: a page joins `keepVisible` when an edit through the view writes something (a
    refused drop or an unchanged value doesn't keep it); + New keeps its page before submitting.
34. **`UndoGrouping.Editing` is unused here**: the Custom… footer saves on Done; the type editor's computed formula
    waits for D5 (`property.setFormula`).

Remaining stubs: D5 computed values ("–"), D9 embeds, D11 saved views (in memory; `ViewTarget.Saved` diffs wait for
D11).

### Wiring of D11 (2026-11-16)

The in-memory saved views are gone. A block resolves its saved slots from the store (`loadSavedViews(ids)`,
`savedViewState`) and edits through core's planners, each **one operation and one undo step on the host page**:
"Save as reusable view…" `planSaveAsReusableView`; "Insert saved view ▸" `planInsertSavedView` ("already here":
`isSavedViewInBlock`); settings Done, live edits (columns, footer, filter popover) `diffViewConfig(…, ViewTarget.Saved)`
in the same operation as the block's own fields; "Rename view" ("on every page") `planRenameSavedView`; "Delete
everywhere" `planDeleteSavedView`; Restore `planRestoreSavedView`; "Remove from this page" `planRemoveSlot`;
"Duplicate as a page view" `planDuplicateView(…, savedView = view)`. Usage ("Used on N pages", the Insert submenu,
the settings notice, the manage dialog) comes from `loadSavedViews(includeDeleted = true)`; the delete confirmation
names the pages from `savedViewUsage(id)`. Renames' formula rewrites (`planSavedViewFormulaRewrites`) belong to the
rename hook (type editor), not here. Decisions, all **proposed**:

35. **Saved-view changes show at once**: the block keeps what it submitted until the commit is read back (the
    editor applies `database.set` to the block text at once; saved views are their own rows).
36. **When usage is read**: once per block with saved slots, after every saved-view write or rebase, and each time
    the view menu, add-view menu, settings dialog or manage dialog opens (one D11.3 scan each); not on every block
    edit, so a tab's tooltip may lag until a menu opens.
37. **Placeholders** replace the table in the block (the summary line and notes hide): `Deleted` "Saved view “…” was
    deleted" / "It was deleted everywhere. Restore it, or remove it from this page." with a text **Remove from this
    page** and a tonal **Restore**; `Unreadable` "… was made with a newer version of Hiki" / "Update Hiki to see and
    change it." with Remove; `Missing` "This saved view isn’t available" / "It may come from another workspace, or it
    hasn’t synced to this device yet." with Remove. Icon `dataset_linked` (`info` when unreadable), on
    `surfaceContainerLow`, 16 dp corners. Before the rows are first read a saved slot shows nothing (no flash). The
    view menu of a placeholder slot offers only Remove and Manage.
38. **The manage dialog** lists deleted saved views too (greyed, "Deleted: blocks show a placeholder", Restore);
    one written by a newer Hiki shows "Made with a newer Hiki" and can't be renamed; a board shows `view_kanban`.
39. **A type description page using a saved view** is listed in "“…” is on" menus but disabled with "type
    description" (opening the type editor from a block needs a host hook in the editor; D11.6 proposal 70).
40. **Ctrl+K** (not in ui-search.md): All with a query lists up to 3 saved views (`searchSavedViews`) in a "Saved views"
    section under Types, drawn like a type row (`dataset_linked` / `view_kanban`, the name, "Saved view · on N pages");
    choosing one opens the first page using it (by title). Saved views on no openable page are left out; not in the
    narrowed scopes.
41. **Tag columns** (G30) show `#tag`, use the `sell` icon, and open the tag picker (ui-properties.md "Tag values")
    instead of a text field.

Remaining stubs: D5 computed values ("–"), D9 embeds.

## View kinds, creating and editing views (approved 2026-11-24)

> **Status: approved 2026-11-24** with the decisions in "Decisions for the user" (V1–V11, column "Decided"): every
> recommendation taken, plus a **Card properties** chip for boards (V10) and an **all-at-once, server-side migration**
> of existing boards instead of the lazy one (V11, § Migration). Roadmap items "Database creation and editing UI" and "UI for creating database
> views" (Medium). Reference: **`mockups/database-views.html`** (its Alternatives panel at the left-hand choices is
> the proposal; scenario buttons 1–6 jump to each flow). Related, built by other agents and not specified here:
> "Better select type" (`mockups/select-choices.html`: choice colours and icons, board column titles as select-coloured
> chips) and "Board view UI" (All rows for boards, scrollbar, header centring). Swimlanes below reuse their column
> header and scrollbar unchanged.

The user's brief (2026-11-24), in short: creating a database shouldn't force a new view when a pre-made one exists;
building a board through the Group section is wrong; a **tertiary dropdown at the very top of the editor** chooses the
kind of view or a pre-made one, the same choices as adding a view; editing a view offers **copying the query of
another view** of this database, reusable or not, because views are different queries by default and showing the same
data several ways is the second use; the menu says **"Edit view"**, because there is no "database" to edit, only the
view; **a new view always opens the visual editor**; the dropdown's row also holds the kind's own settings (at least
for boards), and **grouping is separate from the kind**, so a board can have sub-groups (priorities within a status
column board).

**Supersedes (once approved):** "Inserting a block" (§ The database block), the add-view menu's "creates at once"
and the copy rule of "Add-view menu", the view menu's "Database settings…", the toolbar tooltip "Database settings",
the dialog title "Database settings", the board half of "Group" (§ Query column) and "Board columns come from the
query's group key" (databases.md D1.2), the Options column rows Rows / Column footer / Footer per group (they move
into the view row).

### The view editor

The settings dialog becomes **the view editor**. Same layout, actions and live-apply rules as "Database settings
dialog", with these changes:

| Part | Value |
|---|---|
| Title | **"Edit view"** (an existing view), **"New view"** (from `+`), **"New database"** (from `/database`) |
| Sub line | kind icon (`dataset_linked` for a saved view) + "View" + the **name as an inline field** (Label-weight text, 4 dp top corners; hover: 8 % layer and a 1 dp `onSurfaceVariant` underline; focus: `surfaceContainerHighest`, 2 dp `primary` indicator; width follows the text) + "on ‹page›". Renaming here is part of Done |
| Saved notice | unchanged ("Saved view: changes apply on N pages (…)") |
| **View row** | under the head, padding 12 / 24 / 8 dp (phones 8 / 12 dp), 8 dp gaps, one line: the **kind dropdown**, a 1 × 24 dp `outlineVariant` divider, then the **kind's options** |
| Body | unchanged (Query column, Properties column, Options column) |
| Actions | Cancel (text) + the confirming action (tonal): **Done** (edit), **Add view** / **Insert view** (a linked saved view) (new view), **Create database** (new database). A new view or database without a source type: the confirm button is disabled, tooltip "Choose at least one source type". New flows show "Nothing is created until you confirm." (12 sp `onSurfaceVariant`) at the start of the action bar |
| Undo | Done: one step "Edit view (‹name›)" (was "Database settings (‹name›)"). New view: one step "Add view “‹name›”" with a snackbar and Undo. New database: one step "Create database “‹name›”", with a snackbar and Undo |

#### Kind dropdown

An M3 Expressive **menu button in tertiary**, matching the vibrant menu it opens:

| Part | Value |
|---|---|
| Button | 40 dp, padding 0 8 0 12 dp, 8 dp gaps; `tertiaryContainer` / `onTertiaryContainer`; kind icon 20 dp, the kind ("Table", "Board") or, for a saved view, its name, Label Large; trailing `arrow_drop_down` 20 dp; hover 8 % `onTertiaryContainer` |
| Shape | fully round (20 dp) closed, **12 dp while its menu is open** (fast spatial); the arrow turns 180° |
| Menu | `HikiMenu`, min 280 dp. Group **"Show as"**: Table (`table_rows`, hint "grid of pages"), Board (`view_kanban`, hint "cards in columns"); later kinds join here. Group **"Start from a saved view"** (new view and new database only): each saved view (its kind icon, hint "on N pages", or "already here" disabled) |
| Changing the kind | keeps the query, columns and name (a default name like "Table 2" follows the kind: "Board 2"). **Table → Board**: a table grouped by a select becomes a board with that select as its columns and no swimlanes; otherwise the columns are the first select of the sources, and the board's own options are restored if the view was a board before. Board → Table: the swimlanes become the table's grouping (they are the same query group) |
| Saved view picked | the button shows the saved view's name with `dataset_linked`; the **saved band** appears under the view row (below); picking a kind again leaves the saved view and starts a new local view of that kind |
| Editing a saved view | the kind can be changed; it changes the shared definition (the saved notice already says so) |

**Saved band** (new view or new database started from a saved view): `surfaceContainer`, 16 dp corners, padding 8 / 8 / 8 / 16 dp, margin 0 24 dp: `dataset_linked` 20 dp `primary`, "**‹name›** is a saved view on N pages. Use it", and a connected button group **Linked** (`link`, default; tooltip "One shared definition: changes apply on every page using it") / **As a copy** (`content_copy`; "A view of this page only, starting from the saved view"). Linked: the Query sections are shown at 38 % and not editable (edit them after inserting: the change then applies everywhere, with the notice); Insert = `planInsertSavedView`. As a copy: a local view with the saved view's configuration and name, fully editable; Add = a local slot.

#### Kind options in the view row

Each kind declares an ordered list of settings; the row shows them as **chips with menus** *(alternative "Labelled
fields": 44 dp compact filled fields with an 11 sp label over the value; taller, wrap sooner)*:

| Part | Value |
|---|---|
| Chip | 32 dp, 8 dp corners, 1 dp `outlineVariant`, padding 0 4 0 8 dp, 6 dp gaps: icon 18 dp `onSurfaceVariant`, the setting name (`onSurfaceVariant`, regular) + its value (`onSurface`, medium), `arrow_drop_down`; hover 8 %; open: `secondaryContainer` without outline |
| Error | a required setting without a value (board columns): outline and text in `error`, value "Choose…" |
| Menu | `HikiMenu`, min 240 dp, the choices with hints, the current one selected; one pick applies live (part of Done) |

| Kind | Settings, in priority order |
|---|---|
| **Table** | **Rows** (`segment`): One per page / One per instance · **Footer** (`functions`): Off / Under the table / Under the table and each group (the last disabled with "when grouped" until the view has a group) |
| **Board** | **Columns** (`view_column`): the select properties of the source types (hint: their choices; the swimlane property disabled with "swimlanes now"; picking it when it is the swimlanes removes the swimlanes) · **Card properties** (`view_agenda`, decided V10): value "N shown" or "None"; a checkable menu of the source types' properties (the columns and swimlane properties left out, hint "the columns" / "swimlanes"), a pick toggles and keeps the menu open; it edits the view's shown properties (the same list as the Properties column, so Board → Table keeps them as columns) · **Card size** (`crop_portrait`): Small (title only, 232 dp) / Medium (title and card properties, 272 dp; default, today's board) / Large (one property per line, 336 dp); phones cap each at 240 dp · **Empty columns** (`view_week`): Shown (every choice plus "No value"; default, today's board) / Hidden (only columns with cards in at least one lane) |

The Options column keeps what isn't kind-specific: Show incomplete pages, Height (block).

#### When the settings don't fit

*(default: "More" menu)* The row measures its width: settings that don't fit, **from the end of the priority list**,
move into a **More** chip (32 dp, fully round, `surfaceContainerHighest`, **`settings` (gear, decided V2)** + "More",
tooltip: the moved settings' names). Its menu (min 280 dp, section "‹Kind› settings") lists each moved setting with its icon and its value
as hint; each opens its own menu as a submenu. Nothing is ever cut or ellipsized; on phones the same rule applies.
The mockup's "Timeline (example)" kind with six settings shows it (scenario 6, or Alternatives "Dialog width:
Narrow"). *(Alternative "Options section": a kind with more than three settings shows only two chips plus "N more in
Options", which scrolls to a "‹Kind›" section at the top of the Options column listing all of them.)*

### Creating a database block

`/database` opens the view editor as **"New database"**: kind dropdown on Table, Source empty with "+ Type" focused
(as today), and the dropdown's "Start from a saved view" group, so a pre-made view is one pick away. **Nothing is
written until Create database** (**proposed**): the editor shows a local placeholder for the block while the dialog
is open; Create submits `block.create` with the finished config as one operation (one undo step); Cancel, ✕, Esc and
the scrim leave the page as it was. (Today the block is created first and Cancel deletes it again: two undo steps.)

### Adding a view

`+` next to the views *(default: "Menu, then editor")* opens the add-view menu as today (Table, Board; Insert saved
view ▸; Manage saved views…); **every pick opens the view editor as "New view"** with that kind or saved view
preselected. Nothing is created until Add view / Insert view; Cancel adds nothing. *(Alternative "Editor directly":
`+` opens the editor on Table with the kind menu already open.)*

**A new view starts with the active view's source types only** *(default: "Source only")*: no conditions, sort or
group; columns are Title plus the sources' preview properties (`newView`). A short note under the Query head says so:
"A new view starts with the source only. Use “Copy from” to start from another view’s query." *(Alternative "Active
view's query": today's rule, conditions and sort copied.)* A new view's default name is the kind ("Board", "Board 2",
`defaultViewName`).

### View menu

| Group | Items |
|---|---|
| "Saved view" | unchanged (Used on N pages ▸) |
| 1 | **Edit view…** (`tune`) → the view editor · **Copy query from ▸** (`content_paste_go`) → the submenu below |
| 2 | Rename view · Duplicate view (or Duplicate as a page view) · Save as reusable view… · Reset height · Manage saved views… (as today) |
| 3 | Share ‹Type›… (as today) |
| 4 | Delete view / Remove from this page (as today) |

The toolbar's gear becomes `tune` with the tooltip **"Edit view"**; the summary line still opens the editor.

### Copy query from…

*(default: "Plain copy")* A one-time copy: the chosen view's **query** (source types, conditions, sort, group; or its
text, for a text-only query) replaces this view's query. Columns, footer, options, kind settings and name stay; source
types the copy adds bring their preview properties as columns, removed ones take their columns away (as adding or
removing a type in Source).

| Part | Value |
|---|---|
| Where | the view menu's **Copy query from ▸**, and a text button **"Copy from ▾"** (`content_paste_go`) in the Query column head, before Edit as text (hidden when there is nothing to copy) |
| Menu | min 300 dp; group **"Views of this database"**: the other views of this block, local or saved (kind icon or `dataset_linked`, name, hint "1 filter · by Status · sorted" / "all pages"); group **"Saved views"**: saved views not in this block (hint as above) |
| From the view menu | opens the editor ("Edit view") with the copied query in its draft; Cancel keeps the old query |
| In the editor | replaces the draft's query; a notice under the Query head (`secondaryContainer`, 12 dp corners, min 44 dp: `content_paste_go` + "Copied the query of “‹view›”. Edit it freely: the other view doesn’t change." + text button **Undo**, which restores the query as it was before the copy) |
| Boards | a copied group that equals the board's column property is dropped (no swimlanes by the columns' own property) |
| "This page" | conditions on `this` keep their meaning: they bind to this block's page |

*(Alternative "Follow (linked)": the view keeps a link and shows the other view's query live; the Query sections are
read-only with "Follows the query of “‹view›”: edit it there" and **Unlink** (keeps a copy). Not recommended: a
shared query is what saved views are for, and it needs a new reference model with cycles and deleted targets.)*

### Board: columns and swimlanes

**The kind decides the columns; the query's group is a second level.** A board's columns are its **Columns** setting
(a select of a source type). The query's group (Sort section → **"Swimlanes"** on a board, "Group" on a table; text:
`.group(…)`) splits the cards into **swimlanes**: one horizontal band per group, crossing every column *(default:
"Swimlanes")*. Every group kind a table offers works (a select, text, Tags, a matching page). Without a group the
board is one band, exactly today's board.

| Part | Value |
|---|---|
| Section in the editor | board: "Swimlanes", note "groups the cards into rows across the columns · optional"; empty: "No swimlanes: one row of columns." + "+ Add swimlanes"; menu first item "No swimlanes"; the column property is disabled there with hint "the columns"; with swimlanes, their **Order** button in the same row (below, "Order of groups and swimlanes") |
| Column header row | once, sticky at the top of the board scroller (the "Board view UI" header: centred select-coloured choice chip + count across all lanes); 8 dp between columns as today |
| Lane header | min 40 dp, 8 dp above, sticky at the board's start edge while scrolling horizontally: a 32 dp expand toggle (`expand_more`, turns −90° when collapsed, fast spatial; tooltip Collapse / Expand), the group's chip (select colours) or name (14 sp semibold; a page group opens the page, as table group headers), the count (12 sp medium `onSurfaceVariant`). Order and "No value" last as table groups; the Order setting (the group sort) orders the lanes; the **columns** keep their choice (or own) order |
| Lane cells | one per column, 2 dp under the lane header: `surfaceContainerHigh`, 4 dp corners, the last lane's bottom corners 16 dp; cards inside as today (12 dp at the cell's first top and last bottom); empty cell "Drop cards here"; **+ New** in each cell on hover (always on touch) |
| Cell counts (user decision 2026-11-25) | every cell starts with its **card count**: a 20 dp line (inside the cell's 4 dp padding, 2 dp above the first card), the number 12 sp medium `onSurfaceVariant` (the lane header count's style), vertically centred, **12 dp in from the cell's padding**, so its start is the column's x + 16 dp, the same x as the cards' content (icon); an empty cell shows **"0"** in `outline` (kept, not left blank, so a row of counts scans evenly; "Drop cards here" follows under it). Counts are what the cell shows: incomplete pages only when shown, group filters and the "No value" rules apply; the lane header's total is their sum. Accessible name "‹lane› · ‹column›: N cards" |
| Collapsed lanes | remembered **per device** (**proposed**: like the active view, not synced, no undo); a collapsed lane shows its header with the total and, 2 dp under it, **one 28 dp strip per column** (`surfaceContainerHigh`, the cell's corners and 4 dp padding, the last lane's bottom corners 16 dp) holding only the cell count line above: same x and width as its column, so "Low × Triaged = 3" reads without expanding. The strips scroll sideways with the columns; the lane header stays at the board's start edge |
| Height | the block height applies to the whole board (the header row and lane headers stay; the lanes scroll). With no swimlanes, each column scrolls as today |
| Card properties | the shown properties except Title, the column property and the swimlane property |
| Drag | onto another column in the **same lane**: as today. Onto **another lane**: sets the lane's value too, when the swimlanes group by a select or a text property of the card's type (one undo step "Move “‹title›” to ‹column› · ‹lane›"); for Tags, a matching page or a computed group a card can't change lanes: the other lanes don't highlight and a drop there is refused with the snackbar "Cards can’t move between these swimlanes" |
| + New | presets the column value and the lane value (when the lane is a select or text value) |
| Footers | none on boards (as today) |
| MCP (2026-11-25) | `query_database` / `read_page` put under each column heading (`#### Triaged (5)`) the line `swimlanes: Low: 3 · High: 2` (every lane in order, zeros included, counted from the rows the agent's filter or search keeps); `get_database` lists `"Triaged" by swimlane: …` under the view's count |

### Order of groups and swimlanes (decided 2026-11-25, built on `feature/group-sort`)

The groups of a table and the swimlanes of a board can be ordered by more than their value (databases.md D2.1, D3.2
"Group sorts", proposal 103). In the query a `.sort(…)` after `.group(…)` sorts the groups; the editor writes it
from the **Order** button in the group row; a row sort stays before `.group(…)`.

**Group filters** (decided 2026-11-25, databases.md D3.2 "Group filters"): after `.group(…)` everything is about the
groups, so a `.where(…)` there hides whole groups (`.group(it.status).where(it.count() > 2)`,
`.where(it.avg(estimate) > 5)`, `.where(it.key != "Done")`): a hidden group has no header (table) or swimlane (board),
its rows aren't shown, and footers and counts are of the groups shown. A board's **columns** are never filtered (they
come from its options). The editor has **no group-filter UI** yet: a query with one is text-only (the existing lock,
"This query can only be edited as text"), and the condition is kept as written; removing the group in text removes
its filters too.

| Part | Value |
|---|---|
| Where (user decision 2026-11-25) | **in the group row itself** (Group section on tables, Swimlanes on boards), only while grouped: the row (`surfaceContainerHighest`, 12 dp corners, min 52 dp, padding 8 / 4 / 6 / 6 dp) holds the group field at the start (max 230 dp; it **shrinks** to make room), the **Order button** at the end, 8 dp before the ✕ (32 dp, unchanged), all centred on the row's centre line; the row keeps the field's height (52 dp). No group: no Order button. *(Replaces the earlier second "Order" segment under the group row with its separate 32 dp arrow button.)* |
| Order button | an M3 Expressive **connected button group** (small: 40 dp, 2 dp gap, outer corners full (20 dp), inner corners 8 dp, `surfaceContainerHigh`, `labelLarge`, hover layer and focus ring as the "Linked / As a copy" toggle). **First segment**: the order's label ("Choice order", "Count", "Avg grade", "Sum grade", "Min date", …), `arrow_drop_down`, max 168 dp with an ellipsis; tooltip and accessible name "Order of the groups: ‹full label›" ("Average of grade"; "swimlanes" on a board); it opens the order menu below and shows `secondaryContainer` while the menu is open. **Second segment**: 40 × 40 dp, `arrow_upward` / `arrow_downward`, tooltip and accessible name "Ascending" / "Descending"; a click toggles the direction |
| Narrow | when the field would get less than **120 dp** next to the button, the button **wraps to a second line**, 8 dp under the field, at the field's start edge (the ✕ stays at the end of the first line). With "Choice order" that happens below a ≈ 384 dp phone dialog, so on a 360 dp phone it wraps; the narrowest two-column dialog (901 dp) keeps one row. Both measured in `DatabasesUiTest` (same row, centred, inside the dialog; wrapped at 360 dp) |
| Menu | `HikiMenu` (M3 Expressive vertical menu, tertiaryContainer selection), min 280 dp. Group **"Order the groups"** ("Order the swimlanes" on a board): the default (**Choice order** for a select; "Alphabetical" for text and tags; "By title" for matching pages; "By value" for numbers and dates; hint "the default"), **Count** (hint "rows in each"). Group **"A total of each"**: **Average**, **Sum** (number properties), **Min**, **Max** (number or date properties), each a submenu of the source types' properties (hint: the chosen one, else "number" / "number or date"; disabled when there is none) |
| Code | default ascending: nothing; `.sort(desc(it.key))`, `.sort(it.count())`, `.sort(desc(it.avg(it.grade)))`, … after `.group(…)` |
| Rules | "No value" (and a matching page's fallback group) stays last whatever the order; ties keep the default order; removing the group removes its order |

*(Alternative "Stacked boards": each group gets its own column header row; easier to read for few groups, but
repeats the headers and lines up worse. Not recommended.)*

### Decisions for the user

| # | Question | Recommendation | Decided (user, 2026-11-24) |
|---|---|---|---|
| V1 | Kind options in the view row: chips or labelled fields | **Chips** | **Chips** |
| V2 | Settings that don't fit: "More" menu or an Options section | **"More" menu** (priority order, nothing cut) | **"More" menu with a gear icon**: settings move there from the end; nothing is cut |
| V3 | Copy query from: a plain copy or a live link | **Plain copy** (with Undo in the editor) | **One-time copy** |
| V4 | `+`: menu then editor, or editor directly | **Menu, then editor** | **Menu, then editor**; creating or adding a view always goes through the editor, nothing is created silently |
| V5 | A new view starts with the source only, or the active view's query | **Source only** (the user's "different queries by default") | **Source types only** |
| V6 | Groups on a board: swimlanes or stacked boards | **Swimlanes** | **Swimlanes** |
| V7 | Starting from a saved view: linked by default, with "As a copy" | **Linked by default** | **Linked by default**, "As a copy" offered |
| V8 | Copy query copies the query only (not columns, footer, kind settings) | **Query only** | **Query only** (filters, sorts, grouping; not shown properties, footer or kind settings) |
| V9 | New database: write nothing until Create (one undo step) | **Yes** | **Yes** |
| V10 | Board settings: Columns, Card size (S/M/L), Empty columns; anything else? | **These three** for now | These three **and Card properties** (which properties show on cards), all in the view row |
| V11 | Existing boards: migrate lazily on their first edit (below) | **Lazy** | **All at once**, as a safe, idempotent, convergent migration of live data (§ Migration: server-side) |

The view menu reads **"Edit view…"**, and **"Copy query from ▸"** lists this database's other views (then the saved
views not in it).

### Model and backend changes needed

1. **`ViewConfig.board: BoardOptions? = null`** (databases.md D1.2), canonical JSON omits it when null and omits
   defaults inside: `BoardOptions(columns: FieldKey?, cardSize: CardSize = Medium, emptyColumns: EmptyColumns = Show)`,
   `CardSize { Small, Medium, Large }`, `EmptyColumns { Show, Hide }`. The kind stays `ViewConfig.kind`; **grouping
   stays in the query** and means swimlanes on a board. Kept when the kind changes, so Board → Table → Board restores
   it. Table options keep their existing fields (`rowMode`, `footer`, `groupFooter`; the Footer chip writes the two
   footer fields). Future kinds get their own nullable options field (`calendar`, …) rather than a shared map.
2. **`ViewField.Board`** for `database.set` and `savedView.set`: the whole `BoardOptions` as one last-writer-wins field
   (small, rarely edited concurrently; three fields would be finer but triple the cases). Validation: `columns` a
   well-formed `FieldKey` or null. Its value may be `null` (no options: a table, or a board from before 18), so undo
   of a first write restores the field exactly.
   **Column order (built):** `ViewConfig.boardColumnOrder` (OPS 17, ui-select.md "Model") **stays where it is**, not
   moved into `BoardOptions.columnOrder`: it is live in production since 17, moving it would need a second
   conversion of every board that has one and a rename of a field older operations name. It is the order of the
   *columns* select's choices; choosing another Columns property makes it stale, and unknown ids are already
   ignored, so picking a new Columns property also clears it (one `database.set` in the same Done).
3. **`OPS_VERSION` 18** (built; 17 was taken by the select choices): a new `ViewField` and a new config field; strict
   decoding needs the bump (operations.md "Hiki-Ops-Version"). No server schema change and no client migration:
   configs and saved views are text.
4. **Effective board** (`effectiveBoard(view): EffectiveBoard(columns: FieldRef?, lanes: GroupKey?, options)`), used by
   the engine, the planners and the UI: `board != null` → columns from `board.columns`, lanes from the query group;
   **`board == null` on a Board view (every board made before this change) → columns from the query group, no
   lanes**: exactly what such a board shows today. **The board rule:** a query group that is the columns' own select
   never makes swimlanes (a copied query, a late write of a pre-18 build).
5. **Engine** (D4): `ViewResult` gains lanes (`lanes: List<Lane(key, label, rows by column)>`); `boardProperty` comes
   from the effective columns; `boardNeedsSelect` when they are missing; `emptyColumns = Hide` leaves out columns
   empty in every lane.
6. **Edits** (D7): `planBoardMove(…, lane: LaneTarget?)` sets the lane's select/text value in the same operation or
   returns `Refused(LaneNotEditable)`; `planNewInView` takes the lane preset like the column preset.
7. **Planners**: `planAddView(blockId, config, view: ViewConfig, newSlotId)` (the editor's finished draft, one
   operation); `newDatabaseBlock(…, firstSlot: ViewSlot)` (a local draft, or `Saved(id)` for a linked saved view);
   `withKind(view, kind, registry)` (the Table ↔ Board rules above, including "a table grouped by a select becomes its
   columns"); `normalizeBoard(view)` (below). Copy query needs no planner: it is a `View(Query)` change in the
   editor's diff (`diffViewConfig` / `planEditSavedView`), plus the column changes of added or removed sources.
8. **Lane collapse** (device-local): kept in memory per block and view for the session (built: no client migration
   needed; a `collapsed_lanes` column in `local_block_state` can follow if the user wants it to survive restarts).
9. **Not needed:** language changes (board columns are not query text; Edit as text shows `.group(…)` as the
   swimlanes), sync changes, D12 changes beyond adding `board.columns` to the formula-rename and shared-field-rename
   walks (a column property renamed or removed: `FieldKey`s are ids, so a rename needs nothing; a removed property
   shows the board's "Choose a select property for the columns" state).

### Migration (production)

**Decided 2026-11-24: every existing board migrates at once, not on its first edit.** Chosen design: **server-side**,
by the sync service's writer, exactly like the rename follow-ups (accounts.md A22 (39), `ServerRenameFollowUps`).

| Part | Design |
|---|---|
| What | Each local view (tombstoned ones too, so undoing a removal brings back a converted board) and each saved view with `kind = Board` and `board == null`: if its query type-checks and groups by a **select** (`.group(it.status)`), `board = {columns = that select}` and the query **loses exactly its `.group(…)` call** (a text cut, so the user's formatting stays; kept only if the cut query still type-checks with the same source types); without a group, `board = {}` (it showed "Choose a property for the columns" before and still does). **Left alone (built):** a board whose query has an error, groups by something other than a select, or is text-only with the group not in a `pages(…)` chain: the lenient reading below keeps showing it exactly as before, and the editor converts it on its next edit (`normalizeBoard`: `board = {}`, the group then meaning swimlanes). One `database.set(View(Board))` + `database.set(View(Query))` (or the two `savedView.set`s) per view, the views of one block in one operation |
| Planner | pure, in core: `planBoardAdoptions(blocks, savedViews, registry)`, the same inputs as the rename follow-ups (`DatabaseBlockSource` with the host page's types, `LangSchema(registry)`) |
| When | **(1) a sweep when a workspace's sync service starts**: the writer's first request, before any push is processed, so no client ever syncs a legacy board from an 18 server; **(2) a follow-up after every applied operation** whose row writes hold a legacy board (a pending operation of a pre-18 build pushed after its update, pasted or imported text, a template, an MCP write), appended as a server operation in the same commit, like a conflict copy |
| Why server-side | Planned and applied **in the same writer transaction**, so nothing can be ordered between the plan and its write (no compare-and-set, no race with a user's edit); **one author** in the total order, so there is nothing to converge between devices (two devices can't both convert: no device converts); it reaches every block and saved view, also on pages no member's device can see and in workspaces nobody opens. A client-side conversion would need a new compare-and-set kind, would run once per device, and could only convert what each device can see and edit |
| Safe | Only two fields of boards change; tables, grouped tables and every other field stay byte-identical. A failed apply is logged and skipped (it never blocks a push). Undo: not on anyone's undo stack (server operations aren't); the old state is still in the operation log |
| Idempotent | A converted board has `board != null`, so a second sweep plans nothing; a restart part-way resumes where it stopped; the follow-up only looks at the rows the operation wrote |
| Convergent | Clients receive the converted rows through the feed like any server-authored row; the convergence simulation runs the follow-up on every commit (200 seeds) |
| Reading stays lenient | `effectiveBoard` still reads `board == null` as a legacy board (columns from the group, no lanes) for a never-synced local database and the moment before the sweep; and the board rule (a group equal to the columns' select makes no swimlanes) covers a late write of a pre-18 build that re-adds the group |
| Older apps | A converted board is unreadable for a build before 18 (strict JSON). **The server's minimum client ops version (`ROW_FEED_OPS_VERSION`, HikiModule.kt) is 18**, so an older app is told to update (409, "Update Hiki") before it could see one; it loses nothing (its pending operations are pushed after the update and converted by the follow-up). The web app always matches its server; the desktop app updates itself |
| Versions | `OPS_VERSION` 18; minimum client ops version 18; no server schema change; no client migration |

- **Editor:** a legacy board that hasn't been converted yet (a local database before its first sync) opens as
  `normalizeBoard(view)` (the same rule as the conversion), so its Done writes `View(Board)` and `View(Query)` in one
  operation; undo restores both.
- **Tests (built):** a fixture of OPS 17 block texts and saved views (tables, a board, a grouped table, a board with a
  non-select group, a text-only board) parses, plans exactly the boards' conversions, and the converted blocks
  evaluate to the same columns; a server test pushes an OPS 17 board and sees the conversion (sweep and follow-up)
  reach two devices identically; the convergence simulation (200 seeds) with `ViewField.Board` and legacy boards.

### Build plan

**Backend** (core; one agent, in order):
1. Model: `BoardOptions`, `ViewField.Board`, codec + golden JSON, validation, `OPS_VERSION` 18; `effectiveBoard`,
   `normalizeBoard`, `withKind`; the server-side conversion (sweep + follow-up) and the OPS 17 fixture test.
2. Engine: lanes in `ViewResult`, columns from the effective board, Empty columns; tests on legacy and new boards.
3. Edits: lane-aware `planBoardMove` and `planNewInView`; tests.
4. Planners: `planAddView(view)`, `newDatabaseBlock(firstSlot)`; race tests; 200-seed simulation.

**UI** (app; in parallel behind `DatabaseBackend` with `// TEMPORARY` stubs for lanes and the new planners):
1. Strings and icons: "Edit view…", `tune` + "Edit view", editor titles, step labels.
2. The view row: kind dropdown (tertiary `HikiMenu`), option chips, the overflow measurement (a custom `Layout` that
   places what fits and moves the rest into More).
3. Group section ("Swimlanes" on boards); Rows and Footer moved out of the Options column.
4. New view / new database through the editor (draft until confirm; local placeholder block for `/database`); saved
   band (Linked / As a copy).
5. Copy query from: view-menu submenu, Query-head button, notice with Undo.
6. Board: lane headers, collapse, lane cells, cross-lane drag and its refusal, per-cell + New, card size, empty
   columns (after "Board view UI" lands, on its header and scrollbar).
7. Tests: the touched `jvmTest` classes only; screenshot tests for the editor's view row (wide, narrow with More) and
   a board with swimlanes.

### Wiring (built 2026-11-24, branch feature/database-views)

- **Core:** `BoardViews.kt` (`effectiveBoard`, `adoptLegacyBoard`, `normalizeBoard`, `withKind`, `withCopiedQuery`,
  `planBoardAdoptions`); `ViewEvaluation` builds a board from the effective board (`ViewResult.lanes`, `board`,
  `laneField`, `RowResult.laneIndex`; cards a lane group has no key for go into the "No value" lane, except page
  groups); `planBoardMove(…, lane)`, `boardNewPresets`; `newDatabaseBlock(firstSlot)`, `planAddView(view)`,
  `newViewDraft`.
- **Server:** `ServerBoardAdoptions` + `SyncService` (start-up sweep as the writer's first request, follow-up after
  legacy writes); `ROW_FEED_OPS_VERSION` 18. MCP: an agent still names a board's columns with `.group(it.<select>)`.
- **App:** `DatabaseViewEditor.kt` (view row, kind dropdown, chips + More, saved band, Copy from, notice, name field),
  `DatabaseBoardLanes.kt` (swimlanes); `DatabaseBlockState` editor modes (`EditorMode`, `openNewView`, `pickKind`,
  `pickSaved`, `setLinked`, `copyQueryFrom`, `undoCopy`); `/database` keeps a local, unwritten block in the page editor
  until Create (`PageEditorState.createPendingDatabase`).
- **Not built yet:** the copy menu's "Saved views" group (saved views not in this block; the menu lists this
  database's views, as decided), tooltips on Linked / As a copy, screenshot tests of the view row and swimlanes.

## Open

- Where a broken formula shows (D12): proposed: "Formula error" (`error` icon) in cells, footers and chips, the message in the formula popover, and a warning on the property in the type editor.
- Timeline / calendar views (VISION §4: attach to a date property) are not in the mockup.
- Link properties and their target conditions (later; reuse the condition builder).
- Should the overview of a text-only query's builder show anything (currently only the lock and the text)?
