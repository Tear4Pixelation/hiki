# Iterations (git-like saved states of a page): design

> Status: **design + mockup, 2026-12-11; revised the same day after the user's review** ("looks pretty good": own
> top-bar button, Now row with Save + Compare, an obvious way out of every old view, phones checked, §4, §5, §5a).
> **Nothing built.** Roadmap item "Iterations (Git-Like)" (Discussion, Medium).
> The user's words: "Iterations would be like git commits that you could create of a page."
> Mockup: `mockups/iterations.html`, served on 18762 (`http://192.168.0.51:18762/iterations.html`): the entry points,
> the Save dialog, the Iterations panel, an old iteration read-only, the diff (text, blocks, properties, a database),
> restore with Undo, sync/offline states, phone. Its **Alternatives** panel holds every open UI choice (★ = recommended).
> Decisions for the user are at the end (§17). **Approved 2026-12-11:** every ★ recommendation, except decision 3: the
> message is **required**. App-facing seam: [iterations-api.md](iterations-api.md); progress:
> [iterations-progress.md](iterations-progress.md).
>
> **Builds on:** [operations.md](operations.md) (operations, inverses, undo groups); [rtc.md](rtc.md) and
> [rtc-r5.md](rtc-r5.md) (Fugue char ids, `~diff` replica, epoch reset, log compaction); [accounts.md](accounts.md) A16
> (property access), A18 (row feed), A21 (purge), A22/G6 (page history, not built); [publish.md](publish.md) (versions,
> `model.json`, `PublishReview` diff, blob copies by reference); [comments.md](comments.md) §4 (anchors, healing,
> orphans); [databases.md](databases.md) (database block = config in block text, rows are pages); [canvas.md](canvas.md)
> (`Page.layout`, `Block.canvas`); [embeds.md](embeds.md) (live ranges, no title snapshot); [images.md](images.md) §7
> (file collector).

## 0. Summary

- An **iteration** is a named, durable, read-only **snapshot of one page** that someone saves on purpose, with a short
  message, like a git commit. The page keeps being edited live (RTC); iterations are the milestones in between.
- It is a **stored snapshot, not a marker in the operation stream.** The log can't rebuild old states: typing is kept 7
  days, everything else 90 days (rtc-r5.md §4), and devices only hold their own operations (A22).
- The **server** captures it from its confirmed state, inside the transaction that applies a new operation
  `page.saveIteration` (OPS 27). Offline, that operation waits in the outbox like any edit.
- Snapshots store **materialized text, never CRDT state or char ids**, so epoch resets, block moves and old clients
  don't matter to them. Storage is **content-addressed per block** (git's trees and blobs), so an iteration costs about
  as much as the blocks that changed.
- You can **view** an old iteration read-only, **diff** any two (or one against now: blocks, text, properties, database
  rows, canvas items), **restore** the whole page or one block (one undo step, history never rewritten: a "Before
  restoring" iteration is saved first), and **copy** an iteration to a new page.
- **Databases:** the database block's setup is block text and comes along for free; the rows (other pages) are frozen
  **as values** (titles, stored values, formula and rollup results at that time), diffable per cell and restorable
  per row.
- **Publishing saves an iteration** automatically; the published version points at it.
- Agents get MCP tools: `save_iteration`, `list_iterations`, `read_iteration`, `diff_iteration`, `restore_iteration`.
- Branches/drafts with merge, tags and character-level blame are **not** in the first build (§10 explains why).

## 1. Naming

| Word | Already means in Hiki | Verdict |
|---|---|---|
| **Iteration** | nothing | ★ **Use it.** The user's word; it says "a deliberate step of the work", not "a backup". |
| Version | publish versions (`v2.3`, `/v/<label>`) | No: two kinds of "version" on one page would be confusing. |
| Snapshot | sync snapshots, publish "frozen snapshot", `/api/v1/snapshot` | No: technical, and taken. Used only in this doc for the stored data. |
| Checkpoint | nothing | Possible, but sounds automatic. |
| Commit | git | No: jargon for most users. "Save iteration" is the verb instead of "commit". |

UI strings: **Save iteration…**, **Iterations** (the panel), **Restore**, **Compare with now**, **Copy to new page**.
The message field is called **Message** ("What changed?").

## 2. What an iteration captures

### 2.1 Scope

| Scope | In the first build | Why |
|---|---|---|
| **This page** | ★ yes | What the user asked for. Cheap, simple to diff and restore. |
| This page and its subpages | later (I5), as an option in the Save dialog | Useful for documents split into subpages; costs a tree diff and a multi-page restore. Dedupe keeps it cheap. |
| A whole database (the page and every row page's body) | later (I5), the same option, worded "…and its rows" | Rows are pages; see §8.5. |
| The whole workspace | never | That is a backup (deploy.md §7), with restore by an Admin. |

### 2.2 Contents of a page snapshot

| Part | Captured as | Notes |
|---|---|---|
| Title, icon, layout (`Page.layout`: document or canvas) | values | |
| Types of the page and its **property values** | raw value + display text + the property's name and kind at that time | Display text makes an old iteration readable after a property is renamed or deleted. Computed values (formulas, rollups) are stored as results (§8.3). |
| **Blocks**: id, position, kind, Markdown text | one object per block, hashed | Text is materialized (`Block.text`), never `textState`. Ids are kept so diff and restore can match blocks. |
| Canvas fields of blocks (`At`, `Size`, `Z`, frames, connectors) | inside the block object | canvas.md C1 fields, as values. |
| **Database blocks**: their config (views, query, sorts, columns, board options) | it is the block's text | Free. Saved views (D11) are workspace objects: their config at that time is copied in, for display only (§8.1). |
| **Database rows** (other pages) | a frozen table per database block (§8.2) | Values only; row bodies only with the "…and its rows" scope (§8.5). |
| **Images and files** | file ids | `iteration_files` says which iterations name them: such a file doesn't count as unused (files.md §5). Deleting a file deletes it in saved versions too. Bytes are not copied: the workspace's file blobs already are content-addressed. |
| **Embeds** | the block text (source page + first/last block) | **Not** the embedded content: an old iteration shows the embed's *current* content with the label "Live, not part of this iteration" (or "You can't see this" as today). Freezing it would leak content of a page the reader may not see (embeds.md §1 "no title snapshot"). |
| Links and mentions | the block text | Resolved at view time, like the live page. |
| **Subpages** | their ids and titles at that time (a list, not their content) | So the diff can say "Subpage *Setup* added". Content only with the subtree scope. |
| Comments | **no** | Comments live on the current page; their anchors are char ids, which snapshots don't keep (§11). |
| Trash state | no | An iteration of a page in the trash is still viewable by people who can see the trash. |

## 3. Creating one

- **Manual, with a message** (≤ 500 characters, one line; **required**, decided by the user 2026-12-11, §17 Q3):
  Save stays disabled until a message (not only spaces) is typed. Automatic iterations get a generated message (below).
- The Save dialog shows **what changed since the last iteration** (counts, "Review changes" opens the diff) so saving
  is a small review moment, like publishing.
- **Automatic iterations** (kind shown as a small label in the list):
  - **Before restoring** (always): the current state is saved before a restore is applied, so nothing is ever lost
    even after the undo stack is gone. Message: "Before restoring “*restored iteration's message*”".
  - **Published** (always): publishing (or publishing an update) saves an iteration with the version label as message
    and the publish note as body (§12).
  - **Before an agent's bulk edit** (`update_page` replacing or deleting more than 10 blocks, §17 Q6). Message:
    "Before *agent name*'s edit".
  - **Periodic** ("when an editing session ends", "daily if changed"): **not** by default; maybe a per-page switch
    later (§17 Q5). Without it the list stays meaningful: people's milestones, not noise.
- Nothing is saved when nothing changed since the last iteration: the dialog says "No changes since *message*" and
  Save turns into "Save anyway" (useful as a named marker, e.g. before handing over).

## 4. The Iterations list

- **Its own top-bar button** (revised 2026-12-11, the user): a 40 dp icon button **`history`** in the page's top bar,
  between **Share** and the comments button (desktop and medium: sync · Share · Iterations · Comments · ⋮). It
  **toggles** the panel: selected state (`secondaryContainer`, `aria-pressed`) while the panel is open; a second press
  closes it. Tooltip "Iterations (Ctrl+Alt+H)". Icon alternatives in the mockup: `manage_history`, `commit`; ★
  `history` (the standard "version history" glyph in Docs/Notion/Figma; `commit` is jargon and reads as a dot on a
  line at 24 dp; `manage_history` has a cog that suggests settings). The ⋮ menu (Save iteration…, Iterations), the
  command palette ("Page: Save iteration", "Page: Iterations") and Ctrl+Alt+H stay as further ways in. Phones: §5a.
- Opens as a **side panel** (the comments panel's 360 dp standard side sheet; full screen on phones).
- The first row is **Now**: "5 changes since *Draft for review*" (or "No changes since the last iteration"). The row
  itself is **not clickable** (clicking it used to open a comparison whose way out was unclear). It has two buttons
  on a second line, right-aligned: **Compare** (text button, `compare` icon; opens *latest iteration → now*; disabled
  when nothing changed) and **Save** (tonal, `commit` icon; opens the Save dialog). Its end padding is 12 dp, so the
  Save button's edge lines up with the ⋮ buttons of the rows below.
- Then iterations, newest first, grouped by day (Today, Yesterday, Dec 9, …). A row: message (Body Large), then
  "Jan · 14:02 · 4 changes" (Body Medium, `onSurfaceVariant`, not italic), plus a label for automatic kinds
  (`Published v2.3`, `Before restoring`, `Agent`). The whole row is clickable: it opens the iteration read-only.
  A row's ⋮ menu (the app's Row menu spec): Compare with now · Compare with previous · Restore… · Copy to new page ·
  Edit message · Keep (automatic kinds only) · Delete.
- **Compare two**: select one row, then "Compare with…" on another; or in the read-only view pick "Compare with" from
  the banner's menu.
- Footer: "12 iterations · 84 KB" and, offline, the sync line (§7.5).

## 5. Viewing an old iteration

- The page area shows the snapshot **read-only**, rendered by the same editor in read-only mode (export.md and
  publish.md §5 already need that mode). A **banner** at the top of the column: "*Draft for review* · Jan · Dec 9,
  16:20 · read-only" (or "· changes from then to now"), actions **Show changes / Hide changes** (toggles the diff in
  place), **Restore…** (tonal).
- **Always an obvious way out** (every old-iteration view and every comparison, however it was opened: a list row,
  Compare on the Now row, Compare with now/previous, a `?iteration=` link):
  - desktop and medium: the banner **starts with a back arrow** (`arrow_back`, 40 dp, tooltip "Back to the page
    (Esc)") ★; alternatives in the mockup: a close X at the end, or a "Back to page" text button;
  - **Esc** (after menus and dialogs have taken their Esc);
  - the **browser's Back** (web), the **Android back gesture**, the **iPad swipe**: opening the view pushes a navigation
    entry (`NavigationHistory`), so Back leaves it instead of leaving the page;
  - phone: the top bar itself turns into "← *Draft for review*" (or "← Changes · *Draft for review*"), see §5a.
  Leaving returns to where you were: the live page, with the Iterations panel still open if it was (on phones: the
  full-screen list, if the view was opened from it).
- The top-bar Iterations button keeps working while viewing (it shows/hides the panel next to the old iteration).
- Title, properties (frozen values, read-only rows), blocks, database blocks (the frozen table, "As of Dec 9, 16:20",
  like a published page), canvas (read-only, pan and zoom work).
- Comments, presence and remote carets are hidden. The sidebar and top bar stay; the URL gains `?iteration=<id>` so a
  link to an old iteration can be shared with people who can see the page.
- Copying text out works. Select a block → its menu has **Restore this block** and **Copy to the page**.

## 5a. Phones (and narrow windows < 600 dp)

The user, 2026-12-11: "keep phones in mind for the implementation". Every screen of the mockup was checked at
400 dp (Device → Phone). What differs from desktop:

| Part | Phone |
|---|---|
| **Top bar** | ☰ · title · **Iterations (`history`)** · Share (`person_add`) · ⋮ ★. Three action icons is M3's limit for a small top app bar, and the title keeps ≥ 160 dp at 360 dp width (ellipsized). Alternative (mockup): Iterations only in ⋮, if a fourth action ever needs the space; then it is the first item of the ⋮ menu's second group. Comments stay where they are today on phones. |
| **Iterations list** | full screen (not a side sheet), with "←  Iterations"; the Now row wraps its text, Compare and Save stay on their own line (no squeezing). Back gesture closes the list. |
| **Old iteration / changes** | full screen over the page; the **top bar becomes "← *message*"** (or "← Changes · *message*"); the ← and the back gesture return to the list if it was opened from there, else to the page. The banner keeps the details and Show changes / Restore…, without its own close. With the "tinted top bar" alternative, Show changes and Restore become icons in that bar. |
| **Diff** | inline only (no side by side). The per-block restore icon sits at the block's end, always visible (no hover on touch). Property changes wrap "Draft → In review" onto two lines when needed. |
| **Database changes** | the frozen table scrolls horizontally inside its block (as database blocks do on phones); Restore values / Restore row are in a last column, reached by scrolling, and also in a long-press menu on the row. Removed rows keep their reason ("In the trash") under the title. |
| **Menus** | the row ⋮ menu opens as the app's menu (anchored, flips above when there is no room), not a bottom sheet, like the other row menus on phones. |
| **Dialogs** | Save and Restore are basic dialogs (280–560 dp); the message field gets the keyboard at once and Enter saves. |
| **Snackbar** | above the content, never covering the Now row's buttons for more than its timeout. |
| **Offline** | the same rows and states as desktop (§7.5). |

## 6. Diff

Computed by a pure core function `IterationDiff.diff(old: Snapshot, new: Snapshot)`; "now" is a snapshot the client
builds from its local state the same way (core `SnapshotCapture`, the server's capture minus redaction). The same code
runs on the server for MCP.

- **Blocks are matched by id** (they keep ids for life; split and merge move characters between ids, rtc-r5.md §5, so a
  split shows as "changed" + "added"). Unmatched blocks: added / removed. Matched: **text changed** (word-level diff
  inside, with the Markdown shown rendered: insertions `ok` highlight, deletions struck in `error`), **moved** (a
  position change beyond what other inserts explain: a "Moved" label), **kind changed** ("Paragraph → Heading 2").
- **Properties:** a list of rows "Status: Draft → In review", "Due: — → Dec 20", types added/removed. Computed values
  marked ƒ and "follows other values".
- **Databases:** §8.4.
- **Canvas:** items added/removed/text changed as above, plus "Moved", "Resized", "Restyled" labels; the read-only
  canvas can tint changed items (later).
- **Layouts:** inline (one column, changes marked in place, unchanged runs collapsed to "12 unchanged blocks") ★, or
  side by side on wide windows (alternative). Phone: inline only.
- A summary line on top: "4 blocks changed · 1 added · 2 removed · 2 properties · 3 rows".
- `PublishReview.diff` (line diff of `BundlePage`s) is too coarse to reuse as is (no ids, no words), but its
  `lineDiff` (LCS) moves to core `text/WordDiff` and serves both.

## 7. Sync, offline, the op log and RTC

### 7.1 Marker in the op stream versus stored snapshot

| Approach | Verdict |
|---|---|
| **Marker only** (an iteration = "server sequence S"; states rebuilt by replaying the log) | **Impossible here.** The server prunes `block.textDelta` after 7 days and everything else after 90 days (rtc-r5.md §4); clients hold only their own operations (A22); epoch resets replace CRDT states. Old states can't be rebuilt. |
| **Stored snapshot** | ★ **Yes.** Durable, independent of the log, epochs and OPS versions. |
| Both | The snapshot records `at_sequence` (the server sequence it reflects), which A22's page history can later use to show "activity between two iterations" from `page_activity` and the log while they still reach back. |

### 7.2 How an iteration is created (the operation)

New change kind **`page.saveIteration(pageId, iterationId, message, scope)`** (OPS 27):

- The client generates `iterationId` (like other ids) and enqueues the operation **after its own pending edits** of
  the page, so the snapshot includes everything the author typed.
- The **server** applies it like any operation: in the commit transaction it captures the page from its confirmed
  state (`IterationCapture`, server), writes the objects and the `iterations` row, and emits the row to the feed. So
  the snapshot is exactly "the page after every operation ordered before this one": consistent, with no locking of
  the page and no extra round trip.
- **Footprint:** Edit on the page (as for any edit). **Relayable:** no (nothing to relay live; the row reaches others
  through the feed within the usual latency). **Undo:** none (saving isn't undone; Delete in the list is).
- **Idempotent** by operation id, like every operation; a resend after a dropped answer creates nothing twice.
- **Rejected** (no longer Edit; the page was purged): goes to `rejected_operations` with the reason, and the list shows
  the pending row as "Couldn't save: *reason*" with Dismiss.

The alternative, a plain REST call (`POST …/iterations`), is simpler but online only and needs its own "flush my
outbox first" step to include the author's last keystrokes; the operation gets both from the existing machinery
(§17 Q8).

### 7.3 Concurrent edits while one is saved

- Other people's edits **confirmed before** the operation are in it; later ones aren't. Live RTC typing commits in
  100 ms batches, so "a keystroke someone typed at the same moment" may land on either side; the read-only view says
  "Includes changes up to 14:02:31" so this is visible, and the diff "Compare with now" shows the rest.
- No lock, no "everyone stop typing". This is the same answer Google Docs' named versions give.
- An iteration saved **offline** is captured when it reaches the server: it includes the author's own edits (ordered
  before it) and also everyone else's edits that reached the server first. The pending row says so: "Saves when
  you're online. It will include changes others make until then." (Building the snapshot on the device instead would
  capture exactly what the author saw, but a device's view can be redacted (property access, hidden rows) and its
  computed values local; snapshots must be the server's truth. §17 Q8.)

### 7.4 What syncs to devices

- **Metadata rows** (`pageIteration` row kind, page scope): id, page, message, kind, author, time, counts
  (`changed`, `added`, `removed`), size, `keep`, `restoredFrom`. Small; delivered by the row feed (A18) to everyone
  who can view the page, so the list works offline.
- **Snapshot contents** are **fetched on demand** (`GET …/iterations/{id}`, gzip, redacted for the reader, §13) and
  cached on the device: the newest 3 iterations of each page you opened in the last 30 days, plus anything you viewed,
  LRU up to 50 MB (Settings → Storage shows it). Diff "with now" needs only that one snapshot plus local state.
- The **object store** is never synced as such; the client keeps decoded snapshots, not objects.

### 7.5 Offline states (in the mockup)

| State | List | Actions |
|---|---|---|
| Online | normal | all |
| Offline, iteration cached | normal row | View, Compare, Copy to new page work; Restore works (it's ordinary operations, queued) |
| Offline, not cached | row dimmed, "Not available offline" | none (row still opens a message: "Connect to view this iteration") |
| Saved offline, waiting | top row with `schedule` icon, "Waiting to sync", the message | Edit message, Cancel (removes it from the outbox) |
| Server too old (OPS < 27) | the ⋮ items show disabled: "Needs a newer server" | none |

### 7.6 RTC, epochs, comments

- **Epoch reset** (rtc-r5.md §3): irrelevant to snapshots (text only). Restore writes text with `block.editText`, which
  the server applies as a diff through the author's `~diff` replica on whatever epoch the block is in, so unchanged
  characters keep their ids and concurrent typing by others survives (rtc.md §2.4).
- **Block moves** (split/merge, rtc-r5.md §5): diff by id shows them as change + add; restore of such a page writes the
  old texts back into the old ids (reviving deleted blocks with `block.restore`, which keeps their ids) and deletes
  blocks the old state didn't have.
- **Comments**: restored text keeps char ids where it didn't change, so anchors there stay; changed spans go through
  the server healing pass (comments.md §4.3: quote match, else a block thread with "The commented text changed");
  restored blocks re-attach their orphaned threads (comments.md §4.4).

### 7.7 Older clients

- `pageIteration` rows are sent only to feeds of OPS ≥ 27 clients (the canvas fields' gating); older apps don't see
  iterations at all and need nothing new. Their edits are captured normally, since capture is server-side.
- An old app's edits restored over by a newer app's restore are just ordinary operations to it.
- `FEED_COMPATIBLE_SINCE` stays 21: no existing row changes shape.

## 8. Databases

### 8.1 Iterating a database page: views and setup

- A database block's configuration (name, views, query with sources/conditions/sort/group, columns and widths, board
  options, row mode, height) **is the block's text** (`database.set` rewrites it), so it is captured, diffed and
  restored like any block. The diff shows it as a list, not as JSON: "View *Board*: grouped by Status → by Owner",
  "Column *Due* added", "Filter changed: `.where(status != done)` → `.where(true)`".
- **Saved views** (D11) are workspace objects referenced by id. The snapshot copies their config at that time
  (display only, so the old iteration renders as it looked). Restore does **not** change a saved view (it's shared by
  other pages); the restore dialog lists "Saved view *Open tasks* changed since, not restored" with a link.

### 8.2 Its rows: frozen values

Rows are pages (children, or instances of a type anywhere). For each database block, capture runs the block's query
once with the server's engine (the MCP `query_database` engine) **as the author** and stores a **frozen row table**:

- every row of the block's query **before view filters** (so every view can be shown), capped at **2,000 rows per
  block and 10,000 per iteration**; beyond: the first 2,000 by the first view's sort and "Rows not captured: 12,431
  rows" (the setup is still captured);
- per row: page id, title, icon, types, and the values of every property any of the block's views shows: **raw value
  + display text**; for relations the related titles; for files the file ids;
- **formula and rollup results at that time** (§8.3); per-view group and footer results are recomputed from the frozen
  table when displayed (pure core over frozen rows, the publish closed-world trick).

Row bodies (the row pages' blocks) are not captured in the "This page" scope.

### 8.3 Formulas and rollups at that time

Computed values (property formulas, rollups, `this` references, inline formulas in the page) are stored as their
**results**, marked computed. An old iteration never re-evaluates them: the world they depended on is gone. The diff
shows them with ƒ, and restore skips them ("computed, follows other values"). A formula definition change is a
type/schema change (workspace-level), not part of a page iteration.

### 8.4 Diffing rows

A table of **changed rows only** ★ (alternative: the whole table with marks): rows added (by page id), removed, and
changed cells as `old` struck → `new`; computed cells marked ƒ; a header line "3 rows changed · 1 added · 1 removed
· setup: 2 changes". Removed rows say why when known: "In the trash", "No longer matches the query", "Deleted
forever". Clicking a row opens the row page.

### 8.5 Restoring rows, and a whole database

- **Restore of a database page** restores the block (setup) always. Row values only on request: the restore dialog
  has "Also restore values of 3 changed rows" (off by default: rows are pages others may be editing, and the change
  reaches every place they appear).
- **Per row** (in the diff): **Restore values** (`value.set` of stored, non-computed values the restorer may edit,
  one undo step); **Restore row** for a removed row: from the trash with `page.restore`, else (deleted forever) a new
  page with the title and values ("Body not in this iteration"); a row that no longer matches the query gets its
  values back, which usually makes it match again.
- **A whole database** (setup + every row page's content) is the scope "This page and its rows" (later, I5): one
  object tree per row page, deduped, same caps. Restore then works per row page like a subtree restore.

## 9. Restore

- **Whole page:** Restore… → a confirm dialog ("The page goes back to Dec 9, 16:20. The current state is saved first
  as *Before restoring …*. Undo works.") → the client builds the operations with core
  `IterationRestore.plan(snapshot, state)`: `page.rename`, `block.editText` per changed block, `block.restore` /
  `block.create` / `block.delete`, `block.move`, `value.set`, `database.set`, `canvas.set`; **one undo group** labelled
  "Restore iteration" (the first labelled undo step: "undo labels later, with page history"). It's preceded by the
  automatic "Before restoring" iteration (operation `page.saveIteration`, kind `beforeRestore`, same outbox batch).
  Snackbar: "Restored *Draft for review*" · **Undo**.
- **Never rewrites history:** restoring adds operations and an iteration row; older iterations stay; the list marks
  the result "Restored from *Draft for review*" on the next save.
- **One block:** from the diff or the read-only view: **Restore this block** (the block's old text and kind, at its old
  position if it was removed), one undo step; snackbar with Undo.
- **Copy to new page:** creates a sibling page "*Title* (*message*)" with the snapshot's blocks (new ids), title and
  own values; files referenced as is; database rows not copied (the database block is, its query shows today's rows).
- **Preconditions:** none beyond Edit. Others typing at the same time keep their characters (diff writes); a block
  someone deleted meanwhile is revived (that's what restore means).

## 10. Git-like extras: worth it?

| Extra | Verdict | Reasoning |
|---|---|---|
| **Compare any two** | ★ yes (I2) | Free with `IterationDiff`. |
| **Tags** | no | The message is the name. "Keep" on automatic iterations covers "don't expire this". Published ones already carry their label. |
| **Blame** ("who wrote this") | block-level later (I5) | "Last changed in *iteration* by Jan" per block, computed by diffing consecutive iterations. Character-level blame from the log is impossible after 7 days (typing pruned) and the CRDT keeps replicas, not people. |
| **Drafts / branches** (edit a copy, merge back) | not now; maybe later | Needs a 3-way merge (base = the iteration the draft started from; block ids match; text by diff3; conflicts per block: mine / theirs / both) and a UI for conflicts. RTC already lets people edit together, and "Copy to new page" + Restore this block covers most "try something" cases. Revisit if people ask. |
| **Merge conflicts with RTC** | n/a | Restore is ordinary operations, merged by the CRDT and last-writer rules; there is nothing to resolve. |
| **Revert one iteration's changes** (git revert) | later | Apply the inverse of diff(previous, X) onto now as a 3-way merge per block; same machinery as drafts. |
| **Squash, rebase, delete history** | no | History is never rewritten (Delete only removes one iteration's row, objects are ref-counted). |

## 11. Comments on old iterations

Not supported. An old iteration shows no comments; the current page's threads stay where they are (resolved threads
in the panel's Resolved filter). Snapshots keep no char ids, so threads can't be placed on old text, and a second
comment space per iteration would be confusing. An iteration's **message** is its discussion point; a comment "see
iteration X" can link to `?iteration=<id>`.

## 12. Publishing

- **Publishing saves an iteration** (kind `published`, message = the version label, body = the note), and
  `published_versions` gains `iteration_id` (for page scopes; for subtree and workspace sites, the root page's).
  The Publish tab's "Changes since the last version" can then use `IterationDiff` instead of `PublishReview.changes`
  for single pages (later).
- **Publish an iteration** (an old one) is **later**: the gatherer (`ExportPageBuilder`, app-side) would have to read a
  snapshot instead of live state, including the closed world for computed values. It fits once the gatherer moves to
  core (publish.md §2.1 "Later").
- A rollback of a published site doesn't touch the page or its iterations.

## 13. Permissions

| Action | Who |
|---|---|
| See the list, view, compare, copy to new page | **View** on the page *now*. Snapshot contents are redacted per reader at read time: property values without property access (A16) and frozen rows whose page the reader can't view now are left out (rows) or shown as "Hidden" (relations), exactly as the live page would. |
| Save an iteration | **Edit** on the page (guests with Edit too). |
| Restore (page, block, rows) | **Edit** on the page; row values need Edit on each row page and property access Edit, else those rows are skipped with a count ("2 rows skipped: you can't edit them"). |
| Edit message | the author, or Full access |
| Delete an iteration | the author, or Full access (Published ones only by deleting the published version first) |
| Keep / unkeep automatic ones | Edit |

**Agents (MCP)** act with their owner's access, capped at Edit (agents-design-decisions):

| Tool | Does | Notes |
|---|---|---|
| `list_iterations(page)` | id, message, kind, author, time, counts | |
| `read_iteration(page, iteration)` | the snapshot as the `read_page` Markdown format | redacted as for the owner |
| `diff_iteration(page, from, to = "now")` | a compact text diff (blocks with ids, properties, rows) | |
| `save_iteration(page, message)` | saves one, author "Claude (agent) · Jan's agent" | agents are encouraged (server instructions) to save one before large rewrites |
| `restore_iteration(page, iteration, block?)` | restores the page or one block; always saves "Before restoring" first | the server runs `IterationRestore.plan` and applies the operations as the agent |

## 14. Storage, retention, backups, export

- **Format:** objects are canonical JSON, gzip, keyed by SHA-256: one object per **block** (text, kind, canvas fields),
  one per **row table chunk** (256 rows), one **manifest** per iteration (page fields, property values, block refs with
  positions, subpage list, database refs). An unchanged block costs one hash in the manifest.
- **Cost estimate:** a 200-block page ≈ 40 KB raw, ≈ 10 KB gzip the first time; each later iteration with 5 changed
  blocks ≈ 1–2 KB. A 2,000-row database block ≈ 200 KB gzip once, then per changed chunk.
- **Quota:** an iteration counts by the bytes it doesn't share (like published versions); Settings → Storage lists
  "Iterations" per workspace.
- **Retention:** manual and published iterations are **kept until deleted**. Automatic ones (Before restoring, Agent)
  **90 days** unless **Keep** is on. Limit **1,000 iterations per page** (the Save dialog then asks to delete old ones).
- **Purge** (A21): purging a page deletes its iterations (and their file references); purging a row page removes it
  from frozen row tables (rewritten, like published versions are, publish.md §9.3).
- **Move across workspaces:** iterations move with the page (objects copied; file ids remapped by the move's existing
  file copy); the list gets "Moved from *workspace*".
- **Backups:** everything lives in the workspace database, so workspace and server backups include it with no new
  code; a one-workspace restore restores its iterations too.
- **Export:** "Export…" in the read-only view exports that iteration (MD/HTML/PDF) through the existing pipeline,
  building `ExportPage` from the snapshot (I5).

## 15. Data model, operations, API, versions

Placeholders: the next free numbers at merge time (other worktrees reserve numbers too). Written here as **OPS 27**,
**workspace schema 27**, **client schema 21**; accounts.db unchanged (15) except `published_versions.iteration_id`
(accounts.db 16, I4).

**Workspace database (server, schema 27):**

```
iterations(id TEXT PK, page_id, kind TEXT  -- manual | published | beforeRestore | agent
           message TEXT, body TEXT NULL, author_id, author_kind, created_at, at_sequence INTEGER,
           scope TEXT, manifest_hash TEXT, byte_size, unique_bytes, changed, added, removed,
           keep INTEGER, restored_from TEXT NULL, deleted_at NULL, row_version)
           INDEX (page_id, created_at)
iteration_objects(hash TEXT PK, bytes BLOB, size, ref_count)
iteration_files(iteration_id, file_id, PRIMARY KEY (iteration_id, file_id))   -- FileCollector reads it
```

**Core (`io.hiki.core.iterations`, new):** `Snapshot` model and codec (format 1, strict decode like `TextCodec`),
`SnapshotCapture` (state → snapshot, pure), `IterationDiff`, `IterationRestore.plan`, `WordDiff` (moved from
`PublishReview`), `FrozenRows` (group/footer over frozen rows).

**Operations (OPS 27):** `page.saveIteration(pageId, iterationId, message, scope, kind)`,
`iteration.edit(iterationId, message)`, `iteration.delete(iterationId)`, `iteration.keep(iterationId, keep)`.
Restore adds no kind: it is a group of existing kinds with a group label. Row kind `pageIteration` in the page's scope
(`FeedVisibility`), not sent to OPS < 27 feeds.

**HTTP API:** `GET /api/v1/w/{id}/pages/{pageId}/iterations` (list, also for MCP and the first open before the feed
caught up), `GET …/iterations/{itId}` (snapshot, redacted, ETag = manifest hash), `GET …/iterations/{a}/diff?to={b|now}`
(server diff, for MCP and thin clients), `POST …/iterations/{itId}/restore` (MCP; the app restores with operations).

**Client (schema 21):** `page_iterations` (the rows) and `iteration_cache(iteration_id PK, manifest_hash, bytes,
fetched_at, last_used)`.

**Compatibility:** an older app never sees iterations; an older server answers the new routes 404 and the app shows
"Needs a newer server" (`ServerFeatures`). Snapshot `format` lets later builds add fields; readers ignore unknown ones.

## 16. Build plan

| Phase | What | Checks |
|---|---|---|
| **I1** core + server | snapshot model/codec, capture, `IterationDiff`, `IterationRestore.plan`; tables, `page.saveIteration` and friends, feed rows, routes, file refs, quota, retention job; MCP `list/read/diff/save/restore_iteration` | core unit tests (capture ↔ restore round trip: restore(snapshot) then capture == snapshot, for random pages from `RandomChanges`), server sync tests, convergence simulation bucket "save + restore under live typing" (200 seeds per step) |
| **I2** app | ⋮ items, palette, shortcut; Save dialog; Iterations panel; read-only view with banner; inline diff; restore page/block with Undo; copy to new page; offline states and cache | jvmTest of the classes touched; screenshot tests separately |
| **I3** databases + canvas | frozen row tables, row diff, row restore, setup diff as a list; canvas diff labels | |
| **I4** publish | publish saves an iteration; `published_versions.iteration_id`; "Before restoring"/Agent retention, Keep | |
| **I5** extras | subtree and "…and its rows" scopes; side-by-side diff; block blame; export an iteration | |
| later, if wanted | drafts with merge back; revert one iteration; periodic auto-iterations; publish an old iteration | |

## 17. Decisions for the user

1. **Name:** "Iterations" in the UI, "Save iteration" as the verb. ★ Yes: your word, and "Version" is taken by publishing.
2. **Scope:** ★ **this page only** first; "and its subpages" / "and its rows" as a Save-dialog option in I5; never the
   whole workspace (that's backups). Page-only keeps diff and restore simple and covers the request.
3. **Message:** **required**, like git (the user, 2026-12-11; the ★ recommendation was "optional"): Save is disabled
   until a message is typed; automatic iterations (Before restoring, Published, Agent) get a generated message.
4. **Where:** ★ a **top-bar icon button** that toggles the Iterations panel (decided by the user 2026-12-11), plus the
   page ⋮ menu (**Save iteration…**, **Iterations**), the palette and **Ctrl+Alt+S** / **Ctrl+Alt+H**; the panel as a
   **side panel** like comments. Ctrl+S was considered: muscle memory would open the dialog all the time.
5. **Automatic iterations:** ★ only **Before restoring** and **Published**; no periodic ones (noise). A per-page
   "save automatically" switch can come later if missed.
6. **Agents:** ★ `restore_iteration` always saves "Before restoring"; also save an **Agent** iteration automatically
   before an agent's `update_page` that replaces or deletes more than 10 blocks. Cheap safety for unattended edits.
7. **Stored snapshot, not log marker:** ★ yes (forced: the log is pruned after 7/90 days and devices don't hold
   others' operations).
8. **Creation is an operation, captured by the server** (`page.saveIteration`, queued offline, includes the author's
   pending edits): ★ yes. Alternatives: an online-only REST call; or the device builds the snapshot (exact "what I
   saw", but redacted views and local computed values would make snapshots differ per author).
9. **Databases:** ★ rows frozen **as values** (titles, stored and computed values, before view filters, 2,000 rows per
   block); restore restores the setup always and row values **only when ticked**; saved views never restored. Full
   row bodies only with the later "…and its rows" scope.
10. **Embeds:** ★ stored as the reference; old iterations show the embed's **live** content, labelled. Freezing it would
   copy content of another page past its access rules.
11. **Restore:** ★ confirm dialog, then one undo step + snackbar with Undo, after an automatic "Before restoring"
    iteration; never rewrites history. Alternative: restore at once with Undo only (no dialog).
12. **Comments on old iterations:** ★ none. Anchors are char ids that snapshots don't keep; a link to `?iteration=` in a
    normal comment covers discussion.
13. **Git extras:** ★ compare-any-two yes (I2), block-level blame later (I5); **no** tags, **no** branches/drafts and merge
    for now (big, and RTC + Copy to new page + Restore this block cover most cases).
14. **Publishing:** ★ publishing saves an iteration and the version points to it; "publish an old iteration" later,
    once the gatherer is in core.
15. **Retention and quota:** ★ manual and published kept until deleted; automatic ones 90 days unless Kept; counted by
    unique bytes against the workspace quota; purge deletes them; they move with the page across workspaces.
16. **Permissions:** ★ View to see (redacted per reader now), Edit to save and restore, author or Full access to delete.
17. **Diff layout:** ★ inline with collapsed unchanged runs; side by side later for wide windows. Database diff shows
    ★ changed rows only.
18. **Top-bar icon:** ★ `history` (the familiar "version history" glyph). Alternatives: `manage_history` (its cog
    suggests settings), `commit` (git jargon, hard to read at 24 dp).
19. **Phone top bar:** ★ the Iterations button stays in the top bar (☰ · title · Iterations · Share · ⋮: three actions,
    M3's limit). Alternative: only in ⋮ on phones, to keep room for a later action.
20. **Way out of an old iteration or comparison (desktop):** ★ a back arrow at the start of the banner, plus Esc and
    the browser's/OS back. Alternatives: a close X at the end, or a "Back to page" text button. Phones always use the
    top bar's back arrow and the back gesture.
