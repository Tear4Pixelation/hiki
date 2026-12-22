# Callouts and nested quotes

> Status: design 2026-11-26 (roadmap item "Callouts"), **approved the same day**: the container-prefix model (§2),
> no scan or escape of existing quotes (§6), fold state per viewer and not stored (§3), `-`/`+` on WARNING and
> CAUTION ignored and dropped on write (§1). Earlier user decisions: GitHub/Obsidian alert syntax, GitHub's five
> types, optional title, Obsidian folding for NOTE, TIP and IMPORTANT only, type changed through a menu on the icon,
> nesting now. Core built 2026-11-26 (parsing, structure, Markdown, editing, export, MCP); the Compose UI follows the
> HTML mockup. The app-facing seam is [callouts-api.md](callouts-api.md).

## 1. Format

A callout is a blockquote whose first line is an alert marker:

```markdown
> [!NOTE] Optional title
> Content, with **inline** Markdown.
>
> - a list
> - inside it
>
> ```kotlin
> val code = "too"
> ```
```

- **Types:** `NOTE`, `TIP`, `IMPORTANT`, `WARNING`, `CAUTION` (GitHub's five). Parsed case-insensitively (`[!note]`
  is a NOTE); Hiki always writes them uppercase.
- **Title:** the rest of the marker line after one space. Without a title the type's name shows ("Note", "Tip", …).
  A title holds inline Markdown. It is one line (§5.1).
- **Folding (Obsidian):** `[!NOTE]-` starts collapsed, `[!NOTE]+` starts expanded and foldable, `[!NOTE]` is not
  foldable. Only NOTE, TIP and IMPORTANT fold.
- **WARNING and CAUTION never fold** (decided here, **proposed**): a `-` or `+` after them is accepted when reading
  (so `> [!WARNING]- x` is still a warning with title "x", never a plain quote) but ignored: it shows expanded with
  no chevron. Hiki drops the marker whenever it writes the header: Markdown export, MCP reads, pasted or MCP-written
  Markdown, and changing the type. A block typed by hand keeps the character in its text until then; it is part of
  the hidden prefix, so nobody sees it. Reason: never turning a warning into a plain quote is safer than refusing
  the marker, and normalising on write keeps exported Markdown honest for GitHub (which shows neither marker).
- **Invalid markers fall back to a plain quote** whose first paragraph is the literal text: an unknown type
  (`[!SOMETHING]`, `[!]`), a missing `]`, text glued to the marker (`[!NOTE]Title`, `[!NOTE]-x`), a marker not on the
  quote's first line, or a marker outside a quote.
- GitHub ignores the title (it renders "Note" and puts the title text in the body); Obsidian shows it. Hiki follows
  Obsidian. Exported Markdown stays valid for both.

### 1.1 Other Obsidian callout types (approved 2026-11-27)

Obsidian's other alert words map to the nearest of the five types (icon, colour, fold rules, HTML/PDF export):

| Word (any case) | Type |
|---|---|
| `info`, `todo`, `abstract`, `summary`, `tldr` | NOTE |
| `success`, `check`, `done`, `example`, `hint` | TIP |
| `question`, `help`, `faq` | IMPORTANT |
| `attention` | WARNING |
| `danger`, `error`, `failure`, `fail`, `missing`, `bug` | CAUTION |

- **The written word stays in the file.** Whenever Hiki rewrites the header (fold toggle in the icon menu, canonical
  form on paste, MCP read or write, Markdown export) the word is kept, uppercased like the five (`[!info]-` →
  `[!INFO]-`). Only an explicit type change from the icon menu replaces it with the type's name (`[!TIP]`). Fold rules
  follow the mapped type: `[!bug]- x` is a CAUTION, so the `-` is dropped on write (`[!BUG] x`).
- **Without a title** the word shows, capitalised ("Info", "Bug"), as in Obsidian; the icon menu still shows the
  mapped type as selected. The five types show their label as before.
- **Export:** Markdown keeps the word (GitHub renders such a callout as a plain quote, Obsidian as the callout);
  HTML uses the mapped type's class (`callout-caution` for `bug`) and PDF its colour.
- **`quote` and `cite` stay plain quotes** (decided here): Obsidian draws them as a neutral quote, which is what a
  plain quote already is, so `> [!quote] x` reads as a quote whose first paragraph is the literal text, like any
  unknown word. Mapping them to NOTE would tint and label a quotation as a note.
- Core: `CalloutType.aliases`, `CalloutType.parse` (aliases included), `CalloutHeader.word`/`isAlias`/`label`, and
  `Callouts.headerText(…, word)` (a word that is not an alias of the type is never written).

## 2. Nesting model

Hiki's page is a flat ordered list of blocks; each block's kind is derived from its text (BlockSyntax). Callouts
must contain paragraphs, headings, lists, code, math and other callouts; a plain quote should do the same.

### 2.1 Options

**A. Container prefix in the text (recommended).** A block inside a quote carries `> ` once per level at the start of
its text, the way a list item carries its indentation: `> - item`, `> > [!TIP] Nested`, `> ```kotlin⏎code⏎```.
Only the block's *first* line carries the prefix (the rest of a multi-line block, such as code lines or soft breaks,
is stored bare, exactly like a soft break in today's quote `> a⏎b`). The callout itself is a **header block**
`> [!NOTE]- Title`; the blocks after it at the same or a deeper level are its body. The Markdown serializer adds
`> ` to every line and joins consecutive container blocks into one blockquote.

**B. Parent id (a tree).** Blocks get a `parentId`; a callout is a parent block, its body are children with their own
positions. **C. Depth field.** Blocks get a stored `quoteDepth` (and the callout header keeps its marker in the
text). **D. One block per callout** holding all of its Markdown, edited as text (today's multi-line quote, extended).

| | A: prefix in text | B: parent id | C: depth field | D: one block |
|---|---|---|---|---|
| Ops / format | **none**: texts only; existing `block.editText/create/move` | new field + `block.move(parent)`, cycle and orphan rules, OPS + minOps bump, storage migration | new field + op (or editText field), OPS + minOps bump, migration | none |
| Kind derived from text | yes (unchanged principle) | no (kind needs the parent) | no (depth outside the text) | yes |
| Old clients (before the UI) | see the raw text in a quote (`[!NOTE] Title`, `- item`); edits stay valid text | must update (minOps) | must update | fine |
| Concurrent edits today (per-block LWW + conflict copy) | wrapping/unwrapping edits each block's text, so a concurrent edit of the *same* block makes a conflict copy | wrap = one field write per block, merges with text edits | same as B | the whole callout is one block: any two edits conflict |
| RTC (rtc.md: CRDT inside a block) | inserting `> ` at offset 0 merges with concurrent typing; no special case | parent changes need their own CRDT/LWW register and tree-move rules (concurrent moves, cycles) | LWW register per block | one big CRDT text, no structure |
| Undo | ordinary text undo groups (wrap N blocks = N editTexts in one group) | new inverse branch, precondition "parent still ours" | new inverse branch | ordinary |
| Copy and paste | Markdown round-trip through the same serializer (§4) | serializer must walk the tree | like A | trivial |
| Export, MCP read/write | one serializer/parser shared by export, MCP and paste (§4) | tree walk in each | like A | already Markdown |
| Moving a callout | move its N blocks (as moving a list with its sub-items today) | one move | N moves | one move |
| Editing inside | every block editor feature works inside (lists, code, math, slash menu) | same | same | none of them (raw text) |
| Migration of existing quotes | none: `> text` is already a paragraph at level 1 | rewrite every multi-line quote | same | none |

**Recommendation: A.** It needs no protocol, storage or minOps change, keeps "the kind is the start of the text", gives
the editor every block feature inside containers, and merges cleanly under the planned RTC CRDT. Its costs are
acceptable and mostly shared with lists: N text edits to wrap or move a container (one undo group), and a concurrent
edit of a block that is being wrapped makes a conflict copy until RTC lands (rare: wrapping is a deliberate action).

### 2.2 Structure rules (A)

- **Container depth** of a block = how many `> ` its text starts with (at most 8; further `> ` are text). Exactly
  `>` + space; a block `>` alone is a paragraph (as today). Depth 0 = not in a container.
- **Inner text** = the text after the container prefix; its kind is parsed as usual (heading, list item, code, math,
  divider, paragraph, …). An inner paragraph keeps reporting `BlockKind.Quote` (compatibility: `> text` was a quote
  and still is one). **Tables and database blocks exist only at depth 0** (**proposed**, v1): inside a container their
  text is a paragraph, because the table editor and the database block rewrite the whole text.
- **Callout header:** a block whose inner text (at depth d ≥ 1) starts with a valid marker. Its kind is `Quote`; its
  `BlockSyntax.callout` is set, and its prefix runs to the end of the marker and the one space, so the content is the
  title.
- **Containers** follow from the sequence (`Containers.structure`), with a stack of open levels:
  1. a block at depth d closes every open container deeper than d;
  2. a callout header at depth d also closes the container open at level d, then opens a **callout** at level d;
  3. any missing levels up to d open as **plain quotes**.
  So consecutive blocks at depth ≥ 1 share containers, and a body block deeper than its header belongs to a nested
  quote inside the callout.
- **Consequences (accepted, documented):** a plain quote directly after a callout at the same level is part of the
  callout's body; two plain quotes directly after each other are one quote with two paragraphs. To separate them,
  put any block at a lower depth between them (an empty paragraph does it; Enter on an empty quote line makes one).
- **Folding** hides the body of a collapsed callout (every block whose containers include it, except its header).

## 3. Editor behaviour (sketch for the UI)

| Key | Behaviour |
|---|---|
| Typing `> ` at a block's start | wraps it in a quote (existing prefix behaviour); `> [!` offers the five types (**proposed**, slash-like menu) |
| `/callout`, `/note`, `/tip`, … | new callout header `> [!NOTE]` with an empty body line below, caret in the body |
| Enter in a body block | split; the new block keeps the container prefix (and list continuation) |
| Enter at the end of the header | new first body line `> ` (expands a collapsed callout first) |
| Enter in an empty container paragraph (`> `) | leaves one level (`> > ` → `> `, `> ` → empty paragraph), like Enter in an empty list item |
| Enter in an empty list item inside | ends the list as today, but keeps the container (`> - ` → `> `) |
| Shift+Enter | soft break in body blocks; in the header it acts as Enter (titles are one line) |
| Backspace at the content start of a container's first block (or the first body block after a header) | leaves one level |
| Backspace at the content start of any other block inside | merges with the block above, as outside containers (built: `BlockEditing.mergeWithPrevious`) |
| Backspace at the start of a title | turns the callout into a plain quote whose first paragraph is the title |
| Tab / Shift+Tab on list items inside | indent/outdent within the container (the container prefix stays first) |
| Shift+Tab on a non-list block or a level-0 item inside | leaves one level (**proposed**) |
| Outdent / Indent on the compact formatting bar | Shift+Tab / Tab as buttons, below 600 dp of width on every platform, narrow desktop windows included (intentional, approved 2026-11-27; ui-formatting-bar.md) |
| Turn into (block menu) | keeps the container; "Quote" adds a level; "Text" on a quote leaves one level |
| Chevron | folds/unfolds for this viewer only (not stored, **proposed**); the icon menu has "Starts collapsed" which writes `-`/`+` |
| Icon menu | the five types; picking WARNING/CAUTION drops the fold marker; picking a type replaces an Obsidian alias word (§1.1) |
| Select across | multi-block selections copy as Markdown (§4), so containers survive paste |

Visuals (from the mockup): plain quote = bar per level; callout = tinted box with icon + title row, body indented;
nested containers nest the decorations.

Corners are concentric (approved 2026-11-27): the outermost callout has 20 dp corners, a callout inside it 8 dp,
deeper ones 4 dp. A code block (header and code segment) or math block inside a callout follows the same steps: 8 dp
outer corners inside a top-level callout, 4 dp deeper (its 4 dp segment seam never exceeds the outer corner). Outside
callouts, including inside plain quotes (no box), code blocks keep 20 dp and math blocks 8 dp
(`nestedBlockCorner`, CodeBlockFrame.kt).

## 4. Markdown serialisation (export, MCP read, copy)

`MarkdownBlocks.join(texts)`:

- Each block's inner text is written with its container prefix on **every** line (`> ` per level; an empty line in a
  container is written `>`).
- Separator: between two blocks, a blank line carrying the prefix of the levels they share (`>` inside one container,
  empty at the top). Two list items in the same container stay one line apart (tight list).
- A callout header at level d shares only the levels above d with the block before it, so a callout right after
  another container starts a new blockquote.
- Callout headers are written canonically: uppercase type, the fold marker only for foldable types, one space before
  the title.
- An empty block at depth 0 is skipped but still closes containers.

`MarkdownBlocks.split(markdown)` (paste, MCP writes, imports) is the inverse: today's paste rules, plus a blockquote
(lines starting with `>`, up to 3 spaces before it, and lazy continuation lines of a paragraph) is cut out, one `>`
and one space are removed from each line, the inner Markdown is split recursively, and every resulting block gets
`> ` in front. If the quote's first inner line is a valid marker, it becomes the header block. Round trip:
`split(join(blocks)) == blocks` for canonical blocks (tests in `MarkdownBlocksTest`).

## 5. Details and limits

1. **Titles are one line.** A header block holding a line break (only possible by hand) serializes the rest as the
   first body paragraph; reading it back gives two blocks.
2. **A continuation line starting with `>`** inside a container paragraph (`> a⏎> b` typed with Shift+Enter) reads
   back as a deeper quote. Rare; not escaped (**proposed**).
3. **List numbering** runs per container: an item at another depth ends the run.
4. **Search** indexes the inner text and the title; the marker is not searched.
5. **Conflict copies** of a container block keep its text verbatim behind the `⚠ Conflict copy:` label
   (operations.md 6.5), so the copy is a top-level paragraph showing the raw `> …`; nothing is lost. (Unchanged
   code: the fenced special case looks at the raw text start, which is `> `.)

## 6. Migration

None in the data. Every stored text keeps its bytes; only its reading changes:

- `> text` (and multi-line `> a⏎b`): unchanged, a quote paragraph.
- Consecutive quote blocks now draw and export as **one** blockquote with several paragraphs (`> a⏎>⏎> b`) instead
  of separate ones (`> a⏎⏎> b`).
- Quote blocks whose text after `> ` starts with block syntax change meaning, to what Markdown (and GitHub) already
  meant: `> - x` a list item, `> # x` a heading, `> > x` a nested quote, `> ```` code, `> [!NOTE]` a callout.
  **User decision:** accept this (recommended; such texts were Markdown already and exported as such), or run a
  one-off scan on production and escape them (`> \- x`) to keep today's look.
- Old clients (before they update) render the raw text inside a quote and edit it as text; nothing breaks, so no
  minOps bump is needed. No OPS_VERSION bump: no operation or stored field changes.

## 7. Export (export.md)

- **Markdown:** `MarkdownBlocks.join` (§4).
- **HTML:** a plain quote is `<blockquote>` around its children; a callout is
  `<div class="callout callout-note">` with a title row (`<div class="callout-title">`, the type's name or the
  title) and the children. A foldable callout uses `<details class="callout …" [open]><summary>…</summary>`, so it
  folds in a browser too, and starts as its marker says.
- **PDF:** a plain quote draws a bar left of its children per level (continued across sheets); a callout draws its
  bar in the type's colour, the type's name or the title in SemiBold in that colour, then its children indented. No
  tinted box: the layout runs in one pass and cannot know the box's height before drawing its text. Collapsed
  callouts print expanded. Headings inside containers are not in the PDF outline.
- Colours per type follow GitHub's (NOTE blue, TIP green, IMPORTANT purple, WARNING amber, CAUTION red) until the
  mockup's M3 tones are approved.
