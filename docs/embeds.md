# Embed blocks: design

> Status: **decided 2026-12-03** (the user answered every question, §11); design + mockup, no app code yet. Roadmap item "Embed blocks" (Discussion). Builds on Select
> Blocks (docs/select-blocks.md). Mockup: `mockups/embeds.html`. The Canvas feature reuses the model (§2.4).

The user's words: *"a new `/embed` command allows embedding block(s) into this page. The way it works is you get a
search as soon as you press enter that searches through pages, and then you can use Select Blocks to select the blocks
you want to embed. Here, you don't get the choice to skip a block, only do ranges. When there is a block added in
between, it appears in the embed as well."*

## 0. Summary (as decided)

- An **embed block** is a block whose text is a fenced config, exactly like a database block (databases.md D1.1):
  ```` ```hiki-embed ```` + canonical JSON naming a **source** = (source page, a **range** of it). Nothing else is
  stored; old clients show the fence as a code block and keep it.
- A **range is a stretch of the source page, not a list of blocks**: an inclusive start bound and an exclusive end
  bound, both stored as `(position, blockId)` of the source page's block order. Every block whose order key falls
  between them is in the embed, so **blocks added between appear**, blocks moved into the stretch appear, blocks moved
  out leave, and deleting the first or last block doesn't break anything (§2.2). **Decided: every block inserted
  inside the range appears in the embed** (the user's condition); a block inserted right before the first stays out.
- **Access: an embed never grants anything.** Each viewer sees the embedded blocks only if they can view the source
  page; otherwise a neutral placeholder "You can't see this content" (no title, no count). This needs **no change to the
  row feed or FeedVisibility**: a signed-in device already holds a full replica of every page it may see (accounts.md
  A18), so the embed resolves locally from rows the device has anyway, like a database block shows only the rows its
  viewer can see. The only server-side addition is a footprint need: **creating or changing an embed needs View on the
  source** (so nobody can probe hidden pages by id). §4 explains why the alternative ("seeing the page means seeing what
  it embeds") is rejected for v1.
- **Editing in place** where the viewer can edit the source (the operations are ordinary block operations on the source
  page, authorized as today); read-only with "Open source" otherwise (§5).
- Embeds look like a **card** (decided; §3.1). **Same workspace only** in v1 (§6.4). Cycles are cut, nesting is capped at 3 (§6.6).
- Effort ≈ **16–22 days** in 5 phases (§9), Select Blocks included; a read-only first release ≈ 10–13 days.

## 1. The flow

### 1.1 `/embed`
1. Slash menu, group *Insert*: **Embed blocks** (icon `stacks`, trailing text `/embed`,
   aliases `embed`, `transclude`, `synced`). Enter.
2. **Page search** opens at once (the `[[` picker's search, editor.md §10, as a dialog on desktop and a full-screen
   search on the phone; recent pages first). The block that held `/embed` is replaced by a pending placeholder
   "Choosing blocks…" (local only, not written).
3. Picking a page opens it in the **range picker**: a large dialog on desktop (Alternatives: a side sheet), full screen on
   the phone, showing the source page read-only in **select mode, Range purpose** (select-blocks.md §6). Top: "Embed from
   *Release notes*" with a back arrow (to the search) and a **Whole page** switch. Bottom: the floating toolbar
   "Blocks 3–6 · 4 blocks · [Cancel] [Embed]".
4. Click one block = a one-block range; click another = the range runs between them (every block between is checked and
   disabled: no skipping); Shift+↑/↓ adjust the end. A container (callout, quote) selects whole.
5. **Embed** writes one `block.create` with the `hiki-embed` text in place of the `/embed` block. One undo step. The
   embed appears with a brief `primary` highlight.

### 1.2 Embed elsewhere (from the source)
Select mode → **Embed elsewhere…** → page picker → the embed is **appended** to the chosen page; snackbar "Embedded in
*Weekly sync*" with **Open**. Or **Copy as embed** (⋯) → paste anywhere (§3.4).

### 1.3 Paste
Copying in select mode (or a cross-block text selection) puts Markdown plus a Hiki clipboard flavour
`{workspaceId, pageId, range}` on the clipboard. **Decided:** the paste happens at once **as text** (a copy), and an
**inline menu** opens right below the pasted blocks, start-aligned with them: label "Paste as", items **Text**
(`content_paste`, "A copy. Edits stay here.", selected, Enter) and **Embed** (`stacks`, "Stays in sync with
*Release notes*"). Choosing Embed replaces the pasted copies with one embed of the copied range (one undo step together
with the paste; snackbar "Pasted as embed" with Undo). Esc, typing, or a click elsewhere closes the menu and keeps the
text. The menu appears only when the clipboard carries the Hiki flavour of a contiguous range of a page in the same
workspace that the person can view; otherwise the paste is plain text with no menu. Mockup: Screen "Paste".

## 2. The model

### 2.1 Text format
````
```hiki-embed
{"v":1,"src":{"page":"0193…","from":{"pos":"a3","block":"0193…"},"until":{"pos":"a7","block":"0193…"}}}
```
````
- `from` inclusive, `until` exclusive; `until` absent = to the end of the page; both absent = the **whole page**
  (Alternatives: a whole-page embed is just a link-card; recommended: real content, as Notion's synced page).
- Canonical JSON (`EmbedConfigCodec`, like `DatabaseConfigCodec`): sorted keys, defaults omitted, so equal configs are
  equal text and no-op writes write nothing.
- **No title snapshot** is stored (unlike link labels, links.md §1.3): a viewer who can't see the source must not learn
  its title from the embedding page's text. Export and MCP read the title from the source when allowed.
- `BlockSyntax` yields `BlockKind.Embed`; the editor treats the block as atomic (no caret in the fence, Backspace
  before it selects it, no merge, no Turn into), exactly like a database block.
- **No OPS bump**: operations don't change, only a block's text (links.md §1.3 did the same).

### 2.2 Resolving a range (pure, core `EmbedResolver`)
Blocks are ordered by `blockOrder = (position, id)` (Model.kt). The range is every **live** block `b` of the source
page with `from ≤ key(b) < until`, where a bound is the stored `(pos, block)` pair, **not** the block's current
position. Consequences, case by case:

| Change on the source page | In the embed |
|---|---|
| A block inserted between the first and the last | Appears (its key is between) |
| Enter at the end of the last block / text after it (`block.split` creates a block after it, before `until`) | Appears: typing on at the end of the section stays in it |
| A block inserted right before the first block | Doesn't appear (key < `from`) |
| The first block deleted | The range starts at the next block; the bound still holds (it is a key, not a row) |
| The first block **moved** elsewhere on the page | It leaves the embed (its new key is outside); the range stays where it was |
| A block moved into the stretch from elsewhere | Appears |
| The `until` block deleted or moved | Nothing changes: the bound is the stored key |
| Everything in the range deleted | Empty state "The embedded blocks were deleted" + **Edit range** / **Remove** |
| A block moved to another page (`block.move`) | Leaves |
| Concurrent inserts with equal positions | Ordered by id, as everywhere (`blockOrder`) |

Why keys and not ids: ids break when an endpoint is deleted (tombstones are compacted after 30 days, operations.md),
moved, or merged away (`block.merge` trashes the merged block); and a `block.split` of the last block would otherwise
push the tail out of the range. A stored key is stable for ever and every replica resolves the same blocks. The block
ids are kept in the bounds only to label "Edit range" (it re-opens with those blocks checked when they still exist).

**Containers** (callouts.md §2, prefix model): the picker snaps a range to whole containers at the top level; the
renderer shows embedded blocks with their prefixes, so a body block keeps its quote bar. A range that a later edit
leaves starting mid-container shows those blocks inside a quote without the header (acceptable, like a copy).

### 2.3 Live updates
The embed is a view over the local replica: the editor's page model observes the source page's blocks (the same store
flows the source page's editor uses), so a feed row or a live delta for a source block updates the embed immediately.
For **live** (RTC) deltas the embedding page's socket also **subscribes to each source page** it shows (rtc.md §4: live
updates are per (workspace, page) subscription; the server's gate checks View on that page as for any subscription).
Without the subscription the embed still updates, via the feed nudge (≈ 200 ms–2 s).

### 2.4 General enough for Canvas
```kotlin
// core io.hiki.core.embeds
sealed interface EmbedSource {
    val pageId: PageId
    data class BlockRange(override val pageId: PageId, val range: BlockRange) : EmbedSource   // this item
    data class WholePage(override val pageId: PageId) : EmbedSource
    data class CanvasItem(override val pageId: PageId, val itemId: String) : EmbedSource     // Canvas, later
}
data class RangeBound(val position: FractionalIndex, val blockId: BlockId)
data class BlockRange(val from: RangeBound?, val until: RangeBound?)    // null = page start / page end
```
The **host** is separate from the source: v1 hosts an embed in a block (`hiki-embed` fence); Canvas hosts the same
`EmbedSource` in a canvas item ("adds its own container/card on the canvas"), and a canvas text item can itself be a
`CanvasItem` source for other pages. `BlockRange` is also the anchor of block-range comments (select-blocks.md §4) and
the Range purpose of select mode, so all three share one resolver.

## 3. In the page

### 3.1 Chrome (decided 2026-12-03: **B · Card**)
- **A · Left rule (not chosen):** a 2 dp `outline-variant` rule left of the embedded blocks in the text column's
  gutter, and a label row above them: `stacks` icon + "From **Release notes**" (labelMedium, `on-surface-variant`,
  the title in `primary` as a link). On hover the rule turns `primary` and the label row shows the actions. The content
  reads as part of the page, which is the point of embedding text.
- **B · Card (chosen, on pages and on Canvas):** a tonal card one surface level **above** the page pane, so it reads as
  raised in both themes without a border: light `surface-container` on the white pane, dark `surface-container-high`
  on the `surface-container-low` pane; 16 dp corners, 6/16/10 dp padding, the label row as the card's header. A callout
  inside the card steps up once more (`surface-container-highest`). Placeholders (no access, deleted…) sit inside the
  same card without their own background.
- **C · Invisible until hover:** no chrome at rest, rule + label on hover/focus. Cleanest, but readers can't tell what
  they may not edit here.

### 3.2 Actions (hover on desktop, the embed's ⋮ menu everywhere, long press on touch)
- **Open source** (`open_in_new`): opens the source page scrolled to the range, which flashes.
- **Edit range** (`select_all`): the range picker on the source with the current range checked. Needs Edit on the
  embedding page and View on the source.
- **Unembed ▸** **Convert to copy** (the embedded blocks become ordinary blocks of this page, new ids, same text; one
  undo step; the source is untouched) · **Remove embed** (danger; the source is untouched).
- **Copy link to source blocks**.
- The embed block's own ⋮ (editor.md §14) drags/moves/deletes the whole embed as one block.

### 3.3 States
| State | Shown |
|---|---|
| Normal | The blocks, rendered as on the source |
| Source updated live | The changed text animates in like any remote edit; remote carets of people on the source show inside the embed |
| Block inserted in the range | Appears in place (brief `primary` tint, 1 s) |
| Loading (OnDemand replica, the source not yet fetched) | Skeleton lines, 3 rows |
| **No access** | A one-line placeholder in `surface-container` with `lock`: "You can't see this content" · secondary text "It's embedded from a page that isn't shared with you." **No title, no block count, no link.** No "Ask for access" button: it would need the source's owner, which the viewer must not learn |
| Source in the trash | "The source page is in the trash" + **Open in trash** (who can see the trash) / **Convert to copy** is not offered (the blocks are in the trash, restorable) / **Remove embed** |
| Source deleted for ever (purged) | "The embedded content was deleted" + **Remove embed** |
| Source moved to another workspace | "Moved to another workspace" + **Open** (through `moved_out` forwarding, move-across-workspaces.md §3.3, only for people who can see the target) + **Remove embed** |
| Range empty | "The embedded blocks were deleted" + Edit range / Remove |
| Cycle | "This embed shows itself" (§6.6) |
| Too deep / too big | "Open *Release notes* to see more" (§6.7) |

The **source page** shows where its blocks are embedded: a thin `tertiary` bracket in the gutter beside an embedded
stretch; hovering it says "Embedded in 2 pages" with the list (pages the viewer can see; "and 1 page you can't see"
is **not** shown: counts leak too). Editing there needs no confirmation; the bracket is the warning. Since 2026-12-04
the bracket is a **marker only** (hover: colour + tooltip, no click); the list is in each block's ⋮ and right-click
menus as "Embedded in N pages ›" (§13).

## 4. Access and sync: the hard part

### 4.1 What already holds
- **Row scopes are per page** (accounts.md A15): a block row belongs to its page's scope. `FeedVisibility.levels` maps
  page scopes to levels, and a device gets exactly the rows of the pages it may view.
- **Signed-in devices hold a full replica** of what they may see (A18 "Full" mode, offline first). So for any embed, the
  source blocks are **already on the device iff the viewer may view the source page**. The embed resolves from them.
- **OnDemand replicas** (anonymous link sessions, A18): wanted = skeleton + pages in `want`. The client adds the source
  page id to `want` when it renders an embed; the server sends its rows only if the link's principal may view it (the
  CVR applies `FeedVisibility` as always). A link to page A therefore never reveals B's blocks unless B is shared with
  the link too.

### 4.2 Option A (recommended): the source's access decides, per viewer
- **No feed change, no new scope kind, no leak by construction:** the embed is rendered from rows the viewer already
  receives under today's rules. A viewer without View on the source simply doesn't have the rows.
- **Footprint:** `block.create`/`editText`/`textDelta` of an embed block add `Need.Page(source, View)` through
  `blockTextReferences` (Footprint.kt `referenceNeeds`), as database configs add schema needs. Without it, a guest could
  write `hiki-embed` with a guessed id and use the server's answer (refused vs accepted) as an oracle; with it, hidden
  and missing look the same (A23). The `RowAudit` needs nothing new (the write is a block row on the embedding page).
- **What can leak, and why not:** the embed text holds the source page id and two positions. Page ids are random
  UUIDv7 and already appear in link text (`hiki:page/<id>`); no title is stored (§2.1). The placeholder shows neither
  title nor count.
- **The cost is a product one:** someone who can see the embedding page but not the source sees a placeholder. The
  embed's label row tells editors who can't be served: when the embedding page is shared more widely than the source
  (computable from `AccessPolicy` for each subject of the page's share list, client side, by people with Full on the
  source), a hint shows on the label: "3 people who can see this page can't see the embedded blocks · **Share
  source…**" (opens the source's share dialog). Notion's synced blocks behave the same way.

### 4.3 Option B (rejected for v1): seeing the page means seeing what it embeds
The embedding page's viewers would receive the embedded blocks even without access to the source. Why not:
1. **Privilege escalation:** anyone with Edit on page A could expose any block they can merely *view* in B to A's
   audience. Sharing needs Full (A14 `canShare`); an embed would bypass it. Restricting creation to Full on the source
   reduces, but doesn't remove, the surprise for B's owners.
2. **A new row scope per range:** the feed sends rows by page scope (bitset over page ordinals, A37). A range scope is
   dynamic (blocks move in and out with every insert/move), so each block write on B would have to re-evaluate which
   ranges contain it and emit `row_departures` per viewer; the CVR becomes per block. Comments, text states, edits
   (who may edit a block shown under A's rights?) all need block-level authorization the model doesn't have (A19/A20
   footprints are per page).
3. Revocation semantics get murky (removing the embed revokes; restoring it via undo re-grants).

If it is wanted later, the cleanest form is an explicit **share of the range** made from the source's share dialog
(Full on the source), not an implicit grant by embedding.

### 4.4 Live editing and authorization
Edits inside an embed are ordinary operations on **source** blocks (`block.textDelta`, `block.split`, …) whose
footprints already require Edit on the source page; the client pre-checks with `AccessPolicy.canEdit(source)` and
renders read-only otherwise. A split/new block inside an embed lands between the bounds, so it stays inside (§2.2).
Undo: the workspace session's undo stack (operations.md §5) covers both pages; Ctrl+Z on the embedding page undoes the
last step, wherever it was.

## 5. Edit in place vs read-only (Alternatives)
- **A · Edit in place where allowed (recommended):** a click puts the caret into the embedded block; arrows, Enter and
  Backspace work as in the source, but **never across the embed's edge** (Backspace at the start of the first embedded
  block doesn't merge into the host block above; ↑ from it leaves the embed as a caret move). Remote carets show.
  Formatting bar, comments, slash menu as usual. (`/embed` inside an embed: offered since 2026-12-04, cycles refused;
  see §12.) The label row shows "Editing *Release notes*" while the caret is inside.
- **B · Read-only, "Open source" to edit:** simpler (no foreign blocks in the editor, no edge rules), safer for
  accidental edits; costs a page switch for every typo. The editor work drops by ~4 days (§9 E3).
- **C · Read-only by default, ✎ "Edit here" toggles:** a middle way; one more mode to explain.

The editor already renders a page as a list of blocks with per-block fields; A means the list gets **segments** with a
page id each (host blocks, embedded blocks), and every operation the field emits targets the segment's page. That is
the main editor change.

## 6. Everything else

### 6.1 Comments on embedded blocks
Threads belong to the **source** page (comments are rows in the page's scope, comments.md §7) and are anchored to source
blocks (TextAnchor by Fugue ids, §4.1). Inside the embed they show exactly as on the source (highlights, margin
markers), and the comments panel of the embedding page lists them in a group **"In embedded blocks · Release notes"**.
Creating one needs Comment on the source (the composer explains "You can't comment on Release notes" otherwise). Threads
on the embed block itself (a block thread on the host) are allowed and live on the host page.

### 6.2 Search and "Embedded in"
- Content search (`PageSearch`) indexes the embed block's config as nothing (as database JSON is skipped); the embedded
  text is found on the **source** page only, so results don't duplicate.
- **Embedded in**: computed per replica from embed configs (like backlinks would be, move-across-workspaces.md, not
  built): a map source page → embedding blocks, rebuilt from the block store. Shown as the gutter bracket on the source
  (§3.3) and in the page's info ("Embedded in 2 pages"). Only embedding pages the viewer can see are listed.
- Graph/backlinks (when built) count an embed as a link to the source.

### 6.3 Export (export.md) and Publish (publish.md)
- **Export** resolves embeds with the exporter's access and **inlines** the blocks as ordinary Markdown/HTML/PDF content
  (HTML: inside `<div class="hiki-embed" data-source-title="…">`; Markdown: plain blocks, no marker; an option "Mark
  embedded content" adds a `> From [Release notes](…)` line, off by default). Blocks the exporter can't see: omitted,
  and the export summary says "1 embed skipped (no access)". Nested embeds inline to the depth limit.
- **Publish** inlines at generation time **only if the source page is in the published set** (it is then public anyway);
  otherwise the embed becomes the line "Not published" in the same style as links to unpublished pages (publish.md §7),
  and "Before you publish" lists it ("1 embed from an unpublished page"). Published versions are frozen: a later
  source edit appears at the next publish.
- **Decided: a dialog before publishing** when the publish contains embeds of pages outside the published set. M3 basic
  dialog, icon `public`, headline "Some embedded pages aren't published", supporting text "*Weekly sync* embeds blocks
  from 2 pages that aren't part of this publish. On the site, those embeds show "Not published"." Then the list of
  those pages (title, path, `open_in_new`: each row opens the page in the app; pages the publisher can't see are
  counted, not named: "and 1 page you can't open"). Actions: **Look at them first** (text button: cancels the publish
  and keeps the Publish tab as it was) and **Publish anyway** (filled: publishes; those embeds become the "Not
  published" line). Shown on every publish that has such embeds (no "don't ask again" in v1). Mockup: Screen
  "Publish".

### 6.4 Across workspaces
**Recommend: not in v1.** A device's replica is per workspace; an embed of another workspace's page would need a second
replica's rows in this page's renderer, a second socket subscription, and an access check across workspace files, and
the source's workspace may not even be on this device (OnDemand, removed). The picker searches the current workspace
only; a paste of an embed from another workspace offers only "Paste as copy".
A page **moved** to another workspace (move-across-workspaces.md, ids stay) leaves its embeds pointing across: they
show the "Moved to another workspace" state with **Open**; the move preview lists "2 embeds will stop showing content"
for both directions. No automatic copy: copying the content into the target workspace could expose it to people who
couldn't see it (the mover may only View the source).
Later (v2), with the same rule as §4.2 (the viewer's own access in the other workspace, resolved from their replica of
it when present), cross-workspace embeds are possible without a server change beyond the footprint.

### 6.5 MCP
- `read_page` writes an embed as a marked region with the source's content as Markdown, resolved with the agent's
  access (capped at its owner's, accounts.md "MCP"):
  `<!-- embed block:<embedId> from page "Release notes" (<pageId>) -->` … blocks … `<!-- /embed -->`; with
  `include_block_ids`, the inner blocks carry **their source ids** (so `update_page` on the *source* can edit them).
  Not visible: `<!-- embed: content not visible -->` (no title).
- `update_page` on the embedding page can move or delete the embed block (it is one block whose text is the fence) but
  never the inner blocks; writing a `hiki-embed` fence through `append_to_page` creates an embed (the footprint checks
  View on the source). A dedicated `embed_blocks(page_id, source_page_id, from_block_id, to_block_id)` tool is
  **proposed** for phase E5.

### 6.6 Cycles and nesting
- Resolution keeps a stack of `(pageId, range)`; an embed whose source range contains an embed already on the stack
  renders the cycle state "This embed shows itself". A embeds B embeds A is allowed to exist (each page alone is fine);
  only the inner repetition is cut.
- **Depth cap 3** (an embed inside an embed inside an embed); deeper shows "Open *X* to see more".
- The picker refuses a range that contains the embedding page's own embed block ("This would embed itself").

### 6.7 Limits
- At most **500 blocks** rendered per embed (more: the first 500 and "Open *X* to see 120 more blocks").
- At most **50 embeds** per page resolved eagerly; further embeds resolve when scrolled into view.
- `want` additions on OnDemand replicas count against the LRU of 200 pages (A18).
- Embed config text ≤ 1,000 characters (it is two bounds and an id).

### 6.8 Other details
- **Duplicating a page / templates** (`page.copyBlocks`): embed blocks copy as embeds (same source).
- **Trash of the embedding page**: just a block; nothing happens to the source.
- **Convert to copy** writes `block.create` per resolved block + `block.delete` of the embed block, one compound.
- **Database blocks inside a range** render live (their config is source block text); their saved views resolve as on
  the source.
- **Offline**: works (full replica). An offline-created embed of a page the server then refuses (access changed) is
  refused at sync and kept as the user's own text, as any refused edit (A18).

## 7. Operations and versions
- No new operation kinds. `BlockKind.Embed` + `EmbedConfigCodec` + `EmbedResolver` in core; footprint reference need
  (`blockTextReferences` learns `hiki-embed`), **server must ship first** (the footprint is the server's check); the
  app enables `/embed` only against a server that reports the capability (`/health` `features: ["embeds"]`).
- No client migration (blocks are text). No workspace schema change.

## 8. Tests (when built)
- Core: `EmbedResolverTest` — every row of §2.2, concurrent inserts at the bounds, keys after compaction, cycles,
  depth, containers; codec round trip and canonical form; footprint needs View (hidden = missing); convergence
  simulation generates embed blocks and edits inside ranges (200 seeds per step).
- Server: a guest without View on B can't create an embed of B (refused as notFound); `read_page` hides content.
- App: range picker (no skipping), placeholder states, edit in place edge rules (Backspace/Enter/arrows at the edges),
  comments group. jvmTest only for the touched classes; screenshots separately.

## 9. Effort and phases

| Phase | What | Days |
|---|---|---|
| S | Select Blocks (select-blocks.md): mode, keys, toolbar, actions, Range purpose | 4–5 |
| E1 | Core: model, codec, `BlockKind.Embed`, resolver, footprint, cycles/limits, Markdown; server capability | 2–3 |
| E2 | UI read-only: `/embed` → search → range picker, rendering with chrome, states, actions (Open, Edit range, Convert, Remove), source bracket, Embed elsewhere, paste as embed | 4–5 |
| E3 | Edit in place: segmented editor, edge rules, RTC subscription per source page, carets, comments inside | 4–6 (riskiest) |
| E4 | Export, publish, MCP read/write, "Embedded in", comments panel group | 2–3 |
| (later) | Block-range comments (shared `BlockRange`) | 2–3 |

Total ≈ **16–22 days**; read-only first (S + E1 + E2 ≈ 10–13 days) is a useful release on its own, E3 can soak
separately.

## 10. Open questions (as asked; answered in §11)

1. **Access model:** the source's access per viewer (A) or "seeing the page shows its embeds" (B)? **Recommend A**
   (§4.2): no feed change, no escalation; the "can't see" hint + Share source covers the gap.
2. **Range semantics:** stretch by stored keys (inclusive start, exclusive end, so typing on after the last block stays
   in) — or ids of first/last block? **Recommend keys** (§2.2).
3. **A block inserted right before the first block** stays out (recommended), or should the start boundary also
   "grow"? Keeping it out makes "add something above the embedded section" possible on the source.
4. **Edit in place** (A), read-only (B) or toggle (C)? **Recommend A** where allowed; if time is short, ship B first
   (E2) and A after (E3).
5. **Chrome:** left rule (A), card (B) or hover-only (C)? **Recommend A** for pages; Canvas uses B.
6. **Whole-page embeds** (both bounds open, new blocks at the top included)? **Recommend yes**, as the picker's "Whole
   page" switch.
7. **Cross-workspace embeds?** **Recommend not in v1** (§6.4), possible later under the same access rule.
8. **Publish an embed of an unpublished page:** "Not published" line (recommended) or inline anyway? Inline would publish
   content its owner didn't publish.
9. **Export marks embedded content?** **Recommend off by default** (an option).
10. **Show "Embedded in" on the source** as a gutter bracket (recommended) or only in page info?
11. **Paste as embed** menu on paste of copied blocks (recommended) or only through `/embed` and Embed elsewhere?
12. **Limits** 500 blocks / 50 eager embeds / depth 3: **recommend** as stated.
13. **Embeds in the slash menu** under *Insert* as "Embed blocks" (`/embed`, recommended) — or "Synced blocks"
    (Notion's name)? "Embed" matches the roadmap and later web embeds can be "Embed link".

## 11. Decided (the user, 2026-12-03)

| # | Question | Decision |
|---|---|---|
| 1 | Access model | **A**: the source's access per viewer (§4.2). No feed change; footprint needs View on the source |
| 2 | Range semantics | **Stretch of the page** by stored keys (§2.2). Condition, confirmed: **every block inserted inside the range appears in the embed** (between any two embedded blocks, and after the last one before the end bound, e.g. Enter at the end of the last block) |
| 3 | Block inserted right before the first | **Stays out** |
| 4 | Editing | **In place** where the viewer can edit the source (§5 A); read-only with Open source otherwise |
| 5 | Chrome | **Card**, on pages too (§3.1 B), one surface level above the pane so it reads raised in dark mode |
| 6 | Whole-page embeds | **Yes** (the picker's Whole page switch) |
| 7 | Cross-workspace | **Not in v1** |
| 8 | Publish with embeds of unpublished pages | **A dialog** listing those pages (each opens), **Look at them first** or **Publish anyway**; the embeds then show "Not published" (§6.3) |
| 9 | Export marker | **Off** by default (an option) |
| 10 | "Embedded in" | **Bracket in the margin** of the source page, list on hover (§3.3) |
| 11 | Paste of copied blocks | **Inline menu after pasting**: **Text** (a copy, default) or **Embed** (§1.3) |
| 12 | Limits | 500 blocks per embed, 50 embeds resolved eagerly, depth 3: **OK** |
| 13 | Name | **Embed** / `/embed` ("Embed blocks" in the slash menu) |

## 12. Editing tools and comments inside an embed (built 2026-12-04)

The user approved two follow-ups to edit in place (§5 A) as "needed before this can be a full feature": the full editing
tools inside an embed, and comments on embedded blocks. What was built, and the decisions the sections above didn't
cover (proposed; for review):

**Tools.** While the caret is in an embed, the host page draws its tools for the embed's source editor at the embedded
blocks (`EmbedEditView.geometry`): the slash menu, the `[[` page picker, the tag and date menus (`/remind`, `/date`, a
clicked date chip), the link picker (Ctrl/⌘+K) and link popover, inline formula popovers, the formatting bar (floating
or docked) and the `@` menu. Every operation is the source page's (its editor, its undo history, its footprint).
- **Blocks an edit creates stay inside.** Not only Enter: any block an edit creates right after an embedded block (a
  slash command's new block such as `/divider`, a paste of several blocks, a nested `/embed`) is clamped before the end
  bound (`keptInEmbed` in `applyCompound`).
- **`/embed` inside an embed is offered** (this replaces §5 A's "not offered"), through the host page's embeds; the range
  picker refuses, besides its own block, a range of the host page holding the embed the caret is in ("This would embed
  itself", §6.6). Any other stretch of any page may be embedded there, nesting up to the depth cap.
- **`/image` and `/database` aren't offered** inside an embed: such blocks show there as a one-line pointer to the source
  (v1), so inserting them would leave the user nothing to edit. Typing their Markdown still works.
- **Selections across the embed's blocks**: Shift+arrows, Shift+click, a mouse drag and Ctrl/⌘+A (second press) select
  across the embed's blocks and stop at its edge (never into the host's blocks or the source's others). Copy, cut,
  delete and typing over it work through the embed's own stand-in field. A selection across the edge isn't possible.
- The source's editor gets the page list for `[[`, the recent pages, Hiki's range clipboard and its page properties (so
  `#tags` typed in an embedded block are the source page's tags).

**Comments** (§6.1, built):
- The host page holds the source's comments while an embed shows it (`PageComments.acquireEmbedded`, one per source,
  shared by its embeds) and registers each embed's shown blocks (`embedViews`). Threads on **those** blocks show in the
  host's comment layer: tints, cards in the margin lane (merged with the page's own cards in the order of their lines),
  count badges and their popover; threads on the source's other blocks stay on the source page.
- The panel lists them under **"In embedded blocks · *Title*"** (one group per source, after the page's own and "Not on
  the page"), in Open and Resolved; the Open / Resolved counts include them.
- One open thread or draft at a time across the page and its embedded sources.
- The comment shortcut and the formatting bar's Comment start a thread of the source page on the selected text (one
  block) or the caret's block; replies, resolve, reactions, edit, delete, mute and the `@` menu are the source's, with the
  viewer's rights **on the source** (Can comment). Without them the bar shows no Comment and the shortcut posts "You can't
  comment on *Title*". The server already checks Comment on the thread's page and refuses a block of another page
  (`EmbedCommentsAccessTest`).
- **Who may comment but not edit the source** puts a read-only caret in its blocks (to select text and comment); the label
  stays "From *Title*". (Before, such readers had a read-only card with no caret.)
- Viewers who can't see the source see the placeholder and nothing of its threads (no group, no cards).
- Not built: phone pills under embedded blocks (`CommentsLane.Pills`); the panel's group covers phones. Comments on a
  nested embed's blocks show on its own source page only. One's own caret is not broadcast inside an embed (later).

## 13. Review round 1 (the user, 2026-12-04; built on branch `embeds-review1`)

- **Page search** is no longer a dialog: a menu at the caret (`PagePickerMenu`), built like the slash / `[[` menus
  (HikiMenu groups): a segment with the label ("Embed blocks from") and the autofocused search field, then the pages as
  completion rows (page icon, title, path as supporting text, the menu's selected highlight). ↑/↓ move, Enter picks, Esc
  or a click outside closes. Nothing typed: the recently opened pages under "Recent" (else every page, `[[` order).
  Ranking is the `[[` picker's (`PagePicker.rank`); the page itself is offered last. The search's `#tag` / `type:`
  filters are not offered (the editor has no tag/type index; `#` is matched as text). Embed elsewhere… and Move to…
  use the same menu, above their toolbar button (Move to… above ⋯).
- **Range picker**: Enter embeds, as the Embed button (`BlockSelectState.onConfirm`); with nothing picked, Enter picks
  the block with the focus ring and embeds it; with no focus ring either, nothing happens. A hint above the toolbar
  "↑↓ to move · Space to select · Enter to embed" (bodySmall, onSurfaceVariant; not on touch-first devices). The page
  title is not shown (`PageEditor(showTitle = false)`); the dialog's header says "Embed from *Title*".
- **Card**: the header is its own segment (one container step higher, 16 dp outer / 4 dp inner corners, 2 dp gap, as a
  database's header row); the label takes the free width so Open source, Edit range and ⋯ sit at its end (before, a
  weighted spacer shared the room with the label and the actions ended up mid-row).
- **Edit range** failed while the caret was in the embed: the request was set on the host page's editor but only looked
  for on the source's editor (which holds the tools while the caret is in an embed). It now leaves the embed, and the
  host page's own request is always seen.
- **"Embedded in" bracket**: `secondaryContainer` at rest (the open page's / Share button's role); a 24 dp target per
  row (from 10 dp before the gutter, under the block handle where both are) with the M3 hover layer
  (`onSecondaryContainer` 8 % on `secondaryContainer`, the selection's 12 dp end corners) over the whole stretch and the
  line in `onSecondaryContainer`; a click opens a menu "**Embedded in**" listing the embedding pages (each opens it). The
  tooltip reads "**Embedded in** 2 pages". *Superseded 2026-12-04 (below): no click, no hover layer.*
- **Decided 2026-12-04: the bracket is a marker only; the block menus list the pages.** The line's target sat between
  the page margin's resize handle and the block's ⋮ handle and was very hard to click. Now:
  - The bracket takes **no clicks**: no menu, no hand cursor, no button role. Hovering its 24 dp band still changes the
    line to `onSecondaryContainer` across the stretch and shows the tooltip "**Embedded in** 2 pages". The band consumes
    nothing and shares pointer events with what lies under it (`sharePointerInputWithSiblings`), so the resize handle
    and the ⋮ handle work as without a bracket; the tooltip is shown from that hover (`enableUserInput = false`).
  - The ⋮ menu and the right-click menu of **every block inside an embedded stretch** (text blocks, databases, tables,
    images; the read-only menu too) have "**Embedded in N pages ›**" (embed icon; "Embedded in 1 page"), a group of its
    own after the navigation/comment items and before Delete. Its submenu lists the embedding pages (page icon, title);
    a click opens the page. N and the list count only pages the viewer can see (the bracket's data, `EmbedBracket`
    hosts from `loadEmbedBlocksOf`).
