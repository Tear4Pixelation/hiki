# Find & Replace in the page

> Status: **approved 2026-12-13** ("honestly looks good"): every open question of round 1 as recommended, with three
> changes from the same review, worked in as round 2 (§3.1 math, §3.2 the "Search in" menu, §2.2 narrow windows).
> Round 2's new questions (§13, Q15–Q20) were **approved as recommended 2026-12-13**. Roadmap item "Search, Replace,
> Regex". Being built: core on branch `find-replace-core`, UI on `find-replace-ui`.
> Mockup: [mockups/find-replace.html](../../mockups/find-replace.html) (served on :18752), with an Alternatives panel
> for the choices.

The user's words: *"There is currently no way to search and replace because the browser has no idea how to. And in
the app, that doesn't exist at all. … I'd like it with regex as well. The search obviously has to be segmented: the
search bar, then a segment with all the tools (e.g. whole-word match, stuff like that), and then an expand chevron that
would have another segment below it with the replace text and the options to replace all and stuff. And that should
probably be bottom-center docked."*

## 0. Summary

- **Ctrl/⌘+F** opens a **find bar docked bottom-centre** of the content area; **Ctrl+H** (⌘⌥F on Apple) or the
  chevron opens the **replace segment** below it. Esc closes in one press and puts the caret back where it was.
- The bar mirrors the approved formatting bar: **48 dp M3 Expressive floating toolbars joined with 2 dp gaps**, 8 dp
  inner corners, full outer corners, the app's vibrant / standard colour style.
- Row 1: **search segment** (field, "3 of 17", previous / next) · **tools segment** (Match case, Whole word, Regex,
  and the **⋮ "Search in" overflow menu**) · **chevron segment** (expand, close). Row 2 (expanded): **replace segment**
  (field, Replace, Replace all).
- **Matching runs on the text you read** (the block's display text: Markdown markers, prefixes and URLs hidden), per
  block, never across blocks. Replacing edits the stored Markdown so the formatting around a match survives.
  **Math is searched and replaced in its LaTeX** (inline `$…$` and math blocks); the formula re-renders (§3.1).
- **"Search in" menu** (⋮, an advanced option): checkable parts of the page — Math, Code blocks, Table cells, Callouts,
  Link text, Image captions (on) and Embedded blocks (**off**). It sets what is found *and* replaced; a dot on ⋮ shows
  when it differs from the defaults (§3.2).
- **Never touches the window edges:** at least 16 dp to each side; the field shrinks first, then the bar switches to
  the compact layout (§2.2).
- Regex is **Kotlin `Regex` on every platform**: Java's `java.util.regex` on desktop and Android, Kotlin's own port of
  the same engine on the web (wasm). `$1` / `${name}` in the replacement.
- **Replace all is one compound operation and one undo step**, written as normal `block.editText` primitives, so it
  syncs, merges with others' typing (diff deltas) and undoes like any command.
- Read-only pages: find only; the chevron is disabled.
- Palette: **Page: Find** and **Page: Replace**. On the web Ctrl+F (and Ctrl+H) are intercepted: the browser's find
  cannot see a canvas.

## 1. Opening, closing, keys

| Key | Where | Does |
|---|---|---|
| **Ctrl/⌘+F** | page open (editor focused or not) | Opens the bar with the find field focused and its text selected. Seed: the editor's selection if it lies in one block line (≤ 200 characters), else the last query of this window session. Pressed again while the bar is open: focuses the field and selects its text (re-seeds from a fresh selection in the editor). |
| **Ctrl+H** (Linux, Windows, web on them) / **⌘⌥F** (Apple: ⌘H hides the app on macOS and goes home on iPad, it can't be taken) | page open, can edit | Opens the bar **expanded**; focus goes to the replace field if the find field has text, else to the find field. Read-only page: opens find only. |
| Enter / Shift+Enter | find field | Next / previous match (wraps around, see §4). |
| F3 / Shift+F3, Ctrl/⌘+G / Ctrl/⌘+Shift+G | bar open, anywhere in the page | Next / previous (the browser's and VS Code's keys; intercepted on the web while the bar is open). |
| Enter | replace field | Replace the current match, go to the next. |
| Ctrl/⌘+Alt+Enter | either field | Replace all. |
| Alt+C / Alt+W / Alt+R (Apple: ⌥⌘C / ⌥⌘W / ⌥⌘R; plain ⌥ types characters there) | bar focused | Toggle Match case / Whole word / Regex (VS Code's keys). |
| Tab / Shift+Tab | bar | Find field → tools → chevron → close → replace field → Replace → Replace all, and back. |
| **Esc** | bar focused | **Closes the bar in one press** and returns focus to where it was before Ctrl+F: the editor's caret (block and offset, mapped through any edits made meanwhile, as the remote-edit caret mapping does) or the tree row / title. Highlights go at once. |
| Esc | editor focused, bar open | First closes what Esc closes today (a menu, the formatting bar, a cross-block selection); when nothing else is open, closes the find bar and leaves the caret where it is. |

- The bar **stays open while the user edits** the page (click into a block, type): highlights and the count follow
  live. Clicking a highlighted match puts the caret there (normal editor click) and makes it the current match.
- Navigating to another page **closes** the bar (the query stays remembered for the next Ctrl+F in this window).
- Shortcut plumbing: `ShellShortcut.Find` exists (today only for Settings' search, `dispatch` returns false for the
  page). It goes to the page handler when no overlay claims it; add `ShellShortcut.Replace` (Ctrl+H; on Apple ⌘⌥F) and
  `FindNext` / `FindPrevious`. Web: `interceptShortcutKeys` (WebLifecycle.kt) gets `h` (non-Apple), `f` always, `g`
  (while the bar is open) and F3 handling, `preventDefault` only when the handler used the key (so in a dialog the
  browser still finds, as now).
- The **browser's own find** (Ctrl+F before the app loaded, the iPad share menu's "Find on page") finds nothing on the
  canvas; nothing can be done about the share menu. The intercept makes Ctrl+F the app's find whenever a page is shown.

## 2. Look

Mirrors [ui-formatting-bar.md](ui-formatting-bar.md) ("Look"): M3 Expressive **floating toolbars**
([spec](https://m3.material.io/components/toolbars/specs)), joined like a split button, the same 48 dp height
(deliberately below the spec's 64 dp, as the formatting bar).

### 2.1 Layout (wide: desktop, web, iPad; §2.2 says when it switches)

```
 ╭───────────────────────────────────────────╮ ╭──────────────────╮ ╭────────╮
 │ ⌕  Find________________   3 of 17   ˄  ˅  │ │ Aa  ab  .*   ⋮•  │ │  ˅  ✕  │      row 1 (find)
 ╰───────────────────────────────────────────╯ ╰──────────────────╯ ╰────────╯
 ╭─────────────────────────────────────────────────────────────────────────────╮
 │ ⇄  Replace_____________________________            Replace    Replace all  │  row 2 (expanded)
 ╰─────────────────────────────────────────────────────────────────────────────╯
```

| Property | Value |
|---|---|
| Place | bottom centre of the **content area** (right of the rail), 16 dp from its bottom: the snackbar's place (ui-snackbar.md); the snackbar moves up and sits 8 dp above the bar (`HikiSnackbarPlacement.bottomClearance`, as for the docked formatting bar). Not M3's *docked* toolbar (full width, square): the user's "bottom-center docked" is a floating toolbar anchored there. |
| Segment height | 48 dp; buttons 40 dp; 4 dp above and below the buttons, 8 dp leading and trailing padding, 4 dp between items |
| Gaps | 2 dp between segments, horizontally and between the rows |
| Corners | outer full (24 dp); **8 dp where segments meet, 12 dp while that segment is hovered** (formatting bar rule). When expanded, the row-1 corners that face row 2 become 8 dp (the first segment's bottom-start, the last segment's bottom-end), and row 2's facing corners are 8 dp: two rows of connected groups like the menu's groups. Buttons are 20 dp round = 24 − 4 dp padding (concentric) |
| Elevation | level 3 on every segment (one shadow per segment, as the formatting bar) |
| Search segment | leading `search` icon (20 dp, in a 40 dp slot, decorative), the field (Body Large 16/24, `onContainer`; placeholder "Find" at 72 % of the content colour; caret `tertiary` in vibrant, `primary` in standard), the **count** (Label Large 14/20, tabular figures, content colour at 80 %, right-aligned in a 72 dp slot so it does not jitter), previous `keyboard_arrow_up` and next `keyboard_arrow_down` (40 dp icon buttons). Field **160–360 dp**: it takes what the window leaves and is the first thing to shrink (§2.2). |
| Tools segment | three **toggle icon buttons**: `match_case` Match case, `match_word` Whole word, `regular_expression` Regex. On = the menus' selected colours (round fill): vibrant `tertiary` / `onTertiary`, standard `tertiaryContainer` / `onTertiaryContainer`; filled icon variant. Then **⋮ `more_vert`** "Search in", a plain 40 dp icon button opening the scope menu (§3.2); it shows the open state (selected fill) while its menu is up, and a **6 dp badge dot** (M3 small badge, `error`, at the icon's top end) while the scope differs from the defaults. |
| Chevron segment | `keyboard_arrow_down` expand (rotates 180° when open, fast spatial, as the formatting bar's menu chevron) and `close`. |
| Replace segment | full width of row 1. Leading `find_replace` icon in the same 40 dp slot, so **both fields' text starts at the same x** (8 + 40 + 4 = 52 dp from the bar's start); the field; **Replace** and **Replace all** as 40 dp text buttons (Label Large, 16 dp side padding, 20 dp corners), ending at the same x as row 1's close button (8 dp from the end). |
| Text field corner | none: the segment *is* the field's container (M3 search bar: a pill with leading icon and trailing actions). |
| Colours | `ui.colorStyle` (ui-formatting-bar.md "Colours"): vibrant `tertiaryContainer` / `onTertiaryContainer`, standard `surfaceContainerLow` / `onSurface`, state layer in the content colour. Hover 8 %, focus and press 10 %, no ripple. |
| Press spring | as the formatting bar: a pressed button grows 12 dp wider (corners 20 → 14 dp, fast spatial), held ≥ 120 ms; the bar stays anchored at its centre. |
| Tooltips | M3 plain tooltips (inverse surface) **above** the bar, with the shortcut: "Match case (Alt+C)". |
| Disabled | 38 % content (previous / next with no matches; Replace buttons see §6). |

### 2.2 Narrow windows and compact layout

**The bar never touches or overflows the window edges** (user, review 2026-12-13: "there has to be some left right
spacing in case the screen isn't wide enough"). Rule, in this order:

1. The bar keeps **at least 16 dp** to both edges of the content area (the docked formatting bar's and the snackbar's
   margin). Its maximum width is the content width − 32 dp.
2. While the wide bar doesn't fit at its natural size, **the find field shrinks** (360 → 160 dp). The replace row has
   the same width as row 1, so it shrinks with it.
3. When the wide bar doesn't fit even with a 160 dp field (wide bar's minimum + 2 × 16 dp > content width), it
   **switches to the compact layout**. With the default alternatives that is a content width below about 700 dp
   (search 384 + tools 188 + chevron 100 + 2 × 2 gaps = 676 dp, + 32). Phones are always compact.
4. Compact rows that still don't fit (very narrow, or a fourth toggle) **drop labels first**: the chevron segment's
   "Replace" label, then Replace / Replace all become icon buttons (`find_replace`, `done_all`). Their minimum at
   360 dp (312 dp bar) fits with an ≥ 100 dp field.

Width decides, not the device (formatting bar rule, approved 2026-11-27); the switch is computed from measured widths
(`FindBarLayout`, pure, tested at 320 / 360 / 412 / 600 / 700 / 1280 dp), not a fixed breakpoint, so toggles or
translations that make the bar wider move the switch with them.

```
 ╭──────────────────────────────────────────╮
 │ ←  Find______________  3/17    ˄    ˅    │   row 1: search (← closes, M3 search view)
 ├──────────────────┬───────────────────────┤
 │ Aa  ab  .*   ⋮•  │         Replace   ˅   │   row 2: tools (+ "Search in") | chevron with "Replace" label
 ╰──────────────────┴───────────────────────╯
 ╭──────────────────────────────────────────╮
 │ ⇄  Replace_____________   Replace   All  │   row 3 (expanded)
 ╰──────────────────────────────────────────╯
```

- Bar width: content width − 2 × 16 dp. Row 1 cannot hold the tools too (a 360 dp phone would leave 78 dp for the
  field), so the **tools and the chevron become a second row**; the chevron segment fills the rest and carries the
  label "Replace" so the expand is discoverable on touch.
- The leading icon is `arrow_back` (closes; M3 search view's leading action), since touch has no Esc. Android's back
  also closes (keyboard first).
- The count is the short form "3/17".
- Alternative (panel, not chosen: Q6 answered "two rows"): **one row with a `more_vert` menu** holding the three
  toggles, the "Search in" items and "Replace…".
- Tooltips and menus are kept inside the content area with the same 16 dp margins.

### 2.3 Motion

Animate as little as possible (user rule).

- Opening and closing: the bar fades and scales from 0.8 with `fastEffects` / `fastSpatial` (the snackbar's motion);
  nothing else moves.
- Expand / collapse: **only the replace segment animates**: its height 0 → 48 dp (and the 2 dp gap) with `fastSpatial`,
  its content fades in with `fastEffects` after half the height. The row-1 corners switch at once. Because the bar is
  anchored at its bottom, expanding **below** row 1 lifts row 1 by 50 dp during the height animation (it is carried, not
  re-animated). Alternative: expand **above** (row 1 does not move at all). See §13 Q2.
- Count, highlight and current-match changes are instant. No scroll animation (§4).

### 2.4 States

| State | Shows |
|---|---|
| Empty query | count hidden, previous / next disabled, no highlights |
| Matches | "3 of 17"; over 10,000 matches "3 of 10,000+" (the count stops; navigation and Replace all still cover every match, §6) |
| No matches | "No results" in the content colour (not an error: nothing is wrong) |
| **Invalid regex** | the count slot says "Invalid" in `error` (contrast on the container measured for the menus: vibrant 5.04:1 / 5.47:1, standard 5.93:1 / 10.00:1); a 2 dp `error` underline under the field text; a **plain tooltip above the search segment, shown while the error lasts**, with the engine's message, first line only, pattern echo removed ("Unclosed group near index 8"). Highlights of the last valid query are cleared; previous / next and Replace disabled. Never a dialog, never blocks typing. |
| Regex too slow | as invalid, message "This pattern takes too long" (§5.3) |
| Read-only page | chevron (and its "Replace" label on compact) disabled, tooltip "You can only view this page"; Ctrl+H opens find |
| Current match not replaceable | Replace disabled with a tooltip saying why ("Page links show the page's title", "You can only view ‹page›" for an embed); Replace all still enabled when other matches are replaceable |

## 3. What is searched (the matching model)

**Decision (proposed): match the display text, edit the Markdown.**

Each block (and the title, and each table cell) is one *unit*; a match never crosses units. The unit's searchable text
is its **display text**, `DisplayProjection.project(parsed, …)`: what an inactive block shows, the same for the active
block (so results don't change when the caret enters a block).

Why not the Markdown source: Hiki renders every block but the active one, so the user reads `release notes` where the
source says `**release** notes`; source matching would miss it, would find `hiki:page/…` URLs, `[!NOTE]`, `# ` and
`**`, and would show matches on hidden characters that can't be highlighted. Ctrl+K content search already matches the
plain text too. Why not the rendered layout: chips and formulas are drawn, not text; the display text already has the
right units (an atomic span per chip / formula) and `displayToRaw` / `rawToDisplay` to map back.

| Content | Searched (find) | Replaced | "Search in" item (default) |
|---|---|---|---|
| Page title | yes (unit 0) | yes, through the title's write path in the same compound | — (always) |
| Paragraphs, headings, list items, checkboxes, quotes | display text; block prefixes (`# `, `- [ ] `, `> `, list numbers) never | yes | — (always) |
| Bold, italic, strike, inline code | their text (markers hidden, a match may run across `**foo** bar`) | yes, §6.1 | — (always) |
| External links `[text](url)` | the text, **not** the URL | the text | Link text (on) |
| Page links `[[…]]` (shown as the page's current title) | the shown title | **no** (derived from the other page's title) | Link text (on) |
| Callout header and body | the title text (the `[!TYPE]` marker never) and the body blocks | yes | Callouts (on) |
| Folded callout body | yes; when the current match is inside, the callout **unfolds** (local fold state, stays unfolded) | yes | Callouts (on) |
| Code blocks | the code lines (not the fences, not the language) | yes | Code blocks (on) |
| Inline math `$…$`, math blocks | **the LaTeX source** between the delimiters (§3.1) | **yes**; the formula re-renders (§3.1) | Math (on) |
| Inline formula chips, mentions, dates | the chip's shown label | **no** (computed) | — (always found) |
| Table cells | each cell is a unit (cell Markdown → display, as cells render since table-cell-markdown) | yes, via the table's write path (`replaceTable`, one `editText` of the table block) | Table cells (on) |
| Images | the caption (= alt text) | yes (alt is block text) | Image captions (on) |
| Embed blocks | the embedded blocks' display text, **only while Embedded blocks is on** | when on: **yes if the user can edit the source page** (the write goes to that page, §3.2); else found but not replaceable | Embedded blocks (**off**) |
| Database blocks | **no** in v1 (rows are other pages, views are virtualized) | no | — |
| Dividers, properties, comments | no | no | — |

A match touching a non-replaceable part (a page-link title, a chip, an embed the user can only view) is **found and
counted but not replaceable** (§2.4). A match touching a part switched off in "Search in" is **not found** (§3.2).

### 3.1 Math (user, review 2026-12-13: "be sure that it formats in math as well")

- **Inline math** `$…$` and **math blocks** (`$$…$$`, one or more lines) are searched in their **LaTeX source**, the
  text between the delimiters; the delimiters themselves (`$`, `$$`) are never part of a match, like other markers.
  A match never runs from LaTeX into the surrounding text (the formula is its own run; the same rule as across a
  block edge), so `\alpha` in `$\alpha + 1$` and in `$$\alpha$$` is found, `1$ costs` is not.
- **Replacing** edits the LaTeX; regex, capture groups and `$1` work as everywhere (`\\frac\{(\w+)\}\{(\w+)\}` →
  `$1/$2`). The block's text changes like any edit (`block.editText`, §6), so the formula **re-renders** at once from
  the new source, as after typing in it (the inactive block's KaTeX-font layout is rebuilt). A replacement that leaves
  invalid LaTeX renders as the math error state (ui-math.md), exactly as typing it would; undo brings the old formula
  back. A replacement containing `$` inside inline math is escaped (`\$`) so it can't end the formula.
- **Highlights:** a rendered formula can't be marked inside, so **the whole formula** gets the match fill (and the
  current-match fill when the current match is in it); several matches in one formula show one fill, while the count
  counts each. In the active block (raw Markdown shown) the matched LaTeX characters are marked exactly.
- In a math block, `\n` in the replacement makes a new line (math blocks have lines, §5.4).
- "Search in → Math" off: no match inside LaTeX is found or replaced.

### 3.2 "Search in" (the scope menu, ⋮ in the tools segment)

The user: *"an advanced option which is an extra overflow menu that allows to set what is/isn't replaced (embedded
blocks are off by default I think)"*.

| Property | Value |
|---|---|
| Button | ⋮ `more_vert` at the end of the **tools segment** (it qualifies the search like the toggles do; the chevron segment stays "expand / close"). Tooltip "Search in". Compact: the same place, the tools row. |
| Menu | `HikiMenu` (ui-formatting-bar.md "Menus": the app's M3 Expressive vertical menu; vibrant `tertiaryContainer`, selected `tertiary`), opened **above** the button (the bar is at the bottom), end-aligned with it, kept 16 dp inside the content area. Does not take focus from the field; ↑/↓, Enter / Space toggle, Esc closes only the menu. |
| Group 1 (page parts) | checkable items, each a 20 dp icon + label, **on = selected item colours with a trailing `check`**: Math `function` · Code blocks `code_blocks` · Table cells `table` · Callouts `lightbulb` · Link text `link` · Image captions `image` |
| Group 2 | Embedded blocks `select_window`, **off by default**; supporting text under the label: "Replacing edits their pages" |
| Group 3 | **Reset to defaults** `restart_alt`, enabled only when something differs |
| Toggling | the menu stays open (several items are usually changed together); results update live behind it. |
| Indicator | while the scope differs from the defaults, a **6 dp badge dot** (`error`, M3 small badge) on ⋮'s top end, and the count's tooltip adds "Search in: changed". |

Decisions (proposed, Q15–Q19):

- **The scope applies to find and replace alike**, not to replace only. Reason: one rule the user can predict; the
  count, the highlights and what Replace all touches are always the same set ("17 found" never turns into "12
  replaced, 5 skipped" because of a setting); to keep code untouched you switch Code blocks off and simply don't see
  those matches. Parts that can't be replaced at all (page-link titles, chips, embeds of view-only pages) stay found and
  skipped, as before. Alternative in the mockup: "Replace only" (excluded parts still highlighted, dashed, skipped).
- **Embedded blocks on → replaceable** where the user can edit the embed's source page: the write is a
  `block.editText` of the **source page's** block inside the same compound operation (one undo step in this page's
  history; an operation may touch several pages, as `block.move` does). The snackbar says so: "Replaced 17 (3 in
  Deploy guide)". This is why it's off by default: it edits other pages.
- **Persistence:** a **personal setting, kept across sessions**, stored like the other personal UI settings
  (`ui.findScope`, next to `ui.colorStyle`; desktop properties file, web localStorage `hiki.ui.findScope`). Not per page
  (nobody wants to re-tick it per page), not per session (an advanced choice made once should stick). The dot on ⋮
  keeps a forgotten change visible.

Order of matches: page order (title, then blocks top to bottom, table cells row by row), then offset.

## 4. Highlights, current match, scrolling

| Element | Look |
|---|---|
| Every match | fill `tertiaryContainer` behind the text, text colour unchanged; 4 dp corners (M3 extra-small, like inline code); drawn from the text layout per line box (`drawInlineCodeBackgrounds`' approach: a `SpanStyle.background` has no corners), behind inline code's own background |
| Current match | fill `tertiary`, text `onTertiary` (the selected colour of the bar's vibrant toggles; reads as "this one"). Alternative: `tertiaryContainer` fill with a 2 dp `tertiary` outline (keeps the text colour; §13 Q4) |
| Atomic parts (rendered math, formula chip, page link) | the whole atom gets the fill / outline (§3.1) |
| Zero-length regex matches (`^`, `\b`) | a 2 dp wide bar in the fill colour, line height |

- Highlights draw in inactive blocks (display offsets), in the active block (raw offsets via `displayToRaw`, the raw
  range then also covers markers inside it), in table cells and code blocks.
- **Starting point:** on opening and on every query change, the current match is the first one at or after the caret
  (else at or after the first block in view). Editing the page keeps the current match by identity (its unit and its
  offset mapped through the edit); if it disappeared, the next one after it.
- **Wrap:** next after the last goes to the first. No dialog; the count shows "1 of 17" again.
- **Scroll:** when the current match changes and is not fully inside the visible area (between the top bar and the
  bar's top, 16 dp inset), the page **jumps** (no animation) so that the match's line sits at one third of that area.
  Horizontal: wide code blocks / tables scroll their own row to show it.
- The editor's caret is hidden while the bar has focus; the text selection is not used for the current match (so Esc
  can restore the caret untouched).

## 5. Query options and regex

### 5.1 Options

| Option | Off | On |
|---|---|---|
| Match case | case-insensitive (Unicode case folding: Kotlin's `IGNORE_CASE` adds `UNICODE_CASE` on the JVM) | exact |
| Whole word | anywhere | the match's first and last characters are word characters and the characters outside it are not. Word characters: Hiki's `wordRangeAt` rule (letters and digits; `_ ' ’` only between them). Applies in regex mode too (checked on the match, not by wrapping in `\b`, whose meaning differs between engines). |
| Regex | literal text (`Regex.escape`) | the field is a pattern |
| (In selection) | not in v1 (§13 Q7) | |

Options and the last query are remembered per window for the session (not stored).

### 5.2 Regex flavour

**Kotlin `Regex` in core `commonMain`**, one code path for all platforms:

| Platform | Engine behind `kotlin.text.Regex` |
|---|---|
| Desktop (JVM) | `java.util.regex.Pattern` |
| Android | `java.util.regex` (Android's ICU-backed implementation) |
| Web (wasmJs) | **Kotlin's own engine** (`kotlin.text.regex`, a Kotlin port of Apache Harmony's `java.util.regex`, shared with Kotlin/Native; checked in `kotlin-stdlib-wasm-js-2.4.21.klib`: `Lexer`, `AbstractCharClass`, `LookBehindSets`, …) – **not** the browser's `RegExp` |

So the syntax is Java's everywhere: groups, named groups `(?<name>…)`, look-ahead and bounded look-behind, possessive
and lazy quantifiers, `\p{L}`-style classes, inline flags `(?i)`. Small differences exist (Unicode property names,
`\b` and `\w` with non-ASCII letters, error message wording); a shared `RegexFlavourTest` in core's `commonTest`,
run on JVM and wasm, pins the patterns the help text promises.

Flags: `MULTILINE` always (`^` / `$` at line starts and ends inside code blocks and soft breaks); `.` does not match a
line break; `IGNORE_CASE` when Match case is off.

### 5.3 Runaway patterns

Kotlin regexes can't be cancelled and the web has one thread, so `(a+)+$` on a long code block could freeze the tab.
Protection (to be proven in a spike): matching runs over a `DeadlineCharSequence` (wraps the unit's text; every
`get(index)` checks a deadline and throws `FindTimeout`); both engines read their input through `CharSequence`. Budget
250 ms per query; on timeout the bar shows "This pattern takes too long" (§2.4). On desktop and Android matching runs
on `Dispatchers.Default`; on the web in chunks of units, yielding every ~8 ms. Typing restarts the search (latest wins).

### 5.4 Replacement syntax

Literal mode: the replacement is inserted as typed. Regex mode, expanded by Hiki's own function in core (not
`Regex.replace`'s, whose `\$` escape differs from what users know from VS Code and JS):

| Write | Inserts |
|---|---|
| `$0` or `$&` | the whole match |
| `$1` … `$99` | group n (empty if it didn't take part); `$12` is group 12 if it exists, else group 1 then "2" |
| `${name}` | named group |
| `$$` | a literal `$` |
| `\n`, `\t`, `\\` | line break, tab, backslash. A line break is only kept in code and math blocks (and quotes' soft breaks); elsewhere it becomes a space: replacing never creates or splits blocks (§13 Q8) |

A replacement that is a Markdown marker (`**`) is inserted as text and escaped where needed (`\*\*`), exactly as typing
it would be: the result reads as typed, never reformats the block.

## 6. Replacing

### 6.1 How one match is written (display → Markdown)

A match is a display range `[s, e)`; it maps to the raw range `[raw(s), rawEnd(e − 1))`.

- **Inside one run** (the common case, no hidden character inside): the raw range's text is replaced; the formatting
  around it stays (`**release** notes`, find `release`, replace `launch` → `**launch** notes`).
- **Across runs** (find `foo bar` in `**foo** bar`): the replacement takes the formatting of the match's **first
  character** (word processors' rule): runs that lie wholly inside the match disappear, a run that started before the
  match and ended inside it now ends after the replacement, a run that started inside and goes on after it starts
  after the replacement. Result: `**baz** …` for the example. Implemented on the parsed spans, then written back as
  Markdown by the same serializer the formatting commands use.
- Inline math: only a match wholly inside the LaTeX is replaceable.

### 6.2 Replace one

**Replace** (or Enter in the replace field) replaces the current match and makes the next match current (as VS Code).
If the current match is not replaceable, Replace is disabled (tooltip says why). Each Replace is **one command and one
undo step** ("Replace").

### 6.3 Replace all

- Plans every replaceable match (all of them, also beyond the 10,000 display cap) from one snapshot of the page.
- Written as **one compound operation**: `block.editText` per changed block (full text with `baseTextVersion`; the
  server applies it as a diff delta, operations.md §1.2 / OPS 17, so someone else's concurrent typing in the same
  block merges character by character, no conflict copy), the table blocks' `editText`, and the title write if the
  title matched. Queued on the store's writer like every structural command, after `flushPendingEdits()` (typing in
  the active block is written first, so it's in the snapshot).
- **One undo step** in the page's `UndoScope.OnPage` ("Replace all"). Undo restores every block; if another device
  changed one of them since, the existing precondition check offers "Changed on another device since your edit. Undo
  anyway?" (operations.md §4).
- Comments anchored in replaced text: the diff delta keeps the anchors on surviving characters; a fully replaced
  anchor becomes orphaned exactly as if typed over.
- Feedback: a snackbar "Replaced 17" (+ " · 2 skipped" when page links / embeds / chips matched) with **Undo**. The
  bar stays open; with a literal query the count drops to "No results" (or what's left).
- Size: a page has at most a few thousand blocks; one operation with that many primitives is fine for the outbox.
  (If that ever isn't true, the store already splits large writes; the undo group stays one.)

### 6.4 Live collaboration

Remote edits re-run the search (debounced 100 ms) and keep the current match by identity (§4). A Replace targets the
current match **as it is now**: the plan is made from the latest state at the moment of the click; a match that
changed under the user is not replaced blindly (the plan uses the current text, never stale offsets).

### 6.5 Read-only

Find works on every page the user can view (shared view-only pages, trash, iterations' read-only view). The replace
segment can't be opened (chevron disabled); Ctrl+H opens find only; "Page: Replace" isn't listed.

## 7. Command palette and Ctrl+K search

- Palette (ui-command-palette.md "Commands", scope **Page**): **Page: Find** (Ctrl+F), **Page: Replace** (Ctrl+H /
  ⌘⌥F; only when the user can edit). Keywords: search, regex, regular expression, replace, substitute. Ids `page.find`,
  `page.replace`. They run after the palette closes and the focus is back in the page (palette rule), so Esc after
  them restores that caret.
- Ctrl+K stays the **workspace** search (other pages, titles, content). Find is **this page**. Proposed link between
  them: choosing an **"In content"** hit in Ctrl+K opens the page with the find bar seeded with the query (literal, the
  options off) and the current match set to that hit, so Enter steps through the other hits in the page (§13 Q9).
- Settings' "Search settings" keeps Ctrl+F while Settings is open (overlays win, `ShellShortcuts.dispatch`).

## 8. Touch, phone and iPad

- **Keyboard up** (the find field focused, or editing a block): the bar docks **above the on-screen keyboard**, 16 dp
  side margins, the formatting bar's docking (ui-formatting-bar.md "Touch"). Keyboard down: 16 dp above the bottom
  (above Android's navigation bar inset).
- **With the formatting bar** (touch, editing a block while find is open): both are docked; the **find bar sits 8 dp
  above the formatting bar** and **shrinks to its search row** (tools, chevron and replace rows hide; they come back
  when the find field is focused again). Previous / next still work while editing, so the user can fix matches by hand.
  Alternative: the find bar hides while editing and comes back on "Page: Find" (§13 Q5).
- iPad (web, ≥ 600 dp): the desktop layout; with a hardware keyboard Ctrl/⌘ shortcuts as on desktop; with the
  on-screen keyboard docked above it.
- Touch targets: every button 40 dp visible within the 48 dp row (48 dp touch target).

## 9. Accessibility

The bar is a toolbar (`Role` semantics); the count is a polite live region ("3 of 17", "No results", "Invalid regular
expression: …"); toggles expose their on/off state; the fields have labels "Find" and "Replace"; matches are announced
with their line when they become current (screen readers only).

## 10. Implementation sketch

- **core** `io.hiki.core.find`: `FindQuery(text, matchCase, wholeWord, regex, scope: FindScope)`, `FindScope` (the
  "Search in" set, defaults, serialization for `ui.findScope`), `FindUnit` (id, display text, raw
  mapping, replaceable ranges), `FindMatcher.find(units, query, deadline): FindResult` (matches capped for display,
  error), `ReplacementExpander`, `FindReplacePlanner.replaceOne / replaceAll(page, matches, replacement): CompoundEdit`.
  Pure, tested in `commonTest` (also on wasm for the regex flavour).
- **app** `editor/find/`: `FindBar.kt` (the segments; reuses the formatting bar's toolbar group, button and press-spring
  composables and `HikiMenu`), `FindState` (in `PageEditorState`: open, expanded, query, options, current, matches),
  highlight drawing in `MarkdownStyles` / the block row, `TableBlock`, code block; shortcuts in `ShellShortcuts`,
  web intercepts in `WebLifecycle.kt`; palette entries in `AppShell.paletteCommands`.

## 11. Not in v1

Find across pages (that's Ctrl+K), preserve-case replacement, case transforms in the replacement (`\U$1`), match marks
in the scrollbar, search inside database views, history of queries.

## 12. Mockup

`mockups/find-replace.html` (`python3 -m http.server 18752` from `mockups/`): a Hiki page with the bar; matching,
regex, capture groups, the invalid-regex state, Replace / Replace all with one-step undo (Ctrl+Z), the stored Markdown
(mockup aid) to see formatting survive, read-only, light / dark, desktop / phone 412 / phone 360. Round 2: inline math
and a math block (KaTeX, as math.html) that the "Regex: math" preset rewrites and that re-render; the ⋮ "Search in"
menu with its badge; the bar's 16 dp margins and the switch to compact while the window narrows. Its regexes run on
the browser's `RegExp` (close to, not identical with, Kotlin's: §5.2). The Alternatives panel switches the choices.

## 13. Questions and answers

**User review 2026-12-13: "honestly looks good" — Q1–Q14 approved as recommended**, with three changes (math, the
"Search in" menu, narrow windows), which alter none of the answers except that Q6's one-row alternative now also holds
the "Search in" items and Q8's code/math line-break rule now explicitly covers math blocks. Q15–Q20 are new
(round 2), approved as recommended on the same day (below).

1. **Match display text or Markdown source?** **Approved: display text** (§3): it finds what the user reads, never
   hits URLs or markers, and replacing keeps formatting. Math is the exception by nature: searched in its LaTeX (§3.1).
2. **Expand direction: below (as asked) or above row 1?** Below matches the request and reads top-down (find, then
   replace); since the bar is anchored at the bottom, row 1 rises 50 dp while row 2 grows. Above keeps the find field
   perfectly still. Recommend **below** (the user's words; the rise is a carried move, not a second animation) — but
   look at both in the panel.
3. **Chevron (and close) as their own segment, or at the end of the tools segment?** Own segment follows the request
   ("search bar, tools, then an expand chevron") and keeps the tools group a pure option group. Recommend **own
   segment**.
4. **Current match: filled `tertiary` or outlined?** Recommend **filled** (strongest at a glance, in both themes;
   outlined is subtler on dark).
5. **Phone, editing while find is open: shrink to the search row above the formatting bar, or hide?** Recommend
   **shrink** (previous / next stay at hand for fixing by hand).
6. **Compact layout: two rows (toolbar segments visible) or one row with a menu?** Recommend **two rows**: the
   toggles' state (especially Regex) must be visible, and it's the user's segmentation; the cost is 50 dp above the
   keyboard.
7. **"In selection"?** Recommend **not in v1**: Hiki's selections are mostly within one block; cross-block selections
   are rarer. If wanted: a fourth toggle (`select`) turned on automatically when Ctrl+F is pressed with a multi-line
   selection (VS Code's behaviour), shown in the panel.
8. **Line breaks from `\n` in the replacement:** recommend **only in code / math blocks and quotes**, a space elsewhere;
   never split blocks.
9. **Ctrl+K content hit opens the page with Find seeded?** Recommend **yes**: it costs little and answers "where on
   this page is it?".
10. **Esc: restore the caret (asked) or leave the caret on the current match?** Restoring is what was asked and is
    predictable; going to a match is one click on it. Recommend **restore**, plus: a click on a highlighted match
    puts the caret there.
11. **Toggles as icons or labelled chips?** Icons (`match_case`, `match_word`, `regular_expression`) are the standard
    everyone knows from VS Code / browsers and keep the bar short; chips are self-explaining. Recommend **icons with
    tooltips**.
12. **Count inside the search segment or a separate segment with previous / next?** Recommend **inside** (the field,
    count and arrows are one task; fewer segments).
13. **Shortcut for Replace on Apple:** ⌘H is taken by the system; recommend **⌘⌥F** (VS Code, Xcode use ⌥⌘F).
14. **Regex timeout budget:** recommend 250 ms per query, behind a spike proving the `DeadlineCharSequence` trick on
    wasm's engine.

Answers to 2–14: all **approved as recommended** (below, Ctrl+K seeding yes, etc.).

**Round 2: Q15–Q20 approved as recommended (user, 2026-12-13).** Search in limits find and replace alike; ⋮ at the
end of the tools segment; `ui.findScope` kept across sessions; the 6 dp badge dot plus "Reset to defaults"; embedded
blocks replaceable where the user can edit the source; the measured narrow-window switch.

15. **Does "Search in" limit find too, or only replace?** Recommend **both** (§3.2): the count, the highlights and
    Replace all always mean the same set, so a setting never produces silent skips. Alternative in the panel:
    "Replace only" (excluded parts shown dashed and skipped).
16. **Where does ⋮ live?** Recommend **the end of the tools segment**: it is an option of the search like the toggles;
    the chevron segment stays expand / close. (Next to the chevron would make that segment a mixed bag.)
17. **Persistence of "Search in":** recommend a **personal setting kept across sessions** (`ui.findScope`), not per
    page or per session; the badge dot keeps a non-default scope visible.
18. **Non-default indicator:** recommend the **M3 small badge** (6 dp `error` dot) on ⋮ plus "Reset to defaults" in
    the menu. Alternative: ⋮ shown in the selected (toggle-on) fill.
19. **Embedded blocks on: replace in the source page?** Recommend **yes, when the user can edit the source** (that's
    what makes the item worth having, and why it's off by default); one undo step, the snackbar names the pages.
20. **Narrow windows:** recommend the **measured switch** (§2.2: field shrinks to 160 dp, then compact; ≥ 16 dp
    margins always; compact rows drop labels before they could overflow) over a fixed 600 dp breakpoint, which would
    overflow the wide bar between ~600 and ~700 dp.
