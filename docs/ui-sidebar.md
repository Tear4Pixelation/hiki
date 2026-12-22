# Sidebar (page tree) — UI spec

> Status: approved by the user 2026-11-13 via the interactive mockup `mockups/sidebar.html` (repo root). The mockup is the visual reference; this document is the contract. Where they differ, ask.

## Concept

A Material 3 Expressive **expanded navigation rail** whose content is the page tree. It collapses to the standard narrow rail. Dense compared to a stock M3 drawer (40 dp rows instead of 56 dp), but otherwise M3 in look and motion.

## Layout

### Expanded rail
- Background `surfaceContainer`. Padding 12 dp horizontal, 12 dp top, 16 dp bottom.
- Default width 288 dp. Resizable by dragging the trailing edge (220–480 dp). Width is persisted locally per device.
- **Resize handle** (pointer devices, expanded rail only; never on touch or in the compact modal):
  - The M3 Expressive pane drag handle (`VerticalDragHandle`): a 4 × 48 dp `outline` pill, fully round, centred vertically on the rail's trailing edge and horizontally ~~on the edge line~~ in the 12 dp gap between the sidebar and the content pane, 6 dp inside the rail's edge (changed 2026-11-17, see "Content pane"). Pressed/dragged: 6 × 52 dp (narrower than the M3 default 12 × 52 dp, which the user found too thick), `onSurface`, fully round.
  - Hidden at rest. It fades in (`fastEffectsSpec()`) while the pointer is in the **resize zone**: 12 dp inside the rail (exactly the rail's horizontal padding, so it never covers rail content) to 16 dp outside it, at any height. It stays while dragging and fades out when the pointer leaves the zone.
  - A drag starting anywhere in the zone resizes; the cursor is the horizontal-resize cursor over the zone. Exception: where a visible scrollbar lies in the zone, the scrollbar keeps its pointer input, except on the pill itself (12 × 52 dp around it), which always resizes.
- **Top row:**
  - Menu toggle icon button (`menu_open`; collapses the rail).
  - Workspace name: titleMedium-ish, 16 sp medium, single line, ellipsis.
  - Search icon button (opens Ctrl+K search).
- **Pinned section (fixed):** header **"Pinned"** and the pinned pages (flat, no chevrons). It does not scroll with the tree. If the pinned rows would take more than **40 %** of the height below the top row, they are capped at that height and scroll on their own (the header stays). Hidden when nothing is pinned.
- **Pages section (scrolls):** header **"Pages"** with a trailing small `+` icon button that creates a top-level page, then the page tree. Only this part scrolls, beneath the pinned section. Bottom padding so the FAB never covers the last row (80 dp).
- Section headers: 14 sp medium, `onSurfaceVariant`, padding 16 dp start, 16 dp top, 6 dp bottom. The header's trailing button (28 dp, 18 dp glyph) is centred on the rows' trailing column: its centre is 19 dp from the row's end, the same as a collapsed row's chevron (header end padding 5 dp).
- **Scrollbars (pointer):** 6 dp wide, fully round thumb (`outlineVariant`, `outline` on hover), flush against the rail's trailing edge (no gutter, no padding; it lies inside the rail's 12 dp padding, so it never overlaps rows). Shown only while the pointer is over that scroll area (or the thumb is dragged); fades in and out with `fastEffectsSpec()`. Each scroll area (Pages, and the pinned rows when capped) has its own.
- **Scrolling on touch:** platform behaviour, no draggable scrollbar: a 4 dp `outline` indicator at the edge appears while the list scrolls and fades out 300 ms after it stops.
- ~~**FAB**~~ **Removed (user decision 2026-11-15)**, in the expanded and the collapsed rail: the Types overview has its own extended FAB ("New type", ui-types.md), and two FABs on screen were too many. New pages come from the `+` next to "Pages", the row's `+` (child) and the slash menu. *(Was: a 56 dp FAB at the bottom-end of the rail creating a sibling of the current page.)* The Pages section's 80 dp bottom padding for the FAB can go too.

### Collapsed rail
- Width 96 dp. Menu toggle (`menu`) at the top. (No FAB any more, see above.)
- Items in the standard rail style:
  - A 56 × 32 dp indicator pill with the icon.
  - The label below, 12 sp medium, ellipsized.
- Items shown: the current page (if not pinned), the pinned pages, then **"All pages"** (`account_tree` icon), which expands the rail.
- Expand/collapse animates the width with the expressive spatial spring.

### Narrow windows (compact width, < 600 dp)
- The same expanded content shows in a modal variant (opened from a top-app-bar menu button), with touch metrics.

### Content pane (requested 2026-11-17)

**Changes the approved spec at the user's request** ("the sidebar … like the settings one where its surface actually goes all the way around the main surface with rounded corners"). Before: the rail was a `surfaceContainer` column next to content on `surface`. Now the sidebar's surface wraps around the content, as in the Settings dialog and the admin frame (ui-admin.md "Frame", variant A). Implemented in `shell/AppShell.kt` (`ContentPane`) and `theme/ContentPane.kt`.

| | Value |
|---|---|
| Window (behind the rail and around the pane) | `surfaceContainer` (the rail no longer paints its own background) |
| Pane | everything right of the rail: page editor, databases, the types' screens, top bar, banner, snackbar |
| Pane margin | 8 dp top, end and bottom; none at the start (the rail's 12 dp end padding is the gap) |
| Pane corners | 28 dp, all four (the admin pane); the content clips to them |
| Pane tone | `surfaceContainerLowest` light, `surfaceContainerHigh` dark (variant A) |
| Sidebar and its items | unchanged, on the window surface |
| Content top bar | 4 dp top padding inside the pane (12 dp from the window's top, the rail's top padding), so its 48 dp row and the sidebar's top row share their centre, 36 dp from the top |
| Content scrollbar | overlay, inside the pane: 4 dp from its end, track ends 28 dp above its bottom (clear of the corner) |
| Resize handle | centred in the gap, 6 dp inside the rail's edge; zone, hover fade and pill as above |
| Compact (< 600 dp) | no pane: content full screen on `surface`, the sidebar is the modal drawer (unchanged) |
| Medium (600–840 dp) | the pane as on desktop (docked rail, expanded or collapsed) |
| Web | the same as desktop |

**Colours inside the pane** (`ContentPaneTheme`, a colour scheme for the pane's content):
- `surface` and `background` are the pane tone, so whatever paints `surface` (bars, `Surface` defaults) matches the pane.
- **Light:** nothing else changes. The pane (T100) is just above the old page (`surface`, T98); every container is below it as before.
- **Dark:** the pane (T17) is far above the old page (T6). Unchanged, the components' tones would sink into it: database rows, property rows and the type editor's open rows (`surfaceContainerHigh`) would vanish, and blocks and menus on `surfaceContainer`/`Low` would look darker than the page. So the whole surface ladder is **lifted by the pane's step** (pane − `surface`, ≈ 11 L*), hue and chroma kept: `Lowest` T4 → 15, `Low` 10 → 21, `Container` 12 → 23, `High` 17 → 28, `Highest` 22 → 33, `Dim`/`Bright` likewise. Every distance the components were designed with stays. This matches variant A, whose items in a dark pane are `surfaceContainerHighest` (T22): the same lift applied to `Low`. It works with dynamic colour too.
- Popups opened from the pane (menus, popovers, pickers, the database dialogs) inherit the lifted scheme: in dark they sit at T23–28 above the T17 pane, so they read as raised. Dialogs opened by the shell itself (rename, move, trash, sync) keep the window's scheme.
- Unaffected: the search overlay (drawn over the whole window with its scrim), snackbars (vibrant container colours, ui-snackbar.md; at the bottom centre of the pane), the banner (`secondaryContainer`).

Measured (`ContentPaneLayoutTest`, density 1): pane start = rail width (288 / 96 dp), margins 8 / 8 / 8 dp by bounds and by pixels, corners 28 dp (± 1.7 dp, one pixel on the diagonal), top bar centre = sidebar toggle centre = 36 dp (plain and account identity), handle centre 282 dp at a 288 dp rail, no pane at 412 dp.

## Tree row

Each row is a **split button**: a leading segment and a trailing segment.

| Property | Value |
|---|---|
| Row height | 40 dp (pointer devices), 48 dp (touch) |
| Vertical gap between rows | 2 dp (1 dp margin above and below) |
| Indentation | 16 dp per depth level, applied as **start margin of the whole row**, so the selection indicator shifts and narrows with depth |
| Leading segment padding | 12 dp start (constant at every depth), 12 dp end |
| Page icon | 20 dp, `onSurfaceVariant`. Filled variant when selected. 8 dp gap to the label |
| Label | 14 sp medium (labelLarge), single line, ellipsis |
| Outer corners | height / 2 (fully round) |
| Inner corners (facing the other segment) | 4 dp at rest, 8 dp hovered/focused, 12 dp pressed (split-button spec), animated |
| Gap between segments | 2 dp |

### Leading segment
- Contains the page icon and label. Click/tap opens the page.
- Hover: state layer (`onSurface` at 8 %).
- Selected (current page): `secondaryContainer` background, `onSecondaryContainer` content. Applies to **both** segments.

### Trailing segment
- Contains, from start to end:
  - **Extras** (+ "Add subpage", ⋯ "More"), hidden at width 0 until revealed.
  - The **chevron**, only if the page has subpages.
- Each of the three is a 32 dp button with a **circular 28 dp state layer** (same hover for all three, inset so it has padding).
- **Split vs. not split:**
  - A row is drawn as a split button (two segments, 2 dp gap, small inner corners) when it has a chevron **or** its extras are revealed.
  - Otherwise the leading segment is a single full pill. The selected leaf row is therefore one pill until hovered.
- **Chevron:**
  - Icon size 20 dp. It points down when collapsed and up when expanded, by rotating 180° around its own visual center (no vertical drift).
  - **Expanded:** the trailing segment becomes a full circle (all corners height/2, min width = height). The chevron is exactly centered.
  - **Collapsed:** split shape with 4 dp inner corners. The chevron is offset −1 dp horizontally (optical centering, split-button spec).
- **Reveal:**
  - **Pointer:** the extras expand on row hover or when focus is within the row; the trailing segment grows to the start.
  - **Touch:** the selected row always shows its extras. Long-press on any row opens the "More" menu (kept, user decision 2026-11-18; long-press and move without lifting drags, see "Drag and drop").
- "More" menu: select, rename, move to…, pin/unpin, delete (to trash). It's an M3 Expressive vertical menu (see "Menus"). **Select** (2026-11-18) starts multiselect with that page picked (see "Multiselect").
- **Trash** row at the end of the Pages section (see "Trash" below).

## Typography

- App font: **Inter** 4.1 (static cuts 400, 500, 600, 700 from the official rsms/inter release, SIL OFL 1.1), bundled as Compose resources and used for every M3 type style (sizes, weights, line heights and tracking stay M3's). JetBrains Mono stays the monospace font.
- The web build preloads the four Inter faces before the first frame (no fallback-font flash).
- Page title (content area): 32 sp / 40 sp, **SemiBold (600)**.

## Menus

- The "More" menu is `HikiMenu`, a port of the user's M3 Expressive vertical menu from the Moonlight project, the one menu implementation of the app (the formatting bar's menus use it too). **User decision 2026-11-14:** menus follow the [M3 vertical menu spec](https://m3.material.io/components/menus/specs), superseding the standard colours: groups 2 dp apart with 16 dp outer and 8 dp inner corners, 48 dp items with 12 dp padding and 4 dp corners (12 dp when selected/hovered), 20 dp icons 8 dp from the label, max width 280 dp, flat state layer. Colours: **vibrant** by default (`tertiaryContainer`, content `onTertiaryContainer`, selected `tertiary` / `onTertiary`); the local setting `ui.colorStyle` = `standard` switches every menu and the formatting bar to the standard colours (`surfaceContainerLow`, selected `tertiaryContainer`), see [ui-formatting-bar.md](ui-formatting-bar.md) "Colours". Groups: (Select, Rename F2, Move to…, Pin/Unpin) and (Move to trash Del), "Move to trash" a danger item in `error` (user decision 2026-11-15; see [ui-formatting-bar.md](ui-formatting-bar.md) "Danger items").
- **User decision 2026-11-14 (padding):** the padding around the items is 4 dp on all sides, so the gap between the container's edge and an item's highlight is the same at the top, bottom and sides (the spec diagram's 2 dp top/bottom looked thinner; measured in the web build at 1×: 2 px top vs 4 px sides before, 4 px all round after). Items at a group's ends get corners concentric with the group's (12 dp at the menu's top and bottom, 4 dp next to another group).
- A **right-click** on a row opens "More" at the pointer (top-left corner at the pointer, flipped when it does not fit); the `…` button, a long press (touch) and the keyboard open it below the trailing segment.
- Opened from the keyboard (Shift+F10 / menu key) it focuses the first item; ↑/↓ move between items, Enter activates, Escape closes and returns focus to the row.

## Motion

- Width, corner shape, chevron rotation, chevron offset and rail width: `MaterialTheme.motionScheme.fastSpatialSpec()`.
- Colors, state layers, and the fade of scrollbars and the resize handle: `MaterialTheme.motionScheme.fastEffectsSpec()`.
- Requires `MotionScheme.expressive()` in the theme.

## Keyboard and accessibility

- The tree is focusable.
  - **↑/↓** move between rows.
  - **→** expands, or moves to the first child.
  - **←** collapses, or moves to the parent.
  - **Enter** opens the page.
  - **F2** renames.
  - **Delete** sends the page to the trash, with an undo snackbar (pages with subpages: the delete dialog first).
  - **Shift+F10 / context-menu key** opens "More".
  - Multiselect and moving (2026-11-18, "Multiselect"): **Shift+↑/↓** extend the selection from the anchor, **Ctrl/⌘+Space** toggles the focused row, **Ctrl/⌘+A** picks every visible Pages row, **Esc** cancels a drag, else clears the selection, **Delete/Backspace** trash the selection, **M** opens Move to… for the selection or the focused row, **Alt+Shift+↑/↓** reorder among siblings and **Alt+Shift+→/←** indent into the previous sibling (as its last subpage) / outdent to right after the parent (the selection's roots as a block, all under one parent; one undo step each with a snackbar).
- Semantics:
  - Each row exposes its role, its expanded/collapsed state, its level, and a selected state.
  - Icon buttons have content descriptions.
- Focus is visible (M3 focus indicator).

## State

- Expanded/collapsed per page is **local UI state** (per device, persisted locally), not synced.
- **Revealed path** (roadmap "Dont Force Expand on Subpage Open", 2026-12-04): the open page is always visible, but opening, creating or navigating to it never expands anything. A collapsed ancestor of the open page stays collapsed (chevron down) and shows only its child on the direct line to the open page, plus a small "+N" (`labelSmall`, `onSurfaceVariant` at 80 %) after its title for the subpages it hides; the state description says "collapsed, N subpages hidden, level L". Collapsing an ancestor of the open page goes back to this view; expanding shows every child. The revealed line is derived from the open page (`flattenSidebar(activePageId)`), never stored in `sidebar.expandedPages`, so it disappears when another page opens. "Add subpage" no longer expands the parent.
- Rail expanded/collapsed and width: local, persisted.
- Pinned pages: synced later (needs an operation kind). For now, a local list per device, persisted like the settings (`TEMPORARY`).
- How and where these are stored: "Local data (M2.5)" below.

## Open (decide during implementation, document the choice)

- FAB target: top-level page vs. sibling/child of the current page.
- ~~Drag-and-drop reordering/moving in the tree (M4, after the basic tree).~~ Built 2026-11-18, see "Drag and drop".

## Multiselect

Approved mockup: `mockups/sidebar-multiselect/index.html` (sections 1–4, 6), decisions of 2026-11-18. Code: `sidebar/SidebarSelection.kt` (model), `sidebar/BulkPageRules.kt` (bulk rules), `sidebar/SidebarMultiselect.kt` (state, toolbar, drag preview), `sidebar/ExpandedSidebar.kt` (gestures, keys), `shell/BulkPageDialogs.kt`, `shell/AppShell.kt` (actions, snackbars). Tests: `commonTest/.../sidebar/SidebarMultiselectTest.kt`, `jvmTest/.../shell/SidebarMultiselectUiTest.kt`, `jvmTest/.../data/StorePageTreeStoreTest.kt`.

- **Selection is a state on top of the tree**, separate from the open page. A plain click still opens the page (and ends selecting). **Pointer:** Ctrl/⌘-click toggles a row (it becomes the anchor), Shift-click picks the visible rows from the anchor (else the open page) to the clicked row, Ctrl/⌘+Shift-click adds that range. Collapsed subpages are never picked as rows (they travel with their parent). **Touch:** long-press keeps opening "More"; its **Select** entry starts selecting; while selecting, taps pick and unpick (the chevron still expands) and unpicked rows show an empty circle (`radio_button_unchecked`). Leaving: × in the toolbar, Esc, a plain click on a row, a click on empty rail space, or unpicking the last row. Picks that leave the tree (trashed, moved away elsewhere) are dropped.
- **Picked rows:** `primaryContainer` with `onPrimaryContainer` content and a filled `check_circle` in place of the page icon; the open page keeps `secondaryContainer`, so "open" and "picked" never look alike (an open page that is picked shows as picked). No hover extras while selecting. Semantics: selected, state "selected, 2 of 9 selected, level 1"; custom action Select/Unselect.
- **Toolbar:** the app's vibrant floating toolbar (48 dp, `tertiaryContainer` / `onTertiaryContainer`, elevation 3, full corners) floating over the user row (slides up with `fastSpatialSpec`, hidden while dragging): × "Clear selection (Esc)", "N selected", **Move to…** (`drive_file_move`, "Move N pages to… (M)"), **Pin/Unpin** (`keep`; Unpin when every pick is pinned), **Move to trash** (`delete` in `error`, like the menu's danger item; "Move N pages to trash (Del)"). Tooltips name the shortcut. A button no pick allows is disabled (38 %) with the reason as its tooltip ("Needs edit access to move “Budget”").
- **Roots (decision 3):** actions use the selection's roots (picks without a picked ancestor). **Move:** the roots move; picked descendants keep their place under their moved parent (structure preserved). **Delete:** pages are trashed top-down in tree order as one undo group: a page going "With subpages" takes its picked descendants along; a flattened page's subpages move up first, then the picked ones among them are trashed too, each with its own choice.
- **Delete dialog, variant B (decision 2):** only when a deletable pick has subpages (also for Delete/Backspace and a drop on Trash). Icon `delete` (24 dp, the dialog's `secondary`), title "Delete N pages?", body "K of them have subpages. Move their subpages to the trash too, or flatten: only the page goes to the trash and its subpages move up to its place." **Apply to all** (when more than one row can choose) with a connected button group showing the common choice (neither pressed when mixed), then one row per page with subpages: page icon (`onSurfaceVariant`), title (`onSurface`), "N subpages" (`onSurfaceVariant`) and its own connected group **With subpages / Flatten** (M3 ToggleButtons as the share dialog's groups: unselected `surfaceContainerHighest` / `onSurfaceVariant`, selected `secondary` / `onSecondary`, with a check). Default With subpages. A row carried by an ancestor's With subpages shows "Goes with “Projects”" and no choice; Flatten is off where the subpages couldn't move up ("Flatten needs edit access to its parent"). A line names the picks without subpages. Actions Cancel, **Move to trash** (filled tonal, focused). Snackbar "N pages moved to trash" (", some subpages kept" with a flatten) · Undo (one undo group).
- **Move to…** for a selection: today's dialog, "Move N pages to…": the roots' subtrees are not offered, nor pages the user can't add subpages to; the current parent (or Top level) is left out when all roots share it. Choosing moves (one undo group, `page.move` only), snackbar "N pages moved to “Projects”" · Undo.
- **Access (decision 4):** the action runs on the picks the user may change and says first which are skipped and why, at the top of the dialog or at the start of the snackbar: "2 of 5 are skipped: you don't have edit access to them." / "… to all of their subpages." Rules are the access policy's (accounts.md A20, `AccessPolicy` from the session's replica; the sidebar asks only about pages it shows): moving needs Edit on the page and on the new parent (top level: `CreateTopLevel`); trashing needs Edit on the page **and on all of its (visible) subpages**. (The mockup said "Full access"; A20 asks Edit for `page.move`/`page.delete`, so the client follows A20. Full stays the rule for Delete forever.)
- **Undo:** every bulk action is one undo group (Ctrl+Z, the snackbar's Undo). No new operation kinds: bulk moves are `page.move`, bulk trash `page.move` + `page.delete` (chunked by `MAX_CHANGES_PER_OPERATION`, later chunks `ContinuePrevious`). Pins stay local (not in the history).

## Drag and drop

Approved mockup section 5, decisions of 2026-11-18. **Pointer:** press and move 4 dp. **Touch:** long-press (which also opens "More") and move without lifting; the menu closes when the drag starts. Dragging a picked row drags the whole selection; an unpicked row drags only itself. The source rows stay at 38 %; the toolbar hides; Esc (focus in the tree) cancels.

- **Preview:** the grabbed row lifted (`surfaceContainerHighest`, elevation 4) beside the pointer (above the finger on touch), with an M3 large badge counting the pages; a refused drop fades it and shows `block`. Below it a tooltip says what the drop does ("Move into “Roadmap”", "Move 3 pages to trash", "Pin", "Insert 2 links") or why not.
- **Targets:** the middle half of a page row drops **into** it (2 dp `primary` outline; the pages become its last subpages, in tree order; it expands). The top and bottom quarters drop **between** rows: a 2 dp `primary` insertion line with a dot, indented to the level, labelled "In “Projects”" or "Top level"; the pointer's horizontal position picks among the levels that are real there (from the row below's level to the row above's, or its first-subpage level). Below the last row: the end of the tree. **Trash** row: move to trash (the B dialog if subpages are involved). **Pinned** section: pins (no move). **The open page's editor** (wide layout): links to the dragged pages, in tree order, at the drop position (the editor's page-link markdown `[Title](hiki:page/…)`, as the `[[` picker inserts; one undo step in the page's history).
- **Forbidden:** into a dragged page or its own subpages ("Can’t move “Projects” into its own subpage"), onto "Shared with me", under a page the user can't edit ("Can’t add subpages to “Vendors”: view only"), the top level without `CreateTopLevel`, other workspaces (the rail shows one workspace), the editor of a view-only page.
- **Auto-expand:** hovering a collapsed page with subpages as an into-target for 600 ms expands it; it collapses again unless the drop went into it or below it. **Auto-scroll:** within 48 dp of the Pages list's top or bottom edge, up to 12 dp per frame, faster closer to the edge.

## Implementation notes

Implemented 2026-11-13 in `app/src/commonMain/kotlin/io/hiki/app/` (`sidebar/`, `shell/`, `icons/`, `theme/`, `ui/menu/`); polished after the user's review the same day (font, title weight, pinned section, scrollbars, resize handle, header alignment, menu).

### Decisions

- **FAB target: a sibling directly after the current page** (top level when no page is open). The three "new page" entry points then do three different things: the FAB creates next to where you are, the row's `+` creates a child, and the `+` next to "Pages" creates at the end of the top level. New pages are opened immediately; the parent is expanded when needed.
- **Rename and Move to…** use M3 dialogs (`AlertDialog`): rename pre-selects the title, Enter confirms; "Move to…" lists the possible parents (the page's own subtree and its current parent are excluded) plus "Top level". Delete moves the page to the trash at once and shows a snackbar with Undo (in the content area, so it never covers the FAB).
- **Pinned rows never show the selection** (as in the mockup); the current page is highlighted in the tree.
- **Search** (`Ctrl+K`): the button opens global search, see [ui-search.md](ui-search.md) (M4, 2026-11-14).
- **Pointer vs. touch** is decided once per device: Android = touch, web = touch when `(pointer: coarse)` matches, desktop = pointer. The compact modal always uses touch metrics. Long-press opens "More" only in touch mode. On touch the lists show only the scroll indicator while scrolling.
- **Row gap:** 2 dp (42 dp pitch), confirmed by the user 2026-11-13 (the mockup renders 1 px because its CSS margins collapse).
- **Header `+` alignment:** the trailing column is not one x position: a collapsed chevron's centre is 19 dp from the row's end (2 dp segment padding + 16 dp + 1 dp optical offset), an expanded chevron's 20 dp (its segment is a centred 40 dp circle), a leaf's "More" 18 dp. The header `+` uses 19 dp, so it is pixel-exact with collapsed chevrons and within 1 dp of the others (measured in the web build: `+` and collapsed chevrons at x = 257 px, expanded chevrons 256 px, at 1×).
- **Pinned cap:** 40 % of the height below the top row (rows only; the header stays). With the default 40 dp rows that is about 7 rows in an 800 dp window. "Pages" always keeps the larger part of the rail.
- **Resize handle:** CMP 1.13 ships `androidx.compose.material3.VerticalDragHandle` (in material3, no adaptive dependency needed); it is used as is for the visuals. Its 48 dp minimum touch target is turned off (it would cover rail content) because input comes from the resize zone, which observes the pointer in the initial pass at the shell level and emits `DragInteraction`s to the handle from the press on (so pressed and dragged look the same: 6 × 52 dp, overriding the M3 default 12 × 52 dp).

### Components

- Theme: `MaterialExpressiveTheme` with `MotionScheme.expressive()`; light = `expressiveLightColorScheme()`, dark = `darkColorScheme()` (the baseline colours of the mockup).
- Collapsed rail items: stock `WideNavigationRailItem` (`railExpanded = false`). Compact window: stock `ModalWideNavigationRail` (`hideOnCollapse = true`) opened from a `TopAppBar`. FAB: stock `FloatingActionButton`. "More": `HikiMenu` (`ui/menu/HikiMenu.kt`, see "Menus"). Resize handle: stock `VerticalDragHandle` (`shell/RailResize.kt`). Scroll areas, scrollbars and the touch indicator: `sidebar/SidebarScrollArea.kt`. Top-row buttons: `IconButton` sized to 48 dp.
- The docked rail is a custom container, not `WideNavigationRail`: the stock rail caps its width at 360 dp (the spec allows up to 480 dp), animates with the default (not fast) spatial spec, and measures its children as a list of rail items. The container animates its width with `fastSpatialSpec()` and lays the content out at its final width, clipped while animating (rows do not re-wrap on every frame).
- Tree rows (`TreeRow.kt`) are custom split buttons: `SplitButtonDefaults.LeadingButton`/`TrailingButton` have fixed sizes and colours per button size and no concept of extras growing out of the trailing segment. The gap uses `SplitButtonDefaults.Spacing` (2 dp). Corners, extras width, gap, chevron rotation and offset use `fastSpatialSpec()`; colours and state layers `fastEffectsSpec()`. State layers: hover 8 %, focus 10 %, press 10 % (trailing buttons 12 %, as in the mockup); no ripple.
- Inter rendering is covered by a headless desktop test (`app/src/jvmTest/.../InterFontRenderTest.kt`: the theme's family is Inter, it differs from the default sans, the four weights are distinct faces).
- Pure logic with unit tests (`app/src/commonTest`): tree flattening with expansion state (`SidebarRows.kt`), the keyboard model (`TreeKeyboardNavigation.kt`), split/reveal derivation (`TreeRowAppearance.kt`), tree edits and controller actions. Run with `./gradlew :app:jvmTest`.

### Icons

Material Symbols Rounded (weight 400, grade 0, optical size 20, i.e. exactly the mockup's font settings) as `ImageVector`s generated from Google's official SVGs (`icons/MaterialSymbols.kt`, Apache License 2.0, copy in `app/licenses/material-symbols-LICENSE.txt`). Vectors in code render synchronously on all three platforms (web has no system fonts, and resources load asynchronously there, which would make icons pop in), and only the glyphs used are shipped. The chevron is the mockup's own stroked path (`M6 8l4 4l4-4`), whose bounding box is centred on the icon, so rotating the icon by 180° turns it around its visual centre without vertical drift.

### Keyboard and accessibility

- The tree is one Tab stop (roving focus): Tab enters on the last focused row, else the current page's row. ↑/↓, Home/End, →/←, Enter, F2, Delete, Shift+F10 / context-menu key as specified. Trailing buttons are not Tab stops (their actions are on the keyboard model and in "More").
- Focus indicator: 2 dp `secondary` outline inside the leading segment plus the focus state layer (drawn inside so the 2 dp row gap does not clip it).
- Semantics: rows expose a click action ("Open"), `selected`, expand/collapse actions and a state description such as "expanded, level 2", plus custom actions "Add subpage" and "More options". Compose has no tree/tree-item role, so the role is approximated this way; the list exposes `CollectionInfo`.

### Differences from the mockup (deliberate or not yet resolved)

- **Row gap:** the mockup renders 1 px (its CSS margins collapse); the app uses the spec's 2 dp (decided, see above).
- Fonts: the mockup uses Roboto Flex; the app uses Inter (decided 2026-11-13), so text metrics differ from the mockup.
- Pinned section and scrollbars: in the mockup everything scrolls together and the scrollbar is the browser's; the app keeps "Pinned" fixed and uses hover-only scrollbars flush with the rail edge (user review 2026-11-13).
- Collapsed rail: stock M3 item colours (the selected label uses the M3 active label colour; the mockup leaves it `onSurfaceVariant`) and M3's 0.5 sp label tracking. Spacing between items is 10 dp so the pitch matches the mockup's 62 px.
- Resize handle: the M3 drag-handle pill near the edge instead of the mockup's full-height highlight; only while the rail is expanded (in the mockup it highlights in the collapsed rail too, but does nothing).
- Content area: the mockup's explanatory note is not shown; the top app bar in the compact window shows the page title.

## Dialog buttons

Decided by the user 2026-11-13, for **all** Hiki dialogs (rename, move to…, delete with subpages, undo conflict, trash, and any later ones): the **confirming action is a `FilledTonalButton`** (M3 Expressive shape and colours, default `secondaryContainer`); dismissive and alternative actions (Cancel, Flatten, the per-item Restore in the trash list) stay **`TextButton`**s. This is a deliberate deviation from the M3 dialog spec, which uses text buttons for all dialog actions. Order is unchanged (confirming action closest to the trailing edge) and the confirming action keeps the initial focus, so **Enter** confirms. "Move to…" has no confirming button (choosing a target moves the page), only Cancel.

## Delete dialog

Implemented 2026-11-13 (`shell/PageTreeDialogs.kt`, `DeletePageDialog`). Decision: docs/operations.md §6.6.

- "Move to trash" (menu or Delete) on a page **with subpages** opens an M3 `AlertDialog`: icon `delete` (24 dp), title **Delete “<title>”?**, body "This page has N subpages. Move them to the trash too, or flatten: only this page goes to the trash and its subpages move up to its place." (N counts all descendants.)
- Actions, start to end: **Cancel**, **Flatten**, **Move to trash with subpages**.
- **Button hierarchy (decided, see "Dialog buttons" below):** the confirming action is a `FilledTonalButton`, Flatten and Cancel are text buttons. The confirming action is **Move to trash with subpages**: it is what the user asked for and matches what Delete does for leaf pages. Flatten is the alternative next to it. **No error colours:** M3 reserves error styling for errors, not destructive actions, and both actions are reversible (Undo snackbar, Ctrl+Z, Trash).
- Keyboard: the default button has focus when the dialog opens, so **Enter** moves the page with its subpages to the trash; Tab cycles through the three buttons (focus stays in the dialog); **Escape** or a click on the scrim cancels.
- Pages **without** subpages go to the trash directly (no dialog), with the undo snackbar as before.
- **Flatten:** core's `PageTreeEdits.flatten`, one undo group `[page.move(child₁, parent, position₁), …, page.move(childₙ, …), page.delete(page)]` with positions right after the deleted page and before its next sibling, so the children end up exactly in the page's place, in their order (grandchildren stay with their parents; more than 499 subpages are chunked into several operations of the same group). Undo restores the page and moves the children back; redo flattens again. The snackbar says "“X” moved to trash, subpages kept".
- The snackbar's Undo goes through the undo stack (same as Ctrl+Z). A newer snackbar, an undo/redo or a restore dismisses the previous snackbar, so its Undo always refers to the newest change.

## Undo-conflict dialog

Implemented 2026-11-13 (`HistoryConflictDialog`; model `sidebar/PageTreeHistory.kt`). Decision: docs/operations.md §4.

- **Ctrl+Z / Cmd+Z** undoes, **Ctrl+Shift+Z / Cmd+Shift+Z** (and Ctrl+Y) redoes the page-tree history (create, rename, move, trash, flatten, restore; pin/unpin are not operations yet and are not in the history). They work window-wide, whatever has focus, and also through the Undo and Redo buttons (see "Undo and redo buttons").
- If a precondition fails, nothing is applied and an M3 `AlertDialog` opens: icon `sync_problem` (24 dp), title **Changed on another device**, one line per change, e.g. "“Design” was renamed to “Design (remote)” on another device after your change." (also: was moved / was moved to the trash / was restored from the trash / "was changed on another device after your change and can't be put back where it was" when the undo would now be rejected, e.g. a move back that would create a cycle; Undo anyway leaves such changes out), then "Undo anyway applies your undo regardless. You can redo it afterwards." Actions **Cancel** (text button) and **Undo anyway** (filled tonal button; confirming action last and focused, so **Enter** = Undo anyway, **Escape** = Cancel). Redo conflicts read "Redo anyway" / "after you undid your change".
- **Undo anyway** applies the group ignoring the preconditions; the values it overwrites become the redo entry, so Ctrl+Shift+Z brings the other device's change back. When the other device already made the undo's change (e.g. it trashed the page you had restored), there is nothing to write, but the redo entry still puts your value back (core: `alreadyInPlaceMirror`), so Undo anyway is never a dead end. **Cancel** keeps the group on the stack unchanged.
- UI ↔ core mapping (`data/StorePageTreeStore.kt`): `PageTreeHistory.undo()/redo()` → core `UndoManager.undo/redo(UndoScope.Workspace, store.stateView, …)` → `HistoryOutcome.Applied | Conflict(HistoryConflict) | Nothing`. `HistoryConflict(direction, changes, groupSerial)`: `groupSerial` is core's `groupId`; each `ConflictedEntity` becomes a `RemoteChange(pageId, titleAtLocalChange, aspect, newTitle)` (Title → Title with the current title, Position → Position, DeletedState → Trashed or Restored by the page's current state, NotApplicable → NoLongerApplicable; `titleAtLocalChange` comes from the group's `PageTitleIs` precondition when it has one). `applyAnyway(conflict)` = `UndoManager.force`; a stale conflict (the group is no longer on top) applies nothing.
- **Preconditions** are core's (operations.md §4): e.g. undoing a rename conflicts if the title changed since, undoing a delete if the page was restored meanwhile; a rename does not block undoing a delete.
- **Debug (TEMPORARY, kept until two-device testing has fully replaced it):** **Ctrl+Shift+Alt+D** renames the open page, and the "More" menu's **Debug: simulate remote edit** (own group at the end) renames that row's page, to "<title> (remote)" as another device would. It never does anything but that rename (before 2026-11-14 it picked its change from the newest undo group, so after a restore or a redo of an undone creation it trashed the page). With sync, the rename is pushed to the server as one operation of a fresh random device id and comes back through the pull as a confirmed operation of that device, exactly like a real remote edit: stored once, never in this device's outbox, never in the undo history, and neither undo stack is touched. Local only (no server, so no other device), it goes through the local writer and is not recorded for undo (proposed — for user review). If nothing was renamed (no page open, server unreachable) a snackbar says so. Opening the row's More menu is a press in the sidebar, which switches undo to the page tree; the debug action puts back the area from before that press, so the undo buttons keep showing the history they showed (proposed — for user review). Any undo group that touches the renamed page's title now conflicts: a page-tree rename, or (since the inline title) a title edit in the page's own history. A real second device is available for testing (the desktop app and a browser on the desktop's embedded server, see README "Two-device sync").

## Trash

Implemented 2026-11-13 (`sidebar/TrashRow.kt`, `TrashDialog`). Decisions: docs/operations.md §6.6.

- **Row:** "Trash" after the last tree row, inside the scrolling Pages section (8 dp gap above). Same shape and metrics as a tree row (full pill, 40/48 dp, 12 dp start padding, 20 dp `delete` icon, 8 dp gap, labelLarge), visually secondary: label `onSurfaceVariant`, no chevron or extras, never selected. **Count:** the number of trash entries as trailing text (labelLarge, `onSurfaceVariant`), like an M3 navigation drawer item's badge label; nothing when empty. Its own Tab stop (not part of the tree's roving focus); Enter/Space opens. Semantics: button, "Trash, N pages".
- **View: an M3 dialog** (not a side sheet): the app's other page-tree pickers (Move to…) are dialogs; a dialog is modal (no tree edits underneath while restoring, focus trapped), works the same in the compact window, and stock material3 for Compose has no side sheet. Title **Trash**, action **Done** (filled tonal button, focused, Enter closes; Escape closes).
- **List:** the tops of deleted subtrees, newest first. Each item: page icon, title (bodyLarge), supporting text (bodyMedium, `onSurfaceVariant`) "In “Parent” · N subpages · Deleted 5 min ago" (relative time: just now, N min, N h, yesterday, N days), and a trailing text button **Restore**, which puts the page with its subtree back at its original parent and index (undoable). If the original parent is itself in the trash, the supporting text says "“Parent” is in the trash too" and the button is **Restore to top level** (end of the top level). Restoring keeps the dialog open.
- **Delete forever** per entry and **Empty trash** below the list (built 2026-11-18, accounts.md "Trash purging"), each behind a confirmation dialog: "Delete “Plan” forever?" / "Empty trash?", "… will be deleted permanently. You can't undo this.", FilledTonalButton to confirm, Cancel (TextButton, the default).
- **Empty state** (M3 content guidance: say what this place is for, briefly): `delete` icon, "Trash is empty", "Pages you delete appear here, so you can restore them."

### Model

- `PageTreeStore` has `trash: StateFlow<List<TrashEntry>>`, `moveToTrash(pageId, DeleteMode.WithSubpages | Flatten)`, `restoreFromTrash(pageId, toTopLevel)`, the `PageTreeHistory` methods and the TEMPORARY `simulateRemoteEdit(pageId)` (a rename only). `TrashEntry(node, originalPosition, deletedAtEpochMillis)`.
- With the store (M2.5) the trash is core's (operations.md §6.6): the tops of deleted subtrees (`Trash.trashRoots`), each with its non-deleted subpages; `deletedAtEpochMillis` is the page's `deletedAt`; `originalPosition` is its parent and where it lands among the live siblings. A subpage deleted before its parent is hidden inside the parent's entry until the parent is restored (then it is a trash entry of its own again), so "Restore to top level" only appears in that rare state. Restoring in place is `page.restore(pageId)` (the page keeps its parent and position); "Restore to top level" appends after the last top-level page.
- `InMemoryPageTreeStore` (tests and previews only) keeps the tree and the trash in one state and records inverses computed from the state before. Its preconditions are stricter than core's (any change of title, position or trash state of a touched page conflicts).
- Tests: `app/src/commonTest/.../sidebar/TrashAndHistoryTest.kt` (in-memory model), `app/src/jvmTest/.../data/StorePageTreeStoreTest.kt` (the store-backed tree over a real SQLite store) and `.../shell/PageTreeDialogTextTest.kt` (dialog texts).

## Local data (M2.5)

Implemented 2026-11-13 (`app/src/commonMain/.../data/`, platform entry points). The sidebar runs on the real local store; since M3 the store also syncs (indicator, dialogs and per-platform setup: [ui-sync.md](ui-sync.md)).

- **Store:** each platform opens its `HikiStore` (desktop: `client.db` in `$XDG_DATA_HOME/hiki`, fallback `~/.local/share/hiki`; web: SQLite-Wasm in a worker on OPFS; Android: the app's database directory) and wraps it in a `HikiSession`: the store, `StorePageTreeStore` (the sidebar's `PageTreeStore`), the local settings and the `SidebarController`. Android keeps one session per process (survives rotation; undo history included). Opening failures (database from a newer Hiki, damaged database) show a full-window message.
- **Every action is an operation:** create, rename, move, delete (with subpages or flatten), restore and undo/redo become core changes written by the store's `LocalOperationWriter` and recorded in core's `UndoManager` (workspace scope). The tree updates when the write is committed (milliseconds); a rebase (M3) reloads the pages. The undo history is in memory: it starts empty after a restart.
- **Welcome pages:** an empty database (no pages at all, not even in the trash) gets a small tree through one ordinary operation, not recorded in the undo history (with sync: only if the workspace is still empty after the device's first sync, so a second device does not add a second welcome tree): "Welcome to Hiki" (Getting started, Keyboard shortcuts), "Start" (renamed from "Inbox" 2026-11-27 so it no longer clashes with the Inbox row; new workspaces only), "Projects" (First project). The mockup's demo tree is gone.
- **Local settings** (per device, never synced): expanded pages, rail expanded/collapsed, rail width, the last opened page (reopened at start if it still exists) and the TEMPORARY pin list. Desktop: `ui-settings.properties` next to `client.db` (rewritten atomically on each change); web: `localStorage` (keys `hiki.…`, every access in try/catch, so a blocked storage only loses the settings); Android: SharedPreferences `hiki-ui-settings`.
- **Workspace name:** "My workspace" (TEMPORARY until workspaces/accounts exist).
- **Storage warning:** shown once as a snackbar only when the data is lost on reload (web without OPFS). The browser refusing `navigator.storage.persist()` is not shown: browsers refuse it to most sites, the data is still saved, and a snackbar on every start would be noise.
- **Flush** (operations.md §5.3; today all edits go straight to the writer, so flushing is the store's drain): desktop window close flushes and closes the database, waiting at most 2 s; Android flushes on `onPause` and `onStop`; web flushes on `visibilitychange` → hidden and `pagehide`, and `beforeunload` asks for confirmation only while writes are queued.

### Second tab (web)

Only the tab holding the Web Lock opens the database (operations.md §5.4). Full-window empty states (`FullWindowMessage`: `headlineSmall` title, `bodyMedium` `onSurfaceVariant` line, one filled `Button`, centred on `surface`, max 400 dp wide):

- A second tab: **Hiki is open in another tab** / "Hiki can be used in one tab at a time." / **Use here**.
- The tab that handed the database over: **Opened in another tab** / "Hiki is now being used in another tab." / **Use here** (takes it back).
- While the lock changes hands: the empty `surface`, as while opening.
- **Handover** (M3, storage fix 3b8e5ce): the tab that hands over closes its database, which releases the OPFS pool, and shows "Opened in another tab" without reloading; the new owner opens the same database (the storage worker waits up to ~5 s for the handles). The M2.5 TEMPORARY reload-and-retry workaround is gone. Verified 2026-11-13 in the built-in browser with two tabs, both directions: pages kept.
- **Storage in use:** if the database still cannot be opened (another tab or window holds it, or the browser refuses access), the storage throws instead of silently using memory, and the tab shows **Hiki's storage is in use** / "Another Hiki tab or window is still using this browser's storage for Hiki, or the browser refused access. Close other Hiki tabs, then try again." / **Try again** (same `FullWindowMessage`).

## Undo and redo buttons

Implemented 2026-11-13 (`shell/UndoRedoButtons.kt`, `shell/ShellShortcuts.kt`).

- **Wide windows:** the content area has a top bar: the open page's breadcrumbs on the start side (40 dp inset, aligned with the title; ~~8 dp~~ 4 dp inside the content pane above a 48 dp row, i.e. 12 dp from the window's top, on the sidebar's top row: see "Content pane"), the sync indicator ([ui-sync.md](ui-sync.md)) and the **Undo** and **Redo** buttons on the end side (end inset 4 dp, as in M3 top app bars). The page title follows directly below the bar. **Compact windows:** the same buttons are the top app bar's actions.
- Stock M3 `IconButton`s with 24 dp Material Symbols `undo` / `redo` (optical size 24) and M3 plain tooltips: "Undo (Ctrl+Z)", "Redo (Ctrl+Shift+Z)" (macOS and Apple devices on web: ⌘Z, ⇧⌘Z).
- **Nothing to undo (or redo): the M3 disabled state** (38 % content opacity, not clickable). Decided: M3 uses the disabled state for actions that are temporarily unavailable, and every mainstream editor greys out undo/redo the same way; an enabled button that only explains "nothing to undo" would be a control that does nothing. The tooltip still names the shortcut.
- **Window-wide shortcuts:** desktop handles them in `Window(onPreviewKeyEvent)`, web in a capture-phase `keydown` listener on `window` (letters by `event.key`, falling back to `event.code` on non-Latin layouts; a used key is stopped before Compose sees it). Both go through `ShellShortcuts` to the shell, which ignores them while a dialog is open, so a dialog's text field keeps its own Ctrl+Z. A text field with its own undo (the editor, M5) can take the keys over with `claimTextUndo`/`releaseTextUndo`. Android (hardware keyboards) keeps the focus-based handler on the shell.
- **Why the shortcuts failed before:** they were an `onKeyEvent` on the shell's `Surface`, and Compose delivers key events only to the focused node and its ancestors. Whenever focus ended up on nothing (the focused row was deleted or moved by an action or an undo, the "More" menu's popup closed, or focus never reached the shell after start), Ctrl+Z went nowhere until something was focused again; clicking rows does not focus them. The window-level hooks do not depend on focus.
