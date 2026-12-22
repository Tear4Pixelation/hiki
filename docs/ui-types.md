# Types (type editor): UI spec

> Status: mockup approved by the user 2026-11-15 ("it seems good"). **Reference HTML: `Protiki/properties_types/types.html`** (for "Computed properties (2026-11-15)": `Protiki/databases/types.html`) (a frozen copy of `mockups/types.html`, served on 18733, which may keep changing). Open it in a browser; its switches' defaults are the approved design. This document is the hiki-side contract; where it and the HTML disagree, this document wins. UI implemented 2026-11-15 (see "Implementation notes"; T1–T5 still behind TEMPORARY stubs). Model: VISION.md §3; backend: [properties.md](properties.md); page-side UI: [ui-properties.md](ui-properties.md).

> **Menus and fonts in the mockup are approximations.** Menus: use the app's `HikiMenu` (see ui-properties.md and ui-sidebar.md "Menus"), not the mockup's CSS. Fonts: the app's Inter and its M3 type scale; page titles 32/40 sp SemiBold (ui-sidebar.md "Typography").

Values marked *(default)* were the mockup's first choice and the user didn't object; the rest were explicit user decisions.

## Backend work required: done (2026-11-15)

- [x] T1 description page · [x] T2 type summaries · [x] T3 `pagesOfType` · [x] T4 `previewRemoveProperty` · [x] T5
  `planDuplicateType` · [x] T6 name helpers. The exact API is in [properties.md §8](properties.md); the shapes below
  were proposals and differ in two places: T1 marks the page (`Page.descriptionOf`, page id
  `descriptionPageIdOf(typeId)`, change `type.createDescription`) instead of a field on the type, and T5 copies the
  description with a set-based `page.copyBlocks` (properties.md proposals 34–41).

**What the type editor's UI must respect in `hiki/app`** (all done, 2026-11-15: see "Implementation notes") (the storage reads already leave description pages out of
`loadAllPages()` and `searchPages`, so the sidebar tree, the trash, search and the `[[` picker need no change):
- Open the description in the block editor on `descriptionPageIdOf(typeId)`, and prepend
  `planDescriptionPage(typeId, store.loadTypeDescriptionPage(typeId))` to the first operation that writes a block;
  show its blocks even if the page row is marked deleted (only an undo of its creation does that).
- **`/page`, "Create page" from the link picker, and anything else that creates a subpage of the current page** must
  be disabled (or create a top-level page) in the description editor: apply rejects subpages of a description page.
- Do **not** route the type screen through the sidebar's `currentPageId` with the description page id:
  `HikiSession` records "Recent"/"Most visited" from it (`searchSettings.recordOpened` / `recordVisit`), and
  `settings.setLastOpenedPageId` would reopen a hidden page. The search lists filter by the tree index, so stray ids
  are not shown, but they would be stored.
- `PageEditing`'s `recentPageIds` (link-picker recency) is updated when an editor opens a page; skip it for the
  description page (harmless if not: the picker only ranks pages of the tree).
- `WelcomePages.seedIfEmpty` uses `loadAllPages()`: a workspace with only types still counts as empty (welcome pages are
  seeded); fine unless the app wants otherwise.
- `UnsavedChanges` shows block changes on a description page with the page title lookup (`page(…)`), which does not
  know description pages; TEMPORARY wording "A type was changed" covers the two new kinds.
- Backlinks do not exist yet; when built, leave description pages out as sources (or show the type).

## ⚠ Backend work required (the original request; implemented, see above)

**Most of the editor runs on what M6 already has** (`type.create/rename/delete`, `type.setIcon`, `property.create/rename/setValueType/setMayBeEmpty/setShareable/setDefault/setPreview/move/delete`, `planAddProperty`, `planRemoveProperty`, `planRetype` with its dry run, `previewTypeDeletion` + `planDeleteType`, `property.renameWithValues`, `PropertyUsage`). **These six pieces are missing** and must be built (core + storage + server + sync + undo + tests, like every other change kind) **before or together with** the UI. Don't skip them and don't fake them in UI state; per the parallel-work rule, the UI may use `// TEMPORARY` stubs behind a thin seam until they land.

| # | What | Why the UI needs it | Proposed shape |
|---|---|---|---|
| T1 | **Type description as blocks** | The "Type description" section is a block editor, like a page (user decision) | Reuse the page block model: each type owns a **hidden description page** (`TypeDefinition.descriptionPageId`, created lazily on first edit), a page of kind `typeDescription` that is never in the tree, the trash, search results, backlinks or link autocomplete, and is deleted/restored with its type. Block operations, sync, undo and conflict copies then work unchanged. Change kind `type.setDescriptionPage(typeId, pageId)` (or created inside `type.create`) |
| T2 | **Type summaries** | The overview's rows, the search's type rows | One read query (one SQL aggregation): per live type its name, icon, live property count, number of pages implementing it, number of those that are incomplete, and the first text line of its description |
| T3 | **A type's pages with completeness** | "Used by N pages", the incomplete marks | Read query `pagesOfType(typeId) → [(pageId, title, incomplete)]`, live pages only, sorted by title; reuses `activeMembershipsOfType` + completeness |
| T4 | **Remove-property dry run** | The remove dialog says how many pages have a value | `previewRemoveProperty(propertyId) → (pagesWithValues, valueCount)`, read-only, same reader as the planner |
| T5 | **Duplicate a type** | ⋮ → Duplicate | `planDuplicateType(typeId, newName)`: one operation creating the type with new ids, the icon, every property (settings, choices, defaults, order) and a copy of the description blocks; no memberships |
| T6 | **Unique type names in the UI** | Rename/create refuse a name that exists ("A type called … already exists") | No backend change (duplicates stay "reported, not rejected", properties.md §3); the UI checks live type names before `type.create` / `type.rename` and shows both types if two devices race |

Acceptance: T1, T5 have core tests including undo/redo and the convergence simulation; T1–T4 have storage tests; a client migration and a server schema migration where a column or table is added; T1 is covered for "delete type → restore type brings the description back".

No backend change is needed for search (the app searches the live type list, see "Search") or for the sidebar.

## Where types live

- **Sidebar:** a **"Types" header above "Pages"**, with no list under it (user decision).
- **Types overview:** clicking the header opens it (user decision: it must exist).
- **Type screen:** its own screen in the content area (not a dialog), **page-like but clearly a type** (decided: page-like layout, distinct identity). A type is **not** a page in the data model.

## Sidebar: "Types" header

| Property | Value |
|---|---|
| Position | above the "Pages" header, below the pinned section (ui-sidebar.md) |
| Text | like every section header: Title Small 14 sp medium, `onSurfaceVariant`, 16 dp start |
| Click target | the whole header row: 40 dp, fully rounded (20 dp), 8 % state layer on hover, focus ring; opens the Types overview |
| Selected | `secondaryContainer` / `onSecondaryContainer` (like a selected row) while the overview or a type screen is open |
| `+` | the 28 dp trailing button of section headers (same position as the one on "Pages"); **visible only on hover or focus within** (user decision), always on touch; creates a new type (see "Creating a type") |
| Keys | Enter opens the overview |

## Types overview

| Part | Value |
|---|---|
| Breadcrumb | "Types" |
| Title | "Types", page-title style (32/40 sp SemiBold) |
| Subtitle | "5 types. A type is a set of properties a page can implement.", Body Medium `onSurfaceVariant`, 20 dp below |
| Filter | 48 dp field, fully rounded, `surfaceContainerHigh`, `search` icon, "Filter types"; filters by name as you type; no match: "No type matches “…”." |
| List | **segmented** (2 dp gaps, 16 dp outer / 4 dp inner corners), `surfaceContainer`, **alphabetical** |
| Row | min 72 dp, 16 dp start / 8 dp end padding: a 40 dp icon tile (12 dp corners, `secondaryContainer`, 24 dp icon), the name (Body Large 16/24 medium), a supporting line (Body Medium 14/20, `onSurfaceVariant`, ellipsized): `6 properties · used by 6 pages · <description's first line>`, and a trailing `chevron_right`; hover 8 %; click or Enter opens the type |
| New type | **extended FAB** (user decision; extended because the sidebar has its own FAB for new pages): `add` + "New type", M3 Expressive small extended FAB (56 dp, 16 dp corners, 16 dp leading padding, 12 dp icon → label, Title Medium label), `primaryContainer`, level 3; bottom right of the content area, 24 dp inset (16 dp on compact widths); scales in when the overview opens (fast spatial) |

## Creating a type

The sidebar header's `+` and the overview's "New type" FAB both create a type and open its screen **with the caret in the empty name** (user decision 2026-11-15: no default name is shown; you name the type right away):
- The type is stored with the next free fallback name, **"Untitled type"**, then "Untitled type 2", "Untitled type 3", … (so it exists and syncs at once, like a new page's "Untitled").
- The title field starts **empty**, focused, caret `primary`, with that fallback name as its placeholder (`onSurfaceVariant`).
- Typing names it (`type.rename` on Enter or blur). **Leaving it empty keeps the fallback name.**
- Renaming an existing type to an empty name keeps its current name.

The same applies to pages (user decision): a new page opens with the caret in its empty title (editor.md §11).

## Type screen

### Header

| Part | Value |
|---|---|
| Breadcrumb | `Types / Book`; "Types" is clickable (opens the overview) |
| Icon button | 56 dp, 16 dp corners (28 dp hovered or while the picker is open, fast spatial), `secondaryContainer`, the type's icon at 32 dp; opens the **icon picker** |
| Name | the type's name as the editable title, page-title style (32/40 sp SemiBold), 16 dp right of the icon; Enter or blur renames (`type.rename`); an existing name is refused with a snackbar (T6) |
| Meta line | a **"Type" label** (24 dp, 6 dp corners, `tertiaryContainer`, `category` 16 dp + Label Small 12 sp medium) and **"Used by N pages"** (`primary`, scrolls to "Used by") |
| ⋮ | 40 dp icon button at the end: menu with **Duplicate** (T5; opens the copy, "Book copy") and, in its own group, **Delete type…** (danger) |

### Properties

**One container, no segments, no collapsed state** (user decision: "you don't need the collapsed view and the segmentation").

| Part | Value |
|---|---|
| Container | `surfaceContainer`, 24 dp corners, 8 dp padding |
| Header | 40 dp: "Properties" (Title Small) and the count, `onSurfaceVariant` |
| List | 2 dp between properties |
| Empty | "No properties yet. Add the first one." |

**Each property is collapsed or expanded** (user decision). Collapsed shows its name and type, **read-only**; expanding shows every setting.

**Collapsed row** (min 48 dp, 16 dp corners, 8 % hover; a click anywhere on it toggles, as with the page's Properties line; Enter/Space too):

```
⠿  ≡  author   Text                    [👁 Preview] [Can be empty]   ⌄
```

| Part | Value |
|---|---|
| Drag handle | `drag_indicator` 20 dp in a 24 dp slot, visible on hover, while expanded, and always on touch; drag reorders (`property.move`) |
| Icon | the primitive's icon (or the embedded type's), 20 dp, `onSurfaceVariant` (icons as in ui-properties.md) |
| Name | Label Large (14/20 sp medium), min 96 dp, max 40 % of the row, ellipsized |
| Type | Body Medium `onSurfaceVariant`: "Text", "Select (4 choices)", or a type tag for an embedded type (`Deadline`, 20 dp, 6 dp corners, `surfaceContainerHighest`) |
| **Markers** *(default)* | small read-only tags for the switches that are on: **Preview** (`primaryContainer`, `visibility` 14 dp), **Can be empty**, **Shared** (`surfaceContainerHighest`); 20 dp, 6 dp corners, Label Small 11 sp medium; so the list can be scanned without expanding |
| Chevron | `expand_more` in a 40 dp slot, rotates 180° when expanded (default spatial) |

**Expanding** *(default: one at a time)*: opening a property closes the open one. A newly added property opens expanded. Motion: the detail grows from 0 to its height with a fade (default spatial, 500 ms) and shrinks on close (emphasized, 300 ms); the property's surface turns `surfaceContainerHigh` (fast effects).

**Expanded detail** (padding 4 / 16 / 12 dp, 44 dp from the start so it lines up with the name; 12 dp start on compact widths; 12 dp between parts):

| Part | Value |
|---|---|
| Name + Type | side by side, wrapping: a filled **Name** field (renames on Enter/blur; with values: `property.rename`, shareable: `property.renameWithValues`) and the **Type** field, the same searchable type dropdown as ui-properties.md ("Adding a property"), without the types that would create an embedding cycle (the type itself and every type that contains it). Changing it starts the **retype** flow |
| Choices (Select only) | input chips with ✕ and an "Add choice…" field (32 dp, Enter adds); changes are a retype of the choices (`property.setValueType`, properties.md 1.2) |
| Switches | a segmented list (2 dp gaps, 12 / 4 dp corners, `surfaceContainerHighest`) of 56 dp items: 20 dp icon, title (Label Large) and supporting text (Body Small), and an **M3 switch** (52 × 32 dp; handle 16 → 24 dp, 28 dp pressed; selected `primary` / `onPrimary`); the whole item toggles: |
| | **Show in preview** (`visibility`): "Shown while a page’s properties are collapsed" → `property.setPreview` |
| | **Can be empty** (`block`): "Pages may mark it as explicitly empty (e.g. an unknown author)" → `property.setMayBeEmpty`; turning it off while pages hold explicit empties: snackbar "Pages where “…” is explicitly empty become incomplete." with Undo |
| | **Shareable** (`join`): "Merges with same-named shareable properties of a page’s other types" → `planSetShareable`; snackbar with Undo |
| Default value | a field matching the kind (text, number, date, date & time, checkbox, select), "None (missing)" when unset; note "For new pages of this type, and when the type is added to a page." → `property.setDefault`. Embedded type: "Comes from the type Deadline" (link); list/group: "Starts empty." |
| Footer | **Remove property** (text button, `error`) at the start, **Done** (collapses) at the end |

Settings apply **immediately** *(default; no Save button)*; only changes that affect existing pages ask first (below). Every change is one undo step.

### Adding a property

"+ Add property" under the list opens the same add row as ui-properties.md (name, required searchable type field, Add, ✕). Then:
- **No page uses the type:** added at once.
- **Pages use it:** dialog `Add “isbn” to Book?`, body "6 pages use Book. What should they get for “isbn”?", and three options as a segmented radio list (`surfaceContainerHighest`, 12 / 4 dp corners):
  - **Set a value** (with a field): "Only pages missing it; separate from the default for new pages." → `planAddProperty(SetValue)`
  - **Leave them incomplete** *(selected by default)*: "They show a warning and drop out of type views until filled." → `planAddProperty(LeaveIncomplete)`
  - **Leave empty**: "Turns on “Can be empty” for “isbn”." → the property is created with `mayBeEmpty` and `planAddProperty(LeaveEmpty)`
  - Actions: Cancel (text), **Add** (tonal). Afterwards a snackbar with the result and Undo; the property opens expanded.

### Retype (changing a property's type)

Picking another type in the Type field:
- **No values yet:** applied at once, snackbar with Undo.
- **Values exist:** dialog `Change “edition” to Number?` showing the dry run (`planRetype`): "4 pages have a value. 2 convert, **2 don’t**: those pages become incomplete and keep the old value beside the new one, so nothing is lost." (one page: "that page becomes incomplete and keeps …") and a segmented list per page: page title, the old value in quotes, then `✓ <new value>` (`primary`) or `⚠ won’t convert` (`error`). Actions: Cancel, **Change type** (tonal). (VISION §3: failures are shown in the retype flow itself.)

### Removing a property

"Remove property": if no page uses the type, removed at once (snackbar, Undo). Otherwise the keep/delete dialog of ui-properties.md: `Remove “series” from Book?`, "4 pages have values for it. Keep the values on those pages as their own properties, or delete them?" (T4 gives the count) → Cancel, Delete values, **Keep values** (tonal).

### Type description

**The block editor, like a page** (user decision), under a clear header (user decision: "a clear header ‘type description’ at the start of the block editor"):

| Part | Value |
|---|---|
| Position | **below the properties** *(default)*, 32 dp above |
| Header | `description` 20 dp + "Type description", Title Small `onSurfaceVariant`; a 1 dp `outlineVariant` line under it, 8 dp padding |
| Body | the app's block editor (slash menu, formatting bar, links) on the type's description page (T1) |
| Empty | placeholder "Describe this type: what belongs here, how to fill it in…" |

### Used by

| Part | Value |
|---|---|
| Header | `link` + "Used by N pages", plus `⚠ K incomplete` in `error` when some are |
| List | segmented (2 dp gaps, 16 / 4 dp corners, `surfaceContainerLow`) rows of 44 dp: page icon, title, and on incomplete pages `⚠ missing required properties` (`error`, Body Small) at the end; click opens the page (T3) |
| Empty | "Not used by any page yet. Add it to a page from the page’s “+ Add type” chip." |

### Delete type

⋮ → Delete type… uses `previewTypeDeletion` + `planDeleteType` (properties.md 2.5); afterwards the overview opens, snackbar with Undo (one undo step restores everything):
- **Unused, not embedded:** confirm dialog "No page uses it." → Cancel / Delete.
- **Used by pages, not embedded:** "6 pages use it. Keep their values for Book’s properties as their own properties, or delete them?" → Cancel / Delete values / **Keep values** (tonal).
- **Embedded by properties of other types** (user decision 2026-11-15: a dialog, not a refusal): one dialog `Delete “Deadline”?` with segmented radio groups (as in "Adding a property"):
  - if pages use it: "2 pages use it. Their values for Deadline’s properties:" **Keep as own properties** *(selected)* / Delete them → `pageValues` Keep / Delete;
  - for each property that embeds it, "It is the type of **Task › review**:" **Keep as a group** *(selected)* ("The property stays; its values become untyped groups with the same fields.") / Remove the property, keep values / Remove the property and its values → `KeepAsGroup` / `Remove(Keep)` / `Remove(Delete)`;
  - actions: Cancel, **Delete type** (tonal).

## Icon picker

**Material Symbols only** (user decision: no emoji).

| Part | Value |
|---|---|
| Surface | popover under the icon button, 376 dp wide, `surfaceContainerHigh`, 16 dp corners, level 3, 12 dp padding |
| Search | 48 dp field, fully rounded, `surfaceContainerHighest`, "Search icons", focused on open; matches icon names (underscores as spaces) and keywords (e.g. `restaurant` for "food recipe cooking") |
| Grid | 8 columns of 40 dp cells (12 dp corners), 24 dp icons, `onSurfaceVariant`; hover/active 8 %; the current icon `secondaryContainer` |
| Sections (no query) | **"Suggested for “Book”"** (icons whose name or keywords match a word of the type's name, up to 16), then **"All icons"** |
| Scroll | the body is 296 dp high and scrolls with the overlay scrollbar of ui-search.md |
| Footer | the count ("163 icons", "4 matches") and "Material Symbols", Body Small `onSurfaceVariant` |
| Keys | arrows move in the grid (↑/↓ by a row), Enter picks, Esc closes |
| Picking | sets the icon (`type.setIcon`) and closes |

The app needs a curated set of Material Symbols with keywords (the mockup has 163); the glyphs are generated like `SearchSymbols.kt`.

## Search (Ctrl+K)

Extends ui-search.md:
- A **fourth scope chip, "Types"** (user decision), after All / Title / Content; Tab cycles through all four.
- **All:** types appear in their own **"Types" section below the pages**, and **only on a strong match** (user decision: types are searched rarely and must not get in the way): the type's name equals the query, or starts with it and the query has **at least 3 characters**. At most 3 types.
- **Title / Content:** pages only.
- **Types:** every type whose name contains the query; the placeholder becomes "Search types"; no hits: "No types match “…”."
- Type row: the type's icon, its name, and "Type · 6 properties · 6 pages" (T2). Opening it opens the type screen.

## A page's type chips

Clicking a type chip's body on a page (ui-properties.md) opens that type's screen *(default)*; its ✕ still removes the type from the page.

## Not chosen (still switchable in the mockup)

- Overview as a **grid** of cards.
- Collapsed properties **without markers** (name + type only).
- **Several** properties expanded at once.
- The description **above** the properties.
- Type editing in a **dialog**; a type screen that looks unlike a page.
- "New type" as a plain FAB (icon only) or as a tonal button next to the filter.

## Decided after approval (2026-11-15)

- **The sidebar's page FAB is removed** (both rails; ui-sidebar.md). New pages come from the `+` on "Pages", the `+` on rows and the slash menu.
- Deleting a type that other types embed: a dialog (see "Delete type").
- New types and pages: caret in the empty name (see "Creating a type").

## Implementation notes

Code: `app/…/types/` (state `TypeEditorState.kt`, rules `TypeEditorModel.kt`, backend seam `TypeEditorBackend.kt`, screens `TypesOverview.kt`, `TypeScreen.kt`, `TypePropertyList.kt`, `TypeDialogs.kt`, `IconPicker.kt`, measurements `TypeMetrics.kt`), the sidebar header in `sidebar/ExpandedSidebar.kt`, search in `search/`. Tests: `TypeEditorUiTest` (key flows over a real session), `TypeEditorScreenshotTest` (`app/build/types-screenshots/`), `TypeEditorModelTest`.

**The backend (T1–T6) is wired; the only TEMPORARY stubs in `types/` are those for subproperties and preview names (see "Subproperties and preview names" below).** `TypeEditorSource` (`StoreTypeEditorSource`) reads `loadTypeSummaries` (T2: overview and search rows, the description's first line), `pagesOfType` (T3: "Used by"), `previewRemoveProperty` (T4: the remove dialog's count) and `planDuplicateType` (T5); names use core's `nextFreeTypeName(UNTITLED_TYPE_NAME)`, `duplicateTypeName` and `liveTypes` (T6).

**The description editor (T1)** — `types/TypeDescription.kt`, `TypeScreen.kt`:
- **Hosting:** the type screen is **one lazy list**, the editor's own: the header, the properties and the "Type description" heading are `PageEditor`'s header item, "Used by" its footer item, the description's blocks the items in between. One scroll, and the editor keeps its caret, drag-select, slash menu, formatting bar, context menu and undo unchanged (a non-lazy editor would have meant a second layout path through the editor). The editor's additions are small parameters: `PageEditorState.isTypeDescription` (no inline title, ↑ stays in the blocks; `/page` and the `[[` picker's "Create page" are not offered, as apply rejects subpages of a description page), and `PageEditor`'s optional `footer`, `listState`, `endSpacing` and `placeholder`; with a description, drag-select and the editor's context menu only start on block rows (the header has its own gestures, e.g. dragging a property). While the editor opens (a store read) and without a session (screenshot `Content`), the screen is the plain column with the read-only placeholder.
- **Creating the page:** `TypeDescriptionStore` wraps the editor's store and prepends `planDescriptionPage`'s `type.createDescription` to the first write while the page is not known to be live; after an undo or a rebase it does so again (an undone creation hides the page), which apply treats as idempotent when the page is live (its undo is empty).
- **Not a page of the tree:** `PageEditing.openTypeDescription` makes it the session's current editor (undo routing, flush on close, unsaved-text prompt) but it never goes through the sidebar's current page (no Recent / Most visited, not the last opened page) and is not added to the `[[` picker's recency. Its undo is the description page's own scope, like a page's: focusing the description routes Ctrl+Z there; focusing the type's own fields, or any type change (`TypeEditorHost.submit`), routes it back to the workspace's history. The screen opens with the workspace's history.
- **Duplicate** writes the description's pending text first, then submits T5's operation and opens the copy. A type whose copy would exceed one operation (≈ 250 properties) gets the snackbar "“Book” has too many properties to duplicate." (**proposed**) instead of a disabled item, as the size is known only once planned.
- An undone `type.createDescription` hides the page row; the screen still shows its blocks (`loadBlocks` ignores the row's flag).
- **Elsewhere:** `UnsavedChanges` names a type's description ("The description of type “Book” was changed"; "…was copied" for a refused duplicate) from the registry's description page ids; `WelcomePages.seedIfEmpty` already treats a workspace with only types (and their description pages) as empty (`loadAllPages` leaves them out; pinned by a test).

**Decisions taken while implementing (proposed — for user review):**
- **Undo scope:** the type editor's operations are workspace undo steps (like the page tree's), so Ctrl+Z on the types' screens undoes them; the snackbar's Undo only acts while its operation is still the newest step. An undo conflict on a type shows the conflict dialog without lines (its descriptions only know pages).
- **Fallback names:** a stored name of the form "Untitled type" / "Untitled type N" shows as the empty field with the name as placeholder whenever the screen opens (like a page's "Untitled"), not only right after creating.
- **Name field:** no 4 % focus fill (the mockup's `.title-input:focus`): it matches the page title, which has none. Esc in the name puts the stored name back.
- **Types header placement:** fixed between Pinned and the scrolling Pages list (not scrolling with the tree). The collapsed rail has no Types entry; the overview opens from the expanded rail or a type from Ctrl+K.
- **Breadcrumb link:** "Types" on a type's screen has the `.crumb` padding drawn into the gap, so its text doesn't move by 4 dp between the overview and a type.
- **Focus rings:** properties, dialogs and buttons on the type screen use the properties' 2 dp `primary` ring (focus-visible only); the sidebar header uses the sidebar's inset `secondary` ring; the FAB a `secondary` outline 2 dp outside.
- **Content column:** the page editor's 720 dp max width, start-aligned, 40 / 16 dp sides (the mockup's column is 680 dp centered).
- **Narrow rows:** the type label keeps its width and the markers take what's left; a marker that doesn't fit whole is left out (last first), so the chevron always shows.
- **Description header:** without the mockup's "Blocks, like a page" sub-label (not in this spec).
- **Retype to Select:** the new select starts with the property's distinct current values as choices (up to 50), so they convert; a select's choices: adding applies at once, removing a choice that pages use opens the retype dialog ("Change the choices of “genre”?").
- **Remove property** asks only when values exist (T4's count), also when pages use the type without values.
- **Adding a property** without pages using the type: added at once, opens expanded, no snackbar (the spec names one only after the dialog). "Set a value" is disabled for embedded types, lists and groups; a value is required for it.
- **Default value fields:** a checkbox's offers None (missing) / Unchecked / Checked; dates use the page's docked date picker (its "Set empty" clears the default; a date & time default gets 09:00, as on pages).
- **Search:** in the Types scope an empty query lists every type ("No types yet." without any); no section header (like the other narrowed scopes). Clicking "Types" selects it, again goes back to All; from Types, "Title" or "Content" selects that one. Type rows use the page rows' selection, highlight and Enter.
- **Icon picker:** ↑/↓ go to the same column of the row above or below, across sections. The 56 dp button's glyph is the 24 dp optical size drawn at 32 dp (the mockup uses optical size 40).
- **Sidebar list:** the Pages list's 80 dp bottom padding for the FAB is gone (0 dp).

### Subproperties and preview names (VISION.md §3, 2026-11-15)

**Built (UI):**
- **+ next to the chevron** on a **Group** property's collapsed row only (user decision): `add` 20 dp in a 40 dp slot, circular 8 % hover; visible like the drag handle (hover, expanded, dragging, always on touch) and while it has keyboard focus. A Group's expanded footer has **"Add subproperty"** (text button) before Done. Both open the add row of "Adding a property" (name + required type, same suggestions and dropdown) **under the group's subproperties**, 20 dp in; then the same flow (added at once without pages, else the "Add …?" dialog; the new subproperty opens expanded). A name the group already has is refused ("ka already has “num”.").
- **Subproperties** are listed under their group, indented 20 dp per level, each a full property row (collapsed/expanded, every setting including "Show in preview", reorderable among its siblings, removable with the usual dialog rules). A dragged group moves with its subproperties. The header's count is top-level only.
- **Preview name**: while "Show in preview" is on, an item follows it in the switches' list: `edit` icon, "Preview name", "Its name in the preview; empty uses “num”", and a filled field (160–240 dp, the property's name as placeholder). Enter or blur sets it, empty clears it, Esc restores.

**Proposed — for user review:**
- **Preview name shown only while previewed**; while off, the switch's supporting text reads "Shown while a page’s properties are collapsed, under its name or a preview name", so the option is discoverable.
- The Preview name item sits **inside** the switches' segmented list (4 items while on), not as a separate field.
- The field keeps the filled-field look on the `surfaceContainerHighest` segment, so only its indicator stands out (same colour as the segment).
- A Group row keeps the + slot (40 dp) even while the + is hidden, so its markers don't jump on hover.
- A subproperty's **name column gives up its 20 dp indentation** (min 96 → 76 dp per level, at least 48 dp), so type labels of every level line up (as values do on a page).
- The "Preview" marker doesn't show the preview name (kept short); it shows in the expanded settings.
- The Preview name field's placeholder (and its supporting text) is what the preview shows without one: `ka.num` for a subproperty (properties.md proposal 54).
- **Retype of a Group with subproperties**: always the dialog, with a line above the dry run: "The 2 subproperties (num, issued) of “ka” will be hidden until it’s a Group again. Their values are kept." (`RetypePlan.dormantSubproperties`); back to Group: "… come back." (`revivedSubproperties`). The **remove dialog** starts with "Its 2 subproperties (num, issued) go with it." (`RemovePropertyPreview.subproperties`), the snackbar "Removed “ka” and its 2 subproperties."

**Wired (backend merged).** The type editor reads `registry.liveProperties` (top level), `liveChildren`, `propertyChain` (depth), `dottedName` and `PropertyDefinition.previewName`; it adds with `planAddSubproperty(Change.PropertyCreateChild(…), fill)`, names with `Change.PropertySetPreviewName`, and checks names among siblings with `isPropertyNameAvailable(typeId, name, exceptId, parentId)`. Tests run over the real store (`NestedTypes` in `jvmTest/…/types/NestedTypesFixture.kt`; `SubpropertiesUiTest`; screenshots `subproperties-hovered-*`, `subproperties-adding-*`, `property-expanded-preview-name-*`, `retype-group-dialog-*`).

### Groups are containers (VISION.md §3, 2026-11-15)

**Built (UI):**
- A **Group property** (top-level or a subproperty) has **no "Can be empty"** switch and no "Can be empty" marker, even if one was stored (`PropertyDefinition.allowsEmpty`). Adding a Group property asks nothing, also when pages use the type: a group is simply there on every page.
- **Converting a property with values to Group** (`ka: Text → Group`; `RetypePlan.toGroup` lists values) opens `Change “ka” to Group?` instead of the plain retype dialog: "4 pages have a value for “ka”. A group holds subproperties, not a value: what should happen to them?", then the dialogs' segmented radio list:
  - **Move them into a subproperty** *(selected by default)*: "Recommended. Each page’s group gets its value in the new subproperty.", with a filled name field;
  - **Keep them aside**: "The values stay unconverted beside the group; those pages become incomplete.";
  - **Delete them**.
  Below it the dry run as in the retype dialog (page, old value in quotes; an **explicit empty** as *Empty* in `outline`, italic, like the page's Empty placeholder, not quoted), its outcome following the selected option for every value, empties included: `✓ in “ka text”` (`primary`), `⚠ kept aside` (`error`), `deleted` with the `delete` icon (`onSurfaceVariant`). A property whose only values are explicit empties opens the dialog too. Revived subproperties get the retype dialog's line above. Actions: Cancel, **Change type** (`FilledTonalButton`).
  **A name that can't be used** (blank, or a name one of the group's subproperties has, case-insensitively) shows M3 supporting text in `error` under the name field (the field's indicator in `error` too): "Enter a name for the subproperty." / "There’s already a subproperty called “num”."; the dry run then says `✓ moved`, and **Change type** is disabled until the name is fixed or another option is selected.
  Snackbar with Undo, counting what actually happened (from the dry run planned with the real subproperty): "“ka” is now a Group. Its 4 values moved into “ka text”." / "Its 3 values moved into “ka text”, 1 kept aside." / "… are kept aside; 4 pages are incomplete." / "… were deleted." / "Its 2 values were deleted, 1 kept (shared)." The content (`GroupValuesContent`, `types/GroupValuesDialog.kt`) is shared with the sync conflict dialog (ui-sync.md).

**Wired (backend merged).** The dialog opens on `RetypePlan.toGroup` (`GroupConversionPreview`) and lists its values; `TypeEditorSource.planConvertToGroup(propertyId, choice)` is `planRetype(view, id, Group, ToGroupValues.MoveIntoSubproperty(newId, name) | KeepAside | Delete)`, its `changes` submitted as one operation (one undo step). A value moving can't take (`canMove = false`) shows `⚠ kept aside` under Move; a shared one shows "kept (shared)" under Delete. `groupValuesOptions(propertyId)` leaves Move out only for a property nested too deep to get a subproperty. "Can be empty" uses `PropertyDefinition.allowsEmpty`; "Leave empty" is disabled (and never planned) for a Group. Tests over the real store: `GroupConversionUiTest` (all three choices apply, the workspace Undo restores; empties listed and following the option; a property holding only empties asks; the inline name errors with the button disabled; the exact snackbar with a value kept aside); screenshots `convert-to-group-dialog-*`, `convert-to-group-name-error-*`.

**Proposed — for user review:**
- Explicit empties listed as *Empty* (decided 2026-11-15, follow-ups); "Its 2 values were deleted, 1 kept (shared)." for Delete with shared values, and "Its value is kept aside; 1 page is incomplete." when moving could move none.
- "kept (shared)" for a shared value under Delete.
- The proposed subproperty name is the property's name and its old type, **`ka text`** ("ka text 2" if a revived subproperty has it).
- The dry run's outcome column follows the selected option, so the user sees what each choice does per page.
- A conversion where nothing fails (only old groups coming back) keeps the plain retype dialog.
- The error texts: "Enter a name for the subproperty.", "There’s already a subproperty called “num”.", and in the sync conflict "“num” is being added too. Choose another name."; the error shows only while "Move them into a subproperty" is selected.

## Computed properties (2026-11-15)

> **Reference HTML for this section: `Protiki/databases/types.html`** (`#Subject/grade`; a frozen copy of `mockups/types.html` made with the databases mockup, which adds computed properties; the rest of the type editor is unchanged from `Protiki/properties_types/types.html`). Its top-bar switches at their defaults are the approved design: Formula editing **Inline**, Functions **Side sheet**, Formula preview **One page + picker**, Line numbers **Off**. Not built yet. Model: VISION.md §4 "Computation, reuse and embedding"; the field: [ui-code-field.md](ui-code-field.md); where computed values show: [ui-databases.md](ui-databases.md), [ui-properties.md](ui-properties.md). Backend: D5 (computed properties), D3 (language core), D12 (renames and breaking changes) in [databases.md](databases.md); until then `// TEMPORARY` stubs (formula stored as text, values "–").

**Computed properties live on types, not on databases; their values are read-only** (VISION §4). A computed property is one more **kind** in the Type field.

| Part | Value |
|---|---|
| Kind | "Computed" (`function` icon), detail "Calculated by a formula; read-only on pages", listed with the primitives in the type dropdown (ui-properties.md "Adding a property") |
| Collapsed row | icon `function`; type text **"Computed · Number"** (the formula's result type), or "Computed · *no formula yet*" (70 % opacity) while there is no working formula; markers as for any property (only **Preview** can apply) |

### Expanded settings

In order (the usual expanded layout, 12 dp between parts):

1. **Name + Type** fields (renaming works as for any property; the formula's references follow, D12).
2. **Formula** (below).
3. **Switches:** only **Show in preview** (and its Preview name item while on). **No "Can be empty", no "Shareable"** (nothing is stored, nothing to merge).
4. **No default value.** In its place a note (`info` 16 dp, 12 / 16 sp `onSurfaceVariant`, 4 dp side padding): "Computed and read-only on pages, so it has no default value and no “Can be empty”. When there’s nothing to compute, it’s empty; give a fallback with `?:`, e.g. `….avg(it.grade) ?: 0`." (the operator and example come from the language definition).
5. Footer: Remove property, Done.

### Formula field

| Part | Value |
|---|---|
| Label row | min 32 dp (−6 dp above, −2 dp below): "Formula" (12 sp medium, 0.5 tracking, `onSurfaceVariant`; `error` while the formula has an error) and, at the end, a small text button **Functions** (`menu_book` 18 dp; 32 dp, 16 dp corners) that toggles the Functions sheet |
| Field | the **shared code field** (ui-code-field.md): multi-line, min 4 lines, no label inside, placeholder `e.g. pages(Task).where(done).count()`; context: `this` = a page of this type, the types' schema, `editing` = this property (a formula can't use itself) |
| Error | the field's error line, followed by "Pages keep the last working formula." (`onSurfaceVariant`) |
| Returns | the field's status line: "Returns" + the result type chip ("Number") |
| Preview *(default: one page + picker)* | after Returns: "On [Physics ▾] → **2.3**": the page picker is a 32 dp outlined button (8 dp corners, `outlineVariant`, 12 dp start / 4 dp end padding, Label Large `onSurfaceVariant`, `arrow_drop_down` 20 dp rotating 180° while open; open: `secondaryContainer`, no border); its menu lists the type's pages (type icon, title, hint = the value on that page, selected = current); `arrow_forward` 18 dp; the value 16 sp semibold `onSurface`. Remembered per type for the session |
| Preview states | "Write a formula to see its value on a page." · "No Subject pages to preview on yet." · "No preview until the formula works." (all `onSurfaceVariant`) |

**Saving while valid** (user-approved mockup default): there is no Save button. While the text checks without errors, every edit is applied (the formula and its result type are stored; the collapsed row's "Computed · Number" updates). While it has an error, the text is kept as a **draft** (shown again when the property reopens in this session) and **pages keep the last working formula**. **Proposed:** a focus session of the field (from focus to leaving it) is **one undo step**, not one per keystroke (the mockup records none); leaving the field with a broken draft keeps the draft and its error visible until it is fixed.

### Functions reference *(default: side sheet)*

| Part | Value |
|---|---|
| Sheet | M3 standard side sheet at the window's end, **360 dp** wide, full height, `surfaceContainerLow`, 16 dp corners on its start side, level 2; **pushes the content** (content end margin 360 dp); on windows ≤ 900 dp it overlays instead; slides in (default spatial) |
| Head | min 64 dp, padding 12 / 12 / 4 / 24 dp: "Functions" (Title Large 22 / 28 sp) and a close icon button |
| Sub | "The formula language, with examples from Subject’s grade." 12 / 16 sp `onSurfaceVariant`, 24 dp sides |
| Body | scrolls; padding 0 / 12 / 24 dp; sections (14 / 20 sp medium `onSurfaceVariant`, padding 14 / 12 / 4 dp): **Pages, This page, Totals, Conditions, Values** (content from the language definition's `reference()`, see ui-code-field.md) |
| Rows | padding 8 / 12 dp, 12 dp corners, hover 8 %: the example in monospace 13 / 20 sp, its description 12 / 16 sp `onSurfaceVariant`. **Clicking inserts it at the caret of the last focused formula field** (pressing it doesn't take the focus); rows marked static (operator lists) aren't clickable |
| Foot | "Formulas only read: no loops, no changes to pages. Click an example to insert it." |
| No field | snackbar "Open a computed property to insert into its formula." |

### Adding, retyping, removing

- **Adding** a Computed property: never asks (nothing to fill on existing pages): added at once, opens expanded **with the caret in the formula**; snackbar "Added “grade”. Pages show it once the formula works." with Undo.
- **Retyping to Computed** while pages have values: dialog `Make “grade” computed?`, "4 pages have values for it. A computed property is calculated, not stored. Keep those values on the pages as their own properties, or delete them?" → Cancel, Delete values, **Keep values** (tonal); like removing a property. Without values: at once. The formula starts empty and gets the focus. Snackbar "“grade” is now computed." (+ " Its old values stay on the pages as their own properties." / " Its old values were deleted.") with Undo.
- **Retyping away from Computed:** no dialog (no values exist); the property starts without values, so pages become incomplete if it is required: snackbar "“grade” is now Number; 2 pages need a value." with Undo. **Proposed:** the usual "Add …?" choices (set a value / leave incomplete / leave empty) would fit better here; the mockup doesn't ask.
- **Removing:** as any property (its dialog only when pages use the type; there are no stored values, so **proposed:** remove at once with an Undo snackbar).

### Errors the checker reports here

From the language definition (ui-code-field.md); notable for computed properties: "A formula can’t use its own property “grade”"; "Unknown property “grde” on Assessment. Did you mean “grade”?"; "Unknown name “writtenWeight”. Did you mean “this.writtenWeight”?"; "“grade” is both a property of each Assessment and a val: write it.grade or rename the val"; "The last line must be the value to compute, not a “val”". Cycles across properties (A uses B uses A) are D5's: **proposed** message "“grade” and “average” use each other".

### Esc

Topmost first: the code field's suggestions → the preview page menu / a popover → a dialog → the Functions sheet → the add-property row → leaving the formula field. **Mockup inconsistency:** one Esc in the formula field both leaves the field and closes an open Functions sheet (the field doesn't stop the key). **Proposed:** one thing per press: Esc in the field (no suggestions) leaves the field only; the sheet stays until its ✕ or a second Esc.

### Not chosen (still switchable in the mockup)

- Formula editing **in a dialog** (read-only code in the settings, "Edit formula" opens a 960 dp dialog with the reference beside the field, Save / Cancel).
- Functions as a **popover** under the button.
- Preview on **all pages** at once ("Physics 2.3 · Maths 2.2").
- **Line numbers** in the field.

### Implementation notes (2026-11-16)

Built in `app/…/types/TypeFormula.kt` (formula section, preview, note, Functions sheet), `TypeEditorState.kt` (saving, drafts, retypes) and `properties/ComputedValues.kt` (the `fx` marker, value text, the one formula popover). Tests: `ComputedPropertiesUiTest`, `ComputedColumnUiTest`; screenshots `ComputedScreenshotTest` (`build/types-screenshots/computed-*`). **Proposed** (for user review):
- **"no formula yet"** is upright at 70 % (as the mockup), not italic.
- **Saving:** each edit that checks is saved at once (no debounce), all joined into one undo step per focus session (`UndoGrouping.Editing(…, untilBroken = true)`, ended on blur). Drafts live for the session in the type editor (per property); a stored formula that changes elsewhere (undo, a rename's rewrite, sync) replaces the field's text only while the field isn't focused and has no draft.
- **Preview page picker:** the hints (each page's value) are evaluated when the menu opens (`all = true`), not with every edit; an embedded instance is listed as "Physics · review".
- **Functions sheet:** it sits in the content area under the top bar (full height of the content, not of the window); it pushes the content above 900 dp of content width, overlays it below. Its examples are taps that never take the focus; Esc in the field moves the focus to the open sheet, so a second Esc closes it. The sub line is the spec's fixed text (the examples are the language's fixed ones).
- **Retype to Computed:** the dialog's count is D5's `previewRetypeToComputed` (pages with a stored value, explicit empties included). Away from Computed: "; N pages need a value" only for a required non-Group property, N = the pages using the type.
- **Removing** a computed property: as any property (T4's count is 0, so at once with Undo).

### Mockup notes

- types.html's sample formula (`if (oral == null) written else …`) differs from databases.html's (`… ?: written`, `this.writtenWeight ?: 0.5`): both are valid; they differ only when a subject has no oral grades or no weight. Use VISION's form as the canonical example.
- The preview runs on sample pages; formulas over types without sample pages show "Can’t preview this formula in the mockup." (mockup-only).

## Open

- Whether the overview should also show the number of incomplete pages per type.
