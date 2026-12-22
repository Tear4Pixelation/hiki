# Hiki: the block editor (M5)

> Status: phase 1 (blocks), phase 2 (slash menu, `[[` links, §9–10) and the inline page title (§11) implemented 2026-11-14. Decisions taken by the user are in VISION.md §1 ("Editor decisions"). Everything marked **proposed — for user review** was decided while implementing and needs a yes or a change.

Code: `core/…/markdown/BlockSyntax.kt`, `ListNumbering.kt`, `core/…/editing/BlockEditing.kt`, `core/…/operations/CompoundEdits.kt`, `core/…/editing/InlineMenus.kt`; `app/…/editor/` (`PageEditorState`, `PageEditor`, `EditorGeometry`, `MarkdownStyles`, `PageEditing`, `EditorStore`, `FormattingBar`, `InlineMenu`, `InlineMenuPopup`, `PageTitleField`, `PageTitleText`); `app/…/shell/PageContent.kt`. Tests: `core/…/BlockSyntaxTest`, `ListNumberingTest`, `BlockKindEditingTest`, `CompoundEditsTest`, `InlineMenusTest`; `app/…/editor/PagePickerTest`, `PageTitleTextTest`; `app/src/jvmTest/…/editor/PageEditorStateTest` (real SQLite store), `SlashMenuUiTest` and `PageEditorCaretTest` (desktop UI tests).

## 1. Blocks stay Markdown

A block's kind is read from the start of its text; nothing else is stored, and no new operation kinds exist. Every edit is `block.editText` / `block.create` / `block.delete` (operations.md §1.2).

| Kind | Syntax | Shown inactive as |
|---|---|---|
| Text | anything else | text |
| Heading 1–3 | `# `, `## `, `### ` | M3 headlineLarge / headlineMedium / titleLarge (as in Protiki) |
| Bulleted list | `- ` (also `* `, `+ `) | `•` in a 24 dp gutter |
| Numbered list | `1. ` (digits + `. `) | the number by run (§3) |
| Checkbox | `- [ ] ` / `- [x] ` | M3 checkbox; ticked text struck through and muted |
| Quote | `> ` | 3 dp `outlineVariant` bar, 12 dp gap |
| Code block | ```` ```lang ````, lines, ```` ``` ```` (one block, several lines) | JetBrains Mono on `surfaceContainer`, header `surfaceContainerHigh`; a header segment (language, copy) above the code segment, 20 dp outer / 4 dp inner corners, 2 dp apart; code 16/12 dp padding (see "Code block header") |
| Divider | exactly `---` | M3 `HorizontalDivider`, one text line high |
| Math block | `$$`, LaTeX lines, `$$` (one block, several lines), or one line `$$…$$` | §15 (UI pending) |

- **Typing at the edge of a run** (user request 2026-11-20, "typing in an italic part stays italic"): CommonMark does
  not let `*` close after a space, so typing `*foo |*` (Ctrl+I gives `*|*`) turned the run plain at every space and
  back at the next letter — a flicker — and `*` no longer stepped out of it. Decision: the parser stays CommonMark;
  the active field reads its text with the caret (`InlineParser.parse(text, caret)`): whitespace typed right before
  the caret (on one line, after a non-space) does not stop the delimiter run right after the caret from closing
  (`*foo |*`), nor the run right before the whitespace from opening (`* |foo*`). Same for bold, `_` and `~~` (one code
  path; intraword `_` stays text). So the run stays formatted while you type, until the caret leaves; if the text
  really ends in `*foo *`, it then shows plain, as every other Markdown reader will (the stored Markdown is unchanged
  and portable). AutoPairs' closing-marker type-over reads the same way. Inactive blocks, search and formatting
  commands read without the caret.
- **The breaking space shown** (user review 2026-11-20): the behaviour above stays (no flicker at every space), and
  while the block is edited the whitespace that only the caret keeps inside a run — before a closer (`*foo |*`) or
  after an opener (`say * |foo*`), for `*`, `_`, `**`, `__` and `~~` alike — is drawn as a middle dot (`tertiary`,
  radius 0.08 em, centred on the space at half Inter's x-height), like whitespace rendering in code editors, so it is
  clear why the run turns plain when the caret leaves. Only that whitespace: it must end at the caret and touch the
  run's content edge, and the run must not exist without the caret (`InlineParser.breakingWhitespace`). Drawn behind
  the field, not substituted, so the text, layout and stored Markdown are unchanged. Not in code or math blocks.
  (Roadmap "Math Trailing Space Handling while Typing", 2026-12-21: the dot was `onSurfaceVariant` at 60 %, nearly
  invisible; now `tertiary`.)
- **Inline math reads the same way** (same roadmap item): whitespace just typed at the caret does not stop a `$` from
  closing (`$x |$`) or opening (`$ |x$`), so the math keeps its source styling and preview bubble (ui-math.md) while
  the caret is there, and the space gets the same tertiary dot. Once the caret leaves it is `$x $`, plain text, as
  Pandoc reads it. One rule and one code path with emphasis runs (`InlineParser.parse` with the caret).
- **Code block header** (user review 2026-11-20; **proposed** look, needs the user's visual review). A code block is a
  segmented container in the app's established style (2 dp gap, 4 dp inner corners, large outer corners): a 40 dp
  **header** segment above the **code** segment (`CodeBlockFrame.kt`).
  - **Tone** (user review 2026-11-20: `surfaceContainerHighest` was "too high"): the code on `surfaceContainer`, the
    header one step up on `surfaceContainerHigh`, as the database grid's header row sits a step above its rows; one
    family, and the step tells the header from the code without a divider. The lower tone also reads better
    (`CodeBlockColorsTest`): comments (`outline`) 3.96:1 light / 5.14:1 dark (3.51 / 3.87 on Highest); keyword,
    string and number ≥ 5.6:1 light, ≥ 9.5:1 dark; the header's language (`onSurfaceVariant`) 7.6 / 8.4:1. Inline code
    keeps `surfaceContainerHighest`: a small pill needs the stronger step on the page, and it never sits inside a code
    block (code is literal there). The math source box and the table's box keep it too.
  - Outer corners **20 dp**, M3 Expressive "large increased" (the scale's 16 dp "large" was the brief's suggestion):
    the header holds the 32 dp round copy button 4 dp from its top, end and bottom, so 16 dp radius + 4 dp inset =
    20 dp keeps the corner concentric. The math block keeps its 8 dp box (not part of this change).
  - Header: the language (the fence's info string, as written) at the start in the code font at labelMedium size
    (12/16 sp, no tracking), `onSurfaceVariant`; it starts 16 dp in, as the code does — measured in
    `CodeBlockHeaderUiTest`: both start at x = 32.0 dp (padding 16 + 16). At the end the copy button: the app's round
    `SmallIconButton` (32 dp, 20 dp `content_copy` from `EditorSymbols`, hover layer and focus ring), tooltip and
    content description "Copy code". It copies the code only (no fences) and turns into a check ("Copied") for 1.5 s —
    a check, not a snackbar, as the table block's and formatting bar's copies give no snackbar either. A press on it
    never starts editing the block. The block handle centres on the header.
  - **While editing**, the field shows only the code: the opening fence line and the closing fence are hidden (output
    transformation, `ChippedText.forField(hiddenPrefix, hiddenSuffixStart)`), and the header's language becomes a
    compact inline field (no extra row; placeholder "Language"; M3 filled-field indicator just under the text, 1 dp
    `outlineVariant`, 2 dp `primary` while focused) that rewrites the fence's info string as typing
    (`setCodeLanguage`; line breaks and backticks are dropped), so highlighting follows at once. Keys: Shift+Tab in the
    code goes to the language field (Tab stays "insert spaces"); Enter, Esc, ↓ and Tab in it return to the code with
    its caret where it was. ↑ on the first code line still goes to the block above.
  - The caret stays in the code (`codeContentRange`): placements and commands clamp to it (`setFieldContent`,
    `syncFromField`), block-edge keys (Backspace/Delete merges, ←/→ and Shift+arrows into the next block, Ctrl+A,
    "Select block") use the code's ends, and the input transformation keeps the fences (`keepCodeFences`): an edit
    whose range reaches into a hidden fence is clamped to the code — its text goes in at the code's edge, deleting
    fence characters becomes nothing (a soft keyboard's Backspace at the code's start) — and an input method rewriting
    the whole text passes when both fences are left as they were. Round 2 reverted such edits outright, which could
    swallow typing (user review 2026-11-20, iPad: "I can't type in the code block"). An empty block whose fences
    share one line break (```` ```⏎``` ````) gives what is typed into it a line of its own; before, the first
    character landed in front of the closing ```` ``` ````, which stopped being a fence (reproduced in
    `CodeBlockHeaderUiTest`). While the opening fence is still being typed (no line
    break yet, ```` ```kot ````) nothing is hidden and there is no header; the header appears with the line break,
    composed before the field's row so the field (and its focus) survives.
  - Clipboard on the web: `navigator.clipboard` is missing over plain http (the dev server from another device), so
    `writeClipboardText` falls back to `execCommand("copy")` on a hidden textarea and gives the focus back; it never
    throws, and the copy button catches any failure anyway.
- **Code block highlighting** (user request 2026-11-20; colours **proposed**): by the fence's info string, active and
  inactive. A hand-written scanner in core (`CodeHighlighting`, no library, so the web bundle grows by only a few KB
  of code and tables; a KMP highlighter library would add a regex engine and grammars): keywords, types (also
  capitalised names where that is the convention, annotations/decorators), strings, numbers, comments; JSON/YAML keys
  and CSS properties as keys; HTML/XML tags and attributes; Markdown headings, list markers and code spans. Languages
  and aliases: kotlin/kt/kts, java, javascript/js/jsx/mjs, typescript/ts/tsx, python/py, json, bash/sh/shell/zsh/fish,
  html/htm/xml/svg, css/scss/less, sql, markdown/md, yaml/yml, rust/rs, go, c/h/cpp/c++/hpp, latex/tex/katex/math (the math source's highlighting, ui-math.md
  "Highlighting"; in the editor with depth-coloured brackets, on the published site without). Others stay plain. Colours
  are the code field's roles (ui-code-field.md "Look"), so light, dark and dynamic colour work: keyword and tag
  `primary`, string `tertiary`, number `secondary`, type and key `onTertiaryContainer`, comment `outline`. Cost: it is
  only colour spans (no layout change), so caret, IME and undo are untouched; tokens are cached by text
  (`CodeTokenCache`, 32 blocks), so caret moves and recompositions never re-tokenize; code over 50,000 characters stays
  plain. Unclosed strings end at the line, unclosed block comments at the end of the code.
- List items may be indented: two leading spaces per level. Other kinds can't (leading spaces are just text).
- Code blocks, math blocks and dividers have no inline formatting. A code or math block without closing fence runs to the end of the block.
- **Inline code** (user request 2026-11-20): JetBrains Mono on a `surfaceContainerHighest` background with 4 dp corners (M3 extra-small), drawn from the text layout (`drawInlineCodeBackgrounds`; a `SpanStyle.background` has no corners). Horizontal padding **proposed** 0.25 em (4 dp at body size): inactive, the backticks stay in the display text (`DisplayProjection.project(…, keepCodeMarkers = true)`), invisible and narrowed to that width by negative tracking (−0.35 em on the 0.6 em advance) — so the padding is real text, and carets, clicks and selection use the layout as is, with no offset correction. Active, the dimmed backticks themselves are the padding inside the background. Tables keep the plain span background.
  - **Centring** (user review 2026-11-20, "doesn't feel centred"; `InlineCodeCenteringTest`, bodyLarge at density 1). Before: the backticks were *shrunk* (0.42 em); a smaller font keeps the 24 sp line height but sits lower on the baseline, so every line with inline code grew to 29 px, and the background (line box minus 2 dp) ran 2–27 px around glyphs whose capitals span 6.3–18 px: 4.3 px above the cap height, 9 px below the baseline. Horizontally the body's 0.5 sp tracking gave 4.5 px left and 2.6 px right of the code cells. After: narrowing instead of shrinking keeps the line at 24 px; the code span has no tracking (`letterSpacing = 0.sp`), so both sides are exactly 4.0 px from the first and last glyph cell (JetBrains Mono's side bearings are near symmetric); the background is as tall as the line minus 2 × 2 dp and centred between the mono cap height (0.73 em) and the baseline — 4.16 px above the capitals and 4.16 px below the baseline. Cap height rather than x-height: code mixes ascenders, capitals, brackets and descenders, which balance around that middle. Active, the visible backtick glyphs sit a little left in their cells (ink 0.16–0.37 em of 0.6), so the space beside them is about 1 px larger on the right; left as is (the marks are only shown while editing).
- The active block shows the raw Markdown with dimmed markers (Protiki's look). **Proposed:** list markers sit in the gutter where the bullet is when inactive, so the text does not move sideways; leading indentation spaces are hidden in the active field and shown as indentation instead.
- Page column (Settings → Default page width: Standard 720 dp, Wide 960 dp, Full): **centred** in the content area with at least 40 dp on each side (16 dp on phones), `PageContent.kt`; Full is the whole width less those margins. The title, properties and text blocks are at most 720 dp wide (the formatting-bar mockup's page width), start-aligned in that column; databases fill it. (Corrected 2026-11-27: this said "left-aligned", but the code has always centred the column.)
- **Proposed visuals for review** (no mockup existed): bullet `•` at every level, decimal numbers at every level, quote bar, code-block box, checkbox in the gutter, divider height.

## 2. Keys

| Key | Effect |
|---|---|
| Enter | Split. A list item continues the list (same indentation and marker, next number, unticked box). Heading, divider: the new block is text. Inside a quote or callout the new block stays in it; Enter on an empty quote line leaves one level (callouts.md §3, 2026-11-26). |
| Enter in an empty list item | Ends the list: a nested item moves one level out (**proposed**, Notion), a top-level item becomes empty text. |
| Enter in a code block | Line break. On the empty last line of the code: leave the block (the empty line is removed, a text block follows) — "Enter, Enter" exits, like Notion. After an opening fence with nothing else (```` ```kotlin ````): closes the fence and puts the caret inside. (**proposed**) |
| Ctrl/Cmd+Enter | Code block: leave it (new text block below). Checkbox item: tick/untick. (**proposed**) |
| Shift+Enter | Line break inside the block (soft break) |
| Backspace at the start | Merge into the previous block (its prefix is dropped). After a divider: removes the divider. Next to a code block: no merge, the caret moves (fences would break). (**proposed**) |
| Delete at the end | Merge the next block in (same special cases) |
| Tab / Shift+Tab | List items: one level in/out, nested items move along. At most one level deeper than the item above (Notion). An indented numbered item restarts at 1. Code block: Tab inserts two spaces. Elsewhere Tab does nothing (it does not move focus). |
| ↑/↓ | Next/previous block on the first/last line, keeping the x position |
| ←/→ at the edges | Continue in the neighbouring block |
| Shift+arrows at a block edge | Start a selection across blocks |
| Ctrl+A | Selects the block's text; again: every block |
| Ctrl+B / Ctrl+I / Ctrl+E / Ctrl+Shift+X | Bold / italic (`*`) / inline code / strikethrough (Protiki's set plus the bar's strikethrough; ⌘ on Apple). Ctrl+Shift+S is not strikethrough: it opens Share, also while a block is edited (decided 2026-11-28). Ctrl+Shift+E is not code: it opens Export (docs/export.md) |
| Ctrl+Z, Ctrl+Shift+Z, Ctrl+Y | Undo/redo of this page (§5) |
| Esc | Hides the formatting bar; with blocks selected: collapses the selection |
| With the slash menu or `[[` picker open | ↑/↓ move the highlight, Enter/Tab choose, Esc closes the menu (§9–10) |

- Mobile: a soft-keyboard Enter arrives as an inserted line break and runs the same Enter command (so it always splits, or follows the code-block rule). **Proposed:** in a code block, mobile Enter still inserts a line break (otherwise code could not have several lines on a phone).
- Web: Backspace at offset 0 needs the capture-phase interceptor (CMP-8773, from Protiki).

## 3. Numbered lists

A run is a sequence of numbered items at the same level; deeper items in between don't end it. It starts at the number written in its first item (Markdown) and counts up by one — later written numbers are ignored when shown. A text block or another list kind at the same level ends the run. Enter writes the next number into the new item, so the raw text usually matches what is shown.

## 4. Selection, copy and paste

- **Mouse drag-select across blocks:** a drag that leaves its block (or starts in a block that is not being edited) selects across blocks, with auto-scroll at the list's edges. Ending inside one block turns it into a normal text selection in that block. Shift+click extends from the caret. A press in the page header (breadcrumbs, title, properties, page discussion) or footer is theirs: it never starts a selection across blocks or opens a block's menu, so selecting text in the title or a page comment stays there (fixed 2026-12-13; before, the press snapped to the nearest block and selected the first blocks).
- A selection across blocks is backed by a hidden, focused text field that holds the selected Markdown, all selected. So the platform's own copy, cut, paste, typing and Backspace work on it on every platform (on the web these keys never reach Compose key handlers). Copy gives Markdown, blocks separated by a blank line.
- **Double-click on a block that is not being edited** (user request 2026-11-20): the first click activates the block,
  which reveals its Markdown marks and moves the text, so the second click would land elsewhere and select nothing. The
  editor remembers the first click's raw offset (mapped from the formatted layout through the display ↔ raw mapping);
  a second primary mouse press within the double-tap timeout and touch slop selects the word at that offset in the raw
  text (`wordRangeAt`: letters and digits, `_` `'` `’` only between them, so marks are never part of the word). In the
  active block the field's own double-click is unchanged.
- **Double-tap on touch** (user review 2026-11-20, iPad Safari needed a triple tap): the same mapping. Touch arrives as
  `PointerType.Touch` on the web too. The first touch only counts as a tap when it is released within the long-press
  timeout without moving past the touch slop (so scrolling and long presses are never remembered); its release starts
  the double-tap timeout. A second press within that timeout and 40 dp (`TouchDoubleTapSlop`; fingers are less exact
  than the mouse's touch slop) is consumed and selects the word. A single tap still places the caret, long press still
  opens the block menu, and in the active block the field's own touch gestures are untouched. `DoubleClickUiTest`
  covers mouse, touch double-tap and single tap.
- Typing, paste, Backspace/Delete/cut over a cross-block selection: one compound operation (`editText` of the first block, deletes of the rest, creates for pasted blocks), one undo step.
- **Moves (RTC R5.4, rtc-r5.md §5.5, OPS 25):** Enter in a paragraph, heading, list item or quote line writes `block.split`
  (the tail keeps its character ids) plus the markup as deltas (the deleted selection, a continued list marker);
  Backspace at the start and Delete at the end write `block.merge` (a dropped `- ` as a delta of the merged block first);
  a delete across blocks deletes the first block's end and the last block's start by ids, deletes the blocks between and
  merges the last block's rest. Others' typing in the moved text follows it, comments follow by id (no
  `CommentReanchoring` for these), undo is the move back. `MoveEdits` (core) plans them from the same `BlockEditing`
  results; it falls back to the old compound (delete + create, `comment.reanchor`) for code and math blocks, tables,
  callout titles, empty or ending list items and whenever a block's ids aren't known yet (changed and not reloaded).
  `PageEditorState.writesMoves = false` writes the old form. Typing appends anchor on the last visible character, not on
  trailing tombstones a split left (the server would route such an insert into the new block). Paste and typing over a
  cross-block selection keep the old form.
- **Paste:** pasted text becomes several blocks at blank lines and at lines that start a block of their own (heading, list item, quote, divider, fence); a fenced code block stays one block. Inside a code block, paste is literal. Pastes of more than 500 changes are split into several operations of one undo group (operations.md §2). Not split by byte size yet (open risk in operations.md).

## 5. Operations, debounce and undo

- **Typing** updates the editor at once and becomes CRDT ops of the active block's in-memory `BlockText` replica at once (rtc.md §4.3); the ops typed since the last write become one text change after 500 ms without typing, when the caret leaves the block or moves without typing, before any structural command, before undo/redo, on flush, and when the field loses focus (operations.md §3). Typing that ends where it began writes nothing.
- **Structural commands** (Enter, merges, Tab, Ctrl+B…, checkbox, paste, selection edits) are core compound operations, queued on the store's writer in order. Each committed operation is recorded in the page's undo scope (`UndoScope.OnPage`) of the session's single `UndoManager`, which the page tree shares, so a server rejection prunes the right groups.
- **Undo grouping:** typing in one block is one group while keystrokes are less than 1 s apart (`UndoGrouping.Typing` now carries the debounced edit's first and last keystroke); a caret move or another block starts a new group; every command is its own group. The text field's own undo is never used.
- **Which history Ctrl+Z uses (proposed):** the shell routes undo by the area used last: after working in the editor, Ctrl+Z, Ctrl+Shift+Z and the top-bar buttons undo the page; a click or focus in the sidebar switches back to the page tree. The editor does not claim the window-level keys (`claimTextUndo` stays unused): the shell routes them, and the editor's field forwards them too.
- An undo whose preconditions fail shows the shell's "Changed on another device" dialog ("“Page” was edited on another device after your change"); **Undo anyway** forces it.
- An empty page shows one unsaved draft block; the first keystroke (or command) creates it in the store, so opening an empty page writes nothing.

## 6. Remote changes

After a sync rebase the editor reads the page again and merges (rtc.md §4.3, built 2026-11-24 for R2):
- Blocks not being typed in show the store's state at once.
- **The active block** keeps an in-memory text CRDT replica (`BlockText`, replica id = the device id). After a reload it is rebuilt from the store's state with the ops typed and not yet written integrated on top, so **pending local typing and someone else's edit merge**: both texts show at once, no conflict copy. The field is patched with minimal range replaces in one `edit`, back to front, and the selection is set from character ids, never kept at its old offset: a caret sticks to the character before it (text inserted right at it by someone else goes after it), a selection keeps its characters and its direction, a deleted range collapses the caret to where it was. The field's own undo history is cleared after each patch.
- **IME composition:** while `blockField.composition` is set, the field is not touched at all (any programmatic edit, even selection-only, ends a composition in Compose 1.13). Remote edits are integrated into the replica at once and held back; the field is patched once the composition ends (the UI's `snapshotFlow` watches it) or a command needs the merged text first.
- Fallback (old rule): typed text whose ops can't be integrated (a table cell, or typing before the store caught up with a command while another device edited the block) keeps the local text **and the text version it was typed on**, so the server keeps the other device's text as a conflict copy (operations.md §6.5).
- A block deleted elsewhere while active: its pending text is still written (it sits in the trash with the block), and editing stops.
- The conversion between stored blocks and the CRDT is one seam, `BlockTextSource` (`stateOf(block)`, `changeFor(…)`); until the R2 backend lands it seeds states and writes full text (`block.editText`).

## 7. Links

`[Label](hiki:page/<uuid>)` shows the target's current title; a page that is unknown or in the trash shows the stored label as a broken link (error colour, struck through). **Ctrl/Cmd+click** opens the page, and holding Ctrl/Cmd over a link shows the hand cursor. Typing `[[` inserts such links (§10).

**As built (links UI, 2026-11-27; approved mockup Protiki/links/links.html, docs/links.md)** (`EditorLinks.kt`,
`LinkRendering.kt`, `LinkPopover.kt`, `LinkTips.kt`, `links/FaviconImages.kt`; tests `EditorLinksTest`, `LinksUiTest`):
page links, web links `[text](https://…)` and bare URLs are **atomic** in the active block too: the raw Markdown is
replaced (`ChippedText` / `OffsetMap`, like chips) by an icon slot and the shown text, underlined in `primary` (style
A; broken: `error`, struck through, link_off). Icons: page icon, the site's favicon (through the account's server,
`SessionSync.favicons`, decoded with the platform's image stack, best ICO frame), else the globe. Bare URLs show without
`https://` and the trailing slash. Arrows skip a link, Shift+arrows select it whole, typing at its edges stays outside
it. **Backspace/Delete next to a link or formula chip selects it; the second press deletes it.** A click (or Enter on a
selected link, or Ctrl/Cmd+K on it) opens the popover straight into editing ("Links to", "Text", Copy link, Remove
link, Open, Done; a bottom sheet below 600 dp). Esc closes it without saving, a click outside saves. Open shows the
Ctrl/⌘+Click tip once per session (not on touch; "Don't show again" persisted). Ctrl/Cmd+K with text selected opens the
link picker (pages, or a pasted URL); without a selection it is search. A URL pasted over selected text makes it a
link. When the editor writes a block, its default links' snapshots are refreshed (`PageLinkSyntax.refreshSnapshots`).
Copy link on a page link copies `hiki:page/<id>` (there is no page web address yet). No hover tooltip.

## 8. Focus and the text field

- One `TextFieldState` (`blockField`) for the whole editor: activating a block replaces its content instead of creating a new state, so keys that arrive while the field moves to the next block's row land in the right block. The `BasicTextField` itself lives in the active block's list item; the item is pinned (`LocalPinnableContainer`) so it stays composed — and focused — when scrolled out of view, and the new field takes focus synchronously when it is attached (no frame without focus). Changing the block kind never recreates the field.
- Because the field is focused in the same frame it is attached, BasicTextField has not yet started collecting its interaction source when the focus interaction is emitted; a plain `MutableInteractionSource` drops it, and the field then believes it is unfocused and draws no caret (keys still arrive). The field therefore gets a `FocusReplayingInteractionSource`, which hands the current focus to collectors that subscribe late. `PageEditorCaretTest` (desktop UI test) checks the caret after a click and after Enter, light and dark.
- A click on something that cannot take focus (below the last block, the end of a drag) clears focus after the click's handlers in Compose; the editor asks for focus again once the event is handled.

## 9. Slash menu

Typing `/` at the start of a block's content (also right after a list marker, `# `, `> `) or after whitespace opens the slash menu below the line, start-aligned with the `/`. Not in a code block or a divider.

- **Entries** (VISION.md §1), in HikiMenu groups: *Basic blocks* — Text, Heading 1–3, Quote, Code block; *Lists* — Bulleted list, Numbered list, Checkbox; *Insert* — Divider, Page, Link to page. Icons as in "Turn into" (Page: `note_add`, Link to page: `link`); the trailing text is the Markdown that does the same (`#`, `-`, `[]`, `[[`…). **Proposed:** these groups, Divider under *Insert*, and the trailing Markdown.
- **Filtering** as you type, case-insensitive, on labels and aliases (`h1`, `todo`, `---`, `hr`, `ul`, `[[`…): label prefix, word prefix ("list"), prefix without spaces ("heading1"), alias prefix, then — from two characters — substring and letters in order ("hd1"). Groups are ordered by their best match, so the best entry is highlighted first. Nothing matches: the menu says "No results" and Enter splits the block as usual.
- **Keys:** ↑/↓ move the highlight (wrapping), Enter or Tab choose, Esc closes. The pointer over an entry highlights it; a click chooses it.
- **Closing without a choice** leaves the typed text: Esc, a space right after `/` or after a query without matches, Backspace past the `/`, a line break, moving the caret without typing, another block, a click in the editor, the mouse wheel or the scrollbar, or the editor losing focus.
- **A block kind** removes the `/query` and turns the block into the kind ("Turn into", `BlockFormatting`; list indentation kept, a code block gets both fences with the caret inside).
- **Divider (proposed):** in an otherwise empty block, the block becomes the divider and a new empty text block follows with the caret; in a block with other text, the `/query` is removed and a divider block is added below.
- **Page:** creates a subpage of the current page, titled "Untitled", at the end of its subpages, and replaces the `/query` with a link to it: one operation `[page.create(child), block.editText(current with link)]` (operations.md §1.2). **Proposed:** the editor stays on the current page with the caret after the link (decided while the page header could not edit titles; rename it in the sidebar or open it and type its title, §11, and the link shows the new title). Ctrl/Cmd+click opens it. Open follow-up now that the title is editable (§11): open the new page with the title focused, as Notion.
- **Link to page** swaps the `/query` for `[[` and opens the page picker there (§10).

## 10. `[[` page links

Typing `[[` (anywhere except in code blocks and dividers) opens the page picker under the `[[`; the text typed after it filters the pages.

- **Matching:** every word of the query in the title, case-insensitive. **Order:** title starts with the query, then a title word starts with its first word, then other matches; within each, pages opened recently in this session, then pages in the current page's tree (same top-level page), then tree order. The current page is left out. At most 8 pages; each shows its parent path (`Projects / Q4`) as supporting text when it is not a top-level page.
- **Create page “query”** is the last entry when the query is not blank and no page has exactly that title (any case). **Proposed:** also when other pages match (the spec asked for it when nothing matches). It creates a subpage of the current page with that title and inserts the link, one operation like `/page`.
- **Choosing** (Enter, Tab, click) replaces `[[query` with `[Title](hiki:page/<uuid>)`; the link shows the page's current title (§7).
- **Closing** leaves the text: Esc, typing `]]`, Backspace into the `[[`, a line break, a caret move, another block, a click in the editor, scrolling, losing focus.

### How both menus work

- **Focus:** both are the shared HikiMenu visuals (`HikiMenuContent`, M3 Expressive menu, vibrant/standard colours) drawn over the editor, not in a Popup: the text field keeps focus, so the caret stays visible and typing goes on filtering. Nothing in the menu can take focus; Compose desktop clears focus on any mouse press outside the focused node, so a press on the menu asks for the field's focus back right after (as the editor does for other clicks). The highlighted entry is shown as the menu's selected item, like the formatting bar's link picker.
- **Placement (proposed):** 4 dp below the caret's line; above it when there is no room below; on neither, the side with more room, and the menu scrolls. Slash menu 240 dp wide and at most 400 dp high, page picker 280 dp and 480 dp. On touch the menus stay above the docked formatting bar (the editor area already ends at the soft keyboard).
- **One undo group:** the trigger and query are not written while a menu is open (the typing debounce waits); text typed before the trigger is written when the menu opens. Choosing an entry writes the block's final text (and, for pages, the `page.create`) as one operation in one undo group, so one Ctrl+Z goes back to the text before the `/` or `[[`, and undoing `/page` sends the new page to the trash. The page tree follows page changes committed by the editor (it reloads after them).
- **Proposed:** Esc closes the menu without a choice and the typed `/query` stays as ordinary text (written after the usual 500 ms).

## 11. Page title

The title above the blocks is edited in place, as in Notion (implemented 2026-11-14). Code: `PageTitleField` (UI), the title region of `PageEditorState`, `PageTitleText` (rules), `StorePageTreeStore.previewTitle`.

- **Look:** a `BasicTextField` drawn exactly like the title text it replaced: Inter SemiBold 32/40 sp, `onSurface`, same place under the breadcrumbs (which stay), 17 dp to the first block (a page without tags, types or properties: 34 dp, which the "+ Add type" chips overlay on hover or focus, ui-properties.md "Empty header"), no field chrome; the caret in `primary`. It wraps like the old text (one logical line: no line breaks). While empty it shows the placeholder **Untitled** in `onSurfaceVariant` (always composed, only hidden while there is text: adding it in front of the field when the text became empty dropped the field's focus on the web). While the editor loads (a few ms) and in previews the header shows the same title as text.
- **New pages open with the caret in the empty title (user decision 2026-11-15**, the same rule as new types in ui-types.md): wherever a page is created and opened, the title field is focused. **Untitled (decided):** the stored title "Untitled" (what new pages get) shows as the empty field with the placeholder, so a new page's title is ready to type into; an empty or blank field is stored as "Untitled" (like the sidebar's rename dialog), so the sidebar never has an empty row. Titles are stored trimmed.
- **Writing (live titles since R5.3, docs/rtc-r5.md §6):** the field has a text CRDT replica like the active block (`TitleReplica`, built on the store's page row): each keystroke becomes ops of this device at once (minimal ops also for the web's and desktop IMEs' whole-text replaces, `MinimalFieldChanges` with the caret as tie-break), written as one `page.titleDelta`, debounced like block text (§5, operations.md §3): 500 ms after the last keystroke (100 ms while someone else is on the page), on blur, on Enter, when moving into the first block (↓), before undo/redo and on flush. A title typed back to what is stored writes nothing. The field shows the stored title exactly (only "Untitled" shows as the empty field); spaces at its ends are trimmed **on blur, as an ordinary edit** (two deletions), not hidden while typing. Without a replica (the row not read yet, a type's description) the title is written as one `page.rename` as before, which the writer turns into a delta of this device's ids (docs/rtc.md §2.4, the client rule).
- **Undo:** title typing is in the page's undo scope (`UndoScope.OnPage`, operations.md §4: "a rename from the page header"), grouped like typing in a block (`UndoGrouping.TitleTyping`: keystrokes less than 1 s apart are one group; the title and a block never share a group). Ctrl+Z in the title undoes the page's history (the field's own undo is never used). Since live titles the undo is **selective** (docs/rtc.md §4.4): it removes my typed characters and re-types what I deleted, others' title typing in between stays, no "Undo anyway?". A title written as `page.rename` (no replica; the sidebar's dialog) keeps its precondition and asks, naming both titles ("“Page” was renamed to “Page (remote)” on another device…"). Renames from the sidebar stay in the page tree's history.
- **Sidebar and breadcrumbs update live:** each keystroke shows the typed title in the page tree (`StorePageTreeStore.previewTitle`) before it is written; the preview ends when the stored title equals it (the rename was committed), so the row never flickers back to the old title.
- **Remote title edits (live titles):** another device's title typing or rename is integrated into the replica and patched into the field with minimal replaces, focused or not, also while my own typing is pending (both merge, nothing is lost); the caret and selection are mapped by character ids (text inserted right at the caret goes after it). During an IME composition in the title the remote edits are integrated but held back and written into the field once the composition ends (docs/rtc.md §4.3). No coloured carets in the title (rtc-r5.md question 5). Without a replica the old rule applies: the field follows the stored title unless typed text is pending, which then wins (last writer wins, operations.md §6.4).
- **Keys:** **Enter** commits and puts the caret at the start of the first block; on an empty page that is the unsaved draft block, created by its first keystroke (§5). **↓** on the title's last line (it usually has one) commits and moves into the first block's first line, keeping the x position. **↑** on the first block's first line moves into the title's last line at the same x (scrolling the header back into view first). Ctrl/Cmd+Z, Ctrl/Cmd+Shift+Z and Ctrl/Cmd+Y go to the page's history. **Tab** moves focus to the header's chips (Shift+Tab back); the title never takes a tab (2026-11-17). Focusing the title stops editing a block (and clears a selection across blocks); the formatting bar does not apply to the title. Keys typed right after Enter or ↓, before the block's field has focus (it is composed a frame later; the web moves DOM focus later still), are handed to the block rather than left in the title (verified in the web build).
- **Input:** at most 1,000 characters (core's title limit); typing past it keeps the first characters of what was typed or pasted that still fit. Pasted line breaks and tabs become spaces, other control characters are dropped; a soft keyboard's Enter acts as Enter.
- **Caret:** the field uses `FocusReplayingInteractionSource`, like the block field, because ↑ from the first block can focus it while it is first composed (after scrolling back); the header item is pinned while the title has focus. Covered by `PageEditorCaretTest.theTitleDrawsTheCaret`.
- **The sidebar's "Rename" (proposed — for user review):** the More menu's **Rename** and **F2** keep opening the rename dialog for every page, also the open one. Reasons: the sidebar acts on the row it was opened on, in the same way for every row and in the narrow-window modal sidebar (where focusing the title behind the modal would need closing it first); and the dialog cannot fight with pending title text, because using the sidebar blurs the title, which commits it.

## 12. Tags typed in the text

User decision 2026-11-15 (VISION.md §3): typing `#tag` in a block adds a tag; the tags line (ui-properties.md B4) is the one place tags live, so the tag **moves** there and leaves the text. Code: `TagTyping.kt` (rules, `TagSuggestions`), the tag part of `PageEditorState` (`openTagMenu`, `moveTagToTagsLine`), `PagePropertiesState.planAddTag`, `collectWorkspaceTags`. Tests: `TagTypingTest`, `TagTypingUiTest`, screenshots in `TagsSearchScreenshotTest`.

- **Trigger:** `#` followed by a word character, typed at the start of a block's content (also after a list marker or `> `) or mid-text. `# ` (hash, space) stays the heading shortcut. **Proposed:** the `#` must follow the start of the content, whitespace, or an opening bracket or quote (`( [ { " ' “ ‘ «`): so `C#`, `issue#4`, `page#anchor` (URLs), `\#` and `&#…` stay text. Not in a code block or divider, inside inline code (an odd number of backticks before it), inside a link label `[…`, a link target `](…` or a page link `[[…` (a simple scan of the text before the `#`, not the full inline parser). The menu opens only when the word's first character is typed after the `#`; typing a `#` in front of existing text does not open it.
- **Word characters (proposed):** letters, digits, `_` and `-` (not first). Any other character (`.`, `,`, `/`…) closes the menu and the text stays. At most 80 characters.
- **Only digits is not a tag (proposed, as Obsidian):** `#1`, `#2024` never become tags ("we are #1", "issue #4"); a word with at least one other character does (`#2024goals`). Such a word has no Create entry, and while nothing matches no menu is shown at all.
- **Menu:** the same mechanism and visuals as the slash menu and the `[[` picker (§10 "How both menus work"): drawn over the editor, the field keeps focus, ↑/↓/Enter/Tab/Esc, a click chooses. It lists the workspace's tags whose name **starts with** the typed word (case-insensitive), **most used first** (pages carrying it), then by name, at most 8 (proposed); then **Create “#word”** in its own group when no tag has exactly that name (any case). Tag entries show the name after the `tag` icon (the icon is the `#`, proposed); 240 dp wide like the slash menu.
- **Workspace tags:** the built-in tags (`n:tags`) of live pages (not in the trash or under a trashed page), deduplicated case-insensitively (the most common spelling wins). Computed in the app (`collectWorkspaceTags`) from `loadAllPages` + `loadAllValues` each time the menu opens. **Follow-up (store query):** a distinct-tags read in `storage` (one SQL query over the tag element rows) instead of loading every value row; `core`/`storage` were not changed here (another agent was working on them).
- **Ending the word:** a **space** or **Enter** (or Tab, or a click on an entry) ends it. Space keeps the word as typed, but in the spelling the workspace already uses if a tag matches in another case (proposed); Enter/Tab/click take the highlighted entry (the first existing match, else Create). A pick takes the whole word, also letters right after the caret (`#ca|ts`).
- **One operation, one undo step:** the typed `#word` (and space) is first written as ordinary typing; then **one operation** holds the block's new text and the tags change from `planSetTags` (the tags line's rules: normalized, deduplicated case-insensitively, new tags appended, order kept). A tag the page already has only leaves the text. Undo restores the `#word` text and removes the tag; a second undo removes the typed text.
- **The text left behind:** `#word` and the space typed after it are removed; if a space then remains on both sides of the gap (or at the start of the content), one goes, so no double space is left (`I like #cats dogs` → `I like dogs`). The caret stays where the `#` was. A tag at the end of a line keeps the space before it (typing continues there).
- **Esc** closes the menu and leaves `#word` as plain text; a space after that does not make it a tag (the menu only opens while the word's first character is typed). Closing otherwise as for the other menus (caret move, another block, click, scroll, blur).
- **Only with properties:** the tag is planned against the page's loaded rows (`PagePropertiesState.snapshot`); without a properties backend, or before it loaded, `#` is plain text.
- **Web:** nothing platform-specific: the word, the space and Backspace are followed through text changes of the field (as the slash menu's query), and Enter goes through `PageEditorState.enter` from both the key handler and the field's line-break input, so the CMP-8773 Backspace/typed-key quirks do not apply. Not tried by hand in a browser yet.
- **Known limitation:** two tags ended within a few milliseconds (faster than the properties reload after the first commit) are planned against stale rows; in practice a human cannot type `#a #b ` that fast. Also not handled: IME composition inside a tag word (untested).

## 13. Inline formulas `{= … }` (databases.md D9; built 2026-11-16, G43)

Block text may hold inline formulas, `{= code }` (D9.1: `/link-property` embeds and hand-typed formulas are both such
plain text). The core side is databases.md D9.3; the editor UI is built (G43, "As built" below).

- **Syntax:** `InlineParser` gives an `InlineStyle.Formula` span; the code is lexed by the language up to its closing
  `}`. It is opaque like inline code and links: no formatting, links or escapes inside, and `[[`, `/` don't open menus
  there. Literal `{=`: `\{=`, or inside inline code / a code block. Unclosed or blank code stays text.
- **Chips are atomic** (proposed 34): the editor shows `InlineFormulas.runs(text)` with a chip per formula, also in the
  active block; `snapCaret` / `snapSelection` keep the caret and selections out of chips, `deleteBackward` /
  `deleteForward` remove a chip as one unit. Inactive blocks: `DisplayProjection` keeps the formula's text whole under
  one `DisplaySpan(Formula)` for the chip to cover.
- **Typing `{=`:** `InlineFormulas.openedBy(before, after, caret)` gives the `{`; the single-line code field opens there
  (`this` = the page); Done → `InlineFormulas.insert`, Esc leaves `{=` as typed. A chip's Edit formula → `replace`.
- **`/link-property`:** an app slash command (like `/database`): page picker → `InlineFormulas.linkableProperties` →
  optional label → `InlineFormulas.linkPropertyText`.
- **Values:** `DatabaseEngine.observeInlineFormula(InlineFormulaRequest(pageId, code))`, one flow per chip.
- **Search** sees a linked property's label and other formulas' code (never ids or values). **`#tag`** typing skips
  formulas too (`TagTyping.openedBy` checks `InlineFormulas.isInside`, G41). **Formatting** "clear" keeps a formula's
  markers.

**As built (G43, 2026-11-16)** (app `editor/`: `InlineFormulaChips.kt`, `InlineFormulaPopovers.kt`, `OffsetMap.kt`;
tests `InlineFormulaChipsTest`, `InlineFormulaUiTest`, screenshots `InlineFormulaScreenshotTest` →
`app/build/editor-screenshots/`):

- **Chips are text.** Each `{= … }` is replaced by the chip's label (`ChippedText`: the active field's output
  transformation, which also hides list indentation; an inactive block's display text). `OffsetMap` maps raw (or
  display) offsets to the shown text both ways; a shown offset inside a chip goes to its nearer edge. The chip's
  outline (1 dp `outlineVariant`, 8 dp corners, 28 dp high), the page icon (18 dp `primary`; the default page icon,
  the linked page's own icon isn't known to the chip yet) and the `fx` marker are drawn behind the text from its layout.
  Label parts use no-break spaces, so a chip doesn't wrap unless it is wider than the line. Hover: 8 % layer and the
  hand pointer (inactive blocks).
- **What a chip shows** (`ChipContent`): a linked property: icon, page title · property name (or its label, if any),
  `fx` when computed, the value (semibold, "–" when empty); a broken link (page gone or property removed): `link_off`
  and its stored label ("Deleted page" / "Deleted property" without one) in `error`; any other formula: `fx` and its
  value, "Formula error" when it has none; "…" until the first value arrives.
- **Atomic:** ← / → over a chip jump it; any caret the field puts inside one is snapped out (direction of the move), a
  selection grows to whole chips; Backspace after / Delete before a chip deletes it (one undo step; also the web's
  Backspace interceptor). Shift+← / → selects a chip whole; Enter on a selected chip opens it.
- **Click on a chip** (active or inactive block) opens its popover (`surfaceContainerHigh`, 20 dp corners, under the
  chip): a stored linked value is edited in place (text / number / date in the cell editor, a select's choices, a
  checkbox; `planCellEdit` over `pageRows`, submitted as one undo step of this page, "Edit grade"); a computed value or
  another formula shows the read-only highlighted code and "Value …"; a broken link says so. Actions: Edit formula,
  Open ‹page› (linked), Close.
- **`{=`** opens the single-line code field in a popover under the `{` (`this` = the page's types). Enter or Done →
  `insert` (blank code removes the `{=`); Esc or Cancel leaves `{=` as typed; a click outside stores it unless blank.
  The typed `{=` stays unwritten while the field is open (like a menu's trigger), so the formula is one undo step back
  to the text before `{=`. Edit formula uses the same popover (`replace`).
- **`/link-property`** ("Link property", aliases link-property, property, embed, value, formula; only with databases):
  the `/query` goes and a picker opens at the caret: pages (search), then the page's properties
  (`linkableProperties`; a group opens its subproperties, one level per step), then an optional label; Enter inserts
  `linkPropertyText` (one undo step). Esc / click outside cancels.
- **Values:** `ObserveInlineFormulas` collects `DatabaseBackend.observeInlineFormula` (the engine's flow) once per
  distinct code on the page into `PageEditorState.formulaValues`; without databases (no engine) `{=` stays text.

## 14. Block handle and block menu (user decision 2026-11-18; built the same day, no mockup)

Before this a database block could not be deleted, and nothing could be put above a database at the top of a page.

- **Handle (PC only, mouse):** three dots left of each block's first line (a database: level with its view bar), in a
  30 dp gutter left of the text column (**proposed** sizes: 24 dp handle, 4 dp dots 6 dp apart). Shown while the block
  is hovered; hovering the handle lights the dots up in `primary` (no background, same 24 dp hit area). **Drag** moves the block: the dots merge into one 20 dp `primary` line (fast spatial spring), the block
  stays in place dimmed (40 %), a 3 dp `primary` drop line shows the slot (between blocks; for a database, in the
  spacing around it), the list scrolls at its edges. One `block.move`, one undo step. **Click** opens the block's menu
  below the handle and **does not move the caret** (user decision 2026-11-18): the menu acts on the handle's block.
- **Touch has no handle.** A **long press** on a block opens its menu (not in the block being edited, where the field
  selects a word); the rest of that touch is swallowed so it does not also tap the block.
- **Right-click** (and Shift+F10) opens the context menu at the pointer (it moves the caret there, as a click would).
- **Menu of a text block:** from the handle, **Turn into ▸**, **Add block above** and **Duplicate** for that block. From
  a right-click or long press, the context menu (ui-formatting-bar.md "Context menu"), whose Block group adds **Add
  block above** and **Duplicate**. Add block above: an empty text block above, caret in it, one undo step.
  **Duplicate** (Ctrl/⌘+D in a block; roadmap 2026-11-27): a copy directly below, a callout or quote with its whole
  body (as a drag moves it), new ids, caret at the end of the copy, one undo step.
- **Moving containers** (roadmap 2026-11-27): dragging a callout's header (or a quote's first block) moves the whole
  container, body and nested containers, as one unit (one undo step); it lands only where it does not swallow the
  blocks after it (a slot inside another container snaps to the nearest one that fits). A body block moves alone.
- **Menu of a database block:** **Add block above**, then **Delete database** (danger). Delete removes only the block
  (the pages it lists stay); snackbar "Deleted database. Its pages stay." with Undo (while it is the newest step).
- **Delete block everywhere** (user request 2026-11-20): every block's handle menu and right-click menu can delete
  it, as the last item in a group of its own (danger colour). Text blocks (any kind, also code, math, divider):
  **Delete block** — the handle menu after Turn into / Add block above, the context menu after the Block group while a
  block is edited. Databases keep **Delete database**; tables have **Delete table** in the handle menu and now also
  at the end of a cell's right-click menu. Deleting the block being edited puts the caret at the end of the block above
  (below, for the first); the last block of a page becomes an empty one. One undo step, snackbar "Deleted block" with
  Undo (`PageEditorState.deleteBlock`).
- Not built: moving several selected blocks at once, nested list items moving with their parent, a drag ghost,
  keyboard move up/down.
- Code: `editor/BlockHandle.kt`, `PageEditor` (rows, drop slot, long press), `EditorContextMenu.kt`,
  `PageEditorState.insertBlockAbove` / `moveBlock` / `removeDatabaseBlock`.

## 15. Math (core built 2026-11-18)

LaTeX math, Pandoc's `tex_math_dollars` subset; only `$…$` and `$$…$$`. Blocks store text; nothing new is stored.
UI: [ui-math.md](ui-math.md) (approved 2026-11-18).

- **Inline math `$…$`** (`InlineStyle.Math`; `InlineSpan.content` is the LaTeX source). The opening `$` is not followed
  by whitespace; the closing `$` is not preceded by whitespace and not followed by a digit; the LaTeX is not empty.
  So "costs $5 and $10" stays text, `$x$5` is no math, `$x $y$` is the math `x $y`. Unclosed `$` stays literal.
- `\$` is a literal dollar (an escape, hidden when inactive like other escapes); it never opens or closes. Inside
  math a backslash and the character after it are skipped, so `$a\$b$` is one span with the source `a\$b`.
- A `$` next to another `$` neither opens nor closes: `$$` inside a paragraph stays literal (display math is a block).
- Math is opaque like inline code: no bold, links, escapes or `{=` inside. Of overlapping opaque spans the one that
  starts first wins (`` `$x$` `` is code). Math may sit inside bold (`**see $x$**`). None in code or math blocks.
- Inactive display (`DisplayProjection`): inline math is atomic like an inline formula: the whole `$…$`, markers
  included, stays in the display text and its `DisplaySpan` covers it, for the UI to draw the rendered formula over.
  Search sees the raw `$…$`. Clear formatting leaves math alone; no `/` or `[[` menu and no `{=` field inside it.
- **Math block** (`BlockKind.MathBlock`, mirrors the code block): the first line is exactly `$$` (trailing spaces
  allowed), then LaTeX lines, then a closing `$$` line; without one it runs to the end of the block. A single line
  `$$…$$` whose LaTeX is not blank and holds no `$$` is a math block too (prefix and suffix are the two `$$`;
  `BlockSyntax.isSingleLineMathBlock`). Anything else starting with `$$` ("$$5 off", `$$x$$ more`) is a paragraph.
  The LaTeX source is `BlockSyntax.content` (`mathSource`); the fences are hidden when inactive.
- Editing as in a code block: Enter after a lone `$$` closes the fence with the caret on the empty line between;
  Enter inserts a line break; Enter on an empty last line (or Ctrl+Enter) leaves the block. In a single-line `$$…$$`,
  Enter after the closing `$$` leaves it, elsewhere it becomes the fenced form with a line break at the caret. Never
  merged with a neighbour; paste inside is verbatim; pasted Markdown keeps a fenced `$$` block whole and makes a
  `$$…$$` line a block of its own. "Turn into" adds or removes both fences. A conflict copy is a label block plus the
  verbatim text, like a code block. Slash menu: "Math block" (`$$`), after Code block.

## 16. Collapsible headings (built 2026-12-13, no mockup)

- **Section:** a heading's section is every block after it up to the next heading of the same or a higher level
  (`#` is higher than `##`) in the same quote or callout, or the end of that container (the page's end outside
  containers). Headings inside a nested quote or callout don't end it. A heading with nothing after it has no section
  and doesn't fold. Rules in core: `HeadingSections`.
- **Fold state:** per viewer, never synced: nothing is written to the page, other people and exports see everything.
  Folds are **remembered on the device** (user decision 2026-12-14) across pages and restarts, like the sidebar's
  expanded pages: one set of folded heading block ids in the device's storage (`editor.foldedHeadings`, the newest
  5,000), `HeadingFoldMemory`, shared by every editor of the session.
- **Chevron (user decision 2026-12-14):** in the gutter **left of ⋮**, on the heading's first line, drawn like ⋮: an
  `expand_more` glyph (20 dp in the handle's 24 dp), `onSurfaceVariant`, `primary` on hover, no state layer; it points
  right while collapsed and down while open (rotation on fastSpatial). On PC it shows on hover (like ⋮) and **stays
  visible only while collapsed**; on touch, which has no ⋮, it sits in ⋮'s place and is **always visible**. It centres
  31 dp before the text, reaching into the page's 40 dp side margin (closer on narrower margins); on touch centred in
  the margin (phones: 16 dp). Hidden in select mode (the checkbox takes the
  gutter), and absent on headings with nothing to fold.
- **Keys:** **Ctrl/⌘+Enter** in a heading folds or unfolds it (as in a callout title). **Enter** in a collapsed heading
  opens it first (the new block would land in the folded section). Backspace into, or Delete from, a folded block
  opens the headings around it first. Arrow keys skip folded blocks; folding moves the caret from the section to the
  end of the heading and drops a selection that reaches into it.
- **Outline:** a heading in a collapsed section is listed with `unfold_more` like one in a folded callout; jumping to
  it opens the headings around it (`OutlineEntry.foldedCallouts` holds both).
- Code: `PageEditorState.toggleHeadingFold` / `isHeadingCollapsed` / `headingSectionOf`, `HeadingFoldMemory`,
  `BlockHandle.HeadingFoldChevron` (placed in `PageEditor` next to ⋮).

## Known issues

- **IME and soft keyboards not verified by a human** (dead keys, Japanese IME, Gboard; Backspace at the start of a block with a soft keyboard does not merge, as in Protiki). Moving to another block restarts the platform's input session.
- **Web, very fast input:** with keys arriving faster than frames (seen only with automation in a throttled browser pane), text typed right after Enter could land out of order. Normal typing in the browser pane was correct. Needs a check by a fast typist on a real browser.
- Bullets and numbers use one style at every level; nested numbered lists are decimal.
- Formatting across several blocks (Ctrl+B with blocks selected) is not supported; the keys do nothing.
- Pastes are chunked by change count, not by size.
- **Phase 2:** the menus were not tried on touch (Android, iPad) or with a soft keyboard; they cannot crash there, but placement over the keyboard is unverified. While a menu is open its typed trigger and query are only in memory: closing the tab without the unload prompt (or a crash) loses them, like any typing in its 500 ms debounce.
- The 1000-block page was not measured in the app yet; parsing and projection costs are the Protiki numbers (≈15–19 µs per block parse, 21 ms for all 1000; only visible blocks are composed).
