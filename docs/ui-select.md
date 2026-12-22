# Select choices: order, colour, icon (UI spec)

**Status: approved 2026-11-24** (the user's decisions are in "Decisions" at the end; where this text and the
decisions differ, the decisions win). Backend: properties.md §1.11, `OPS_VERSION` 17. Mockup:
[`mockups/select-choices.html`](../../mockups/select-choices.html) (the bar's switches start on the decisions, marked ✓;
the other options stay for comparison). Roadmap item "Better select type" (written by the user):

> First of all, the search term "choices" should also find select, since that is a common synonym. Next, choices
> should be able to be reordered and have colors and icons. This is placed to the left in the chip, a circle in that
> color that you can press (it gives you a selection of colors and the option to choose a custom color) and an icon
> which is the "add reaction" icon. The titles of board cards should be chips with the background color of the
> property.

Builds on ui-types.md ("Expanded detail" → Choices), ui-properties.md ("Values"), ui-databases.md ("Table", "Board"),
ui-sidebar.md "Menus" (the M3 Expressive vertical menu, vibrant `tertiaryContainer`) and ui-types.md "Icon picker".

## Search (built)

The type pickers (the add row's type dropdown, "Choose a type", the type editor's Type field) also match **search
keywords**: Select has `choices`, `options`, `dropdown`, `enum`. A keyword matches when it **starts with** the query
("cho", "option"); labels keep matching anywhere. `PropertyPrimitive.keywords`, `TypeChoice.matches(query)`;
`TypeChoiceSearchTest`. There is no separate Multi-select type (a multi-select is a List of Select), and no slash
command lists property types, so nothing else needed the synonyms.

## Colours

| Part | Value |
|---|---|
| Stored | a preset **name** or a custom seed `#rrggbb`; none = "No colour" (properties.md §1.11) |
| Presets | 10, in this order: Gray, Brown, Red, Orange, Yellow, Green, Teal, Blue, Purple, Pink |
| Theme | a colour is never drawn as stored: each maps to a **tonal pair per theme**, derived like M3's colour roles from a hue and chroma (`TonalPalette` of material-color-utilities): light **container T93 / on-container T36**, dark **container T37 / on-container T91**; the **dot** (the colour's identity: editor circle, palette swatch, "dot" style) T63 light / T75 dark. Chroma is capped (≈ 36 HCT for containers) so every pair keeps ≥ 4.5 : 1 text contrast in both themes |
| Custom | the seed's **hue** (and capped chroma) only: its tone is replaced by the theme's tones, so a dark navy seed still gives a readable pale-blue chip in light and a deep-blue one in dark |
| No colour | the neutral roles: `surfaceContainerHighest` / `onSurfaceVariant`; its circle is an empty dashed `outline` ring |

## The choices editor (type editor, expanded Select property)

Replaces ui-types.md's "Choices (Select only): input chips with ✕ and an Add choice… field". Label "Choices" with the
hint "in this order on menus and the board".

**A · Chips** *(recommended: what the roadmap describes)*, wrapping, 8 dp gaps:

| Part | Value |
|---|---|
| Chip | M3 input chip: 32 dp, 8 dp corners, 1 dp `outlineVariant`, `surfaceContainerHigh`, padding 4 dp; Label Large |
| 1 · Colour circle | 24 dp target, 16 dp circle in the dot tone (1 dp ring at 16 % `onSurface`); "No colour": dashed ring. Opens the **palette**. Tooltip/label "Colour: Blue" |
| 2 · Icon | 24 dp target: the emoji (16 sp) or, without one, `add_reaction` 18 dp `onSurfaceVariant`. Opens the **emoji picker**. Label "Add icon" / "Change icon" |
| 3 · Label | ellipsized at 200 dp. Double-click or F2: inline field (same chip, 2 dp `primary` indicator), Enter/blur renames, Esc reverts |
| 4 · ✕ | 18 dp `close`; removes (as today: at once, or the retype dialog when pages use the choice) |
| Add field | "Add choice…", 32 dp, after the last chip; Enter adds and keeps focus |
| Reorder | drag the chip (anywhere but its buttons): pointer drag after 5 dp; **touch: press and hold 350 ms**; the chip lifts (level 4, scale 1.04), its slot stays at 32 % opacity, siblings reflow live; keyboard: **Alt + ← / →** on the focused chip. Hint under the list: "Drag to reorder · Alt + ← / → moves the focused choice" |
| Keys | Tab focuses chips; F2 rename; Delete/Backspace remove |

*Alternative* "Editor chips: Filled": the chip itself in its tonal pair (a preview of the value). Rejected for the
recommendation: next to each other, 6 coloured chips plus coloured circles are noisy, and the circle the user asked
for only makes sense on a neutral chip.

**B · Rows** *(alternative)*: a segmented list (2 dp gaps, 12/4 dp corners, `surfaceContainerHighest`, 48 dp rows):
`drag_indicator` handle, colour circle, icon, label, ✕; "Add choice…" under it. Easier drag targets on phones and
long lists; the roadmap says "chip", so A is recommended, B could serve phones only.

**New choices** *(recommended: "Next colour")*: a new choice gets the first preset no other choice uses (cycling), so
boards are colourful without extra steps; switch "No colour" starts them neutral. Either way the colour rides in the
same `property.setValueType` that adds the choice (a new choice keeps its incoming style).

## Colour palette

Opened by the colour circle. **The M3 Expressive vertical menu** (vibrant: `tertiaryContainer` /
`onTertiaryContainer`; the `ui.colorStyle = standard` setting switches it to `surfaceContainerLow` like every menu),
280 dp, two groups 2 dp apart (16 / 8 dp corners, 4 dp padding):

| Group | Contents |
|---|---|
| 1 | label "Colour of “In progress”" (Label Medium, 80 %); a **swatch grid**, 6 per row: "No colour" (`format_color_reset`), then the 10 presets; 40 dp targets, 28 dp swatches in the dot tone; hover: tooltip with the name (400 ms) and the swatch morphs from circle to 10 dp corners (fast spatial); the current one shows `check` and a 2 dp `onTertiaryContainer` ring. Under it, when any exist, "Custom" with up to 6 recently used custom colours |
| 2 | item **"Custom colour…"** (`palette`, trailing the current hex if custom). Expands in place: a **Hue** slider (28 dp track painted with the hue circle, 4 × 36 dp handle; **12 dp above and below the track**, and a **32 dp preview circle** of the chosen colour, dot tone, 12 dp right of the track: user decision 2026-11-24), a hex field (`#rrggbb`), and the resulting **Light / Dark** chip pair as a live preview; **Cancel** / **Apply** (filled in `onTertiaryContainer`) |

Picking a swatch applies at once and closes (`property.setChoiceColor`); Esc closes. Keys: arrows in the grid, Enter
picks. **Hue only** (decided; no vividness slider): tone is fixed by the theme, and a custom colour keeps its seed's
chroma, capped.

On phones the palette is a **bottom sheet** (drag handle, 28 dp top corners, same groups).

## Emoji picker ("add reaction")

`add_reaction` means an emoji, so the picker is **emoji-first**. It reuses the type icon picker's popover
(ui-types.md "Icon picker"): 376 dp, `surfaceContainerHigh`, 16 dp corners, level 3, 12 dp padding.

| Part | Value |
|---|---|
| Search | 48 dp, fully rounded, `surfaceContainerHighest`, "Search emoji", focused on open; matches names and keywords ("done", "urgent", "bug") |
| Categories | a row of 36 × 32 dp icon tabs (history, check_circle, sentiment_satisfied, eco, restaurant, sports_soccer, lightbulb, emoji_symbols, flag) that scroll the body to their section; hidden while searching |
| Body | 296 dp, scrolls: **Recent** (up to 16, this device), **Status** (a curated first section for select choices: ✅ ⛔ ⏳ 🔥 👀 📝 🐛 …), then the Unicode groups; 8 columns of 40 dp cells (12 dp corners), emoji at 24 sp; the current one `secondaryContainer` |
| Footer | "181 emoji" / "4 matches"; **Remove icon** (text button) when the choice has one |
| Picking | sets the icon (`property.setChoiceIcon`) and closes; Esc closes |

The app needs a bundled emoji list with names/keywords (Unicode CLDR short names; the mockup has 181) and renders with
the platform's colour emoji font (Noto Color Emoji on Android/Linux, Apple/Segoe elsewhere; the web build may need
Noto Color Emoji as a lazily loaded font, like KaTeX).

**Emoji + Icons (decided 2026-11-24):** a two-segment connected button group **"Emoji | Icons"** under the search
(32 dp, selected `secondary` / `onSecondary`). Icons is the type icon picker's curated Material Symbols set
(`TypeSymbols.pickerNames`, with its keywords; drawn 24 dp `onSurfaceVariant`), stored as the symbol name; its search
says "Search icons" and the category row is hidden. The tab opens on the current icon's kind. Emoji on choices is
fine (the user, 2026-11-24); type icons stay Material Symbols only.

## Values: chips everywhere

A choice is shown as a **value chip** wherever a value is shown: page properties, table cells, list values
(a List of Select is several chips), the default value field, card properties on the board, the select menus.

| Part | Value |
|---|---|
| Chip (cells, cards) | 24 dp, 8 dp corners, padding 0 8 dp, Label Medium 12/16 sp 500; the emoji 14 sp 4 dp before the label; tonal pair of the colour; ellipsized |
| Chip (pages, board headers) | 28 dp, padding 0 10 dp, 14/20 sp; emoji 16 sp |
| Button | the chip sits in the existing value button (hover 8 %, `arrow_drop_down` 20 dp on hover/focus) |
| Empty | unchanged: "Empty" in `outline` |

**Tonal** fill (decided).

**Select menus** (cell, page property, default value): the vertical menu as today, items as **icon + text**
(decided 2026-11-24; icon moved to the end 2026-11-25): the 20 dp leading slot holds a **10 dp dot** in the colour's
dot tone (an outlined ring in the item's content colour at 60 % for "no colour"), 8 dp gap, the plain label, and the
choice's **icon at the end of the row** (emoji 18 sp or symbol 20 dp; nothing without one, so a choice without an
icon leaves no gap). Every label starts at the same edge, with or without an icon ("Empty" and "Create …" use the
same 20 dp slot). Selected: `tertiary` item with a trailing `check`. "Empty" in its own group.

## Board

The board's columns are the grouping select's choices **in choice order**, then "No value" (unchanged). New:

- **What "titles of board cards" means.** In the code (`DatabaseBoard.kt`) a column is a rounded `surfaceContainerHigh`
  container whose header is the choice label plus a count; a card is a page whose title is the page's title. A
  column looks like an M3 card, and the only "title" that is the property's value is the column header; card titles
  are page titles, which have no colour of their own. **Decided (A): the column header is the choice's value chip**
  (28 dp, its tonal pair, icon) followed by the count; "No value" stays plain `onSurfaceVariant` text. Card titles
  and the column surface are unchanged.
- **Card properties** that are selects (or lists of selects) show as 24 dp value chips.
- **Reordering columns** (decided 2026-11-24): a column drags by its header (pointer: after 5 dp; touch: press and hold;
  the column lifts, level 4; the others make room). "No value" stays last and doesn't drag. A board is either **in sync**
  (its columns follow the choice order; the default, and every existing board) or has **its own column order**:
  - **In sync**, a drag moves the choice: `property.moveChoice` (needs Schema Edit on the type; without it the drag
    goes straight to "its own order" below). Snackbar **"Moved “Done” for every board and menu"** with the action
    **"Only this board"**: one operation that moves the choice back (`property.moveChoice` to its old anchor) and
    stores this board's order as dragged (`database.set` / `savedView.set` of `boardColumnOrder`); the board is then
    out of sync. Ctrl+Z undoes the drag as usual.
  - **Own order**, a drag changes only this board: `boardColumnOrder` (needs Edit on the page, like other view
    changes; a saved view needs `EditSavedViews`). Snackbar **"Moved “Done” on this board only"** with **"Use choice
    order"**, which clears `boardColumnOrder` (in sync again).
  - While out of sync, a line above the columns says "This board has its own column order." with an assist chip
    **"Use choice order"** (`sync`, 32 dp, 8 dp corners, 1 dp `outlineVariant`). In sync, nothing is shown.
  - Choices missing from the board's order (added later) follow its known ones, in choice order; ids of removed
    choices are ignored (and dropped on the next write).
- **Model:** `ViewConfig.boardColumnOrder: List<ChoiceId>? = null` (null = in sync; omitted from the JSON when null, so
  every existing config is unchanged) and `ViewField.BoardColumnOrder` (whole list, last writer wins). **Compatibility
  with the database-views design** (`design/database-view-ui`, ui-databases.md "View kinds…", proposed): that plans
  `ViewConfig.board: BoardOptions?` (`columns`, `cardSize`, `emptyColumns`) as one `ViewField.Board`. The column order
  is kept a separate field on purpose: a `BoardOptions` with only an order but no `columns` would read as "no
  columns chosen" under its `effectiveBoard` rule, and a separate field never conflicts with its normalisation. When
  `BoardOptions` lands it can move in as `columnOrder` before either ships, or stay beside it. Both claim
  `OPS_VERSION` 17: merge them under one bump, or renumber the second.

## Changes emitted (backend, built)

| Action | Change(s) |
|---|---|
| Drag / Alt + arrow | `property.moveChoice(propertyId, choiceId, afterChoiceId?)` (anchor = the choice now before it, null = first) |
| Palette | `property.setChoiceColor(propertyId, choiceId, color?)` |
| Emoji picker / Remove icon | `property.setChoiceIcon(propertyId, choiceId, icon?)` |
| Rename | `property.renameChoice(propertyId, choiceId, label)` (decided 2026-11-24: per choice, so concurrent renames of different choices both survive) |
| Board column drag | in sync: `property.moveChoice`; "Only this board": `property.moveChoice` back + `boardColumnOrder`; own order: `boardColumnOrder`; "Use choice order": `boardColumnOrder = null` |
| Add, remove | as today: `property.setValueType` with the whole list (plus `convertValues` for a removal pages use); styles of choices that stay are kept by apply, so this never wipes a colour set concurrently |
| Own selects (page properties) | `value.declare` with the styled list; the editor for own selects is out of scope here (properties.md §1.11) |

Every action is one undo step; each kind's undo is "set back" with a "still ours" precondition.

## Decisions (the user, 2026-11-24)

1. **Board titles**: A, the column header is the choice chip.
2. **Editor layout**: chips (B rows dropped).
3. **Editor chips**: outlined with the colour circle.
4. **New choices**: the next unused colour.
5. **Icons**: emoji **and** a Material Symbols tab; emoji on choices is fine.
6. **Custom colour**: hue only, with a preview circle of the chosen colour next to the slider and more padding above
   and below the slider.
7. **Value chips**: tonal fill.
8. **Select menu items**: icon + text (not chips).
9. **Board column drag** reorders the choices while the board is in sync; the snackbar's "Only this board" gives the
   board its own column order (stored in the view), "Use choice order" syncs it again.
10. **`property.renameChoice`** is built now, in the same `OPS_VERSION` 17.

The "B Rows", "Filled", "No colour", "Emoji", "Hue + vividness", "Dot + outline", "Chips" menu and board "B" / "C"
options in the mockup are kept only for comparison.
