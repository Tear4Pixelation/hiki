# Comments and @mentions

> **Status: APPROVED by the user 2026-11-27** (third round; decisions in §11). Approved reference (frozen):
> [Protiki/comments/comments.html](../../Protiki/comments/comments.html); the working mockup is
> [mockups/comments.html](../../mockups/comments.html). Round two, from the user's decisions: follow Notion's comment model closely
> ([Notion help: comments, mentions & reactions](https://www.notion.com/help/comments-mentions-and-reminders)),
> three levels (page, block, text), a comment icon beside the page title, and **Can view** = sees comments read only,
> **Can comment** = adds, replies, resolves (user, 2026-11-27: no separate "view without comments" level).
> Mockup: [mockups/comments.html](../../mockups/comments.html). Notifications contract with the Inbox:
> [notifications-api.md](notifications-api.md). Closes accounts.md gap **G2**. Builds on rtc.md (character ids),
> links.md (link syntax), ui-share.md (levels), ui-presence.md (avatars and colours).

## 1. The model in one paragraph

A **thread** belongs to one page and has a **level**: **page** (a discussion about the whole page, Notion's "page
discussion"), **block** (about one block), or **text** (about a range of characters inside one block). A thread holds
**comments** (Markdown, with @mentions), each with optional **reactions**. A thread is **open** or **resolved**.
Comments are **side data**: rows in the page's scope, never written into the page's Markdown. The page file, every
export and every Markdown copy stay exactly as they are.

## 2. Where the buttons are (as Notion)

| Way in | Level | Notes |
|---|---|---|
| Hover the **page title**: a 💬 (`add_comment`) icon button appears after the title; with page comments it stays visible with their count | page | Click: opens the page discussion (§3) with the composer focused if it is empty |
| Select text → **Comment** in the formatting bar | text | Commenters (no edit right) get a small bar: Comment, Copy |
| Block handle ⋮⋮ → **Comment** | block | Also in the right-click / long-press menu |
| **`/comment`** in the slash menu | block | The typed `/comment` goes (undo brings it back with the text); the composer opens on the block. Only for people who may comment, not inside an embed (that thread is the source page's, §6.1 route) |
| Hover a block → 💬 at its end (in the right margin) | block | The only block entry for people without a handle (commenters); shown only when the block has no thread yet |
| **Ctrl/⌘+Shift+M** | text with a selection, block at the caret, page in the title | Notion's shortcut. No conflict inside Hiki (the sidebar binds plain **M** only, `ExpandedSidebar.kt`). In browsers, Chrome binds Ctrl+Shift+M to its profile menu on Windows/Linux and a page can't override it; **Ctrl+Alt+M** (Google Docs) is bound as a second shortcut on every platform, and the menus show the one that works there |
| 💬 with the count of open threads in the top bar | — | Opens the comments panel: all threads, **Open / Resolved**, newest activity first (Notion) |
| Phone | all | Title icon, long-press menu "Comment", the docked bar's Comment for a selection; threads open in a bottom sheet |

A selection across several blocks can't be commented (Notion allows it through the bar; one block keeps anchors
simple, §4). The bar's Comment is disabled with the tooltip "Select text in one block to comment".

## 3. How threads are shown

- **Text and block threads (Notion default):** beside the text in the right margin when the window has room (the
  column moves left from centred just enough, from 1,120 dp of content width), the open thread elevated and aligned
  to its line. **"Inline comments"** in the page's ⋮ menu: **Beside the text** (default) or **Icons only** (a 💬 with a
  count per block in the margin; click opens the thread in a popover). **Each viewer's own choice** (user decision
  2026-11-27; Notion makes it a page setting): a local device preference `comments.inline = beside | icons`, as
  `ui.colorStyle` is stored, not page data. Narrow windows always use icons; phones use a pill under the block and a
  bottom sheet.
- **Commented text** gets a tertiary tint (16 %, the open thread 34 %); a block thread tints its block while open.
- **Page threads:** **below the title, above the first block** (Notion; user decision 2026-11-27), collapsed to the
  latest two threads with "Show N more". Pages without page comments show nothing there; the title's 💬 starts one.
  - **Look (UI nitpicks, 2026-12-01):** 8 dp under the chips (or the properties container), 20 dp above the first
    block. One container in the page properties' colour and shape (`surfaceContainer`, 24 dp corners, 8 dp padding)
    holds an M3 Expressive **segmented list** (the connected list of Settings/Share: 2 dp gaps, 16 dp outer and 4 dp
    inner corners, each segment `surfaceContainerHigh` like the properties' rows): "Show N more" (`expand_more`,
    `primary`) first while collapsed, then the thread cards, and **"Add comment"** (`add_comment`, a 56 dp connected
    row) as the **lowest item** for those who can comment; starting a comment puts the draft card in its place.
- **Resolved threads** leave the page and the margin; the panel's **Resolved** filter lists them with **Reopen**.
- **Deleted anchor:** a thread whose block is gone stays in the panel under "Not on the page" with the quoted text
  (§4.4); restoring the block brings it back.

The thread itself: 28 dp avatar (presence colour, one letter), name, relative time ("2 h ago"; the full time as
tooltip), Markdown body (bold, italic, code, links, @mentions), reactions (Notion's 🙂 → emoji, chips with counts),
a reply field ("Reply · @ to mention", Ctrl/⌘+Enter sends, Esc cancels). Hover actions: 🙂 add reaction, Resolve ✓
on the first comment, ⋮ with **Copy link**, **Mute replies** (the Inbox's thread mute, notifications-api.md §6), for
your own comments **Edit** and **Delete**, and for Full access on others' comments **Delete comment** / **Delete
thread** (first comment), enabled only on a **resolved** thread; on an open thread the item shows disabled with
"Resolve the thread first" (§5). Deleting your first comment while others replied leaves "Comment deleted" in its
place. Comment deletes offer Undo in the snackbar.

## 4. Anchoring (the hard part)

### 4.1 The anchor

```
TextAnchor(
  blockId,
  start: CharRef(id = "<replica>@<clock>", side = Before),   // the first commented character
  end:   CharRef(id = "<replica>@<clock>", side = After),    // the last commented character
  quote,           // the text at creation (raw Markdown of the range), at most 1,000 characters
  before, after,   // up to 32 characters of context on each side, for re-finding (§4.3)
)
```

The ids are the block's Fugue character ids (rtc.md §2.2), the same `CharRef` form as remote carets
(`SocketCharRef`, rtc.md §5). They are **stable**: a character keeps its id for its whole life, and a deleted
character stays as a tombstone with its id. A comment created on a plain block (no CRDT state yet) names the seed ids
`seed@v` (rtc.md §2.4), which every replica derives identically.

**Resolving** (pure, in core, `CommentAnchors.resolve(state, anchor)`; every replica computes the same result from the
same state):

1. Find `start` and `end` in the block's item order (tombstones included). If either id is unknown in this state (the
   comment arrived before the text it names, §4.2 "offline"), the thread shows as a **block** thread until it resolves.
2. The visible characters from `start` to `end` inclusive are the range. A deleted `start` moves to the next visible
   character, a deleted `end` to the previous one.
3. No visible character left: the range is **collapsed** at the position of the tombstones ("text deleted"). Then
   **quote healing**: if the visible text right after the collapse point (or overlapping it within the quote's length)
   equals `quote`, the range is that text. This is what makes undo and retyping work (§4.2).
4. Raw Markdown offsets map to what the editor shows through `EditorGeometry` (markers hidden while inactive); a range
   that ends inside hidden markup (a link's URL) is clamped to the shown text.

Typing exactly **at the edges never grows the range** (Fugue puts a character typed before the first character to its
left, outside `start`, and after the last one to the right of `end`), like Google Docs and Notion. Typing inside grows
it.

### 4.2 Hard cases, case by case

| Case | What happens to the ids | Result for the comment |
|---|---|---|
| **Typing inside the range** | new ids between `start` and `end` | range grows; quote unchanged (the panel shows the current text) |
| **Typing at either edge** | new ids outside | range unchanged |
| **Deleting part of the range** | those ids become tombstones | range shrinks to what is left (rule 2) |
| **Deleting the whole range** | all tombstones | collapsed: a small tertiary marker at the spot, the thread shows the quote struck through with "Text deleted"; it stays open on its block |
| **Bold / italic / link around the range** (Ctrl+B on the selection) | markers `**` inserted before `start` and after `end` | outside the range; the highlight covers the formatted text |
| **Undo of a delete** (selective text undo, rtc.md §4.4, `TextUndo`) | the text is re-typed with **new ids** right after its tombstone | quote healing (rule 3) re-attaches; for a partial delete the healed range is the quote match touching the old range |
| **Undo of my own typing inside the range** | those ids are deleted again | range shrinks back |
| **Enter inside or before the range (split)** | `BlockEditing.enter` deletes the tail from block A and creates block B with that text: **new ids** in B, tombstones in A (rtc.md §2.6, accepted limitation) | the splitting editor knows the offsets and writes `comment.reanchor` for every thread in the tail **in the same operation** (one undo step): text threads to the matching new ids in B. A range across the split point stays in A, shortened (B's part isn't commented). Block threads stay on A |
| **Backspace merge** (B into A, `mergeWithPrevious`) | B's text is inserted into A with new ids; B is deleted | the merging editor re-anchors in the same operation: B's text threads to the new ids in A; **B's block threads become text threads on the merged-in span** (they were about exactly that text) |
| **Split or merge by someone else, concurrently or offline** (my comment, their Enter) | as above, but their device didn't know my thread | the **server healing pass** (§4.3) re-finds the quote in the blocks the same commit created or edited and writes `comment.reanchor` |
| **Turn into** (heading, list, quote, code …) | the block keeps its id; only the Markdown prefix changes (`## `, `- `, fences), a diff that keeps the content's ids | nothing changes |
| **Drag / move a block, also to another page** (`block.move`) | same block id, same `text_state` | the thread follows. Its `page_id` changes **in the same commit** (the move footprint already needs Edit on both pages); the target page's viewers now see it |
| **Move a page across workspaces** (move-across-workspaces.md: same ids, `text_state` copied verbatim) | unchanged | threads move with the page (a new row kind for the move planner). Mentions of people outside the target workspace stay as links and show greyed "@Name" ("Not in this workspace") |
| **Cut and paste** | cut = `block.delete`; paste = new blocks with new ids | Hiki's clipboard carries the cut blocks' ids. A paste **of a cut** in the same workspace re-anchors their threads to the pasted blocks (same text, offsets map 1:1; one undo step). Copy and paste never copies comments. Pasting into another workspace leaves them orphaned (§4.4) |
| **Duplicate (Ctrl+D)** | new block, new ids | comments stay on the original only |
| **Web keyboard / IME: whole-block replace reported by the platform** (`replace(0, length, newText)`, rtc.md §4.3) | `MinimalFieldChanges` trims every reported change to what differs before it becomes ops | ids outside the real change survive, so anchors do too. The only visible effect: when the trim chooses between equal neighbours ("aa" → "aaa"), an edge may sit one identical character over |
| **Offline comment on offline text** | my text deltas and my `comment.create` sit in my outbox in order | the server applies the text first, then the comment, so the ids exist. If the text delta is refused (conflict copy), the comment's ids are unknown: it shows as a block thread with its quote (rule 1) |
| **My offline comment, their offline delete of that text** | both merge on sync | collapsed, "Text deleted", quote shown |
| **Writers that rewrite text without char ids**: MCP `update_page` (`replace_blocks` / `replace_all`: unchanged blocks kept by a longest common subsequence, gaps edited pairwise with `block.editText`, extra blocks created), `block.editText` from `formula.rewrite`, `database.set`, tables, old paths | the server turns `block.editText` into a delta by a **deterministic diff** (common prefix and suffix, Myers on the middle, `~diff` replica): characters outside the change keep their ids; new or unpaired blocks get new ids | unchanged text keeps its comments exactly. Then the **healing pass** (§4.3) checks every thread whose block the commit touched: a range whose current text no longer resembles its quote (Myers can keep a stray matching character) is re-found by quote and context; a thread whose block was deleted is looked for in the blocks the same commit created. Not found: text thread → block thread with "The commented text changed" and the quote; block gone → orphaned (§4.4) |
| **Import** (a Markdown file becomes a new page) | new page, new ids | no comments to keep |
| **Epoch reset** (rtc.md §7, R5, not built) | the server re-seeds a block: **every id changes** | the reset must remap anchors by offset in the same commit (`CommentAnchors.remapToSeed`); listed as a requirement for R5 |
| **Block deleted, then restored** (Undo, page history) | `block.restore` keeps the block id and its state | the thread is back on the page |
| **Block in a conflict copy** | the copy is a new block | threads stay on the original |

### 4.3 The server healing pass

After committing an operation that **deleted blocks, created blocks next to deleted ones, or wrote text through the
`~diff` replica**, the writer runs `CommentAnchors.heal(page, touchedBlocks)` in the same transaction. For each open
text thread on a touched block (or orphaned by this commit):

1. Resolve (§4.1). Healthy if the resolved text equals the quote, or their longest common subsequence is at least 60 %
   of the quote; then nothing happens.
2. Otherwise search the quote in the touched blocks (its own block first, then blocks the commit created, in document
   order); with several matches, the one whose `before`/`after` context matches best; ties: the first. Write
   `comment.reanchor` (author: system) to the match.
3. No match: a text thread becomes a block thread on its block (if the block lives) with the note "The commented text
   changed"; a thread whose block is gone stays orphaned.

It runs on the server only (the total orderer), so every replica receives the same result as ordinary rows. Clients
never guess. The editor's own split, merge and cut/paste re-anchor in their operation, so the pass rarely has work.

### 4.4 Orphaned threads

A thread whose block is deleted is kept (never deleted with the block), listed in the panel under **Not on the page**
with "Block deleted" and the quote (for a block thread: the block's last text, stored at deletion). Reply, resolve and
delete still work. Restoring the block re-attaches it. Purging the page from the trash deletes its comments.

## 5. Who can do what

| | Full access, Can edit | **Can comment** | **Can view** | Link guest (no account) | Agent (MCP) |
|---|---|---|---|---|---|
| See threads | ✓ | ✓ | ✓ read only | ✓ read only | ✓ (`read_comments`) |
| Add, reply, react | ✓ | ✓ | — | — | add and reply, capped at its owner's level |
| Resolve, reopen | ✓ | ✓ | — | — | **never** (user decision) |
| Edit, delete | own, always (open or resolved) | own, always | — | — | own |
| Delete others' comments and threads | **Full access only, and only once the thread is resolved** (resolve first, then delete) | — | — | — | — |
| Mention people in page text | ✓ (it is editing) | — | — | — | ✓ (it writes Markdown) |

- **Can comment** is the existing reserved level (`AccessLevel.Comment`, accounts.md; ui-share.md removes "Later").
  The reserved workspace role **Commenter** turns on with it.
- **Links:** anonymous link guests read only (no identity to edit or delete their own comment later; spam). Links
  may carry **Can comment** (built 2026-12-02: the link editor's Comments row); signed-in holders comment with it.
- The top bar says the level for those who can't edit: "Can comment", "Can view"; the reply field is absent for
  Can view, with "You can view, but not comment" in the panel.

## 6. @mentions

**Syntax** (links.md's form, a new `hiki:user/` target):

```
[@Anna Novak](hiki:user/0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f70)
```

- Valid CommonMark, so every other renderer shows "@Anna Novak" as a link. The editor shows the person's **current**
  display name in `primary` with a 12 % tint for yourself (as page links show the current title); a person no longer
  in the workspace shows the stored label greyed.
- **Same syntax in page text and in comment bodies.** Parsed by the inline parser next to `parsePageLink` (exactly
  `(hiki:user/` + UUID + `)`); `MarkdownExport` writes plain `@Anna Novak` to MD/HTML/PDF (no `hiki:` URL leaves the app).
- **Picker:** typing `@` in a block (after a space or at the start) or in a comment field opens the vibrant menu:
  people whose name or username starts with the query, 24 dp avatars. People **without View** on the page carry a
  **"No access"** chip (24 dp, 8 dp corners, outlined in the menu's content colour at 40 %) and sort **to the bottom**.
  Enter or Tab picks; Esc leaves a plain "@". Backspace right after a mention removes it whole.
- **Choosing someone without access** opens an M3 basic dialog (user decision 2026-11-27: remove, or share):
  - icon `person_add`, headline "Share this page with Tom?", body "Tom Berg can't see “Field trip to the Jura”, so the
    mention wouldn't reach them.";
  - a summary row (`surfaceContainerHighest`, 16 dp corners): the person's 32 dp avatar, name, and **"Can view · this
    page and its subpages"**, the lowest level that lets them see the mention (a grant on this page, inherited by
    subpages like every grant, A13); "They can then read the page and its comments. You can change the level later in
    Share.";
  - actions: **Remove mention** (TextButton, dismissive, start) and **Share and mention** (FilledTonalButton, confirm,
    end, default). Esc and a scrim click mean Remove mention (the typed `@query` goes).
  - **Without Full access** (sharing needs it, ui-share.md) the body says "Only people with Full access can share this
    page. Ask one of them, or remove the mention." and the only action is Remove mention.
  - Share and mention writes the share (`SetGrant(page, User(tom), View)`, ui-share.md) and the mention in one step;
    the Inbox receives a **PageShared** and a **MentionInPage** / **MentionInComment** item for that person.
- **Not mentionable (v1):** agents, groups, link holders. Pages and dates (`@page`, `@today`, reminders) stay with
  `[[`, the date property and later work.
- **mentionId** (for the Inbox): `<blockId>/<replica>@<clock>`, the char id of the link's `[`, stable while the
  mention lives. Comment mentions use the `commentId`.
- **Notifications:** contract in [notifications-api.md](notifications-api.md) (both agents signed). The comments
  side produces MentionInComment, CommentReply, CommentOnFollowedPage, ThreadResolved and MentionInPage candidates
  after each commit; the Inbox filters, stores and shows them.

### 6.1 Page links in comments (roadmap "Link Pages from Comments", 2026-12-21)

- **Syntax:** page text's, `[Title](hiki:page/<id>)` (custom text `"custom"` as in links.md §1.3), so links follow
  renames. Parsed line by line outside fences (`CommentLinks.pageLinksIn`, core).
- **Writing:** `[[` in a comment field opens the editor's `[[` page menu (`PagePicker.rank`, the same rows; the current
  page left out, no "Create page"); Enter/Tab/click writes a default link. A pasted Hiki page address (`hiki:page/<id>`,
  also a block's or thread's route, which links its page) becomes a link; pasted Markdown stays as it is. The field
  shows links as their titles; Backspace after one removes it whole.
- **Showing — access first:** the stored label is a snapshot only. A reader who can see the target sees its **current
  title** (a custom link its text) and opens it on click; one who can't sees **"No access"** (`onSurfaceVariant`, inert),
  never the snapshot or custom text. The app decides from the pages it has (the tree as the viewer sees it); the server
  for its readers:
  - **Inbox:** the stored excerpt (`CommentLinks.excerpt`) keeps no title of a default link (`[](hiki:page/<id>)`) and is
    never cut inside a link; `InboxService` fills in each reader's title when the Inbox is read (`[](…)` = no access).
    Page-text mention excerpts use the same rule.
  - **MCP:** `list_comments` / `include_comments` show current titles or `[no access](hiki:page/<id>)`;
    `add_comment` / `reply_comment` take `[Title](hiki:page/<id>)` and refresh default labels the agent can read.
- **Known gap:** the comment row itself still carries the writer's snapshot label to every reader of the page (as page
  text's snapshots do, links.md "Privacy note"); the UI and the server never show it to a reader without access.
- **Backlinks:** not counted (there is no "Linked from" yet; comments are side data, outside search and exports).

## 7. Data model (workspace database, page scope)

```sql
CREATE TABLE comment_threads(
  id TEXT PRIMARY KEY,            -- ThreadId, UUIDv7
  page_id TEXT NOT NULL,
  level TEXT NOT NULL,            -- page | block | text
  block_id TEXT,                  -- block, text
  anchor_json TEXT,               -- text: TextAnchor (§4.1)
  orphan_text TEXT,               -- the block's last text when it was deleted (block threads)
  created_by_json TEXT NOT NULL,  -- {user} | {agent, owner} | {link, name}
  created_at INTEGER NOT NULL,
  resolved_by_json TEXT, resolved_at INTEGER,
  deleted INTEGER NOT NULL DEFAULT 0);
CREATE TABLE comments(
  id TEXT PRIMARY KEY, thread_id TEXT NOT NULL, page_id TEXT NOT NULL,
  author_json TEXT NOT NULL, body TEXT NOT NULL,   -- Markdown, at most 10,000 characters
  created_at INTEGER NOT NULL, edited_at INTEGER, deleted INTEGER NOT NULL DEFAULT 0);
CREATE TABLE comment_reactions(
  comment_id TEXT NOT NULL, user_id TEXT NOT NULL, emoji TEXT NOT NULL, page_id TEXT NOT NULL,
  deleted INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(comment_id, user_id, emoji));
```

No page setting: "Inline comments" is a per-viewer device preference (§3).

## 8. Operations and sync

| Kind | Footprint | Notes |
|---|---|---|
| `comment.create(thread, firstComment)` | Comment on the page; anchor block on that page | creates both rows |
| `comment.reply(threadId, comment)` | Comment | append-only: concurrent replies never conflict |
| `comment.edit(commentId, body)` | Comment, and the author | last commit wins; edit after delete is ignored |
| `comment.delete(commentId)` | Comment and the author; or **Full access and the thread resolved** | the first comment of a thread without others' replies deletes the thread; a delete by Full access on an open thread is refused |
| `comment.deleteThread(threadId)` | Full access and the thread resolved (or the author of every comment in it) | removes the thread and its comments |
| `comment.resolve(threadId)` / `comment.reopen(threadId)` | Comment | last commit wins |
| `comment.react(commentId, emoji, on)` | Comment | set semantics per (comment, user, emoji) |
| `comment.reanchor(threadId, level, blockId?, anchor?)` | Edit on the page (editor) or system (healing pass) | written with split, merge, paste of a cut, and by §4.3 |

- **Page scope:** the rows replicate, sync, relay live (all kinds are relayable, single page, A29) and move with their
  page exactly like blocks. No new sync machinery. Access to a page's comments is access to the page (Can view and
  above), so the existing replica scoping applies unchanged.
- **OPS 22** (approved 2026-11-27): new change and row kinds. Whether `feedCompatibleSince` can stay 21 depends on
  older clients skipping unknown row kinds; check when building, otherwise the bump blocks older apps as usual
  (rtc.md §3).
- **Undo:** comment actions are not on the page's Ctrl+Z stack (Notion); each offers Undo in its snackbar (delete,
  resolve). Text edits that move anchors are on the stack as always; their `comment.reanchor` is part of the same step.
- **Search and exports:** comments are **not** in page search and **not** in any export (MD, HTML, PDF), and that is
  not planned (user decision 2026-11-27).

## 9. Agents (MCP)

- `read_page` gains `include_comments` (default false): open threads with level, quote, comments, authors.
- New tools: `list_comments(page_id, status)`, `add_comment(page_id, block_id?, quote?, body)` (a `quote` that occurs
  once in the block anchors a text thread; otherwise block or page level), `reply_comment(thread_id, body)`. Agents
  **never resolve or reopen** (user decision) and never delete others' comments. Mentioning someone without access
  through MCP is refused with a message (an agent can't share). Every write is capped at the owner's level (agents design decisions) and shows the
  agent as author ("Research agent, for Jan").
- An agent's mentions in page text or comments notify people like anyone else's (actor `Agent`).

## 10. Open questions

None from the user's review. Left for building: `feedCompatibleSince` (§8), and R5's epoch reset must remap anchors
(§4.2).

## 11. Decisions (user, 2026-11-27)

1. Copy Notion's comment model: page, block and text level; ⋮⋮ → Comment, hover 💬, Ctrl/⌘+Shift+M, ✓ resolve,
   ⋮ edit/delete, the top bar's 💬 panel with Open / Resolved, reactions. The UI defaults of round two are approved.
2. Page comments: the title's 💬 (on hover; always shown with its count when there are page comments); the page
   discussion sits **below the title**.
3. **Can view** sees comments read only; **Can comment** adds, replies, resolves. No separate "view without
   comments" level.
4. **Full access** may delete other people's comments and threads **only after resolving** them; authors can always
   delete their own.
5. "Inline comments: beside the text / icons only" is **each viewer's own choice**, not a page setting.
6. @ menu: people without access are marked **"No access"** and sorted last; choosing one opens the share-or-remove
   dialog (§6): **Share and mention** (Can view) or **Remove mention**.
7. **Ctrl+Alt+M** as the fallback for Ctrl+Shift+M is fine.
8. **Agents may not resolve** threads.
9. **No comments in search or exports**, not planned.
10. **OPS 22** is fine.

## 12. Built: backend, core and client data layer (2026-11-28)

**Core** (`io.hiki.core.comments`, rows in `io.hiki.core.model`):
- Rows `CommentThreadRow` (`commentThread`) and `CommentRow` (`comment`), both in the page's scope; tables
  `comment_threads`, `comments` (`SharedSchema.commentsM9`: the row's JSON in `data` beside the columns queries need;
  client migration 17, server workspace schema 19, only adds tables). Reactions live in the comment row (sorted, set
  semantics applied by the server's apply), not in a third table.
- Kinds (OPS 22): `comment.create`, `reply`, `edit`, `delete`, `restore` (the snackbar's Undo; the deleted row keeps a
  check value of its body, never the text), `deleteThread`, `resolve` (one kind with `resolved: true/false` for resolve
  and reopen), `react`, `reanchor`. Footprints use three new needs: `Need.Author` (the change names its principal),
  `Need.Person` (no agents: resolve, react) and `Need.AnyOf` (author, or Full access on a resolved thread). A system-only
  `importedAt` keeps the original times of comments a move brings.
- `CommentAnchors`: `anchorOf` (never splits a surrogate pair), `resolve` (§4.1 with quote healing; also re-attaches by
  the full stored context, which an undo of Enter needs: the re-typed tail puts the quote further away than its own
  length), `heal` (§4.3), `findQuote`, `remapToSeed` (the R5 hook, `CommentAnchorsTest.remapToSeedKeepsTheRange`).
- `CommentReanchoring`: `afterEnter`, `afterMerge`, `afterPasteOfCut` give the editor's `comment.reanchor` changes; a
  reanchor carries raw offsets that apply resolves against the block's state where it applies. A range across an Enter's
  split point stays in the first block with the kept text as its quote.
- `block.move` carries a block's threads and comments to the target page; a page purge deletes its comments; a removed
  page scope purges them on the device. Mentions: `InlineStyle.Mention` (atomic, `mentionTarget`), `InlineParser.mention`,
  `Mentions` (spans, people, page-mention ids `<blockId>/<replica>@<clock>`); MD/HTML/PDF write "@Name".

**Server:** the row feed's parts 18 and 19; the healing pass after every operation that deleted or created blocks or
rewrote text without ids (`ServerCommentHealing`, committed as a system operation); the notification producer
(`CommentNotifications`: candidates planned in the commit's transaction, delivered after it through the inbox's
`Notifier`, agent participants through `notifyAgent`); a move across workspaces recreates the threads in the target as
system operations (`planMoveComments`, `SyncService.pushAsSystem`); MCP `list_comments`, `add_comment`, `reply_comment`,
`read_page` `include_comments`, and the refusal of mentions of people without View (comments and page text).

**Client:** `StoreCommentsRepository` (the seam `CommentsRepository` over the local store; offline like any edit),
`rememberCommentsRepository(session, sharing)` for `LocalCommentsRepository`.

**`feedCompatibleSince` stays 21; older apps keep syncing without comments:** an OPS-21 client does not skip a feed line
it doesn't know (its SyncClient ends the sync on "a feed line of an unknown kind", and on a `removeRow` of an unknown
kind), so the server leaves comment rows and their removals out of the feed of a client whose `Hiki-Ops-Version` is
below 22 (`FeedRequest.withComments`); the end line's counts are of what was sent. Such a feed's cursor is sealed with
its own format byte: when the same device, updated, presents it, it doesn't open and the device gets the whole state
again (a `replace` feed), comments included; a server before comments doesn't open it either (a full feed). Nothing
else an OPS-21 client receives depends on comments (access, scopes and the live relay don't). OPS-22 clients also skip
row lines and row removals of kinds they don't know (counted towards the end line) instead of stopping, a safety net
for later kinds.

**Not built / differs:** comment kinds are not relayed live (the relay carries block rows only; comments arrive with the
immediate feed nudge). "Share and mention" is the grant through the access API, then the mention (access changes are
never queued offline), not one operation. Mute (`setMuted`) is not wired to the inbox's thread mutes from the repository.
Cut and paste inside one block (the text field's own cut, no block ids change) doesn't carry its text threads: they
fall to "Text deleted" as before; threads in the part of a cut's last block that the cut didn't take are orphaned with
that block (`deleteRange` joins the rest into the first block under new ids), as before.

**Paste of a cut (built 2026-11-28):** `CutClipboard` (one per workspace session, `PageEditing.cutClipboard`) remembers
the last cut across blocks: the Markdown the system clipboard got (which stays plain Markdown), each cut block with the
part the cut took, its text state and the threads on it. The editor records it when a cross-block selection is
deleted (`replaceSelection("")`: the menus' Cut and the field's own cut; Backspace and Delete arrive the same way, and
only count if the clipboard holds exactly that Markdown, i.e. it was copied first). A paste (`paste`, or a paste over
a cross-block selection) whose text is exactly that Markdown (line breaks normalized) appends
`CommentReanchoring.afterPasteOfCut` (now per piece: `PastedCut` with the cut part and whether the block stays) to its
last operation, one undo step: text threads wholly in the cut part keep their text, block threads of deleted blocks go
to the pasted block; the first block of a cut (it stays) keeps its block threads and text threads outside the cut.
The first matching paste uses the record up (a cut moves once; pasting it again is a copy). An undo that brings a cut
block back (`reloadFromStore`) forgets the cut. Copy, Duplicate, external text and another workspace never re-attach.
On another page of the workspace the threads follow to it (the remembered rows; on the cut's own page the current
ones). Tests: `CutPasteCommentsTest`, `CutPasteCommentsUiTest`, `CommentOperationsTest`.
