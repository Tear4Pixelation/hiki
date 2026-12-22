# Find & Replace: core progress

> Branch `find-replace-core` (from `find-replace-design`, doc round 2 merged). Design: [ui-find-replace.md](ui-find-replace.md),
> Q1–Q20 approved as recommended (2026-12-13). This file covers the non-visual core and the seam the bar UI joins.

## Built

| Part | Where |
|---|---|
| Query, scope (`FindScope`, 7 flags incl. image captions; `encode`/`decode` for `ui.findScope`), word rule | core `io.hiki.core.find/FindQuery.kt` |
| Regex time limit (`FindDeadline`, `DeadlineCharSequence`, `FindTimeout`) | `FindDeadline.kt` |
| Matching units: display text per block / cell line / formula run, raw + display offset maps, atoms (page links, chips, bare URLs, web-link edges) | `FindUnit.kt`, `FindUnits.kt` (`FindContext` = what the app supplies) |
| Matcher (literal / regex, match case, whole word, invalid pattern, too slow, 10,000 display cap) | `FindMatcher.kt` |
| `$0 $& $1…$99 ${name} $$ \n \t \\` expansion (own code) | `ReplacementExpander.kt` |
| Writing a match into Markdown (first-character formatting, escaping, `$` → `\$` in inline math, line-break rule) | `MarkdownReplacement.kt` |
| Replace one / Replace all plans from the page as it is now (blocks, table cells via `TableMarkdown`, image alt, title, embedded sources with per-page counts) | `FindReplacePlanner.kt` |
| Offset mapping through an edit (caret restore, active field) | `TextOffsetMapping.kt` |
| Editor write: one compound operation, one undo step, typing flushed first, read-only refused | `PageEditorState.findPage()` / `replaceFound(label, plan)` |
| Controller + seams | app `io.hiki.app.editor.find/FindReplaceState.kt`, `PageFindContext.kt` |
| `ui.findScope` device preference | `DevicePreferences.findScope` / `setFindScope` |

## Regex deadline spike (§5.3, Q14): works on JVM and wasm

`RegexDeadlineSpikeTest` (core `commonTest`) runs `(.*a){25}` on 24 a's (≈ 1 s on JDK 21 without a limit) through
`DeadlineCharSequence` with a 50 ms budget:

- **JVM** (`java.util.regex`, so also Android's): `FindTimeout` after ~50–60 ms.
- **wasm (Node)**: `FindTimeout` after the budget too: Kotlin's own regex engine (Harmony port, shared with Native) reads
  the input through `CharSequence.get` while backtracking.

So the 250 ms budget is enforced everywhere by the same code; the search runs synchronously on the caller (latest
wins), no per-platform dispatcher or web chunking needed. The clock is read every 1,024 character reads and between
units. Note: the textbook `(a+)+$` is no test on JDK 9+ (memoized, fails at once).

## Controller API (for the bar UI)

```kotlin
val find = FindReplaceState(
    target = PageEditorFindTarget(editor),                 // FindTarget seam (fake in tests)
    context = PageFindContext.of(editor, pageEmbeds),     // titles, chip values, web links, embeds
    scopeStore = DevicePreferencesFindScopeStore(prefs),  // ui.findScope
    memory = windowFindMemory,                            // FindSessionMemory: last query/replacement per window
)
```

| State (Compose-observable) | |
|---|---|
| `isOpen`, `expanded`, `canReplace` | bar open, replace row shown, page editable |
| `query: FindQuery` (text, matchCase, wholeWord, regex), `replacement` (var) | |
| `scope: FindScope` | "Search in"; `scope.isDefault` for the badge dot |
| `result: FindResult` (`Empty` / `Found` / `InvalidPattern` / `TooSlow`), `matches`, `currentIndex`, `current` | |
| `countLabel` ("3 of 17", "3 of 10,000+", "No results", "Invalid", "Too slow"; null when empty), `errorMessage` | §2.4 |
| `currentNotReplaceable: NotReplaceableReason?` | Replace's disabled tooltip |
| `rawRangeOf(match)`, `displayRangeOf(match)` | highlight seams (raw: active block / cell / title; display: inactive block's `DisplayText`) |

| Command | |
|---|---|
| `open(seed, expand)` / `close(restoreFocus)` | Ctrl+F / Ctrl+H / Esc; close restores the caret mapped through edits |
| `setQueryText`, `toggleMatchCase`, `toggleWholeWord`, `toggleRegex`, `updateScope`, `toggleReplace(open)` | each re-searches at once |
| `next()`, `previous()` (wrap), `select(match)` (click on a highlight) | |
| `replace(): FindReplaceWrite?` | one undo step "Replace", next match becomes current; null = refused / gone |
| `replaceAll(): ReplaceAllOutcome?` | `replaced`, `skipped`, `replacedInOtherPages: Map<PageId, Int>` (snackbar "Replaced 17 (3 in Deploy guide)"), `write.submitted` for Undo via `editor.undoIfNewest` |
| `refresh()` | **the UI must call it** after page changes (local edits, remote edits debounced 100 ms) |

## Behaviour notes / deviations

- **Scope** limits find and replace (Q15). Parts never replaceable stay found and skipped: page-link titles, chips,
  bare URLs (shown as their address), matches over a web link's edge, embeds of view-only pages, and an embedded block
  shown a second time (embedded twice or from this page: replaced at its first place).
- **Embedded blocks** (Q19): written as `block.editText` of the source page's block inside the host page's compound
  operation (one undo step in the host page's history; tested on a real store, undo restores the source). Tables and
  images inside embeds and nested embeds are not searched (v1).
- **Math** (§3.1): delimiters are outside every run; inline math / math blocks are runs of their own. Scope "Math" off
  skips them.
- **Table cells**: each cell line is its own run (a match never spans a cell's line break); written back through
  `TableMarkdown.render` (the whole table is re-rendered, as the table UI does).
- **`\n`** stays a line break in code blocks, math blocks and quotes; a space elsewhere (also in table cells and inline math).
- **Escaping**: inline markers ``\ * _ ~ ` [ ] $`` and `{=` always; `# > - + 1.` at a line start. Inside inline code
  nothing; in inline math only `$`.
- **Formula chips** are searchable by their evaluated value only (unevaluated ones can't be found).
- **Caret restore** maps the offset with a prefix/suffix diff (`TextOffsetMapping`), not the CRDT caret refs; good for
  one replaced range per block, approximate when several matches in the caret's block changed.
- `FindUnit.text` for blocks is not identical to the editor's display text (web links read as their text, chips as
  labels); use `displayRangeOf` for highlights, never unit offsets.

## UI (branch `find-replace-ui`, core merged in)

| Part | Where |
|---|---|
| Bar: wide (search · tools · chevron, replace row below), compact rows, search row only (touch while editing), invalid-regex tooltip and underline, view-only, "Search in" menu (non-focusable `HikiMenu`, ticks stay open, badge dot, Reset) | app `editor/find/FindBar.kt` |
| Narrow-window rule (16 dp margins, field 360 → 160 dp, compact, labels dropped), measured label widths | `editor/find/FindBarLayout.kt` (`FindBarLayoutTest`) |
| UI state around `FindReplaceState`: fields, focus requests, menu highlight, reveal requests; window memory | `editor/find/FindBarState.kt` |
| Shared with the formatting bar: `ToolbarSegment` (per-corner outer/inner), `BarButton` / `BarIconButton` (optionally focusable, focus ring) | `editor/FormattingBar.kt` |
| Highlights: active field (fill + `onTertiary` text through the output transformation), inactive blocks, whole rendered inline formula, whole math block, zero-length bars | `editor/FindHighlights.kt`, `PageEditor.kt` |
| Docking (bottom-centre, 16 dp, above the keyboard; 8 dp above the docked formatting bar on touch), open / close motion, snackbar lifted, refresh on edits (100 ms), Esc in the editor, reveal (jump to one third, callout unfold), Replace all snackbar with Undo | `PageEditor.kt`, `editor/PageFind.kt`, `find/FindTexts.kt` |
| Shortcuts `Find`, `Replace` (Ctrl+H, ⌘⌥F), `FindNext` / `FindPrevious` (F3, Ctrl+G only while open); web intercepts (`h`, `g`, F3; ⌘H left to the system on Apple) | `shell/ShellShortcuts.kt`, `AppShell.openPageFind`, `wasmJsMain/WebLifecycle.kt`, `Main.kt` |
| Palette "Page: Find", "Page: Replace" (editable pages only); Ctrl+K "In content" hit seeds the bar at the hit | `AppShell.kt`, `find/FindSeedRequests.kt` |
| `HikiMenu`: `focusable` flag, `AboveEndWithGap` placement | `ui/menu/HikiMenu.kt` |

Also built:

- Highlights in table cells (shown and edited), image captions, the page title and top-level embedded blocks (the
  host page's bar through `LocalHostFindBar` / `LocalFindHighlightSource`); matches in rendered inline formulas are
  filled under the formula (`FindFormulaUnderlay`).
- `PageFindContext.of(editor)` reads `editor.embeds` at each search (now snapshot state); the bar refreshes when
  embeds attach or their sources resolve.
- Esc gives the focus back to the page tree row it came from (`FindFocusReturn`, set by the sidebar rows).
- A current match in a wide table's cell scrolls the table sideways (code blocks wrap, they have no sideways scroll).
- The count's live region also reads the current match's line ("2 of 4: The release is ready.", §9).

Tests: `FindBarUiTest` (fake `FindTarget`), `FindEditorUiTest` (real page editor), `FindBarLayoutTest`,
`FindTextsTest`, `ShellShortcutsTest`; `FindBarScreenshotTest` and `FindEditorScreenshotTest` (jvmScreenshotTest)
render into `app/build/find-bar-screenshots/`.

Not in v1: highlights inside nested embeds (an embed in an embed isn't searched).
