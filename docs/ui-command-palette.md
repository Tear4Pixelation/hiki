# Command palette

Built 2026-11-20 from the "Features" page (Hiki Development / Features → Command pallette: "a prefix in search and a
separate command like in vscode"). Not mocked separately: it is search (ui-search.md) with actions instead of pages.

## Opening and switching

- **Ctrl+/** (⌘/ on Apple) opens or closes it from anywhere (window-level shortcut `ShellShortcut.CommandPalette`;
  Shift is allowed, since layouts such as German type `/` with Shift). It opens empty, listing every command.
- **`>` typed first in search** switches to the palette with the rest of the query (`>tra` → palette with `tra`).
- **Backspace in the empty palette field** switches back to page search (as deleting VS Code's `>`).
- **Ctrl+K** in the palette switches to search; **Ctrl+/** in search switches to the palette. Switching keeps the focus
  saved from before the first of them opened, so Esc returns to the editor's caret or tree row.
- Esc, the scrim and `arrow_back` close it in one press.

## Look

Exactly search's surfaces and motion: the primaryContainer bar (placeholder "Run a command", no scope chips or Tab cap),
the joined surfaceContainer results, the section header, the 56 dp rows with the selected secondaryContainer row and the
return icon, the match highlight/underline. `SearchMetrics` is the single source of the measurements. A row is one line:
icon, label, then the shortcut label (labelLarge, onSurfaceVariant; pointer devices only, as the Tab cap).

## Commands

Every command is named **`<Scope>: <Action>`** ("Page: Share"), VS Code style (user, 2026-11-20). Scope
(`CommandScope`) and action are stored separately on `PaletteCommand`; `label` joins them for today's rendering, and the
list item keeps the match highlights per part, so a later look (muted scope, scope icon, scope column) changes only the
row. There are no section headers: one "Commands n" header, the commands in `CommandScope` order.

Only commands that can run now are listed (no disabled rows).

| Scope | Actions |
|---|---|
| Page | Share (Ctrl+Shift+S, when sharing is available), Rename, Move, Add subpage (can edit), Pin / Unpin, Export… (Ctrl+Shift+E), Outline (Ctrl+Shift+O, when the page has two headings or more: ui-outline.md), Move to trash (can edit), New (can create top-level) |
| Edit | Undo, Redo (when there is something to undo/redo; same history as Ctrl+Z, picked by focus) |
| Search | Pages (Ctrl+K) |
| Type | New, Show all types |
| Trash | Open |
| Sync | Show details |
| Settings | Open (Ctrl+,) |
| Sidebar | Collapse / Expand |

Matching: every query word must occur in the scope, the action or a hidden keyword ("delete" finds "Page: Move to
trash"); a colon separates words, so "page: sh" and "page share" work. Ranking: the action or the whole name starts with
the query, then a word does, then substring, then the rest; ties in scope order.
The query is parsed and matched by search's engine (core `SearchQueries` with `QueryGrammar.Commands`,
`WordMatcher.matchesAll` / `highlightRanges`; ui-search-filters.md), so "quoted phrases" stay together (`"to trash"`).

A command runs after the palette closes and the focus is back where it was, so Undo acts on the history the user was in.

## Adding commands

`AppShell` builds the list (`paletteCommands`) from
`PaletteCommand(id, scope, action, icon, shortcut, keywords) { run }`. Future features (find and replace, export, …) add
their entry there, with a new `CommandScope` if none fits, and a stable `id` (`scope.action`).

## Code

`app/…/commands/`: `CommandPaletteModel.kt` (commands, matching, list), `CommandPaletteState.kt`,
`CommandPaletteOverlay.kt`. It reuses search's internal pieces (`LeadingButton`, `SectionHeader`, `HighlightedText`, …
in `SearchOverlay.kt`); the Better Search rework should keep those or move them along.
