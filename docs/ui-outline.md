# Outline view

> Status: **approved 2026-11-27** ("Outline view looks good") with every ★ recommendation of the mockup's Alternatives
> panel. Mockup: `mockups/outline.html`; frozen reference copy `Protiki/outline/outline.html`. Built 2026-11-27 (see
> "Code" and "Tests" at the end). The minimum of two headings is the coordinator's decision of the same day.

A page's headings as a navigable outline: a minimap of dashes at the pane's end in wide windows, a searchable menu
from the top bar (and Ctrl+Shift+O, and the command palette) everywhere, a bottom sheet from the page title on phones.
It shows where you are (scroll-spy) and jumps to a heading.

## 1. Decisions (the ★ choices)

| Question | Decision | Alternatives not taken |
|---|---|---|
| Wide windows (≥ 840 dp) | **A · Minimap**: dashes at the pane's end, hover lists the headings | B · docked side panel; C · the button's menu only |
| Top-bar button with A | **Always** shown (while the page has an outline): the bar never changes with the window or Page width; keyboard and touch get the same entry | Only when no minimap fits |
| Button position | **After Redo** (the bar's last icon) | Before the avatars |
| Current section | **Reading line at ⅓** of the view: the last heading above it is current; right after a jump the target stays current until the user scrolls | Line at the top |
| After a jump | **Brief tint** | Nothing |
| Headings in folded callouts | **Listed** (with `unfold_more`); picking one unfolds the callout | Hidden |
| Callout titles | **Not listed** | Listed |
| Minimap: current dash | **`primary`** | `onSurface` |
| Phone: opened from | **The page title with ▾** (the phone bar has no room for another icon) | Top-bar icon; small FAB |
| Phone: list in | **Bottom sheet** | Menu |
| Table of contents block (`/toc`) | **Not now** | Offered |

Coordinator: the outline (minimap, button, phone title, shortcut, palette entry) shows **only from two headings on**
(`PageOutline.MIN_HEADINGS`, one constant). With fewer, everything is hidden and Ctrl+Shift+O shows the snackbar
**"This page has no headings"**.

## 2. What is listed

- H1, H2 and H3 blocks in page order, also inside quotes and callouts (`PageOutline.entries`). Their text as shown:
  inline markers hidden, links as their titles, line breaks as spaces. An empty heading is left out (it drops out while
  its text is deleted, and the outline follows typing in the active block live).
- Not listed: callout titles, database blocks (and every other block kind).
- A heading inside a collapsed callout (for this viewer) is listed with a trailing `unfold_more` (18 dp in the sheet,
  the menu's 20 dp trailing icon in menus); picking it unfolds every collapsed callout around it first (§5).
- Indentation: menus 16 dp more per level (H2 +16, H3 +32 dp before the label); the sheet likewise (row padding 12 /
  28 / 44 dp).

## 3. Wide windows

### Minimap (A)

Measurements from the mockup (its Measure button):

| Part | Value |
|---|---|
| Dash per heading | H1 **20 dp**, H2 **14 dp**, H3 **8 dp** wide; 2 dp high, 1 dp corners; end-aligned |
| Pitch | **12 dp** per dash |
| Lane end | **16 dp** from the pane's end: the same line as the top bar's last glyph (end inset 4 dp + half of a 48 dp button − 12 dp) |
| Lane padding | 8 dp above and below the dashes; 16 dp of pointer room before them (hovering it counts) |
| Vertical place | centred in the page area, at least 24 dp from its top and bottom |
| Many headings | the lane never outgrows the view: the pitch shrinks to fit, down to **4 dp**; beyond that, neighbouring headings share a dash (equal runs; the dash shows the highest level among them, is current when any of them is, and jumps to that highest one). `minimapLayout` |
| Colours | `outlineVariant`; the current section's dash `primary` (colour change on `fastEffects`) |
| Shown when | the free space right of the page column ≥ **60 dp** (16 end + 20 widest dash + 24 clear); with Page width Full never |

Hovering the lane opens the **hover panel** over it: the vibrant HikiMenu (`tertiaryContainer` group, 280 dp, one
group of the headings, the current one in the selected colours `tertiary` / `onTertiary`), its end on the lane's end
and its top at the lane's top, kept inside the window; at most the page area's height less 16 dp (it scrolls). It
closes 250 ms after the pointer has left both the lane and the panel. A click on an entry (or on a dash) jumps.

Room for comments: comments will put their threads to the right of the page column. The minimap stays at the pane's
far end, so the comments margin goes between the column and the lane (nothing is built for comments yet).

### Top-bar button and menu

- `toc` (24 dp, Material Symbols Rounded) as a standard M3 icon button **after Redo**, tooltip
  **"Outline (Ctrl+Shift+O)"** ("Outline (⇧⌘O)" on Apple). Shown only while the page has an outline. It toggles: a
  click while the menu is open closes it.
- It opens the **searchable menu** (HikiMenu, the source of truth for its look): **280 dp**, end-aligned with the
  button's 40 dp visual and **4 dp** below it (`HikiMenuPlacement.BelowEndWithGap`); two groups: the search field
  ("Find a heading", the property dropdown's field: 48 dp, 12 dp corners, 8 % fill, focused on open) and the headings
  (48 dp HikiMenu items, scrolling; the whole menu at most 560 dp high and inside the window). "No headings match" when
  the search finds nothing (every word must occur, ignoring case).
- The current section is the selected item; the keyboard highlight starts on it (§7).

## 4. Current section and jumping

- **Scroll-spy**: the current section is the last heading whose first line's top is above the reading line at **⅓ of
  the view's height** (headings in folded callouts are skipped). It drives the minimap's `primary` dash and the menus'
  and sheet's selected row.
- **Jump** (menu, hover panel, dash, sheet, Enter): the heading's **text lands 24 dp below the top bar** (the top of the
  page's list), scrolled smoothly when it is on screen and directly otherwise; at the page's end it goes as far as the
  page allows; with reduced motion (Settings → Motion, or the system's, `LocalReducedMotion`) it scrolls without
  animating. The heading jumped to **stays current until the user scrolls** (a short last section can never reach the
  line).
- **Tint**: the heading gets `secondaryContainer` behind its text for **1600 ms**: fading in over the first 12 %, held
  until 55 %, fading out; it reaches 8 dp past the text on each side, from 4 dp above its first line to 2 dp below the
  block, 8 dp corners. Inside a callout it is drawn on the callout's box, under the text.
- **The caret stays where it was** (Notion's behaviour): jumping only scrolls.

## 5. Folded callouts

Picking a heading inside a collapsed callout unfolds that callout (and any collapsed callout around it) for this viewer
only, as the chevron does (folds are per viewer, not stored: callouts.md), waits for the unfold to settle, then jumps.

## 6. Phones (compact windows)

- No minimap and no top-bar icon. With an outline, the **page title in the top app bar** becomes a button: the title
  (titleLarge, ellipsized) and a 24 dp `arrow_drop_down`, 40 dp high, fully rounded, 8 dp padding before the text
  (drawn 4 dp into the title's place), 4 dp after the arrow. Without an outline it is the plain title.
- It opens a **modal bottom sheet** (`surfaceContainerLow`, M3 drag handle, opened fully expanded): the title
  **"Outline"** (titleLarge, 16 dp in) and the headings as 48 dp fully rounded rows, text at 16 dp from the screen edge
  (4 dp list inset + 12 dp padding), H1 in titleMedium `onSurface`, H2/H3 bodyLarge `onSurfaceVariant`, the current one
  in `secondaryContainer` / `onSecondaryContainer`. Picking a row closes the sheet, then jumps.

## 7. Keyboard

- **Ctrl+Shift+O** (⇧⌘O) opens the menu (wide) or the sheet (phone) from anywhere on a page, and closes it again; on a
  page with fewer than two headings it shows the snackbar "This page has no headings". Not on the types' screens, and
  not while search, the palette or a dialog is open.
- Menu (focus in its search field): **↑/↓** move the highlight (wrapping), **Home/End** go to the first/last heading
  while the field is empty (otherwise they move the caret in the field), **Enter** jumps to the highlighted heading,
  **Esc** closes.
- Sheet: the current row has focus when it opens; **↑/↓**, **Home/End** move focus, **Enter** jumps, **Esc** closes.
- **Web**: the capture-phase `keydown` listener (`interceptShortcutKeys`) takes Ctrl/Cmd+Shift+O and calls
  `preventDefault` before the browser acts. Ctrl+Shift+O is Chrome's bookmark manager and Firefox's Library; neither is
  a reserved (non-cancellable) key in those browsers, unlike Ctrl+N/T/W. The web build compiles with it; not yet tried
  in a real Chrome, Firefox or Safari.

## 8. Command palette

**"Page: Outline"** (`page.outline`, shortcut label Ctrl+Shift+O, keywords headings, table of contents, toc, sections,
jump), listed only while the open page has an outline (ui-command-palette.md: only commands that can run now).

## 9. Not now

- The `/toc` block (an inline list of links after the intro, useful in HTML/PDF export).
- The docked side panel (B) and a tree with collapsible sections.
- The comments margin (§3 keeps room for it).

## Deviations from the mockup

- Menu items are the app's HikiMenu items (48 dp, bodyLarge) rather than the mockup's 44 dp / 14 sp: HikiMenu is the
  menus' source of truth.
- The hover panel is kept inside the window (8 dp margin) rather than inside the page area.
- Added after review (2026-11-27): the minimap's cap for many headings (§3).

## Code

- `outline/PageOutline.kt`: which headings, `MIN_HEADINGS`, the search.
- `outline/OutlineState.kt`: per open page; entries (live), scroll-spy (`current`), `jumpTo` (unfold, scroll, tint),
  the jump lock released on scroll.
- `outline/PageOutlineHost.kt`: the shell's link to the open page's outline (open/close for the button, the phone
  title, Ctrl+Shift+O and the palette).
- `outline/OutlineUi.kt`: minimap and hover panel, top-bar button and menu, phone title and sheet; `OutlineMetrics`.
- `editor/OutlineArrival.kt`: the tint and the editor geometry the jump needs (`textTopInset`).
- `shell/PageContent.kt` (registers the outline, places the minimap), `shell/AppShell.kt` (button, title, shortcut,
  snackbar, palette entry), `shell/ShellShortcuts.kt` (`ShellShortcut.Outline`), `WebLifecycle.kt` (web interception).

## Tests

- `PageOutlineTest` (common): listed kinds and text, callout titles/databases/empty excluded, folded callouts, the
  two-heading minimum, search.
- `OutlineUiTest` (jvm, a real page over SQLite): fewer than two headings hide everything; a dash per heading on the
  16 dp end line and the hover panel; no minimap without 60 dp; scroll-spy at ⅓; a jump lands 24 dp below the top,
  tints and keeps the caret; the jumped-to heading stays current until a scroll; a folded callout unfolds; the menu's
  keyboard (↓, End, Enter, typing, Esc); the phone title's sheet with ↓ and Enter.
- `MinimapLayoutTest` (common): the 12 dp pitch, shrinking to 4 dp, shared dashes.
- `OutlineUiTest` also: the button toggles; 300 headings keep the lane inside the view.
- `OutlineShellUiTest` (the app shell over a real session): "Page: Outline" from the palette leaves the focus in the
  menu's search field; Ctrl+Shift+O closes and reopens it.
- `ShellShortcutsTest`: Ctrl+Shift+O.
