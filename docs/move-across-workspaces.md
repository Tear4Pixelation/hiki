# Moving pages between workspaces

> Status: **decided, being built** (2026-11-24; the user's decisions are in §10 "Decided" and override the text
> below where they differ: no `pagesMayLeave`, Copy to… for non-admins of shared workspaces, no moves into someone
> else's personal workspace). Roadmap item (High, Feature): "Move to" gets a workspace picker, and
> a page with its subpages can move to another workspace of the same server. This document answers G1 of
> [accounts.md](accounts.md) ("Gaps") and **replaces its sketch** (copy with new ids, then trash the originals);
> §2.1 explains why. Mockup: [`mockups/move-dialog.html`](../../mockups/move-dialog.html). Decisions for the user are
> marked **[Decision]** and collected in §10.

The user's brief, in short: the option lives in the Move dialog (a workspace dropdown under the headline, "this
workspace" by default, listing only workspaces you may move to; plus a tag filter and a sort); **people with access
keep it**, including agents, and simply find the page in another workspace; if the target doesn't allow agents, a
pop-up offers **Cancel** or **Remove the agents**; edge cases such as "you may not invite someone there" must be
thought through before building.

## 0. Summary

- **Same ids, real move.** The subtree's rows leave the source file and enter the target file with their ids,
  versions and text state unchanged. Links, share-link URLs, agents' references and offline edits keep pointing at the
  right page. Nothing is copied and nothing goes to the source's trash.
- **A server command, not an operation.** A cross-workspace move spans two workspace files, two writers and two feeds,
  so it can't be an outbox operation. It is a JSON command like the access commands (A13): online only, authorized on
  the server against both workspaces, never rebased. It runs as a small **saga with a durable record** in
  `accounts.db` (prepare, import into the target, commit in the source), which is crash safe and idempotent.
- **Per-page grants travel, workspace-level grants don't.** Every explicit entry on a moved page (people, server
  groups, links, agents, the members cap, the Agents row, property access) is carried, but **carrying an entry counts
  as setting it in the target**. Each one must pass the target's `AccessPolicy.authorize` for the mover. An entry
  that wouldn't pass is a **conflict**: the mover removes it or cancels. The agents pop-up the user described is one
  case of this rule. The other cases are no right to share there, guests off, a link audience not allowed there, and
  a group that doesn't exist there.
- **Moving needs Full access on the whole subtree** (as Delete forever does), plus the right to add pages at the
  destination. So a move can never raise anyone's rights or take a page away from people who manage it.
- **Types are per workspace.** Each type a moved page uses is resolved by one of three choices: use the target's type
  of the same name, bring a copy (same ids), or keep the values as page properties. The choice depends on the mover's
  schema rights in the target.
- **Offline edits aren't lost.** A device that edited a moved page offline gets a new rejection `moved`. If its
  principal can open the page in the target, the app re-queues the edits there. Otherwise they go to "Export my
  changes", as for any lost page today.

## 1. What exists today (grounded in the code at `5296635b`, Server 0.8.6)

| Area | Fact | Where |
|---|---|---|
| Storage | One SQLite file per workspace (`workspaces/<id>.db`) plus `accounts.db`. **No code writes two workspace files in one action**. Workspace transfer (A9) is not built either (G44). The only cross-file pattern is workspace file + `accounts.db`, written authority first and repaired at startup (`Workspaces.reconcile`). | accounts.md A11; `server/…/workspaces/WorkspaceRegistry.kt`, `Workspaces.kt` |
| Writer | One writer per file (`SyncService`, one `Channel<WriterRequest>`). Access commands run alone between push groups, so operations and access changes share one total order per file. | `server/…/SyncService.kt` (`runWriter`) |
| Server-made operations | `appendServerOperation` (private, system principal, conflict copies and rename follow-ups). MCP pushes server-built operations through `service.push` with a derived device per agent. | `SyncService.kt`, `server/…/mcp/McpTools.kt` |
| Ids | PageId, BlockId, TypeId, PropertyId, ChoiceId and ElementId are UUIDv7. Primary keys are unique per file. Description pages have derived ids (`descriptionPageIdOf(typeId)`). | `core/…/model/Ids.kt`, `sql/SharedSchema.kt` |
| Types | Per workspace. A page refers to types by `TypeMembership(pageId, typeId)` and by value paths (`p:<propertyId>`, shareable `s:<key>` with type ids or choice-id hashes in the key, `Select(choiceId)`, `Instance(typeId)`). `n:<name>` own values are self-contained. Built: `type.releaseValues` (values become own properties), the orphan rule, `planImportTemplate` (copies types with new ids, "Book 2" on clashes), `planDuplicateType`. | `core/…/model/PropertyModel.kt`, `operations/Change.kt`, `properties/TypeTemplates.kt` |
| Tags | Per-page own list `n:tags` of plain text. No registry, no ids, no colours. | `properties/Tags.kt` |
| Databases | A database block's JSON names types and properties by **id** (`FieldRef.Property`, group keys) and saved views by id (`ViewSlot.Saved`). Its query and footer formulas name types by **name** (`StoredCode`), re-resolved on each device. Saved views are workspace rows. `ViewSlot.Local` exists. | `databases/DatabaseConfig.kt`, `FieldRef.kt`, `model/SavedView.kt` |
| Inline formulas | `{= … }` in block text. The `/link-property` form stores page and property **ids**. | `embeds/InlineFormulas.kt`, databases.md |
| Links | Only `[Label](hiki:page/<id>)`, **without a workspace id**. An unknown target shows the stored label as "Unavailable page" (A23). Backlinks are not built. | `markdown/InlineParser.kt` |
| Access | Page entries (`access_entries`, incl. `property_access`), type grants, members, group roles, workspace blocks, "may add agents" adders and agents' workspace-level grants all live in the workspace file. Share links live in `accounts.db` with a `workspace_id`. | `server/…/AccessSchema.kt`, `core/…/access/AccessState.kt`, `AccountsDatabase.kt` (`links`) |
| Agents | `Subject.Agent` entries (≤ Edit, capped at the owner's current access), `Subject.Agents` (the page's Agents row: a cap, inherited), "may add agents" per person or group, a workspace-level agent grant. **There is no workspace setting that turns agents off.** The closest are the Agents row on a page and nobody holding "may add agents". | `core/…/access/AgentAccess.kt`, ui-agents.md |
| Groups | Server (organization) groups are usable in every workspace, personal ones included ("Decided" 16). Workspace groups and personal groups ("Family") exist only in their own workspace. | accounts.md GR1, GR2 |
| Quota | **Per workspace** (default 1 GB). When full, only shrinking pushes are accepted (413 `quotaExceeded`). | `server/…/workspaces/StorageQuotas.kt`, deploy.md D2 |
| Attachments, comments, history | Not built (G3, G2, G6). Only workspace icons are uploaded. | accounts.md "Gaps" |
| Client | One local SQLite per (server, account, workspace). **Only the open workspace syncs**. A lost workspace or page is purged after "Export my changes". | `app/…/accounts/ClientDatabases.kt`, `data/HikiSession.kt`, `HikiAccountBackend` |
| Switcher API | `WorkspaceSummary` has role, `ownerKind`, `viewOnly` and more, but **no** "may add agents", "editors may share" or "can create top-level pages" flags. | `core/…/accounts/AccountWire.kt` |
| Audit | Share changes in organization workspaces are audited (`page.access*`). Page moves are not. | `Workspaces.auditPageAccess` |
| RTC | On branch `claude/rtc-implementation-2a28b5`, **not merged**. Per-block Fugue state in `blocks.text_state`; the seed depends on `textVersion`; live updates per (workspace, page) subscription. It claims OPS 17, workspace schema 16, client migration 15. | rtc.md on that branch |
| Versions now | Server 0.8.6, `OPS_VERSION` 16, row-feed ops version 14, workspace schema 15, `accounts.db` 8, client migration 14. | `HikiModule.kt`, `Operation.kt`, `ServerDatabase.kt`, `AccountsDatabase.kt`, `ClientMigrations.kt` |

## 2. Semantics

### 2.1 Ids stay the same (replaces G1's "new ids, then trash")

| | **Same ids, real move (recommended)** | New ids, copy, trash the originals (G1) |
|---|---|---|
| Links `hiki:page/<id>` into and out of the subtree | Keep working wherever the reader can open the page (with link forwarding, §3.3) | All break. Every link anywhere has to be remapped, and links in pages the mover can't see can't be remapped |
| Share links (`links.target_id`) | One `workspace_id` update | Re-created with new tokens, so every URL already sent stops working |
| Agents (MCP `read_page` by id), bookmarks, app URLs | Keep working | Break |
| Offline edits to moved pages | Can be forwarded (§2.6): same block ids, same text versions | Lost to "Export my changes" (the ids are gone) |
| RTC text state | Copied as is; the seed (`textVersion`) stays valid | Re-seeded; pending deltas orphaned |
| Source trash | Stays clean | Fills with originals that look restorable. Restoring them creates duplicates |
| Moving back later | The same ids return | A third set of ids |
| Cost | The same id exists in two files during the move window (§2.4), and the source must remember where it went (`moved_out`) | Simpler sync: two independent changes |

Ids are UUIDv7 and unique per file, and `accounts.db` keys page references by `(workspace_id, page_id)`, so the
same id in two files is safe. A page that moves A → B → A gets its id back in A. A's earlier `moved_out` record is
replaced and its rows are inserted again.

### 2.2 What moves

- **The subtree:** the chosen page (or each root of a multiselect, ui-sidebar.md "Multiselect") with every
  descendant, **trashed descendants included**. They stay trashed in the target, so a later restore works there.
  Trashed pages themselves can't be moved: restore first. Moving the root of a trashed subtree isn't offered.
- **Per page:** its row, blocks (incl. database blocks, code, conflict copies, `text_state`), type memberships,
  values (own, shareable, embedded instances, tags), preview overrides, explicit access entries with property
  access, and the per-page server state that refers to it (`row_versions` rows recreated in the target, `bulk_marks`
  with this `page_id` dropped: a page-limited bulk undo doesn't cross files).
- **Not the page:** description pages (they belong to a type), the types themselves (§3.1), saved views (§3.2),
  database **items** that live elsewhere in the tree (a database block shows a query; its items are pages wherever
  they are).
- **Limits** (**proposed**): at most 2,000 pages and 64 MiB of rows per move (the move is held in memory during the
  import). Larger moves are refused with "Move fewer pages at once". Measured during step B2.

### 2.3 A command, online only

`page.move` stays the in-workspace operation. The cross-workspace move is a new command in a new route:

```
POST /api/v1/w/{source}/moves/preview   {roots, target: {workspaceId, parentId?, position?}}
     → MovePreview {planToken, conflicts[], keeps[], gains[], loses{count-only}, types[], notes[], bytes}
POST /api/v1/w/{source}/moves           {planToken, roots, target, choices: {agents, shares, groups, types, savedViews}}
     → MoveResult {moveId, movedPageIds, dropped[]}   | 409 moveChanged (preview again) | 403/404 as A19
POST /api/v1/w/{source}/moves/{moveId}/undo  → MoveResult (the reverse move, §2.7)
```

- **Online only.** Like access commands, it never goes through an outbox and is never replayed by an offline device.
  The app offers other workspaces only while connected (mockup "Device: Offline").
- **The client flushes first.** Before the preview the app pushes its outbox for the source and waits for the
  confirmation (a few hundred ms normally). Edits that arrive while the move runs are handled by the freeze (§2.4).
- **`planToken`** is a sealed digest (server secret, as feed cursors) of the source and target access snapshots'
  sequences, the root ids and the mover. If anything relevant changed between preview and commit, the commit answers
  409 `moveChanged` and the app previews again. The mover then sees the new conflicts instead of a stale list.

### 2.4 Atomic across two files: a saga with a durable record

SQLite can't commit two WAL files atomically, and each file has exactly one writer that must keep its total order
(A11). So the move is a sequence of steps, each atomic in one file, coordinated by a record in `accounts.db`. The
pattern is the "authority first" rule A11 already uses, extended to three files.

```
accounts.db   workspace_moves(id, source_id, target_id, roots_json, actor, choices_json, state, staging_path,
                              created_at, finished_at)       state: prepared → exported → imported → done | aborted
source file   move_locks(page_id, move_id)                   pages frozen while a move runs
              moved_out(page_id, move_id, target_id, at)     kept 90 days (as row_departures), then pruned
target file   move_imports(move_id, at)                      idempotency of the import
```

1. **Prepare** (`accounts.db`): insert the move with `state = prepared`. A server-wide `MoveCoordinator` mutex
   allows **one cross-workspace move at a time**. Moves are rare, and one at a time rules out lock-order deadlocks
   between two writers.
2. **Freeze and export** (source writer, one request in its queue): re-check every source-side need at this point in
   the order (§4.2). Insert `move_locks` for every page of the subtree. Write the subtree's rows, entries and the
   referenced type and saved-view definitions to a staging file `moves/<moveId>.ndjson.gz` (fsync). Then `state =
   exported`. From now on a push touching a frozen page is refused with a new **retryable** reason `moving`: the
   operation stays in the device's outbox and is retried, like `Busy`.
3. **Import** (target writer): re-check every target-side need and the quota (§3.5). Insert the rows with the same
   ids and the same `textVersion`/value `version` (row-local counters, A18). Apply the choices: type mapping (§3.1),
   group expansion and dropped entries (§4). Write the access entries, `move_imports(moveId)` and new `row_versions`.
   Log one server operation `workspace.moveIn` (author = the mover). Publish the access snapshot and nudge the
   replicas that gain scopes. Then `state = imported`. The import is idempotent: a repeated import sees
   `move_imports` and does nothing.
4. **Re-point `accounts.db`**: kept links get `links.workspace_id = target` (dropped links are revoked: `revoked`
   first, A11). `user_seen` and `user_hidden` rows of the moved pages are re-keyed. Write the audit events (§5.4).
5. **Commit** (source writer): physically delete the subtree's rows and entries (not the trash). Insert `moved_out`
   per page and record a departure per scope, so every replica's next feed removes them (A21's "removed" part).
   Delete `move_locks`. Log `workspace.moveOut`. Send socket `moved` notices (§2.8). Then `state = done`. Delete the
   staging file.

**Recovery at startup** (beside `reconcileAll`): a move in `prepared` or `exported` rolls **back** (the source
deletes its `move_locks`, staging deleted, `aborted`). A move in `imported` rolls **forward** (steps 4–5 again, all
idempotent). So a crash never loses the page and never leaves it frozen. At worst there is a short window between
steps 3 and 5 in which a person who sees both workspaces sees the page in both. The source copy is frozen
meanwhile, so the two can't diverge.

**Why not export over the feed or a sync client:** the server already holds both files. Reading rows directly
inside the writers keeps the move consistent with each file's order, and it needs no device, no cursor and no second
authorization path.

### 2.5 Feeds

- **Source replicas** receive `{"remove":{"scope":…}}` for each moved page's scopes, exactly as when access is lost.
  New line (**proposed**): `{"moved":{"pageId":…,"workspaceId":…}}` before the removal, **only** for replicas whose
  principal can view the page in the target, so their app can say "Moved to Ontic Labs" instead of "You no longer have
  access". Everyone else gets the plain removal, which reveals nothing about the target.
- **Target replicas** get the new scopes as a backfill (A21 "added"). Large moves are staged on the device as today.
- The mover's own devices: the source removal arrives through the open session's feed. The target appears when the
  mover opens it (only the open workspace syncs).

### 2.6 Offline clients and edits that race the move

| Situation | What happens |
|---|---|
| A device pushes an edit to a frozen page (step 2–5) | `moving` (retryable): it stays in the outbox and is retried after a back-off |
| It pushes after the commit (seconds or weeks later) | Source answers a new rejection **`moved`**, from `moved_out` (90 days). The detail carries `targetWorkspaceId` **only** if the principal can view the page in the target (checked against the target's snapshot at that moment); otherwise the reason is plain `notFound` (A19), so nothing about the target leaks |
| `moved` with a target | The app keeps the operation in `rejected_operations` with the target. When that workspace is opened (or at once, if its database is open), it **re-queues the operation in the target's outbox** and says "2 changes to “Reading list” were saved in Ontic Labs". Same block ids, and the text base version still detects conflicts: the target's device id differs from the source's, so a stale edit becomes a conflict copy, never a silent overwrite |
| An operation touching moved and unmoved pages (e.g. a block dragged between them) | Rejected as a whole (`notPossible`), and its text goes to "Export my changes". Rare; splitting operations isn't worth it |
| `moved` without a target, or after 90 days | As a lost page today (A21): "couldn't be saved because you no longer have access", Export my changes / Discard |
| An open editor on a moved page | Closes with the `moved` notice and an **Open** action (if visible in the target), or the access-lost text |

### 2.7 Undo

- **Ctrl+Z doesn't undo a cross-workspace move.** Undo stacks are per workspace session and in memory (operations.md
  §4). Their groups for the moved pages are dropped (`dropGroupsMentioning`, as on access loss).
- **The snackbar's Undo** ("Moved “Reading list” to Ontic Labs" · Open · Undo) calls `…/moves/{id}/undo`: the
  reverse move to the old parent and position, run as the same saga. **[Decision]** Recommended: while the snackbar is
  up (and at most 10 minutes later from a history entry), Undo also **restores what the move dropped** (removed
  agents, shares, links), authorized as the reversal of the mover's own action. This is refused for any entry whose
  subject's page access changed since (e.g. the agent's owner left), with "Moved back; 1 share couldn't be restored".
  After that window, "Move back" is an ordinary move with fresh conflicts.

### 2.8 Presence, sockets, RTC

- Socket page subscriptions on (source, page) end at step 5 with `{"access":{"pageId":…,"status":"moved",
  "workspaceId":…}}` (the workspace only for principals who can view it there; otherwise `lost`). Presence and carets
  on the page end. The target has no presence until people open it there.
- **RTC (not merged yet):** `blocks.text_state` and `textVersion` are copied verbatim with the rows. This happens
  through the server's import, not as `block.create` operations, so the rule "inserted ids belong to the operation's
  device" doesn't apply. Foreign replica ids in the state are only history. Live sessions end with `moved`. Clients
  open the page in the target and re-seed from the copied state. Whichever lands second (RTC or this) adds
  `text_state` to the export.

## 3. What travels and what breaks

| Item | Travels? | In the target |
|---|---|---|
| Page rows, blocks, order, trashed descendants | ✓ same ids | unchanged |
| Block text, Markdown, code, math, tables | ✓ | unchanged |
| `textVersion`, value `version` | ✓ | counters continue from the same values |
| RTC `text_state` | ✓ (when RTC is merged) | §2.8 |
| Conflict copies | ✓ (they are blocks) | unchanged |
| Own values `n:…`, tags `n:tags` | ✓ | unchanged. Tags are plain text with no registry, so the target's tag filter simply learns new tags |
| Type memberships, `p:`/`s:` values, `Select(choiceId)`, `Instance(U)`, preview overrides | depends on §3.1 | mapped, copied or released |
| Database blocks: FieldRefs, group keys | ✓ ids | valid with "Bring a copy". Re-mapped with "Use theirs". Columns fall back to name-based fields with "Keep as page properties" (§3.1) |
| Database blocks: query text (`pages(Book)`) | ✓ | **re-resolves by name in the target**: shows the target's Books. The review says so (§7) |
| Saved views (`ViewSlot.Saved`) | §3.2 | copied or turned into a `Local` slot |
| Inline formulas `{= … }` with names | ✓ | evaluate over the target replica |
| Inline `/link-property` (`page(id).getProperty(propertyId)`) | ✓ text | works for targets inside the subtree. Pages outside show "Unavailable page" (A23) |
| Links inside the subtree | ✓ | work (same ids) |
| Links from moved pages to source pages, and from source pages to moved ones | ✓ text | "Unavailable page" in the closed world. **Link forwarding** (§3.3) opens them across workspaces for people who can see both ends |
| Backlinks | — (not built) | when built: computed per replica, so cross-workspace referrers don't show |
| Attachments | — (not built, G3) | requirement for G3: page-scoped blobs must be movable (copy, then delete; counted in the target's quota) |
| Comments | — (not built, G2) | requirement for G2: comments are page-scoped rows and move with the page |
| History | — (not built, G6) | the operation log stays in the source. When G6 is built, the target's history starts with "Moved from <workspace> by Jan". The name is shown only to people who can see that workspace, otherwise "another workspace". Earlier entries are not served across files (**proposed**) |
| Presence, carets, live sessions | ✗ | end with `moved` (§2.8) |
| Pins, recents, local search history (device-local) | re-keyed by the app when it learns of the move; otherwise dropped | — |
| `bulk_marks` with the page | ✗ | a page-limited bulk change can't be undone across files |
| Workspace-level grants (roles, group roles, type grants, members cap semantics, agents' workspace grants) | ✗ | the page takes the target's (§4) |

### 3.1 Types

A page's typed values carry ids from the source's schema. For every type the subtree uses, closed over value types
(`instance(U)`, `list(instance(U))`, `Type` values, as A16's closure), the mover picks one of three choices. Each
needs a right in the target:

| Choice | What happens | Needs in the target |
|---|---|---|
| **Use theirs** (the target has a type with the same name) | Values are re-keyed to the target type's properties where **name and value kind** match. Select choices match by label; missing labels become own values unless the mover may edit the schema. Unmatched values become own properties (`n:<name>`, "name (2)" on clashes, the `type.releaseValues` rule). Paths, choice ids, `Instance` ids and FieldRefs are rewritten by a pure planner in the import (as `planImportTemplate`'s remap) | Schema View (every member has it); a guest only if the type is in their closure |
| **Bring a copy** | The definitions are inserted with **the same ids** (type, properties, choices, description page and blocks). Values, FieldRefs and saved views stay valid with no rewrite. A name clash gets "Book 2" (the template rule). If the target already has this type id (an earlier move brought it), that copy is reused. Missing properties are added if the mover may edit the schema; otherwise their values become own values | `Workspace(EditSchema)`: Admin, or Editor with `editorsMayEditSchema` |
| **Keep as page properties** | Memberships are dropped and every value becomes an own property (`type.releaseValues` semantics on the moved pages only) | nothing |

**[Decision]** The default per type. Recommended:

1. **Use theirs** when the target has a type of that name and every property in use matches by name and kind.
2. Otherwise **Bring a copy**, when the mover may edit the target's schema.
3. Otherwise **Keep as page properties**.

The review lists only types where the default loses structure. A choice the mover can't use is disabled with its
reason ("Only people who can edit types in Design Team can bring a type").

### 3.2 Saved views

A database block's `Saved(id)` slots: if the mover may create saved views in the target (`EditSavedViews`: Admin or
Editor), the views are copied with the same ids (their FieldRefs follow §3.1's choice). Otherwise each slot becomes a
`Local` slot with the view's config, so the block looks the same and only the link to the shared view is lost. The
review says "2 saved views become views of this block only".

### 3.3 Link forwarding (recommended, its own step)

A link whose target isn't in the open replica asks `GET /api/v1/pages/{pageId}/location` → `{workspaceId}` if the
caller can view that page in some workspace of this server, else 404, **byte-identical** to a page that doesn't exist
(A23: hidden and missing look the same). The app then offers "Open in Ontic Labs". The label stays the author's text,
because titles of other workspaces are never pulled into this replica. The endpoint is rate limited (A4) and looks up
`moved_out` first, then the caller's workspaces. This is useful beyond moves (links pasted from another workspace
work too). **[Decision]** Build it with the move (recommended), or later.

### 3.4 Database items and "pages(T)"

Moving a page that shows a database moves the block, not the items. The 12 Books elsewhere in the source stay. In
the target the same query shows the target's Books. Moving a typed page out of the source likewise removes it from
every source database. Both are stated in the review ("Good to know"), because they are the most surprising part of a
move for someone thinking in Notion's "a database contains its rows".

### 3.5 Quota

The preview estimates the import's bytes (the staged rows' size). The target must have that much **below its quota,
without the grace margin** (deploy.md D2). Otherwise the move is refused with "Not enough storage in Ontic Labs (needs
3.2 MB)". It never fills the target and never leaves the source half-moved. The source frees the space at step 5
(after its next checkpoint).

## 4. Access

### 4.1 The rule

**A moved page keeps its explicit page entries; workspace-level grants don't come along; and carrying an entry is the
same as setting it in the target.** So the page behaves as if the mover had moved it and then re-shared it by hand in
the target. Anything the mover couldn't have done by hand is a conflict they resolve (remove, or cancel) before
anything moves. This is the user's preference ("keep the pages shared with those people") made safe. The
mover can't use a move to grant what they couldn't grant directly.

Order of evaluation (pure core function `planMoveAccess`, §8): the target state **after** the rows are placed and
**without** any carried entry gives the mover's level `L` on each moved page (inherited from the destination). Then
each carried entry, top-down, is checked with `AccessPolicy.authorize(SetEntry(page, subject, level, propertyAccess))`
for the mover against the state built so far. The mover's own `User` entry is checked like any other, so they can't
carry a Full grant that someone gave them in the source into a workspace where they are a Viewer.

### 4.2 Who may move a page to another workspace

All of these, checked at preview and again in the writers (steps 2 and 3):

1. **Full on the root and on every page of its subtree in the source**, as `page.purge` (A20). A cross-workspace move
   takes the page away from everyone in the source who sees it through the workspace, which is as strong as deleting
   it. Edit, which suffices for `page.move` inside a workspace, is not enough. **[Decision]** (recommended: Full on
   the subtree).
2. **The source allows pages to leave.** New workspace setting `pagesMayLeave` (**[Decision]**: recommended values
   *Anyone with full access* (default for personal workspaces) and *Admins only* (default for shared workspaces), so
   an organization's pages don't walk out of a shared workspace without an admin). Moving *into* a workspace needs no
   extra setting: it's adding pages, which the role already governs.
3. **The destination accepts pages from the mover**: Edit on the new parent, or `CreateTopLevel` for the top level
   (A20), and the mover isn't blocked there (GR13).
4. **Online**, and the page is not a description page and not trashed. A "Shared with me" root (its parent hidden
   from the mover) *can* be moved if 1–3 hold. Its hidden parent isn't touched, and the dialog never shows the
   parent's id or title (the projection hides them, A15).

The workspace dropdown lists only workspaces where 3 holds for at least one place and, for other workspaces, only
when 1 and 2 hold for the picks. With 1 or 2 failing, the dropdown shows only "This workspace" and the support text
"You can move this page to another workspace when you have full access to it and all its subpages" (or "Only admins
of <source> move pages out of it").

**Hidden subpages:** rule 1 refuses a page with a subpage the mover can't see. The refusal reads the same as for a
visible subpage without Full ("…full access to it and all its subpages"), and the preview's counts include only
visible pages. This reveals that *some* subpage isn't fully manageable, as Delete forever already does (A20 "built
2026-11-18"). It never says whether it is hidden or how many there are. Accepted as the same residual signal as purge.

### 4.3 Subject by subject

| Subject on a moved page | Carried? | Conflict when … | Recommended resolution |
|---|---|---|---|
| `User(u)`, an organization member | ✓ | the mover can't share there (`editorsMayShare` off and the mover is an Editor; or no Full at the destination) | Remove, or cancel ("Ask an admin of <target> to move it") |
| `User(u)`, a server guest (not an organization member) | ✓ | target is a shared workspace and `allowGuests` is off; or the mover can't share | Remove, or cancel. Into a personal workspace guests always work ("Decided" 15) |
| `User(u)` blocked in the target (workspace or organization block) | ✓, **inert** while blocked (GR13 keeps entries of blocked people) | never shown as a conflict | Nothing is said. Blocks are visible to Admins only, so a non-admin mover must not learn of the block |
| `User(u) → None` (person-level restriction) | ✓ | can't set it (no Full) | Remove (the page becomes visible to u if their other routes reach it: said in the review) |
| `Group(g)`, a server group | ✓ | can't share | Remove, or cancel |
| `Group(g)`, a workspace or personal group ("Family") | ✗ (the group doesn't exist in the target) | always | **[Decision]**: recommended **"Share with each person"** (one `User` entry per current member at the group's level; members the mover can't share with become conflicts) or **Remove**. Default: share with each person. It keeps the user's "people keep access", and the review says that later group changes won't apply |
| `OrgMembers(o)` | ✓ (one organization per server) | can't share; into a personal workspace it's allowed, since "Everyone in Ontic" is a page share | Remove, or cancel |
| `WorkspaceMembers → L` (the members cap) | ✓, **re-interpreted**: it now caps the *target's* members | can't set it | **Carried by default** when allowed, because it keeps a restricted page restricted. A personal target has no members, so it's dropped silently. If the mover can't set it, it's a conflict: "Visible to every member of Ontic Labs" (Remove and move / Cancel) |
| `Link(l)` | ✓ (`links.workspace_id` re-pointed, same token, same URL) | the audience isn't allowed in the target (`linkAudiences`, `allowPublicLinks`), or the mover may not create links there (`canCreateLink`) | Remove (revoked: the URL stops working), or cancel. Open link sessions re-resolve on their next request (A25) |
| `Agent(a)` | ✓ | see §4.4 | Remove agents, or cancel (the user's pop-up) |
| `Agents → L` (the page's Agents row) | ✓ | can't set it; or the target forbids agents | Remove |
| Property access on any entry (A16) | ✓ with its entry | — | carried as stored. An entry without a stored value takes the target's default for that subject, which can differ: a person who is an organization member outside the target gets `Edit` by default, a guest `Read`. The review lists "Ben can now edit properties" when the effective value rises; rising needs the same authorization |
| Type grants (`pages` facet) giving access to moved typed pages | ✗ (workspace level) | — | **Count only** in the review: "4 people who see every Book in Jan Novak lose these pages" (counts within what the mover can see; they're Admin-set in shared workspaces, A13) |
| Members' baseline (role) in the source | ✗ | — | Review: "Members of <source> lose access unless shared with them" as a count of people the mover can see in the members list. For a personal source this is nobody |
| Implicit Admins of the target (organization Owners/Admins, workspace Admins) | gained | — | Review: "Admins of Ontic Labs can always see and manage it" (they can't be restricted, A13). This is the price of moving into a shared workspace and must be visible |

### 4.4 Agents, and "a workspace that doesn't allow agents"

Today nothing at workspace level turns agents off (§1). Carrying `Agent(a)` entries is still checked like adding them
(`authorizeAgentGrant`). An entry is a conflict when, in the target at the destination:

- the agent's **owner may not add agents** there (no "may add agents" for the owner or their groups);
- the destination's inherited **Agents row is No access**, unless the moved page carries its own Agents entry *that
  the mover may set*. Otherwise a carried `Agents → Edit` would override the target's "No agents here", nearest
  entry wins;
- the agent's level is **above its owner's level** there (the owner's carried entry counts);
- the owner has **no access at all** in the target. The entry would be inert (capped at the owner's None), so it's
  dropped with the agents rather than kept as clutter.

**[Decision] A real "Agents allowed" switch per workspace** (recommended: yes). `WorkspaceSettings.agents:
Allowed | NotAllowed` (Admins; default Allowed), enforced in `resolveAgentAccess` as a cap **above** page entries, so
no page can override it. That matches the user's words ("the different workspace doesn't allow agents") and gives
admins one switch instead of setting the Agents row on every top-level page. With it, the pop-up's headline is
"Agents aren't allowed in Ontic Labs". Without it, it is "Agents can't come along", with each agent's reason.

**The pop-up** (mockup "Conflicts: Pop-ups, then review"). It opens when a destination in such a workspace is
chosen:

- headline "Agents aren't allowed in Ontic Labs", icon `smart_toy`;
- support text "To move Reading list there, remove these agents from it and its subpages. Their owners can't add them
  back in Ontic Labs.";
- one row per agent: name, **Agent** badge, "Jan's agent · Reading list and 3 subpages", level;
- actions **Cancel move** (text) and **Remove agents** (filled tonal). Remove continues to the review, where the
  agents show as Removed; nothing is removed until **Move**.

The mover may remove *other people's* agents this way. That needs only Full on the pages, which the mover has (§4.2),
and anyone with Full may lower or remove an agent (accounts.md 17).

### 4.5 Personal ↔ shared, and other boundaries

- **Personal → shared:** the page gains the target's members (by role, capped by any carried members cap) and its
  Admins. Guests stay as guests if `allowGuests`. The owner's own agents with a *workspace-level* grant in the personal
  workspace (allowed only there, "Decided" 15) keep only page entries.
- **Shared → personal:** members lose access unless an entry carries them; organization admins lose access (A30:
  privacy from them is what personal workspaces are for). Hence `pagesMayLeave` (§4.2). Workspace and server groups:
  server groups are allowed on personal pages ("Decided" 16), workspace groups are §4.3's choice.
- **Personal → someone else's personal workspace:** only if the mover can add pages there, which means a page
  shared with them at Edit (personal workspaces share pages only). The move then lands under that page. The owner of
  the target becomes the implicit Admin. **[Decision]** recommended: allowed (it follows from the rules). The review
  says "<owner> owns this workspace and can see and manage it".
- **Organization boundaries:** one server is one organization ("Decided" 14), so every move stays inside one
  organization. The organization-level rules (`allowGuests`, `allowPublicLinks`, groups usable everywhere) apply in
  the same way on both sides.
- **Other servers:** **out of scope.** Different user ids, groups, agents, keys and quotas, and no shared secret to
  carry a grant. The path is Export (built: Markdown/HTML) and a future import. The workspace dropdown lists only
  workspaces of the account the source belongs to.

## 5. Security

### 5.1 Nothing leaks

| Channel | Rule | Test |
|---|---|---|
| The workspace dropdown | lists only workspaces of the caller's own `GET /workspaces`; never a workspace they can't open | `MoveRoutesLeakTest`: a caller who isn't a member gets the same 404 as for a non-existent workspace |
| Destination list | `GET /w/{target}/moves/destinations` returns only pages the caller can **see** in the target (id, parent if visible, title, icon, tags, can-add-subpages), computed from their `AccessMap`. A visible page whose parent is hidden is a root, as in the sidebar projection (A15) | oracle against `resolveAll`; a canary title in a hidden page never appears |
| Preview | lists subjects only as the share dialog would show them to the mover on the source page (A26), and counts of people who lose access only within what the mover can see. Blocks in the target are never mentioned (§4.3) | `MovePreviewLeakTest`: byte-identical previews whether or not a target page, person, block or group the mover can't see exists |
| Rejections | `moved` carries the target only for principals who can view the page there; everyone else gets `notFound` (A19) | `RevocationLeakTest` gains a Move category |
| Feeds and sockets | `moved` lines and socket notices carry the workspace only for principals who can view the page there | `NoninterferenceTest`: a move is invisible (feeds, nudges, socket) to a guest of the source who can't see the moved pages, and to a member of the target who can't see the destination |
| Link forwarding | hidden and missing read the same (A23); rate limited | `SessionLeakTest` |
| Staging file | `moves/<id>.ndjson.gz` in the data dir, 0600, deleted at `done`/`aborted`, included in no backup (A33 skips `moves/`) | `MoveRecoveryTest` checks it's gone |
| Purge in the source | the source's devices purge every row of the moved scopes (A21's purge rules: rows, search, caches, history quotes) | the A21 canary scan, now also after a move |

### 5.2 No escalation

- **Full on the subtree** (§4.2.1) means no one without full control of a page can relocate it, change its audience
  wholesale, or take it from the source's managers. An Editor with Edit only can't move a restricted page into their
  personal workspace, where they'd be its Admin (the classic escalation this rule exists for).
- **Carrying = setting** (§4.1): every carried entry passes `authorize` in the target as the mover, including their own
  entry, the Agents row, the members cap and links. A move can only produce a target state the mover could have produced
  by moving and then sharing by hand.
- **Agents** stay capped at their owner's *target* access and at Edit, through the unchanged `resolveAgentAccess`. A
  carried agent entry can't exceed what its owner could add.
- **Footprints and the row audit** (A19) still guard everything that later edits these pages. The import itself is a
  server step, audited for scope consistency like server operations (A19.5).
- **Fuzz** (core, `MoveAccessFuzzTest`): random trees, entries, roles, groups, agents and settings on two workspaces.
  For each move the plan's resulting target `resolveAll` must be ≤ what "move with `page.move` semantics, then the same
  `SetEntry`s through `authorize`" gives, for every principal (10,000 seeds; 200 per step during development, per the
  test budget).

### 5.3 Abuse

- A server-wide move lock and the size limit (§2.2) bound the cost; `POST /moves` is rate limited per user (10 a
  minute, **proposed**).
- Moving many pages *into* someone else's workspace needs Edit or `CreateTopLevel` there, and counts against the
  target's quota like any write.

### 5.4 Audit

`page.movedOut` (source) and `page.movedIn` (target) with ids only: move id, root, page count, other workspace id,
actor, dropped entry counts per kind. They're written in organization workspaces' logs, as `page.access*` are, and in
the actor's own account log for personal workspaces. Dropped shares are audited as `page.accessRevoked` with
`reason: move`.

## 6. Edge cases

Each has a recommendation. **[Decision]** marks the ones for the user.

1. **Moving to the same workspace** stays `page.move`, immediate, Ctrl+Z, no review. The dropdown changes only the
   list.
2. **A page with subpages the mover can't see**: refused with the generic "full access to it and all its subpages"
   (§4.2). Never says hidden.
3. **Trashed descendants** move along and stay trashed (§2.2). **[Decision]** recommended: move them; the alternative
   (leave them in the source trash) breaks their restore.
4. **Moving a trashed page**: not offered; restore first.
5. **A "Shared with me" page** (its parent hidden): movable if §4.2 holds; the hidden parent is untouched.
6. **The destination is under a page shared more widely**: allowed; the review lists who gains access (as A20 (36)'s
   "Visible to the people who can see <parent>").
7. **The mover would keep less than Edit** after the move: impossible (Edit on the destination is required and
   inherited).
8. **Two people move the same page at once**: the move lock and the freeze. The second's commit gets `moveChanged`
   (its plan token is stale) or `notFound` (already gone).
9. **Someone edits during the move**: `moving`, retried; after the commit `moved`, forwarded (§2.6).
10. **A device offline for weeks** with edits: forwarded if it can see the page in the target, else Export my changes
    (§2.6). After 90 days (`moved_out` pruned): `notFound`, Export my changes.
11. **Text conflict after forwarding**: the target's device id differs, so a stale base gives a conflict copy, never a
    lost edit.
12. **An operation spanning moved and unmoved pages**: rejected whole, Export my changes (§2.6).
13. **Crash mid-move**: roll back before the import, roll forward after it (§2.4).
14. **Target full**: refused before anything moves (§3.5).
15. **Source over quota** (only shrinking pushes accepted): the move is allowed (it shrinks the source).
16. **Target type of the same name but different properties**: "Use theirs" maps what matches; the rest become own
    properties; the review lists them ("Rating has no match").
17. **The type was copied by an earlier move and edited since**: the copy is reused; values of properties deleted
    since show by the orphan rule; missing properties are re-added only with schema rights.
18. **Embedded instances of a type the target lacks**: part of the type closure (§3.1), resolved with the same choice.
19. **Select choices missing in "Use theirs"**: added if the mover may edit the schema, else the value becomes an own
    select value (own values carry their own choices, `declaredType`).
20. **Database block with saved views and no right to create views**: the slots become `Local` (§3.2).
21. **Database block whose query names a type the target lacks** (`pages(Book)` and Book not brought): it shows the
    language's unknown-type error, as any query does. The review warns.
22. **Inline `/link-property` to a page outside the subtree**: "Unavailable page" (A23).
23. **Links into the moved page from the source**: "Unavailable page" there; with link forwarding (§3.3) "Open in
    Ontic Labs" for people who can see it.
24. **A share link's audience not allowed in the target**: conflict (§4.3); removing revokes it.
25. **An open anonymous link session** during the move: its next feed in the source is empty, and it re-resolves to
    the target through the link token (the link row now names the target). The session isn't revoked.
26. **A guest whose only access was this page**: they keep it in the target (guest of the target now; their switcher
    shows the target under "Shared with me", their source entry disappears if nothing else is shared there).
27. **A person blocked in the target**: entry carried, inert, not mentioned (§4.3).
28. **A workspace group (Family)**: share with each person or remove (§4.3) **[Decision]**.
29. **An agent whose owner may not add agents in the target**, or the target disallows agents: the pop-up (§4.4).
30. **An agent of someone else** (Ana's agent on Jan's page): removable by the mover with Full; restored by Undo
    within the window only (§2.7).
31. **An agent with a workspace-level grant only** (no page entry): has no page entry to carry. It loses the pages,
    which the review lists under "Lose access" (its owner sees it in their agent's "Where it has access").
32. **The mover can't share in the target** (Editor, `editorsMayShare` off): the share pop-up (mockup, Design Team):
    remove all carried shares, or cancel and ask an admin.
33. **`OrgMembers` into a personal workspace**: allowed (it's a page share).
34. **The members cap into a personal workspace**: dropped silently (no members there).
35. **Moving into a personal workspace of someone else**: allowed when a page there is shared with the mover at Edit;
    the owner becomes Admin of the page **[Decision]**.
36. **Shared → personal by a non-admin**: needs `pagesMayLeave` to allow it **[Decision]**.
37. **A page used as a type grant's target** (typed page in a type the reading club sees): the club loses it; count in
    the review.
38. **The moved page is the root of the mover's open editor on another device**: that editor gets `moved` and offers
    Open.
39. **Pinned in the source sidebar**: the pin is re-keyed to the target on the mover's device; on other devices it
    disappears with the page.
40. **Description pages, type templates**: never moved (not pages of the tree). Type templates (A26) stay where they
    were shared from.
41. **The source workspace is deleted later**: `moved_out` goes with it; forwarding of very old offline edits then
    falls back to Export my changes.
42. **The target is restored from a backup** to before the move: the pages vanish from the target (the restore's
    rule) and the source no longer has them. **[Decision]** recommended: accept, and say so in the restore dialog
    ("Pages moved into this workspace after the backup will be lost"); the staging file is not kept for this.
43. **The source is restored** to before the move: the pages reappear in the source *and* stay in the target
    (duplicates with the same ids in two files). Accepted (restores are rare and explicit); the admin panel's restore
    dialog lists "N pages moved out since the backup will reappear".
44. **Moving back and forth quickly**: each move is a full saga; `moved_out` for a page id is replaced by the newer one.
45. **Bulk move with mixed rights**: the roots the mover can't move across are skipped and named first (ui-sidebar.md
    decision 4: "1 of 4 is skipped: you don't have full access to it"); one saga for the rest.
46. **MCP agents** reading by page id after a move: `read_page` resolves through the caller's workspaces; a page no
    longer visible reads like any missing page (accounts.md "MCP"). `get_access` lists it under the target.
47. **Other servers**: out of scope (§4.5).

## 7. UI (mockup `mockups/move-dialog.html`)

Based on `MovePageDialog` and `MovePagesDialog` (`app/…/shell/SidebarDialogs.kt`, `BulkPageDialogs.kt`): an M3 dialog,
headline "Move “Reading list” to…" (or "Move 3 pages to…"), rows with a 20 dp icon, Label Large, 16 dp indent per
level, 20 dp corners, max 360 dp tall, only **Cancel**. New:

- **Workspace picker** under the headline, full width, 16 dp below it. Default: this workspace. The mockup shows three
  alternatives side by side with a switch: **A** M3 filled text field as an exposed dropdown (recommended: reads as a
  form value, matches the share dialog's fields), **B** outlined field, **C** a full-width tonal menu button.
  **[Decision]**.
  - Content: the workspace's letter avatar (24 dp), its name, the **Personal** tag for the personal workspace, the
    trailing `arrow_drop_down` rotating to up when open.
  - Its menu is HikiMenu, vibrant (`tertiaryContainer`), as wide as the field. Group 1 "This workspace". Group 2 "Move
    to another workspace" with each allowed workspace (avatar, name, trailing role "Editor" / "Admin"), selected =
    `tertiary` / `onTertiary` with a check. Then a note "Only workspaces where you can add pages are listed." Offline:
    the other workspaces are disabled (38 %) and the note reads "Moving to another workspace needs a connection".
  - With another workspace picked, the field's support line reads "Another workspace. You’ll see what changes before
    anything moves." (`swap_horiz`).
- **Filters** and **Sort**: M3 filter chips with a trailing `arrow_drop_down`, 32 dp, 8 dp corners, outlined. A chip
  with something set is selected (`secondaryContainer`, leading `check`). Both open HikiMenus:
  - **Tags**: label "Pages with any of these tags", one checkable item per tag of the workspace (multi-pick, the menu
    stays open), then a group with **Clear filters**. The chip reads "#reading", "#reading +1". A count "3 of 12 pages"
    sits at the end of the chip row. Tags come from `n:tags` (`collectWorkspaceTags`).
  - **Sort**: Tree order (default), Title A–Z, Recently opened (this device's recents; pages have no edit time in the
    model, so "Last edited" would need a new server field). **[Decision]** on the options.
  - Filtered or sorted lists: the mockup's switch shows **flat with paths** (recommended: each row gets its path
    "Engineering › Specs" as a second line, tags as small pills) and **tree with context** (matches plus their
    ancestors dimmed and not choosable). **[Decision]**.
  - **Top level** stays the first row and is never filtered (it's a destination, not a page).
- **Choosing a destination:** in this workspace it moves at once (as today). In another workspace it never moves at
  once:
  1. **Conflict pop-ups** first (alternative "Pop-ups, then review", recommended because the user asked for a
     pop-up): the agents pop-up (§4.4) or the share pop-up ("You can't share pages in Design Team", icon
     `lock_person`, the shares that can't come along, **Cancel move** / **Remove shares**). These are small M3 dialogs
     with a hero icon over the Move dialog. The confirm is filled tonal.
  2. **Review** ("Move to Ontic Labs?", back arrow to the list). It has:
     - the destination card ("Ontic Labs › Research", "“Reading list” and its 3 subpages · links to them keep
       working");
     - **Keep their access** (people, server groups, links, with their levels), the workspace-group choice ("Share
       with each person" / "Remove", a connected button group), **Agents**, **Gain access** (members by role, admins);
     - **Types**: a connected group "Use theirs / Bring a copy / Keep as page properties" with a line explaining the
       pick;
     - **Saved views** (variant A, approved 2026-11-25; hidden when the preview lists none): one review row per
       `SavedViewPlan` (lead `view_kanban` for a board, `table_rows` for a table; supporting "Board · a tab on
       “Reading list”", "… and 2 other pages", or "Table · a view of Book" for a type's view; trailing "Copied" /
       "This table only" for a tab, "Copied" / "Stays here" for a type's view, struck through when it stays: it comes
       only while copying and its type isn't Keep as page properties). Below them the switch row **Bring copies of
       saved views** (lead `content_copy`, the whole row toggles the M3 switch, on by default; disabled without
       `mayCopySavedViews`), whose supporting text says what happens: not allowed "Only admins and editors of
       <target> add saved views. The tabs keep …", off "… <source> keeps every saved view.", on "Copies go to
       <target>, and the moved tables use them (Copy: the copied tables use them). <source> keeps its own, …" plus one
       sentence per type view following its type's choice. Rows and text follow the type choice live; the switch goes
       into the commit as `bringSavedViews` (false when not allowed). The "N saved views become views of their
       database only" note is shown only when a server lists no saved views.
     - **Good to know** (the database query and links notes, "Undo moves it back. Ctrl+Z doesn't").
     - Actions **Cancel**, **Move** (filled tonal, focused).
  - The alternative "All in the review" puts the conflicts into the review instead (agents shown as Removed with a
    note, a warning banner for shares). **[Decision]**.
- **After Move:** the dialog closes, the page leaves the sidebar, the snackbar (ui-snackbar.md) "Moved “Reading list”
  to Ontic Labs" with **Open** (switches workspace and opens the page) and **Undo** (§2.7).
- **Errors:** `moveChanged` re-runs the preview and shows the review again with "Something changed: check again";
  `quotaExceeded` "Not enough storage in Ontic Labs"; offline mid-flow "You're offline: nothing was moved".

### 7.1 Copy to… (decided 2026-11-25)

Copying has its own action, **Copy to…**, next to every **Move to…**: the sidebar's page menu ("Copy to…",
`content_copy`), the multiselect toolbar ("Copy N pages to…", after Move; on a rail too narrow for five buttons the
label shortens to the count), and the command palette ("Page: Copy to another workspace"). It is offered only where the
move seam exists (signed-in hosted workspaces). It is the same dialog and state (`MoveDialogState(mode = Copy)`), not a
second dialog:

- **Other workspaces only.** The current workspace is never a target (duplicating within a workspace is a different
  feature). The menu has one group, "Copy to another workspace", with the workspaces you may add pages to and the
  usual note; offline they are disabled ("Copying to another workspace needs a connection."); with none, a disabled
  "No other workspace where you can add pages"; the server's reason (full access needed, not movable) shows as the
  field's support line as in Move.
- **Opens with only the field.** Headline "Copy “Reading list” to…", the empty filled field (label "Workspace" resting
  in the value's place, 16 dp in, no avatar), the support line "The copy gets new pages there; the original stays
  here.", and Cancel. No chips, list or count until a workspace is picked. While its list loads, a 16 dp progress
  indicator leads the support line.
- **Then the rest enters** as the dialog's lower zone does on open (ShareEntry.kt: the zone, then its rows, fade and
  scale in, staggered). The card's top edge is fixed (where a 640 dp card would be centred, at least 24 dp from the
  window's top), so it grows downward; its height animates with the default spatial spec (at once with reduced
  motion). Nothing above moves.
- **After a destination:** the same conflict pop-ups ("Cancel copy"), review ("Copy to Ontic Labs?", **Copy**),
  types handling and snackbar ("Copied “X” to Ontic Labs …" with Open and Undo, which deletes the copy). Admins and
  owners copy with it too: the verb is the action's, not the role's.

**Move to… no longer turns into Copy.** Before, a member of a shared workspace got a Move dialog whose verb switched
to Copy for other workspaces. Now Move to… always moves: members still see the other workspaces in its menu, disabled
(38 %), with the note "Only admins can move pages out of <workspace>. Use Copy to…". Admins and personal-workspace
owners move as before. No server or protocol change: `GET /move-targets` already tells the client both (`verbOut`).

## 8. Data model and API

**Core** (pure, common): `MovePlan`/`planMove(sourceSnapshot, targetSnapshot, roots, destination, mover, choices)`
→ the rows to write, the remaps, the entries to carry, the conflicts; `planMoveAccess` (§4.1);
`planTypeResolution` (§3.1, reusing `planImportTemplate`'s remap and `type.releaseValues`' naming);
`MoveConflict` (sealed: `AgentNotAllowed(agent, reason)`, `CannotShare(subject)`, `GuestsOff(user)`,
`LinkAudience(link)`, `WorkspaceGroup(group, members)`, `MembersCap`, `TypeNeedsChoice(type, options)`,
`SavedViewToLocal(view)`); `MoveChoices`. New rejection reasons `moving` (retryable) and `moved(targetWorkspaceId?)`.

**Server:** `MoveCoordinator` (the saga, the lock, recovery), writer requests `MoveFreeze`, `MoveImport`,
`MoveCommit`, `MoveAbort`; routes `…/moves/preview`, `…/moves`, `…/moves/{id}/undo`,
`GET /w/{id}/moves/destinations`, `GET /api/v1/move-targets?from=…` (the dropdown: workspaces, role, why some are
missing for the picks), `GET /api/v1/pages/{id}/location` (§3.3). Tables in §2.4. `WorkspaceSettings.pagesMayLeave`,
`WorkspaceSettings.agents` (if decided).

**Client:** the Move dialog (`MovePageDialog` and `MovePagesDialog` merged into one `MoveDialog` with the picker,
chips and the review), a `MoveBackend` seam (TEMPORARY stub first), forwarding of `moved` rejections, the `moved` feed
line and socket notice, re-keying of pins and recents.

## 9. Build plan

Backend and UI run in parallel behind the `MoveBackend` seam (memory: parallelize UI and backend). Version numbers
below assume this lands before RTC. **RTC's branch already claims OPS 17, workspace schema 16, client migration 15**,
so whichever merges second takes the next numbers.

**Backend**

| Step | What | Versions | Tests (targeted) |
|---|---|---|---|
| B1 | Core: `planMoveAccess`, `MoveConflict`, `planTypeResolution` (three choices), saved-view fallback, group expansion; rejection reasons `moving`, `moved` | `OPS_VERSION` 16 → 17 (new rejection reasons and the `moved` feed line; check that the feed is compatible with 16 clients that ignore unknown lines, so `feedCompatibleSince` stays) | core table tests; `MoveAccessFuzzTest` (200 seeds per step) |
| B2 | Server schema: `move_locks`, `moved_out`, `move_imports` in workspace files; `workspace_moves` in `accounts.db`; settings `pagesMayLeave` (+ `agents` if decided) | workspace schema 15 → 16, `accounts.db` 8 → 9 | migration tests from an 0.8.6 fixture |
| B3 | `MoveCoordinator`: preview, freeze/export/import/commit, recovery, staging file, quota check, size limits, audit | Server 0.9.0 | `MoveSagaTest` (crash after each step, both directions), `MoveRecoveryTest`, quota |
| B4 | Push path: `moving` on frozen pages, `moved` from `moved_out` (target only when visible); feed `moved` line; socket `moved` notice; link re-pointing | — | `RevocationLeakTest` + Move, `NoninterferenceTest` + Move, `OutgoingPathsTest` (new routes through the gate) |
| B5 | Routes: preview, move, undo, destinations, move-targets; rate limits | Server 0.9.0 | `MoveRoutesLeakTest`, `MovePreviewLeakTest` |
| B6 | Link forwarding `GET /pages/{id}/location` (if decided) | Server 0.9.x | `SessionLeakTest` |
| B7 | Feature end: convergence simulation with moves (devices offline across a move, forwarding), 5,000 seeds; then deploy (safe migrations, automatic update) | — | simulation 5,000 at the end only |

**Client and UI** (after the user approves the mockup)

| Step | What | Versions |
|---|---|---|
| U1 | `MoveBackend` seam with a TEMPORARY in-memory stub; one `MoveDialog` replacing `MovePageDialog` and `MovePagesDialog`; workspace picker (the chosen variant), menus | — |
| U2 | Tag filter and sort chips, flat-with-paths or tree-with-context lists, empty state | — |
| U3 | Conflict pop-ups and the review step (the chosen variant), snackbar with Open and Undo, errors | — |
| U4 | Wire to the real routes; client forwarding of `moved` rejections into the target's outbox; the `moved` feed line and socket notice (editor closes with Open); re-keying pins and recents | client migration 14 → 15 (a `forward_to_workspace` column on `rejected_operations`) |
| U5 | Link forwarding in the editor ("Open in Ontic Labs") if B6 is built | — |
| U6 | Screenshot tests for the dialog states (separately, `jvmScreenshotTest`), then the pre-deploy run | — |

Docs to update when built: accounts.md (A20 table: the cross-workspace move's needs; A21: `moved`; G1 → done, pointing
here; A34: the audit events), operations.md (§6.2 rejection reasons), ui-sidebar.md (Move to…), ui-agents.md (the
workspace switch, if decided).

## 10. Decisions for the user

### Decided by the user (2026-11-24)

These override the recommendations below and any text above that disagrees. The UI-facing API is in
[move-api.md](move-api.md).

1. **Ids (D1):** same ids, the rows really move. If an id of a moved page already exists in the target (practically
   impossible, but handled), **only the clashing pages get new ids**, and links to them inside the moved pages
   (`hiki:page/<old>`) are rewritten to the new ids.
2. **Who may move (D2):** Full access on the page and all its subpages.
3. **Shared workspaces (D3, replaces `pagesMayLeave`):** there is **no** `pagesMayLeave` setting. In a shared
   (organization) workspace **only workspace Admins (and organization Owners/Admins, who are implicit Admins) may move
   pages out**. Other members get **"Copy to…"**: a copy in the target with **new ids**, leaving the original where it
   is. Copy runs the same grant, agent and type checks as a move (carrying = setting, §4.1), needs no saga and has no
   undo (the copy is an ordinary new subtree the copier can delete). In a personal workspace the owner moves freely
   (still Full on the subtree, which the owner always has). Copy needs the same Full on the subtree as a move (the
   "reveal less" choice: Full already lets them share the pages with anyone).
4. **Agents allowed (D4):** a per-workspace **"Agents allowed"** switch (`WorkspaceSettings.agentsAllowed`, Admins,
   default on). It is a cap above every page entry: with it off, no agent has any access in the workspace, whatever
   the pages say. The move's agent conflict checks it ("Agents aren't allowed in <target>").
5. **Workspace groups (D5):** a workspace or personal group that doesn't exist in the target is shared **with each
   member individually** (each `User` entry passes the usual checks; members who can't be shared with become
   conflicts).
6. **Types (D6):** the target's type if the name and properties match ("use theirs"); else bring a copy if the mover
   may edit types there; else keep the values as page properties. The result reports **what happened per type**, so
   the UI can show a toast.
7. **Undo (D7):** the snackbar's Undo moves the pages back and restores the removed shares and agents, **within 10
   minutes**. Ctrl+Z doesn't undo a move.
8. **Link forwarding (D8):** built with the move (`GET /api/v1/pages/{id}/location`).
9. **UI (D9):** the recommended set (filled field, pop-ups then review, flat with paths, Tree / Title / Recently
   opened). Built by the UI agent.
10. **Not allowed (D10, reverses the recommendation):** moving or copying into **someone else's personal workspace**.
    Targets are the mover's own personal workspace and shared workspaces where they may create pages. Sharing the page
    with that person lets them move it themselves.

### Built (backend, 2026-11-24, branch of the move backend)

API: [move-api.md](move-api.md). Versions: OPS_VERSION 19 (rejection reasons `moving`, `moved`), workspace schema 16
(`moved_out`), `accounts.db` 9 (`workspace_moves`); no client migration yet (U4). Code: core `move/MoveAccessPlanning.kt`,
`move/MoveContentPlanning.kt`, `accounts/MoveWire.kt`; server `workspaces/MoveCoordinator.kt`, `MoveRoutes.kt`,
`MoveSchema.kt`, the freeze in `SyncService`. Tests: core `MovePlanningTest`, server `MoveLeakTest`, the new routes in
`WorkspaceIsolationLeakTest`, fixture `server16-accounts9`.

**Deviations from §2.4–§2.8 (simpler, same guarantees):**

- **The import is the mover's own operations**, not a raw row copy: types (`planImportTemplate` with each definition's
  own ids), pages, blocks, memberships, values and previews are pushed into the target from a device derived from the
  move id, with operation ids derived from it too (a repeat is a duplicate). The target's writer authorizes every change
  like a client push, so the import can't do anything the mover couldn't. Entries go through `applyAccessCommands` as the
  mover; agents through core `authorizeAgentGrant` with **their owner's** policy in the target, then pre-authorized. The
  source removes the pages with the mover's own `page.delete` + `page.purge` (rows, search, departures as any purge).
  Consequence: `textVersion` and value versions start over in the target (row-local counters), and the target's history
  shows the import as the mover's operations.
- **No staging file and no `move_locks`/`move_imports` tables:** the freeze is in memory (`SyncService.freezePages`:
  pushes and share changes touching frozen pages wait up to 30 s; the writer answers a transient, unstored `moving` if
  one slips past). A crash before `imported` rolls back (what reached the target is purged), after it rolls forward.
- **Targets are members only:** the caller's own personal workspace and organization workspaces they are a **member**
  of. A guest there (page shares only) can't type or shape pages, so they aren't offered (reveal less).
- **Copy** needs Full on the subtree like a move, never carries links (a link names one page), and its Undo (10 minutes)
  puts the copy in the target's trash.
- **`moved`** carries the target only to an OPS 19 client of a signed-in user who can view the page there now (checked by
  the push route); everyone else keeps `notFound`. Its detail passes the device gate unredacted for that reason only.
- **Agents allowed** is a setting with its own route (`GET`/`PUT /w/{id}/settings/agents`), not a `PATCH /settings` field;
  the cap is in `agentPrincipalFacts`, `resolveAgentAccess`, `resolveAgentAll`, `agentHas` and `authorizeAgentGrant`.

**Not built yet (gaps):** (saved views: built 2026-11-25, see "Status"); "use theirs" maps only top-level properties of the same name and kind, and
shareable (`s:`) values become own values unless every type is brought; `user_seen`/`user_hidden` and pins aren't
re-keyed; 5,000-seed simulation (B7). (The `moved` signal and the rate limit were closed afterwards, see "Status".)

### Status (2026-11-24, integration)

Backend and UI merged on one branch with the real client; not yet merged into real-app.

- **Client:** `app/src/moveClient/.../HttpMoveBackend.kt` implements the UI's `MoveBackend` over the routes (move-api.md
  "Mapping to the UI seam"); `HikiApp` provides it for the open **hosted** workspace (none for local-only workspaces
  and servers without accounts: the dialog offers this workspace only). It words the server's keys (conflicts, notes,
  type options, refusals), reads the source's tags from the local replica, flushes the outbox before a preview, and
  Open switches workspace and opens the page once it has synced. The in-memory stub is test-only now; the debug flags
  are gone. `MoveClientEndToEndTest` (server jvmTest, which compiles the Compose-free `moveClient` source dir) drives
  it against the hosted server.
- **Moved signal (§2.5, §2.8), built differently:** today's clients throw on an unknown feed line kind, so there is no
  separate `moved` line or socket status. Instead the source's `{"remove":{"scope":…,"targetWorkspaceId":…}}` and the
  socket's `{"access":{…,"status":"lost","targetWorkspaceId":…}}` carry the target as an optional field (absent, byte
  for byte as before, for everyone who can't view the page there; clients ignore unknown keys). `moved_out` is written
  before the source's removal so the socket re-check sees it.
- **Client side of the moved signal (2026-11-25):** storage reads the field into `StoreEvent.Rebased.movedOut` (feed)
  and `SyncSocketEvent.AccessChanged.targetWorkspaceId` (socket); `SessionSync` puts it in `AccessNotice.movedPages`
  and keeps an in-memory record for 24 h (`MovedOutPages`, per source workspace; not persisted), so a moved page opened
  shortly after from recents or a link, or after switching workspaces and back, says so too. An open editor on a moved
  page (or a subpage of one) closes and the pane shows `MovedPagePane`: the `drive_file_move` tile, "This page was
  moved to Ontic Labs", "“Reading list” now lives in Ontic Labs. Links to it keep working." and **Open** (tonal;
  `MoveBackend.openIn`, the link-forwarding path); unsaved changes add the usual Export my changes / Discard banner.
  The name comes from the account's workspace list (`MoveBackend.workspaceName`, registry then server), else
  "another workspace". Moved pages that aren't open get a snackbar "“X” was moved to Ontic Labs" (or "3 pages were
  moved to …", roots only) with **Open**; none on the device that made the move (its own snackbar has Undo and Open).
  Without the field nothing changes: the access-lost text as before. Once the page is back in the tree (Undo) it opens
  as usual.
- **Rate limits (§5.3):** per user, `POST …/moves` 10 a minute and `…/moves/preview` 60 a minute
  (`HIKI_LIMIT_MOVES_PER_MINUTE`, `HIKI_LIMIT_MOVE_PREVIEWS_PER_MINUTE`; 0 turns one off); 429 with `Retry-After`.
- **Saved views (§3.2), built 2026-11-25 (backend, branch `move-saved-views-backend`):** the preview lists
  `savedViews[]` (tab views, then the self-contained views of the closure's types) with `mayCopySavedViews` and
  `savedViewsBecomeLocal`; the commit's `bringSavedViews` copies them with their own ids (reusing an id the target has),
  or makes the tabs `Local` slots at the same positions; a type's view comes only when its type isn't kept as page
  properties. Every view landing in the target (copies, local tabs, the moved blocks' own local views) is carried into
  the target's ids by `MoveViewMapping` (core `move/MoveSavedViews.kt`, on `remappedView`), so the writer never sees a
  source id. Undo restores the moved blocks' original text; copies stay in the target. Details in move-api.md
  "Saved views". Fixed on the way: "keep as page properties" with a select value failed (`value.declare` came before
  its `value.set`). `MoveSavedViewsTest` covers it across two workspaces with a board grouped by a select.
- **Still open:** re-keying seen/hidden state and pins; deeper type matching
  (nested properties, shareable values under "use theirs"); forwarding `moved` rejections into the target's
  outbox (client migration, U4); destination recents for other workspaces (device-local, empty for now); the
  5,000-seed simulation before deploy.

### The original questions

| # | Question | Recommendation |
|---|---|---|
| D1 | Same ids (a real move) or G1's copy with new ids and trashing the originals? | **Same ids** (§2.1) |
| D2 | What may a non-admin move to another workspace? | **Full on the page and all its subpages**, as Delete forever (§4.2) |
| D3 | May pages leave a shared workspace without an admin? New setting `pagesMayLeave` | **Admins only** by default in shared workspaces, **anyone with full access** in personal ones (§4.2) |
| D4 | Add a real per-workspace "Agents allowed" switch (a cap no page can override)? | **Yes**. It makes "the target doesn't allow agents" one clear rule and one pop-up (§4.4) |
| D5 | Workspace and personal groups (Family) on a moved page | **Share with each person** by default, Remove as the alternative (§4.3) |
| D6 | Default per type: Use theirs / Bring a copy (same ids, "Book 2" on clashes) / Keep as page properties | **Use theirs** when the names and kinds match, else **Bring a copy** when allowed, else **Keep as page properties** (§3.1) |
| D7 | Undo of a move restores what it dropped (agents, shares, links)? | **Yes, within 10 minutes**, as the reversal of the mover's own action; afterwards Move back is a normal move (§2.7) |
| D8 | Link forwarding ("Open in Ontic Labs" for links to pages in other workspaces) with the move? | **Yes**, step B6/U5: without it, links into and out of the moved pages break for everyone (§3.3) |
| D9 | UI: picker variant A/B/C; conflicts as pop-ups then review, or all in the review; filtered list flat or tree; sort options | **A filled field**, **pop-ups then review**, **flat with paths**, **Tree / Title / Recently opened** (§7) |
| D10 | Moving into someone else's personal workspace (a page shared with you at Edit) | **Allowed**, the review names the owner (§4.5, edge case 35) |
