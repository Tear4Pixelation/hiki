# Better search: filter chips, autocomplete, words and paths

> Status: **approved by the user 2026-11-20** ("looks good"), with every recommendation below taken as the answer to
> its open question, plus the bar squeeze on adding or removing a chip (user, same day). Source: the "Better Search" section of the Features
> page (Hiki Development / Features) and the user's request: "when you add a tag/type to search it should be an
> outlined chip and you type after. With autocomplete of course. This search backend will be needed by command
> palette and maybe search/replace." Mockup: `mockups/better-search.html` (alternatives behind the top bar's
> switches). Extends ui-search.md, which stays the contract for everything not named here.

## What the Features page asks for

1. `#` or `tag:` filters by tag.
2. A prefix filters by type (`type:` or maybe `@`).
3. With a page `Superman` and a subpage `Life`, `Super Life` finds `Life`, and so does `Superman/Life`.

## UI

### Filter chips in the bar

- Typing `#`, `tag:`, `type:` (and `@`, open question 3) at the start of a word starts a **filter token**. The word
  stays plain text while it is typed; suggestions appear (below).
- Picking a suggestion (Enter, Tab, a click, or a **space after a full name**) turns the token into a **filter chip**
  placed before the text, and the caret stays where the token was. Chips come first, in the order added; the text
  follows them.
- **Pasted filters** (user, 2026-11-20): text inserted all at once (a paste; the text grows by more than one character) turns every `#name`, `tag:name`, `type:name` or `@name` inside the inserted part whose name is an existing tag or type (ignoring case) into a chip, in text order, with one bar squeeze; the tokens leave the text (with one adjacent space). Names that match nothing stay as text. (`SearchState.commitPastedFilters`, test `SearchUiTest.pastedFilterTextBecomesChipsAndUnknownNamesStayText`.)
- The text field and its chips scroll sideways together when they are wider than the bar, keeping the caret in view.
  The placeholder is hidden while there are chips.

| Property | Value |
|---|---|
| Chip | M3 **input chip**, outlined: 32 dp high, 8 dp corners, 1 dp outline |
| Outline | `onPrimaryContainer` at 38 % (proposed; alternatives `outline` and `outlineVariant` in the mockup) |
| Leading icon | 18 dp, 8 dp before it, 4 dp after it: `tag` (Material Symbols `#`) for tags, the type's own icon for types |
| Label | Label Large (14 sp, medium), `onPrimaryContainer`: the tag or type name (variant: `#name` / `type: name`) |
| Trailing | 18 dp `close`, 8 dp before and after it; click removes the chip; hover 8 % circle |
| Spacing | 4 dp between chips (as the scope chips), 8 dp from the last chip to the text |
| Selected (keyboard) | filled `secondaryContainer` / `onSecondaryContainer`, no outline (the input chip's selected state) |
| Enter | scale from 0.8 (fast spatial) and fade (fast effects) |
| Hover | 8 % state layer |
| Bar squeeze (user, 2026-11-20) | adding or removing a chip gives the action weight: the whole search bar scales to 0.97 in 90 ms (fast effects), then springs back to 1 (fast spatial, a small overshoot); origin the bar's centre; the results do not move |

Keyboard:

| Input | Action |
|---|---|
| `Backspace` or `←` at the start of the text | selects the last chip |
| `←` / `→` with a chip selected | moves along the chips; `→` past the last one returns to the text |
| `Backspace` / `Delete` with a chip selected | removes it |
| Typing with a chip selected | deselects it and types into the text |
| `Tab` while a filter token is typed | completes the selected suggestion (otherwise Tab still cycles the scope) |
| The leading `cancel` button | clears the text **and** the chips (the query counts as not empty while there are chips) |
| `Esc` | closes search in one press, also while suggesting (ui-search.md rule) |

### Autocomplete

**A (recommended): suggestions in the results surface.** While a token is typed, the results show a **Tags** or
**Types** header with the matching names, as ordinary 56 dp rows: icon, name with the match highlighted, then
"Tag · 8 pages" / "Type · 4 pages" in the path slot. The selected row shows a `Tab` key cap before the return icon.
Ordering: exact name, then names starting with the query, then names containing it; within each by page count, then
by name. At most 8. Tags and types already chipped are left out. No match: "No tags match “…”." /
"No types match “…”."

**B: an M3 Expressive vertical menu** (vibrant, `tertiaryContainer`, ui-properties.md "Row menu" values) anchored under
the token's start, over the results, which keep showing the pages for the current chips and text.

A keeps one place to look and reuses every row rule; B keeps the results visible but adds a third surface over a
joined pair.

### Results with filters

- Every chip narrows the pages: a page must have **every** chipped tag (ignoring case) and **every** chipped type
  (open question 4).
- **Chips and no text:** a **Pages** *n* header with every matching page, in tree order. None: "No pages have #hiki,
  Book."
- **Chips and text:** the usual Titles / In content sections over the filtered pages. No hits: "No pages match “x”
  with #hiki."
- **Create page “x”** stays the last row; with chips it gets a second line "with #hiki, Book" and the new page gets
  those tags and types (open question 7).
- The **Types** scope ignores chips (it lists types).

### Words and paths

The query text is split into **words**; `"…"` keeps a phrase together.

- **Title hit:** every word occurs in the page's title **or in a parent's title**, and at least one occurs in the
  title itself. So `Super Life` finds `Life` under `Superman`, and `Projects` alone does not list every subpage of
  Projects.
- **`/` pins parents:** `Superman/Life`: the last segment's words are all in the title; each earlier segment matches a
  parent, in order from the top (not necessarily adjacent). `/` is only a separator outside quotes.
- **Content hit:** every word occurs in the page (title or text), at least one in the text; the snippet starts at the
  first word found. A path query (with `/`) has no content hits.
- **Highlights:** every word, in the title, the snippet **and now the path** (a parent that matched shows why the page
  is listed).
- **Ranking (proposed):** titles holding every word first, then titles starting with the first word, then the rest,
  each in tree order; content hits in tree order (unchanged).

This changes today's behaviour: `bold text` used to be one substring; now its words may be apart. A phrase in quotes
gives the old behaviour.

## Backend: one query engine for search, the command palette and search/replace

Pure logic in `core` (`io.hiki.core.search`), tested without UI, so the command palette and search/replace reuse it.

### `SearchQuery` (core, new)

```kotlin
/** The prefixes a surface understands; search: `#`, `tag:` → Tag, `type:`, `@` → Type. */
class QueryGrammar(val filterPrefixes: Map<String, FilterKind>, val modePrefixes: Map<String, String> = emptyMap())

enum class FilterKind { Tag, Type }

/** A parsed query. [mode] is a leading mode prefix (command palette: `>`), null for none. */
data class SearchQuery(
    val mode: String?,
    val terms: List<SearchTerm>,            // words and "phrases", lower-cased for matching
    val pathSegments: List<List<SearchTerm>>, // split at `/` outside quotes; size 1 = no path
    val filterTokens: List<FilterToken>,    // typed filters not yet chipped (`#hiki ` pasted in, say)
)

sealed interface SearchTerm { data class Word(val text: String); data class Phrase(val text: String) }

/** The filter token the caret is in, for autocomplete; null when the caret is not in one. */
data class ActiveToken(val kind: FilterKind, val prefix: String, val query: String, val range: IntRange)

object SearchQueries {
    fun parse(text: String, grammar: QueryGrammar): SearchQuery
    fun activeToken(text: String, caret: Int, grammar: QueryGrammar): ActiveToken?
    /** The text after taking [token] out, and where the caret goes (the chip's commit). */
    fun withoutToken(text: String, token: ActiveToken): Pair<String, Int>
}
```

Chips are app state (`SearchState.filters: List<SearchFilter>`, a `Tag(name)` or a `Type(typeId)`), not text, so
renaming a type never breaks a chip.

### `WordMatcher` (core, new)

```kotlin
/** A label (and its parents) against the terms: null when it does not match. */
data class LabelMatch(val score: Int, val labelRanges: List<TextRange>, val parentRanges: List<List<TextRange>>)

object WordMatcher {
    fun matchTitle(title: String, parents: List<String>, query: SearchQuery): LabelMatch?
    fun matchText(text: String, query: SearchQuery): List<TextRange>?   // every term present, all ranges
    /** Generic ranking for any labelled list: the command palette's commands, the tag picker, etc. */
    fun <T> rank(items: List<T>, query: SearchQuery, label: (T) -> String, parents: (T) -> List<String> = { emptyList() }): List<Pair<T, LabelMatch>>
}
```

Built on `TextSearch` (same Unicode case folding as today).

### Store (storage)

`HikiStore.searchPages(request: PageSearchRequest): PageSearchHits` replaces the (query, inTitles, inContent)
signature:

```kotlin
data class PageSearchRequest(
    val contentTerms: List<String>,   // empty: no content search
    val tags: List<String>,           // every one required, ignoring case
    val typeIds: List<TypeId>,        // every one required
    val listFiltered: Boolean,        // no terms, only filters: every page passing them
)
```

- **Titles move to the app**: the page tree (titles, parents) is in memory already (`SearchTreeIndex`), so
  `WordMatcher.matchTitle` runs over it; the store answers content and filters only.
- **Filters** are `EXISTS` clauses on `type_memberships` and the `n:tags` elements in `property_values`, inside the
  existing `VISIBLE_PAGES` CTE. The app passes the set of filtered page ids to title matching.
- **Content with several words**: per word a `LIKE` condition; SQL keeps pages where every word occurs in some block
  (`GROUP BY page_id HAVING MAX(text LIKE ?) = 1 AND …`), Kotlin confirms on the display text, as today.
- `workspaceTags()` (exists, `PagePropertiesBackend`) and the live type list feed the suggestions; counts come with
  them.

### Who reuses what

| Piece | Search | Command palette | Search/replace |
|---|---|---|---|
| `QueryGrammar` / `SearchQuery.parse` | `QueryGrammar.Search`: `#`, `tag:`, `type:`, `@` | `QueryGrammar.Commands`: `:` separates words, no filters, no paths (`>` is switched in AppShell) | — |
| `activeToken` + chip state | yes | — | — |
| `WordMatcher` | titles (`matchTitle`, `rank`) | commands (`matchesAll` over scope, action, keywords; `highlightRanges`), built 2026-11-20 | — |
| `TextSearch` (find all ranges) | yes | — | plain find |
| `TextPattern` (plain / whole word / regex, `$1`, `${name}` replacement) | — | — | **not built here**; to be added next to `TextSearch` by Search/replace |

## Open questions for the user

1. **Suggestions A or B?** Recommended A (in the results).
2. **Chip outline:** `onPrimaryContainer` 38 % (recommended), `outline`, or `outlineVariant`? Label with or without
   the `#` / `type:` prefix text (recommended without: the icon says it)?
3. **`@` for types?** Recommended: `type:` and `@` now; if `@` is later wanted for people (author, mentions), it moves.
4. **Several chips:** all must match (AND), recommended. Excluding (`-#tag`) and "any of" later?
5. **Words in any order** (with quotes for a phrase) instead of one substring, everywhere (titles and content)?
6. **Tab completes** while a tag or type is typed (instead of cycling the scope)?
7. **Create page with chips** gives the new page those tags and types?
8. **Chips only** (no text) list every matching page in tree order, recommended. Sort by recently edited instead?
9. **Command palette** (not part of this feature, but the backend must allow it): `>` at the start of search switches
   to commands, plus its own shortcut (`Ctrl+Shift+P`) that opens search with `>` typed, like VS Code. Recommended.
10. Are chips kept when search closes and reopens (like the scope), or cleared? Recommended: kept, with the text
    selected as today; the `cancel` button clears both.

## Build plan once approved

1. core: `SearchQueries`, `WordMatcher` + tests (words, phrases, paths, Unicode, ranking, active token).
2. storage: `PageSearchRequest` with filters and multi-word content + `PageSearchTest` cases.
3. app: `SearchState` chips and token, the field with chips, suggestions, keyboard, highlights in the path,
   Create page with chips; `SearchModelTest`, `SearchUiTest`, `SearchLayoutTest` cases for the measurements above.

1–2 and 3 can run in parallel (app behind `PageSearchSource`).

## Implementation (app, branch better-search-ui)

- `SearchState`: `filters` (`SearchFilter.Tag` / `.Type`), `selectedFilterIndex`, `activeToken` (at the caret),
  `vocabulary` (tags with counts, types), `commitSuggestion`, `commitOnSpace`, `removeFilter`; chips survive close and
  reopen, `clearQuery` (the `cancel` button) clears them; `filterChangeCount` drives the bar squeeze.
- `SearchOverlay`: `ChipsAndField` (chips, then the field taking the rest, at least 96 dp — proposed; one sideways
  scroll), `FilterChip` (the table's values, `SearchMetrics.FilterChip*`), the keyboard table in the field's key
  handler, suggestion rows with the `Tab` cap, the Create row's "with …" line, path highlights.
- `SearchModel`: `filterSuggestions`, `buildSuggestionList`, `buildSearchList(filters, filteredPageIds)` ("Pages n",
  no-hit wordings), `SearchRanking.titleHits` / `rankTitleHits` (`WordMatcher.matchTitle` over the tree, parents top
  first; by score, ties in tree order), highlights and snippets with `WordMatcher.highlightRanges`.
- Create page with chips: `AppShell` hands the chips to `PageEditing.nextNewPageFilters`; once the new page's
  properties load, `PagePropertiesState.addTagsAndTypes` sets the tags, then adds each type (one step each).
- **Backend wiring** (branch better-search): `SearchState` uses `SearchQueries.activeToken` / `withoutToken`; the
  overlay parses with `SearchQueries.parse(text, QueryGrammar.Search)` and asks `PageSearchSource.search` once per
  query with `pageSearchRequest(contentTerms, chips)` (tags by name, ignoring case in the store; types by id;
  `listFiltered` with chips). `filteredPages` narrow the title hits; the content hits come from the store, and All
  drops title hits from them. `StorePageSearchSource` calls `HikiStore.searchPages(PageSearchRequest)`;
  `TreeTitleSearchSource` (previews, no store) has no content hits and no page passing a chip. Typed filter tokens
  that are not chips (`SearchQuery.filterTokens`) do not filter.
- Store: a page whose first candidate block does not confirm every word (words spread over blocks) is rechecked with
  all its candidate blocks in one query for all such pages (no cap); the snippet is the first block holding a word.
- Measured (`PageSearchTest`, 10k pages / 200k blocks, JVM, one run 2026-11-20): two words in different blocks of
  every page (`sync garden`, 10,000 hits) 388 ms; `#travel` (1,000 pages) with `sync` 108 ms; one word (`sync`,
  9,000 content hits, old call) 219 ms.
- Deviation: the squeeze's 90 ms uses the reference's fast-effects cubic (`SearchMetrics.FastEffectsEasing`) as a
  tween, since the Expressive motion scheme's effects spec is a spring without a duration.
