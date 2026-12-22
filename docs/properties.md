# Hiki: properties and types (M6 backend)

> Status: design for the M6 backend, 2026-11-14. Written while the user was away. Everything the user decided is in
> VISION.md §3 ("Backend decisions (decided 2026-11-14)", "Review of the backend proposals") and is not repeated as a
> question here. Every decision taken here without the user is marked **proposed** and collected in "Proposed (decide
> with the user)" at the end. No UI is part of M6's backend.
>
> **Second round (2026-11-14, user away):** the backend the approved page-properties UI needs (ui-properties.md B1–B6,
> §7 below) and the user's review of the first round's proposals (sharing needs the same value type; re-attaching is
> automatic with a "Keep separate" action; deleting a type in use asks). Changed sections say so; the notes are in
> "Implementation notes (second round)".
>
> **Subproperties and preview names (2026-11-15, VISION.md §3 "Subproperties in the type editor, preview names"):**
> subproperties of Group properties defined on the type and an optional preview name per property, §1.8 and §9;
> notes in "Implementation notes (subproperties)", decisions taken here are proposals 42–52.
>
> **Groups are containers (2026-11-15, VISION.md §3 "Groups are containers"):** a group is never missing or empty,
> only its subproperties are; converting a property to Group with a choice for its values; the sync conflict "a
> subproperty added to a property another device changed away from Group". §1.9 and §10; notes in "Implementation
> notes (groups are containers)"; proposals 47, 48 and 56 are rewritten, new decisions are proposals 57–66; the
> follow-ups (late writes into the subproperty, replacing proposal 61) are proposals 67–70.

It follows [operations.md](operations.md): every change is an operation, one pure `applyOperation` over a read view
returning `RowWrite`s with before/after images, inverses with undo preconditions, server order, rebase by unwind and
re-apply, snapshots.

## 1. The model

### 1.1 Entities

Four new row kinds join `Page` and `Block`. All have ids and are soft-deleted, never removed.

| Row (`EntityKind`, storage name) | Fields | Notes |
|---|---|---|
| `TypeDefinition` (`type`) | `id: TypeId, name, deleted` | Types are global. |
| `PropertyDefinition` (`property`) | `id: PropertyId, typeId, name, valueType, mayBeEmpty, shareable, defaultValue?, position, deleted, preview, parentId?, previewName?` | A property is defined inside exactly one type. `position` orders a type's properties (a subproperty's: among its siblings). `preview`: shown in the collapsed view of every page of the type (B1). `parentId`: the Group property it is a subproperty of (§1.8). `previewName`: what the preview calls it (§1.8). |
| `TypeMembership` (`membership`) | `pageId, typeId, deleted` | "Page implements type". Entity id `pageId:typeId`, so two devices adding the same type to the same page write the same row. |
| `PropertyValueRow` (`value`) | `pageId, path, value, position?, version, deviceId?, deleted, bulkMark?, bulkPrevious?` | One row per node of a page's property tree. Entity id `pageId:` + the path's storage key. |
| `PagePreviewOverride` (`preview`) | `pageId, path, show?` | One page's preview choice for one property (B2; top-level, or nested since §1.8): `show` true/false, null = no override (counts as deleted). Entity id `pageId:` + the path's storage key. Last writer wins. |

Ids are lowercase UUIDs like page ids. Names can be renamed freely, because nothing refers to a type or property by
name except ad-hoc and shareable values (1.4).

**Subtypes later (decided: not now).** A type row can get a `supertypes` field through a new change kind
(`type.setSupertypes`), and completeness/queries then walk the supertype chain. Nothing below assumes a type has no
supertypes except the functions that collect a type's properties, which is the one place to extend.

**Links later (decided).** A link value (a reference to a page instead of embedded values) will be a new value kind
`link` and a new value type `linkTo(typeId?)`. Embedding (`instance`) and linking stay separate concepts; the embedding
cycle check ignores links.

### 1.2 Value types (what a property declares)

`ValueType` is one of:

| `kind` | Fields | Meaning |
|---|---|---|
| `text`, `number`, `checkbox`, `date`, `dateTime` | | Primitives. |
| `select` | `choices: [{id, label}]` | Fixed choices defined on the property. Values store the choice **id**, so relabelling a choice changes no value. |
| `list` | `element: ValueType` | A list of any value type, nesting allowed (`list(list(text))`). |
| `type` | `typeId` | An embedded instance of a type (`deadline: Deadline`). |
| `group` | | An untyped group with any contents. **Proposed**: allowed as a declared type so that `contacts: [group]` is expressible ("lists of any value: primitives, types and groups"). |
| `tag` | | A tag picked from the workspace's tags (VISION §4; §1.10). |

Limits: at most 500 choices, labels 1–200 chars; value types nest at most 8 levels.

### 1.3 Values (what a page stores): own kind, always

Every value row stores its **own** kind, never "whatever the property declares":

| `kind` | Fields | Notes |
|---|---|---|
| `text` | `text` | ≤ 100,000 chars, no control characters except `\n`, `\t` (as block text). |
| `number` | `number` (a decimal string) | **Proposed**: kept as text so no precision is lost; `-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?`, ≤ 64 chars. |
| `checkbox` | `checked` | |
| `date` | `date` | `YYYY-MM-DD`, a real calendar date. |
| `dateTime` | `dateTime` | **Proposed**: a UTC instant in canonical ISO form (`2026-11-14T10:00:00Z`); time zones are a UI question. |
| `select` | `choiceId` | |
| `tag` | `tag` | The tag's normalized text (§1.10). |
| `empty` | | "Explicitly empty" (Option B). Not the same as a missing row. Never at a group: an empty written there is stored as `group` (§1.9). |
| `group`, `list` | | Container headers; the contents are child rows. |
| `instance` | `typeId` | Container header of an embedded type instance. |

Consequences, as suggested in the brief:
- **Completeness and "doesn't convert" are the same check.** A value whose kind does not match its declared type makes
  its page incomplete, and its old content is still there.
- **Sync stays safe across a retype.** A device that was offline during a retype pushes old-kind values; they are stored
  as they are and show as incomplete. Nothing is rejected, nothing is lost.

### 1.4 Paths: where a value lives

A row's `path` is a list of segments from the page down to the node (at most 32 segments):

| Segment | Wire form | Used for |
|---|---|---|
| property | `"p:<propertyId>"` | A **non-shareable** declared property. Keyed by id, so renaming a property touches no value. |
| name | `"n:<name>"` | An **ad-hoc** property (the page's own). `n:tags` is the built-in tags (B4). |
| shared | `"s:<shareKey>:<name>"` | A **shareable** declared property, keyed by its name and its value type's share key (second round). |
| element | `"e:<elementId>"` | A list element; order by the row's `position` (fractional index, like blocks). |

The storage key joins segments with `\u001F`; names cannot contain control characters, so it is unambiguous.

**Where a declared property's value lives** (`slotSegment(property)`): `p:<id>` if not shareable,
`s:<shareKey>:<name>` if shareable. The same rule applies at every level (page root, inside an instance).

**Share keys (second round, decided "sharing needs the same name *and* the same value type").** `ValueType.shareKey`
is a canonical string: `text`, `number`, `checkbox`, `date`, `dateTime`, `group`, `list(<element>)`,
`type(<typeId>)`, and for a select `select#<hash>`, a 64-bit FNV-1a of its sorted choice **ids** (labels are not
part of it: no value stores a label). Equal value types have equal keys. The key never contains `:`, so
`s:list(text):a:b` parses as key `list(text)`, name `a:b`. **Proposed**: two selects are "the same value type" only
with the same set of choice ids, so adding a choice to one of two shared selects stops the sharing (it is a retype,
which moves the values, see 2.3).

**Shareable merging falls out of the keys**:
- `Book.due: Date` and `Task.due: Date`, both shareable → both read `s:date:due`: one value.
- `Book.due: Text` and `Task.due: Date`, both shareable → `s:text:due` and `s:date:due`: two values, shown as
  `due [Book]`, `due [Task]` outside their types.
- one of them not shareable → it reads `p:<its id>`: two values.
- **A shareable property and an own (ad-hoc) property of the same name** share only if the own value's kind matches
  (decided). Since `n:due` and `s:date:due` are different keys, sharing happens by **adoption**: the set-based
  `property.adoptValues` (2.3) moves an own value into the property's empty slot if its kind matches (a list: every
  element too; an explicit empty carries no kind and is not adopted). Planned when a type is added to a page
  (`planAddType`), when a shareable property is created (`planAddProperty`) and when a property becomes shareable
  (`planSetShareable`). Values of another kind stay the page's own (with chips). **Proposed**: adoption is not
  re-checked later (an own `due` added afterwards on a page that has the type's `due` empty stays separate until the
  next add), and a retype or rename never adopts.

**Orphaned values need no rewriting.** A `p:<id>` or `s:…` row whose property was deleted, or whose type the page no
longer implements, is shown as one of the page's own (ad-hoc) properties under the property's last name (for `s:`,
`detachedFrom` is a live property reading that key, if any). This is "Keep values" when a type is removed from a page
at no cost (0 row writes). "Delete" tombstones them.

**Re-attaching is automatic (user decision 2026-11-14, second round).** Adding the type back re-attaches kept values,
because they are still in the type's slots. The UI shows a snackbar "Re-attached N values from Book" whose action
**Keep separate** moves them out again to own properties: `previewAddType` (before the add) reports which values
re-attach (`reattached`) and which own values are adopted (`adopted`); `planKeepSeparate` (after the add) rekeys them
to `n:<name>` (`name (2)`… if taken) and gives the vacated slots the type's defaults, as a fresh add would.
A value another active type of the page still reads is shared, not re-attached, and is not reported.

**Stray rows.** Concurrent edits can leave a live row whose parent is deleted, missing as a container, or of another
container kind (one device turns `address` into text while another sets `address.city`). Such rows are never dropped;
`resolvePageProperties` reports them as `strays` so the UI can show them. **Proposed** (the alternative, rejecting the
child edit, would cascade into the rest of the offline work).

### 1.5 Completeness (Option B, decided)

A **container** is the page root of a page with an active membership in `T`, or an `instance(T)` row. `T` is active on a
page if the membership is not deleted and the type is not deleted. For each non-deleted property `D` of `T`, look at the
live row at `container + slotSegment(D)`:

| Row | Result |
|---|---|
| none (missing or deleted) | **Missing** → incomplete |
| `empty` | complete if `D.mayBeEmpty`, else **EmptyNotAllowed** |
| kind matches `D.valueType` | complete; for `type(U)` the instance must itself be complete (issues reported with their nested path); for `list(E)` every live element must match `E` (an `empty` element is a mismatch) |
| otherwise | **KindMismatch(expected, actual)**; this is also "didn't convert after a retype" |

A **Group property** is the exception (§1.9, decided 2026-11-15): it is never Missing nor empty; its subproperties are
checked inside it whether or not its row is stored, and only a value of another kind at its slot is a KindMismatch.
"May be empty" means `D.allowsEmpty` (the flag, ignored on a Group).

A select value whose choice id is not among the property's choices is a mismatch. **Proposed**: an incomplete embedded
instance makes its container incomplete (a `Task` whose `deadline` lacks `due` is an incomplete `Task`).

### 1.6 Query by type (decided direction)

`T`'s instances are the pages with an active membership in `T` that are complete for `T`, plus every live `instance(T)`
row (at any depth, also inside lists) that is complete for `T`. A plain `due: date` is never a `Deadline`.

Which types contain which (`embeddingGraph`) is derived from the property definitions; it is used for the cycle check and
available to the UI. Finding instances does not need it: instance rows carry their type (indexed).

**Proposed**: an instance counts if the instance itself is complete, even if its page is incomplete for another type.
A deleted type has no instances.

### 1.6a Preview and tags (ui-properties.md B1–B4, second round)

- **Preview flag** (B1): `PropertyDefinition.preview`, set with `property.setPreview`. The type's preview properties.
- **Page overrides** (B2): `PagePreviewOverride` rows, set with `page.setPreview(pageId, path, show?)` on a top-level
  path (depth 1, not an element; since §1.8 also a subproperty's nested path). `value.rekey` of a top-level property moves its override along (renaming an own
  property; `planKeepSeparate` moves overrides from `p:`/`s:` to the own name too; `property.renameWithValues` moves
  them to a shareable property's new name, 2.3). An override on a path that names no property is ignored by
  `resolvePreview`, never rejected. **Proposed**: overrides do not follow the other bulk moves (retype of a shareable
  property, shareable flip, adoption, type deletion): a typed property's "Only this page"
  choice is lost when its value moves to another key that way; cheap to add later if wanted.
- **Resolution** (B3): `resolvePreview(pageProperties, overrides, registry)` (pure): per active type (in
  `activeTypes` order) its live properties with `preview` unless the page hides them, plus those the page shows, in
  property order; then the own properties (including values kept from a removed type) the page shows. Each item is
  `Missing`, `Empty` or `Present(row)`. A type with nothing to preview gets no line. `SqliteHikiStore.loadPagePreview`.
- **Tags** (B4): the own property `n:tags`, a list of text. Validation (`malformed`): at `n:tags` only a list header,
  below it only text elements, nothing deeper; `value.rekey` never touches `n:tags`; no type property may be named
  `tags` (trimmed, any case). `resolvePageProperties` returns them as `PageProperties.tags` (deduplicated
  case-insensitively, first spelling wins, by position) and never as an entry. `planSetTags(pageId, tags, rows,
  newElementId)`: one operation, normalized (trim, leading `#` removed), deduplicated, order kept; kept tags keep
  their element (moved only if the order changed), others deleted, new ones created. **Proposed**: tags dedupe
  case-insensitively; two devices adding the same tag store two elements that display once and are cleaned up by the
  next `planSetTags`.

### 1.6b Type icons, type order, own property types (the UI agent's gaps, second round)

Found while building the approved UI; same standards (operations, inverses, migrations, sync, tests):
- **Type icon**: `TypeDefinition.icon`, a Material Symbols name (`[a-z0-9_]`, 1–64 chars; null = the UI's default),
  set with `type.setIcon(typeId, icon?)`, last writer wins, undo with precondition "icon still ours".
- **Order of a page's types** ("in the order the types were added"): `TypeMembership.position` (fractional index),
  set with `page.moveType(pageId, typeId, position?)` (the membership must exist). `planAddType(…, memberships)` adds
  it after the page's other types (`positionAfterTypesOf`), also when a type is added back. `PageProperties.activeTypes`
  (and so `resolvePreview`'s lines) are ordered by position; memberships without one (written before) come first, by
  name. **Proposed**: a separate kind rather than a new field on `page.addType` (whose meaning stays); concurrent adds
  with the same position tie-break by type id; `page.moveType` also serves a later reorder.
- **Declared type of an own property** ("pages: Number" with no value yet) and **an own select's choices**:
  `PropertyValueRow.declaredType`, set with `value.declare(pageId, path, valueType?)` on an existing own row (last
  segment a name, not the tags). It survives `value.set`, delete/restore, `value.rekey` and sync; bulk reverts do not
  touch it. `planAddOwnProperty(pageId, name, valueType, rows)` writes the row (empty, or an empty list/group, or an
  instance) and the declaration in one operation; an own select's choices live in its declared `ValueType.Select`.
  `PropertyEntry.valueType` is what the UI shows and edits a row as (typed: the definition; own: the declaration;
  detached: the property it came from). **Proposed**: values are not validated against the declaration (like typed
  values, a mismatch is just shown); an empty own value declared with exactly a shareable property's type is shared
  (adopted); Keep separate and the type release declare the moved values' former types, so they keep their kind.

### 1.7 Defaults

A property's `defaultValue` is a value of its own kind (or `empty`, or an empty container header). `defaultRows(typeId)`
builds the rows a fresh instance of a type gets: every property with a default, and for `type(U)` properties with an
`instance(U)` default, `U`'s defaults recursively (no cycles by validation). Lists default to empty lists. The default is
used when a type is added to a page (planner, only for missing slots) and for new pages; it is never applied
retroactively by itself.

### 1.8 Subproperties of Group properties, preview names (2026-11-15)

User decision (VISION.md §3, 2026-11-15): a type can define subproperties of its Group properties (`ka.num`), with
the same settings as any property; a property can have a custom name for the preview ("KA number"); nested properties
can be previewed. Only Group properties get children: a type-valued property gets them from its type.

**Definition.** `PropertyDefinition.parentId` names the parent, a property of the **same type** whose declared value
type is `group`. It is set once, by `property.createChild` (§2.1), and never changes (moving a subproperty to another
parent is not a kind; reordering within the parent is `property.move`, positions compare among siblings). Nesting
goes up to `PropertyLimits.MAX_PROPERTY_NESTING` = 8 levels (a top-level property is level 1), the value-type bound.
Cycles cannot form: a parent exists before its child, and parents never change.

**Where a subproperty's value lives (proposed: the existing rule at every level).** Inside its parent's value: the
parent's slot in the container, then the subproperty's own `slotSegment`: `p:<childId>` if not shareable,
`s:<shareKey>:<name>` if shareable. `ka.num` with both non-shareable is `["p:<ka>", "p:<num>"]`; with a shareable
`ka` it is `["s:group:ka", "p:<num>"]`. Consequences: renaming a non-shareable subproperty touches no value; two
types whose shareable `ka: group` share one group also share the subproperties that are both shareable with the
same name and value type, and keep apart the others (each type's subproperties apply to the shared group); own
(`n:`) fields inside a typed group are the group's extra fields. `TypeRegistry.slotPathOf(propertyId)` computes the
path relative to a container.

**Applying, dormant.** A subproperty **applies** while it and every ancestor are not deleted and every ancestor
declares `group` (`TypeRegistry.isApplying`). Otherwise it is **dormant**: its definition is kept, nothing is
deleted, but it is not shown, not required, not filled, not previewed. That covers a deleted parent (its children "go
with it": no change of their own, so undoing the deletion or restoring the parent brings them back) and a parent
retyped away from Group. `TypeRegistry.liveProperties(typeId)` stays the **top-level** properties (so every caller
that treated a type's properties as a container's slots stays right); `liveChildren(propertyId)`,
`liveDefinitions(typeId)` (everything that applies, tree order), `descendants`, `propertyChain`, `dottedName`,
`previewLabel` are new.

**Containers.** A subproperty's containers (`propertyContainers(reader, property)`) are the live `group` rows at its
parent's slot in the parent's containers, recursively from the type's claimed containers (page roots and embedded
instances). Every set-based change uses them (`fillMissing`, `deleteValues`, `convertValues`, `relocateValues`,
`renameWithValues`, `adoptValues`), so subproperties work with the existing bulk changes, marks and undo. Since §1.9
the parent's group is a container whether or not its row is stored (missing, deleted, legacy empty: listed in
`Container.missingHeaders`); only a value of another kind at the parent's slot is not one. `fillMissing` writes the
missing headers first (marked, so undo removes them).
`slotReaders` inside a group are the subproperties of the Group properties reading that group (sharing at any level).

**Completeness** (rewritten by §1.9). For a Group property `D` with subproperties, at `D`'s slot: no row, a deleted
row, `group` or a legacy `empty` → each applying subproperty is checked inside it like a top-level property (Missing,
EmptyNotAllowed, KindMismatch, nested instances, lists, nested groups), issues with their full paths; another kind →
one `KindMismatch` for `D`. `D` itself is never Missing nor EmptyNotAllowed.

**Defaults.** `defaultRows` builds subproperties' defaults below every Group property (§1.9: its own default does not
matter); the group's header row is written when one of them has a default or its default is `group`
(`defaultRows(typeId, path, registry)`, or with `propertiesOf` returning every property of a type: subproperties are
taken from that list). `property.fillMissing` of a Group property with the value `group` also writes its
subproperties' defaults, as an `instance` gets its type's. Adding a subproperty: `planAddSubproperty(create, choice)`,
the same three choices as `planAddProperty`, applied to every group that lacks it (headers written where missing).

**Retype of the parent (Group → anything else; required by the brief to be defined).** The group values don't convert
(structural, §2.3), so `planRetype`'s dry run lists each as `fails` (those pages become incomplete, the group and
everything in it is kept), and `RetypePlan.dormantSubproperties` lists the subproperties that stop applying; their
definitions stay. Retyping back to Group (`RetypePlan.revivedSubproperties`) makes them apply again, and the values
are still there. A subproperty created concurrently after the retype is rejected (§3, §4.3).

**Deleting, removing.** `planRemoveProperty(group, Keep | Delete)` is unchanged: Delete deletes the group values, which
contain the subproperties' values; Keep leaves them, shown as the page's own group (the group's entry has the detached
fields as children). `previewRemoveProperty` counts one value per group and lists `subproperties`. Removing a
subproperty works like a top-level property, inside the groups. Type deletion (`type.releaseValues`) turns
subproperty values into own fields of the released own group (`n:num` inside `n:ka`), each declared with its former
type, deepest first.

**Resolved page properties.** `PropertyEntry.children`: for an entry whose value is a live `group` (typed or own), its
fields, resolved like the page's top level: one entry per slot of the applying subproperties of the Group properties
declaring it (merged where shared; `row` null when missing), then the group's other live fields (own `n:`, detached
`p:`/`s:`), with chips for clashing names. Instances keep listing nothing (their fields come from their type).

**Preview name.** `PropertyDefinition.previewName`, set and cleared with `property.setPreviewName` (validated like a
name: 1–200 characters, not blank, no control characters). It applies on every page of the type.

**Preview of nested properties.** `resolvePreview` walks `liveDefinitions` (tree order: `ka`, `ka.num`, `title`) and
shows those with `preview` (or a page override) at their full path; each item's `label` is the preview name, else the
property's name with its Group ancestors' (`ka.num`, **proposed**: unambiguous on a one-line preview where two groups
may both have a `num`; the leaf stays available as `name`). Values resolve like top-level ones: missing (also when the
group is missing), empty, present. **Page overrides (B2) on nested paths: allowed (proposed, least committal):**
`page.setPreview` accepts any path without a list element, `resolvePreview` applies an override on a subproperty's full
path, and the rename of a shareable property moves the overrides at and below its old path (a group's subproperties'
too). Own (ad-hoc) nested fields are not previewed.

### 1.9 Groups are containers (decided 2026-11-15)

User decision (VISION.md §3, "Groups are containers"): **a group is never missing or empty itself; only its
subproperties are.** It holds for typed Group properties (top-level or nested) and for own (untyped) groups. Converting
a property to Group asks what happens to its values; a subproperty added while another device changed its parent away
from Group gets a dialog instead of only "couldn't be saved".

**Group rows are kept; a group without a stored row reads as present (decided here, least disruptive, proposal 57).**
Group header rows stay what they were (every set-based kind, the stray rules, type release, conversions and the
"parent row must exist" check of `value.set` rely on them), but readers no longer need them: at a Group property's
slot, **no row, a deleted row, `group` or a legacy `empty`** all mean "the group is there". Only a value of another
kind (kept aside after a retype) is not a group. Writers make sure a child has its header: defaults, `fillMissing`
(`Container.missingHeaders`), `property.nestValues` and `planSetValue` write missing headers in the same operation.
Leaf-only storage (no header rows at all) was the alternative; it would have changed `value.set`'s parent check, the
release of a type, `deleteValues`, Keep separate and the dry runs for a gain the reading rule already gives.

**Completeness (replaces proposal 47).** A Group property is never `Missing` or `EmptyNotAllowed`; its applying
subproperties are always checked inside it, so a required `ka.num` on a page with no `ka` row is Missing (path
`ka/num`). A value of another kind at its slot is one KindMismatch (its subproperties not listed). A Group without
subproperties is always complete.

**Resolved entries and the preview.** `resolvePageProperties` gives a Group property's entry a **made-up `group` row**
where none is stored (`PropertyEntry.virtualGroup = true`, `row.version` the stored row's or 0), with its `children`
resolved (missing ones with `row = null`); fields below a header that is not stored are the group's, not strays.
`resolvePreview` therefore shows a previewed group as `Present` and `ka.num` as `Missing` ("KA number missing") on
every page where it has no value (replaces proposal 56).

**"May be empty" does not apply to a Group (decided here: reject what can be rejected, ignore the rest; proposal 58).**
- `property.create` / `property.createChild` of a Group with `mayBeEmpty = true` or an `empty` default: `malformed`
  (the change itself says so, no race involved).
- A flag that reaches a Group through a race or a retype (`property.setMayBeEmpty(true)` on a Group, a "may be empty"
  Text property retyped to Group) is **accepted, kept and ignored**: `PropertyDefinition.allowsEmpty` is
  `mayBeEmpty && !isGroup`, used by completeness. Retyped back, the flag counts again (like dormant subproperties).
  Rejecting `setMayBeEmpty` would put a harmless flag change into a device's rejected operations in either order.
- Planners refuse it: `planAddProperty` / `planAddSubproperty` with a Group and `mayBeEmpty`, an empty default,
  `LeaveEmpty` or `SetValue(empty)`; `planDuplicateType` copies `allowsEmpty` and drops an empty default of a Group.

**Explicit empties at a group are not stored any more (proposal 59).**
- **Apply normalises** an incoming `value.set(empty)` at a group (a Group property's `p:` slot, a shared `s:group:`
  key, an own property declared as a group or holding one) to `group`: the row exists, contents untouched. An old
  client's "set to empty" thus changes nothing visible (or writes the header). Normalising instead of rejecting keeps
  every order of a race with a retype to Group accepted, and convergence is untouched: every replica applies the same
  rule. `property.fillMissing(empty)` of a Group property writes `group` (with its subproperties' defaults). The
  inverse uses the stored value (`storedValueOf`), so undo works.
- **Migration** (client 8, server 6, `SharedSchema.groupsAreContainersM6e`): every `empty` at a group becomes `group`
  (deleted rows too), and a bulk change's remembered live empty there likewise. Converting to "group" rather than
  "absent" keeps an own group (declared as a group) a visible, fieldless own group.

**Own groups** follow the same rule: no explicit empty (normalised as above); removing an own group removes it with
its fields (`deleteSubtreeChanges`, unchanged).

**Defaults (checked).** A subproperty's default fills in when the type is added whatever the Group property's own
default: `defaultRows` writes the header when a descendant has a default. A Group with nothing to fill gets no row
(it is there anyway).

**Converting a property to Group** (`planRetype(…, ValueType.Group, toGroup)`, proposal 60). `RetypePlan.toGroup` is
the dialog's dry run (`GroupConversionPreview`: per value `pageId`, `path`, `oldValue`, `groupPath`, `canMove`,
`shared`; `pages`); the choice `ToGroupValues`:
- `MoveIntoSubproperty(childId, name)`: one operation `property.setValueType(group)`, `property.createChild(childId,
  name, old value type, the property's "may be empty" and default, first among the subproperties)`,
  `property.setPreview(child)` if the property was previewed, `property.setNestedInto(propertyId, childId)` (late
  writes, below), `property.nestValues(propertyId, oldType, childId)`.
- `KeepAside` (the default; today's retype): `property.setValueType` + `property.convertValues`; the values stay
  unconverted, pages incomplete.
- `Delete`: `property.setValueType` + `property.nestValues(propertyId, oldType, null)`.
`property.nestValues` is **set-based** (2.3): per container, the live value at the slot the property read as the old
type, unless it is a group already (kept from an earlier Group → other retype: it is the group again, its
subproperties revive), moves with its own rows (a list's elements, an instance's fields) to `<group>/<child slot>`
and a `group` header takes its place (or is written at the new shared key); a shareable property's value another
type still reads is **copied** (moving) or left alone (deleting); where the subproperty already has a value, or the
new shared key holds another kind, nothing moves (`canMove = false`). Rows below a scalar that belonged to an earlier
group are not the value's: they stay and are the group's fields again. Undo: the bulk mark, `property.delete` of the
child, the value type set back.

**Concurrent writes (user decision 2026-11-15, replaces proposal 61).** Old-kind values written **before** the
conversion in server order are moved too (set-based at apply time, like the other bulk kinds). A value of the old kind
written **after** it (an offline edit of `ka: "A-1"` landing after the conversion) **goes into the new subproperty**,
like the values converted before it:
- **The record.** "Move them into a subproperty" also plans `property.setNestedInto(propertyId, childId)`:
  `PropertyDefinition.nestedInto` (column `type_properties.nested_into`) names the subproperty that received the
  values. Keep aside and Delete plan `property.setNestedInto(null)` when an earlier conversion left one. It is an
  ordinary schema field: last writer wins, undone by setting the previous value back (`PropertyField.NestedInto`).
- **Apply** (`valueSetTarget`, pure in the state, so every replica decides the same at apply time, also when a client
  re-applies its pending operations after a rebase): a `value.set` at the slot `…/p:ka` of a Group property `ka` whose
  `nestedInto` is a live, non-group subproperty `num` of `ka` writes `…/p:ka/p:num` instead when the value is of
  `num`'s kind (or an explicit empty), and writes the `group` header at `…/p:ka` first if it has no live row. Below
  the slot, a list element (`num` a list) or a field of `num`'s instance type (`…/p:ka/<rest>`) goes to
  `…/p:ka/p:num/<rest>` if `num` has a live value on that page. Only while `ka` is live, a Group, keyed by id (not
  shareable) and its slot reads as the group (no row, deleted, `group`, legacy empty).
- **The inverse** uses the same target (`resolveValueSet`): the subproperty's row is set back or deleted, then the
  header deleted if the write created it, so undo restores exactly. The server's value-conflict rule (§4.2) compares
  with the row at the target, so overwriting the moved value is checked as any text overwrite (a bulk-marked moved
  value gives no copy).
- **Fallback (today's rule, the write lands where it says, last writer wins)**: after Keep aside or Delete (no
  record); a value of another kind than the subproperty's; the subproperty deleted, retyped to another kind or to
  Group; the property no longer a Group, or shareable (its old values lived at `s:<old kind>:ka`, which a late write
  still targets, so no header is replaced); the slot holding a value kept aside (it is replaced, as before); a
  redirected path beyond the depth limit. `value.delete`, `value.restore` and `value.move` of an old-kind row are not
  redirected: they find the tombstone the conversion left and change nothing visible.
- Bumps `OPS_VERSION` to 8 (an older client would apply the write at the slot and diverge); client migration 9, server
  schema 7 (`SharedSchema.nestedIntoM6f`).

**The sync conflict: a subproperty added under a property another device changed away from Group (proposal 62).**
The rejection travels as before (`malformed`, detail `PARENT_NOT_GROUP_DETAIL` = "the parent property is not a group",
stored with the operation in `rejected_operations`); no new wire field. `classifyRejection(operation, reason, detail,
registry)` (pure) returns `RejectionCause.RejectedSubproperty(parentId, parentName, parentValueType, childCreate,
operation)` for it (null for every other rejection). The dialog:
- **Discard**: `SyncStorage.discardRejected(operationId)` (new: the rejected operation is forgotten; until now
  rejected operations were never acknowledged, only kept).
- **Make “ka” a Group again**: `planRegroup(reader, cause, toGroup)` = the conversion above with the user's choice
  for the values the parent's pages got meanwhile, then the rejected operation's changes **unchanged** (their ids were
  never applied anywhere, so `num` keeps its id), one operation; after submitting it, `discardRejected`. If the parent
  is a Group again already (`parentIsGroupAgain`), only the rejected changes are resubmitted.

### 1.10 The `Tag` value type (G21, built 2026-11-15)

Decided (VISION §4, databases.md G3): "a property can hold a tag (e.g. `Subject.subjectTag: Tag`). The value is picked
from existing tags, follows tag renames, and lets the builder offer **Group by ▸ Subject (whose subjectTag is in
tags)** without code." Everything below that isn't in that sentence is **proposed** (71–78).

- **Value type and value**: `ValueType.Tag` (`{"kind":"tag"}`, share key `tag`) and `PropertyValue.Tag(tag)`
  (`{"kind":"tag","tag":"physics"}`, `ValueKind.Tag`, `PrimitiveKind.Tag`). The value is **the tag's text as the
  tags line stores it** (`normalizeTag`: trimmed, no leading `#`; 1–200 characters, no control characters; anything
  else is `malformed`). Tags have no ids, so a tag value is its text (71).
- **Relation to the built-in tags**: the built-in `tags` stays the page's own list of text (B4). A Tag value only
  names a tag; it doesn't add that tag to its own page (72). It matches a page's tags **ignoring case**, like every
  tag comparison (`in` on tags, the tags line's dedupe, proposal 12 of databases.md). A value may name a tag no page
  has (yet or any more): it is still valid, it just matches nothing (73); "picked from existing tags" is the picker's
  job (the UI offers the workspace's tags, as the `tags has` value menu does).
- **Tag renames**: there is no tag rename in Hiki yet (tags are text on each page). When one is built it must rewrite
  Tag values with the same text (ignoring case) in the same operation, set-based like `property.renameWithValues`
  (74, gap G29 in databases.md). Until then a case-only difference already doesn't matter.
- **Completeness**: a Tag property is complete with a `tag` value, or an `empty` when it may be empty; any other kind
  (a text written by an old client, a value kept after a retype) is a `KindMismatch`, kept beside it (§1.5).
- **Defaults**: a tag (validated like a value), `empty`, or none (§1.7).
- **Conversions** (`convertValue`, 75): text → tag: the normalized text (`#Physics ` → `Physics`); blank text →
  `empty`; text that leaves no valid tag (`#`) doesn't convert (kept, incomplete). select → tag: the choice's label,
  normalized. tag → text: its text; tag → select: the choice with that label, ignoring case. Nothing else converts
  to or from a tag (numbers, dates, checkboxes, containers). `[Text] ↔ [Tag]` elementwise, as for every list.
- **Language** (76): a Tag property reads as **Text** (`LangType.Text`, `LangValue.Text(tag)`), so
  `this.subjectTag in it.tags()` and `.group(pages(Subject).filter(s -> s.subjectTag in it.tags()))` type-check and
  match ignoring case; `it.subjectTag == "physics"` is the case-sensitive text equality of proposal 12. D4's index must
  map `PropertyValue.Tag` to `LangValue.Text` (a merge note: D4 is built in parallel).
- **Builder** (databases.md D2): a Tag field has the text operators (`fieldKind` = `Text`); `isTagField(field,
  registry)` tells the UI to offer the workspace's tags as values. "Group by ▸ Matching page" lists
  `matchingPageOptions(registry)`: every live top-level `Tag` property of every live type (77: not `[Tag]` lists, not
  subproperties). `GroupKey.MatchingPage` still reads back from a Text property's query (nothing breaks), it just
  isn't offered for one (78).
- **Sync**: like any scalar: last writer wins, no conflict copies (only text values get copies).

### 1.11 Select choices: order, colour and icon (OPS_VERSION 17, 2026-11-24)

Roadmap "Better select type"; the UI is ui-select.md (**proposed**, mockup `mockups/select-choices.html`).

- **Model.** `SelectChoice(id, label, color?, icon?)`. Order is the list order (as before). `color` and `icon` are
  absent unless set (`@EncodeDefault(NEVER)`), so an unstyled choice has exactly its old JSON and stored rows need no
  migration: rows written before 17 decode unchanged, strictly on the server too. Share keys (§1.4) stay the hash of
  the sorted choice **ids**: order, colour and icon never change which selects share.
  - `color`: a preset name (`ChoiceColors.PRESETS`: gray, brown, red, orange, yellow, green, teal, blue, purple, pink)
    or a custom seed `#rrggbb` (lowercase); null = the neutral default. Names, not colours: the app maps each to a
    tonal container/on-container pair per theme, a custom seed to the pair derived from it.
  - `icon`: an emoji (1–32 UTF-16 units, no whitespace or controls, at least one non-ASCII character) or a Material
    Symbols name (`[a-z0-9_]{1,64}`, as a type's icon); the two forms can't overlap. The UI offers emoji (the
    "add reaction" button, ui-select.md); symbols are accepted so a later "Icons" tab needs no new kind.
  - Validated wherever a value type is (`valueTypeProblem`): a bad colour or icon in any select is `malformed`.
- **Kinds** (type properties; the select may be the property's own type or its lists' element, a "multi-select";
  `declaredSelect`):
  - `property.moveChoice(propertyId, choiceId, afterChoiceId?)`: right after the anchor, null = first. Relative to a
    neighbour, never a whole list.
  - `property.setChoiceColor(propertyId, choiceId, color?)`, `property.setChoiceIcon(propertyId, choiceId, icon?)`:
    one field of one choice, last writer wins per choice and field (colour and icon set concurrently both survive).
  - `property.renameChoice(propertyId, choiceId, label)` (user decision 2026-11-24): the label, validated like a choice
    label (1–200 chars, no controls); concurrent renames of different choices both survive. Values hold ids, so none
    changes. The type editor's rename uses it instead of a whole-list retype.
  - **No effect, never a rejection,** when the choice or the anchor is gone or the property no longer declares a select
    (a concurrent removal or retype wins). A missing property is `notFound`, as for every `property.*` kind. Footprint:
    Schema Edit on the property's type (accounts.md A20).
  - Undo: set back (move back after the old predecessor); precondition `ChoiceIs(propertyId, choiceId, aspect, value)`:
    the colour, icon or predecessor is still ours; `alreadyInPlaceMirror` covers it.
- **Whole-list edits keep styles.** `property.setValueType` select → select stores the incoming list (its order, its
  labels, its set of choices) but every choice that already exists keeps its **stored** colour and icon
  (`keepChoiceStyles`); new choices take theirs (so undoing a removal brings the style back). A list planned from a
  stale state (another device's "Add choice", an older client that drops unknown fields) therefore never wipes a
  style. The change's inverse is computed with the same rule, so its precondition matches what was stored.
- **Own selects** (`value.declare`, page-local): styles ride in the declared type (whole-list last writer wins; no
  `keepChoiceStyles`, the page's own editor is the only writer in practice). The choice kinds don't reach them yet.
- **Older clients.** A client below 17 stops at the first `property.moveChoice/setChoice*` it pulls ("Update Hiki
  to keep syncing", operations.md §1.4). One that starts from a snapshot taken after styles exist reads them leniently
  and drops them locally (cosmetic; it still syncs). Its whole-list retypes can't wipe them on the server (above).
  Raising the server's `minOpsVersion` to 17 would close that cosmetic gap; not done (a deploy decision).

## 2. Change kinds

New kinds, in `CoreProtocol.OPS_VERSION` 2; the second round's (`property.setPreview`, `page.setPreview`,
`property.adoptValues`, `type.releaseValues`) and the changed meaning of `property.convertValues` and
`property.relocateValues` (share keys) are `OPS_VERSION` 3; `property.renameWithValues` (proposal 30) is
`OPS_VERSION` 4; `type.createDescription` and `page.copyBlocks` (§8) are 5; `property.createChild` and
`property.setPreviewName` (§1.8) are 6; `property.nestValues` and the changed meaning of `value.set` /
`property.fillMissing` with an empty at a group (§1.9) are 7. The value type and value kind `tag` (§1.10) are 11 (with
databases.md D11). `property.moveChoice`, `property.setChoiceColor`, `property.setChoiceIcon`, `property.renameChoice`, `ViewField.BoardColumnOrder` and the changed meaning
of `property.setValueType` for select → select (styles of staying choices kept, §1.11) are 17. Names are stable.

### 2.1 Types and properties (schema)

| `kind` | Fields | Inverse | Precondition at undo time |
|---|---|---|---|
| `type.create` | `typeId, name` | `type.delete` | none (soft delete) |
| `type.rename` | `typeId, name` | rename back | name still ours |
| `type.delete` | `typeId` | `type.restore` | still deleted |
| `type.releaseValues` | `typeId, keepValues` | bulk revert (2.3) | marks intact |
| `type.restore` | `typeId` | `type.delete` | not deleted |
| `property.create` | `propertyId, typeId, name, valueType, mayBeEmpty, shareable, defaultValue?, position` | `property.delete` | none |
| `property.createChild` | `propertyId, parentId, name, valueType, mayBeEmpty, shareable, defaultValue?, position` | `property.delete` | none (soft delete) |
| `property.setPreviewName` | `propertyId, previewName?` | set back | preview name still ours |
| `property.rename` | `propertyId, name` | rename back | name still ours |
| `property.renameWithValues` | `propertyId, name` | rename back + bulk revert + overrides set back (2.3) | name still ours, marks intact, overrides still ours |
| `property.setValueType` | `propertyId, valueType` | set back | value type still ours |
| `property.moveChoice` | `propertyId, choiceId, afterChoiceId?` | move back after the old predecessor | predecessor still ours |
| `property.setChoiceColor` | `propertyId, choiceId, color?` | set back | colour still ours |
| `property.setChoiceIcon` | `propertyId, choiceId, icon?` | set back | icon still ours |
| `property.renameChoice` | `propertyId, choiceId, label` | rename back | label still ours |
| `property.renameChoice` | `propertyId, choiceId, label` | rename back | label still ours |
| `property.setMayBeEmpty` | `propertyId, mayBeEmpty` | set back | flag still ours |
| `property.setShareable` | `propertyId, shareable` | set back | flag still ours |
| `property.setDefault` | `propertyId, defaultValue?` | set back | default still ours |
| `property.move` | `propertyId, position` | move back | position still ours |
| `property.setPreview` | `propertyId, preview` | set back | flag still ours |
| `property.delete` | `propertyId` | `property.restore` | still deleted |
| `property.restore` | `propertyId` | `property.delete` | not deleted |
| `page.addType` | `pageId, typeId` | `page.removeType` | membership still active |
| `page.removeType` | `pageId, typeId` | `page.addType` | membership still inactive |
| `page.setPreview` | `pageId, path, show?` | set back (null removes) | override still ours |

`property.setValueType` and `property.setShareable` change the schema only; values are converted or moved by the bulk
changes below, which the planners put into the same operation.

### 2.2 Values (one page)

| `kind` | Fields | Inverse | Precondition |
|---|---|---|---|
| `value.set` | `pageId, path, value, position?, baseVersion` | `value.set(old)` if the row was live, else `value.delete` | the value is still ours |
| `value.move` | `pageId, path, position` | move back | position still ours |
| `value.delete` | `pageId, path` | `value.restore` | still deleted |
| `value.restore` | `pageId, path` | `value.delete` | not deleted |
| `value.rekey` | `pageId, fromPath, toPath` | `value.rekey` back | the moved root still holds our value |

- `value.set` creates the row, overwrites it, or revives a tombstone. `position` is required when it creates a list
  element, must be null for non-element paths, and when given on an existing element also moves it. `baseVersion` is
  the last confirmed `version` the edit was made on (conflicts, 4.2).
- `value.delete` and `value.restore` touch **one row**. Deleting a container is planned as a delete of every live row
  in its subtree, deepest first (`deleteSubtreeChanges`), so undo restores exactly what was deleted. A descendant added
  concurrently stays live under a deleted parent: a stray, visible, not lost.
- `value.rekey` moves a live subtree to a new path (new rows written, old rows tombstoned). Used for renaming ad-hoc
  properties. Rejected with `alreadyExists` if the target has a live row. Element segments cannot be rekeyed into
  another list (**proposed**: lists reorder, they don't exchange elements).
- **Who may see and change values** (accounts.md A16 "Property access per share", **decided by the user
  2026-11-21**): workspace members follow their page level. Guests, link holders and organization members outside the
  workspace have a property access per share: `hidden` (they see the page's type chips and its tags, never a value:
  value rows and preview overrides aren't delivered to them at all, they sit in the `pageValues` row scope), `read`
  (every `value.*` and `page.setPreview` refused `readOnly`) or `edit` (as a page editor). Tags are visible to anyone who
  sees the page, but editing them is a value change. Whatever the property access, they never run `page.addType`,
  `page.removeType`, `page.moveType`, never create an own property (a `value.set` / `value.restore` / `value.rekey`
  onto an `n:<name>` without a live row, or `value.declare`); `property.adoptValues` with a page and a page-limited
  `value.revertBulk` follow the same rules.

### 2.3 Bulk changes (schema changes that touch many pages)

A schema change on a type used by 10k pages cannot be enumerated per page inside the operation limits (500 changes,
1 MB per request). **Deviation from the brief's hint ("one envelope with many changes")**: these are single **set-based**
changes whose rows apply computes deterministically from the state at apply time. That keeps them atomic (one change,
one server sequence), small, and correct for pages that gained the type concurrently. Every replica applies them in the
same order to the same state, so they converge like any other change.

| `kind` | Fields | Effect, on every container claimed by the property's type (1.5) |
|---|---|---|
| `property.fillMissing` | `propertyId, value` | Where the property's slot has no live row: write `value` (an `instance(U)` value also gets `U`'s default rows). Covers both "set a value for pages missing it" and "leave unset" (`value = empty`). |
| `property.deleteValues` | `propertyId` | Tombstone the slot row and its live subtree. For a shareable property, page containers where another active type still has a shareable property of that name are skipped. |
| `property.convertValues` | `propertyId, fromType, toType` | Convert every slot value (and list elements) with `convertValue(from, to)`; values that don't convert are left as they are (→ incomplete, old value kept). For a **shareable** property whose share key changes, the values also move to the new key (below). |
| `property.nestValues` | `propertyId, fromType, childId?` | Converting to Group (§1.9): each live value of the old type (at the slot the property read as `fromType`) that is not a group moves into the subproperty `childId` (header `group` in its place; copied where another property reads the old key; nothing where the child's slot is taken), or is deleted when `childId` is null. No-op unless the property declares `group` when it applies. |
| `property.relocateValues` | `propertyId, toShareable` | Move values between `p:<id>` and `s:<key>:<name>` after a shareable flip. To shareable: move unless the shared slot is taken (then the old value stays, detached). To not shareable: move, but **copy** where another property still reads the shared value (second round; was "always copy"). |
| `property.renameWithValues` | `propertyId, name` | Renames the property; if shareable, moves its values from `s:<key>:<old name>` to `s:<key>:<name>` (the old name is the one it has when the change applies), with the page preview overrides on those paths. Copy where another property still reads the old key; nothing where the new key already holds a live value. Not shareable: a plain rename. |
| `property.adoptValues` | `propertyId, pageId?` | Sharing with own values (1.4): where the shareable property's slot is empty and the container has a live own property of the same name and a matching kind, move it into the slot. Only on `pageId` if set. No-op for a deleted or non-shareable property. |
| `type.releaseValues` | `typeId, keepValues` | Before a type is deleted (2.5): on pages implementing it, each value of its properties (not read by another type of the page) becomes an own property `n:<name>` (`keepValues`) or is deleted; every embedded instance becomes an untyped `group` whose fields move to own names. Instances first, deepest first. |
| `value.revertBulk` | `mark` | Undo/redo of the bulk changes above (below). |

**Undo of bulk changes: marks.** Each row a bulk change writes records `bulkMark = "<operationId>#<changeIndex>"` and
`bulkPrevious = {value, deleted}`, the state before (a row that did not exist is remembered as a tombstone).
`value.revertBulk(mark)` **swaps** current and remembered state of every row still carrying the mark, so it is its own
inverse: undo and redo are the same change. Any later non-bulk write to a row clears its mark (`value.move` keeps it,
position is not part of the swap). The undo precondition `BulkIntact(mark, count)` holds while exactly `count` rows still
carry the mark; otherwise the undo reports a conflict (aspect `value`), and "Undo anyway" reverts the rows still marked.

Planners must not put two bulk changes that write the **same rows** into one operation unless the second keeps the
first's mark (the same-operation rule in the implementation notes). Since the second round planners do combine bulk
changes on one property where their rows are disjoint (`relocateValues` + `adoptValues`, `adoptValues` +
`fillMissing`) or where the same-operation rule makes the revert exact (`type.releaseValues` +
`property.convertValues` of a dependent; tested with undo).

**Retyping a shareable property (second round).** Its share key changes with its value type (`due: Text` →
`due: Date`), so `property.convertValues` relocates its values from `s:text:due` to `s:date:due` on every container
of its type: where another property still reads the old key (it shared the value), the value is **copied** and
converted, so that property keeps its own; otherwise it is **moved** and converted. A value that doesn't convert
moves (or is copied) with its old kind: incomplete, "kept beside it". Where the new key already holds a value (the
property now shares with another property of that type), nothing moves: the old value stays where it was, detached
if nothing reads it, and the dry run lists it under `fails`. So after retyping one of two merged properties they
stop merging, each keeps a value, and no value is attached to a property it did not belong to. The dry run
(`previewConversion`/`planConversion`) and apply share one computation, now including `targetPath`.

**Renaming a shareable property (proposal 30, resolved 2026-11-15).** Its key contains its name (`s:text:due` →
`s:text:deadline`), so a plain `property.rename` would leave its values under the old key, detached (shown as own
values). `planRenameProperty(propertyId, newName)` plans one set-based change, `property.renameWithValues`, which
renames the property and, on every container of its type (page roots and embedded instances), uses the retype's
rule (proposal 21):
- where the **new key already holds a live value** (another type's shareable property of that name and value type,
  or a value left there earlier), nothing moves: the old value stays where it was, detached if nothing else reads it.
  Nothing is overwritten and nothing is attached to a property it did not belong to;
- otherwise the subtree at the old key is **copied** where another property still reads the old key (it shared the
  value, and keeps its own) and **moved** everywhere else;
- a page's **preview override** on the old top-level path follows the same way (copied, moved, or left with a value
  that stays), unless the new path has an override of its own; it also follows where the value is missing (the
  override is the page's choice for the property). Overrides carry no bulk mark, so the change's inverse sets each
  one it wrote back (`page.setPreview`, precondition `PreviewIs`);
- an own value `n:<new name>` is a different key and is never adopted (proposal 20).

The old name is the property's name **when the change applies**, not when it was planned, so two devices renaming
the same property end with the values under the name that wins (server order), and values written before the
rename in server order move with it. An edit made offline on the old key and ordered after the rename lands on the
old key: shared with the property that still reads it, or a detached own value; nothing lost (`PropertyRaceTest`,
both orders). A non-shareable property is keyed by id: the change is a plain rename (only the property row is
written, the inverse is `property.rename` back). The planner emits the same change in both cases, so a concurrent
shareable flip ordered before the rename is handled too. Undo: `property.rename` back, `value.revertBulk` of the
moved rows, the overrides set back; all existing undo kinds with their "already in place" mirrors, so none was
added. `property.rename` itself is unchanged (released kind); planners and the type editor use the new kind.

**Retype dry run (user decision 2026-11-14):** the values that won't convert must be shown inside the retype flow.
`previewConversion(reader, propertyId, fromType, toType)` is a pure (read-only) function returning, per affected row,
`Converts(pageId, path, old, new)` or `Fails(pageId, path, old)`. `property.convertValues` in apply calls **the same
function** and writes exactly its `Converts`, so preview and result cannot diverge on the same state. `planRetype`
returns the preview plus the operation `[property.setValueType, property.convertValues]`.

**Conversion rules (`convertValue`)**, all **proposed**:
- `empty` and same-kind values stay as they are; `select → select` keeps choice ids that still exist.
- text → number: trimmed text in number syntax. text → checkbox: `true/yes/1/x` and `false/no/0` (case-insensitive).
  text → date: `YYYY-MM-DD`; text → dateTime: canonical UTC instant. text → select: a choice whose label equals the
  trimmed text, case-insensitive. Blank text → `empty` for every target.
- number/checkbox/date/dateTime/select → text: canonical text (`true`/`false`, the choice's label from `fromType`).
- number → checkbox: `0` → false, `1` → true. checkbox → number: `0`/`1`. date ↔ dateTime: midnight UTC / UTC date.
- `list(A) → list(B)`: elementwise. Anything structural (scalar ↔ list, scalar ↔ instance, instance ↔ instance of
  another type, group ↔ anything) doesn't convert.

### 2.4 Planners (pure, in core): the dialog options as operations

| User action (VISION) | Planner | Operation |
|---|---|---|
| Add a type to a page / new page of a type | `planAddType` | `page.addType` + `value.set` for each missing slot with a default (nested defaults too; not for slots an own value is adopted into) + `property.adoptValues(p, page)` per shareable property. Kept values re-attach (1.4). |
| … which values re-attach / are adopted (snackbar) | `previewAddType` (pure, before the add) | `AddTypeReport(reattached, adopted)` |
| … **Keep separate** (the snackbar's action) | `planKeepSeparate` | `value.rekey` slot → `n:<name>` per value + `value.set` of the defaults of the vacated slots |
| Remove a type from a page: **keep** values | `planRemoveType(Keep)` | `page.removeType` (values stay, shown as ad-hoc) |
| Remove a type from a page: **delete** values | `planRemoveType(Delete)` | `page.removeType` + `value.delete` for the subtrees of the type's slots (shareable slots still read by another type are kept) |
| Add a property to a type, existing pages: **set value** | `planAddProperty(SetValue(v))` | `property.create` + `property.fillMissing(v)` |
| Add a subproperty to a Group property (same three choices) | `planAddSubproperty(create, choice)` | `property.createChild` (+ `property.adoptValues`) (+ `property.fillMissing`) in every group, headers written where not stored (§1.8, §1.9) |
| … **leave incomplete** | `planAddProperty(LeaveIncomplete)` | `property.create` |
| … **leave unset** (only if empty allowed) | `planAddProperty(LeaveEmpty)` | `property.create` + `property.fillMissing(empty)`; refused by the planner unless `mayBeEmpty` |
| Remove a property from a type: **keep** | `planRemoveProperty(Keep)` | `property.delete` |
| … **delete** | `planRemoveProperty(Delete)` | `property.deleteValues` + `property.delete` |
| Retype | `planRetype` | preview + `property.setValueType` + `property.convertValues`; for a Group property also `dormantSubproperties` / `revivedSubproperties` (§1.8) |
| Retype **to Group**: move into a subproperty / keep aside / delete (§1.9) | `planRetype(…, ValueType.Group, ToGroupValues…)` | `RetypePlan.toGroup` dry run; `setValueType` + (`createChild` + `setPreview`? + `nestValues(child)` / `convertValues` / `nestValues(null)`) |
| A value inside a group whose row may not be stored (§1.9) | `planSetValue` | `value.set(group)` for each missing ancestor header + `value.set` |
| Subproperty conflict: **Make “ka” a Group again** (§1.9) | `classifyRejection`, `planRegroup` | the conversion to Group + the rejected operation's changes; **Discard** = `SyncStorage.discardRejected` |
| Rename a type's property | `planRenameProperty` | `property.renameWithValues` (2.3) |
| Flip shareable | `planSetShareable` | `property.setShareable` + `property.relocateValues` (+ `property.adoptValues` when becoming shareable) |
| Delete an ad-hoc property / a container | `deleteSubtreeChanges` | `value.delete` × rows |
| Delete a type in use (dialog) | `previewTypeDeletion` (dry run), `planDeleteType` | see 2.5 |
| Set the tags | `planSetTags` | `value.set`/`value.move`/`value.delete` on `n:tags` |
| Preview: "All “Book” pages" / "Only this page" | — | `property.setPreview` / `page.setPreview` |

### 2.5 Deleting a type that is in use (user decision 2026-11-14, second round)

Replaces the first round's "a deleted type makes its memberships inactive" (old Proposed 13): the user is asked.

**Dry run** `previewTypeDeletion(reader, registry, typeId) → TypeDeletionPreview` (read-only;
`SqliteHikiStore.previewTypeDeletion(typeId)`): `pages` (each page implementing the type with its `values` in the
type's slots; shared values another type of the page reads are not listed, they stay), `instances` (every live
embedded instance, at any depth, also own and in lists), `dependentProperties` (live properties of other live types
whose value type embeds the type, directly or as list element), `valueCount`, `isUnused` (no dialog needed).

**Dialog answers → one operation** `planDeleteType(typeId, pageValues, dependents, dependentChoices)`:
- `pageValues`: `Keep` (values become own properties, `n:<name>`, `name (2)` if taken) or `Delete`.
- per dependent property: `KeepAsGroup` (the default: the property is retyped with the type replaced by `group`,
  `deadline: Deadline` → `deadline: group`, `[Deadline]` → `[group]`, with the conversion that moves shareable values
  to their new key) or `Remove(Keep | Delete)` (`property.delete`, with `property.deleteValues` first for Delete).
- **Embedded instances always become untyped groups** whose fields are own properties (**proposed**: the least
  committal answer, nothing nested is lost; deleting them is "Remove dependent property, delete values", and own
  values holding instances simply become groups).
- Order: `property.deleteValues` of dependents removed with their values → `type.releaseValues(typeId, keep)` →
  `property.setValueType` + `property.convertValues` of dependents kept as groups → `property.delete` of removed
  dependents → `type.delete`. One undo step; the undo restores everything (tested).

**Concurrency (fallback, proposed).** `type.releaseValues` is set-based, so a page that gains the type before the
deletion in server order is released too (with the user's answer, though the dialog did not list it). A page that
gains the type **after** the deletion keeps an inert membership (the type is deleted): no completeness warning, not an
instance, its values in the type's slots show as its own properties (`detachedFrom` the type's property), and
`PageProperties.inactiveTypes` lists the deleted type so the UI can show it (e.g. a "deleted type" chip with Remove).
Nothing is lost; restoring the type re-attaches them. Concurrent `value.set`s on released slots likewise land as
detached own values beside the released ones. Rejecting the late `page.addType` instead would cascade into everything
the other device built on it, so it is not done.

Each is one operation, hence one undo step, and undoable whichever dialog option was chosen.

## 3. Validation (identical on client and server)

Rejections are only for real impossibilities, as in operations.md §2:
- **Well-formed** (`malformed`): ids are UUIDs; type and property names 1–200 chars, not blank, no control characters;
  a property may not be called `tags` (trimmed, any case; B4); paths 1–32 segments, every segment well-formed, a `p:`
  segment's id a UUID, an `s:` segment's share key 1–200 of `[A-Za-z0-9()#-]`; the tags (`n:tags`) only as a list of
  text elements, never rekeyed; a preview override never on a path with a list element (top-level only until §1.8); values as in 1.3; value types as in 1.2;
  `position` as for pages; `baseVersion ≥ 0`; `value.set` with a position on a non-element path, or a creating element
  set without one; `fromType == toType` in `convertValues` is allowed (no-op).
- **Subproperties** (§1.8, `malformed`): `property.createChild`'s parent must declare `group` when it applies (a
  deleted parent is accepted: the trash never rejects; `notFound` if it does not exist); the type is the parent's, so
  "a parent of another type" cannot be expressed; nesting beyond 8 levels is rejected. A preview name is validated like
  a name. A preview override may name any path without a list element. The non-group parent's rejection detail is
  `PARENT_NOT_GROUP_DETAIL` (stable: `classifyRejection` recognizes the conflict by it, §1.9).
- **Groups are containers** (§1.9, `malformed`): `property.create` / `property.createChild` of a Group with
  `mayBeEmpty = true` or an `empty` default; `property.nestValues` naming a child that is not the property's. Not
  rejected (normalised): an `empty` written to a group, a "may be empty" flag reaching a Group later.
- **Existence** (`notFound`): the page, type and property a change names must exist (deleted ones count, as with
  pages); a value path's parent row must exist (any state); an `instance(T)` value's type must exist; a `p:` segment's
  property must exist; `value.move`/`delete`/`restore`/`rekey` need the row. `*.create` of an existing id:
  `alreadyExists`.
- **Embedding cycles** (`cycle`, decided: reject): `property.create`, `property.setValueType` and `property.restore` are
  rejected if the new edges close a cycle in the embedding graph (non-deleted properties of all types, deleted types
  included so a later restore cannot close one). `T.x: T` is a cycle.
- **Not rejected** (**proposed**): duplicate type names and duplicate property names in a type. Two devices can create
  `Book` offline; rejecting the second would cascade into everything built on it. `findNameClashes` reports them, and
  the UI checks before emitting (`isTypeNameAvailable`). Using deleted types, properties or memberships is accepted
  ("the trash never causes a rejection").
- **Limits**: the existing ones (500 changes per operation, 1 MB per request). A value row is bounded by the text limit;
  a select by 500 choices.

## 4. Sync and conflicts

### 4.1 Order and convergence

Everything is ordered by `serverSequence` and applied by the same pure apply, so replicas converge. Rebase works
unchanged: before-images are per row and per kind (operations.md §6.4). Bulk changes are deterministic functions of the
state they apply to.

### 4.2 Conflict rules

- **Schema fields** (names, value type, flags, default, position, deleted): per-field last writer wins by server order.
  A lost name is like a lost page title: no copy (operations.md, `page.rename`).
- **Memberships**: one row per (page, type), last writer wins. Add/add is idempotent; add/remove ends as the later.
- **Values**: per row last writer wins. A `confirmed` write sets `version = serverSequence`, `deviceId`.
  **Conflict copy** (same idea as block text, operations.md §6.5): if a `value.set` overwrites a **live text** value
  whose `version > baseVersion`, written by another device, not empty, not equal to the new value, and **not last
  written by a bulk change** (a filled default is not someone's text), the server appends one server operation with
  a `value.set` of a new ad-hoc text property `⚠ Conflict copy from Anna: <name>` (Anna: who wrote the overwritten value, the row's `deviceId` mapped to its principal; unnamed `⚠ Conflict copy: <name>` where no name is known, rtc.md §2.5) (` (2)`, ` (3)`, … if taken) at the page's top
  level. **Proposed**: only text values get copies; numbers, dates, checkboxes and choices are last writer wins.
  `detectValueConflict` is the pure rule.
- **Delete vs. edit** of a value: as for blocks. Set then delete: tombstoned (the row keeps its content). Delete then
  set: revived.

### 4.3 Concurrent "delete type" vs. "use type" (and friends)

| Concurrent | Result after server order |
|---|---|
| `type.delete(T)` (planned with `type.releaseValues`) vs `page.addType(P, T)` | Both accepted. Add first: `P` is released with the user's answer. Delete first: the fallback of 2.5 (inert membership, values shown as own, nothing lost; `type.restore(T)` re-attaches). |
| `page.removeType(P, T)` (keep) vs another device re-adding `T` to `P` | Re-attach is automatic (decided); on the device that re-adds, `previewAddType` reports it (snackbar, Keep separate). On other devices the values simply appear in `T`'s group again after sync: visible, not silent (accepted by the user's decision). |
| `property.setValueType` + `convertValues` of a shared property vs a `value.set` of the shared value | Edit first: the converted copy includes it. Retype first: the edit lands on the old key, which the other property still reads; the retyped property keeps its converted copy. Nothing lost (tested both orders). |
| `property.renameWithValues` of a shareable property vs a `value.set` (or `page.setPreview`) on the old key | Edit first: the rename moves (or copies) it to the new key. Rename first: the edit lands on the old key, read by the other property that shares it, else a detached own value. Nothing lost (tested both orders). Two renames: the values end under the later name. |
| `planSetTags` on two devices | Both lists' elements survive; duplicates display once and the next `planSetTags` removes them. |
| `property.adoptValues` vs an own value written concurrently | Adoption is set-based at apply time; `planAddType` writes defaults before adopting, so a concurrent own value never overwrites a default; it stays the page's own. |
| `type.delete(T)` vs `value.set` of a `T` slot | Accepted; the value stays (ad-hoc while `T` is deleted). |
| `property.delete(D)` vs `value.set` of `D`'s slot | Accepted; the value is detached (ad-hoc). |
| `page.removeType(P, T)` vs `value.set` on a `T` slot of `P` | Accepted; detached value (ad-hoc). |
| `property.fillMissing(D)` vs a page gaining `T` | If the membership is ordered first, the page is filled too (set-based). |
| `property.convertValues` vs an offline edit of an old-kind value | The edit lands after: an old-kind value → incomplete, nothing lost. |
| Two `property.create` closing a cycle (`A.x: B`, `B.y: A`) | The second is rejected (`cycle`) and kept in the device's rejected operations, with everything that depended on it. |
| Two `type.create` with the same name | Both accepted; a name clash the UI shows. |
| A value under a container another device deleted or retyped | Stray row, reported, not lost. |
| `property.createChild(ka.num)` vs `property.delete(ka)` | Both accepted in either order: `num` is dormant while `ka` is deleted, its values (inside the kept group) stay, shown as the group's own fields; restoring `ka` brings both back (`PropertyRaceTest`). |
| `property.createChild(ka.num)` vs a retype of `ka` away from Group | Create first: accepted, then dormant with the retype; its values stay inside the old group (incomplete, kept). Retype first: the create is rejected (`malformed`, `PARENT_NOT_GROUP_DETAIL`), with everything that depended on it, and kept in the device's rejected operations; the app classifies it (`classifyRejection`) and offers Discard (`discardRejected`) or Make “ka” a Group again (`planRegroup`). Either order ends in the same shape after the regroup (`PropertyRaceTest`, §1.9). |
| A conversion to Group (`property.nestValues`) vs an old-kind `value.set` of the property | Edit first: moved into the subproperty (set-based). Conversion first ("Move them into a subproperty"): the edit goes into the subproperty too (`property.setNestedInto`, `valueSetTarget`); after Keep aside or Delete it lands at the slot, last writer wins (§1.9). |
| A conversion to Group vs another retype of the property | The later one wins the value type. Conversion last: it converts the values the other retype left (set-based). Other retype last: the groups don't convert (kept, incomplete), the new subproperty is dormant with its moved values inside the kept groups. Nothing lost. |
| `value.set(empty)` of an old client at a group vs anything | Stored as `group` in every order (normalised by apply), never rejected. |
| A value set at `ka.num` vs `ka`'s group being deleted or retyped | As any value under a container: kept (a stray under a deleted group, or inside the kept old group). |

## 5. Storage

### 5.1 Shared tables (core `SharedSchema`, client migration 4, server schema 2)

```sql
CREATE TABLE types(id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL, deleted INTEGER NOT NULL DEFAULT 0)
CREATE TABLE type_properties(id TEXT PRIMARY KEY NOT NULL, type_id TEXT NOT NULL, name TEXT NOT NULL,
    value_type TEXT NOT NULL, may_be_empty INTEGER NOT NULL, shareable INTEGER NOT NULL, default_value TEXT,
    position TEXT NOT NULL, deleted INTEGER NOT NULL DEFAULT 0)
CREATE TABLE type_memberships(id TEXT PRIMARY KEY NOT NULL, page_id TEXT NOT NULL, type_id TEXT NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0)
CREATE TABLE property_values(id TEXT PRIMARY KEY NOT NULL, page_id TEXT NOT NULL, path TEXT NOT NULL,
    property_id TEXT, instance_type_id TEXT, value TEXT NOT NULL, position TEXT,
    version INTEGER NOT NULL DEFAULT 0, device_id TEXT, deleted INTEGER NOT NULL DEFAULT 0,
    bulk_mark TEXT, bulk_previous TEXT)
-- indexes: type_properties(type_id); type_memberships(type_id, deleted), (page_id);
--          property_values(page_id, path), (instance_type_id, deleted), (bulk_mark)
```

`value_type`, `default_value`, `value` and `bulk_previous` are the JSON wire forms. `property_id` (the last segment's
property id) and `instance_type_id` are derived columns for the indexes, written from the row, never read back as truth.

The client gets the same tables through migration 4, plus `snapshot_*` staging copies for snapshot downloads. The server
(raw SQL through SQLDelight's driver, as before) goes from schema 1 to 2 by creating them; a test migrates an existing
version 1 database on each side.

**Second round** (`SharedSchema.previewTablesM6b`, frozen; client migration 5, server schema 3; tests migrate a
version 4 client and a schema 2 server database with data):

```sql
ALTER TABLE type_properties ADD COLUMN preview INTEGER NOT NULL DEFAULT 0
CREATE TABLE page_previews(id TEXT PRIMARY KEY NOT NULL, page_id TEXT NOT NULL, path TEXT NOT NULL, show INTEGER)
CREATE INDEX page_previews_by_page ON page_previews(page_id)
ALTER TABLE types ADD COLUMN icon TEXT
ALTER TABLE type_memberships ADD COLUMN position TEXT
ALTER TABLE property_values ADD COLUMN declared_type TEXT
-- client only (migration 5): the staging copies, and per-device UI state (B6), never synced, not in snapshots
ALTER TABLE snapshot_type_properties ADD COLUMN preview INTEGER NOT NULL DEFAULT 0
CREATE TABLE snapshot_page_previews(…)
CREATE TABLE local_page_state(page_id TEXT PRIMARY KEY NOT NULL, properties_expanded INTEGER NOT NULL DEFAULT 0)
```

**Subproperties** (`SharedSchema.subpropertiesM6d`, frozen; client migration 7, server schema 5; tests migrate a
version 6 client and a schema 4 server database with data):

```sql
ALTER TABLE type_properties ADD COLUMN parent_id TEXT      -- NULL: a top-level property
ALTER TABLE type_properties ADD COLUMN preview_name TEXT
-- client only: the same two columns on snapshot_type_properties
```

**Groups are containers** (`SharedSchema.groupsAreContainersM6e`, frozen; client migration 8, server schema 6; a data
step, no new column; tests migrate a version 7 client and a schema 5 server database with data): an `empty` value at
a group (the last path segment `p:<id>` of a Group property, `s:group:…`, or `n:…` declared as a group) becomes
`group`, deleted rows included; a bulk change's `bulk_previous` of a live `empty` there likewise. The server's
operation log is not rewritten (replaying applies the same normalisation). Not migrated (accepted, pre-release):
before-images of pending operations in a client's outbox (an unwind may bring back an `empty` that readers treat as
the group anyway), and the "may be empty" flags and empty defaults of Group properties (ignored, §1.9).

No data migration for share keys: shareable values stored under `n:<name>` by the first round are now own values
(nothing lost; adding the type again adopts them where the kind matches). Pre-release data; accepted.

### 5.2 Read view

`RowReader` gains point lookups (`type`, `property`, `membership`, `value`); `TreeReader` gains the set queries apply
and the planners need: `propertiesOfType`, `membershipsOfPage`, `pagesImplementing`, `instancesOf`, `valuesOfPage`,
`valuesMarked`. The per-operation overlay merges rows written earlier in the operation into each of them, as it already
does for `childPages`.

### 5.3 Query-by-type index: computed (decided here, **proposed**)

Instances are found through two indexes (memberships by type, instance rows by type) and completeness is computed per
candidate with the pure functions over the candidates' rows and the type registry. No derived table: nothing to keep
consistent across rebases and snapshots. Measured numbers are in "Implementation notes"; a derived completeness table
can be added later if they become too slow.

### 5.4 Snapshot

New NDJSON lines `{"type":…}`, `{"property":…}`, `{"membership":…}`, `{"value":…}` (after pages and blocks, before the
end line), and since the second round `{"preview":…}` after the values; `end` gains `typeCount`, `propertyCount`,
`membershipCount`, `valueCount`, `previewCount` (default 0). A client refuses a
snapshot whose `serverOpsVersion` is newer than its own (it would drop rows it does not understand) and reports
"update required", like an unknown kind in a pull.

## 6. Tests

- Core unit tests per kind: apply, validation failures, inverse, precondition; bulk changes on several containers with
  undo/redo via marks; completeness truth table; shareable merging; instance discovery in nested lists; cycle detection;
  conversion table; retype preview equals the apply result; planners for every dialog option including undo.
- Serialization round trips and a golden JSON per new kind.
- Property-based: random property changes in `RandomChanges`; apply + inverse restores the visible state; before-images
  restore exactly.
- Differential in-memory vs SQLite view; migration tests (client 3 → 4, server 1 → 2).
- Server integration: push/pull of the new kinds, rejections (cycle, unknown ids, malformed and oversized values),
  value conflict copies, snapshot with the new rows, security checks on the new paths.
- Convergence simulation extended with types, properties, memberships, values and bulk changes; "no text lost"
  extended to text values.

## 7. Required by the page-properties UI: implemented (second round, 2026-11-14)

The approved page-properties UI ([ui-properties.md](ui-properties.md)) needed six additions ("⚠ Backend work
required", B1–B6). All are implemented, synced where they are user data, with undo and tests. What the UI calls:

| | What | API |
|---|---|---|
| B1 | A type's preview properties | `Change.PropertySetPreview(propertyId, preview)`; `PropertyDefinition.preview` |
| B2 | "Only this page" | `Change.PageSetPreview(pageId, path, show: Boolean?)` (null removes); follows `value.rekey` (`planRenameAdHocProperty`) and `planKeepSeparate` |
| B3 | The collapsed view | `resolvePreview(pageProperties, overrides, registry)` (core, pure); `SqliteHikiStore.loadPagePreview(pageId)` |
| B4 | Tags | `PageProperties.tags`; `planSetTags(pageId, tags, pageRows, newElementId)`; `ReservedProperties.TAGS` / `TAGS_PATH`, `isReservedPropertyName` |
| B5 | "+ Add property" | `SqliteHikiStore.loadPropertyUsage()` once when the add row opens (one SQL aggregation), then per keystroke `suggestPropertyNames(usage, query, namesOnThisPage, limit = 5)` → `AdHocNameUsage(name, pageCount, usualValueType)`; the type dropdown `rankTypeChoices(registry, usage)` → `TypeUsage(TypeChoice.Primitive(kind) / TypeChoice.Type(typeId), count)` |
| B6 | Collapsed / expanded per page | `SqliteHikiStore.isPropertiesExpanded(pageId)`, `setPropertiesExpanded(pageId, expanded)`, `expandedPropertiesPages()` (table `local_page_state`; no operation, no sync, no undo) |
| Gap | Type icon | `TypeDefinition.icon`; `Change.TypeSetIcon(typeId, icon?)`; `isValidTypeIcon` |
| Gap | Types in the order added | `PageProperties.activeTypes` (ordered); pass `memberships = …` to `planAddType`; `Change.PageMoveType(pageId, typeId, position?)`, `positionAfterTypesOf` |
| Gap | Own property type / own select choices | `planAddOwnProperty(pageId, name, valueType, rows)`; `Change.ValueDeclare(pageId, path, valueType?)` (changing an own select's choices = declare again); `PropertyEntry.valueType`, `PropertyValueRow.declaredType` |

**Proposed (B5):** an own name's "usual type" is its most common kind across live pages (not in the trash
themselves; pages under a trashed parent still count); a list's element type is the most common element kind of that
name; explicit empties and own selects count for the name but not for its type; the tags and conflict copies are not
suggested. Type usage counts live property definitions of live types plus own top-level values; a list counts for
"List" and a list of a type also for that type. Ties: primitives in their fixed order, then types by name.
**Proposed (B6):** stored in the client database (`local_page_state`, only expanded pages are stored), not in the
app's key-value settings, so it scales to 10k pages and is testable in storage; the app may cache it.

The review's dialogs and actions:

| UI | API |
|---|---|
| Add a type (re-attach automatically) | `previewAddType(...)` before, then submit `planAddType(...)`; snackbar count `report.reattached.size` (+ `adopted`, proposed) |
| Snackbar action **Keep separate** | `planKeepSeparate(pageId, typeId, report.reattached (+ adopted), registry, pageRowsAfterTheAdd)` |
| Remove a type from a page (Keep / Delete values) | `planRemoveType(..., OrphanedValues.Keep/Delete, ...)` (unchanged) |
| Delete a type: dialog content | `SqliteHikiStore.previewTypeDeletion(typeId)` → pages + values, instances, dependent properties; `isUnused` → no dialog |
| Delete a type: the answers | `planDeleteType(typeId, OrphanedValues.Keep/Delete, preview.dependentProperties, mapOf(propertyId to DependentPropertyChoice.KeepAsGroup / Remove(Keep/Delete)))` |
| Retype dry run (shared properties now move) | `planRetype` → `RetypePlan.preview` (`converts`/`fails` with `path` and `targetPath`) |

## 8. Required by the type-editor UI: implemented (2026-11-15)

The approved type editor ([ui-types.md](ui-types.md), 2026-11-15) needed six additions ("⚠ Backend work required",
T1–T6). All are implemented, synced where they are user data, with undo and tests. What the UI calls (store =
`SqliteHikiStore`, core functions in `io.hiki.core.properties`, `TypeEditor.kt`):

| | What | API |
|---|---|---|
| T1 | Type description as blocks | Page id `descriptionPageIdOf(typeId)` (core model). Read: `store.loadTypeDescriptionPage(typeId): Page?`, blocks with `store.loadBlocks(descriptionPageIdOf(typeId))`. Write: the ordinary block changes on that page; the **first** operation that writes a block puts `planDescriptionPage(typeId, store.loadTypeDescriptionPage(typeId))` in front (`type.createDescription`, empty when the page exists). `Page.descriptionOf` / `Page.isTypeDescription` mark the page. Excluded from `HikiStore.loadAllPages()` (tree, trash, link picker) and `searchPages` |
| T2 | Type summaries | `store.loadTypeSummaries(): List<TypeSummary(typeId, name, icon, propertyCount, pageCount, incompletePageCount, descriptionFirstLine?)>`, live types, alphabetical, one read |
| T3 | "Used by" | `store.pagesOfType(typeId): List<TypePage(pageId, title, incomplete)>`, live pages, by title |
| T4 | Remove dry run | `store.previewRemoveProperty(propertyId): RemovePropertyPreview(pagesWithValues, valueCount)` (`pageCount`); core `previewRemoveProperty(reader, propertyId)` |
| T5 | Duplicate | `store.planDuplicateType(typeId, newName = null): TypeDuplication(typeId, changes)?` (default name `"Book copy"`, `"Book copy 2"`, …); submit `changes` as **one** operation, open `typeId`. Null: too many properties for one operation. Core: `planDuplicateType(registry, typeId, newName, sourceDescription, newTypeId, newPropertyId)` |
| T6 | Unique names | No backend change. `TypeRegistry.isTypeNameAvailable(name, exceptTypeId)` (existing), `liveTypeNames()`, `liveTypes()`, `nextFreeTypeName(base)`, `UNTITLED_TYPE_NAME` ("Untitled type", "Untitled type 2", …), `duplicateTypeName(name)` |

Two new change kinds, `OPS_VERSION` 5: `type.createDescription(typeId, pageId)` and `page.copyBlocks(fromPageId,
toPageId)`; client migration 6 and server schema 4 add `pages.description_of` (`SharedSchema.typeEditorM6c`). Details
and measurements in "Implementation notes (type editor)"; decisions taken here are proposals 34–41.

## 9. Subproperties and preview names: implemented (2026-11-15)

What the type editor and the page-properties UI call (core functions in `io.hiki.core.properties`; store =
`SqliteHikiStore`). `OPS_VERSION` 6, client migration 7, server schema 5. Design in §1.8.

| | API |
|---|---|
| Fields | `PropertyDefinition.parentId: PropertyId?` (null = top-level), `PropertyDefinition.previewName: String?`, `PropertyDefinition.isTopLevel` |
| Add a subproperty | `Change.PropertyCreateChild(propertyId, parentId, name, valueType, mayBeEmpty, shareable, defaultValue, position)`; with existing pages: `planAddSubproperty(create, ExistingInstances.SetValue(v) / LeaveIncomplete / LeaveEmpty)` |
| Preview name | `Change.PropertySetPreviewName(propertyId, previewName?)` (null clears) |
| Settings of a subproperty | the existing kinds and planners, unchanged: `planRenameProperty`, `planRetype`, `planSetShareable`, `property.setMayBeEmpty/setDefault/setPreview`, `property.move` (among its siblings), `planRemoveProperty(Keep/Delete)` with `store.previewRemoveProperty` |
| Type's tree | `registry.liveProperties(typeId)` (top-level only, as before), `registry.liveChildren(propertyId)` (a Group property's applying subproperties, in order), `registry.liveDefinitions(typeId)` (everything that applies, tree order), `descendants(propertyId)`, `propertyChain(propertyId)`, `isApplying(propertyId)`, `slotPathOf(propertyId)`, `dottedName(propertyId)` (`ka.num`), `previewLabel(propertyId)`, `isPropertyNameAvailable(typeId, name, exceptPropertyId, parentId)` (siblings), `nameClashes()` (siblings, keyed by dotted name) |
| Retype a Group | `planRetype(...)`: `preview.fails` lists the group values, `dormantSubproperties` the subproperties that stop applying (Group → other), `revivedSubproperties` those that apply again (other → Group) |
| Remove a Group | `store.previewRemoveProperty(id)`: `RemovePropertyPreview.subproperties` (what goes with it), `valueCount` one per group |
| Page | `PropertyEntry.children` (a live group's fields: defined subproperties first, `row` null if missing, then extra own/detached fields); completeness issues carry nested paths |
| Preview | `resolvePreview(...)` / `store.loadPagePreview(pageId)`: nested items in tree order; `PreviewItem.label` is the text to show (preview name, else `ka.num`), `PreviewItem.name` the leaf name, `PreviewItem.path` the full path (for `page.setPreview`, which accepts nested paths) |
| Defaults | `defaultRows(typeId, containerPath, registry)` (with subproperties); the lambda form takes subproperties from what it returns (`registry.liveDefinitions`) |
| Duplicate | `store.planDuplicateType` copies subproperties (`property.createChild` under the copies), preview flags and names |

## 10. Groups are containers: implemented (2026-11-15)

What the UI calls (core functions in `io.hiki.core.properties`; store = `SqliteHikiStore`). `OPS_VERSION` 7, client
migration 8, server schema 6. Design in §1.9.

| | API |
|---|---|
| A Group is never empty | `PropertyDefinition.isGroup`, `PropertyDefinition.allowsEmpty` (= `mayBeEmpty && !isGroup`; show "Can be empty" only for non-groups); creating a Group with `mayBeEmpty` or an empty default is rejected, and `planAddProperty` / `planAddSubproperty` throw for it (also for `LeaveEmpty` / `SetValue(empty)`) |
| Page entries | A Group property's `PropertyEntry` always has a `row`: a made-up `group` row where none is stored, `virtualGroup = true`; its `children` are resolved (a missing subproperty has `row = null`). Completeness never reports a group as missing |
| Writing inside a group | `planSetValue(pageId, path, value, pageRows, position?)`: the `value.set` plus `group` headers for ancestors with no live row (needed where `virtualGroup` is true; harmless otherwise) |
| Preview | `resolvePreview` / `store.loadPagePreview`: a previewed group is `Present`; `ka.num` without a value is `Missing` on every page ("KA number missing"), also when `ka`'s row is not stored |
| Converting to Group: dry run | `planRetype(view, propertyId, ValueType.Group, toGroup)` → `RetypePlan.toGroup: GroupConversionPreview?` (`values: List<GroupConversionValue(pageId, path, oldValue, groupPath, canMove, shared)>`, `pages`, `isEmpty`); empty = no dialog needed. Same result for every option; pass the real child id with `MoveIntoSubproperty` to plan the changes |
| Converting to Group: the choice | `ToGroupValues.MoveIntoSubproperty(childId = PropertyId.generate(), name)` / `ToGroupValues.KeepAside` (default) / `ToGroupValues.Delete`; submit `RetypePlan.changes` as one operation (undo restores everything). `RetypePlan.revivedSubproperties` still lists subproperties that come back |
| Sync conflict: why | `classifyRejection(rejected.operation, rejected.reason, rejected.detail, registry)` with a `RejectedOperation` from `syncStorage.rejectedOperations()` → `RejectionCause.RejectedSubproperty(parentId, parentName, parentValueType, childCreate, operation)` (`parentIsGroupAgain`), null for any other rejection. Dialog text: `childCreate.name`, `parentName`, `parentValueType` |
| Sync conflict: Discard | `store.syncStorage.discardRejected(operationId): Boolean` |
| Sync conflict: Make it a Group again | dry run `planRetype(view, parentId, ValueType.Group, toGroup).toGroup` (the values pages got meanwhile), then `planRegroup(view, cause, toGroup)` → one operation; after it commits, `discardRejected(cause.operation.operationId)` |
| Late writes (2026-11-15, follow-ups) | Nothing to call: `planRetype` with `MoveIntoSubproperty` records the subproperty (`PropertyDefinition.nestedInto`, `property.setNestedInto`), and apply sends a later old-kind `value.set` at the group's slot into it (`valueSetTarget(reader, change)` tells where a write lands). `OPS_VERSION` 8, client migration 9, server schema 7 |
| Dialog counts (2026-11-15, follow-ups) | `GroupConversionValue.oldValue == PropertyValue.Empty` marks an explicit empty (listed, follows the option); count moved values as `canMove` (Move) or `!shared` (Delete) from the `toGroup` of the plan that is submitted |

## Implementation notes (M6 backend, 2026-11-14)

Decisions taken while implementing, where this document was silent or had to bend. Code: `core/…/model/PropertyModel.kt`,
`core/…/operations/{Change,PropertyApply,Invert,UndoPlanning,ValueConflict,StateView}.kt`, `core/…/properties/`,
`core/…/sql/`, `storage/…/{ClientMigrations,ClientDatabase,SyncStorage,SyncClient,SqliteHikiStore}.kt`,
`server/…/{ServerDatabase,SnapshotWriter,SyncService}.kt`.

**Model and apply**
- Rows: `TypeDefinition`, `PropertyDefinition`, `TypeMembership`, `PropertyValueRow` join `Page` and `Block` in the
  sealed `Row`; `EntityKind` storage names `type`, `property`, `membership`, `value`. Rebase, before-images and undo
  needed no change beyond the new row kinds.
- `RowReader` gained point lookups and `valuesMarked`; `TreeReader` the set queries (`propertiesOfType`,
  `membershipsOfPage`, `activeMembershipsOfType`, `liveInstancesOf`, `valuesOfPage`). The overlay merges its writes into
  every set query (values indexed by page, so bulk changes stay linear).
- No new rejection reasons: `cycle` now also means an embedding cycle; unknown ids are `notFound`, everything malformed
  `malformed`.
- **Bulk inverses are computed after the bulk change** (from the rows it marked), every other inverse before, as before.
- **Same-operation marks (proposed).** A non-bulk write (`value.set/delete/restore`) to a row that a bulk change of the
  same operation marked keeps the mark and has no inverse of its own: reverting the bulk change restores the row to
  its state before the operation. A second bulk change of the same operation on such a row keeps the first mark.
  `value.rekey` of rows marked by its own operation is rejected (`malformed`); planners never produce any of these.
  Found by the property-based test (fill, then set the same slot, in one operation).
- `property.convertValues` writes exactly `previewConversion(...)`'s `converts` (same function, same reader), so the
  retype dry run and the result cannot diverge on the same state (tested on 4 pages and on list elements).
- A local `value.set` leaves `version`/`deviceId` unchanged (like block text); a confirmed one sets them. Bulk writes and
  reverts also set them when confirmed.

**Storage and sync**
- DDL frozen as `SharedSchema.propertyTablesM6`: client migration 4 (plus `snapshot_*` staging tables), server schema 2
  (`ServerSchema.migrations`, the server's first migration step; until now it only created fresh databases).
- Snapshot: property lines after pages and blocks, one `UNION ALL` statement padded to 12 columns; `SnapshotEnd`
  counts per kind (defaults 0). A client that receives a snapshot with a newer `serverOpsVersion` stops with
  `UpdateRequired` instead of loading it.
- `CoreProtocol.OPS_VERSION` = 2. An M6 client against an M3 server gets 409 `serverTooOld`; an M3 client pulling a
  property kind stops with "update Hiki". **Risk:** an M3 client loading a snapshot from an M6 server does not check
  the ops version and would drop the property rows (pre-release data, accepted).
- Value conflict copies are appended in the same server operation as block conflict copies.
- `SqliteHikiStore`: `loadTypeRegistry()`, `loadPageProperties(pageId)`, `findInstances(typeId)` for the UI to come.

**App** (only to keep compiling): `UnsavedChanges` describes the new kinds with plain TEMPORARY wording;
`StorePageTreeStore` ignores the new conflict aspects (`Value`, `Definition`, `Membership`) in the sidebar scope.

**Interpretations of decided points** (not contradictions, but worth a look):
- "Leave unset (only if empty is allowed)" (confirmed by the user 2026-11-14): with Option B a missing value is always incomplete, so "leave unset" writes
  an explicit `empty` (`property.fillMissing(empty)`); otherwise it would equal "leave incomplete".
- Retype "the old value is kept beside it": values keep their own kind, so a value that doesn't convert simply stays
  where it is with its old kind (a kind mismatch → incomplete). There is no second copy, and nothing is lost.
- "One envelope with many changes" for schema changes: impossible beyond ~500 pages within the existing limits; see
  Proposed 8.

**Tests and numbers**
- core: 301 tests on JVM and wasmJs (Node), all green; 33 of them new property tests plus golden JSON for all 25 kinds,
  and the existing property-based tests (apply∘inverse, before-images, differential in-memory vs SQLite, rebase)
  now generate property changes too (`RandomChanges`, 35% property changes).
- storage 35, server 60 (6 new property integration tests), app 194: green. `:server:compileKotlinLinuxX64` compiles.
- Convergence simulation, 30% property changes: 200 seeds in 37–40 s (5,094 property changes, 354 bulk changes,
  30 value conflict copies); `:server:convergenceSimulation` 5,000 seeds green in 14 min 5 s (127,958 property
  changes, 8,950 bulk changes, 710 value conflict copies, 13,498 block conflict copies, 27,143 snapshot loads).
- **10k pages** (`PropertyScaleMeasurement`, `HIKI_MEASURE=1 ./gradlew :storage:jvmTest --tests '*PropertyScale*'`,
  JVM, client SQLite on disk; 10,000 Book pages with 8 value rows each, an embedded Deadline and a list):

  | | time |
  |---|---|
  | `findInstances(Book)` (10k pages, all complete) | 1.06 s |
  | `findInstances(Deadline)` (10k embedded instances) | 0.95 s |
  | `property.fillMissing` on 10k pages (one operation) | 0.60 s |
  | retype dry run (`planRetype`, Text → Number, 1k failing) | 0.30 s |
  | `setValueType` + `convertValues` (9k converted) | 1.07 s |
  | `value.revertBulk` of that conversion | 0.66 s |

  Heap after `System.gc()`: 5 MB before, 7 MB after setup, 29 MB at the end. Database file 75 MB, mostly the never
  synced outbox and before-images. Query by type is about 0.1 ms per candidate page (one `valuesOfPage` read each);
  fine for now, a single join or a derived completeness table is the next step if views need it (Proposed 14).

## Implementation notes (second round, 2026-11-14)

The page-properties UI's backend (B1–B6) and the user's review. Code: `core/…/model/PropertyModel.kt` (share keys,
`PathSegment.Shared`, `PagePreviewOverride`), `core/…/operations/{Change,PropertyApply,Invert,UndoPlanning}.kt`,
`core/…/properties/{PropertyPlanners,PropertyQueries,PagePreview,Tags,PropertyUsage,TypeDeletion}.kt`,
`storage/…/{ClientMigrations,SqliteHikiStore,SyncStorage}.kt`, `server/…/{ServerDatabase,SnapshotWriter}.kt`.

**Model and apply**
- Seven new change kinds (`OPS_VERSION` 3): `property.setPreview`, `page.setPreview`, `property.adoptValues` (bulk),
  `type.releaseValues` (bulk), and for the UI agent's gaps `type.setIcon`, `page.moveType`, `value.declare`. Golden
  JSON for each; app `UnsavedChanges` describes them with the TEMPORARY wording. New columns `types.icon`,
  `type_memberships.position`, `property_values.declared_type` are in the same (unreleased) client migration 5 and
  server schema 3; `RowSql` column lists and the snapshot width (13) grew with them.
- A fifth row kind `PagePreviewOverride` (`EntityKind.Preview`, storage name `preview`) through every layer: before-
  images (`RowCodec`), in-memory and SQL views, the overlay's set query `previewOverridesOfPage`, snapshots, the
  convergence simulation's state comparison. Undo precondition `PreviewIs`; conflicts report it as aspect `Value`.
- `PathSegment.Shared` (`s:<shareKey>:<name>`) replaces `n:<name>` as the shareable slot. `slotReaders(reader,
  container, segment)` (which live properties read a slot there) is the one rule behind "shared" in deleteValues,
  relocateValues, convertValues and releaseValues.
- `property.convertValues` writes exactly `planConversion(...)`'s writes (the retype dry run is derived from the same
  plan); with a share-key change it moves or copies subtrees, converting the slot value or list elements.
- `uniqueOwnName` (`name`, `name (2)`, …, never `tags`) is shared by Keep separate and the type release.

**Interpretations, flagged** (not silently picked; least committal option chosen):
- "One segment per type, in the order the types were added": first flagged (memberships had no order), then
  resolved at the coordinator's request with `TypeMembership.position` (1.6b). The UI must pass the page's
  memberships to `planAddType`, or the type gets a position before the others.
- ~~⚠ **Renaming a shareable property detaches its values**~~ Resolved 2026-11-15: `planRenameProperty` and
  `property.renameWithValues` (2.3, "Renaming a shareable property"; proposal 30).
- Adoption of own values (sharing with ad-hoc) is automatic, as the review decided for sharing; it is reported
  separately (`AddTypeReport.adopted`) so the snackbar can count it and Keep separate can undo it.

**Tests and numbers**
- core: 340 tests on JVM and wasmJs (Node), all green (301 before; new: `SharingTest`, `PreviewTest`,
  `PreviewResolutionTest`, `TagsTest`, `PropertyUsageTest`, `TypeDeletionTest`, `UiGapsTest`, golden JSON for the 7
  kinds); the property-based tests (`RandomChanges`) generate the new kinds and tags too.
- storage 39 (migration 4 → 5 with data, `PagePropertiesStoreTest` for the SQL reads, the new columns and B6), server 65 (schema 2 → 3
  with data, previews in push/pull/snapshot, `PropertyRaceTest`: type deletion vs. a page gaining the type in both
  server orders, re-attach after a concurrent edit, retype of a shared property vs. an edit in both orders, tags on
  two devices), app 194: green. `:app:compileKotlinJvm`, `:app:compileKotlinWasmJs`, `:server:compileKotlinLinuxX64`
  compile.
- Convergence simulation (now also `property.setPreview`, `page.setPreview`, `property.adoptValues`,
  `type.releaseValues`, `type.setIcon`, `page.moveType`, `value.declare`, tags, and 6 % operations planned like the
  UI: `planAddType`, `planDeleteType`, `planSetTags`): 200 seeds in 53 s, green (10,094 operations, 5,498 property
  changes, 488 bulk changes, 484 of the new kinds, 394 planner operations, 12 value conflict copies); `:server:convergenceSimulation` 5,000 seeds green in 14 min 41 s (255,376 operations, 141,582 property changes, 12,672 bulk changes, 12,384 of the new kinds, 10,399 planner operations, 105 effective type releases, 14 effective adoptions, 386 value and 12,761 block conflict copies, 27,125 snapshot loads).
  The random generator rarely lines a release or an adoption up with live values (few effective ones per run), which
  is why `PropertyRaceTest` covers those races deterministically.
- **10k pages** (`HIKI_MEASURE=1 ./gradlew :storage:jvmTest --tests '*PropertyScale*'`, now with 5 own rows per
  page: one of 500 note names, a number, a list of two):

  | | time |
  |---|---|
  | B5 `loadPropertyUsage` (502 names, ~50k own rows; once when the add row opens) | 137 ms |
  | B5 `suggestPropertyNames`, 7 keystrokes in all | 6.5 ms |
  | B5 `rankTypeChoices` | 2 ms |
  | B.3 `previewTypeDeletion(Deadline)` (10k embedded instances) | 86 ms |
  | B.3 `planDeleteType(Deadline)` applied (10k instances become groups, one operation) | 4.6 s |
  | `findInstances(Book)` / `(Deadline)` (unchanged code, more rows per page) | 1.30 s / 1.22 s |
  | `property.fillMissing` / retype dry run / convert / revert (as before) | 0.53 / 0.31 / 1.07 / 0.65 s |

  The first version of `loadPropertyUsage` decoded every own row's JSON (645 ms); it now aggregates in SQL by the
  value's `kind` (the encoder writes it first; a core test pins that). Deleting a type embedded 10k times is the
  slowest operation measured (a per-instance read of the page's rows); fine for a rare, confirmed dialog action,
  and the first thing to optimize (one read per page) if it is not.

## Implementation notes (proposal 30, 2026-11-15)

- `property.renameWithValues` (bulk, `OPS_VERSION` 4) and `planRenameProperty` in core; rule in 2.3. Its inverse
  needs the state before it beyond the marks (the name, and the overrides it may write, which carry no mark):
  `BulkBefore.of(change, view)` reads them before apply, `bulkInverse` adds `property.rename` back and a
  `page.setPreview` back per override that changed. Golden JSON; app `UnsavedChanges` describes it with the TEMPORARY
  "A type was changed" (one line; `hiki/app` otherwise untouched).
- Tests: core `RenamePropertyTest` (9: move with embedded instances, lists and overrides, undo exact and redo; copy
  where another type reads the old name; taken new key; own value of the new name not adopted; non-shareable plain
  rename; two renames in order; values before/after the rename; concurrent shareable flip), server `PropertyRaceTest`
  (rename vs. an offline edit and preview choice on the old key, both server orders). `RandomChanges` and the
  convergence simulation generate the kind.
- Numbers: core 349 tests on JVM and wasmJs (Node), storage 39, server 66, all green; `:app:compileKotlinJvm`
  compiles. Convergence simulation 200 seeds in 42 s, green (10,094 operations, 5,498 property changes, 518 bulk
  changes, 514 UI-backend kinds); `:server:convergenceSimulation` 5,000 seeds green in 14 min 54 s (255,376 operations,
  141,582 property changes, 13,628 bulk changes, 13,340 UI-backend kinds, 386 value and 12,761 block conflict copies).

## Implementation notes (type editor, 2026-11-15)

The type editor's backend (§8, ui-types.md T1–T6). Code: `core/…/model/{Model,Ids}.kt` (`Page.descriptionOf`,
`derivedUuid`, `descriptionPageIdOf`, `copiedBlockIdOf`), `core/…/operations/{Change,Apply,Invert,UndoPlanning,
StateView}.kt`, `core/…/properties/{TypeEditor,PropertyQueries}.kt`, `storage/…/{TypeEditorQueries,SqliteHikiStore,
PageSearch,ClientMigrations}.kt`, `server/…/{ServerDatabase,SnapshotWriter}.kt`.

**T1, the description page.** The spec's shape was `TypeDefinition.descriptionPageId` plus `type.setDescriptionPage`;
implemented as a marker on the page (`Page.descriptionOf`) and a page id derived from the type id, so concurrent first
edits converge on one page instead of one device's blocks ending on a page nobody points at (proposals 34–36).
- `type.createDescription(typeId, pageId)`: `pageId` must equal `descriptionPageIdOf(typeId)` (`malformed`); the type
  must exist (`notFound`; a deleted type is fine, "the trash never rejects"); an ordinary page with that id is
  `alreadyExists`. Creates the page (no parent, empty title, a fixed position), brings back one whose creation was
  undone, otherwise writes nothing. Inverse: `page.delete` (precondition `Always` when it created the page,
  `PageDeletedIs(false)` when it revived it); the existing "already in place" mirror for page deletes covers redo.
- The page's blocks are ordinary blocks: block operations, text versions, conflict copies (§6.5 of operations.md),
  rebase and undo are unchanged. The UI undoes them in its own scope (e.g. `UndoScope.OnPage(descriptionPage)`).
- **Where the exclusion lives.** In storage: `HikiStore.loadAllPages()` leaves description pages out (the sidebar's
  tree and trash, the link picker built from the tree, "Recent" and "Most visited", which keep only ids in the tree,
  all derive from it), and search's `visible` CTE starts from non-description roots (`PageSearch.VISIBLE_PAGES`,
  reused by T2/T3). `loadEveryPage()` keeps them, for tests and replica comparisons. Core's `TreeReader.childPages(null)`
  still returns them (apply's checks need every row; nothing user-facing reads it for top-level pages). Backlinks do
  not exist yet; when they do, a link **from** a description page must be shown as the type (or left out), and the
  query must exclude `description_of IS NOT NULL` sources.
- Validation keeps them out of the tree: no subpages under a description page, no move or relocating restore of one
  (`malformed`, proposal 36).
- Delete type → restore type: no writes to the description page; tested with `planDeleteType` + undo and with
  `type.delete` + `type.restore` (`TypeEditorTest`).

**T2/T3.** One read each. The member pages' live value rows are read in **one** query (`property_values` where
`page_id` is a live member of a live type) and completeness is the same pure check as `findInstances`
(`instanceIssues` at the page root); `findInstances` reads per page and took 1.3 s for 10k pages, this is much
faster (below). Description first lines: one query over the description pages' live blocks, first non-blank line of
the display text (`TextSearch.searchableBlockText`).

**T4.** `deletableValueRoots(reader, property)` is now the one function behind `property.deleteValues` in apply and
`previewRemoveProperty`, so the dialog's count is what Delete deletes.

**T5 and the 500-change limit.** `planDuplicateType` is one operation: `type.create`, `type.setIcon`, one
`property.create` per live property (+ `property.setPreview` where set), and, if the source has a description page,
`type.createDescription` + **`page.copyBlocks`**, a set-based change that copies every live block at apply time (ids
derived from the target page and the source block, so all replicas write the same rows). A 600-block description is
one change (measured below); the undo is the copies' `block.delete`s, which the undo manager already splits into
operations of at most 500 changes. Only a type with ~250+ properties exceeds the limit; the planner then returns null
(the UI says it cannot be duplicated). `TreeReader.blocksOfPage(pageId)` was added for it (in memory, SQL, overlay).

**T6.** No backend change; helpers `liveTypes()`, `liveTypeNames()`, `nextFreeTypeName(base)`, `UNTITLED_TYPE_NAME`,
`duplicateTypeName(name)` next to the existing `isTypeNameAvailable`.

**Sync, storage.** `OPS_VERSION` 5 (an older client refuses the snapshot, which would otherwise drop the marker and
show description pages as top-level pages). Page JSON leaves `descriptionOf` out when null, so ordinary pages encode as
before. Client migration 6 / server schema 4 run `SharedSchema.typeEditorM6c` (`ALTER TABLE pages ADD COLUMN
description_of TEXT`; client: also on `snapshot_pages`); `RowSql.PAGE_COLUMNS` and the snapshot query grew with it.
Migration tests: client 5 → 6 and server 3 → 4, each with data, then taking the new kinds.

**App** (only to keep compiling): `UnsavedChanges` describes the two kinds as "A type was changed" (TEMPORARY).
App-side spots the type editor must respect are listed in ui-types.md ("Backend work required", notes).

**Tests and numbers**
- core 362 tests on JVM and wasmJs (Node), green (new: `TypeEditorTest`, 14: description lifecycle with undo/redo,
  two devices creating the same page, another device's undo, tree validation, delete type → restore, page JSON,
  pinned derived ids, the remove dry run equal to Delete, duplicate with undo/redo, a 700-block description in one
  change with a chunked undo, too many properties, names; golden JSON for both kinds; `RandomChanges` generates
  both kinds). storage 44 (`TypeEditorStoreTest`: exclusion from `loadAllPages` and search, T2–T5 on SQLite;
  migration 5 → 6 with data), server 68 (`PropertySyncTest`: both kinds pushed, pulled and in the snapshot, two devices
  creating the same description page, schema 3 → 4 with data). `:app:compileKotlinJvm` and `:app:compileKotlinWasmJs`
  compile.
- Convergence simulation (also description blocks planned like the editor, with the page created by whichever device
  gets there first, and `planDuplicateType`): 200 seeds in 45 s, green (70 type-editor changes, 119 description block
  writes); `:server:convergenceSimulation` 5,000 seeds green in 14 min 48 s (254,892 operations, 137,362 property
  changes, 1,855 `type.createDescription`/`page.copyBlocks`, 3,396 description block writes, 12,730 block and 375
  value conflict copies, 27,166 snapshot loads).
- **10k pages** (`HIKI_MEASURE=1 ./gradlew :storage:jvmTest --tests '*PropertyScale*'`, the workload above plus a
  600-block description on Book):

  | | time |
  |---|---|
  | T2 `loadTypeSummaries` (10k Book pages; all complete / all incomplete) | 627 / 770 ms |
  | T3 `pagesOfType(Book)` (10k pages) | 605 ms |
  | T4 `previewRemoveProperty(title)` (10k values) | 417 ms |
  | T5 `planDuplicateType(Book)` read / applied (600-block description, one operation) | 1.3 / 44 ms |

  The first T2/T3 joined the recursive `visible` CTE into the membership query and took 1.0 s / 12.8 s (SQLite's plan
  went quadratic); they now read the tree's page ids once and use plain index lookups, and skip own (`n:`) rows, which
  never count for a type's completeness. The remaining cost is decoding every member page's typed rows; a derived
  completeness table (Proposed 14) is the next step if the overview needs to be faster. T4 (and `property.deleteValues`)
  now look for other readers of a slot only for shared slots (an id slot has one reader): 1.48 s → 0.42 s.

## Implementation notes (subproperties, 2026-11-15)

Code: `core/…/model/PropertyModel.kt` (`parentId`, `previewName`, left out of the JSON when null),
`core/…/operations/{Change,PropertyApply,Invert,UndoPlanning,RandomChanges}.kt`, `core/…/properties/{TypeRegistry,
PropertyQueries,PageProperties,PagePreview,PropertyPlanners,TypeEditor,TypeDeletion,PropertyUsage}.kt`,
`core/…/sql/{SharedSchema,RowSql}.kt`, `storage/…/{ClientMigrations,ClientDatabase}.kt`, `server/…/ServerDatabase.kt`.

- **A new kind instead of a field on `property.create`.** Clients decode leniently (unknown fields are ignored), so an
  older client would have read a `property.create` with a `parentId` as a top-level property; a new kind makes it stop
  with "update Hiki" instead (Change.kt: "anything that changes meaning is a new kind").
- **`liveProperties` kept its callers' meaning** by becoming "top-level": completeness, `resolvePageProperties`,
  `planAddType`, `planRemoveType`, `previewAddType`, `planKeepSeparate`, `previewTypeDeletion` and the app treat it as
  a container's slots. Where every property counts, the callers moved to `liveDefinitions` (`embeddingGraph`,
  `dependentProperties`, `rankTypeChoices`, `planDuplicateType`, `resolvePreview`). The T2 summary's `propertyCount`
  stays the number of top-level properties (proposed). `slotReaders` filters on `parentId` (it used to read every
  property of a type at a container, which would have counted subproperties as top-level readers).
- **Undo:** `property.createChild` → `property.delete` (precondition none, the mirror is the delete's); the preview name
  uses the generic `PropertyFieldIs` precondition with its "already in place" mirror (new `PropertyField.PreviewName`).
- **Not a kind:** deleting or restoring a parent does not write its children (dormant); moving a subproperty to another
  parent; promoting a subproperty to top level.
- App: `UnsavedChanges` names both kinds ("Subproperty “num” added to “Book”", "Preview name of “ka.num” changed",
  from the registry); the type editor and the page's properties are wired (ui-types.md, ui-properties.md).

**Tests and numbers**
- core 381 tests on JVM, wasmJs (Node) and linuxX64, green (new: `SubpropertiesTest`, 19: creation with undo and validation
  (non-group, unknown and deleted parent, reserved name, cycle, nesting limit), preview name with undo, validation and
  the mirror, completeness with missing/empty/mismatched groups, nested groups and embedded instances with query by
  type, defaults of the type and of a new subproperty, new pages, remove keep/delete with undo, rename with values and
  a nested override, retype dry run, Group → Text → Group, reorder, deleting a group with undo, `children`, shared
  groups, duplicate, type deletion, nested preview with labels and overrides, sibling name clashes; golden JSON for
  both kinds; `RandomChanges` generates both; `PreviewTest` now accepts nested override paths).
- storage 46 (migration 6 → 7 with data; `PagePropertiesStoreTest`: T2/T3 completeness through a required
  subproperty, nested preview and children, duplicate on SQLite), server 70 (`PropertySyncTest`: both kinds pushed,
  pulled and in the snapshot, a non-group parent rejected, schema 4 → 5 with data; `PropertyRaceTest`: a subproperty
  added while its parent is deleted or retyped, all four orders; linuxX64 45). `:app:compileKotlinWasmJs` compiles;
  app 290 green.
- Convergence simulation (a subproperty branch in 25 % of the property changes: `property.createChild`, now and then
  under a non-group parent, `property.setPreviewName`, values at subproperty slots with their groups; Group properties
  among the created ones): 200 seeds in 37 s, green (248 subproperty kinds, 9 subproperty values);
  `:server:convergenceSimulation` 5,000 seeds green in 13 min 42 s (253,918 operations, 135,573 property changes,
  6,530 `property.createChild`/`property.setPreviewName`, 146 values at subproperty slots, 10,115 bulk changes, 223
  value and 12,640 block conflict copies, 27,111 snapshot loads). As with releases and adoptions, the random
  generator rarely lines a subproperty up with a live group; `PropertyRaceTest` covers the races deterministically.

## Implementation notes (groups are containers, 2026-11-15)

Code: `core/…/model/PropertyModel.kt` (`allowsEmpty`, `isGroup`), `core/…/operations/{Change,PropertyApply,Invert,
UndoPlanning,Apply,RandomChanges,Operation}.kt` (`property.nestValues`, `storedValueOf`, `isGroupSlot`,
`requireContainerSettings`), `core/…/properties/{PropertyQueries,PageProperties,PagePreview,PropertyPlanners,
TypeEditor,Rejections}.kt` (`Container.missingHeaders`, `isAbsentGroupHeader`, `planNesting`, `GroupConversionPreview`,
`ToGroupValues`, `planSetValue`, `classifyRejection`, `planRegroup`), `core/…/sql/SharedSchema.kt`
(`groupsAreContainersM6e`), `storage/…/{ClientMigrations,ClientDatabase,SyncStorage}.kt` (migration 8,
`discardRejected`), `server/…/ServerDatabase.kt` (schema 6).

- **One computation for the dialog and apply**, as for conversions: `planNesting` returns the dry run
  (`GroupConversionPreview`) and the row writes; `property.nestValues` writes exactly them. The dry run made before the
  user names the subproperty uses a placeholder id; `canMove` only depends on the child's slot being free, which a
  fresh id always is, so it is the same for the real id.
- **`property.nestValues` instead of reusing `convertValues`**: a conversion keeps a value at its slot (or moves it to
  a new key); nesting writes a header over the old value and moves the value one level down, and "delete" is a third
  behaviour. A new kind keeps the released `convertValues` unchanged (Change.kt: meaning changes are new kinds).
- **Normalising, not rejecting**, an `empty` at a group: `value.set` stays one row; `isGroupSlot` reads the state
  before the change (a `p:` slot's property type, the `s:group:` key, an own row's declaration or value), shared by
  apply and the inverse (`storedValueOf`), so undo's precondition expects what was stored.
- **The made-up group row** (`PropertyEntry.virtualGroup`) keeps the stored row's version where a legacy `empty` or a
  tombstone is there, so a `value.set` planned on it has the right `baseVersion`; strays below a header that is not
  stored are filtered out of `PageProperties.strays`.
- **Rejected operations had no acknowledgement**; `discardRejected` is the minimal addition (one `DELETE`). The app
  still shows them through `rejectedOperations()` until discarded.

**Tests and numbers**
- core 396 tests on JVM, wasmJs (Node) and linuxX64, green (new: `GroupsAreContainersTest`, 15: a group is never
  missing (no row, deleted row, nested groups, entries and strays); required children of an absent group missing and
  previewed as missing; a group holding another kind; subproperty defaults without a group default; "may be empty"
  rejected on creation, refused by the planners, kept and ignored when it arrives later, not copied by a duplicate;
  an explicit empty stored as the group (typed, shared, own; elsewhere unchanged; undo); an old client's "leave unset"
  of a group; the conversion's dry run; move into a subproperty with undo; keep aside and delete with undo; a group
  kept from an earlier retype; a shared value copied / left to the other property; old-kind values before and after the
  conversion; `nestValues` validation; the rejection classifier and the regroup planner with undo. Golden JSON for
  `property.nestValues`; `RandomChanges` generates it; `SubpropertiesTest` updated to the new completeness).
- storage 48 (migration 7 → 8 with data: typed, shared, own, deleted, a field inside a group, a Text property's empty
  and a bulk mark's remembered empty; `discardRejected`), server 73 on JVM + 46 on linuxX64 (`PropertySyncTest`: schema
  5 → 6 with data; `PropertyRaceTest`: a subproperty added while its parent becomes Text, retype first (regroup,
  discard) and add first, converging to the same shape). app 309 on JVM, green after one assertion of
  `SubpropertiesUiTest` was updated to the new rule; `:app:compileKotlinWasmJs` compiles.
- Convergence simulation (conversions to Group with the three answers among the planned operations, Group properties
  never created "may be empty"): 200 seeds in 38 s, green; `:server:convergenceSimulation` 5,000 seeds green in 14 min
  26 s (253,842 operations, 135,444 property changes, 9,910 bulk changes, 256 `property.nestValues` of which 33 moved or
  deleted values locally, 6,693 subproperty kinds, 209 value and 12,677 block conflict copies, 27,029 snapshot loads,
  436 server rejections). As with releases, the generator rarely lines a conversion up with values (they are sparse);
  `GroupsAreContainersTest` and `PropertyRaceTest` cover moving deterministically.

## Implementation notes (group conversion follow-ups, 2026-11-15)

Code: `core/…/model/PropertyModel.kt` (`nestedInto`), `core/…/operations/{Change,PropertyApply,Invert,UndoPlanning,
Apply,RandomChanges,Operation}.kt` (`property.setNestedInto`, `valueSetTarget`, `resolveValueSet`,
`PropertyField.NestedInto`, `OPS_VERSION` 8), `core/…/properties/PropertyPlanners.kt` (`planRetype` records / clears
it), `core/…/sql/{SharedSchema,RowSql}.kt` (`nestedIntoM6f`), `storage/…/{ClientMigrations,ClientDatabase}.kt`
(migration 9), `server/…/{ServerDatabase,SyncService}.kt` (schema 7; the value-conflict rule checks the target row).
App: `types/{GroupValuesDialog,TypeDialogs,TypeEditorModel,TypeEditorState}.kt`, `sync/SubpropertyConflicts.kt`.

- **One target for apply, inverse and the server**: `resolveValueSet` (path, stored value, header to write) is
  computed from the state just before the change; the inverse sets the subproperty's row back (or deletes it) and then
  deletes a header the write created, so undo, redo and the client's unwind (before-images) restore exactly.
- **Undoing an old write after the conversion** (its set-back is an old-kind `value.set` at the slot) is redirected
  too, after the usual "changed since" question, which is the expected place for it now.
- **The dialogs** list `GroupConversionValue`s with `oldValue == Empty` as *Empty*; the snackbar counts from the
  `toGroup` of the plan actually submitted (real subproperty id), so it matches what apply does on that state.

**Tests and numbers**
- core 404 on JVM and wasmJs (Node), green (new: `LateWritesTest`, 7: the record set by moving, cleared by keep aside /
  delete with undo; `setNestedInto` validation; a late write into the subproperty with undo; on a page without the
  group row (header written, undo removes it); a late explicit empty; late list elements below the slot with undo; the
  fallbacks (keep aside, delete, another kind, the subproperty retyped or deleted, the group retyped, a value kept
  aside, writes inside the subproperty). `GroupsAreContainersTest` updated: moving plans `setNestedInto`; a late write
  goes into the subproperty. Golden JSON for `property.setNestedInto`).
- storage 48, server 75 on JVM (`PropertyRaceTest`: an old-kind edit and a new value racing a conversion, conversion
  first and writes first, converge with both values in the subproperty, no incomplete page, no conflict copy;
  `PropertySyncTest`: older-schema fixtures, schema 7 checked).
- app 326 on JVM, 325 green: `SessionSyncTest.twoDevicesConvergeAndTheWelcomePagesAreSeededOnce` fails, identically on
  the base commit (pre-existing, unrelated). New / updated: `GroupConversionUiTest` (empties listed as *Empty* and
  following each option, moved with the values; a property holding only empties asks; blank, taken and refused names
  show the inline error with the button disabled; the snackbar "Its 5 values moved into “edition text”, 1 kept
  aside."), `SubpropertyConflictUiTest` (the refused name's error). `:app:compileKotlinWasmJs` compiles.
- Convergence simulation (now also counting `lateWritesNested`, writes redirected locally): 200 seeds in 39 s, green
  (1 redirected); `:server:convergenceSimulation` 5,000 seeds green in 18 min 17 s (253,842 operations, 135,572
  property changes, 256 conversions to Group, 33 effective nestings, 10 late writes redirected locally, 209 value
  conflict copies, 436 server rejections). Races where the redirect happens on the server or after a rebase are covered
  deterministically by `PropertyRaceTest`.
- Screenshots (light and dark) in `app/build/types-screenshots/`: `convert-to-group-dialog-*` (six values, two of them
  *Empty*), `convert-to-group-name-error-*`, `subproperty-conflict-values-*`, `subproperty-conflict-name-error-*`.

## Proposed (decide with the user)

Decided in the review of 2026-11-14 (VISION.md §3) and no longer open: **1** (rewritten: sharing needs the same name
and value type, and an own value is shared only with a matching kind), **2** (rewritten: kept values re-attach
automatically, with "Keep separate"), **12** (conflict copies only for text: confirmed), **13** (replaced: deleting a
type in use asks, 2.5), **17** (Text → Checkbox rules: confirmed), and "Leave unset" = an explicit empty (confirmed).

Still proposed from the first round:

3. **Stray rows** (live under a deleted or non-container parent after concurrent edits) are kept and reported, not
   rejected (1.4).
4. `group` is allowed as a declared value type (1.2).
5. **Number** values are decimal strings; **dateTime** values are UTC instants (1.3).
6. An **incomplete embedded instance** makes its container incomplete (1.5).
7. An instance found by **query by type** counts if it is itself complete, regardless of the page's other types (1.6).
8. **Bulk changes** instead of per-page enumeration, with marks for undo (2.3). Deviates from the brief's
   "one envelope with many changes", which cannot fit 10k pages in the 500-change / 1 MB limits.
9. The **conversion rules** of 2.3 (except the confirmed checkbox rules).
10. Lists don't exchange elements via `value.rekey` (2.2).
11. **Duplicate names** of types and properties are not rejected, only reported (3).
14. Query by type is **computed**, not a derived table (5.3).
15. (changed) Flipping **shareable** to false **moves** the shared value back to the id slot, and copies it only where
    another property still reads it (2.3); the first round always copied.
16. **Same-operation marks**: value writes in the same operation as a bulk change on the same rows are undone by the
    bulk change's revert ("Implementation notes").
18. The retype dry run lists values that already fit as nothing (neither converts nor fails), and explicit empties
    always survive a retype.

New in the second round:

19. **Share keys** (1.4): the value type's canonical form; a select's key is a hash of its choice ids (labels
    excluded), so two selects share only with the same choice ids, and adding a choice to a shared select stops the
    sharing (its values move with the retype).
20. **Adoption** (1.4): only when a type is added to a page, a shareable property is created, or a property becomes
    shareable; not on a retype or a rename. An explicit empty is not adopted; a list only if every element matches.
    Adopted values are reported apart from re-attached ones (`AddTypeReport.adopted`), proposed to be counted in the
    snackbar too and undone by Keep separate.
21. **Retyping a shared property** (2.3): copied (converted) where another property still reads the old key, moved
    otherwise; into a key another property already fills, nothing moves and the old value stays apart.
22. **Keep separate** gives the vacated slots the type's defaults, as a fresh add would; the moved values get the
    property's name, ` (2)` etc. if taken.
23. **Type deletion** (2.5): embedded instances always become untyped groups (their fields own properties);
    dependent properties default to "keep as group"; the set-based release also applies the answer to pages that
    gained the type between the dialog and the server applying it.
24. **Concurrent fallback** (2.5): a page gaining a type after its deletion keeps an inert membership, its values
    show as own (`PageProperties.inactiveTypes` lists the deleted type for the UI); nothing rejected, nothing lost.
25. **Preview overrides** (1.6a) follow `value.rekey`, Keep separate and the rename of a shareable property, but not
    the other bulk moves (retype of a shared property, shareable flip, adoption, type release).
26. **Tags** (1.6a): normalized (trimmed, leading `#` removed), deduplicated case-insensitively (first spelling wins);
    the reserved-name check is case-insensitive; duplicates from two devices display once and are cleaned up by the
    next edit.
27. **"+ Add property" queries** (§7, B5): usual type = most common kind; list element type = most common element
    kind of that name; trash = the page itself deleted; tags and conflict copies not suggested; ranking ties by fixed
    primitive order, then type name; a list of a type counts for "List" and for the type.
28. **B6 in the client database** (`local_page_state`, only expanded pages stored), not the app's key-value settings.
29. **No data migration** of first-round shareable values (`n:<name>`): they become own values; pre-release data.
30. **Rename of a shareable property** (resolved 2026-11-15, 2.3): `property.renameWithValues` moves its values to the
    new key in the same change, by the retype's rule (21): copied where another property still reads the old name,
    moved otherwise, nothing where the new key is taken; preview overrides follow; the old name is the one the
    property has when the change applies. Proposed in it: an override follows even where the page has no value, a
    new kind rather than a changed `property.rename`, and the planner uses it for non-shareable properties too.
31. **Type order** (1.6b): `page.moveType` as its own kind; positions only grow; legacy memberships first, by name.
32. **Type icons** (1.6b): a Material Symbols name, validated `[a-z0-9_]{1,64}`, null = the UI's default.
33. **Own property declarations** (1.6b): a field on the own value row set by `value.declare` (not an explicit empty
    carrying a kind, which would have changed `empty` everywhere); not validated against values; an own select's
    choices live in its declaration; Keep separate and the type release declare the former type; an empty own value
    is shared only with a property of exactly its declared type.

New with the type editor's backend (§8, 2026-11-15):

34. **The description page is marked on the page, not the type** (T1): `Page.descriptionOf = typeId` (column
    `pages.description_of`) instead of the spec's `TypeDefinition.descriptionPageId`; the page id is **derived**
    from the type id (`descriptionPageIdOf`), so the type needs no field. Lists of pages filter on the column; two
    devices writing the first description offline create the same page and both keep their blocks.
35. **`type.createDescription(typeId, pageId)`** is idempotent and created **lazily** with the first block
    (`planDescriptionPage`), not inside `type.create` (released kind, unchanged). Undoing it soft-deletes the page,
    but the type screen shows the page's blocks whatever its `deleted` flag, so another device's description text
    never disappears through this undo; a later create brings the page back.
36. **Description pages and the tree**: `page.create`/`page.move`/`page.restore` (with a position) under a
    description page, and moving or relocating a description page, are rejected (`malformed`); renaming, deleting
    and restoring without a position are accepted (harmless, the page is hidden). Blocks may move between a
    description and a page. Deleting a type does not touch its description page; it is reachable only through the
    live type, so it goes and comes back with the type with no extra writes.
37. **"Live pages" in T2/T3** are the pages in the tree (not trashed, no trashed ancestor), like search; T4 counts
    what Delete deletes, which includes pages in the trash.
38. **`page.copyBlocks`** (T5) as a new **set-based** kind: copies the live blocks of one page onto another at apply
    time, with ids derived from (target page, source block). It keeps the duplicate one operation for any
    description length; the 500-change limit only bounds properties (`planDuplicateType` returns null above ~250).
    Copies get no conflict copies or text versions of their own beyond a normal `block.create`.
39. **Duplicate details** (T5): the copy keeps the icon, every live property's settings, position and preview flag,
    select choice ids (scoped to the property) and the description's live blocks; deleted properties are not copied;
    no memberships. A shareable property's copy shares values with the original on a page implementing both (the
    sharing rule, not special-cased).
40. **Type summaries** (T2): the description's "first line" is the first non-blank line of the description's display
    text (Markdown markers hidden); live types alphabetical, case-insensitive. Incomplete pages are counted (the spec's
    "Open" question whether the overview shows them is the UI's to decide; the number is there).
41. **Naming helpers** (T6): `nextFreeTypeName` checks live types case-insensitively ("Untitled type 2", "Book copy
    2"); a deleted type's name is free.

New with subproperties and preview names (§1.8, §9, 2026-11-15):

42. **Value paths of subproperties**: the existing rule at every level, inside the parent's value (`p:<id>` /
    `s:<shareKey>:<name>`); a shareable group shared by two types shares the subproperties that would share at top
    level and keeps the others apart.
43. **`property.createChild`** as a new kind (not a field on `property.create`, which older clients would misread); the
    parent is fixed at creation (no move between parents); 8 levels at most.
44. **Dormant instead of deleted**: a subproperty whose parent is deleted or not a Group is kept but does not apply; no
    cascade of `property.delete`s, so undo and restore bring the subproperties back with their parent.
45. **A non-group parent rejects the creation** (`malformed`, as the brief asked), also in the race "retype away, then
    create" (kept in the device's rejected operations, like an embedding cycle); a deleted parent is accepted.
46. **Group → other type**: the group values fail the conversion (kept, page incomplete), the subproperties become
    dormant (listed in the dry run as `dormantSubproperties`); back to Group revives them.
47. (replaced by the user's decision of 2026-11-15, §1.9) **Completeness inside groups**: a group is never missing or
    empty; its subproperties are always checked, whether or not its row is stored. ~~A missing or allowed-empty group
    requires no subproperties.~~
48. (rewritten, §1.9) **Filling a new subproperty** writes into every group of the parent, writing the group's header
    row where it is not stored; only a parent slot holding another kind (kept aside after a retype) gets nothing.
49. **Preview label of an unnamed subproperty**: the dotted path (`ka.num`), not the leaf.
50. **Page overrides on nested paths** are allowed; they follow the rename of a shareable property (also overrides
    below a renamed group), not the other bulk moves (as proposal 25).
51. **`PropertyEntry.children`** for every live group, own groups included; instances list nothing (unchanged).
52. **Counts**: the type summary's `propertyCount` counts top-level properties; the remove dialog counts a group as one
    value; `rankTypeChoices` counts subproperties too.
53. **Retyping a Group property with subproperties is always asked** (app), even when no page has a value: they leave
    the list, so the dialog says "The 2 subproperties (num, issued) of “ka” will be hidden until it’s a Group again.
    Their values are kept." Retyping back to Group applies like any retype (the dialog, if shown, says they come back;
    the snackbar says "Its subproperties are back.").
54. **The Preview name field's placeholder** is what the preview shows without one: the dotted name (`ka.num`) for a
    subproperty, the name at the top level.
55. **Creating a typed group on a page** (a missing Group property's "create") fills its subproperties' defaults
    (`nestedDefaultRows`), as adding the type does.
56. (resolved by §1.9) **Always show `ka.num`'s state**: a group is never missing, so core lists `ka.num` as Missing,
    Empty or Present on every page of the type, and the app shows it ("KA number missing") instead of leaving it out;
    a previewed group itself is Present.

New with "groups are containers" (§1.9, §10, 2026-11-15):

57. **Group rows are kept, but optional for readers**: a Group property's group is there whether its row is missing,
    deleted, `group` or a legacy `empty`; writers add missing headers (defaults, `fillMissing`, `nestValues`,
    `planSetValue`). Not leaf-only storage. `PropertyEntry` makes up a `group` row (`virtualGroup`).
58. **"May be empty" on a Group**: creating one is rejected (`malformed`); a flag that reaches a Group later (race,
    retype) is kept and ignored (`allowsEmpty`), not rejected; it counts again after a retype back.
59. **An explicit empty written to a group is stored as `group`** (apply normalises, never rejects); the migration
    turns stored ones into `group` (not "absent"), deleted rows and bulk marks' remembered values included.
60. **Moving into a subproperty**: the new subproperty is not shareable, first among the group's subproperties, and
    takes over the property's "may be empty", default and preview flag (the preview name stays on the group); shared
    values are copied (the other type keeps its own); "Delete" leaves shared values to the other property; a group
    kept from an earlier retype is the group again, not nested.
61. ~~An old-kind value written after the conversion is not redirected~~ — **replaced** by the user's decision
    (2026-11-15): it goes into the subproperty that received the values (§1.9 "Concurrent writes").
62. **The subproperty conflict needs no new wire field**: the client classifies the stored rejection (`malformed` +
    the stable detail text) against the current registry; "Make it a Group again" resubmits the rejected operation's
    changes with their original ids (never applied anywhere) after the conversion, in one operation.
63. **`SyncStorage.discardRejected`** deletes the stored rejected operation (Discard, and after a regroup); there was
    no acknowledgement before.
64. **Subproperty defaults without a group default**: the header is written only when something below it has a
    default (or the group's default is `group`); otherwise nothing is stored for the group.
65. **Old clients** (`OPS_VERSION` 6) block on `property.nestValues` ("update Hiki"); an old client that applies a
    pulled `value.set(empty)` at a group before updating stores `empty` where others store `group`, which every
    reader treats the same (pre-release, as earlier meaning changes).
66. **`planRetype` defaults to `KeepAside`** for a retype to Group, so existing callers keep today's behaviour until
    the dialog passes a choice.

New with the group-conversion follow-ups (§1.9 "Concurrent writes", 2026-11-15):
67. **Where the conversion is recorded**: on the Group property (`nestedInto`), set by its own change kind
    `property.setNestedInto` in the conversion's operation, so undo, LWW and races are those of any schema field.
    Recording it inside `property.nestValues` would have needed an inverse kind anyway.
68. **A late explicit empty** at the slot goes into the subproperty too (the conversion moved empties as well); before,
    it was stored as the group (no visible change).
69. **Below the slot** only list elements (subproperty a list) and fields of the subproperty's instance type are
    redirected, and only where the subproperty has a live value on that page (otherwise the write keeps today's
    rule); `value.delete` / `value.restore` / `value.move` of old-kind rows are not redirected (they hit the
    conversion's tombstones, a visible no-op).
70. **A slot holding a value kept aside** (moving couldn't take it) is not redirected: the late write replaces it, as
    before; the page stays a KindMismatch until someone fixes it.
71. **A Tag value is the tag's normalized text** (no ids; 1–200 characters) (§1.10).
72. **A Tag value doesn't add the tag to its own page's tags** (§1.10).
73. **A Tag value may name a tag no page has**; it matches nothing then (§1.10).
74. **A future tag rename rewrites Tag values** with the same text in the same operation (§1.10, G29).
75. **Conversions**: text and select ↔ tag only; `#` and spaces trimmed; blank → empty (§1.10).
76. **A Tag reads as Text in the language** (no `LangType.Tag`) (§1.10).
77. **"Matching page" offers single, top-level Tag properties of any live type** (§1.10).
78. **Queries matching on a Text property still read back into the builder** but aren't offered (§1.10).
