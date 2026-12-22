# Hiki: databases, computed properties and the formula language (M7 backend)

> Status: design for the M7 backend, 2026-11-15. **Built (phase A, 2026-11-15): D3, D12 (pure part), D2, D1, D8; phase B: D4 (with G17 and D7.2), D6, D7, D10, D12 after sync races; phase C: D9 (with G23 and G26), D11 and the `Tag` value type (G21); D5**, each
> with an "As built" subsection that wins over the design text above it; the rest is not built. The user's decisions are in VISION.md §4
> ("Databases UI prototype decisions", "Computation, reuse and embedding", "Syntax: Kotlin-like method chains") and
> §3 ("Querying by type") and are not repeated as questions. Everything decided here without the user is marked
> **proposed** and collected, numbered, in "Proposed (decide with the user)" at the end. End-to-end holes between the
> approved mockups and this backend are listed in "Gaps" (not buried in the sections).
>
> The item IDs **D1–D12** are shared with the UI specs (ui-databases.md, ui-types.md, ui-properties.md,
> ui-code-field.md), which reference them. Reference HTML: `mockups/databases.html`, `mockups/types.html`,
> `mockups/hiki-lang.js` (reference grammar, checker, evaluator, completion), `mockups/code-field.js`.

It follows [operations.md](operations.md) (every change is an operation; one pure `applyOperation`; inverses with
undo preconditions; server order; rebase by unwind and re-apply; snapshots) and [properties.md](properties.md) (the
type/property/value model, paths, share keys, completeness, query by type, bulk changes with marks). New code goes
into new packages: `io.hiki.core.lang` (D3), `io.hiki.core.databases` (D1, D2, D6–D8, D10–D12),
`io.hiki.core.query` (the pure part of D4, D5), `io.hiki.storage.databases` (the engine, its SQL, the store reads).

## 0. Overview

| Item | What | Where | New wire kinds / tables |
|---|---|---|---|
| D1 ✓ | Database block + view configuration | core `databases`, block text | `database.set`; `local_block_state` (client only) |
| D2 ✓ | Query model: the language AST, the builder subset, stored code | core `databases` | none |
| D3 ✓ | Language core (tokenizer, parser, checker, evaluator, completion) | core `lang` | none |
| D4 ✓ | Query engine + in-memory type-instance index, reactive results | core `query` + storage `databases` | none |
| D5 ✓ | Computed properties on types | core `properties`/`query` | `ValueType.Computed`, `property.setFormula`, `property.releaseValues`; `type_properties.formula` |
| D6 ✓ | Aggregations (footer presets, split, custom, group footers/headers) | core `databases` | none (config fields of D1) |
| D7 ✓ | Edits through a database (cells, board drag, + New, "doesn't match") | core planners | none (existing kinds) |
| D8 ✓ | Property catalogue of a view | core `databases` | none |
| D9 ✓ | Embedded references in block text (property chips, inline formulas) | core `markdown` + engine | none (link targets) |
| D10 ✓ | Undo grouping | core `UndoManager` + app | `UndoGrouping.Editing` (local) |
| D11 ✓ | Saved views | core + storage + server | `savedView.create/set/delete/restore`; table `saved_views` |
| D12 ✓ | Formulas across schema changes (plain text; renames rewrite it, G20) | core `lang`/`databases` | none (stored-code format) |

`CoreProtocol.OPS_VERSION` 8 for all new kinds (one bump for M7 if they ship together; otherwise one per batch, as
in M6). Client migration 9, server schema 7, frozen as `SharedSchema.databasesM7` (§13). **As built (phase A):**
`OPS_VERSION` 8 = `database.set`; client migration 9 = `local_block_state` only; no server schema change. Later
batches bump again: `OPS_VERSION` 9, client migration 10 and server schema 7 went to properties.md §1.9's late writes;
D9's `formula.rewrite` (G23) is `OPS_VERSION` 10 (no migration); D11 and the `Tag` value type are `OPS_VERSION` 11, client migration 11, server schema 8 (D11.6).

---

## D1. The database block and its view configuration

### D1.1 A database block is a block whose text is a fenced config

Block kinds are read from the start of the text and nothing else is stored (editor.md §1). A database block keeps
that rule: its text is a fenced block with the info string `hiki-database` and a canonical JSON body:

````
```hiki-database
{"v":1,"height":{"mode":"fit"},"views":{"…":{…}}}
```
````

- **Proposed** (1): config inside the block text, not a separate row kind. Reasons: VISION says "the view's
  configuration is stored in the database block and syncs like any content"; snapshots, rebase, trash (a block of a
  trashed page is trashed), `page.copyBlocks` (type duplication, later templates) and copy/paste work unchanged; an
  old client parses it as a code block with language `hiki-database` and shows the JSON instead of losing it.
- `BlockSyntax` recognises the info string and yields a new `BlockKind.Database`; the editor treats the block as
  atomic (no caret inside, Backspace before it selects it, no merge into or out of it, no "Turn into"), like the
  existing divider/code-block special cases.
- **Canonical JSON** (`DatabaseConfigCodec`): maps sorted by key, no insignificant whitespace, fixed field order,
  defaults omitted. Equal configs give equal text, so preconditions compare text and no-op writes write nothing.
- Content search (`PageSearch`) skips database blocks' JSON; it searches their view names only (**proposed** (2)).
- The conflict copy of operations.md §6.5 used to prefix `⚠ Conflict copy: ` to the overwritten text, which broke
  any fence. **Done** (G15): `conflictCopyChanges` gives a fenced block (code or database) a `⚠ Conflict copy:` label
  paragraph followed by the overwritten text verbatim as its own block, so the copy is still a valid code or database
  block. Still **proposed** (3) for M7: rename the copied database block's local views `… (conflict copy)`.

### D1.2 The model

```kotlin
@Serializable
data class DatabaseConfig(
    val version: Int = 1,
    val height: BlockHeight = BlockHeight.Fit,
    /** Keyed for per-field last-writer-wins; order by position, then id. Removed views stay as tombstones. */
    val views: Map<ViewSlotId, ViewSlot> = emptyMap(),
)

@Serializable sealed interface BlockHeight {
    @SerialName("fit") data object Fit : BlockHeight                // up to half the screen, then scroll (default)
    @SerialName("fixed") data class Fixed(val px: Int) : BlockHeight // the drag handle; 120..4000
    @SerialName("all") data object All : BlockHeight                // never scroll
}

@Serializable sealed interface ViewSlot {
    val position: FractionalIndex
    val deleted: Boolean
    /** A view that lives in this block only. */
    @SerialName("local") data class Local(override val position: FractionalIndex, override val deleted: Boolean = false,
                                          val view: ViewConfig) : ViewSlot
    /** A reference to a saved view (D11), shown with `this` bound to this block's page. */
    @SerialName("saved") data class Saved(override val position: FractionalIndex, override val deleted: Boolean = false,
                                          val savedViewId: SavedViewId) : ViewSlot
}

@Serializable
data class ViewConfig(
    val name: String,                                   // 1..200 chars
    val kind: ViewKind,                                 // Table | Board (calendar/timeline later, VISION)
    val query: StoredCode,                              // D2: sources, conditions, sort, group as language code
    val columns: Map<FieldKey, ColumnConfig>,           // D8 FieldRef keys; Title is always first and implicit
    val rowMode: RowMode = RowMode.PerPage,             // PerPage | PerInstance (VISION: per-view toggle)
    val showIncomplete: Boolean = false,
    val footer: Boolean = false,
    val groupFooter: Boolean = false,
    val footerCells: Map<FieldKey, FooterCell> = emptyMap(),   // D6
    val groupHeader: GroupHeaderConfig = GroupHeaderConfig.Preview, // D6
)

@Serializable data class ColumnConfig(val position: FractionalIndex, val width: Int) // width 48..1200 dp
```

- The **active view is device-local** (**proposed** (4)): `local_block_state(block_id PK, active_slot TEXT)`, like
  `local_page_state` (properties.md B6): no operation, no sync, no undo. A device that never chose shows the first
  live slot. The mockup keeps `active` in its data but excludes it from undo except when a view is added or removed,
  which is the same behaviour; switching tabs on one device should not flip another device's tab or fill the outbox.
- **Board columns** come from the query's group key, which for a board must be a select field of a source type
  (VISION). A board whose query has no select group shows "Choose a property for the columns".
  **Proposed 2026-11-24** (ui-databases.md "View kinds, creating and editing views", "Model and backend changes
  needed"): columns move to a new `ViewConfig.board` (`ViewField.Board`, OPS 17) and the query group becomes the
  board's swimlanes; boards without `board` keep reading their columns from the group, normalised on first edit.
- Ids: `ViewSlotId` is a UUID scoped to the block (a pasted copy may reuse ids; they never meet across blocks).

### D1.3 Operations

One new kind, field-level last writer wins (like schema fields, properties.md §4.2):

| `kind` | Fields | Inverse | Precondition at undo time |
|---|---|---|---|
| `database.set` | `blockId, field: DatabaseField, value: JsonElement?` (null removes a map entry) | `database.set(old)` | the field still holds our value |

```kotlin
@Serializable sealed interface DatabaseField {
    data object Height : DatabaseField
    data class Slot(val slotId: ViewSlotId) : DatabaseField                       // whole slot: add, re-add
    data class SlotPosition(val slotId: ViewSlotId) : DatabaseField
    data class SlotDeleted(val slotId: ViewSlotId) : DatabaseField
    data class View(val slotId: ViewSlotId, val field: ViewField) : DatabaseField // a field of a Local view
}
@Serializable sealed interface ViewField {   // shared with saved views (D11)
    data object Name; data object Kind; data object Query; data object RowMode; data object ShowIncomplete
    data object Footer; data object GroupFooter; data object GroupHeader
    data class Column(val key: FieldKey)      // ColumnConfig or null (hidden)
    data class FooterCell(val key: FieldKey)  // FooterCell or null (none)
}
```

- **Apply**: parse the block's text as a config (a block whose text is not a database block, e.g. after a concurrent
  `block.editText`, takes the change as a **no-op, accepted**: proposed (5); the trash never rejects, and rejecting
  would cascade), validate the value against the field's schema, write the new canonical text. A confirmed
  `database.set` sets `textVersion`/`textDeviceId` like a text write, so a later `block.editText` built on an older
  text still gets a conflict copy.
- **Creating** a database block is an ordinary `block.create` with the initial text (`renderDatabaseBlock(config)`);
  deleting is `block.delete`. Undo of both is unchanged.
- **Why not `block.editText` of the whole JSON?** Two devices changing different settings of the same block offline
  (a width here, a filter there) must both survive; whole-text last-writer-wins plus a conflict copy would duplicate
  the block. Per-field keeps both and needs no copy (**proposed** (6)).

**Limits** (validation, `malformed`): config text ≤ 64 KiB (canonical); ≤ 32 slots per block (tombstones
included; a block with 32 can still revive); ≤ 200 columns and ≤ 200 footer cells per view; query and footer formulas
≤ 10,000 chars each (D12 form, refs included); names 1–200 chars, no control characters; widths and heights in
range; `FieldKey` well-formed (D8). The block text limit (100,000) is never reached under these limits.

### D1.4 API (core `io.hiki.core.databases`, store = `SqliteHikiStore`)

```kotlin
fun parseDatabaseBlock(text: String): DatabaseConfig?               // null: not a database block or unreadable
fun renderDatabaseBlock(config: DatabaseConfig): String
fun liveSlots(config: DatabaseConfig): List<Pair<ViewSlotId, ViewSlot>> // ordered, tombstones left out
fun newDatabaseBlock(blockId: BlockId, pageId: PageId, position: FractionalIndex,
                     sources: List<TypeId>, registry: TypeRegistry): Change.BlockCreate   // title + preview columns
fun planSetHeight(blockId: BlockId, height: BlockHeight): Change.DatabaseSet
fun planAddView(blockId: BlockId, config: DatabaseConfig, kind: ViewKind, basedOn: ViewSlotId?, registry, newSlotId): List<Change>
fun planDuplicateView(...); fun planRemoveSlot(blockId, slotId): Change.DatabaseSet   // SlotDeleted = true
fun planMoveSlot(blockId, slotId, position): Change.DatabaseSet
suspend fun SqliteHikiStore.activeSlot(blockId: BlockId): ViewSlotId?
suspend fun SqliteHikiStore.setActiveSlot(blockId: BlockId, slotId: ViewSlotId)        // local only
```

Changes made in the settings dialog go through `diffViewConfig` (D10).

### D1.5 Sync

Per field last writer wins by server order; no conflict copy for `database.set`. A view removed on one device while
another edits it: the edit lands on the tombstone (kept, revived by undo of the removal). Two devices adding views
add two slots. Two devices dragging the height: the later wins.

### D1.6 Tests

Codec round trip and canonical form (equal configs ⇒ equal text; golden JSON); `database.set` apply, validation,
no-op on a non-database block, inverse and precondition; per-field merges in both server orders
(`DatabaseRaceTest`: width vs filter, remove vs edit, two adds); conflict-copy text for database and code blocks;
`RandomChanges` and the convergence simulation generate database blocks and `database.set`; `BlockSyntax` recognises
the fence; `PageSearch` skips the JSON.

**Depends on:** D2 (`StoredCode` in the config), D8 (`FieldKey`), D6 (`FooterCell`), D11 (`ViewSlot.Saved`).

### D1.7 As built (2026-11-15)

**Done** (`DatabaseBlockTest`, golden JSON in `DatabaseGoldenJson`, `MigrationTest`, `RandomChanges` and the
convergence simulation generate database blocks and every `database.set` field; `OPS_VERSION` 8; client migration 9).
API in `io.hiki.core.databases` (+ `SqliteHikiStore`):

```kotlin
// model (as D1.2, with the D6 config types): DatabaseConfig, BlockHeight, ViewSlot, ViewSlotId, SavedViewId, ViewConfig,
// ViewKind, RowMode, ColumnConfig, FooterCell, AggregateKind, GroupHeaderConfig, StoredCode, DatabaseLimits
isDatabaseBlockText(text): Boolean;  parseDatabaseBlock(text): DatabaseConfig?;  renderDatabaseBlock(config): String
liveSlots(config): List<Pair<ViewSlotId, ViewSlot>>;  validateConfig(config): String?
BlockSyntax.isDatabase                                  // a code block with the `hiki-database` info string
Change.DatabaseSet(blockId, field: DatabaseField, value: JsonElement?)       // kind "database.set"
DatabaseField { Height; Slot(slotId); SlotPosition(slotId); SlotDeleted(slotId); View(slotId, field: ViewField) }
ViewField { Name; Kind; Query; RowMode; ShowIncomplete; Footer; GroupFooter; GroupHeader; Column(key); FooterCell(key) }
fieldValue(serializer, value): JsonElement;  fieldState(config, field): FieldState;  withField(config, field, value)
newView(sources, registry, kind, name); defaultViewName(kind, taken)
newDatabaseBlock(blockId, pageId, position, sources, registry, slotId = new): Change.BlockCreate   // `/database` (G1)
planSetHeight(blockId, height); planAddView(blockId, config, kind, basedOn, registry, newSlotId): List<Change>
planDuplicateView(blockId, config, slotId, newSlotId, savedView = null); planRemoveSlot(blockId, slotId); planMoveSlot(blockId, slotId, position)
diffViewConfig(blockId, slotId, opened, edited): List<Change.DatabaseSet>     // D10's diff, built here for the dialog
planFormulaRewrites(blocks: List<DatabaseBlockSource>, before: TypeRegistry, renames): FormulaRewritePlan(changes, skipped)
SqliteHikiStore.activeSlot(blockId): ViewSlotId?;  setActiveSlot(blockId, slotId)        // local_block_state
SqliteHikiStore.loadDatabaseBlocks(): List<DatabaseBlockSource(blockId, text, hostTypes)>  // input of planFormulaRewrites
TextSearch.searchableBlockText(databaseText) = the live local views' names, " · "-joined   // proposed 2
```

- Wire: `{"kind":"database.set","blockId":…,"field":{"type":"view","slotId":…,"field":{"type":"column","key":"tags"}},
  "value":{"position":"a0","width":140}}`. Config text: `` ```hiki-database\n{…}\n``` `` with keys sorted, defaults
  left out (`{"views":{"<slot>":{"position":"a0","type":"local","view":{"name":"Table"}}}}`).
- **Apply**: the field and value are validated on their own first (`malformed`, the same on every replica: names,
  widths, heights, keys, code size, enum values, a value where one is needed); then a block that isn't a readable
  database block, a field of a missing slot, or a view field of a saved slot is an accepted **no-op**; then the slot
  count (≤ 32) and text size (≤ 64 KiB) of the result. A write that leaves the text as it was writes nothing.
- **Null** removes a map entry: a column, a footer cell, or a **whole slot**. The planners never remove a slot (removing a
  view is `SlotDeleted = true`, a tombstone); `Slot = null` is the **inverse of adding a view**, so apply followed by
  its inverse is the identity (operations.md §9) (**proposed** 52; D1.3 first said "tombstones only").
- **Inverse** `database.set(field, value before)`; precondition `UndoPrecondition.DatabaseFieldIs(blockId, field,
  ours)` → `ConflictAspect.View` (new; D10); the already-in-place mirror sets our value back. A confirmed set records
  `textVersion`/`textDeviceId`, so a stale `block.editText` still gets a (fence-safe, G15) conflict copy.
- **Strict parsing** (**proposed** 51): unknown fields or another `version` make a config unreadable, so an older client
  never rewrites (and so drops) what a newer one added; it shows the block as "Update Hiki" (UI) and its sets are no-ops.
- **The editor** (atomic block, no caret inside, Backspace selects it, no "Turn into") is UI work: core gives
  `BlockSyntax.isDatabase` but no new `BlockKind` (adding an enum entry would break the app's exhaustive `when`s while the
  UI agent works in parallel; **proposed** 53: the UI treats `isDatabase` code blocks specially, or adds the kind itself).
- Rename view: `diffViewConfig` or `database.set(View(slot, Name))`. "View names are searchable": content search
  returns them; saved views' names (D11) are not in block text and need D11's search indexing (G2).
- Not built: the conflict copy renaming its views "… (conflict copy)" (proposed 3, still open).
- Verified 2026-11-15: core 486 tests on JVM and 486 on wasmJs, storage 49, server 74; `:server:convergenceSimulation`
  5,000 seeds green (16,520 database blocks and 8,604 `database.set`s committed across devices, 11,367 conflict
  copies, 27,219 snapshot loads).

---

## D2. The query model

### D2.1 One source of truth: the code

VISION: "The filter builder and a text form are two views of the same query." The stored query is **code in the
formula language** (`ViewConfig.query: StoredCode`, D12). The builder is a **projection**: `BuilderQuery.fromAst`
reads the checked AST into the builder's model when it can; when it can't, the query is **text-only** and the builder
says so (as in the mockup). Builder edits print new code with `BuilderQuery.toCode`. There is no second stored form
that could drift.

The query's shape (the mockup's text form, VISION's syntax):

```
pages(Assessment)
  .where("school" in it.tags() && this.subjectTag in it.tags())
  .sort(desc(it.grade), it.title())
  .group(it.kind)
  .where(it.count() > 2)
  .sort(desc(it.avg(grade)))
```

`pages(T, U)` gives the **items** of the source types (D4: pages implementing a type and embedded instances, at any
depth); then, each optional: **row** `.where`s (several mean `&&`), one **row sort**, `.group`, then any number of
**group filters** (`.where`, meaning `&&`) and at most one **group sort**, in any order (decided by the user
2026-11-25, proposal 7 revised, 103). **After `.group(…)` everything is about the groups**: before it `.where` keeps
rows and `.sort` sorts them (grouping is stable, so they stay sorted within each group); after it `it` is the group in
every call, `.where(…)` keeps groups (like SQL's HAVING, D3.2 "Group filters") and `.sort(…)` orders them (D3.2 "Group
sorts"). A group filter and the group sort are both about groups, so their order doesn't matter: `.sort(…).where(…)`
and `.where(…).sort(…)` show the same. Any other call after `.group` (`.count()`, a second `.group`) is an error. A
query must have the result type "items" (the checker's `expect = Items`). Anything else that type-checks (`val`, `||`,
`!`, `if`, formulas, computed comparisons, a group filter) is a valid **text-only** query: the engine evaluates it like
any other.

Until OPS 19 the shape was `.where`, `.group`, `.sort` and that trailing sort sorted the rows within groups (and a
`.where` written after the group filtered rows). OPS 20 rewrites every stored query of that meaning on the server
(D2.8).

### D2.2 The builder's model (the restricted subset)

```kotlin
data class BuilderQuery(
    val sources: List<TypeId>,                 // pages(…) arguments, ≥ 1
    val conditions: List<Condition>,           // all must match (a conjunction)
    val group: GroupKey?,
    val sorts: List<SortKey>,
) {
    fun toCode(registry: TypeRegistry): StoredCode
    companion object { fun fromAst(checked: CheckedProgram): BuilderQuery? }   // null = text-only
}
data class Condition(val field: FieldRef, val op: ConditionOp, val operand: Operand)
enum class ConditionOp { Is, IsNot, Greater, Less, AtLeast, AtMost, Contains, Has, HasNot, IsEmpty, IsNotEmpty }
sealed interface Operand {
    data object None : Operand                                  // IsEmpty / IsNotEmpty
    data class Literal(val value: LangValue) : Operand          // text, number, date, choice (by id), checkbox
    data object Today : Operand                                 // today()
    data class ThisField(val field: FieldRef) : Operand         // "this page": this.subjectTag
}
data class SortKey(val field: FieldRef, val descending: Boolean)
sealed interface GroupKey { data class Field(val field: FieldRef); data object Tags; data class TagPage(val typeId: TypeId, val propertyId: PropertyId) }
```

**What the builder can represent** (`fromAst` accepts exactly these; anything else ⇒ text-only):

| Builder | Code |
|---|---|
| sources | `pages(A, B)` |
| `f is v`, `is not`, `>`, `<`, `≥`, `≤` | `it.f == v`, `!=`, `>`, `<`, `>=`, `<=` (v a literal, `today()`, `date("…")`, or `this.g`) |
| `f is empty` / `is not empty` | `it.f == null` / `it.f != null` |
| `f contains v` (text) | `v in it.f` |
| tags has / doesn't have | `"school" in it.tags()` / `"school" !in it.tags()` |
| several conditions | `&&` / `and` between them (one `.where` or several) |
| sort (rows) | `.sort(it.f, desc(it.g))` before `.group(…)` |
| group | `.group(it.f)`, `.group(it.tags())`, `.group(pages(Subject).byTag(it.subjectTag))` (G3) |
| group order (2026-11-25) | one key right after `.group(…)`: `it.key`, `it.count()`, `it.avg/sum/min/max(it.f)`, in `asc`/`desc` |
| field | `it.title()`, `it.tags()`, `it.name`, the bare shorthand `name`, `it.Type.name` (ambiguous names) |

The ops offered per field kind are the mockup's `OPS` table (text, title, number, select, date, tags). A **comment**
in the code makes the query text-only (**proposed** (8)): a builder edit reprints the code and would silently drop
it ("nothing is silently lost").

`fromAst(toCode(q)) == q` for every builder query (property test); `toCode` prints the language's own spellings from
the syntax tables (D3), so a syntax change shows in the text form without touching D2.

### D2.3 "This page"

`this` in a database query is the page holding the block (for a saved view: each block's page, D11). `this.f`
resolves by property id (D12). Type checking in the settings dialog uses the host page's active types
(`Page(types)`); on a host that lacks the property, `this.f` evaluates to empty and a condition comparing with an
empty operand **matches nothing** (the mockup's rule), and the result reports it (`ViewResult.unboundThis`, D4) so the
UI shows "this page has no subjectTag". A page with several types having `f` writes `this.Subject.f` (the same
qualification as `it.Type.f`, **proposed** (9)).

### D2.4 Items and rows: what a condition is evaluated on

**Proposed** (10), deviating from the mockup: conditions are evaluated **per item** (a page implementing a source
type, or one embedded instance), the whole conjunction on the same item. Per-instance mode shows the page row plus its
matching instance rows; **per-page mode shows a page when at least one of its items matches**, and its cells show the
values of its matching items. The mockup evaluates each filter separately across a page's values ("passes if any
instance passes"), so `due > today && owner == "Mara"` could match through two different instances; item-based is
what a reader of the code expects (Gaps G6).

On an **instance item**, `it.title()` and `it.tags()` are its page's (**proposed** (11)); its own properties are its
type's. Completeness: an item counts when it is complete for its type (properties.md §1.6 and proposal 7 there); a
page incomplete for another type still shows (the mockup hides a page incomplete for any type: Gaps G6).
"Show incomplete" adds incomplete items, flagged.

### D2.5 Serialization

Stored as `StoredCode` (D12) inside `ViewConfig.query`. The builder model is never stored. Versioning: `StoredCode.v`
(the language version, D3.8).

### D2.6 Tests

`fromAst` truth table (each representable form, each rejected form, comments, `||`, `val`); round trip property test
over random builder queries; printing with a changed syntax table; `this` on hosts with/without the property.

**Depends on:** D3 (AST, checker), D12 (stored form), D8 (`FieldRef`).

### D2.7 As built (2026-11-15)

**Done** in `io.hiki.core.databases` (`BuilderQueryTest`, JVM and wasmJs):

```kotlin
data class BuilderQuery(sources: List<TypeId>, conditions: List<Condition> = [], group: GroupKey? = null, sorts: List<SortKey> = []) {
    fun toCode(registry, thisTypes: Set<TypeId> = emptySet(), syntax = HIKI_SYNTAX): String?   // null: a value can't be written
    companion object { fun fromAst(checked: CheckedProgram, registry: TypeRegistry): BuilderQuery? }  // null = text-only
}
Condition(field: FieldRef, op: ConditionOp, operand: Operand = Operand.None)
Operand { None; Literal(LangValue); Today; ThisField(FieldRef) }      // a select literal is LangValue.Choice(choiceId, label)
GroupKey { Field(FieldRef); Tags; MatchingPage(typeId, propertyId, fallback: String? = null) }   // G3 decided; `byTag` dropped
SortKey(field, descending = false)
operatorsFor(field, registry): List<ConditionOp>    // the mockup's OPS per kind; first = default
fieldKind(field, registry): FieldKind               // Title, Tags, Text, Number, Select, Date, Checkbox, List, Other
```

- Printed one call per line, conditions joined by `&&` in one `.where(…)`; ambiguous names qualified (`it.Book.due`,
  `this.Subject.f`); a select literal prints the choice's **current** label (a relabel since the builder read it is
  harmless). `MatchingPage` prints `.group(pages(Subject).filter(s -> s.subjectTag in it.tags()) ?: "No subject")`
  (the element named by the type's initial).
- `fromAst` also accepts `filter` for `where`, several `.where`s, `and`, flipped comparisons (`2 > it.grade`), negative
  number literals, the bare shorthand and bare type qualifiers. Text-only: `||`, `!`, `val`, comments, `if`,
  arithmetic, lambdas in `where`, wrong order, nested queries in conditions, `children(…)`, a block.
- `FieldRef.Property` with a `holder` (D8's "only “review”") can't be written in the language: such a condition makes
  `toCode` return null; the builder offers holder fields as columns only (**proposed** 48).
- **"This page" on a host without the property** (D2.3, G19): in a `FormulaPlace.Query`, `this.f` that the host lacks
  resolves by name among all types; it reads as empty, so nothing matches; `CheckedProgram.unboundThis` lists the
  names and `analyze` adds a **warning** "This page has no “subjectTag”, so nothing matches here" (no error, so a saved
  view stays valid on every page). Outside queries it stays an error (**proposed** 49).
- **Row sort and group sort** (decided 2026-11-25, built on `feature/group-sort`): `BuilderQuery(…, sorts, groupOrder:
  GroupOrder? = null)`; `GroupOrder(by: GroupOrderBy, descending)`, `GroupOrderBy { Key; Count; Total(GroupTotal, field) }`,
  `GroupTotal { Average, Sum, Min, Max }`. `toCode` prints `pages`, `.where`, the row `.sort`, `.group`, the group
  `.sort` (only with a group; null = the default order, not printed); `fromAst` reads that order, a group sort with one
  key `it.key`, `it.count()` or a total of a row field (`it.avg(it.grade)`, the row one scope in), in `asc`/`desc`;
  anything else after a group (two keys, arithmetic) is text-only. The round-trip property test generates group orders.
- `Tag` value type (G3 decided): **built** (G21, properties.md §1.10). The builder offers
  `matchingPageOptions(registry): List<MatchingPageOption(typeId, propertyId, typeName, propertyName)>` (`.groupKey(fallback)`)
  under "Group by ▸ Matching page"; `isTagField(field, registry)` marks Tag fields (text operators, tag values);
  `fromAst` still reads `MatchingPage` back from a Text property's query.

### D2.8 OPS 20: stored row sorts and row wheres after a group (built 2026-11-25, `feature/group-sort`, `feature/after-group-is-groups`)

Every stored query (database block views, tombstoned ones too, and saved views, deleted ones too) of the shape
`….group(k).sort(s)` meant "rows sorted within groups" until OPS 19, and `….group(k).where(c)` (text-only) meant "rows
filtered". The **server** rewrites them to `….sort(s).group(k)` / `….where(c).group(k)`, which show the same rows in
the same order and groups (groups were always made from the chain's final rows), exactly like the OPS 18 board
conversion (ui-databases.md "Migration (production)"):

- **Core, pure**: `rewriteOldGroupSorts(text): String?` (`io.hiki.core.lang`, syntactic: parser only, no registry, so
  every device and the server decide the same) and `planGroupSortRewrites(blocks, savedViews): List<Change>`
  (`database.set` / `savedView.set` of `View(Query)`), `holdsOldGroupSortView(blockText)`, `isOldGroupSortConfig(config)`.
- **Which calls are old**: a `.sort(…)` or `.where(…)` / `.filter(…)` written directly on a `.group(…)` whose keys or
  condition read the **row** (`it.grade`, a bare `grade`, `it.title()`, `"x" in it.tags()`, `it.Book.due`, a named
  `a -> a.grade`) and never the **group** (`it.key`, `it.count()`, `it.avg(…)`). Such a call is a type error in the new
  meaning (2026-11-25: after the group everything is about groups), so it can only mean rows. It moves one call to the
  left per step: `.group(k).where(c).sort(s)` becomes `.where(c).group(k).sort(s)`, then `.where(c).sort(s).group(k)`,
  keeping the order written. A real group sort or group filter is never rewritten: the rewrite is idempotent and safe
  after every push, also once OPS 20 clients write group calls.
- **Left alone** (noted, not rewritten): mixed keys (`it.count(), it.grade`: an error either way), keys or conditions
  that read neither (`.sort(1)`, `.where(true)`, `.where(this.f == 1)`: the same rows either way), a row call behind a
  group call (`.group(k).sort(it.count()).where(it.grade > 1)`: an error before OPS 20 too), a receiver in brackets (`(pages(T)).group(k).sort(s)`), text that doesn't parse. A comment in
  front of either call moves with it. A row property literally named `key` (`.group(k).sort(it.key)`) is read as the
  group's key: the one ambiguity; the old meaning would sort rows by that property.
- **Server**: `ServerGroupSortRewrites` (a sibling of `ServerBoardAdoptions`): planned over every database block and
  saved view and committed as server operations by the writer, **before** the board conversion (which checks queries in
  the new meaning; `adoptLegacyBoard(…, oldSorts = true)` also reads a legacy board's query as pre-20 for safety). It
  runs in `WriterRequest.AdoptBoards` at writer start, before any push (`awaitBoardAdoption()` returns both counts), and
  after any push that wrote such a query (an outbox written by an OPS 19 build and pushed after its update, pasted text).
- **Versions**: `OPS_VERSION` 20 (no new change kinds); the server's minimum client version (`ROW_FEED_OPS_VERSION`)
  20: an OPS 19 client would read a group sort as a row sort and write row sorts after the group again; it is told to
  update (426).
- **Not migrated**: computed properties, footers and inline formulas. A `.group(…)` there has no effect; anything after
  one is now about groups, and a group call works only at the end of a query, so `pages(T).group(k).count()` or a
  group filter in a formula is an error; none is known to exist. Two groups (`.group(a).group(b)`, the outer one won)
  are an error now too.
- **Tests**: `GroupSortTest` (core: language, views, group filters, rewrite, plan), `GroupSortMigrationSyncTest`
  (server: an OPS 19 workspace with a row sort and a row where after the group rewritten at start and pushed old
  shapes in the same commit, group sorts and group filters left alone, two devices converge, a restart rewrites
  nothing). `OPS_VERSION` stays 20 and the minimum client 20 (the group filter is unreleased with them).

---

## D3. The language core (Kotlin common code)

A port of `mockups/hiki-lang.js` (the reference grammar, checker, evaluator and completion) into `core`
(`io.hiki.core.lang`), compiled for JVM, wasmJs and native like the rest of core. The code field (ui-code-field.md)
is the only UI that talks to it, through `HikiLanguage`.

### D3.1 Syntax as data

```kotlin
enum class Keyword { Val, If, Else, And, Or, Not, In, NotIn, Null, It, This, True, False }
enum class Operator { Eq, Ne, Le, Ge, Lt, Gt, Plus, Minus, Times, Divide, Elvis, Assign, Dot, Comma, Open, Close, BlockOpen, BlockClose }
data class Syntax(
    val keywords: Map<Keyword, List<String>>,   // synonyms; the first is what completion and printing write
    val operators: Map<Operator, String>,
    val quote: Char, val lineComment: String,
    val functions: Map<String, FunctionInfo>, val methods: Map<String, FunctionInfo>,
)
val HIKI_SYNTAX = Syntax(
    keywords = mapOf(Keyword.Val to listOf("val", "let"), Keyword.And to listOf("&&", "and"),
                     Keyword.Or to listOf("||", "or"), Keyword.Not to listOf("!", "not"),
                     Keyword.Null to listOf("null", "empty"), Keyword.NotIn to listOf("!in"), …),
    operators = mapOf(Operator.Eq to "==", Operator.Elvis to "?:", Operator.Assign to "=", …),
    quote = '"', lineComment = "//", functions = …, methods = …)
```

Lexer, parser, checker messages, completion, `BuilderQuery.toCode` and the Functions reference all read the tables,
so trying another spelling is one edit (VISION, ui-code-field.md). Symbols are matched longest first; a symbol ending
in a letter (`!in`) never runs into a name (`!inside`), as in the mockup.

### D3.2 Semantics (the mockup's, made exact)

| Topic | Rule |
|---|---|
| Program | `val`/`let`/bare `x = …` lines, then one expression (the value). A `val` after the value, or a last line that is a `val`, is an error with the mockup's messages. Names can't be redefined, nor shadow predefined names (`rows`). |
| `if (c) a else b` | an expression; `else` required; both branches the same kind of value (empty fits any). |
| Blocks `{ … }` | anywhere an expression goes; value = last line; `val`s are local. |
| `it` | the element inside `where`, `sort`, `group`, `avg`/`sum`/`min`/`max`; outside, an error naming where it works. In every call **after `.group(…)`** (a group filter, the group sort) it is the group (below). |
| After `.group` | (decided 2026-11-25) Everything after `.group(…)` is about the groups: only group filters (`.where`/`.filter`) and one group sort, in any order, at the end of the query itself ("After .group(…) only .where(…) and .sort(…) work, on the groups; …"; a second sort: "Sort the groups once: …"; in a `val` or inside another call: "… only works at the end of the query itself"). `CheckedProgram.groupWheres`, `groupSorts`, `groupCalls`. |
| Group filters | (decided 2026-11-25, like SQL's HAVING) A `.where(…)` after `.group(…)` keeps the groups whose condition gives `true`, `it` being the group as in a group sort: `.group(it.status).where(it.count() > 2)`, `.group(it.assignee).where(it.avg(estimate) > 5)`, `.group(it.status).where(it.key != "Done")`. Several mean `&&`. A hidden group isn't shown at all: no group header, swimlane or column, and its rows aren't shown (a page in several groups, e.g. by tag, stays while one of them is shown). Footers and counts are of the shown groups' rows. "No value" and `?:` fallback groups are filtered like any other group. The condition runs over each group's **shown** rows (after "Show incomplete"), like the group sort (`Evaluator.keepGroups`; a failure hides every group). A group holding a page kept visible after an edit (D7.2) stays. Row properties: "A group has no “grade”. Did you mean it.avg(it.grade)?", else "… filter groups by it.key, it.count() or a total like it.avg(…)". The rows pass through a group filter unchanged; `QueryShape.conjuncts` holds only row conditions, `groupFiltered` says whether there are group filters, `groupCut` covers them. |
| Group sorts | (decided 2026-11-25) A `.sort(…)` after `.group(…)` (also after a group filter) sorts the groups. There `it` is a **group** (`LangType.Group(key, types)`), which behaves like the list of its rows: `it.key` its key (a list key's element, a page for page groups; compared in the default group order: a select by choice order, pages by title), `it.count()`, and totals over its rows `it.avg(it.estimate)`, `it.sum`, `it.min`, `it.max` (inside them `it` is the row: the nearest-unnamed-element rule). Named: `g -> g.count()`. A row property on a group is an error with a hint: "A group has no “estimate”. Did you mean it.avg(it.estimate)?" (a number: average; a date: min; else "sort groups by it.key, it.count() or a total like it.avg(…)"); bare names aren't shorthand there; `.where`/`.title()` on a group: "doesn’t work on a group". `asc`/`desc` as for rows; empties last; ties keep the default group order; "No value" and `?:` fallback groups stay last whatever the sort. The rows pass through a group sort unchanged. |
| Bare names | inside an element scope, a bare name that is a property of the element's types means `it.name`; if it is also a `val` (or `rows`), error naming both ("write `it.grade` or rename the val"). |
| `this` | the page (or instance, D5) the formula belongs to; for queries the host page (D2.3). |
| Synonyms | `&&`=`and`, `||`=`or`, `!`=`not`, same precedence: `or` < `and` < `not` < comparison < `?:` < `+ -` < `* /` < unary `-` < `.` |
| `==` vs `=` | a single `=` in an expression: "Did you mean `==`?" |
| Empty | `null` = `empty`. Comparisons with empty are false except `==`/`!=` with empty; arithmetic with empty is empty; `x / 0` is empty; `!` of anything but `true` is `true`; `and`/`or` treat non-`true` as false; aggregates skip empties; `avg/min/max` of nothing is empty, `sum` 0, `count` 0. |
| `?:` | `a ?: b` = `b` when `a` is empty; same kind required. |
| Pages `+` pages | `children() + pages(Note).where(…)`: the items of both, each page (or instance) once, ordered by page id then path; an item on both sides keeps the side that knows its type; the result has the types of either side. Anything else with pages is an error ("“+” joins pages with pages"). `pages(A, B)` still lists a page of both types once per type. A query starting with `pages()` or `a + b` has no builder form (code only) and no plain source (D4: like a text-only query). Added 2026-11-18. |
| `in` / `!in` | list membership, or text contains text. **Proposed** (12): text equality `==` is case-sensitive; `in` against `tags` and text-in-text are case-insensitive (tags dedupe case-insensitively, properties.md B4; the mockup's `contains` is case-insensitive). |
| Selects | a select value is its label in the language; a text literal compared with a select is checked against its choices ("“oralx” isn’t a choice of kind (written, oral)") and stored by choice id (D12). |
| Sorting | `.sort(k1, desc(k2))`; `asc`/`desc` only inside `sort`; empties last in both directions; ties by title, then page id, then path (deterministic). |
| Numbers | IEEE-754 doubles in evaluation (stored values are decimal strings, properties.md proposal 5); fixed evaluation order (items ordered by page id, then path), so every device computes the same result; display rounding is the UI's. **Proposed** (13). |
| Dates | `today()` is the device's local date (**proposed** (14)); `date("2026-12-31")` validates at check time; Date vs DateTime compare with a date as midnight UTC (the conversion rule of properties.md §2.3). |
| Functions | `pages(T, …)`, `pages()` (every page, without a type: only `.title()`/`.tags()`; added 2026-11-18), `children(T?)` (this page's subpages, of a type), `avg/sum/min/max/count(list)`, `round(x, digits)`, `today()`, `date(…)`, `asc/desc` (sort only); methods `.where .sort .group .avg .sum .min .max .count`, plus `.byTag(f)` (G3, proposed). No user-defined functions, no loops, no trailing lambdas (VISION). |

### D3.3 Types (the checker's)

```kotlin
sealed interface LangType {
    data object Number; data object Text; data object Checkbox; data object Date; data object DateTime
    data class Select(val propertyId: PropertyId, val choices: List<SelectChoice>)
    data class ListOf(val element: LangType)
    data class Items(val types: Set<TypeId>)        // pages(…), children(…), rows
    data class Item(val types: Set<TypeId>)         // it
    data class PageOf(val types: Set<TypeId>)       // this (a page, or no type)
    data class InstanceOf(val typeId: TypeId)       // a type-valued property's value (review: Deadline)
    data class GroupOf(val propertyId: PropertyId)  // a Group property's value: its subproperties (ka.num)
    data class TypeName(val typeId: TypeId)         // `it.Book` in `it.Book.due`
    data object Empty; data object Unknown          // Unknown: after an error (no cascades)
}
```

Property access resolves against the registry (`TypeRegistry`), including subproperties through Group properties
(`it.ka.num`) and type-valued properties (`it.review.due`), lists (`it.tags()` is `ListOf(Text)`), computed properties
(D5: their inferred result type) and the built-ins `title`, `tags`. Own (ad-hoc) properties are not reachable
(the mockup's rule: "These pages have no type: only “tags” and “title”").

### D3.4 Diagnostics

```kotlin
data class SourceRange(val start: Int, val end: Int)
data class Diagnostic(val range: SourceRange, val message: String, val severity: Severity, val suggestion: String? = null)
```

The parser stops at the first syntax error; the checker reports the first type error (the mockup's behaviour;
**proposed** (15), several diagnostics later). "Did you mean …" = the closest candidate within two edits,
case-insensitive (Levenshtein, as in the mockup), for unknown names, properties, types, functions and methods.
Messages are built from the syntax tables (they quote the current spellings).

### D3.5 The API (`io.hiki.core.lang`)

```kotlin
interface HikiLanguage {                       // what ui-code-field.md's layer 2 calls
    val syntax: Syntax
    fun tokenize(text: String, context: LangContext): List<Token>               // Token(range, kind: TokenKind)
    fun analyze(text: String, context: LangContext): Analysis                   // diagnostics, resultType, checked program
    fun complete(text: String, caret: Int, context: LangContext, manual: Boolean): Completion?
    fun reference(): List<ReferenceSection>                                     // the Functions sheet
}
enum class TokenKind { Keyword, Operator, Punctuation, Identifier, Property, Type, Function, Variable, String, Number, Comment, Invalid }
data class Analysis(val empty: Boolean, val diagnostics: List<Diagnostic>, val resultType: LangType?, val program: CheckedProgram?)
data class Completion(val range: SourceRange, val items: List<CompletionItem>)
data class CompletionItem(val section: String, val label: String, val insert: String, val detail: String, val icon: String, val match: String = label)

data class LangContext(
    val schema: LangSchema,                    // built once per registry epoch from TypeRegistry + computed result types
    val thisTypes: Set<TypeId>?,               // null: no `this` here
    val editing: PropertyId? = null,           // the computed property being written (can't use itself)
    val predefined: Map<String, LangType> = emptyMap(),   // e.g. rows
    val expect: LangType? = null,              // Items for queries
)

class Evaluator(private val limits: EvaluationLimits = EvaluationLimits.DEFAULT) {
    fun evaluate(program: CheckedProgram, scope: EvaluationScope, data: FormulaData): EvaluationResult
}
sealed interface EvaluationResult { data class Value(val value: LangValue); data class Failure(val message: String, val range: SourceRange?) }
interface FormulaData {                        // implemented by the D4 index snapshot; pure, non-suspending
    fun items(types: Set<TypeId>): List<ItemRef>
    fun children(page: PageId, type: TypeId?): List<ItemRef>
    fun field(item: ItemRef, path: FieldPath): LangValue        // computed fields evaluate through D5
    fun page(pageId: PageId): ItemRef?
    val today: String
}
```

The evaluator is **non-suspending and pure**: it runs over an in-memory snapshot of the index (D4), never over SQLite.
`complete` ports the mockup's algorithm (receiver scan back over names, dots and bracket groups; enclosing call;
`val` types of earlier lines; sections "This ‹Type›", "Each ‹Type›", "Values of each ‹Type›", "Types",
"Functions", "Order", "Values", "Keywords"; at most 40 items; prefix matches before substring matches) on the token
stream instead of raw characters.

### D3.6 Sandboxing (VISION §4 "sandboxable", §6)

Formulas are data that arrives by sync (and later from other users); they are untrusted input.
- **Pure**: no IO, no clock except `today()`, no randomness, no reflection, no access to anything but `FormulaData`.
- **Parser limits**: source ≤ 10,000 chars; nesting depth ≤ 64 (brackets, blocks, calls; the recursive descent checks
  it before recursing, so no stack overflow on wasm); ≤ 2,000 tokens per line irrelevant beyond that. The lexer uses
  no regular expressions with backtracking (no ReDoS).
- **Evaluation limits** (`EvaluationLimits`): ≤ 2,000,000 steps per evaluation (one step per node visit and per list
  element processed) → `Failure("This formula takes too long")`; lists ≤ 100,000 elements, text results ≤ 100,000
  chars; computed-property nesting (a formula reading another computed property) ≤ 16 levels. Steps, not wall time:
  results stay deterministic across devices (**proposed** (16); a wall-clock guard of 250 ms per frame only defers
  work in the engine, it never changes a result).
- **Static cycle check** for computed properties (D5).

### D3.7 Result types allowed per place

| Place | Must give |
|---|---|
| Database query | `Items` |
| Computed property | Number, Text, Checkbox, Date, DateTime, Select-as-text, a list of those; **not** items (**proposed** (17): "add `.count()`" hint; page lists need link properties) |
| Footer custom | anything printable (a value or a list); items show their count |
| Inline formula (D9) | as a computed property |

### D3.8 Versioning

`LANGUAGE_VERSION = 1`, stored in `StoredCode.v`. A later incompatible syntax change ships a rewriter
`migrateCode(v, code)`; devices with an older version show stored code they can't read as an error ("Update Hiki"),
never rewrite it.

### D3.9 Tests

Port the mockup's behaviours as golden tests (every error message of hiki-lang.js has a case); tokenizer kinds;
precedence table; synonyms; empty semantics truth table; `in`/`!in`; `?:`; bare-name ambiguity error; `this`/`it`
errors; "did you mean"; completion at ~40 caret positions of the example formulas (VISION's grade formula, the
mockup's queries); a changed syntax table (e.g. `and` only) passes the same suite with substituted spellings;
limits (deep nesting, huge lists, step limit) on JVM and wasmJs; evaluation determinism (same result on JVM and wasm
for random formulas over random data).

**Depends on:** properties model (`TypeRegistry`). Nothing else; it is the first thing to build.

### D3.10 As built (2026-11-15)

**Done** in `io.hiki.core.lang` (tests `LanguageMessagesTest`, `LanguageSemanticsTest`, `CompletionTest`,
`LanguageLimitsTest`, on JVM and wasmJs). Where the build differs from D3.1–D3.5 above, this section wins:

```kotlin
val language: HikiLanguage = hikiLanguage()                 // hikiLanguage(syntax) for a syntax experiment
language.tokenize(text, context): List<Token>               // Token(range: SourceRange, kind: TokenKind); never throws
language.analyze(text, context): Analysis                   // Analysis(empty, diagnostics, resultType, program: CheckedProgram?)
                                                            //   .error, .isValid; Diagnostic(range, message, severity, suggestion)
language.complete(text, caret, context, manual): Completion? // Completion(range, prefix, items: List<CompletionItem>)
language.reference(): List<ReferenceSection>                // ReferenceSection(title, entries: ReferenceEntry(code, description, insert?))
language.typeLabel(type, schema); language.format(value, titleOf)
LangContext(schema: LangSchema, thisTypes: Set<TypeId>?, editing: PropertyId?, predefined: Map<String, LangType>, place: FormulaPlace)
LangSchema(registry, pageCounts = emptyMap(), computedTypes = emptyMap())   // once per registry epoch
FormulaPlace { Query, Computed, FooterCustom, InlineFormula, Any }        // D3.7, replaces `expect`
Evaluator(limits).evaluate(program, EvaluationScope(thisItem: ItemRef?, predefined: Map<String, LangValue>), data): EvaluationResult
Evaluator(limits).evaluateQuery(program, scope, data): Pair<QueryEvaluation?, EvaluationResult.Failure?>  // items + groups
interface FormulaData { items(types); children(pageId, typeId?); page(pageId); field(container: ItemRef, propertyId);
                        title(item); tags(item); today }
ItemRef(pageId, path = ROOT, typeId?)        // page item, instance item, or group container
LangValue { Empty, Number, Text, Checkbox, Date, DateTime, Choice(choiceId, label), ListValue, Items, Item }
CheckedProgram.references: List<CodeReference(range, RefTarget)>       // D12's reference index, per formula
formatNumber(x, maxDecimals = 2), formatValue(value, titleOf)          // identical on JVM and wasm
```

- `FormulaData.field` takes one property id and a container (`ItemRef`); a Group or type-valued property's value is
  a `LangValue.Item` container, so `it.ka.num` and `it.review.due` are two reads. A shared field resolves to the
  property of the item's type. `title`/`tags` are reads of their own (built-ins are methods).
- `place` replaces `expect` (**proposed** 41): it encodes all of D3.7, not only queries. Messages: "A query must give
  pages …", "A formula can’t give a list of pages here; add .count() for how many" (suggestion `.count()`).
- **Named elements** (G3, decided): `s -> …` only as the argument of a method on pages; `it` is the nearest *unnamed*
  element; the bare-name shorthand works only directly inside an unnamed lambda; inside a named one a bare property
  name is "Unknown name “subjectTag”. Did you mean “s.subjectTag”?" (**proposed** 42).
- **`filter`** is a method with the meaning of `where` (VISION writes `filter`, the builder and the mockup `where`;
  **proposed** 43: both kept, synonyms). Group keys: a value, a list (one group per element), pages (one group per
  matching page) or any of those `?: "label"`; an item without a key is left out unless a fallback is given; an empty
  single value is one "empty" group (a board's "No value"); text keys (tags) group ignoring case under the first
  spelling (**proposed** 44). Groups come in order of first appearance; D4/D6 order them for display, then by the
  query's group sort if it has one (`Evaluator.orderGroups(program, groups, scope, data, naturalOrder)`: indices in
  the group sort's order, ties in the given order; `QueryShape.groupSorted`; `groupCut` covers the group and its group
  calls; `CheckedProgram.groupSorts`; `Syntax.groupKey = "key"`). Group filters (2026-11-25) hide groups before that
  (`Evaluator.keepGroups`, `QueryShape.groupFiltered`, `CheckedProgram.groupWheres`).
- **Quoted names** (**proposed** 45): `` `Class tests` `` for a type or property whose name isn't a plain word or is a
  keyword (`Syntax.nameQuote`); printing (`Syntax.name`) quotes only when needed. Names may use letters of any script.
- `min`/`max` (function and method) also take dates and date-times, so D6's Earliest/Latest compile to the language
  (**proposed** 46). Arithmetic that overflows to infinity is empty (**proposed** 47). Text sorts ignoring case, then as
  written; select values sort by label.
- Limits: source ≤ 10,000 chars; ≤ 64 nested expressions (brackets, blocks, calls, `if` branches, `!`, unary `-`);
  syntax tree height ≤ 256 (long `a.b.c…` / `1 + 1 + …` chains). Evaluation: `EvaluationLimits(maxSteps =
  2,000,000, maxListSize = 100,000, maxTextLength = 100,000, maxComputedNesting = 16)`; the last is for D5.
- Built-in members written as fields (`it.title`) get "“title” is a method: write it.title()"; a deleted property
  "“isbn” was removed from Book"; duplicate type names (G12) "Two types are called Book: rename one of them".
- `page("<id>")` takes a quoted page id; `.getProperty("<id>", …)` checks each id against the registry (removed,
  subproperty without its group, a child that isn't inside the previous property).
- Determinism: a checksum over 300 random formulas on random data is a constant in the test, the same on JVM and wasm.

---

## D4. The query engine and the type-instance index

### D4.1 Where queries run

Each device indexes and queries **locally** (VISION). The server stores and relays the config like any content and
evaluates nothing. The engine lives on the client: pure index and evaluation in `core` (`io.hiki.core.query`), the
loader, store subscription and Flows in `storage` (`io.hiki.storage.databases.DatabaseEngine`).

### D4.2 The index: in memory, derived, per type on demand

properties.md §5.3 found `findInstances(Book)` at ~1 s for 10k pages (one `valuesOfPage` per candidate): too slow
for live views. **Proposed** (18): an **in-memory derived index**, never persisted (nothing to keep consistent across
rebases and snapshots, as §5.3 wanted):

`pages()` (every page, 2026-11-18): the code's `QueryShape.readsAllPages` makes `Requirements.allPages`; the engine
then loads every live value row in one SQL read (`QueryIndex.loadAllValues`) and the index keeps values for pages
created later (`allValuesLoaded`). `ViewDependencies.allPages` re-evaluates on any page's title, tags, types or
placement; computed formulas carry it through `EffectiveDependencies.readsAllPages`.

```kotlin
class QueryIndex(registry: TypeRegistry) : FormulaData {
    // pages: title, parent, deleted, in-trash (an ancestor deleted), isTypeDescription
    // per loaded type T: the items (PageItem(pageId, T) | InstanceItem(pageId, path, T)) with completeness
    // per page: its PageValueTree (properties.md), shared by all of its items
    // secondary indexes, built lazily: tags (lowercase) → pages; (select propertyId, choiceId) → items
    fun loadType(typeId: TypeId, rows: TypeRows)          // bulk rows from storage
    fun apply(writes: List<RowWrite>): IndexDelta          // incremental; reports what changed
    fun items(types: Set<TypeId>): List<ItemRef>           // live, not in the trash, ordered by page id + path
}
```

- **Loading** (storage, one read per type): memberships of the type (`type_memberships(type_id, deleted)` index),
  instance rows of the type (`property_values(instance_type_id, deleted)` index), and all value rows of those pages in
  **one** query (`… WHERE page_id IN (SELECT page_id FROM type_memberships WHERE type_id = ? AND deleted = 0) OR page_id
  IN (SELECT page_id FROM property_values WHERE instance_type_id = ? AND deleted = 0)`), plus pages' titles and parents
  (already loaded by the sidebar). A type is loaded when a query, computed property or embed first needs it, and
  stays loaded for the session (**proposed** (19)).
- **Completeness** reuses `instanceIssues` (properties.md), computed per item at load and on change of its page.
- **Push-down**: SQL does candidate selection only (the two indexes above); every condition is evaluated in memory
  over the index (**proposed** (20)). SQL can't evaluate completeness, sharing (`s:` keys), select labels, computed
  properties or the language's empty rules; values are JSON (no stable `json_extract` everywhere). The in-memory
  **planner** uses the secondary indexes for conjuncts it recognises (`"x" in it.tags()`, `it.select == "choice"`,
  `it.f == literal`) and scans for the rest.

### D4.3 Reactive results and invalidation

```kotlin
class DatabaseEngine(store: SqliteHikiStore, scope: CoroutineScope) {
    fun observeBlock(blockId: BlockId): Flow<DatabaseBlockState>        // config, slots with saved views resolved (D11)
    fun observeView(request: ViewRequest): Flow<ViewResult>
    fun observeComputed(pageId: PageId): Flow<Map<PropertyId, ComputedResult>>      // D5
    fun observeInlineFormula(request: InlineFormulaRequest): Flow<InlineFormulaResult>  // D9 (as built, D9.3)
    suspend fun explain(request: ViewRequest, pageId: PageId): MatchExplanation      // D7
    suspend fun catalogue(sources: List<TypeId>): PropertyCatalogue                   // D8
    suspend fun previewFormula(request: FormulaPreviewRequest): FormulaPreview        // D5
    suspend fun pageRows(pageId: PageId): List<PropertyValueRow>                       // for the D7 planners
}

data class ViewRequest(
    val blockId: BlockId?, val hostPageId: PageId,
    val view: ViewConfig,                     // the stored one, or the settings dialog's draft (D10)
    val keepVisible: Set<PageId> = emptySet() // pages created/edited in this view: shown with "doesn't match" (D7)
)
data class ViewResult(
    val status: ViewStatus,                   // Ready | QueryError(Diagnostic) | Loading
    val textOnly: Boolean,                    // the builder can't show this query (D2)
    val rows: List<RowResult>,                // ordered; grouped rows carry their group index
    val groups: List<GroupResult>,            // D6 headers and group footers; empty when not grouped
    val footer: FooterResult?,                // D6
    val hiddenIncomplete: Int,                // "N incomplete pages hidden"
    val unboundThis: List<FieldRef>,          // this.f with no value on the host (D2.3)
)
data class RowResult(
    val pageId: PageId, val item: ItemRef?,   // item set for instance rows
    val title: String, val typeIds: List<TypeId>, val issues: List<CompletenessIssue>,
    val matches: Boolean, val mismatch: MatchExplanation?,     // false only for keepVisible pages
    val cells: Map<FieldKey, CellResult>,
    val instanceRows: List<RowResult>,        // PerInstance mode
)
data class CellResult(val values: List<CellValue>)            // several in PerPage mode for multi-instance pages
data class CellValue(
    val ref: ValueRef?,                       // pageId + ValuePath, for editing (D7); null for title/computed
    val label: String?,                       // the holding property's name ("review") when several
    val state: CellState,                     // Present(PropertyValue) | Empty | Missing | Computed(LangValue) | Error(message)
)
```

- **Invalidation**: the engine subscribes to `StoreEvent`s (`LocalOperationWriter.events`). `OperationCommitted`
  carries the row writes: the index applies them and reports an `IndexDelta` (types, pages, properties touched, schema
  epoch bumped or not). Each live subscription keeps its **dependency set** (source types, fields read, `this` host
  fields, computed dependencies D5, `today()`); a delta that intersects it re-evaluates the query (full re-evaluation
  of that one query: cheap at 10k items, simpler than incremental view maintenance; **proposed** (21)). Results are
  conflated to one emission per frame.
- **Rebase**: `StoreEvent.Rebased` carries no row writes today. **Required change**: `Rebased(touched: Set<EntityRef>)`
  (the rows written by unwind, pulled operations and re-apply; the writer already has them) so the index reloads only
  those rows. A snapshot load emits `Rebased(all)` → full rebuild (Gaps G17).
- **Schema changes** (types, properties, formulas): bump the registry epoch, rebuild the `LangSchema`, re-check every
  live query and formula (D12), reload the affected types.
- **`today()`**: queries and formulas that use it re-evaluate at the device's local midnight.
- **Trash**: items of pages in the trash (or under a trashed ancestor) and type description pages never appear.

### D4.4 Performance targets (10k pages, 200k blocks; JVM desktop, wasm in a mid-range laptop browser)

| | JVM | wasm |
|---|---|---|
| Load one type with 10k items (one SQL read + index) | ≤ 300 ms | ≤ 1 s |
| Evaluate a view (3 conditions, sort, 10k items → 1k rows) | ≤ 30 ms | ≤ 100 ms |
| Cell edit → updated view on screen | ≤ 16 ms | ≤ 50 ms |
| A computed column over 1k pages, formula reading 10k items (with hoisting, D5) | ≤ 200 ms | ≤ 600 ms |
| Index memory at 10k pages × 13 value rows | ≤ 30 MB | ≤ 30 MB |

A measurement test like `PropertyScaleMeasurement` (`HIKI_MEASURE=1`) checks them; the numbers go into this doc.

### D4.5 Optional server bootstrap index (off by default)

VISION: "the server may offer an index to bootstrap a device, but by default load stays off the server". **Proposed**
(22): not built in M7. If a weak device needs it later: `GET /api/v1/index?types=…` (off unless `HIKI_SERVE_INDEX=1`),
NDJSON of items with their completeness for a snapshot sequence; the client uses it only when that sequence equals
its own `last_applied_sequence`, then continues incrementally. The local SQLite stays the source of truth.

### D4.6 Tests

Index vs `findInstances` differential on random data (same items, same completeness); incremental `apply` vs a fresh
load after random operations (property test, including rebase and snapshot); trash and description pages excluded;
dependency matching (an edit outside the dependency set emits nothing); `today()` rollover with a fake clock;
measurements (D4.4).

**Depends on:** D3 (evaluator), D2 (query), D8 (`FieldRef` resolution), storage `Rebased` change.

### D4.7 As built (2026-11-15, phase B)

**Done** (`QueryIndexTest`, `ViewEvaluationTest`, `AggregationsTest` on JVM and wasmJs; `DatabaseEngineTest`, `RebaseTest`
on JVM). Where it differs from D4.1–D4.6, this section wins. Pure part in `io.hiki.core.query`, engine in
`io.hiki.storage.databases`:

```kotlin
// storage: the engine (one per store; the app creates it with its scope and the device's local date)
class DatabaseEngine(store: SqliteHikiStore, scope: CoroutineScope, today: () -> String /* YYYY-MM-DD */, followRenames: Boolean = true) {
    fun observeView(request: ViewRequest): Flow<ViewResult>            // first result, then one per relevant change (conflated)
    suspend fun evaluate(request: ViewRequest): ViewResult             // one-shot
    suspend fun explain(request: ViewRequest, pageId: PageId): MatchExplanation?   // D7.2 tooltip; null = it matches
    fun observeBlock(blockId: BlockId): Flow<DatabaseBlockState?>      // block text, parsed config, live slots, deleted
    suspend fun pageRows(pageId: PageId): List<PropertyValueRow>       // store rows (versions included) for the D7 planners
    suspend fun holders(types: Collection<TypeId>): Map<TypeId, Set<List<PropertyId>>>   // D8 holders
    suspend fun catalogue(sources: List<TypeId>): PropertyCatalogue    // D8 with holders
    suspend fun registry(): TypeRegistry
    suspend fun refreshToday()                                         // also checked every minute
    suspend fun awaitApplied()                                         // tests: every queued write's event processed
    fun close()
}
// core: request and result
ViewRequest(blockId: BlockId?, hostPageId: PageId, view: ViewConfig /* stored or the dialog's draft */, keepVisible: Set<PageId> = {})
ViewResult(status: ViewStatus, textOnly, builder: BuilderQuery?, sourceTypes, columns: List<ColumnResult>, rows: List<RowResult>,
           grouped, groups: List<GroupResult>, footer: FooterResult?, hiddenIncomplete: List<HiddenPage(pageId, title)>,
           unboundThis: List<String>, warnings: List<Diagnostic>, boardProperty: PropertyId?, boardNeedsSelect, dependencies)
ViewStatus { Ready; NoSource; QueryError(diagnostic); Failed(message, range); Loading }
ColumnResult(key, field: FieldRef?, label: ColumnLabel, width, kind: FieldKind, descending: Boolean? /* sort indicator */)
RowResult(pageId, item: ItemRef?, title, typeIds, issues, matches, mismatch: MatchExplanation?, cells: Map<FieldKey, CellResult>,
          instanceRows: List<RowResult>, instanceLabel: String?, groupIndex: Int?)
CellResult(values: List<CellValue>);  CellValue(ref: ValueRef?(pageId, path), item: ItemRef?, label: String?, state: CellState, property: PropertyId?)
CellState { Present(LangValue); Empty; Missing; Invalid(PropertyValue); Computed(LangValue); Error(message) }   // Computed/Error: D5
GroupResult(key, label, value: LangValue, page: PageId?, icon, isNoValue, count, rows, headerValues: List<HeaderValue(label, value: CellValue)>, footer)
MatchExplanation(reasons);  MismatchReason { Incomplete(issues); ConditionFails(conditionText, range, condition: Condition?); NotInSource; Trashed; LeftOut }
// core: the index and the evaluator (the engine's insides; usable directly in tests)
QueryIndex(types, properties, pages, memberships, today, previews) : FormulaData   // items() complete only; allItems(); itemsOf()
    .loadType(typeId, pageIds, rows); .loadPageValues(pageId, rows); .apply(states: List<RowState>): IndexDelta
    .issues(item); .isVisible(page); .typesOf(page); .itemsOnPage(page); .holdersOf(type); .pagesTagged(tag); .valueAt(page, path)
ViewEvaluator().evaluate(index, request); .explain(index, request, pageId); .requirements(index, request)
ViewDependencies.affectedBy(delta, registry);  groupKeyOf(value);  columnsOf(view, sources, registry, builder)
// lang additions: CheckedProgram.queryShape(): QueryShape(sourceTypes, conjuncts: List<Conjunct(range, text)>, groupKeyType,
//   readTypes, readProperties, pageIds, readsChildren, readsTitles, readsTags, readsToday);
// Evaluator.evaluateQuery(…, sourceItems), evaluateConjunct(…), groupsOf(…)
```

- **The index** holds every page (title, parent, trash state), every membership, the registry and the pages' preview
  overrides; the **values** of a page once a loaded type needs them (every page implementing it or holding an
  instance of it, own values included: an instance inside an own value is an item, as `findInstances` has it,
  **proposed** 57). Rows are kept compact (page, path, value, position; shared paths and values; no versions, devices or
  bulk marks, **proposed** 58: planners read the store through `engine.pageRows`). A type loads with one read
  (`SELECT page_id, path, value, position … WHERE page_id IN (members ∪ instance holders)`), values decoded by a
  fast path with the serializer as fallback.
- **Rows and cells**: per page (cells show every matching item's values, labelled "page" / "review" when several) or
  per instance (the page row reads its own items; instance rows nested, `instanceLabel`). A board: rows are pages
  implementing the select's type, one group per current choice plus "No value", empty ones included (**proposed** 62);
  for a select that may not be empty, "No value" only while it has cards (user decision 2026-11-25).
  Incomplete items are evaluated with the source and dropped unless "Show incomplete"; a page left out only for that is
  in `hiddenIncomplete`. Group order: choice order, numbers/dates ascending, texts and tags alphabetically, pages by title,
  a `?:` fallback label after them, "No value" last. **Group filters** (2026-11-25, D3.2) first hide the groups whose
  condition fails, over each group's shown rows ("No value" and fallback groups included); their rows aren't shown and
  the footer totals only the rows shown. A **group sort** (2026-11-25, D3.2) then reorders the groups that
  have a key, over each group's shown rows, ties keeping this order; the fallback and "No value" groups stay last. The
  same applies to a board's swimlanes (a hidden lane's cards aren't shown, so a column's count drops too); a board's
  columns keep the choice (or own) order and are never filtered by the query (they come from the board's options; a
  query grouped by the columns' own select makes no lanes, and its group filter then hides nothing).
- **Kept rows (D7.2 done here)**: `keepVisible` pages that no longer match get `matches = false` and the reasons:
  trash, not a source type, incomplete, each failing `where` conjunct as written (with the builder's `Condition` when the
  builder can show the query), else `LeftOut`. They go into the group their key gives now (or the end, ungrouped)
  (**proposed** 56).
- **Invalidation**: each live view keeps the `ViewDependencies` of its last evaluation: the types it reads (query,
  columns, footers, split fields; with the types they embed, for completeness), whole pages (host, group pages,
  `page(id)`, kept pages) and `children()` of the host. An `IndexDelta` re-evaluates a view when the schema changed, a
  read page changed, or a page holding items of a read type changed its title, place, trash state, memberships, tags or a
  slot of a read type. Own values, other types' values, other pages' titles and **block text never** re-evaluate
  (**proposed** 59). `today()` views re-evaluate when the date changes (checked every minute).
- **Rebase (G17, done)**: `StoreEvent.Rebased(number, touched: Map<RowKey, Row?>?, pulled, reapplied)`: every row the
  rebase wrote with its state afterwards (null: gone); `touched = null` for a snapshot swap. Events are numbered
  without gaps (`StoreEvent.number`, `writer.lastEventNumber`); a collector that sees a gap (the flow drops the oldest
  for slow collectors) or a snapshot rebuilds its index (**proposed** 60).
- **Planner** (proposed 20, built for tags): `"x" in it.tags()` conjuncts narrow the source to the tag index's pages
  before evaluation; other conditions are evaluated in memory.
- `ValuePath` caches its storage key and parent (`child()` derives both): a model change for speed, no behaviour change.

**Measurements** (10k pages, 13 value rows each, 200k blocks; `DatabaseScaleMeasurement` / `QueryScaleMeasurement`,
`HIKI_MEASURE=1`; on a desktop shared with other load, so ±20 %):

| | Target JVM | JVM (SQLite) | Target wasm | wasm (Node, core only, no SQL) |
|---|---|---|---|---|
| Load one type with 10k items | ≤ 300 ms | **413 ms** (SQL 105, reading the columns and decoding 175, index 130) | ≤ 1 s | 355 ms (index only) |
| First evaluation after the load (completeness of every item) | — | 300 ms | — | 361 ms |
| Evaluate a view (3 conditions, sort, 10k → 1k rows) | ≤ 30 ms | 21 ms | ≤ 100 ms | 32 ms |
| Cell edit → updated view | ≤ 16 ms | **19 ms** (commit, event, index, re-evaluation; 14 ms without the commit) | ≤ 50 ms | 33 ms (without the SQL commit) |
| Index memory | ≤ 30 MB | 25.5 MB after the load, 31.4 MB after the first evaluation | ≤ 30 MB | not measured |
| Pages, memberships, registry (the index's base) | — | 34–50 ms | — | — |

The storage part on wasm (OPFS SQLite in a browser) can't be measured: storage's wasm tests are off (no headless
browser runner); the core numbers above run on Node. Misses and what would fix them: Gaps G24.

---

## D5. Computed properties on types

VISION: computed properties live on types; `Subject.grade` defined once, shown on every Subject page, usable as a
column; read-only; one small pure language.

### D5.1 Model

- New value type `ValueType.Computed` (kind `computed`, no fields). The formula lives on the definition:
  `PropertyDefinition.formula: StoredCode?` (null = "no formula yet"; the type editor creates it empty and focuses the
  field, as the mockup does). Column `type_properties.formula TEXT` (JSON).
- **Never stored values, never shareable, no default, never "may be empty", never Missing** (VISION; mockup: no
  "Can be empty", no "Shareable", no default). `property.create(Computed, shareable = true | mayBeEmpty = true |
  default)` is `malformed`; a flag reaching it by a race is kept and ignored (`allowsEmpty`, the Group precedent of
  properties.md §1.9). `isShareable` is false for Computed regardless of the flag.
- **Completeness** skips Computed properties (`instanceIssues`). A stored value at a Computed property's slot (an
  offline write ordered after a retype) is shown as a detached own value, like an orphan (properties.md §1.4).
- **Result type** is inferred, not stored (**proposed** (23)): `ComputedTypes.infer(registry)` checks every formula
  once per registry epoch in dependency order; the type editor shows "Computed · Number"; a formula with an error or in
  a cycle has `LangType.Unknown` and other formulas reading it get "“grade” has a formula error".
- `this` in a computed property of a type used **as an embedded instance** (`Deadline.daysLeft`) is the instance;
  `this.title()` / `this.tags()` are its page's (**proposed** (24), as D2.4).

### D5.2 Operations

| `kind` | Fields | Inverse | Precondition |
|---|---|---|---|
| `property.setFormula` | `propertyId, formula: StoredCode?` | set back | formula still ours |
| `property.releaseValues` (bulk) | `propertyId, keepValues` | `value.revertBulk` | marks intact |

`property.releaseValues` is set-based like `type.releaseValues`: on every container of the property's type, the
value at its slot becomes an own property `n:<name>` (`name (2)` if taken; declared with its former type) or is
deleted. Planners (`planRetype` gains a `ToComputed` choice; the mockup's dialog "Make “grade” computed?"):

| Action | Planner | Operation |
|---|---|---|
| Add a computed property | `planAddProperty(create(Computed), ExistingInstances.LeaveIncomplete)` | `property.create` (nothing to fill; no dialog) |
| Retype to Computed: Keep values / Delete values | `planRetype(…, ValueType.Computed, ToComputed.Keep / Delete)` | `property.setValueType(computed)` + `property.releaseValues` (+ `property.setShareable(false)` if it was) |
| Retype from Computed to X | `planRetype(…, X)` + the add-property choices | `property.setValueType(X)` + `property.setFormula(null)` (+ `property.fillMissing`) |
| Edit the formula | `planSetFormula(propertyId, text, analysis)` | `property.setFormula` (debounced, D10); only a formula without errors is saved ("pages keep the last working formula") |

Validation on apply: well-formed `StoredCode` (refs inside the text, kinds known), size ≤ 10,000 chars;
`setFormula` on a non-Computed property is accepted and kept (it applies once retyped; **proposed** (25), never
rejected). The server does **not** check the formula's meaning: schemas race, and meaning is the client's (VISION
"keep the server thin").

### D5.3 Dependencies, cycles, caching

```kotlin
data class FormulaDependencies(
    val types: Set<TypeId>,            // pages(…), children(…), rows' types
    val properties: Set<PropertyId>,   // fields read on items
    val thisFields: Set<FieldPath>,    // fields read on `this`
    val readsTitles: Boolean, val readsTags: Boolean, val readsTree: Boolean, val readsToday: Boolean,
    val computed: Set<PropertyId>,     // other computed properties read (for the cycle check)
)
fun dependenciesOf(program: CheckedProgram): FormulaDependencies
fun computedCycles(formulas: Map<PropertyId, FormulaDependencies>): List<List<PropertyId>>
```

- **Cycles**: an edge A → B when A's formula reads computed B. Every property on a cycle evaluates to the error
  "Formula cycle: grade → total → grade"; the type editor shows it on the field. Reading itself is a checker error
  (the mockup's "A formula can’t use its own property"). The runtime nesting guard (16, D3.6) is the backstop.
- **Caching**: values memoized per `(propertyId, item)` in the engine, dropped when an `IndexDelta` intersects the
  formula's dependencies (for `this` fields: only that item). **Hoisting**: subexpressions that don't use `this` or
  `it` (e.g. `pages(Assessment).where("school" in it.tags())`) are evaluated once per epoch and shared by all items: a
  pure language makes this safe, and it turns "1k Subjects × 10k Assessments" into one filter plus a cheap per-subject
  pass (**proposed** (26)). Nothing is persisted; values are computed lazily when read.

### D5.4 Previews and reads

```kotlin
data class FormulaPreviewRequest(val typeId: TypeId, val editing: PropertyId?, val text: String,
                                 val pageId: PageId?, val all: Boolean = false)
data class FormulaPreview(val analysis: Analysis, val value: ComputedResult?, val perPage: List<Pair<PageId, ComputedResult>>,
                          val samplePages: List<TypePage>)   // the "On Physics ▾" picker: store.pagesOfType (T3)
sealed interface ComputedResult { data class Value(val value: LangValue); data class Error(val message: String); data object NoFormula }
```

Evaluates a **draft** against the current index without saving (the mockup's "On Physics ▾ → 2.3" and "all
pages"). How computed values appear elsewhere:
- **Page properties**: `PropertyEntry.computed = true` (no `row`); the app merges `engine.observeComputed(pageId)`
  (a thin seam: `resolvePageProperties` stays pure over rows).
- **Preview** (ui-properties.md): `resolvePreview` gives `PreviewItem.Computed(propertyId)`; never `Missing`.
- **Queries, sorts, groups, footers, embeds**: `FormulaData.field` evaluates through the cache, so `it.grade` is
  transparent.
- **Cells**: `CellState.Computed(value)` / `Error(message)`, read-only; a click shows the formula popover (mockup's
  "fx" popover: formula, inputs, value, "Edit in type …").

### D5.5 Sync

`property.setFormula` per-field last writer wins (a schema field). A formula referencing a property another device
deleted turns into an error after sync (D12). `property.releaseValues` races like `type.releaseValues`
(properties.md §2.5): set-based at apply time; values written after it in server order land as detached own values.

### D5.6 Tests

Retype to/from Computed with both dialog answers and undo; completeness ignores Computed; cycle detection (self, two,
three, through a subproperty path); cache invalidation (edit an Assessment grade → Subject grade changes; edit an
unrelated property → no recompute); hoisting gives identical results to the naive evaluation (property test);
previews equal saved results; `RandomChanges` + convergence simulation with computed properties and formulas.

**Depends on:** D3, D4, D12.

### D5.7 As built (2026-11-15)

**Done** (`ComputedPropertiesOperationsTest`, `ComputedValuesTest` on JVM and wasmJs; `MigrationTest`,
`DatabaseEngineTest` in storage; `PropertySyncTest` in server; generators in `RandomChanges` and the convergence
simulation). `OPS_VERSION` **12**, client migration **12**, server schema **9** (after D11 + Tag at 11 / 11 / 8). Where it
differs from D5.1–D5.6, this section wins. Verified 2026-11-15 after merging D9, G23 and D11: core 625 tests on JVM and
625 on wasmJs, storage 65, server 84 (200 seeds: 107 formula/release changes, 67 retypes to Computed), app compiles
(JVM, wasmJs), `DatabasesUiTest` 22. The D7 planners never fill or edit a computed property (`planNewInView`,
`planCellEdit`).

```kotlin
// model (core io.hiki.core.model)
ValueType.Computed                                   // wire {"kind":"computed"}; shareKey "computed"; never inside a list
PropertyDefinition.formula: StoredCode?              // column type_properties.formula, JSON {"text":"…","v":1}
PropertyDefinition.isComputed / isShareable / allowsEmpty   // computed: never shareable, never may-be-empty
PrimitiveKind.Computed                               // the Type dropdown's entry (typeChoice)
// kinds
Change.PropertySetFormula(propertyId, formula: StoredCode?)        // "property.setFormula"; PropertyField.Formula
Change.PropertyReleaseValues(propertyId, keepValues)               // "property.releaseValues", bulk (value.revertBulk)
Change.RewriteFormula(FormulaTarget.Computed(propertyId), from, to) // G23's compare-and-set, for renames (D12.4)
// planners (core io.hiki.core.properties)
planAddProperty(PropertyCreate(…, ValueType.Computed, …), ExistingInstances.LeaveIncomplete)  // no dialog
previewRetypeToComputed(reader, property): ComputedRetypeValues(pageCount, valueCount)        // "4 pages have values"
planRetype(reader, id, ValueType.Computed, toComputed = ToComputed.Keep | Delete): RetypePlan  // dormantSubproperties for a Group
planRetype(reader, id, X, fromComputed = ExistingInstances.…): RetypePlan                     // away from Computed
planSetFormula(property, text, analysis): Change.PropertySetFormula?   // null: error / unchanged; blank text clears
formulaEditingKey(property) = "formula:<id>"                           // UndoGrouping.Editing key (D10.1)
// page model
PropertyEntry.computed (row always null) · PreviewValue.Computed · completeness skips computed properties
// inference (core io.hiki.core.query)
ComputedTypes.infer(registry, pageCounts, language, limits): ComputedSchema
ComputedSchema.schema: LangSchema            // computedTypes, computedErrors, computedReads: check every formula/query with it
ComputedSchema.formula(id): ComputedFormula(property, text, analysis, diagnostic, resultType, dependencies, cycle)
ComputedSchema.resultType(id): LangType?     // "Computed · Number"; null: "Computed · no formula yet" or an error
ComputedSchema.contextFor(property): LangContext   // the formula field's context (this, editing, place Computed)
ComputedSchema.cycles; .effective(id); .typesNeededBy(types)
dependenciesOf(program, registry): FormulaDependencies;  computedCycles(Map<PropertyId, FormulaDependencies>)
cycleMessage(cycle, schema)                  // lang: "“a” and “b” use each other" / "Formula cycle: a → b → c → a"
// values (QueryIndex.computed: ComputedProperties)
result(item, propertyId): ComputedResult { Value(LangValue) | Error(message) | NoFormula }
resultAt(pageId, containerPath, property); valuesOfPage(pageId): Map<ValuePath, ComputedValue(item, propertyId, result)>
trace(item, propertyId): ComputedTrace(result, inputs: List<FormulaInput(name, value)>)   // the popover's inputs
preview(analysis, item, typeId); invalidate(delta); clear(); evaluations; cachedValues; hoisting
// previews (core) and the engine (storage io.hiki.storage.databases.DatabaseEngine)
FormulaPreviewRequest(typeId, editing, text, item: ItemRef? = null, all = false)
FormulaPreview(analysis, item, value: ComputedResult?, perPage: List<Pair<ItemRef, ComputedResult>>, pages: List<FormulaPreviewPage(item, title, holder)>)
engine.observeComputed(pageId): Flow<Map<ValuePath, ComputedValue>>;  engine.computedValues(pageId)
engine.computedSchema(): ComputedSchema;  engine.traceComputed(item, propertyId);  engine.previewFormula(request)
engine.catalogue(sources)                    // CatalogueEntry.computed and the result type as kind
// renames (core io.hiki.core.databases): D12.4's formula sites
computedFormulaSites(registry): List<FormulaSite>;  planComputedFormulaRewrites(before, renames): SiteRewritePlan
planComputedRenameFollowUps(current, pulled, among?);  planRenameFollowUps(…, computedSites = …)
// lang hooks
Evaluator.evaluate(program, scope, data, hoist: HoistCache? = null);  Evaluator.trace(…): FormulaTrace
FieldReadFailure (FormulaData.field fails the reading formula);  FormulaData.pagesTagged(tag)  // tag index, optional
LangSchema(registry, pageCounts, computedTypes, computedErrors, computedReads).computedPath(from, to)
fieldKind(field, registry, schema?) / presetsFor(field, registry, schema?) / columnsOf(…, schema?) / propertyCatalogue(…, schema)
```

- **UI wiring.** Type editor: `engine.computedSchema()` for "Computed · Number" (`resultType`), the field's context
  (`contextFor`), errors (`formula(id).diagnostic`; a type's formula-error count is `formulas.values.count { it.error
  != null }` per type) and cycles; the draft goes through `HikiLanguage.analyze(text, contextFor(property))` and
  `planSetFormula`, recorded with `UndoGrouping.Editing(formulaEditingKey(property), now, untilBroken = true)` and
  `breakTypingGroup` on blur (one focus session = one undo step, D10.1); the preview through `engine.previewFormula`
  (states: `analysis.empty`, no `pages`, `analysis.error`). Retype dialogs: `previewRetypeToComputed` then `planRetype`.
  A rename in the type editor adds `planComputedFormulaRewrites(registryBefore, renames).changes` to the same operation.
  Page properties: `observeComputed(pageId)` by `PropertyEntry.path` / `PreviewItem.path`; the popover:
  `traceComputed(ComputedValue.item, id)`. Cells: `CellState.Computed(value)` (`Empty` = "–") / `CellState.Error`.
  Linked chips (D9): `LinkedValue.state` is `CellState.Computed` for a computed property, with no edit `ref` (G42 done).
- **Retype to Computed** is `property.releaseValues` **first** (the slot and type are still the old ones, so released
  own values are declared with the old type), then `setShareable(false)` / `setDefault(null)` if needed, then
  `setValueType(computed)` (**proposed** 88). Away from Computed: `setValueType(X)` + `setFormula(null)` + the
  add-property fill.
- **Inference** checks each formula once per schema epoch in dependency order; cycle members and readers of broken
  formulas get errors; a chain of more than 16 computed properties is an error ("Formulas read each other too
  deeply"), so evaluation never reaches the runtime nesting limit and values never depend on evaluation order
  (**proposed** 89, 90). The checker reports a cycle the draft would close at the read that closes it.
- **Values**: each `(property, item)` is one evaluation with its own step budget, memoized; reading another computed
  property costs the reader no steps; a runtime failure of one makes readers fail with "“grade” has a formula error"
  (**proposed** 91); a view's query reads it as empty and only that row's cell shows the error (G48, **proposed** 99,
  footers 100). Invalidation: a schema change or a load of new values drops everything; otherwise a formula's
  values and hoisted parts go when a delta touches its effective types / pages / `today()` (`ViewDependencies` rules),
  and a page's own values when that page changes (**proposed** 92).
- **Hoisting** (proposed 26, built): parts using neither `this` nor an enclosing element are cached per formula and
  data state; reuse charges the steps they took, so results (step-limit failures included) equal the plain
  evaluation's (tested on random data). A `where` on a hoisted list splits its leading hoistable `&&` conditions off,
  and answers a following `x in it.tags()` (with `x` not reading the element) from the tag index with the same step
  accounting (**proposed** 93; tag matching then compares lowercased, like the D4 planner).
- **`this`** is the item the property belongs to: a page item, an embedded instance (G10, proposed 24), the holder of
  the group for a computed subproperty; an item that isn't of the property's type reads as empty (**proposed** 94).
- **`setFormula` validation**: ≤ 10,000 chars, no control characters but `\n` `\t`; any language version is stored
  (**proposed** 95). The stored and wire form of `StoredCode` here is `{"text":…,"v":1}` (`v` always written; database
  configs omit it at 1) (**proposed** 96).
- A value stored at a computed slot (an offline write ordered after the retype) is not shown: the computed entry keeps
  it as `PropertyEntry.storedAtSlot` (one entry per path; retyped away from Computed, the property reads it again)
  (**proposed** 97, revised by G50). `property.fillMissing` on a computed property writes nothing.
- `FormulaPreviewRequest` takes an `item: ItemRef?` (an instance for embedded types) instead of a page id (**proposed** 98).

**Measurements** (`ComputedScaleMeasurement`, `HIKI_MEASURE=1`, no SQL; 1k Subjects × 10k Assessments with
VISION's grade; a desktop shared with other load):

| | JVM | wasm (Node) |
|---|---|---|
| Subject view with the grade column, first evaluation (cold, hoisting) — target ≤ 200 ms / ≤ 600 ms | 474 ms | 332 ms |
| The same, without hoisting | 5.7 s | 21 s |
| Again with values cached | 9 ms | 11 ms |
| An Assessment's grade edited → every grade recomputed, view re-evaluated | 39 ms (median) | 88 ms |
| 10k-row Assessment view, without / with a computed column (`this.grade * 2`, first, then cached) | 42 / 62, 41 ms | 152 / 210, 178 ms |

The warm full recomputation (the edit row) is within target; the cold first evaluation includes JIT warm-up, the tag
index, completeness of 11k items and the hoisted filters (Gaps G49); on wasm it is within its 600 ms target.

---

## D6. Aggregations

### D6.1 Model (inside `ViewConfig`, D1)

```kotlin
@Serializable sealed interface FooterCell {
    @SerialName("preset") data class Preset(val kind: AggregateKind, val splitBy: FieldRef? = null) : FooterCell
    @SerialName("custom") data class Custom(val label: String, val formula: StoredCode) : FooterCell  // label 0..60
}
enum class AggregateKind { Count, CountEmpty, Sum, Average, Min, Max, Earliest, Latest }
@Serializable sealed interface GroupHeaderConfig {
    @SerialName("preview") data object Preview : GroupHeaderConfig           // the group page's preview properties
    @SerialName("none") data object None : GroupHeaderConfig
    @SerialName("fields") data class Fields(val fields: List<FieldRef>) : GroupHeaderConfig
}
```

Presets per field kind (the mockup's `aggPresets`): title → Count; number → Count, Count empty, Sum, Average, Min,
Max; date/dateTime → Count, Count empty, Earliest, Latest; others → Count, Count empty. A computed column offers the
presets of its result type.

### D6.2 Semantics

- **Over values, flattened**: a preset aggregates the values of the column over the rows (several per row in
  per-page mode with several instances), the mockup's rule; Count = present values; Count empty = empty + missing;
  Title Count = rows. Empties skipped; Average/Min/Max of nothing = empty ("–").
- **Split by** a select field of a source type: one line per choice (choice order) plus "no ‹name›", parts with no
  rows left out; each line the same preset over that part's rows.
- **Custom**: a formula with `rows` predefined (`Items` of the view's source types); `rows` are the **items** of
  the view (or of the group) (**proposed** (27): one per instance in both row modes; it is the only definition that
  doesn't change meaning with the row-mode toggle). Result: any value; errors show "Formula error" with the message.
- **Group footers** (`groupFooter`): the same cells over each group's rows.
- **Group headers**: label, count, and, when the group key is a page (`TagPage`, later links), the header values per
  `GroupHeaderConfig`: by default the group page's **preview properties**, computed ones included (**proposed** (28);
  VISION: preview properties are "meant for quick looks elsewhere"). The mockup's "written ⌀ · oral ⌀ · weight" line
  is hard-coded; with this rule it appears if Subject has computed `written`/`oral` properties marked as preview.
- Presets compile to the language (`rows.avg(it.grade)`, `rows.where(it.kind == "written").avg(it.grade)`) so there
  is one evaluator; `footerExample(view)` gives the Custom… starting formula (the mockup's).

### D6.3 API

```kotlin
data class FooterResult(val cells: Map<FieldKey, FooterValue>)
sealed interface FooterValue {
    data class Single(val kind: AggregateKind, val value: LangValue)
    data class Split(val kind: AggregateKind, val parts: List<Pair<String, LangValue>>)
    data class Custom(val label: String, val result: ComputedResult)
    data object None
}
data class GroupResult(val key: String, val label: String, val page: PageId?, val icon: String?, val count: Int,
                       val headerValues: List<Pair<String, CellValue>>, val footer: FooterResult?)
fun presetsFor(field: FieldRef, registry: TypeRegistry): List<AggregateKind>
fun footerExample(view: ViewConfig, field: FieldRef, registry: TypeRegistry): String
```

Part of `ViewResult` (D4). Changing a cell's footer is `database.set(View(slot, FooterCell(key)))` (D1); "Calculate"
→ None removes the entry.

**Tests:** each preset on numbers, dates, empties, multi-instance cells; split parts; custom with `rows` in table and
group footers; group headers with preview and computed values.

**Depends on:** D1, D3, D4, D8.

### D6.4 As built (2026-11-15, phase B)

**Done** (`AggregationsTest`, JVM and wasmJs) in `io.hiki.core.databases` (types, presets) and the D4 evaluation
(footers are part of `ViewResult` and `GroupResult`):

```kotlin
FooterResult(cells: Map<FieldKey, FooterValue>)       // only when view.footer; group footers when also view.groupFooter
FooterValue { Single(kind, value: LangValue); Split(kind, parts: List<FooterPart(label, choiceId?, value)>); Custom(label, result: ComputedResult); None }
ComputedResult { Value(LangValue); Error(message); NoFormula }      // shared with D5 later
presetsFor(field, registry): List<AggregateKind>      // "None"/"Calculate" is the UI's
footerExample(view, field, registry, sources, syntax = HIKI_SYNTAX): String
aggregate(kind, values: List<CellValue>): LangValue
```

- **Presets are computed over the cells, not compiled to the language** (**proposed** 55, deviating from D6.2's
  "compile to the language"): a preset aggregates exactly the values the column shows (flattened, several per row in
  per-page mode), with the language's own rules (empties skipped; Sum of nothing 0; Average/Min/Max/Earliest/Latest of
  nothing empty). Title Count = rows (pages). Count empty = empty and missing values.
- **Split by** a select: parts in choice order, only those with values, then "no ‹name›"; an item's part is its own
  select value (or that of the page item holding it).
- **Custom**: `rows` = the matching items (one per instance in both row modes, proposed 27), of the view or the group;
  `this` = the host; a formula error is `ComputedResult.Error`.
- **Group headers**: `Preview` = the group page's typed preview properties (`resolvePreview`; computed ones arrive with
  D5); `Fields(fields)` = those fields read on the group page; `None`. Only for page groups.

---

## D7. Edits through a database

All edits are **existing** kinds and planners (properties.md, operations.md); the database adds no write path.

| UI action | Plan |
|---|---|
| Edit a cell (text, number, date, checkbox, select) | `planSetValue(ref.pageId, ref.path, value, engine.pageRows(pageId))` (headers for virtual groups included). `ref` comes from `CellValue.ref`: for one value among several instances on a page, the instance's path + the slot. Select values by choice id. |
| Clear a cell | `allowsEmpty` → `value.set(empty)`; otherwise `value.delete` of the slot (the page becomes incomplete, shown, "Missing") — the mockup's rule. |
| Title / tags | `page.rename` / `planSetTags` |
| Computed cell | not editable; formula popover |
| Board drag to a column | the cell edit of the board's group field with that choice (or empty / refused when not `allowsEmpty`: snackbar "status can’t be empty", the mockup) |
| + New | `planNewPageForView` (below) |

### D7.1 "+ New"

VISION: a shortcut; the page gets the types and properties the query needs, equality values filled in; it doesn't
guarantee a match; it is a **subpage of the page holding the block**.

```kotlin
data class NewPagePlan(val pageId: PageId, val changes: List<Change>, val unmatched: List<Condition>)
suspend fun planNewPageForView(
    view: ViewConfig, checked: CheckedProgram, typeId: TypeId,      // the chosen source type (menu when several)
    host: Page, hostValues: PageValueTree, registry: TypeRegistry,
    presets: Map<FieldRef, PropertyValue> = emptyMap(),             // the board column's value
    newPageId: PageId, position: FractionalIndex,                    // after the host's last child
): NewPagePlan
```

One operation: `page.create(parent = host, title = "")` + `planNewPageOfTypes` (defaults) + for each top-level
conjunct of the query on `typeId`'s fields: `it.f == literal` / `== today()` / `== this.g` → `value.set` (resolved
against the host; numbers and dates converted); `"t" in it.tags()` → the tag via `planSetTags`; other conditions on a
field that `allowsEmpty` → `value.set(empty)` (the mockup adds the filtered property); computed fields skipped;
conditions it can't satisfy (`>`, `||`, text-only parts) are returned as `unmatched`. A board's column value comes in
`presets`. Instance-only types: the page implements the type itself (the mockup's `newTypes`). A host that is a
type description page has no subpages (properties.md T1): the new page is top-level (**proposed** (29)).

### D7.2 "Doesn't match this view"

The UI keeps the set of pages created or edited in this view until the view is left (`ViewRequest.keepVisible`,
device-local, never stored). For those the engine returns rows with `matches = false` and:

```kotlin
data class MatchExplanation(val reasons: List<MismatchReason>)
sealed interface MismatchReason {
    data class Incomplete(val issues: List<CompletenessIssue>) : MismatchReason
    data class ConditionFails(val conditionText: String, val range: SourceRange) : MismatchReason // the conjunct, printed
    data object NotInSource : MismatchReason      // no longer implements a source type
    data object Trashed : MismatchReason
}
```

`engine.explain(request, pageId)` gives the same for one page (tooltip "Doesn’t match: due after today").
**Built with D4** (phase B, see D4.7 "Kept rows"): `keepVisible`, `RowResult.matches/mismatch`, `MatchExplanation`
(plus `MismatchReason.LeftOut`, and `ConditionFails.condition`, the builder's condition), `engine.explain`.

**Sync:** as the underlying kinds (value conflict copies for text, last writer wins otherwise).
**Tests:** each edit kind through cell refs (incl. second instance on a page, virtual group headers, select ids);
board drag incl. refused empty; `planNewPageForView` for every conjunct form, `this`, tags, board preset, unmatched,
multi-type menu, description-page host; mismatch reasons.

**Depends on:** D2, D4; existing planners.

### D7.3 As built (2026-11-15)

**Done** (`ViewEditsTest` on JVM and wasmJs, `DatabaseEngineTest.newInAViewFillsTheQuerysValuesAndStaysVisibleUntilItMatches`).
D7.2 (kept rows, `MismatchReason`, `explain`) was built with D4 (`ViewEvaluator.explain`, `engine.explain`); this adds
the planners. No new change kinds, no migration: every edit is an existing kind. API in `io.hiki.core.databases`:

```kotlin
// + New (D7.1; the doc's `planNewPageForView`, named as ui-databases.md calls it)
newPageTypes(result: ViewResult, registry): List<TypeId>     // board: its group property's type; else the live sources
newPageParent(host: Page): PageId?                           // the host, null for a type description page (proposed 29)
suspend planNewInView(query: CheckedProgram?, typeId, host: Page, hostRows, registry, today, newPageId, position,
                      presets: Map<FieldRef, PropertyValue> = {}, title = "", newElementId = ElementId::generate): NewPagePlan
NewPagePlan(pageId, parentId, changes: List<Change>, filled: List<Conjunct>, unmatched: List<Conjunct>)
suspend DatabaseEngine.planNewInView(request: ViewRequest, typeId, presets = {}, title = "", newPageId = generate): NewPagePlan
                                     // checks the query, reads host and rows, places the page after the parent's last subpage
conditionOf(checked, conjunct, registry, sources): Condition?   // a top-level condition as a builder condition (text-only too)
propertyValueOf(value: LangValue, valueType): PropertyValue?     // a condition's value as a stored value of that kind
// Cells and boards
planCellEdit(cell: CellValue, value: PropertyValue?, registry, pageRows): List<Change>   // null clears (Empty or missing)
planBoardMove(pageId, boardProperty, to: ChoiceId?, registry, pageRows): BoardMove       // Move(changes, property, to) | Refused(name) | Unchanged
```

- **The UI's "+ New"**: `newPageTypes(result)` (one type: create at once; several: the menu); `engine.planNewInView(request,
  typeId, presets)` (a board column's New passes `FieldRef.Property(type, [boardProperty]) to Select(choice)` or
  `PropertyValue.Empty` for "No value"); submit `plan.changes` as **one operation** (`UndoGrouping.Separate`, host page's
  scope; undo deletes the page); add `plan.pageId` to `ViewRequest.keepVisible`; a table opens its title for editing (a
  later `page.rename`, its own step).
- **What it fills** (each condition read with `conditionOf`): `it.f == v` (literal, `today()`, `date(…)`, `this.g` read
  on the host; numbers as their shortest decimal, a date for a Date-Time as midnight UTC, select labels exactly);
  `it.f == null` → the explicit empty where allowed (replacing a default); `"t" in it.tags()` and `this.g in it.tags()`
  → tags (`planSetTags`); `it.title() == "x"` → the title unless one is given; any other condition on a field of the
  type that may be empty and has no value or default → the explicit empty (ui-databases.md proposed 12). Group
  subproperties get their header (`planSetValue`). Presets win. Not filled, reported in `unmatched`: other operators,
  `||`/`!`/formula parts, fields of other source types, fields through a type-valued property (`review.due`: the new
  page has no instance), a "this page" value the host lacks (**proposed** 63). `filled`/`unmatched` are informational:
  the view's evaluation decides the "Doesn't match this view" marker.
- **"No value" on a board for a required select**: no value at all, not even the type's default; the page is
  incomplete and kept visible (**proposed** 64).
- **Cell edits**: `planCellEdit` with the `CellValue` of `RowResult.cells` (its `ref` is the instance's slot for a
  second instance on a page; virtual group headers added); unchanged values write nothing (**proposed** 65); title and
  tags stay `page.rename` / `planSetTags`; computed cells have no `ref` (nothing planned).
- **Board drags**: `planBoardMove` with `ViewResult.boardProperty`; `Refused(name)` → snackbar "‹name› can’t be empty".
- The tooltip's words ("status is not Done") come from `MismatchReason.ConditionFails.condition` (the builder's
  `Condition`, printed with the UI's operator words) or its `conditionText`; `Incomplete.issues` give "incomplete".

---

## D8. The property catalogue of a view

### D8.1 Field references

```kotlin
@Serializable sealed interface FieldRef {
    @SerialName("title") data object Title : FieldRef
    @SerialName("tags") data object Tags : FieldRef
    /** A property of source type [typeId]; [path] goes from it through Group subproperties and type-valued
     *  properties (`ka.num`, `review.due`). [holder]: only instances of [typeId] held at this property chain from a
     *  page root (the mockup's "only “review”"); null = every instance. */
    @SerialName("property") data class Property(val typeId: TypeId, val path: List<PropertyId>,
                                               val holder: List<PropertyId>? = null) : FieldRef
    /** Shareable properties with the same share key and name on several source types: one column. */
    @SerialName("shared") data class Shared(val shareKey: String, val name: String) : FieldRef
}
typealias FieldKey = String   // FieldRef's canonical string, the key of columns and footer maps
```

Ids only, so renames never touch a config (D12). A path through a list (`[Deadline]`) gives several values per cell.

### D8.2 The catalogue

```kotlin
data class PropertyCatalogue(val groups: List<CatalogueGroup>)
data class CatalogueGroup(val label: String, val typeId: TypeId?, val icon: String?, val entries: List<CatalogueEntry>)
data class CatalogueEntry(val field: FieldRef, val label: ColumnLabel, val kind: LangType,
                          val computed: Boolean, val nested: Boolean, val holderName: String?)
data class ColumnLabel(val name: String, val typeChip: String?)   // "due" + "Book" when ambiguous
fun propertyCatalogue(sources: List<TypeId>, registry: TypeRegistry, holders: Map<TypeId, Set<List<PropertyId>>>): PropertyCatalogue
fun defaultColumns(sources: List<TypeId>, registry: TypeRegistry): Map<FieldKey, ColumnConfig>
fun columnLabel(field: FieldRef, sources: List<TypeId>, registry: TypeRegistry): ColumnLabel
```

- Groups (the mockup's "Hidden" list): **Page** (Title, Tags), then per source type its `liveDefinitions`
  (subproperties as `ka.num`), computed ones marked fx, the fields of its type-valued properties (`review.due`), and
  for a type that occurs as embedded instances the per-holder entries ("due · only “review”"), from the index
  (`holders`: which property chains hold instances of the type, D4).
- **Ambiguity labels**: a name that occurs on two source types and is not shared shows a type chip
  (`due [Book]`, `due [Task]`); shared ones (same share key, both shareable) are one `Shared` column without a chip
  (**proposed** (30)).
- **Default columns** of a new view: Title + the source types' preview properties (`PropertyDefinition.preview`,
  nested ones included), widths by kind (number 110, others 140, title 260), the mockup's `previewColumns`. Adding a
  source type adds its preview columns; removing one drops its columns, conditions and sorts (the mockup's
  `syncColumnsToTypes`; the query edit prints new code).
- A column whose property was deleted stays in the config and shows "grade (removed)" with no values; the catalogue
  offers "Remove column" (**proposed** (31)).

**Tests:** catalogue for the mockup's data (Book/Task/Deadline with review/shipping, Subject with computed grade);
ambiguity and sharing; nested Group and type paths; deleted property columns.

**As built (2026-11-15), done** (`PropertyCatalogueTest`): the API above, plus `ColumnLabel.removed` (proposed 31),
`widthFor(valueType)`, `TITLE_COLUMN_WIDTH = 260`, `CatalogueEntry.kind` from `LangSchema.typeOf`. Fields: top-level
properties, Group subproperties (`ka.num`; the Group itself is a container, not a column), and **one level** of a
type-valued property's fields (`review.due`; deeper embeddings appear through their own type as a source, **proposed**
54). Per-holder entries come from the `holders` argument (D4's index will provide it; until then the UI passes none).
`computed` is always false until D5. `FieldKey` strings: `title`, `tags`, `p:<typeId>:<id>.<id>[@<holder ids>]`,
`s:<shareKey>:<name>` (`parseFieldKey`).

**Depends on:** properties registry, D4 (holders).

---

## D9. Embedded references in block text ✓ (backend, 2026-11-15; D9.3)

VISION: a property of another page as a live inline chip ("Physics · grade 2.3"), referenced by page id; an inline
formula in the same language.

### D9.1 Storage: plain-text inline formulas (decided 2026-11-15)

**User decision:** `[…](…)` is for text that links somewhere, not for values. **Both embeds are inline formulas** in
the block text, readable as plain text:

| Embed | Stored text |
|---|---|
| Property of a page (inserted with **`/link-property`**) | `{= "Physics grade: " + page("<pageId>").getProperty("<propertyId>") }` (the optional string is what the user typed as its label) |
| Inline formula (typed with `{=`) | `{= pages(Subject).where("school" in it.tags()).avg(it.grade) }` |

- **Decided 2026-11-15: built-ins are methods, properties are fields.** `page(id)` returns one page; `.id()` its stable
  id; `.title()` its title; `.tags()` its tags; `.getProperty(propertyId, …)` a property's value by id (nested paths: one id
  per level, `getProperty("<reviewId>", "<dueId>")`, decided). User properties are `it.grade`, so built-ins can never clash with a property name, and no name has to
  be reserved.
- Embeds reference page and property **by id**, so renames never break them and they need no rewriting. The chip shows
  the current names; autocomplete inserts the ids.
- Inline formulas typed by hand use names (`it.grade`); renames rewrite them (D12, G20).
- The formula's `this` is the page holding the block. Own (ad-hoc) properties are embeddable by name (no id;
  **proposed** (33, rewritten): their formulas are not rewritten on rename).
- Export: the `{= … }` text is exported as is (plain text, readable); an export option may substitute current values.

### D9.2 Editor-side parsing and editing

- `InlineParser` recognises `{= … }` spans (the code is tokenised by the language core to find the closing `}`,
  so strings and blocks inside may contain braces).
- **Atomic chips** (**proposed** (34), a deviation from "the active block shows raw Markdown"): `hiki:value` and
  inline formulas render as chips also in the active block; Backspace deletes the whole chip; editing goes through
  the chip's popover (Edit formula), not the raw text.
- **Typing**: **`/link-property`** (slash menu) opens a page picker, then that page's properties (the mockup's
  two-step `[[Physics.` menu), then an optional label; it inserts the formula above. `{=` opens the code field (single-line, `this` = the host page) in a popover;
  Done inserts the formula (Gaps G9: the mockup has no creation flow for inline formulas).
- **Clicking**: a value chip of an editable property edits it in place on the source page (`planSetValue`, one
  operation, recorded in the host page's undo scope); a computed value or a formula opens the formula popover
  ("Open Physics" / Edit).
- **Live values**: ~~`engine.observeEmbeds(hostPageId, refs)`~~ built as one flow per formula,
  `engine.observeInlineFormula(InlineFormulaRequest(hostPageId, code))` (D9.3).

**Sync / rename-safety:** links are ordinary block text (last writer wins per block, conflict copies). Renaming a page,
type or property changes nothing stored. A deleted page or property shows a broken chip with the stored label.

**Tests:** parser round trip for the new targets (escaping, base64url), unknown kinds, rename safety (rename page and
property, chip shows new names), editor atomicity, embed values update on edits.

**Depends on:** D3, D4, D12; editor (InlineParser, menus).

### D9.3 As built (2026-11-15) ✓

**Done** (backend and the editor's pure logic; the chips, the code field popover and the `/link-property` pickers are
app UI, not built). Tests: `InlineFormulasTest`, `InlineFormulaEvaluationTest`, `TextJoinAndRangesTest`,
`RenameFollowUpTest`, `FormulaRewriteTest` (core, JVM and wasm), `InlineFormulaEngineTest`, `FormulaRenameRaceTest`
(storage).

**Parsing** (`InlineParser`, core `markdown`): a new `InlineStyle.Formula` span, `raw` = `{= … }`, `content` = the code as
written (spaces included). The code is lexed by the language (`inlineFormulaClose`) up to the `}` that closes it, so a
`}` in a text literal, a quoted name, a comment or a `{ … }` block doesn't end it. Like code spans and page links it is
opaque (no formatting, links or escapes inside); of overlapping opaque spans the one that starts first wins
(`` `{= x }` `` is code, `{= "`" }` a formula, `[a {= 1 }](hiki:page/…)` a link). Not a formula, so text: unclosed code,
blank code (`{= }`), `\{=` (`{` is escapable now), anything in code blocks and dividers (**proposed** 84). A comment runs
to the line's end, so `{= 1 // x }` is unclosed. `DisplayProjection` keeps the formula's text whole under one
`DisplaySpan(Formula)` (the editor draws the chip over it); "clear formatting" never removes its markers; the slash
menu and `[[` don't open inside one (`InlineMenus`).

**The editor's API** (`io.hiki.core.embeds.InlineFormulas`, pure, raw offsets):

```kotlin
InlineFormulas.of(text): List<InlineFormula(raw: TextRange, code: TextRange, source: String)>
InlineFormulas.runs(text): List<BlockRun>                       // Text(range) | Formula(formula), covering the text
InlineFormulas.at(text, offset) / isInside(text, offset)        // the chip strictly around an offset
InlineFormulas.formulaText(code) = "{= code }"
// {= (D9.2): typed "=" after "{" → open the code field (this = host page); Done → insert; chip's Edit → replace
InlineFormulas.openedBy(before, after, caret): Int?            // offset of "{", or null (code, link, formula, escape)
InlineFormulas.insert(text, open, caret, code): TextWithSelection   // blank code just removes the "{="
InlineFormulas.replace(text, formula, code): TextWithSelection
// atomic chips (proposed 34)
InlineFormulas.deleteBackward(text, caret) / deleteForward(text, caret): TextWithSelection?   // null: ordinary key
InlineFormulas.snapCaret(text, offset, forward): Int
InlineFormulas.snapSelection(text, start, end): TextWithSelection
// /link-property (D9.1): page → property (one id per level) → optional label
InlineFormulas.linkableProperties(registry, pageTypes): List<LinkableProperty(typeId, path, names, valueType)>
InlineFormulas.linkPropertyText(label, pageId, path) / linkPropertyCode(label, pageId, path)
InlineFormulas.linkedPropertyOf(code): LinkedProperty(label, pageId, path)?   // null: any other formula (fx chip)
// search and export
InlineFormulas.searchText(code); InlineFormulas.export(text, valueOf = null)
```

The `/link-property` entry itself is the app's (`AppSlashCommand`, like `/database`), as are the pickers. A label can't
hold `"` (text literals have no escapes): it becomes `”`, line breaks spaces (**proposed** 81). The form
`"label" + page(…).getProperty(…)` needed `+` to join text with any value (**proposed** 80).

**Evaluation** (core `InlineFormulaEvaluator`, storage `DatabaseEngine`):

```kotlin
fun DatabaseEngine.observeInlineFormula(request: InlineFormulaRequest): Flow<InlineFormulaResult>   // one per chip
suspend fun DatabaseEngine.evaluateInlineFormula(request: InlineFormulaRequest): InlineFormulaResult
data class InlineFormulaRequest(val hostPageId: PageId, val code: String)
data class InlineFormulaResult(request, state: InlineFormulaState, linked: LinkedValue?, dependencies)
InlineFormulaState = Value(value: LangValue, display: String) | Error(diagnostic) | Failed(message)   // display: "–" if empty
LinkedValue(label, pageId, pageTitle?, propertyName?, state: CellState, ref: ValueRef?, broken)
```

Checked with `FormulaPlace.InlineFormula`, `this` = the host page (its active types). A linked chip's `state` is the
value alone (no label); `ref` is set when it can be edited in place with the D7 planners (a property of a type the page
implements, through groups only; not inside an instance or a list); `broken` when the page is gone or trashed or the
property removed (then `pageTitle` is null and the chip shows the stored label). Dependencies as for views: the host,
the pages named by id, the types read, `today()`; block text edits never re-evaluate a chip (proposed 59).

**Renames** (G20): hand-written inline formulas use names and are rewritten by a rename in the same operation
(`planInlineFormulaRewrites(store.loadInlineFormulaBlocks(), before, renames)`, wired into the type editor's
`formulaRewrites`); `/link-property` embeds use ids and never change. All rewrites are `formula.rewrite`
compare-and-sets (D12.4).

**Search** (proposed 81): a linked property by its label only (never its ids; no label: nothing), any other formula by
its code as written; values are not searched (live). **Export** (G18): `{= … }` as is; `InlineFormulas.export(text,
valueOf)` substitutes values for the export option. **`#tag` typing** (app `TagTyping`) should also skip
`InlineFormulas.isInside` (G41).

---

## D10. Undo grouping

VISION: undo covers everything in a database, the settings dialog's Done as one step; it follows from every change
being an operation and the config being block content.

| Interaction | Operations | Undo group |
|---|---|---|
| Settings dialog: edits live on a **draft** (`ViewRequest.view` = draft, the table updates), Cancel/Esc drops it | Done: `diffViewConfig(opened, draft, slot)` → the `database.set` / `savedView.set` changes of the fields that differ, **one operation** | `Separate` (one step) |
| Filter popover from the table (add + set value) | the same, from the popover's open to its close | `Separate` |
| Cell edit, board drag, + New, footer cell, Custom… Done, add/duplicate/remove view, save/insert saved view, rename view | one operation each | `Separate` |
| Column resize, column reorder, block height drag | one change at drag end | `Separate` |
| Formula typing in the type editor (applies while it works) | `property.setFormula` debounced (500 ms idle, blur, before undo: the text-edit rules of operations.md §3) | **new** `UndoGrouping.Editing(key = "formula:<propertyId>", atMillis, sinceMillis)`: joins the previous group like `Typing` (1 s window). Generalises `TitleTyping` (**proposed** (35)) |
| Title typed right after + New | `page.rename` | its own step (the mockup) |

```kotlin
fun diffViewConfig(opened: ViewConfig, edited: ViewConfig, target: ViewTarget): List<Change>   // ViewTarget: Block(blockId, slotId) | Saved(savedViewId)
fun diffBlockHeight(opened: BlockHeight, edited: BlockHeight, blockId: BlockId): List<Change>
```

- **Remote changes while the dialog is open** survive Done: the diff is against the config **as opened**, so only the
  fields the user touched are written (field-level, D1); a field both changed is ours (later in server order).
- **Scope**: everything done inside a database block is recorded in `UndoScope.OnPage(hostPageId)`, also edits of
  other pages' values (**proposed** (36); the user is on the host page when pressing Ctrl+Z). Formula edits are in the
  type editor's scope.
- **Undo conflicts**: `database.set` / `savedView.set` preconditions ("field still ours") report a new
  `ConflictAspect.View`; the existing dialog ("Changed on another device since your edit. Undo anyway?") applies.
- **Limits**: a settings diff has at most a few hundred changes (D1 limits), within one operation's 500.

**Tests:** dialog Done = one group, Cancel = no operation; remote field change during the dialog survives; formula
typing coalesces and splits after 1 s; drag ends produce one change; `ConflictAspect.View` conflicts and Undo anyway.

**Depends on:** D1, D11, operations.md undo.

### D10.1 As built (2026-11-15)

**Done** (`DatabaseUndoTest` on JVM and wasmJs; `UndoManagerTest` unchanged and green). No wire kinds (`Editing` is
local). API:

```kotlin
// core io.hiki.core.operations
UndoGrouping.Editing(key: String, atMillis: Long, sinceMillis: Long = atMillis, untilBroken: Boolean = false)
UndoManager.recordLocal(scope, submitted, grouping, caretBefore = null, caretAfter = null, label: String? = null)
UndoGroup.label;  UndoOutcome.Done(operationIds, caret, droppedChanges, label: String? = null)
ConflictAspect.View                                                   // built with D1 (DatabaseFieldIs precondition)
// core io.hiki.core.databases
diffViewConfig(blockId, slotId, opened: ViewConfig, edited: ViewConfig): List<Change.DatabaseSet>   // built with D1
diffBlockHeight(blockId, opened: BlockHeight, edited: BlockHeight): List<Change.DatabaseSet>
```

- **Settings dialog**: the UI keeps the draft (`ViewRequest.view = draft`, the table follows it) and the height it
  opened with; **Done** submits `diffViewConfig(block, slot, opened, draft) + diffBlockHeight(block, openedHeight,
  draftHeight)` as one operation (`Separate`, label e.g. "Database settings (By subject)"), nothing if both are empty;
  **Cancel** submits nothing. The filter popover, a column drag (resize, reorder) and the height handle do the same at
  their end (one change for a drag). Fields another device changed while the dialog was open survive (only differing
  fields are written); undoing Done after another device changed one of *our* fields is an `UndoConflict` with
  `ConflictAspect.View`, and **Undo anyway** (`force`) restores it; redo brings the other device's value back.
- **`Editing`** joins the open group with the same `key` like `Typing` (within `typingGroupWindowMillis` = 1 s of the
  previous save's last keystroke). With **`untilBroken = true`** it joins regardless of time until
  `breakTypingGroup(scope)` (the field loses focus) or another change in the scope: one focus session = one undo step,
  as ui-types.md "Saving while valid" proposes (**proposed** 66: both are offered; the type editor uses `untilBroken`,
  D10's 1 s window remains for fields that want it). Key for formulas: `"formula:<propertyId>"`; scope: the type
  editor's (`UndoScope.Workspace`). `property.setFormula` itself is D5 (not built): Gaps G28.
- **Step labels** (**proposed** 67): `recordLocal(…, label)` names a step for "Undone: Edit grade" / "Redone: …"
  (ui-databases.md "Undo and redo"); a joined group keeps its first label, the mirror group keeps it, and
  `UndoOutcome.Done.label` returns it. Optional: callers that pass none get `null`.
- **`ViewTarget.Saved`** (the diff onto `savedView.set`) waits for D11 (Gaps G27); `diffViewConfig` targets block slots.

---

## D11. Saved views

VISION: saved views are shared, named definitions; a block shows one with `this page` bound to its host; change it
once and every page using it updates; type templates can contain one (later).

### D11.1 Model

A sixth synced row kind (`EntityKind.SavedView`, storage name `savedView`):

```kotlin
@Serializable @SerialName("savedView")
data class SavedView(val id: SavedViewId, val view: ViewConfig, override val deleted: Boolean = false) : Row
```

```sql
CREATE TABLE saved_views(id TEXT PRIMARY KEY NOT NULL, config TEXT NOT NULL, deleted INTEGER NOT NULL DEFAULT 0)
```

Its name is `view.name`. A block refers to it by id (`ViewSlot.Saved`). Block-level things stay per block: height,
the active tab (device-local), the slot's position.

### D11.2 Operations

| `kind` | Fields | Inverse | Precondition |
|---|---|---|---|
| `savedView.create` | `savedViewId, view` | `savedView.delete` | none |
| `savedView.set` | `savedViewId, field: ViewField, value?` | set back | field still ours |
| `savedView.delete` / `restore` | `savedViewId` | restore / delete | deleted state |

| UI action (mockup) | Plan, one operation |
|---|---|
| Save as reusable view… | `savedView.create(id, local view with the new name)` + `database.set(Slot(slot) = Saved(id, same position))` |
| Insert saved view (+ next to the tabs) | `database.set(Slot(new) = Saved(id))` |
| Remove from this page ("stays saved") | `database.set(SlotDeleted)` |
| Duplicate as a page view | `database.set(Slot(new) = Local(copy))` |
| Edit (settings dialog, rename, footer, columns) | `savedView.set` (D10's diff with `ViewTarget.Saved`) |
| Delete the saved view (no UI in the mockup: Gaps G2) | `savedView.delete`; blocks keep their refs |

### D11.3 Reads

```kotlin
suspend fun SqliteHikiStore.loadSavedViews(): List<SavedView>                   // live, by name
suspend fun SqliteHikiStore.savedViewUsage(id: SavedViewId): List<SavedViewUse>  // SavedViewUse(blockId, pageId, pageTitle)
```

"Used on N pages" scans live database blocks of live pages for the id (`text LIKE '```hiki-database%' AND
instr(text, ?) > 0`): ~50 ms at 200k blocks, run when the menu or dialog opens (**proposed** (37): no derived table,
as properties.md §5.3; add one if measured too slow).

### D11.4 Semantics

- A block slot whose saved view is **deleted** shows "Saved view “Class tests” was deleted" with **Restore** and
  **Remove from this page** (**proposed** (38)): deleting is one cheap, undoable, offline-safe change; nothing on
  other pages is rewritten.
- `this` binds to each block's host page at evaluation (D2.3); a host lacking the property gets `unboundThis`.
- `page.copyBlocks` (type duplication) and later templates copy `Saved` refs as they are: the copy uses the same saved
  view.

### D11.5 Sync

Per field last writer wins (`savedView.set`), like a block's config. Two devices editing different fields of the same
saved view both survive; the same field: the later wins, no copy. Delete vs edit: the edit lands on the tombstone.
A block config on device A referencing a saved view device B deleted: the placeholder above. Snapshot: a
`{"savedView":…}` line after the previews; `end` gains `savedViewCount`.

**Tests:** kinds (apply, validation, inverse, golden JSON); save-as/insert/remove/duplicate planners with undo;
usage scan; deleted placeholder; race tests (two edits, delete vs edit, insert vs delete); snapshot and migration;
convergence simulation with saved views.

**Depends on:** D1, D10, D12.

### D11.6 As built (2026-11-15, phase C)

**Done** (`SavedViewTest` on JVM and wasmJs, golden JSON in `DatabaseGoldenJson`, `SavedViewStoreTest`, `MigrationTest`,
`SavedViewSyncTest`, `SavedViewRaceTest`, `RandomChanges` and the convergence simulation generate saved views, saved
slots and every `savedView.*` kind). `OPS_VERSION` 11, client migration 11, server schema 8. API in `io.hiki.core.databases` (+ `SqliteHikiStore`):

```kotlin
// model (io.hiki.core.model): SavedView(id: SavedViewId, config: String, deleted) : Row; .view: ViewConfig? (null = unreadable)
// EntityKind.SavedView ("savedView"); table saved_views(id, config, deleted); SharedSchema.savedViewsM7
SavedViewId.generate(); parseSavedViewConfig(text): ViewConfig?; renderSavedViewConfig(view): String; savedViewName(text): String?
Change.SavedViewCreate(savedViewId, view: JsonElement)        // "savedView.create"; the ViewConfig as canonical JSON (savedViewValue)
Change.SavedViewSet(savedViewId, field: ViewField, value: JsonElement?)   // "savedView.set"; null only for Column/FooterCell
Change.SavedViewDelete(savedViewId); Change.SavedViewRestore(savedViewId)
UndoPrecondition.SavedViewFieldIs(id, field, value) → ConflictAspect.View; SavedViewDeletedIs(id, deleted) → DeletedState
RowReader.savedView(id): SavedView?
// shared with database.set: viewFieldValue(view, field), validateViewFieldValue(field, value), viewWithField(view, field, value), ViewField.isMapEntry

// planners (each list = one operation, one undo step)
planCreateSavedView(id, view): Change.SavedViewCreate
planSaveAsReusableView(blockId, config, slotId, newSavedViewId, name): List<Change>   // create + Slot(slot) = Saved(id, same position); [] if not local / bad name
planInsertSavedView(blockId, config, savedViewId, newSlotId): Change.DatabaseSet      // "Insert saved view ▸"
planEditSavedView(savedViewId, opened, edited): List<Change.SavedViewSet>           // D10's diff for a saved view (settings Done, columns, footer)
planRenameSavedView(savedViewId, name); planDeleteSavedView(id); planRestoreSavedView(id)
planRemoveSlot(blockId, slotId)                       // "Remove from this page" (stays saved), also the placeholder's Remove
planDuplicateView(blockId, config, slotId, newSlotId, savedView = view)            // "Duplicate as a page view"
planSavedViewFormulaRewrites(savedViews, before, renames): SiteRewritePlan   // D12 + G23 for saved views (formula.rewrite, D12.4)

// what a block shows
savedViewState(row: SavedView?): SavedViewState { Live(view) | Deleted(name?) | Unreadable(name?) | Missing }
resolveSlots(config, savedViews: Map<SavedViewId, SavedView>): List<ResolvedSlot(slotId, slot, view?, saved: SavedViewState?)>
savedViewRefs(config): Set<SavedViewId>; isSavedViewInBlock(config, id)               // "already here"

// where it is used, the manage dialog, search
SavedViewUse(blockId, pageId, pageTitle, descriptionOf: TypeId?)
SavedViewSummary(id, name, kind?, deleted, readable, uses) { pageCount; pages }      // "Used on N pages", the pages using it
collectSavedViewUses(blocks, pages): Map<SavedViewId, List<SavedViewUse>>; summarizeSavedViews(rows, uses, includeDeleted)
searchSavedViews(summaries, query, limit = 20)
SqliteHikiStore.loadSavedViews(includeDeleted = false): List<SavedViewSummary>      // the dialog and the Insert submenu, with usage
SqliteHikiStore.loadSavedView(id): SavedView?; loadSavedViews(ids): Map<SavedViewId, SavedView>   // for resolveSlots
SqliteHikiStore.savedViewUsage(id): List<SavedViewUse>; searchSavedViews(query, limit); loadAllSavedViews()
```

- **Stored as text** (**proposed** 68): the row keeps the view's canonical JSON as a string, parsed on read with D1's
  strict codec, like a block's text. A config with fields this build doesn't know is unreadable: its sets are accepted
  no-ops, it is never rewritten (nothing dropped, proposal 51), the block shows "Update Hiki"
  (`SavedViewState.Unreadable`, with the name read leniently). `savedView.create` carries the view as JSON and is
  strict (`malformed` on an unknown field), like `database.set`.
- **Apply**: create needs a new id (`alreadyExists`); set/delete/restore need an existing one (`notFound`: a device
  only names a saved view it has seen, so server order always has the create first); values are validated on their
  own first (`malformed`), the result is limited to 64 KiB; a set lands on a deleted saved view (restore brings it back
  edited); a write that changes nothing writes nothing. Undo of a create is a delete (a tombstone, like `type.create`).
- **Placeholders** (D11.4): `Deleted` (Restore = `planRestoreSavedView`, Remove = `planRemoveSlot`) and, **proposed**
  69, `Missing` for a saved slot whose saved view doesn't exist here (a block pasted from another workspace; also a
  `database.set` of a saved slot is never rejected for an unknown id): the same placeholder without Restore.
- **"Used on N pages"** (proposal 37): one scan of the live database blocks (`LIKE '```hiki-database%'`, plus `instr`
  of the id for one view), parsed; a use is a live `Saved` slot in a live block on a visible page (not in the trash, no
  trashed ancestor). N counts distinct pages. A type description page counts, flagged with `descriptionOf`
  (**proposed** 70: it opens the type editor).
- **Search** (G2, Ctrl+K): `searchSavedViews` matches live names, case-insensitive substring, prefix matches first
  (**proposed** 71: in memory over the list; saved views are few). Not wired into `PageSearch` (the UI merges the rows).
- **Renames** (D12, G23): `planSavedViewFormulaRewrites` rewrites saved views' queries and custom footers (deleted ones
  too) with no host types: `this.f` resolves by name among all types (D2.7). Since the D9/G23 merge these are
  `formula.rewrite`s on `SavedViewFormulaTarget.Query(savedViewId)` / `.FooterFormula(savedViewId, key)` (D12.4:
  compare-and-sets, `savedViewFormulaSites`), not whole-field `savedView.set`s, so a concurrent edit is never
  overwritten; the engine's rename follow-up looks at every saved view (they are few; not in the reference index). The
  app must add its changes to the rename's operation next to `planFormulaRewrites` (the store gives
  `loadAllSavedViews()`).
- **Save as reusable view** keeps the slot id and position (the block's active view stays) and replaces the slot as a
  whole (`database.set(Slot)`); its undo brings the local view back and leaves the saved view deleted.
- Not built: Type templates containing a saved view (later, with templates); D4's `observeBlock` resolving saved
  slots (D4 can call `resolveSlots`); a reactive "saved views changed" flow (the UI re-reads on `StoreEvent`s).
- Verified 2026-11-15 (with G21): core 518 tests on JVM and 518 on wasmJs, storage 51, server 82 including the
  200-seed convergence simulation (253 saved-view changes, 530 database blocks committed; the 5,000-seed run was not
  repeated). The app compiles (JVM); app tests not run.

---

## D12. Formulas across schema changes

> **Decided 2026-11-15 (G20): plain text everywhere.** Every formula and query (computed properties, view queries,
> footer formulas, inline formulas) is stored as the **plain text the user wrote**, with property and type names.
> `StoredCode`'s `refs` below is **not stored**: it becomes a derived, per-device **reference index** (formula → the
> type/property/choice ids its names resolved to when last checked). Renaming a type, property or choice **rewrites
> the text** of every formula that references it, in the same operation (one undo step); the index finds them.
> Embeds already reference by id (`page(id).getProperty(id, …)`, D9.1) and need no rewrite. Read §D12.1 with that
> substitution: the id ranges are computed, not persisted. Sync: a rename and a concurrent formula edit on another
> device can race; the rewrite is re-run against the incoming text on rebase (the index is rebuilt), and a name that no
> longer resolves shows the usual "Unknown property" error.

### D12.1 Stored form: the text plus a reference table

Formulas and queries are stored **by id**, displayed **by name**, without losing the user's layout and comments:

```kotlin
@Serializable
data class StoredCode(
    val v: Int = LANGUAGE_VERSION,
    val text: String,                  // the source as written, names as they were when saved
    val refs: List<CodeRef>,           // sorted, non-overlapping ranges of `text`
)
@Serializable data class CodeRef(val start: Int, val end: Int, val target: RefTarget)
@Serializable sealed interface RefTarget {
    @SerialName("t") data class Type(val typeId: TypeId) : RefTarget
    @SerialName("p") data class Property(val propertyId: PropertyId) : RefTarget          // one name segment
    @SerialName("c") data class Choice(val propertyId: PropertyId, val choiceId: ChoiceId) : RefTarget  // a "text" literal compared with a select
}
```

- **Saving** (`encodeCode(text, checked)`): the checker records what each name token resolved to; every type name,
  property name and select literal gets a ref. Only code without errors is saved (the type editor keeps a broken
  draft unsaved; the settings dialog doesn't apply a broken text; D10).
- **Loading** (`displayCode(stored, registry): String`): replaces each ref's range with the target's **current** name
  (choice: its current label, quoted), from the last ref to the first, so ranges stay valid. If the current name is
  ambiguous where it stands (two source types now have a `due`), it is qualified (`it.Book.due`). The result is parsed
  and checked like typed text; the UI never sees ids.
- **Round trip**: `encodeCode(displayCode(s), check(displayCode(s))) == s` up to range shifts from renames (property
  test with random renames).

**Proposed** (39): text + refs rather than a stored AST (which loses comments and layout, and the type editor shows
formulas as written) or ids spliced into the text (which would need an escape that string literals could contain).

### D12.2 When the schema changes

| Change | Effect | Where it shows |
|---|---|---|
| Rename a type, property or choice | nothing stored changes; every formula and query displays the new name | everywhere, at once |
| Delete a property / type (soft) | the ref still resolves to the deleted definition: display shows its last name, the checker errors "“grade” was removed from Assessment" at that range | type editor (field error + an error marker on the computed property row; the type's "Used by"/overview shows "1 formula error"), cells `CellState.Error` ("Formula error", message on click), footer "Formula error", database block: an error banner "This view's query has an error" + **Fix in settings** with the message at the range, rows not shown (**proposed** (40)) |
| Restore it | the error disappears (refs never changed) | |
| Retype a property | the checker re-checks: a type error where the new type doesn't fit (`avg` of Text) | as above |
| A choice deleted | the select literal's ref fails: "“oral” isn’t a choice of kind any more" | as above |
| Two types get the same name (sync; T6 prevents it locally) | display shows the name; the checker reports "Two types are called Book" | as above (Gaps G12) |

The registry epoch (D4) re-checks every live query and formula after each schema change; nothing is rewritten in
storage, so undoing the schema change fixes the formulas.

**Tests:** encode/display for each ref kind, comments and layout kept, renames, qualification on ambiguity, deleted
and restored targets, retype errors, choice relabel/delete, random round trips.

**Depends on:** D3.

### D12.3 As built (2026-11-15, G20)

**Done** (pure part; `RenameRewriteTest`). Stored code is `StoredCode(text, v = LANGUAGE_VERSION)` (JSON
`{"text":"…"}`, `v` omitted at 1). No ids are stored.

```kotlin
CheckedProgram.references: List<CodeReference(range, target: RefTarget, receiverTypes)>  // the per-formula reference index
SchemaRename { TypeRenamed(typeId, name); PropertyRenamed(propertyId, name); ChoiceRelabelled(propertyId, choiceId, label) }
schemaRenamesOf(changes: List<Change>, before: TypeRegistry): List<SchemaRename>   // type.rename, property.rename(WithValues),
                                                                                   // relabelled choices in property.setValueType
rewriteForRenames(text, context /* schema BEFORE the renames */, renames): FormulaRewrite(text, changed, complete, unwritable)
planFormulaRewrites(…)   // D1: the database.set changes for every database block's query and footer formulas (see D1.7)
```

- Only resolved names change; layout and comments stay. A new name that isn't a plain word is written quoted
  (`` it.`due date` ``). A property renamed to a name that another type of the same receiver has gets qualified
  (`it.Book.done`). A choice relabel rewrites the literals compared with that select; a label with a quote can't be
  written (`unwritable`, left as is).
- Code with an error is rewritten **up to the error** (the checker's references so far), `complete = false`
  (**proposed** 50): rewriting by name alone could change a different thing with the same name.
- Embeds (`page(id).getProperty(id, …)`) are ids and never rewritten.
- **Inline formulas** in block text (D9) are rewritten since D9.3 (`planInlineFormulaRewrites`); **computed formulas**
  (D5, `property.setFormula`) plug in through `FormulaSite` (D12.4). The per-device reference index is built (D12.4,
  `FormulaReferenceIndex`); the type editor's rename still hands every database and inline-formula block to the
  planners (fine at the D11.3 scan cost), the engine's follow-up asks the index.
- A renamed **shareable** property changes `FieldRef.Shared`'s name key; its columns, footers, splits and group header
  fields follow since D12.5 (G22).
- **After a sync race (phase B, done; `RenameFollowUpTest`, `DatabaseEngineTest`)**: `pulledRenames(pulled, current)`
  reads the renames from a rebase's pulled writes (G17) and the registry before them; `planRenameFollowUps(blocks,
  current, renames)` rewrites, against that older schema, every query and Custom footer formula of the database blocks
  the rebase wrote (pulled or re-applied) **that has an error now**, and keeps the rewrite only if it then checks. The
  engine submits these as one operation (not undoable, like other sync fix-ups). A formula that checks is never
  touched, so every device writes the same text (**proposed** 61). G23 (an edit ordered before the rename): D12.4.

### D12.4 A rename never overwrites a concurrent formula edit (G23, decided 2026-11-15) ✓

**User decision 2026-11-15:** the rename is re-applied to the edited text — the current text is rewritten at
apply/follow-up time, not replaced by a stored whole-field value.

**Mechanism.** A rename's formula rewrite is a new change kind, a compare-and-set on the formula's text:

```kotlin
Change.RewriteFormula(target: FormulaTarget, from: String, to: String)   // kind "formula.rewrite", OPS_VERSION 10
FormulaTarget = BlockFormulaTarget.ViewQuery(blockId, slotId) | FooterFormula(blockId, slotId, key) | Inline(blockId)
              | SavedViewFormulaTarget.Query(savedViewId) | FooterFormula(savedViewId, key)   // D11, OPS_VERSION 11
```

1. **Planning** (the renaming device, in the rename's operation, one undo step): every formula's text now is `from`,
   its rewrite `to` (`planFormulaRewrites`, `planInlineFormulaRewrites`; generically `planSiteRewrites(sites, before,
   renames)`).
2. **Apply** (server and every client, deterministic, no evaluation: the server stays validation-only): if the formula
   at `target` reads `from` now, it becomes `to`; otherwise the change is an **accepted no-op**. So an edit that the
   server orders **before** the rename is kept, not overwritten. An inline target replaces every `{= from }` of the
   block in place (the rest of the text, typed concurrently, stays) and keeps the text version (a fix-up: a concurrent
   `block.editText` overwrites it without a conflict copy, and step 3 fixes its names; **proposed** 83). A database
   target re-renders the canonical config and records the text version, as `database.set`.
3. **Follow-up** (each device, after a rebase): the renames among the rebase's pulled **and re-applied** writes (this
   device's own pending rename, whose compare-and-sets may have found another device's edit) are re-applied to the
   **current** text of every formula that mentions an old name (the reference index) and has an error now, against the
   schema before the renames; a rewrite is kept if it then checks, and submitted as `formula.rewrite` from the current
   text (`planSiteFollowUps`; **proposed** 86). The edit ordered **after** the rename (it overwrote the rewritten text
   with old names) is the same case.
4. **Convergence**: every device that follows up plans the same compare-and-sets from the same converged text; the first
   to reach the server writes, the others find the new text and write nothing. A later user edit is never overwritten
   either (it changed the text, so a stale follow-up is a no-op).

Undo: the inverse is the compare-and-set back (`to` → `from`) with the precondition `FormulaTextIs(target, to)`
(conflict aspect View, Text for inline); its "already in place" mirror puts `to` back from `from`. Golden JSON,
generators (`RandomChanges`: matching and stale rewrites, inline blocks). Tests: `FormulaRewriteTest` (apply, inverse,
precondition, mirror, the race in both server orders), `FormulaRenameRaceTest` (two stores, engines, both orders).

**The reference index (G20, proposed 82):** `FormulaReferenceIndex` keys blocks by the names and text literals their
formulas use (lexed, not resolved), so it never goes stale across schema changes and still finds a formula whose old
name no longer resolves (exactly the follow-up's case); `rewriteForRenames` then decides precisely. The engine builds it
on first use from one scan (`loadFormulaBlockTexts`: database blocks and `{=` candidates) and keeps it current from
the store's events (a gap or a snapshot drops it). `engine.formulaBlocksMentioning(renames, before)`.

**Hook for D5 (computed properties).** `FormulaSite(target, text, context)` is the unit every planner, the follow-up
and the index work on. D5 adds:

1. `@Serializable @SerialName("computed") data class Computed(val propertyId: PropertyId) : FormulaTarget` (next to
   `BlockFormulaTarget`, in `databases/FormulaRewrites.kt`);
2. its branch in `ChangeApplier.rewriteFormula` (read the property's `formula`, compare with `from`, write `to`; a
   deleted or non-computed property: no-op), in `invert` (`Change.RewriteFormula`), in
   `UndoPrecondition.FormulaTextIs.holds`/`conflict` (`ConflictAspect.Definition`) and in `primaryEntity`
   (the compiler lists every `when` that needs it);
3. sites for computed formulas: `FormulaSite(Computed(id), formula) { schema, _ -> LangContext(schema, setOf(typeId),
   editing = id, place = FormulaPlace.Computed) }`, passed to `planSiteRewrites` in the rename's operation and to
   `planSiteFollowUps` after a rebase (and the property's formula names to the reference index, keyed by property).

Then a rename and a concurrent `property.setFormula` converge exactly like view queries.

### D12.5 Shared fields follow the rename of a shareable property (G22) ✓

Shared columns are keyed by name (`FieldRef.Shared` → `s:<shareKey>:<name>`, like the values
`property.renameWithValues` moves), so a rename must move the views' keys too. Built 2026-11-15 in the compare-and-set
style of D12.4, `OPS_VERSION` **13** (no client migration, no server schema change: nothing stored changes shape):

```kotlin
Change.RenameSharedField(target: SharedFieldTarget, shareKey, from, to, keep = false)   // kind "view.renameSharedField"
SharedFieldTarget = Block(blockId) /* every local view of the block, tombstoned ones too */ | SavedView(savedViewId)
renameSharedField(view, shareKey, from, to, keep): ViewConfig          // the pure rule, shared by apply and invert
mentionsSharedField(view, shareKey, name);  sharedFieldRenameWrites(before, after)   // the fields it writes
planSharedFieldRenames(blocks, savedViews, before, renames)            // in the rename's operation
planSharedFieldFollowUps(blocks, savedViews, current, pulled);  sharedFieldRenamesPossible(pulled)   // after a rebase
```

- **What moves**: the column and footer cell at `s:k:old` go to `s:k:new` (a column or cell already at the new key
  stays, nothing is overwritten, like values); unless `keep`, every footer `splitBy` and group-header field naming
  the old field is renamed too. **`keep`** (planned when another live shareable property still has the old name and
  key, e.g. Book.due renamed while Task.due stays): the column and footer cell are **copied**, the old ones stay
  (they still read Task's values) (**proposed** 101). Builder conditions and sorts are code, so the query's
  `formula.rewrite` already covers them.
- **Apply**: deterministic, no registry reads: a config that doesn't name the old key writes nothing (accepted
  no-op); malformed share key or names: `malformed`; a missing block or saved view: `notFound`. An edit of the old
  column ordered **before** the rename moves with it.
- **Undo**: the inverse is existing kinds: a `database.set` / `savedView.set` per field written, back to its value,
  with our value as precondition (`DatabaseFieldIs`, `SavedViewFieldIs`), so a field edited since asks first.
- **Planning**: `planFormulaRewrites` (which the type editor already calls) now appends the block changes
  (`FormulaRewritePlan.changes: List<Change>`); saved views need `planSharedFieldRenames(emptyList(), savedViews, …)`
  in the type editor's rename, as their formula rewrites do (app wiring, not done here; see G51).
- **Follow-up** (`DatabaseEngine.followRenames`): after a rebase with a pulled or re-applied rename of a shareable
  property, every database block and saved view that still names the old key, **when no live property reads it any
  more**, gets the same compare-and-set to the current name (an edit ordered after the rename re-created the key, or
  a view the renaming device didn't see name it gained it). Every device plans the same changes; only the first
  writes. In the edit-after order, a resize of the old column is dropped when the renamed column exists already (it
  stays, as in apply); a column or footer added on the old key survives under the new one (**proposed** 102).
- Tests: `SharedFieldRenameTest` (core: move, copy, undo, conflicts, compare-and-set, both race orders),
  `SharedFieldRenameRaceTest` (storage: two stores and engines, both server orders, block and saved view),
  `SharedFieldRenameSyncTest` (server: validation, an edit ordered first, a database written at `OPS_VERSION` 12);
  golden JSON; `RandomChanges` generates it for blocks and saved views (matching, stale, malformed).
- Verified 2026-11-16 with G47, G48, G50 and the G24 pass: core 635 tests on JVM and 635 on wasmJs, storage 68,
  server 87 (200 seeds), app compiles (JVM).

---

## 13. Storage, server, wire summary

- **Kinds** (`OPS_VERSION` 8): `database.set`, `savedView.create`, `savedView.set`, `savedView.delete`,
  `savedView.restore`, `property.setFormula`, `property.releaseValues` (bulk), and the value type kind `computed`.
  `formula.rewrite` (G23, D12.4): `OPS_VERSION` 10; `view.renameSharedField` (G22, D12.5): `OPS_VERSION` 13, no
  migration; its saved-view targets (`savedQuery`, `savedFooter`) and the
  saved-view kinds: `OPS_VERSION` 11 (client migration 11, server schema 8: `saved_views`). No migration for D9
  (nothing stored changes shape; the reference index is in memory).
  Golden JSON per kind; `UnsavedChanges` in the app describes them (TEMPORARY wording, as before).
- **Client migration 9 / server schema 7** (`SharedSchema.databasesM7`, frozen; tests migrate a version 8 client and a
  schema 6 server with data):
  ```sql
  CREATE TABLE saved_views(id TEXT PRIMARY KEY NOT NULL, config TEXT NOT NULL, deleted INTEGER NOT NULL DEFAULT 0)
  ALTER TABLE type_properties ADD COLUMN formula TEXT
  -- client only: snapshot_saved_views, snapshot_type_properties.formula, and device-local state (not synced, not in snapshots)
  CREATE TABLE local_block_state(block_id TEXT PRIMARY KEY NOT NULL, active_slot TEXT)
  ```
- **Server**: applies the new kinds with core's `applyOperation` (validation only; no evaluation); snapshot lines
  `{"savedView":…}`; conflict copies kind-aware (D1.1). RAM unchanged (no index on the server).
- **Read view**: `RowReader.savedView(id)`; the overlay handles the sixth row kind like the others.

## 14. Suggested implementation order, and what the UI can stub

Backend order (each step green and committed before the next):

1. ✓ **D3** language core (port of hiki-lang.js, syntax tables, limits) — no dependencies, unblocks the code field.
2. ✓ **D12** stored code + **D2** query model (builder subset, round trip).
3. ✓ **D1** block config, codec, `database.set`; **D8** catalogue (pure, small).
4. ✓ **D4** index + engine + `Rebased(touched)` storage change; measurements.
5. ✓ **D6** aggregations; ✓ **D7** edit planners (mismatch explanations with D4).
6. ✓ **D10** undo grouping (`Editing`, `ConflictAspect.View`, `diffViewConfig`).
7. **D11** saved views (row kind, migration, snapshot, server).
8. ✓ **D5** computed properties (value type, kinds, inference, cycles, cache, previews).
9. ✓ **D9** embeds (parser targets, editor chips, typing flows; D9.3), with G23 (D12.4).

The UI agent works behind one seam, `app/…/databases/DatabaseBackend.kt` (an interface with the D1–D12 calls the
screens need), with **TEMPORARY** stubs until each step lands:

| UI can stub (TEMPORARY) | How | Replaced by |
|---|---|---|
| Code field language (`HikiLanguage`) | tokenizer-only stub (keywords/strings/numbers coloured, no diagnostics, no completion) | D3 |
| Block config, views, tabs, settings dialog state | an in-memory `DatabaseConfig` per block | D1 + D10 |
| View rows | `findInstances` + `loadPageProperties`, conditions ignored, sorted by title | D4 |
| Catalogue | `registry.liveDefinitions` of the sources, no holders | D8 |
| Footer values | Count only | D6 |
| Saved views | ~~an in-memory list, "used on" = current page~~ wired to the store (ui-databases.md "Wiring of D11") | D11 |
| Computed values / previews | "–" | D5 |
| Embeds | page title + property name, no value | D9 |

Not stubbable (the UI needs the real thing to be testable end to end): cell edits (D7, but they are existing
planners, usable from day one), undo of database actions (needs D1/D10 operations).

## Gaps

End-to-end checks of the mockups against this design; each needs a user decision or UI work.

- **G1. Creating a database block.** The mockup starts with existing blocks; there is no `/database` entry and no
  first-run "choose source types" step. **Decided 2026-11-15:** `/database` (slash menu, *Insert*) creates a block with one empty
  table view and opens the settings dialog on Source.
- **G2. Deleting a saved view.** The mockup offers "Remove from this page (stays saved)" only; nothing deletes or
  lists saved views. D11 supports `savedView.delete` with a placeholder. **Decided 2026-11-15:** no sidebar entry; a
  "Manage saved views…" dialog (from the add-view menu and a saved view's menu) lists them with "used on N pages",
  rename, delete everywhere (confirmation names the pages), open a page; Ctrl+K search finds saved views by name.
  Needs a `savedViews` list query and search indexing of saved-view names. **Built** (D11.6): `loadSavedViews`,
  `savedViewUsage`, `searchSavedViews`, placeholders, Restore. **UI wired** (2026-11-16, ui-databases.md "Wiring of
  D11"), including the Ctrl+K rows (proposed).
- **G3. Group by Subject.** The mockup's `.group(subject)` is a hard-coded name ("the Subject page whose subjectTag is
  in the tags"). The decided language can't express this join: inside `group(…)` a nested `pages(Subject).where(…)`
  rebinds `it` and can't reach the outer row. Options: (a) a method `pages(Subject).byTag(it.subjectTag)` as the group
  key (proposed in D2; builder-representable as "Group by ▸ Subject (by subjectTag)"); (b) wait for link properties
  (`it.subject`); (c) a name for the outer element. **Decided 2026-11-15 (VISION §4): (c)** — `x -> …` names a lambda's element and `it` then means the outer one: `.group(pages(Subject).filter(s -> s.subjectTag in it.tags()) ?: "No subject")`. `filter`, so a row matching several subjects is in each group; no match → left out unless a `?:` fallback label is given (empty list = empty). Plus a new **`Tag` value type** (`Subject.subjectTag: Tag`: picked from existing tags, follows tag renames) so the builder offers "Group by ▸ Subject (whose subjectTag is in tags)" and generates that query. Drop `.byTag`. D3 needs named lambda parameters and list-valued group keys; D2 the builder mapping; properties.md a `Tag` value type (picker, rename-follow, conversion Text ↔ Tag).
- **G4. Group header statistics.** The mockup's "written ⌀ · oral ⌀ · weight" is hard-coded; D6 shows the group page's
  preview properties, so the line appears only if Subject gets computed `written`/`oral` preview properties.
- **G5. Active view.** The mockup stores it with the data; D1 makes it device-local (proposal 4).
- **G6. Filter and completeness semantics differ from the mockup.** Item-based conjunctions (proposal 10) vs. the
  mockup's per-filter "any instance"; per-type completeness (properties.md §1.6) vs. the mockup's "incomplete for any
  type hides the page".
- **G7. Text-only queries.** The mockup keeps showing the builder's last query ("Mockup: the table keeps showing…");
  the engine evaluates text-only queries fully, so the UI must render their rows (and groups/sorts from text).
- **G8. Instance items in the language.** The mockup's `pages(Deadline)` only returns pages implementing Deadline;
  D2.4 includes embedded instances and gives them their page's title/tags (proposal 11).
- **G9. Inline formulas: creating and editing.** The mockup shows a finished chip and a read-only popover; there is no
  typing flow. D9 proposes `{=` → code-field popover → link; the chip is atomic in the active block (proposal 34).
  **Decided 2026-11-15:** `{=` opens the code field inline; the result shows as a chip. Embeds stored as `hiki:` links
  (proposal 32) **decided**; a plain Markdown export writes the current value as the link text. (Superseded the same
  day by D9.1: embeds are `{= … }` formulas, exported as written or, as an option, as their values; D9.3.)
- **G10. Computed properties on embedded types** (`this` = the instance, proposal 24) appear nowhere in the mockups.
- **G11. Formula saves while typing** produce many operations; D10 debounces and coalesces them (proposal 35).
- **G12. Duplicate type names** (possible only through sync) make `pages(Book)` ambiguous and can't be disambiguated
  on screen; the formula errors until one type is renamed.
- **G13. Boards on multi-instance or instance-only types.** The mockup limits a board to pages implementing the group
  field's type; D1 keeps that (instance boards not in M7).
- **G14. Undo of cell edits lives on the host page's stack** (proposal 36): undoing on the edited page itself won't
  undo an edit made through a database elsewhere.
- **G15. Conflict copies broke fenced blocks** (code blocks too): the server prefixed `⚠ Conflict copy: ` to the
  whole text. **Fixed** 2026-11-15: a fenced block's copy is a label paragraph plus the verbatim text
  (`conflictCopyChanges`, tests `TrashAndConflictTest`, `SyncRoutesTest.conflictCopyOfACodeBlockIsStillAClosedCodeBlock`).
- **G16. Search** would match database JSON; D1 excludes it (proposal 2) and searches view names only.
- **G17. `StoreEvent.Rebased` carries no row writes**; the engine needs `Rebased(touched)` (D4.3) or it must rebuild
  after every pulled page (too slow at 10k pages). **Fixed** 2026-11-15 (phase B): `Rebased(number, touched, pulled,
  reapplied)`, numbered events (D4.7); the app's three `StoreEvent.Rebased ->` branches became `is` checks.
- **G18. Markdown export** (not built) must render database blocks (e.g. as a table of the view's rows) and embeds
  (labels); the stored forms keep that possible.
- **G19. A saved view's `this` on a page without the property** matches nothing and the block says so
  (`unboundThis`); the mockup shows this in the filter row only, not on the block itself.

- **G20. Two rename mechanisms (after the 2026-11-15 embed decision).** Inline formulas in block text are plain text
  and renames rewrite them (D9.1); queries and computed formulas are `StoredCode` (text + id references, D12).
  **Decided 2026-11-15: plain text everywhere**, with a derived reference index and rewrite-on-rename (see the note at
  the top of D12). The index and the inline rewrites are built (D12.4, D9.3).

- **G21. `Tag` value type not built.** Decided (G3), but it is a properties.md item (picker from existing tags,
  following tag renames, conversion Text ↔ Tag, a new `ValueType`/`PropertyValue` kind and `OPS_VERSION`). The language
  and `GroupKey.MatchingPage` work with Text properties meanwhile; the builder's "Matching page" entry should list Tag
  properties once they exist. Needs a backend item of its own. **Built** 2026-11-15 (properties.md §1.10, proposals
  71–78 there): `ValueType.Tag` / `PropertyValue.Tag`, conversions Text/Select ↔ Tag, reads as Text in the language,
  `matchingPageOptions`, `isTagField`. "Follows tag renames" waits for a tag rename (G29).
- **G22. Shared columns are keyed by name.** `FieldRef.Shared(shareKey, name)` follows the values it reads (shared
  values live at `s:<key>:<name>`); renaming a shareable property changes both, and its column keys, conditions in the
  builder and footer keys are not rewritten. Renaming a shareable property already detaches its values (properties.md
  flagged item), so both need the same planner. **Fixed** 2026-11-15 (D12.5): `view.renameSharedField`, a
  compare-and-set on the old key per block / saved view, planned with the rename (`planFormulaRewrites` includes the
  blocks'), undone with field-level sets, and a follow-up after a race; two-device race tested in both orders.
- **G23. A rename's rewrite can overwrite a concurrent formula edit** (found in phase B). The renaming device writes
  each rewritten formula as a whole-field `database.set` planned from the text it saw. If another device edited that
  formula meanwhile and its edit is ordered **before** the rename, the rename's set wins (field-level last writer wins)
  and the edit is lost. (Ordered after the rename, the edit's old names are fixed by the follow-up of D12.3.) Options: a
  precondition on rewrite sets (skip when the text changed since planning, then the follow-up fixes names), or a
  rewrite-aware merge. **Decided 2026-11-15: the rename is re-applied to the edited text.** Built (D12.4): rewrites are
  `formula.rewrite` compare-and-sets (a no-op when the text changed), and the follow-up re-applies the rename to the
  current text on every device; convergence and both server orders are tested.
- **G24. Two D4.4 targets are missed on the JVM** (measured 2026-11-15, D4.7): loading a type takes 413 ms (target
  300 ms: SQL 105 ms, reading three text columns per row and decoding 175 ms, index 130 ms), and the first evaluation
  after it 300 ms more (completeness of every item); a cell edit takes 19 ms to the updated view (target 16 ms; 14 ms of
  it is the re-evaluation of 10k items). Ways out, none built: a smaller read (an index on `(page_id, deleted)` alone
  won't help; fewer columns or a per-type value cache), completeness checked lazily per row shown, incremental view
  maintenance for single-row edits (proposed 21 says full re-evaluation). The wasm numbers (core on Node) are within
  their targets; storage on wasm (browser OPFS) is unmeasured.
  **Improved 2026-11-16 (low-risk part, G24/G49 pass):** (1) completeness is computed lazily: `QueryIndex.allItems`
  (a view's plain source, "Show incomplete", the tagged candidates) no longer computes it; a view checks it only for
  the items its query matched, and `items` (formulas) memoizes the complete items per type, patched per edited page
  (`completeMemo`); (2) a page's tags are read from its index rows (`tagsOfRows`) instead of building a
  `PageValueTree` per page (the tag index built one for all 10k pages, then completeness built them again past the
  1,000-tree memo). Measured on JDK 21, a desktop shared with other builds (noisy, ±30 ms):
  | | before | after |
  |---|---|---|
  | storage: first evaluation after loading the type (`DatabaseScaleMeasurement`) | 353 ms | 226 / 276 ms (two runs) |
  | storage: load one type (SQL + decode + index) | 356 ms | 365 / 374 ms (unchanged) |
  | storage: cell edit → updated view, median | 17.4 ms | 17.1 / 18.3 ms (unchanged) |
  | core, warm JIT, fresh index: first evaluation of the 10k view (the algorithmic part) | 73–80 ms | 36 ms |
  | core, cold JVM: first evaluation (`QueryScaleMeasurement`, three runs) | 335 / 366 ms | 266–354 ms |
  The remaining cold time is mostly JIT warm-up (the checker and the evaluator run for the first time). **Options not
  built** (each needs a decision or is riskier): the type load is bound by SQL (≈100 ms) and JSON decoding of 130k
  value rows (≈150 ms): a decoded-value cache per type, or a compact value column; a background warm-up after start
  (load the type and evaluate once off the UI thread, or a JDK AOT/CDS cache in the desktop package, JDK 24+ JEP 483 /
  JEP 515) would hide the cold costs; the cell edit's ≈14 ms re-evaluation of 10k items needs incremental view
  maintenance for single-row edits (proposed 21 says full re-evaluation).
- **G25. Summary helpers not built** (phase A gap 6): pure functions for the summary line and the filter button's
  count from `BuilderQuery` were planned for phase B but not done (phase B stopped after D6). The filter count is
  `builder.conditions.size + builder.sorts.size`, "fx" when `ViewResult.textOnly`.

- **G26. A negated condition's text loses its closing bracket** (found with D7): `ConditionFails.conditionText` and
  `Conjunct.text` of `!(it.kind == "oral")` read `!(it.kind == "oral"`: the parser's range of a unary operator ends at
  its operand's inner range, without the bracket. The tooltip shows the broken text. **Fixed** 2026-11-15 in the
  parser: it records the extent of every bracketed expression, brackets included, and a parent node's range (unary,
  binary, `if`, member and method chains, lambdas, `val` lines) covers it; the bracketed node keeps its own range, so
  diagnostics inside brackets don't move. Tests: `TextJoinAndRangesTest`.
- **G27. Saved views' settings diff** (`ViewTarget.Saved`, `savedView.set`) waits for D11; until then `diffViewConfig`
  targets block slots only.
- **G28. `property.setFormula` (D5) is not built**, so nothing records `UndoGrouping.Editing` yet; the grouping, its
  tests and the key convention (`"formula:<propertyId>"`) are ready for it. **Fixed** with D5 (D5.7): `planSetFormula`,
  `formulaEditingKey`; a test records three saves as one step.
- **G29. Tag renames.** VISION: a Tag value "follows tag renames", but Hiki has no tag rename (tags are text on each
  page; the tags line and `planSetTags` only add and remove). A tag rename (all pages, one operation) must also rewrite
  Tag values with that text, set-based. Needs a user decision on whether and where tags get renamed (a tag page or
  menu). Until then a case-only difference doesn't matter (matching ignores case).
- **G30. The UI for Tag properties** (**built** 2026-11-16, ui-properties.md "Tag values", proposed): `PropertyPrimitive.Tag`
  ("Tag", `sell` icon) in the type dropdown; the tag picker on pages, in `[Tag]` lists and in database cells. Left:
  `types/TypeEditorModel.kt` still maps `ValueType.Tag` to "Tag" / `Primitive(Text)` (`valueTypeName`, `choiceKeyOf`,
  TEMPORARY): switch them to `PropertyPrimitive.Tag` (left to the type editor's owners). The builder's "Matching
  page" entries should come from `matchingPageOptions`.

<!-- G40–G45: D9 and G23 (numbered apart, parallel work adds G29+). -->

- **G40. Undoing a rename doesn't re-plan its rewrites.** The undo runs the recorded compare-and-sets back (`to` →
  `from`); a formula edited since makes the undo ask ("Changed on another device since your edit. Undo anyway?"), and
  "Undo anyway" leaves the edited formula with the new names, which then fail against the old name. The follow-up only
  runs after a rebase. Options: plan the undo's rewrites at undo time (the undo of a rename is itself a rename), or let
  the local follow-up run after an undo too.
- **G41. `#tag` typing inside a formula.** The app's `TagTyping` (editor.md §12) opens the tag menu after `"` or `{`;
  inside a formula's text it should not. With atomic chips and `{=` opening the code field, formula text is only
  reached by pasting; `InlineFormulas.isInside(text, offset)` is the check to add to `TagTyping.openedBy`. **Fixed**
  (2026-11-16, with G43): `TagTyping.openedBy` skips a `#` inside a formula; `/` and `[[` already did (core
  `InlineMenus.openedBy`).
- **G42. Computed values in linked chips** (D5): `LinkedValue.state` is `Present`/`Empty` from the formula; a computed
  property should give `CellState.Computed` (the chip's `fx` marker, opening the formula popover instead of an editor)
  once D5 lands. **Fixed** with D5: `CellState.Computed`, no edit `ref`; the chip's requirements and dependencies
  include what the formula reads.
- **G43. The editor UI for D9 is not built**: chips in the active and inactive block (`InlineFormulas.runs`, the
  `DisplaySpan(Formula)`), the inline code field after `{=`, the formula popover with Edit, `/link-property`
  (`AppSlashCommand`, page picker, `InlineFormulas.linkableProperties`, label field), click-to-edit through `ref`.
  `MarkdownStyles` shows formulas as code meanwhile (TEMPORARY). **Built** (2026-11-16): editor.md §13 "As built";
  the TEMPORARY code style and the `embedText` stub are gone (`DatabaseBackend.observeInlineFormula` instead).
- **G44. Chip values in the export** (G18): the Markdown export doesn't exist; `InlineFormulas.export(text, valueOf)`
  substitutes values if given a `valueOf` from `engine.evaluateInlineFormula`.
- **G45. The `[[Physics.` property step** (ui-databases.md "Autocomplete", proposed there) is not built; only
  `/link-property` is decided. The same pieces (`linkableProperties`, `linkPropertyText`) serve it.
- **G46. The popover's "Inputs" descriptions** ("**2.17** average of 3 written", ui-databases.md) are not computed:
  `traceComputed` gives each top-level `val`'s name and value only; a description needs a rule (e.g. the aggregate
  method and the list's size) or stays the UI's.
- **G47. Views don't re-evaluate for subpages read by computed formulas.** A computed formula reading `children()`
  has its values dropped when a subpage changes, but a live view showing that column is only notified through its
  types and pages; a subpage's edit doesn't reach it until something else re-evaluates the view. `ViewDependencies`
  would need "children of the pages holding type T". **Fixed** 2026-11-15: `ViewDependencies.childrenOfPages` (the
  pages holding a type, read by the view, with a computed property whose formula reads `children()`) and `anyChildren`
  (a computed formula read by one of those reads `children()` of other pages: any subpage change counts, like the value
  cache's rule); `pageComputedRequirements` (`observeComputed`) uses `anyChildren` likewise. Tests:
  `ComputedValuesTest.viewsWithAComputedColumnReadingChildrenFollowTheSubpages`,
  `DatabaseEngineTest.aLiveViewWithAComputedColumnReadingChildrenFollowsTheSubpages` (fails without the fix).
- **G48. A runtime failure of one computed value fails a whole view** whose query reads the property (`ViewStatus.Failed`;
  proposed 91). The checker's "has a formula error" is per property; a failure on one item (the step limit) fails
  every row. Alternatively a failing read could count as empty in queries. **Fixed** 2026-11-15: a view's query reads a
  failing computed value as empty (conditions, sorts, group keys, "doesn't match this view"), so the view is `Ready`,
  the other rows evaluate and the failing item's cell is `CellState.Error` (proposed 99). Footer presets: Sum, Average,
  Min, Max, Earliest, Latest over a column with an error cell are `FooterValue.Single.error` / `FooterPart.error`
  ("“grade” has a formula error", value empty); Count and Count empty count present / empty cells only and stay numbers
  (proposed 100). Custom footers and formulas (another computed property, inline formulas) still fail when their
  aggregate reads the error; only that footer cell or value shows it. Count empty now also counts empty computed
  values ("–"). Test: `ComputedValuesTest.aValueFailingOnOneItemFailsOnlyThatItemsCellAndTheAggregatesOverIt`.
- **G49. The cold first evaluation of a 1k × 10k computed column** takes 474 ms on the JVM (target 200 ms; warm 39 ms).
  Formulas without a hoistable or tag-index shape (`pages(A).where(it.subject == this.name)`) stay O(subjects ×
  assessments) (5.7 s plain); an equality index (`it.f == x` with `x` the same for every element), like the tag
  shortcut, or link properties would fix those. **Measured again 2026-11-16** after G24's low-risk pass (lazy
  completeness, tags without page trees): cold JVM 424–588 ms over four runs (469 ms before on the same machine; the
  spread is the shared desktop), with a warm JIT on a fresh index 64 ms (85 ms before): the algorithmic part is well
  within 200 ms, the rest is JIT warm-up of the checker and evaluator on their first run. Same options as G24 (a
  background warm-up or an AOT/CDS cache); the equality index above for the formulas the hoisting doesn't cover.
- **G50. Two entries at one path**: a value stored at a computed property's slot is a detached entry with the computed
  entry's path (proposed 97); a UI keyed by path alone must also key by `detachedFrom`. **Fixed** 2026-11-15: no second
  entry; the computed entry carries the row as `storedAtSlot` (hidden; a retype away from Computed shows it again as the
  property's value). Test: `ComputedPropertiesOperationsTest.completenessDefaultsAndFillsSkipComputedPropertiesAndAStoredValueIsDetached`.
- **G51. The type editor's rename** must add `planComputedFormulaRewrites(before, renames).changes` to the rename's
  operation (as it does for `planFormulaRewrites` and inline formulas); app wiring, not done here.

## Proposed (decide with the user)

1. **Config in the block text** (a `hiki-database` fenced JSON), not a separate row kind (D1.1).
2. **Search skips database JSON**; view names are searchable (D1.1).
3. **Kind-aware conflict copies** for database and code blocks (D1.1, G15): fence kept intact (done); renaming a
   copied database block's views `… (conflict copy)` still open.
4. **The active view is device-local** (`local_block_state`), not synced, not undoable (D1.2).
5. **`database.set` on a block that is no longer a database block is an accepted no-op** (D1.3).
6. **Field-level last writer wins** for block configs and saved views (`database.set` / `savedView.set`), no conflict
   copies (D1.3).
7. **Query shape** (revised by the user's decision of 2026-11-25, 103): `pages(…)` then optional `.where`s (they mean
   `&&`), a row `.sort`, `.group`, a group `.sort`, in that order (D2.1). Was: `.where`, `.group`, `.sort`, the trailing
   sort sorting rows within groups.
8. **A comment makes a query text-only**, so a builder edit can't silently drop it (D2.2).
9. **`this.Type.f`** to disambiguate a host property, like `it.Type.f` (D2.3).
10. **Conditions are evaluated per item**; per-page mode shows a page if one of its items matches (D2.4, G6).
11. **An instance item's `title`/`tags` are its page's** (D2.4, G8).
12. **Case rules**: `==` case-sensitive; `in` on tags and text-contains case-insensitive (D3.2).
13. **Doubles in evaluation**, fixed evaluation order for identical results on every device (D3.2).
14. **`today()` is the device's local date** (D3.2).
15. **One diagnostic at a time** (the first error), as the mockup (D3.4).
16. **Step limits, not time limits**, so results are deterministic (D3.6).
17. **Computed properties can't return a list of pages** in M7 (D3.7).
18. **In-memory derived index**, rebuilt per session, never persisted (D4.2).
19. **Types load into the index on first use** and stay for the session (D4.2).
20. **SQL selects candidates only**; conditions run in memory with in-memory secondary indexes (D4.2).
21. **Re-evaluate a whole query** when its dependencies change (no incremental view maintenance) (D4.3).
22. **No server bootstrap index in M7**; the design in D4.5 if ever needed.
23. **Computed result types are inferred**, not stored (D5.1).
24. **`this` of a computed property on an embedded type is the instance**; its title/tags are the page's (D5.1).
25. **`property.setFormula` on a non-computed property is accepted and kept** (D5.2).
26. **Hoisting of `this`-independent subexpressions** in computed formulas (D5.3).
27. **`rows` in a custom footer are items** (one per instance) in both row modes (D6.2).
28. **Group headers show the group page's preview properties** by default (D6.2, G4).
29. **"+ New" on a type description page's block creates a top-level page** (D7.1).
30. **Shared properties are one column** (no type chip) (D8.2).
31. **Columns of deleted properties stay**, shown as removed, until the user removes them (D8.2).
32. ~~Embeds as `hiki:` links~~ replaced by user decision: plain-text `{= … }` formulas, `page(id).getProperty(propertyId)` (D9.1).
33. **Own (ad-hoc) properties are not embeddable** in M7 (D9.1).
34. **Embed chips are atomic in the active block** (a deviation from raw Markdown in the active block) (D9.2, G9).
35. **`UndoGrouping.Editing`** coalesces debounced formula saves like typing (D10).
36. **Database actions undo in the host page's scope**, also edits of other pages' values (D10, G14).
37. **"Used on N pages" scans block text**; no derived table (D11.3).
38. **Deleting a saved view leaves placeholders** ("was deleted", Restore / Remove) instead of rewriting blocks (D11.4).
39. ~~Stored code = text + a reference table~~ decided (G20): plain text only; the reference table is a derived per-device index; renames rewrite the text (D12).
40. **A broken query shows an error banner and no rows**, with "Fix in settings" (D12.2).
41. **`LangContext.place`** (`FormulaPlace`) instead of `expect`: one value decides the result types of D3.7 (D3.10).
42. **Named elements**: `it` is the nearest unnamed element; no bare-name shorthand inside a named lambda (D3.10).
43. **`filter` = `where`**: both spellings are methods with the same meaning (D3.10).
44. **Group keys**: lists and pages give one group per element, none = left out unless `?: "label"`; an empty single
    value is one "empty" group; text keys ignore case (D3.10).
45. **Backtick-quoted names** (`` it.`due date` ``) for names that aren't plain words or are keywords (D3.10).
46. **`min`/`max` of dates** (D6's Earliest/Latest) (D3.10).
47. **Arithmetic overflowing to infinity is empty** (D3.10).
48. **Holder fields** (`due · only “review”`) are columns only, not builder conditions or sorts: the language can't
    express them (D2.7).
49. **Unbound `this.f` in a query is a warning**, not an error: it resolves by name, reads as empty, matches nothing
    (D2.7, G19).
50. **Broken code is rewritten up to its first error** on a rename (D12.3).
51. **Strict config parsing**: unknown fields or versions make a config unreadable (sets become no-ops) rather than
    being dropped by an older client (D1.7).
52. **`Slot = null` removes a slot**; it is only the inverse of adding a view, so apply∘inverse stays the identity;
    removing a view in the UI stays a tombstone (D1.7).
53. **No `BlockKind.Database` in core yet**: `BlockSyntax.isDatabase`; the editor's atomic behaviour is the UI's (D1.7).
54. **The catalogue goes one level into type-valued properties** (`review.due`, not `review.x.y`) (D8).
55. **Footer presets are computed over the column's cells**, not compiled to the language: they aggregate exactly what
    the column shows, with the language's empty rules (D6.4).
56. **Kept rows** ("doesn't match") go into the group their key gives now, after the matching rows; ungrouped, at the
    end (D4.7).
57. **Instances inside own values are items** of their type, as `findInstances` has it (the index keeps own values) (D4.7).
58. **The index keeps compact rows** (no versions, devices, bulk marks); edit planners read the store via
    `engine.pageRows` (D4.7).
59. **Dependency sets by type**: a view re-evaluates when a page holding items of a type it reads changes a slot of
    that type (or embedded ones), its title, place, tags or memberships, or when a page it reads whole changes; never for
    block text, own values or other types (D4.7).
60. **Numbered store events**: a gap (dropped events) or a snapshot makes the engine rebuild its index (D4.7, G17).
61. **Rename follow-up after a sync race** rewrites only formulas that fail now, as one non-undoable operation (D12.3).
62. **Boards**: one column per current choice of the select plus "No value", empty ones included (Empty columns Shown);
    cards are pages that implement the select's type (D4.7, G13). For a **required** select (may not be empty) "No
    value" shows **only while it has cards** (incomplete pages lacking the value), whatever Empty columns says; a select
    that may be empty keeps following Empty columns. Swimlanes already show only lanes with cards, so a "No value" lane
    of a required select follows the same rule. Done once in the engine (`buildBoard`), so the app's board, its lanes and
    MCP's "empty columns:" line agree (decided by the user on 2026-11-25).
63. **"+ New" fills** (beyond equality values): `it.title() == "x"` names the page, `this.g in it.tags()` adds the
    host's value as a tag, `== null` writes the explicit empty where allowed, other conditioned fields that may be empty
    get the explicit empty only when they have no default; fields through a type-valued property are not filled (D7.3).
64. **"No value" + New on a board for a required select** writes no value at all (the type's default is dropped); the
    page is incomplete and kept visible (D7.3).
65. **A cell edit to the same value writes nothing** (`planCellEdit`) (D7.3).
66. **`UndoGrouping.Editing.untilBroken`**: a field's focus session is one undo step (ui-types.md), next to D10's 1 s
    window; both offered, the type editor uses the session (D10.1).
67. **Undo step labels** (`recordLocal(label)`, `UndoOutcome.Done.label`) for "Undone: …" / "Redone: …"; a joined
    group keeps its first label (D10.1).
68. **A saved view stores its config as canonical JSON text**, parsed strictly on read; an unreadable one is never
    rewritten and shows "Update Hiki" (D11.6).
69. **A saved slot whose saved view doesn't exist here** shows a placeholder without Restore (D11.6).
70. **Type description pages count in "Used on N pages"**, flagged so the UI opens the type (D11.6).
71. **Saved-view search is in memory** over the list, prefix matches first; not part of `PageSearch` (D11.6).

<!-- 80–89: D9 and G23 (numbered apart, parallel work adds 68+). -->

80. **Text joins with any value** (`"Physics grade: " + page(…).getProperty(…)`, D9 `/link-property`): `+` with a Text on
    one side and a single value, a page (its title) or a list of values on the other gives Text: the value's display
    form (numbers as shown, `Yes`/`No`, lists comma-separated), an empty side as nothing, so a label survives an empty
    value; both sides empty is empty. This also changes `"a" + empty text` from empty to `"a"` (D3.2). A list of pages
    still doesn't join (add `.count()`).
81. **`/link-property` labels and search** (D9.3): a `"` in a label becomes `”` and line breaks spaces (text literals
    have no escapes); search sees a linked property by its label only (never its ids), any other inline formula by its
    code, and no values.
82. **The reference index is keyed by names, not ids** (G20, D12.4): lexed names and text literals per block, so it
    never goes stale across schema changes and finds formulas whose old names no longer resolve; in memory, rebuilt
    per session, kept current from store events.
83. **An inline `formula.rewrite` keeps the block's text version** (D12.4): it is a fix-up, not a text edit, so a
    concurrent `block.editText` replaces it without a conflict copy and the follow-up fixes the names.
84. **What isn't an inline formula** (D9.3): blank code (`{= }`), unclosed code (a `//` comment runs to the line's end),
    `\{=` (`{` became escapable), anything in code spans, links, code blocks and dividers. Of overlapping opaque spans
    the one starting first wins.
85. **One live flow per inline formula** (`observeInlineFormula`) instead of D9.2's `observeEmbeds(hostPageId, refs)`:
    chips come and go with the text; the engine shares the view machinery.
86. **The follow-up also looks at re-applied renames** (D12.4): this device's own pending rename whose compare-and-sets
    found another device's edit; candidates come from the reference index, not only from blocks the rebase wrote.
87. **`/link-property` is an app slash command** (`AppSlashCommand`, like `/database`), not a core `SlashCommand`: its
    flow is pickers and a label field, the text it writes comes from core (`InlineFormulas.linkPropertyText`).
88. **Retype to Computed releases first**: `property.releaseValues` before `property.setValueType(computed)`, so released
    own values keep the old type; the retype also clears the default and the shareable flag (undoable) (D5.7).
89. **The computed nesting limit (16) is checked statically**: a longer chain is a formula error, so a value never
    depends on the order things were evaluated in (D5.7).
90. **Cycle messages**: two properties "“a” and “b” use each other", longer "Formula cycle: a → b → c → a"; every member
    errors, readers get "“a” has a formula error" (D5.7).
91. **A computed value failing at runtime fails its readers** (formulas), with "“grade” has a formula error"
    (D5.7, G48); a view's query reads it as empty instead (99).
92. **Computed values are dropped conservatively**: everything on a schema change or a load of new values; a formula's
    values when a delta touches what it reads beyond its page; a page's values when the page changes (D5.7).
93. **Hoisted where splits and the tag-index shortcut** for `x in it.tags()`, with the plain evaluation's step
    accounting; tag matching through the index compares lowercased text (D5.7).
94. **`this` of a computed subproperty is the item holding its group**; an item that isn't of the property's type
    reads as empty (D5.7).
95. **`property.setFormula` checks the form only** (size, control characters); any language version is stored (D5.7).
96. **`StoredCode` on the wire and in `type_properties.formula` always carries `"v"`** (`{"text":…,"v":1}`) (D5.7).
97. **A value at a computed slot is hidden, kept on the computed entry** (`PropertyEntry.storedAtSlot`), not a second
    entry with the same path; a retype away from Computed reads it again (D5.7; revised by G50, was "a separate
    detached entry").
98. **`FormulaPreviewRequest.item`** (an `ItemRef`, so embedded instances can be previewed) instead of a page id (D5.7).
99. **A view's query reads a failing computed value as empty** (G48): conditions, sorts, group keys and the "doesn't
    match" explanation; the row's cell shows the error. A filtered view therefore leaves the failing row out (it
    doesn't match), an unfiltered one sorts it with the empties.
100. **Footer presets over an error cell** (G48): Sum, Average, Min, Max, Earliest and Latest are an error ("“grade” has
    a formula error", `FooterValue.Single.error`, per part for a split); Count and Count empty count only present / empty
    cells (an error cell is in neither) and stay numbers. Like a formula's aggregate (`rows.sum(it.grade)` fails), a
    footer never silently leaves a failing value out of a total.
101. **Renaming one of several shareable properties sharing a field copies its column** (G22, D12.5): Book.due renamed
    while Task.due stays gives two columns, `due` (Task's) and `deadline` (Book's); renaming Task.due too merges them
    (the column already at the new key stays). Splits and group header fields are only renamed by a move.
102. **A shared-key follow-up only moves keys nothing reads** (G22, D12.5): after a race, a view naming the old key is
    moved to the new one only if no live shareable property has the old name; a column already at the new key wins
    over a re-created old one (an edit-after resize is dropped, an added column or footer survives).
103. **Group sorts: position decides what a sort sorts** (**decided by the user 2026-11-25**; built on
    `feature/group-sort`): `.sort(…)` before `.group(…)` sorts rows (they stay sorted within groups, grouping is
    stable); `.sort(…)` right after `.group(…)` sorts the groups, with `it` the group (`it.key`, `it.count()`,
    `it.avg(it.f)` / `sum` / `min` / `max`, the row as `it` inside); both may appear. "No value" and fallback groups stay
    last; ties keep the default order. Scope: table groups and board swimlanes; board columns are unaffected. The
    builder writes the row sort before `.group` and has `groupOrder` (the editor's Order, ui-databases.md). Stored
    queries of the old meaning are rewritten by the server (D2.8, OPS 20, minimum client 20). Details proposed with
    it: a group sort must be the last call; a sort after a `.where` after the group still sorts rows (text-only); the
    rewrite is syntactic and leaves mixed, constant or unparseable sorts alone; `it.key` on rows with a `key` property
    reads as the group key. **Amended by the user 2026-11-25 ("after `.group(…)` everything is about groups"):** (1) after
    `.group(…)` `it` is the group in every call; (2) a `.sort(…)` anywhere after the group sorts the groups: the "must
    be last" and "a sort after a where after the group sorts rows" rules are gone; (3) **new: a `.where(…)` after the
    group filters groups** (like HAVING: `.where(it.count() > 2)`, `.where(it.avg(estimate) > 5)`,
    `.where(it.key != "Done")`); hidden groups disappear entirely (no column, lane or header, rows not shown), footers
    and counts reflect only the shown groups, "No value" and fallback groups are filtered like any other; (4) row
    properties on a group are errors with the hint, in group filters too; (5) the bare `it.avg(estimate)` stays valid
    (docs and examples print it where it reads better; the builder keeps printing `it.avg(it.estimate)`); (6) shape:
    `pages(…)`, row `.where`s, a row `.sort`, `.group`, then group `.where`s (`&&`) and at most one group `.sort` in
    **any order** (both are about groups, so neither order is a trap); (7) a group filter hides table groups and board
    swimlanes, never board columns. The OPS 20 rewrite also moves row wheres written after the group before it (D2.8);
    OPS 20 and minimum client 20 unchanged. The view editor has no group-filter UI: such a query is text-only (the
    existing "Edit as text" state), the condition kept as written.
