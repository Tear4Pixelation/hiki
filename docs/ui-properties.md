# Page properties: UI spec

> Status: mockup approved by the user 2026-11-14 ("this looks very solid"). **Reference HTML: `Protiki/properties_types/properties.html`** (a frozen copy of `mockups/properties.html`, which is served on 18733 and may keep changing). Open it in a browser and use its switches: the defaults are the approved design. This document is the hiki-side contract; where it and the HTML disagree, this document wins. Implemented in the app 2026-11-15 on the M6 backend, and wired to B1–B6 and the second-round planners the same day (see "Implementation notes"). The model behind it is VISION.md §3 and [properties.md](properties.md) (M6 backend).

> **Menus: the mockup is not exactly to spec.** The HTML menus only approximate the M3 Expressive menu. When implementing, **use the menu component already implemented in the app** (the Compose M3 Expressive menu used by the slash menu, `[[` autocomplete, etc.), not the mockup's CSS or the values below. The values below describe the intent; the app's component wins wherever they differ (user decision, 2026-11-14).

Values marked *(default)* were the mockup's first choice and the user didn't object; the rest were explicit user decisions. The alternatives the mockup still offers as switches are listed under "Not chosen".

## Backend work required: done (2026-11-14, second round)

**All six are implemented** (core + client storage + server + sync + undo + tests); the API the UI calls is in [properties.md](properties.md) §7. Do not fake them in UI state: preview choices and tags are user data and sync.

- [x] B1 preview flag (`property.setPreview`)
- [x] B2 per-page preview overrides (`page.setPreview`), following renames and Keep values
- [x] B3 `resolvePreview` / `SqliteHikiStore.loadPagePreview`
- [x] B4 built-in tags (`n:tags`, `PageProperties.tags`, `planSetTags`)
- [x] B5 `loadPropertyUsage` + `suggestPropertyNames` + `rankTypeChoices` (10k pages: 141 ms once, < 1 ms per keystroke)
- [x] B6 `isPropertiesExpanded` / `setPropertiesExpanded` (client database, not synced)

- [x] Gaps found while building the UI (properties.md §1.6b): type icons (`type.setIcon`), types in the order they were added (`page.moveType`, pass `memberships` to `planAddType`), the declared type of an own property and an own select's choices (`planAddOwnProperty`, `value.declare`, `PropertyEntry.valueType`).

One point still open, flagged in properties.md "Implementation notes (second round)": renaming a shareable property in the future type editor needs a planner that moves its values.

| # | What | Why the UI needs it | Proposed shape |
|---|---|---|---|
| B1 | **Preview flag on a property definition** | A type picks its preview properties ("All “Book” pages") | `PropertyDefinition.preview: Boolean` (default `false`); change kind `property.setPreview(propertyId, preview)`, inverse = set back, precondition "flag still ours"; schema column `preview INTEGER NOT NULL DEFAULT 0`; order = `position` |
| B2 | **Per-page preview overrides** | "Only this page": show or hide one top-level property on one page, typed or own | per page and top-level path: `show` / `hide` / none; change kind `page.setPreview(pageId, path, show: Boolean?)` (`null` removes the override); stored per page (own table or page column), synced; **must follow renames**: `value.rekey` of an ad-hoc property moves its override along; an override on a path that no longer exists is ignored, not an error |
| B3 | **Preview resolution** (pure, core) | The collapsed view; later the peek card and search results | `resolvePreview(page) → [{type, items}] + own items`: per type the properties with `preview` unless overridden, plus own properties with a `show` override; in property order; values as resolved by `resolvePageProperties` (missing / empty / value) |
| B4 | **Built-in `tags`** | The `#tag` line above the chips | a reserved ad-hoc property `n:tags`, a list of text; validation rejects other kinds there and a type property named `tags`; `resolvePageProperties` returns it separately so it never appears as a row; a planner `planSetTags(pageId, tags)` (one operation, deduplicated, order kept) |
| B5 | **Ad-hoc name suggestions and type usage** | "+ Add property" suggests names used on other pages (preselecting their usual type), and its type dropdown ranks primitives and types by use | two read queries: (a) distinct ad-hoc property names across live pages with their most common value type, most used first; (b) for every primitive and every live type, how many property definitions and ad-hoc properties use it as their value type |
| B6 | **Collapsed / expanded per page, per device** | Pages open collapsed; the choice is remembered per page | local UI state on the client, **not synced** (proposed, like the sidebar's collapse state): a small client-side key-value store keyed by page id; no operation, no server |

Acceptance: each of B1–B5 has unit tests in `core` (including undo/redo and the convergence simulation for B1/B2/B4), a client migration and a server schema migration where a column or table is added, and B2 is covered for rename (`value.rekey`) and for removing a type with **Keep values**. **Met** (client migration 5, server schema 3; `PreviewTest`, `PreviewResolutionTest`, `TagsTest`, `PropertyUsageTest`, storage and server tests).

## Anatomy

Directly under the page title, top to bottom:

```
The Hobbit
#fantasy  #reread  #bookclub                          ← tags line (page background)
[📖 Book ✕] [✓ Task ⚠ ✕] [+ Add type]                ← type chips (page background, always visible)
╭──────────────────────────────────────────────────╮
│ Properties (!)                                ⌄  │  ← header segment: the Properties line (whole
│ Book   author J. R. R. Tolkien · pages 310        │     line toggles) and the preview (collapsed only)
│ Task   not done · due missing                     │
╰──────────────────────────────────────────────────╯  ← collapsed (the default) ends here
╭──────────────────────────────────────────────────╮  2 dp gap
│ Book                                             │  ← one segment per type
│ ╭ author   J. R. R. Tolkien ─────────────────╮   │     rows: segmented, each row its own surface
│ ├ series   Empty ────────────────────────────┤   │
│ ╰ … ─────────────────────────────────────────╯   │
╰──────────────────────────────────────────────────╯
╭──────────────────────────────────────────────────╮
│ Task …                                           │
╰──────────────────────────────────────────────────╯
╭──────────────────────────────────────────────────╮
│ Own properties  (segmented rows) · + Add property │  ← last segment
╰──────────────────────────────────────────────────╯
```

The properties live **on the page**, not in a dialog. Dialogs are only used where data could be lost (removing a type with values) and for changes to a type itself (type editor, retype; separate mockups).

## Tags line

Tags are backed by a built-in `tags` property (a list of text), but they are **not shown as a property row**. They get their own line above the container.

| Property | Value |
|---|---|
| Position | under the title (title bottom margin 2 dp), outside the container, on the page background |
| Text | Body Medium 14/20 sp, `onSurfaceVariant`, **not italic**; each tag as `#name`; 10 dp between tags; wraps |
| Hover | 4 % state layer on the line, 8 dp corners; a single tag underlines and turns `onSurface` |
| Space below | 5 dp to the type chips |
| No tags | **the line takes no space at all** (zero height, no hover placeholder; user decision 2026-11-15). Tags are added with "# Add tags": in the empty header (see "Empty header"), or else a low-emphasis chip at the end of the type-chip row (see "Type chips"). Clicking it opens the tags field **in the tags line's place**, above the chips (placement *proposed*). |
| Edit | click the line (or Enter when focused) → one text field with `#a #b`; accepts spaces, commas and a leading `#`; Enter or blur commits (deduplicated), Esc cancels |
| Click a tag | reserved for tag pages (later) |

## Segmented container

The Properties line and all properties form **one segmented container** (M3 Expressive segmented style), so the properties are clearly distinct from the page content. The tags and the type chips stay outside, on the page background (user decisions).

| Segment | Content |
|---|---|
| **Header** (always) | the Properties line and (collapsed) the preview |
| **One per type** (expanded) | the type's header and its rows, in the order the types were added |
| **Own properties** (expanded, always last) | the page's ad-hoc properties and "+ Add property" (present even with no own properties) |

| Property | Value |
|---|---|
| Segment colour | `surfaceContainer` (user decision: the "Container" tone, not Container low) |
| Corners | 24 dp at the outer corners of the whole stack (top of the header, bottom of the last segment), 4 dp where segments meet |
| Collapsed | only the header segment is shown, with 24 dp on all corners (bottom corners animate 4 ↔ 24 dp with the collapse) |
| Gap | 2 dp between segments (the page background shows through) |
| Padding | 8 dp inside each segment, so 24 → 16 dp (row groups) stays concentric at the outer corners |
| Margins | 5 dp above (after the chips), 24 dp below |

## Type chips

**Always visible**, collapsed or expanded (user decision): which types a page implements is never hidden. They sit between the tags and the container, on the page background (user decision), with 5 dp to the tags above and 5 dp to the container below (user decision).

| Property | Value |
|---|---|
| Type chip | 32 dp, 8 dp corners, `secondaryContainer` / `onSecondaryContainer`, Label Large; the type's 18 dp icon; trailing ✕ (18 dp icon, 24 dp target) removes the type |
| Incomplete type | an 18 dp `warning` icon in `error` after the name |
| Gap | 8 dp; wraps |
| Add type | outlined assist chip ("+ Add type", 18 dp `add` in `primary`) → menu of the types not on the page, each with its property names as a hint |
| Add tags | only while the page has no tags: "# Add tags" after "+ Add type", a low-emphasis chip (same 32 dp chip without the outline, 18 dp `tag` icon and Label Large in `onSurfaceVariant`); visible while the title or the properties are hovered or it has focus, always on touch; it fades in place (fast effects) and always keeps its space, so nothing moves (*proposed*) |

### A page without tags, types or properties

User decision 2026-11-15: such a page must not show the full segmented container. The reserved row of 2026-11-15 is replaced by the empty header below (user, 2026-11-17: "sooo much spacing between the first text and the name").

- Three outlined assist chips, the "+ Add type" style: **"+ Add type"** (its menu), **"+ Add property"** and **"# Add tags"**, overlaying the gap under the title (see "Empty header").
- "+ Add property" turns the gap into the add row (same component, aligned with the title; this one moves the text down, since the user asked for it). "# Add tags" opens the tags field in the tags line's place.
- As soon as anything exists (a tag, a type or a property), the chips and the container replace the gap in one motion: height default spatial, opacity fast effects (and back if everything is removed); no snap. A property added from here expands the container, so it is shown with its value focused.

### Empty header (decided 2026-11-17)

User decision: "this gap under the title needs to go and the chips just overlay the gap when they appear instead of having a row." Code: `EmptyHeader` in `PagePropertiesSection.kt`, values in `PropertiesMetrics` (`TitleBottom`, `EmptyHeaderGap`); tests `EmptyHeaderUiTest`, screenshots `EmptyHeaderScreenshotTest` → `app/build/properties-screenshots/empty-header-*.png`.

| Property | Value |
|---|---|
| Gap | title line box → first block: **2 dp + 32 dp = 34 dp** (the chips' height and the title's 2 dp margin); the first line of text starts 3 dp later (the block's own padding), **37 dp** under the title's line box. Before: 63 dp (2 + 5 + 32-dp reserved row + 21 + 3). A page without properties at all (a type's description, no properties backend) keeps 17 + 3 = 20 dp. |
| Why not 20 dp | the 32 dp chips (the M3 chip height) don't fit in 20 dp: with Inter, the title's descenders reach its line box's bottom and the first line's ascenders start 2.3 dp into its line box, so any chip in 20 dp would cover the title (being edited while the chips show) or the first line. 34 dp is the smallest gap with no overlap and keeps the chips optically centred: about 10 dp from the title's baseline to their top, about 9 dp from their bottom to the first line's capitals. |
| Chips | at the gap's top (2 dp under the title's line box), ending where the first block begins; one line, 8 dp apart; in a narrow window the line scrolls sideways instead of wrapping |
| Layout | the gap is the same with the chips shown or hidden: they are drawn over it, so nothing moves (zero layout shift, tested); long titles wrap above it as usual |
| Shown on desktop | while the pointer is over the header (breadcrumbs, title, gap) or the title has focus; also while focus is in a chip or the type menu is open |
| Shown on touch | while the title is focused (no hover); a tap on the hidden gap does nothing (hidden chips are neither clickable nor focusable); a press that started on shown chips completes even if the title loses focus meanwhile |
| Keyboard | **Tab** in the title moves focus to "+ Add type" (then "+ Add property", "# Add tags"); **Shift+Tab** goes back. The title never takes a tab character (it had none; pasted tabs were already spaces). No other shortcut existed. |
| Motion | in: opacity 0 → 1 (fast effects) and scale 0.88 → 1 (fast spatial), from the start edge, as the search entrance; out: the same back with fast effects; reduced motion: at once |
| Pages with a tag, type or property | unchanged (the approved layout above) |

## Properties line

| Property | Value |
|---|---|
| Content | "Properties" (Label Large, `onSurfaceVariant`), then the badge, then the chevron at the end |
| Badge | only while the page is incomplete: M3 large badge, 16 dp, `error` / `onError`, text "!" (11 sp medium); tooltip "N required properties missing" |
| Click target | **the whole line** expands/collapses (user decision), not just the label or the chevron; Enter/Space when focused |
| Shape | 40 dp high, 16 dp corners inside the header segment; 8 % state layer over the whole line on hover |
| Chevron | `expand_more` in a 40 dp slot, not separately interactive; rotates 180° when expanded (default spatial) |

### Expanded or collapsed

- A page opens **collapsed** (user decision, since the preview shows the important values); the state is remembered per page.
- Expanding and collapsing are animated; see "Motion".
- Collapsed shows the chips, the Properties line and the **preview**. Missing properties are **not** listed separately: the ! badge and the warnings on the chips are enough (user decision; the mockup's "collapsed still shows missing" switch is off).

## Preview properties

Answers "how many pages does this book have?" without expanding.

**Which properties:**
- A **type picks its preview properties** (e.g. Book → `author`, `pages`; Task → `done`, `due`).
- **One page can override** that per property: show a property the type doesn't preview, or hide one it does.
- **Own (ad-hoc) properties** can be previewed per page.
- Only top-level properties (not the ones inside `review: Deadline`).
- Both are set in the row menu (see "Row menu → Preview").

**Collapsed display:** one line per type, under the Properties line:

| Property | Value |
|---|---|
| Layout | a two-column grid: type name, then that type's previews; 16 dp between columns, 4 dp between lines, 8 dp above and below |
| Type name | Label Large, `onSurfaceVariant` (the type's name, e.g. "Book"); own properties use the label "Own" |
| Items | `name value`: name `onSurfaceVariant`, value `onSurface`; separated by `·` in `outline` with 8 dp each side; property order as in the type |
| Checkbox | no name, the value as text: `done` / `not done` |
| Missing | `due missing`, "missing" in `error` |
| Empty | `series empty`, "empty" in `outline` |
| Overflow | one line per type, ellipsized; on narrow windows (< 600 dp) the values wrap |

A type with no preview properties gets no line.

**Expanded:** the names of preview properties are drawn in **`primary`** (instead of `onSurfaceVariant`), a slight emphasis so you can see what the collapsed view will show.

## Expanded body

### Groups: segmented rows

- Each type's segment starts with a header, 32 dp: the type's 16 dp icon + name in Label Medium (12 sp medium, 0.5 spacing) `onSurfaceVariant`, plus `⚠ N missing` in `error` when incomplete. The own-properties segment uses `edit_note` and "Own properties".
- Below it the rows as a **segmented list** (user decision), for **own properties too**:
  - every top-level row is its own surface, `surfaceContainerHigh` (one tone above the segment);
  - 2 dp gaps; 16 dp corners at the top of the first and the bottom of the last row, 4 dp in between;
  - rows 44 dp min; a row's hover layer takes the row's corners;
  - a nested instance or group expands inside its row's surface.
- Because values are grouped by type, two same-named, non-shared properties (`Book.due`, `Task.due`) need **no** `due [Book]` chip here; the chip stays for places that list values outside their type (VISION §3).

### Rows

| Property | Value |
|---|---|
| Height | min 44 dp (segmented); padding 8 dp left, 4 dp right; corners from the segmented list (see Groups) |
| Hover | 8 % state layer |
| Label column | 168 dp (120 dp under 600 dp): 24 dp chevron slot, the primitive's 18 dp icon, the name (Body Medium 14 sp, `onSurfaceVariant`, `primary` for preview properties), ellipsized |
| Value | Body Medium 14 sp `onSurface`; values of all rows line up (nesting indents only the label, 20 dp per level) |
| Row menu | 32 dp `more_vert` icon button at the end; visible on hover/focus, always on touch |

Primitive icons: Text `notes`, Number `tag`, Checkbox `check_box`, Date `calendar_today`, Date & time `schedule`, Select `arrow_drop_down_circle`, Tag `sell` (*proposed*, see "Tag values"), List `format_list_bulleted`, Group `data_object`, a type instance the type's icon.

### Values

| Kind | Display and editing |
|---|---|
| Text, Number | edited in place; focused like a filled text field (`surfaceContainerHighest`, 4 dp top corners, 2 dp `primary` indicator); Enter or blur commits; a non-number is rejected with a snackbar and reverted |
| Checkbox | M3 checkbox (18 dp box, 40 dp target) |
| Date | text `21 Nov 2026`; click → **docked date picker** (`surfaceContainerHigh`, 16 dp corners, Monday first, today outlined in `primary`, selection filled `primary`; Set empty (if allowed), Today, Cancel) |
| Select | the choice + `arrow_drop_down`; click → menu of choices (selected = tertiary), plus "Empty" if allowed |
| List | outlined input chips (32 dp, 8 dp corners) with ✕, then a 32 dp `add` icon button → inline field, Enter adds and stays open |
| Type instance / group | 24 dp chevron in the label; collapsed shows a small type tag (`Deadline`, 20 dp, 6 dp corners, `surfaceContainerHighest`) and a summary of up to three values (`Mara · 3 Dec 2026`); expanded shows the child rows, indented |
| Explicitly empty | placeholder "Empty" in `outline` |
| Missing (required) | 18 dp `warning` + "Missing" in `error`; when the property may be empty, a compact "Set to empty" text button (24 dp, `primary`) right after it (user decision 2026-11-18: often wanted) |

Clearing a text value: a property that may be empty becomes *Empty*; one that may not becomes *missing*.

### Row menu

> **Menus: the mockup is not exactly to spec.** The HTML menus only approximate the M3 Expressive menu. When implementing, **use the menu component already implemented in the app** (the Compose M3 Expressive menu used by the slash menu, `[[` autocomplete, etc.), not the mockup's CSS or the values below. The values below describe the intent; the app's component wins wherever they differ (user decision, 2026-11-14).

M3 Expressive vertical menu, as in every Hiki menu (values from Compose `SegmentedMenuTokens` / `VibrantMenuTokens` and `Menu.kt`):

| Part | Value |
|---|---|
| Groups | items are split into **groups, each its own surface**, `tertiaryContainer` / `onTertiaryContainer`, separated by **2 dp gaps** (no divider lines); group corners 8 dp, the menu's outer corners 16 dp (top of the first group, bottom of the last); elevation level 2 |
| Group padding | 4 dp left/right, 2 dp top/bottom |
| Items | 44 dp; **16 dp** leading and trailing space; 12 dp between icon and text; 20 dp icons; **Label Large** (14 sp, medium, 0.1 spacing) |
| Item corners | 4 dp; the **group's first item 12 dp at the top**, its **last item 12 dp at the bottom**; a selected item 12 dp all round |
| States | hover/focus 8 % `onTertiaryContainer`; selected `tertiary` / `onTertiary` |
| Section labels | 12 sp medium, 0.5 spacing, 10/6 dp above/below, 16 dp leading |

| Item | When |
|---|---|
| Set to empty | the property may be empty (all own properties) and its value isn't Empty yet: a value, or missing (a never-filled value can be marked empty on purpose; user decision 2026-11-18) |
| Add subproperty | untyped own groups: opens the group and **the add row of "Adding a property" inside the group's row surface**, at the children's indentation: name plus required type, the same suggestions and dropdown, Add disabled until both are set (user decision 2026-11-15: subproperties need a type too). Any type works, including Select, List, Group and type instances. |
| **Preview ▸** | top-level properties: opens a submenu |
| Edit type "Book" | typed properties → the type editor (next mockup) |
| Rename | own properties: the name becomes an inline field |
| Remove property | own properties (danger colour); undo in the snackbar |

**Preview submenu** (cascading: opens beside the item, top-aligned with it, 4 dp gap; flips to the left when there is no room; opens on hover or click):
- **All "Book" pages**: selected if the type previews this property. Toggling changes the type and drops this page's override, so the page follows the type again.
- **Only this page**: selected if the property is previewed on this page. Toggling sets an override for this page (or removes it when the result equals the type's choice).
- Own properties only have **Only this page**.

### Adding a property

"+ Add property" (text button, end of the own-properties segment) turns into an **add row**:

```
[ Property name          ] [▤ Type*          ▾] (Add) ✕
```

| Part | Value |
|---|---|
| Name field | compact filled field, 40 dp, 4 dp top corners, 1 dp `onSurfaceVariant` indicator (2 dp `primary` focused); focused when the row opens |
| Type field | **required** (user decision): a filled dropdown field, 40 dp, min 140 dp; empty shows "Type*" in `onSurfaceVariant` with `category`; filled shows the chosen type's icon and name; `arrow_drop_down` rotates 180° while open (fast spatial) |
| Add | tonal button, **disabled until both name and type are set** |
| Cancel | 32 dp `close` icon button; Esc or a click outside the row (not in its menus/dialog) also cancels |

**Name suggestions.** While typing, a menu under the name field offers `Create “…”` and up to five names **used on other pages** (B5), each with its usual type as a hint. Picking a used name **preselects its usual type** (still changeable).

**Order of steps.** Name → Enter (or picking a suggestion): if the type is still empty the type dropdown opens; otherwise focus moves to Add. Picking a type moves focus to the name if it's empty, else to Add. Enter in the name field with both set adds.

**Type dropdown** (user decision): a searchable menu over **primitives and the collection's types together**, in the M3 Expressive menu style (tertiaryContainer):

| Part | Value |
|---|---|
| Structure | **three menu groups** (2 dp gaps, see Row menu for the menu values): the search field; the list; "Show all types" |
| Search | its own group: `search` icon + field "Search types", 44 dp, 12 dp corners, 16 dp leading space, 8 % `onTertiaryContainer` fill; focused when the menu opens; filters by name as you type, first match active |
| List | **ranked by use** (how often each type is used for properties across the collection, B5); **exactly five rows visible** (5 × 44 dp), the rest reachable by scrolling inside the list; each row: icon, name, and "Primitive" / "Type" as a trailing hint; the current choice is selected (tertiary) |
| Show all | its own group, always visible: `open_in_full` "Show all types" with the total count → opens the dialog |
| Keys | ↑/↓ move (including onto "Show all types"), Enter picks, Esc closes |
| Scrollbar | **the same overlay scrollbar as Ctrl+K search** (`ui-search.md` "Scrollbar"): takes no space, drawn over the rows only when the list overflows; thumb 4 dp at 24 % at rest, 6 dp at 40 % on hover, 64 % while dragged; 12 dp hit area, 6 dp from the edge, at least 32 dp long, draggable. Colour: the surface's content colour (`onTertiaryContainer` here, `onSurface` in the dialog). Track inset 4 dp at both ends (8 dp in the dialog). The dialog's list uses it too. |
| Width | 300 dp |
| No match | "No type matches “…”" |

**All types dialog** ("Choose a type"): basic dialog (28 dp corners, `surfaceContainerHigh`) with a search field (48 dp, fully rounded, `surfaceContainerHighest`, focused) and the whole list, grouped **Primitives** (in their fixed order) and **Your types** (alphabetical), each group a segmented list (2 dp gaps, 16 / 4 dp corners, `surfaceContainerHighest`) of two-line rows: icon, name, and a description (a primitive's meaning, a type's property names). Search matches names and descriptions; Enter picks the first. Picking closes the dialog and fills the type field. Action: Cancel (text button) in a **half-height actions strip** (user decision): 6 dp above, a 32 dp text button, 6 dp dialog padding below (44 dp instead of the usual 24 + 40 + 24).

The new property is added to **Own properties** (or, from "Add subproperty", to its group) and its value field focused. A name already used beside it (on the page, or in the group) is refused with a snackbar; `tags` is reserved at the top level only.

Adding a property **to a type** happens in the type editor, not here.

### Removing a type

The ✕ on a type chip:
- **No values set:** removed at once; snackbar with Undo.
- **Values set:** dialog (decided in VISION §3 "A value that loses its home asks the user"):
  - Headline: `Remove “Task” from this page?`
  - Body: "This page has values for 3 of Task’s properties. Keep them as the page’s own properties, or delete them?" and the values as a small segmented list (`surfaceContainerHighest`, 12 dp outer / 4 dp inner corners).
  - Actions: **Cancel** and **Delete values** as text buttons, **Keep values** as a tonal button (the confirming action, per the dialog-button decision).
  - Afterwards a snackbar ("Removed Task. Kept 3 values as own properties.") with Undo.

## Motion

Compose `MotionScheme.expressive()` (the reference HTML approximates it), with the same choreography as Ctrl+K search (`ui-search.md`).

| Token | Use |
|---|---|
| default spatial (500 ms, slight overshoot) | the body unrolling on expand; the preview shrinking at the same time |
| fast spatial (350 ms, overshoot) | rows scaling in; the header segment's bottom corners (24 ↔ 4 dp); the chevron |
| fast effects (150 ms) | opacity |
| emphasized (350 ms, no overshoot) | collapsing |

**The preview and the body trade height in one motion** (user decision). There must never be a snap: the preview is not hidden first and the body expanded afterwards.

**Expanding** (all start together unless a delay is given):

| Element | Starts at | Animation |
|---|---|---|
| Preview | 0 ms | height (and its 8 dp padding) to 0 (default spatial), fade out (fast effects) |
| Body (all segments below the header) | 0 ms | height from 0 to full, clipped (default spatial): it unrolls downwards while the preview shrinks |
| Header bottom corners | 0 ms | 24 → 4 dp (fast spatial) |
| Segments (type, own) | 60 ms, +40 ms each | fade in (fast effects) |
| Rows and segment headers, then "Add property" | 120 ms, +30 ms each from the top | fade in (fast effects) + scale from 0.88, origin top centre (fast spatial) |

**Collapsing:** the body fades out (fast effects) and its height goes to 0 (emphasized), while the preview grows back to its height (emphasized) and fades in from 120 ms; the header's bottom corners go back to 24 dp. No stagger on the way out.

Reduced motion (system setting): no animation, the state switches at once.

## Narrow windows and touch

- Under 600 dp: label column 120 dp; preview values wrap.
- Touch: row ⋮ always visible; "# Add tags" always visible; the empty header's chips while the title is focused ("Empty header"). Hover-only affordances must have a visible alternative.

## Focus indicators

The 2 dp `primary` focus ring (and the add row's type field's active indicator) follows **focus-visible** semantics, as `:focus-visible` in the reference: on desktop a click also focuses a clickable, but only focus after keyboard input shows the ring (user feedback 2026-11-15: the outline stayed after clicking the Properties line or a chevron). Keyboard focus while navigating with Tab is always visible. Text fields keep their focused indicator after a click (it shows where typing goes).

## Not chosen (still switchable in the mockup)

Kept as switches in the reference HTML for comparison; **not** part of the design:
- Type groups: **flat list** (`due [Book]` chips needed), **headers without surfaces**, **a surface per type** (one 16 dp card per type, plain rows inside).
- Container: **one container** around chips and properties, around **properties only**, or **none**.
- Own properties **without** a surface; the **Container low** / **Container high** tones.
- **Side panel** placement (docked side sheet on wide windows). Possibly later as an option.
- Opening **expanded**; the collapsed state **listing the missing rows**.
- Type chips **inside** the container (header segment), or as **group headers** (removed from the mockup).

## Open

- **Peek card**: hovering (desktop) or long-pressing (touch) a page link in the sidebar, the text or search results shows a small read-only card with the title, type chips and the preview properties. Proposed, not mocked yet.
- **Search results** (Ctrl+K): the second line could show the preview properties. Proposed.
- A page with only own properties: the preview shows an "Own" line only for own properties marked as preview (as mocked); nothing automatic. To confirm.
- Whether the "Empty" placeholder should stay italic (the tags lost their italic).
- The type editor: defining properties, shareable, may-be-empty, defaults, preview properties, retype with its dry run. Next mockup.
- Is the expanded/collapsed state per page synced or per device? Per device (B6, stored locally, never synced).

## Subproperties, preview names, nested previews (VISION.md §3, 2026-11-15)

**Built (UI):**
- A **typed Group** (a Group property its type defines subproperties for) shows the defined subproperties first, in their order, **missing required ones included** (warning + "Missing"), then any extra own values inside it.
- The **collapsed preview** uses a property's **preview name** ("KA number" for `ka.num`; a checkbox reads "KA number" / "not KA number") and includes **nested previewed properties** on their top-level type's line, as `resolvePreview` lists them. Nested rows the preview shows get the `primary` name like top-level ones.
- The row menu's **Preview** submenu appears on nested rows too; its two items write as at the top level (`property.setPreview`, `page.setPreview` with the nested path).

**Proposed — for user review:**
- Rows keep the property's own name; only the preview uses the preview name.
- The row menu's "Add subproperty" stays for own (untyped) groups only; a typed group's extra own children come from elsewhere (e.g. values kept after a definition is removed).

**Wired (backend merged).** A live group's rows come from `PropertyEntry.children` (defined subproperties first, missing ones included, then own and detached fields; merged where shareable); a group inside an instance from `registry.liveChildren`. Preview items are called by `PreviewItem.label`. `pageOverrides` keeps nested paths. New instances and typed groups get their nested defaults (`defaultRows(typeId, path, registry)`, `nestedDefaultRows`). Tested over the real store (`NestedPropertiesUiTest`, with `PropertiesFixture(extraChanges = …)`).

## Groups are containers (VISION.md §3, 2026-11-15)

**Built (UI):**
- A group (a typed Group property or an own group) **never shows Empty or Missing itself**, has no "Set to empty" in its row menu, and is never cleared to empty. Only its fields are missing or empty.
- A **typed group the page has no row for** still shows: its value reads "N missing" (its missing subproperties, counted through nested containers), it opens with the chevron or a click, and its subproperties show with missing ones included. Filling a field writes the group too, in the same operation (the groups above without a row, outermost first).
- The **collapsed preview** shows a nested item's state ("KA number missing") even when the group has no row. The group's own preview item shows only with something in it (its summary); otherwise it is left out.
- **Removing an own group** removes it with its fields; the snackbar says so: "Removed “loan” and its 2 fields" ("… and its field" for one).

**Proposed — for user review:**
- A group with nothing in it and nothing missing shows no text after its chevron (not "Empty").
- A typed group's missing count is the larger of the store's count and its rows' (missing fields plus nested containers' counts), so an absent group and a present one count alike.
- An own group explicitly set to Empty (from before) reads as a group with nothing in it.
- Wording "fields" (not "subproperties") on pages, as an own group's children aren't defined by a type.

Pure UI rules (no backend stub): the backend's group-is-never-empty semantics (completeness counts, chips) will make the type chips' missing counts agree.

## Computed properties on pages (VISION.md §4, 2026-11-15)

Reference HTML: `Protiki/databases/databases.html#physics` (a Subject page with the computed `grade`). Defined in the type editor ([ui-types.md](ui-types.md) "Computed properties"); the popover is the one of [ui-databases.md](ui-databases.md) "Computed values and the formula popover". Backend: D5 ([databases.md](databases.md)), wired.

- **Read-only.** A computed property's row has the usual label (the result type's icon, e.g. `tag` for a Number, as in the mockup; the type editor shows `function`), and as its value a borderless button (padding 6 / 8 dp, 8 dp corners, hover 8 %): the **`fx` marker**, the value ("–" when there is nothing to compute) and "read-only" (12 sp `onSurfaceVariant`); tooltip "Computed by the Subject type, read-only: click for the formula". It is never missing, empty or incomplete.
- **Click → the formula popover** for this page: the formula (highlighted), its inputs and value on this page, and **Edit in type “Subject”** (opens the type editor at that property) and Close (no "Open" on its own page).
- **Preview:** when previewed, it shows in the collapsed preview as "grade `fx` 2.3".
- **Row menu:** no "Set to empty"; Preview ▸ and Edit type as for other typed properties.
- Elsewhere the same marker and popover apply: database cells, group headers, embedded chips in text.

**Implementation notes (2026-11-16, proposed — for user review):**
- Values come from `engine.observeComputed(pageId)` merged into the rows; the icon is the result type's (`ComputedSchema.resultType`). Numbers show with at most 2 decimals (the language's `format`); there is no per-property display format, so the popover shows "Value **2.33**" without "shown as 2.3".
- A broken formula shows `fx` + `error` 16 dp + "Formula error" in the row, "grade fx Formula error" (in `error`) in the preview, and the message in the popover ("Formula error: …").
- The popover's inputs are the formula's top-level `val`s (`traceComputed`), each with its value in semibold; no explanatory text ("average of 3 written") — the core doesn't describe values.
- **Row menu "Edit type “Book”"** is now enabled for every typed property: it opens the type editor with that property expanded (as the popover's "Edit in type “Book”").
- The popover is a pane titled by its head for assistive technology (Compose has no dialog role).

## Tag values (G30, 2026-11-16, all *proposed*)

A `Tag` property (properties.md §1.10) names one of the workspace's tags. Built as below, for review:

- **Type dropdown**: "Tag", hint "One of the workspace’s tags", after Select, icon **`sell`** (Number already uses
  `tag`, the `#`; `sell` is the database header's tags icon and core's completion icon).
- **Value**: `#physics` (Body Medium, `onSurface`) + `arrow_drop_down`, a value button like a select's; "Empty" /
  "Missing" as for every value.
- **The tag picker** (`properties/TagPicker.kt`, the app's `HikiMenu`): a search field "Find or create a tag"
  (focused), then the workspace's tags whose name starts with what is typed (a typed `#` ignored, case ignored), most
  used first, at most 8, each `#name` with the hint "N pages" and the current one selected; **`Create “#…”`** (`add`
  icon) when the typed text is a valid tag no page has (any case); "No tags" when nothing matches; then **Empty** in its
  own group when the property may be empty. Enter picks Create when offered, else the first tag. Each pick is one undo
  step.
- **Normalizing**: like the tags line (`normalizeTag`, `planSetTags`): trimmed, no leading `#`; text that leaves no
  valid tag ("#", over 200 characters, control characters) is refused ("“…” isn’t a tag."). Picking the same tag writes
  nothing; a different case is a change.
- **`[Tag]` lists**: the list chips show `#name`; the `add` button ("Add tag") opens the tag picker instead of the
  inline field, without the list's own tags (a tag already in it, any case, isn't added twice).
- **Database cells**: a Tag column shows `#physics`, its header uses `sell`, and a click opens the same picker
  (ui-databases.md note 41). A "this page" chip still shows the bare text ("= physics", as in the mockup).

## Restricted viewers (approved 2026-11-21)

Reference HTML: `Protiki/property-access/property-access.html` (screen 2, "The page as seen"). Who and what: [ui-share.md](ui-share.md) §1.10. Applies to guests, link holders and organization members outside the workspace; workspace members see the page as above. Driven by the viewer's capabilities `viewPropertyValues`, `editPropertyValues`, `editPageTypes` and whether the page is editable for them.

- **Values hidden** (Can view properties off): the tags line and the type chips show; the container doesn't. In its place one segment "Properties are hidden" (`visibility_off` 18 dp, Label Large `onSurfaceVariant`; `surfaceContainer`, 24 dp corners, as tall as the header segment).
- **Values read-only** (Can view properties on, Can edit off, or a Can view page): each value as plain text at full contrast (`onSurface`), no hover layer; checkboxes as read-only M3 checkboxes; instances show their type tag and summary (the chevron still opens them); empty values "Empty" in `outline`. Computed values are unchanged.
  - On a page they **can edit**: a 16 dp `lock` in `outline` after each read-only value and after the tags, always shown; tooltip "Read-only for you", and a click on the value shows the same hint.
  - On a page they **can only view**: no locks (the whole page is read-only).
- **Never** for them: "Add type", the ✕ on type chips, "Add property", "Add tags", a row's ⋮ menu (its place stays, so values line up). Tags are read-only unless Can edit properties. Without own properties there is no own segment; the last type's segment ends the stack.
- An empty page shows only the empty header's gap (no chips).
- Without Can view properties the values never reach the client, so "Properties are hidden" comes from the capability, even when the page has nothing else to show.
- **Implementation (2026-11-21):** `LocalPropertyCapabilities`, fed by the shell from `AccessPolicy.capabilitiesOn(page)` (`viewPropertyValues`, `editPropertyValues`, `editPageTypes`, `edit`); local workspaces: everything. Debug only: `HIKI_DEBUG_PROPERTY_ACCESS` (desktop) or `?debugPropertyAccess=` (web) overrides it with `member`, `editAll`, `editView`, `editNone`, `viewView` or `viewNone`.

## Backend follow-ups

B1–B6: done, see "Backend work required" at the top. The review's re-attach ("Keep separate") and type-deletion dialogs: properties.md §1.4, §2.5 and §7.

## Implementation notes (2026-11-15)

Code: `app/…/properties/` (`PagePropertiesBackend.kt` the read side, `PropertiesModel.kt` the pure view model,
`PagePropertiesState.kt` actions, `PagePropertiesSection.kt` / `PropertyRows.kt` / `PropertyValues.kt` /
`AddPropertyRow.kt` / `PropertyDialogs.kt` / `PropertyDatePicker.kt` / `PropertiesMotion.kt`, every measurement in
`PropertiesMetrics.kt`), glyphs in `icons/PropertySymbols.kt` and `icons/TypeSymbols.kt`. Every change is one operation
through the page editor's pipeline (`PageEditorState.submitPropertyChanges`), so it is one undo step of the page and
Ctrl+Z undoes it; a snackbar's Undo only undoes if that operation is still the page's newest step. Snackbars go through
the shell's host (`ui/snackbar/HikiSnackbars.kt`). Tests: `PagePropertiesUiTest`, screenshots
`PagePropertiesScreenshotTest` → `app/build/properties-screenshots/`, both against a real store seeded with the
mockup's page (types with icons, preview flags, tags, the expanded state); nothing is substituted.

**Backend wiring.** `PagePropertiesSource` (implemented by `StorePageProperties`) is the read side only: one snapshot
per load (`resolvePageProperties`, `resolvePreview` over the page's overrides, the tags from `PageProperties.tags`),
`loadPropertyUsage` (B5) and the per-device expanded state (B6, `isPropertiesExpanded` / `setPropertiesExpanded`). The
writes call the core planners directly: `previewAddType` + `planAddType(…, memberships)` (the new type goes after the
others), `planKeepSeparate` planned against the page as it is after the add, `planRemoveType`, `planSetTags`,
`planAddOwnProperty`, `property.setPreview` / `page.setPreview`. Usage is loaded once when the add row opens; the
suggestions (`suggestPropertyNames`) and the dropdown's ranking (`rankTypeChoices`) are computed from it in memory.

**Proposed (not decided with the user):**
- **Type icons**: `TypeDefinition.icon` is drawn from a curated set of 22 Material Symbols (`TypeSymbols`: menu_book,
  task_alt, person, group, event, location_on, home, work, school, movie, music_note, restaurant, flight, lightbulb,
  folder, article, star, favorite, bookmark, label, checklist, flag); any other name, or none, shows `category`. The
  set grows with the type editor's icon picker.
- **Inactive types** (`PageProperties.inactiveTypes`: a membership whose type was deleted concurrently): no chip and no
  segment; their values show as own properties, like values kept after removing a type, with no extra marker. The type
  is gone for every page and its deletion dialog already warned, so a per-page hint would only point at something that
  can't be undone from the page.
- **Own Select**: offered in the add row ("One of a few choices"). It starts without choices; its menu has a search
  field "Find or create a choice" that filters the choices and offers `Create “…”` (Enter creates, or picks the first
  match). Creating re-declares the select with the new choice appended and picks it, in one operation. Renaming,
  reordering and deleting choices wait for a proper editor (the type editor's select editing could be reused).
- **A suggestion keeps its usual value type**: picking a suggested name preselects its usual type, and while that stays
  selected the property gets exactly that type (a list of numbers, a select with the choices used elsewhere), not the
  bare primitive.
- **`tags` is refused** as an own name with a snackbar ("“tags” is reserved for the page’s tags."), in the add row and
  when renaming a top-level own property; nested own properties may be called `tags`.
- **A new own Checkbox** starts unchecked (not *Empty*), as before; the other primitives start *Empty* with their
  declared type.
- **The dropdown's ranking** appears once the usage has loaded (it is read when the add row opens); until then the
  fixed order shows.
- **Menus use the app's component values** (user decision), so the type dropdown is 280 dp wide (the app's menu maximum,
  not 300), its rows are 48 dp (five visible = 5 × 48 + 4 × 2 dp), and its search field uses the item metrics (48 dp,
  12 dp padding, 8 dp icon gap, Body Large) with the spec's 12 dp corners and 8 % fill. The add-type menu shows a
  type's property names as the item's second line (the app's menu has no ellipsized trailing hint).
- **Chevron motion**: the spec says default spatial in "Properties line" and fast spatial in "Motion"; implemented as
  default spatial (as the reference HTML).
- **"List"** in the add row creates a list of text (unless a suggestion's usual type says otherwise).
- **Date & time** is shown in UTC ("21 Nov 2026, 09:00"); picking a day keeps the time (09:00 for a new value).
- **A value of the wrong kind** (after a retype it didn't survive) shows as text with a `warning`; required-but-empty
  shows as Missing.
- **A missing instance or group** is created (with its type's defaults) by clicking its Missing value.
- **Leaving the add row**: Esc, ✕, or focus leaving the row (not into its menus/dialog) for 150 ms cancels; a click on
  a non-focusable spot of the page that doesn't move focus doesn't.
- **Hover-only actions** ("# Add tags"; the empty header's chips, see "Empty header"): shown while the pointer is over the title or the properties section (not the whole page).
- **Focus-visible** (`ui/FocusVisible.kt`, shared by the app): `TrackInputModality` around the window's content records whether the last input was a key press or a pointer press; menus, the date picker and the "Choose a type" dialog feed it too (they get their input apart from the window). `focusVisible(interactionSource)` = focused and last input a key; `focusRing` uses it everywhere in the properties (chips, the Properties line, chevrons, the tags line, text buttons, value buttons such as the date and select triggers, the add row's type field, the dialog's rows).
- **Subproperties**: "Add subproperty" opens the add row with the group as its parent (`AddPropertyDraft.parent`); the subproperty is written as a value plus `value.declare`, like a top-level own property. Its row's name field lines up with the children's icons.
- **Below the container**: 21 dp in the editor, so the first line of text is 24 dp below (blocks have 3 dp padding).
- **Reduced motion** is read from the system on web (`prefers-reduced-motion`) and Android (animator scale 0); desktop
  has no portable setting and animates.
- **A page without tags, types or properties** shows the empty header (see "Empty header", decided 2026-11-17).
