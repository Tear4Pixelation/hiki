# Callouts: the app-facing seam

> Companion of [callouts.md](callouts.md). Everything here lives in `core` (commonMain), is pure, and works on block
> texts, so every edit maps onto `block.editText` / `block.create` / `block.delete` like the rest of `BlockEditing`.

## Parsing (`io.hiki.core.markdown`)

```kotlin
enum class CalloutType { Note, Tip, Important, Warning, Caution
    val markerName: String   // "NOTE", …
    val label: String        // "Note", … (the title when none is written)
    val foldable: Boolean    // Note, Tip, Important
}

enum class CalloutFold { None, Expanded, Collapsed }   // "", "+", "-"

data class CalloutHeader(
    val type: CalloutType,
    val fold: CalloutFold,    // always None for Warning/Caution
    val markerStart: Int,     // offset of "[!" in the block text
    val markerEnd: Int,       // after "]" and the fold character
    val titleStart: Int,      // = BlockSyntax.prefixEnd; titleStart == text length: no title
) { fun displayTitle(text); fun title(text); val startsCollapsed }

// New BlockSyntax fields (defaults keep every existing caller working):
BlockSyntax.containerDepth: Int          // number of "> " at the start (max MAX_CONTAINER_DEPTH = 8)
BlockSyntax.containerPrefixLength: Int   // 2 * containerDepth
BlockSyntax.callout: CalloutHeader?      // set on a callout header block (kind Quote); isCalloutHeader
BlockSyntax.innerKind: BlockKind         // the kind without the container: Paragraph for "> text"
BlockSyntax.indentationSpaces: Int       // a list item's leading spaces without the container prefix
// kind stays as before for compatibility: Quote for a paragraph inside a container (and for a header).
// prefixEnd includes the container prefix; indentationLength is the offset of a list marker (container + spaces).
// BlockSyntax.containerDepthOf(text), CONTAINER_MARKER = "> ".
```

The Compose UI (app `editor/ContainerFrame.kt`, `CalloutStyle.kt`, the callout region of `PageEditorState`) renders
blocks by `innerKind` inside per-block frame slices: a bar per quote level, a tonal box per callout level (harmonised
GitHub hues, Caution on `error`), the type icon (type menu) and the fold chevron; folds are per viewer, not stored.

`Callouts`:

- `header(text): CalloutHeader?` — the same as `BlockSyntax.of(text).callout`.
- `headerText(depth, type, fold, title)` — a canonical header block text (`> [!NOTE]- Title`).
- `withType(text, type)`, `withFold(text, fold)` — rewritten header text (fold dropped for Warning/Caution; a
  non-foldable type ignores `withFold`). Null if `text` is not a header.
- `canonical(text)` — the header with uppercase type and normalised fold; other texts unchanged.

## Structure (`Containers`)

```kotlin
data class Container(
    val level: Int,            // 1 = outermost
    val start: Int,            // index of its first block (the header for a callout)
    val end: Int,              // exclusive
    val callout: CalloutHeader?,
) { val isCallout: Boolean }

Containers.structure(texts: List<String>): List<List<Container>>   // per block: its containers, outermost first
Containers.structureOf(syntaxes: List<BlockSyntax>)                 // same, from parsed syntaxes
Containers.all(structure): List<Container>                          // every container once, outer before inner
Containers.hidden(structure, isCollapsed: (Container) -> Boolean): BooleanArray
Containers.defaultCollapsed(container): Boolean                     // the marker's "-"
Containers.prefix(depth): String                                    // "> " * depth
```

The UI keys fold state by the header block's id (`blocks[container.start].id`), starting from
`defaultCollapsed`. Drawing: for each block, its `structure[index]` says which bars/boxes enclose it, and whether it
is a container's first (`start == index`) or last (`end - 1 == index`) block for rounded corners.

## Editing (`io.hiki.core.editing`)

Container-aware (no new calls needed): `BlockEditing.split` / `enter` (keeps the prefix, empty `> ` leaves a level,
an empty list item inside ends the list into `> `), `exitCodeBlock` (the new paragraph stays in the container),
`mergeWithPrevious` (Backspace: a header becomes `> title`, a container's first block leaves one level, otherwise an
ordinary merge), `indent` (Tab/Shift+Tab inside containers; lists never nest across containers),
`toggleCheckbox`, `BlockFormatting.withKind` ("Turn into" keeps the container, Quote adds a level, Text on a quote
leaves one; Text on a header drops the marker), `copyRange` (multi-block copies are serialized Markdown),
`pastedBlocks` / `insertText` (blockquotes and callouts in pasted Markdown become container blocks).

`ContainerEditing`:

- `leave(blocks, index, caret?)` — one level out for that block (Backspace at content start, Shift+Tab on a
  non-list block, Enter on an empty `> `).
- `wrap(blocks, indices, callout: CalloutType?, newBlockId)` — adds one level to each block; with a type, also
  inserts a header block above (`> [!NOTE]`), caret on its title.
- `unwrap(blocks, containerStart)` — removes the container: one level less on its blocks; a header becomes a
  paragraph of its title (removed when the title is empty).
- `setCalloutType(blocks, index, type)`, `setCalloutFold(blocks, index, fold)` — the icon menu.
- `insertCallout(blocks, afterIndex, type, newHeaderId, newBodyId)` — `/callout` and friends: header plus empty body
  line, caret in the body.

## Markdown (`MarkdownBlocks`)

- `split(markdown): List<String>` — block texts (paste, MCP writes, import). `BlockEditing.pastedBlocks` delegates here.
- `join(texts, tightLists = true, skipBlank = true, lineBefore: ((Int) -> String?)? = null): String` — Markdown for
  export, MCP reads (`lineBefore` writes the `<!-- block:… -->` markers inside the right quote level) and copy.

## Export

`DocNode.Container(callout: ExportCallout?, children)` replaces `DocNode.Quote`; HTML and PDF render it (callouts.md
§7). Internal to `core`.
