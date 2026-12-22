# Search (Ctrl+K): UI spec

> Status: spec approved by the user 2026-11-14 (`Protiki/search/search_spec.md`, reference `Protiki/search/search.html`, alternatives in `mockups/search.html`). This document is the hiki-side contract and mirrors that spec; where it and the reference HTML disagree, the spec wins. Implemented 2026-11-14 (M4). The spec's four open questions are implemented as proposals, marked **open — not decided with the user** (section "Open").

Global page search, opened with `Ctrl+K` / `⌘K` or the search button in the sidebar, shown over the editor.

Values marked *(default)* were the mockup's first choice and the user never objected; the rest were explicit user decisions.

## Structure

Two separate surfaces stacked vertically, joined like a split button: the **search bar** on top, the **results** below. There is no third surface (a bottom row of keyboard hints was tried and removed).

| Property | Value |
|---|---|
| Width | 680 dp max; on narrow windows the window width minus 16 dp on each side |
| Position | horizontally centred, 72 dp from the top of the window (12 dp on narrow windows, under 760 dp) |
| Outer corners | 28 dp: the bar's top corners and the results' bottom corners |
| Inner corners | 4 dp, where the bar and the results meet |
| Gap between the surfaces | 2 dp |
| Scrim | black, 32 % (light) / 50 % (dark), over the whole app (sidebar included); clicking it closes search |
| Elevation | none beyond the scrim *(default)* |

## Search bar

| Property | Value |
|---|---|
| Height | 56 dp |
| Container | `primaryContainer`, content `onPrimaryContainer`; no outline |
| Insets | 12 dp at both ends: the leading icon's edge 12 dp from the left, the last chip's edge 12 dp from the right (= the chips' (56 − 32) / 2 from top and bottom) |
| Leading slot | a 40 dp icon button whose 24 dp icon sits 12 dp from the edge; 12 dp from the icon to the text |
| Text field | Body Large (16 sp, 0.5 letter spacing), placeholder "Search pages" at 72 %, caret `primary` |
| Tab hint | a key cap "Tab" before the chips: Label Small at 12 sp medium, 2 × 6 dp padding, 4 dp corners, the unselected chips' fill, 80 % opacity. Hidden on touch devices. |
| Spacing | as rendered by the reference: 4 dp between the bar's items, plus the cap's 4 dp margins, so 8 dp from the field to the cap and from the cap to the chips (4 dp from the field to the chips without the cap) |

### Leading slot

- **Query empty:** `arrow_back`; click closes search.
- **Query not empty:** `cancel`, Material Symbols Rounded **filled** (an X in a filled circle, the text-field "clear" convention); click clears the query, resets the selection to the first row and keeps the focus in the field.
- The two icons swap with a rotate and scale: the outgoing icon goes to 0 % opacity, scale 0.5 and ±90°, the incoming one comes from the other side. Opacity: fast effects; transform: fast spatial.
- Hover: 8 % `onPrimaryContainer` state layer, 20 dp radius.
- Rejected: an X at the trailing end, `backspace`, a plain X.

### Scope

Three filter chips, single-select: **All**, **Title**, **Content**. All means title *and* content.

| Property | Value |
|---|---|
| Chip | 32 dp high, 8 dp corners, Label Large (14 sp, medium), 4 dp apart |
| Padding | 12 dp on both sides; selected: 8 dp, an 18 dp `check` icon, 4 dp, the label, 12 dp |
| Unselected | `onPrimaryContainer` at 8 % over `primaryContainer`, no outline; hover adds 8 % of the content colour |
| Selected | `secondaryContainer` / `onSecondaryContainer` with the check; the icon's slot (and the start padding) animate in with fast spatial, colours with fast effects |

Behaviour:

- From **All**, clicking **Title** or **Content** narrows to that one.
- Clicking the selected **Title** or **Content** again, or the other one, goes back to **All**.
- Clicking **All** always selects All.
- `Tab` cycles All → Title → Content → All, `Shift+Tab` the other way. Tab never leaves the text field while search is open.
- The scope stays for the next time search opens *(default)*; it is persisted per device (local setting `search.scope`).
- Clicking the chips or the leading button never takes the focus from the field.

## Results

| Property | Value |
|---|---|
| Container | `surfaceContainer` |
| Padding | 4 dp on all sides |
| Scroll area | inside the padding; max height 520 dp, and never closer than 240 dp to the window's full height |
| Scroll area corners | concentric with the surface: 0 dp at the top, 24 dp at the bottom. Rows are clipped by this shape, so a row cut off at the bottom, or the selected last row, follows a curve parallel to the outer edge. |
| Scrollbar | overlay, takes no space; the rows have exactly 4 dp on the left and on the right |

### Rows

| Property | Value |
|---|---|
| Height | at least 56 dp; 8 dp vertical and 16 dp horizontal padding; 2 dp between adjacent rows (not after a header) |
| Corners | 4 dp, 12 dp when selected (animated, fast spatial) |
| Icon | the page's icon, 24 dp (optical size 24), `onSurfaceVariant`, 16 dp before the text |
| First line | title, centred dot, path of the parent pages (`Design · Projects / Hiki`). Title Body Large `onSurface`; dot and path Body Medium `onSurfaceVariant`. When space runs out the path is ellipsized first, down to 48 dp (dot included), then the title. Top-level pages have no dot and no path. |
| Second line | content matches only: one line of the page text around the match, Body Medium `onSurfaceVariant`, ellipsis at the end. It starts 40 characters before the match, with "…" in front when that is not the start of the text. Line breaks (code blocks) show as spaces. |
| Match highlight | every occurrence in the title and in the snippet (not in the path): `primary`, weight 600 |
| Hover | 8 % `onSurface` state layer |
| Selected | `secondaryContainer` / `onSecondaryContainer`, 12 dp corners; the icon is filled; path and snippet in the content colour at 85 %; highlights underlined (2 dp, 3 dp below the baseline) instead of coloured; a trailing `keyboard_return` (20 dp, 80 %). The trailing icon's 16 + 20 dp are always reserved, so text does not move when the selection does. |

### Section headers

For **All** with a query: **Titles** *n*, then **In content** *n*. For an empty query: **Most visited** *n*, then **Recent** (no count). Title Small (14 sp, medium, `onSurfaceVariant`), the count 8 dp after it at 70 % in regular weight; padding 12 dp above, 6 dp below, 16 dp at the sides. A section with no hits is left out.

### Content

- **Empty query:** a **Most visited** header with the 3 most visited pages, then a **Recent** header with the 5 most recently opened pages *(default)* that are not already under Most visited. Proposed — for user review (2026-11-14; the user: Recent is fine for now, Most visited could go above it): the 3, the counting rule and the minimum below. An empty section is left out; with neither, the Recent header and "Pages you open appear here." show. Trashed and deleted pages are in neither. ↑/↓ move across both sections (the selection runs over the page rows, headers are skipped).
- **Matching:** case-insensitive substring, in the title and/or the page text depending on the scope.
- **All:** title hits first, then content hits; a page whose title matches is listed only under Titles.
- **No hits:** a centred line, Body Medium `onSurfaceVariant`, 28 dp vertical (16 dp side) padding: `No pages match “query”.`, `… in titles.` / `… in contents.` for the narrowed scopes. The query is shown trimmed. **Change from the spec (user decision 2026-11-15, VISION.md §3):** the no-hits line is now followed by the **Create page** row (below), so "No hits" also offers creating the page.
- The results always show something, so the bar and the results are always joined while search is open.

### Create page “query”

User decision 2026-11-15 (VISION.md §3): whenever the query is not blank, the pages results end with **Create page “query”**.

| Property | Value |
|---|---|
| Where | the last row of the pages results: after the Titles / In content rows (All, with no header of its own), after the narrowed scope's rows (Title, Content), or after the no-hits line. In All, the strong type matches (**Types** header) stay below it (proposed). |
| Scopes | All, Title, Content. **Not in Types** (proposed: that scope lists types only). Never for an empty query (Most visited / Recent). |
| Look | a normal row: same height (56 dp min), padding, corners, hover, selected colours and trailing `keyboard_return` (20 dp, 80 %) when selected as page rows. Icon slot: `add` (Material Symbols Rounded, opsz 24, 24 dp, `onSurfaceVariant`; content colour when selected). Text: `Create page “query”`, Body Large, content colour, one line, ellipsized; no highlight. |
| Selection | it is a selectable row like pages and types: ↑/↓ reach it (wrapping), the pointer selects it, Enter or a click chooses it. With no page hits it is the only row and is selected at once. |
| Title | the query trimmed (inner spaces kept), cut to the title limit (1,000 characters). |
| Choosing | creates a **top-level** page with that title at the end of the top level (`page.create` through the page tree, `SidebarActions.newTopLevelPage(title)`, the sidebar's path: one undo step in the page tree's history), opens it and closes search. |
| Caret | **Proposed:** in the new page's body (its first, empty block), not in the title: the title was just typed, the next thing to write is content (`NewPageFocus.Body`; pages created elsewhere still open with the caret in the empty title, editor.md §11). |

Implementation: `SearchListItem.CreatePage`, `createPageTitle`, `buildSearchList(offerCreatePage = …)` (`SearchModel.kt`); `CreatePageRow` and `SearchOverlay(onCreatePage = …)` (`SearchOverlay.kt`, test tag `search-create-page`); `AppShell.createPageFromSearch`. Tests: `SearchModelTest.createPageEndsThePagesResultsAboveTheTypes`, `SearchUiTest` (row present and keyboard-selectable, creates and opens a top-level page with the trimmed title, no row in Types), `NewPageFocusUiTest` (caret in the body), screenshots `TagsSearchScreenshotTest` (`build/tags-search-screenshots/search-*-{light,dark}.png`).

### Scrollbar

Overlay, drawn over the rows, only when the list overflows.

| State | Thumb |
|---|---|
| Rest | 4 dp wide, 2 dp corners, `onSurface` at 24 % |
| Hover | 6 dp wide, 3 dp corners, 40 % |
| Dragging | 6 dp wide, 64 % |

- The thumb's right edge is 6 dp from the surface's right edge, in a 12 dp hit area (ending 4 dp from the edge); it widens to the left.
- The track runs from 8 dp below the surface's top to 18 dp (outer corner ÷ 2 + 4 dp) above its bottom.
- Thumb length proportional to the visible fraction, at least 32 dp; dragging scrolls proportionally. (Rows differ in height; the list's content height is estimated from the rows laid out.)
- Width: fast spatial; opacity: fast effects.

## Keyboard and pointer

| Input | Action |
|---|---|
| `Ctrl+K` / `⌘K` | opens search; when open, closes it. Window-wide (desktop window hook, web capture listener), also while the editor has focus; ignored while a dialog is open. |
| `Esc` | closes search in one press, with or without a query |
| `↑` / `↓` | move the selection; wraps around; the selected row scrolls into view (the least distance; the first row shows its header too) |
| `Enter` | opens the selected page and closes search (Android soft keyboard: the IME "search" action); on **Create page “query”** creates and opens the page |
| `Tab` / `Shift+Tab` | cycle the scope |
| Typing | filters; the selection goes back to the first row |
| Pointer move over a row | selects it (a real pointer move only, not rows scrolling under a resting pointer) |
| Click a row | opens the page and closes search |
| Click the scrim | closes search |

- Opening selects the whole previous query, so typing replaces it. The focus is in the text field, moved there synchronously when Ctrl+K is handled (the field stays composed, zero-sized, while search is closed), so keys typed right after Ctrl+K never reach the editor.
- While search is open, Ctrl+Z / Ctrl+Shift+Z are the field's own (the page tree and the editor are not undone underneath).
- No on-screen key hints except the Tab cap.
- Closing without opening a page asks the shell to put the focus back where it was (`FocusRequester.saveFocusedChild` / `restoreFocusedChild`); opening a page focuses the shell.

## Motion

Compose `MotionScheme.expressive()` (`MaterialTheme.motionScheme`): fast spatial for scale, corners and widths; default spatial for the results unrolling; fast effects for opacity and colours.

**Opening** (offset starts, overlapping):

| Element | Starts at | Animation |
|---|---|---|
| Search bar | 0 ms | fade in (fast effects) + scale from 0.94 (fast spatial), origin bottom centre |
| Results | 60 ms | fade in (fast effects) + unroll downwards: a clip of the surface's own shape (with its corners) grows from 0 to full height (default spatial) |
| Rows and headers | 120 ms, then +30 ms per item from the top | fade in (fast effects) + scale from 0.88 (fast spatial), origin top centre |

The entry plays only when search opens: once the user types, changes the scope, moves the selection or scrolls, rows appear instantly.

**Closing:** the whole search fades out (fast effects) and scales to 0.96 while moving 8 dp up (fast spatial); the scrim fades out.

**Corners:** the bar's bottom corners animate between 28 dp and 4 dp (fast spatial) if the results ever detach; with recents that does not happen while search is open.

## Open — not decided with the user

The spec's four open questions. Each is implemented with the choice below as a **proposal — for user review**; none of them was decided with the user.

- **1. Touch and phone layout** (open — not decided with the user). Proposal: the same overlay with the narrow-window rules (12 dp from the top, 16 dp side margins); no full-screen search view yet. The Tab cap is hidden on touch devices. On a compact window the sidebar's search button closes the modal sidebar first. Phones have no other entry point than that button (no search button in the top app bar yet).
- **2. How "recent" is defined** (open — not decided with the user). Proposal: **opened on this device**, most recent first: every page the app opens (sidebar, links, search, restart) moves to the front of a local list (`search.recentPages`, at most 20 ids, never synced). The current page is included (it was opened last), so the list is never empty after the first page; with no page opened yet the line "Pages you open appear here." is shown.
- **2b. How "most visited" is counted** (proposed — for user review, 2026-11-14). Per device, never synced: an open counts as one visit once the page has stayed the open page for **1 s** (clicking through pages does not count; the page restored at start counts like any open; reopening the page that is already open does not). Counts are stored in `search.visitCounts` (`pageId:count` pairs; at most 200 pages, beyond that the least visited is forgotten). A page needs at least **2** visits to be listed; at most **3** are; ties go to the more recently opened page, then tree order.
- **3. Ranking within a section** (open — not decided with the user). Proposal: titles that start with the query first, then the other title hits, each in tree order (depth first, as the sidebar); content hits in tree order.
- **4. Search engine and where it runs** (open — not decided with the user). Proposal: **local-first, client-side over the local SQLite store** (no server round trip, works offline): `HikiStore.searchPages` (`storage/…/PageSearch.kt`). SQL narrows with `LIKE '%…%' ESCAPE '\'` (ASCII case folding; non-ASCII characters become `_`) over the pages in the tree (a recursive CTE from the top level, so trashed pages and pages under a trashed page are excluded), taking the first matching block per page in block order (`GROUP BY page_id`, `MIN(position)`). Kotlin then confirms each candidate with case-insensitive matching (`core/…/search/TextSearch.kt`) on the block's **display text** (Markdown markers hidden, page links by their stored label), so `**` or a link target id never matches; when the first candidate block fails that check, up to 50 pages get one more query for their other blocks.
- **Measured** (JVM, bundled SQLite, `PageSearchTest`): 10k pages / 200k blocks, 45 ms for a query without hits, 75 ms for a selective one, 170–275 ms for queries matching most pages (1k title + 9k content hits). The search runs off the UI thread on desktop and Android (`Dispatchers.Default`); on the web the SQL runs in the storage worker and the Kotlin check on the UI thread. The newest query wins (`collectLatest`); results of an older query are dropped. No index yet: if large workspaces feel slow, the next step is an FTS5 table (or a maintained display-text column) kept up to date by the operation writer.

## Known limitations

- A query spanning formatting markers (`**bold** text` searched as "bold text") or split by them (`**bo**ld`) is not found, because SQL narrows on the raw Markdown. Fixing it needs a stored display-text column or FTS (see above).
- Link labels in snippets are the stored labels, not the target's current title.
- SQLite's `LIKE` folds ASCII only; the Kotlin check folds all of Unicode char by char, so the rare characters whose case partner is ASCII (the Kelvin sign, the long s) are not found by an ASCII query.
- Web: a key typed within the first frame after Ctrl+K can be lost (the browser's text input is attached a frame after the field takes focus); it never reaches the editor.
- Esc does not restore the editor's caret: the editor deactivates its block when it loses focus.

## Implementation

`app/src/commonMain/kotlin/io/hiki/app/search/`: `SearchModel.kt` (pure logic: scopes, snippets, highlights, headline widths, ranking, rows, wording), `SearchState.kt` (open/close, query, scope, selection, entry), `PageSearchSource.kt` (store search; a titles-only source from the tree for previews), `SearchOverlay.kt` (scrim, bar, chips, results, rows, motion; every measurement in `SearchMetrics`), `SearchScrollbar.kt`. Icons: `icons/SearchSymbols.kt` (generated, optical size 24). Local state: `data/SearchLocalSettings.kt`. Shell: `shell/AppShell.kt` (`ShellShortcut.Search`), web key hook `wasmJsMain/…/WebLifecycle.kt`.

Tests: `core` `TextSearchTest`; `storage` `PageSearchTest` (scopes, trash, markup, non-ASCII, the 10k/200k timing); `app` `SearchModelTest` (scope toggle and cycle, snippets, highlights, path ellipsis priority, ranking, sections, recents, most visited ranking and dedup, visit-count persistence, no-hits wording, state), `SearchUiTest` (Ctrl+K opens with focus, typing filters, ↓ Enter opens the page, Esc closes in one press, Tab cycles the scope) and `SearchLayoutTest` (the measurements above in dp: 12 dp insets at both ends, chips, Tab cap, 2 dp gap, 4 dp row insets, row and header heights, wide and narrow positions, keyboard scrolling).

### Measured against the reference (1280 × 800, light)

Identical: bar at x 300 / y 72, 680 × 56; leading icon 12 dp from the left, last chip 12 dp from the right and 12 dp from the top; text field at 48 dp; Tab cap 20 dp high, 8 dp before the chips; selected chip 8 + 18 + 4 dp before its label, 12 dp after; results 2 dp below the bar; rows 4 dp from both sides, 56 dp (title) and 60 dp (title + snippet); text 56 dp from the row's start. Deliberate differences, where the spec wins:

- **Unselected chips: 12 dp before the label.** The reference renders 16 dp (its flex gap of 4 px also applies to the hidden zero-width check icon).
- **Section headers: 38 dp** (12 + Title Small's 20 dp line + 6). The reference's header text uses the browser's normal line height (about 16 px), so its headers are 34 px.
- Fonts: Inter (the app's font) instead of the reference's Roboto Flex, so text widths differ slightly.
