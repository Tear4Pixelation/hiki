# MCP v2: the agent tool set

> Status: **proposal, 2026-12-21**, for roadmap items "More MCP Capabilities" (01a29781) and "Agents Delete
> Self-Created Pages" (01a23d51, needs discussing). **Built on branch `claude/exciting-wescoff-9cce0f`:** `upload_image`
> and `read_image` (§3.1). **Not built until answered:** everything else, page delete above all (§4). Open questions:
> §6, each with a recommendation.
>
> References: [../../research/mcp-practices.md](../../research/mcp-practices.md) (cited as "practices §n"),
> [accounts.md](accounts.md) Decided 17 (agents), [images.md](images.md) / [images-api.md](images-api.md),
> `server/.../mcp/McpToolCatalog.kt` (the tool definitions; their order and wording are part of the interface).

## 1. What agents have today (28 tools)

| Area | Tools |
|---|---|
| Orientation | `get_access`, `search` (substring, ≤ 25) |
| Pages | `read_page`, `create_page`, `append_to_page`, `update_page` (replace_all / replace_blocks / delete_blocks, dry_run), `set_properties` |
| Databases | `get_database`, `query_database`, `read_database_rows`, `get_formula_docs`, `update_database_view` |
| Comments, inbox | `list_comments`, `add_comment`, `reply_comment`, `read_inbox`, `mark_inbox_read` |
| Types | `list_types`, `set_page_types`, `create_type`, `add_to_type` |
| Iterations | `list_iterations`, `read_iteration`, `diff_iterations`, `save_iteration`, `restore_iteration` |
| **Images (new)** | **`upload_image`, `read_image`** |

Already right per practices §4–§7: Markdown in and out, ids next to titles and paths, strict schemas, annotations,
`structuredContent` on writes, `expected_version`, `request_id` on creates, `dry_run` on the destructive edit, access
resolved per call and capped (owner, Edit), "not found" for hidden, rate limits as `isError` with `retry_after`, one
audit event per call, a framing line on user content, and no hard deletes.

## 2. Gaps: what the app does that agents can't

Priority: **P1** next batch (cheap, often asked for), **P2** after, **P3** only on demand.

| # | App feature | MCP today | Gap | Prio |
|---|---|---|---|---|
| G1 | Images (images.md) | Markdown `![](hiki:file/…)` read as text; no bytes | Upload and download | **built** (§3.1) |
| G2 | Large images (≤ 10 MB in the app) | `upload_image` takes ≤ 700 KB (the 1 MiB MCP body as base64) | An upload path for big files (§3.2) | P2 |
| G3 | File attachments (PDF, zip…) | — | The app has none yet (accounts.md G3 "Attachments (later)"): needs the feature first | P3 |
| G4 | Rename a page | `update_page` changes blocks only | `rename_page` (title, optional icon) | **P1** |
| G5 | Move a page (tree, across workspaces: move-api.md) | — | `move_page` within a workspace; across workspaces later | **P1** / P3 |
| G6 | Trash / restore | none, on purpose (practices §7.4) | `trash_page` for the agent's own pages (§4) | **P1** (after §4 answers) |
| G7 | Find & replace (ui-find-replace.md) | only whole-block replace | `replace_text` (`old_text`/`new_text`, warnings on misses; Notion's `update_content`) | **P1** |
| G8 | Comments: resolve / reopen | list, add, reply | `resolve_comment` (resolve and reopen) | P2 |
| G9 | Tables (ui-tables.md) | GFM tables arrive as paragraph text (McpMarkdown) | Parse a GFM table into a table block; read it back as GFM | P2 |
| G10 | Canvas (canvas.md) | read with positions; `append_to_page` adds one card | Move / resize items, add arrows: `update_canvas` with item ops | P2 |
| G11 | Backlinks (links.md) | — | `read_page` header line "Linked from" (≤ 20), no new tool | P2 |
| G12 | Embeds (embeds.md) | read inlined as marked regions; writing one depends on the source Markdown | Document that `![[hiki:page/…]]`-style embed blocks may be written; test it | P2 |
| G13 | Types: rename, remove a property, delete a type | add only | Stay out (destructive for every page of the type) | P3 |
| G14 | Create a database | — | `create_database` (title, properties, first view) | P2 |
| G15 | Reminders / scheduled checks (scheduler.md) | — | Once reminders ship: `set_reminder` on a block or page | P3 (after the feature) |
| G16 | Export (MD/HTML/PDF) | `read_page` is the Markdown export | PDF/HTML for agents not needed | — |
| G17 | Publish (publish.md) | — | Agents never publish (Full-only action) | — |
| G18 | Sharing, members, links | — | Never (Decided 17: agents stay below Full) | — |

## 3. Proposed tools

Names follow practices §4: `snake_case`, no `hiki_` prefix, new tools appended at the end of `tools/list` so the
earlier ones keep their place (prompt caching; ChatGPT freezes approved metadata). **No renames**: the current names
are clear, and renaming breaks approved connectors (Q12).

### 3.1 Built: `upload_image`, `read_image`

**`upload_image`** (write; destructive: false; idempotent with `request_id`)

```
{ page_id, data: base64 (data: URL prefix allowed, ≤ 700 KB decoded), alt?, insert? = true,
  after_block_id?, canvas? {x, y, frame?}, request_id? }
→ { file_id, page_id, markdown: "![alt](hiki:file/<id>)", mime_type, width, height, byte_size,
    block_id?, version?, already_existed }
```

- Same checks as `PUT /files/{id}` (images.md §6): **Edit on the page** through the agent's policy (its grants and
  the Agents row, capped at its owner's access and at Edit; a `hiki:read` token is refused before the tool runs),
  workspace **quota** (`StorageQuotas.isFull`), the per-principal **upload rate** and the server-wide **upload slots**
  (`DosLimits`), then `ImageRules.check` (sniffed type, never a declared one; ≤ 16,384 px a side, ≤ 64 MP; **SVG
  safety**). The server normalizes an SVG as a client would (`ImageRules.normalized`); nothing else is rewritten.
- The file's uploader is `a:<agentId>`; the block is an ordinary `block.create` pushed as the agent (log, history,
  "edited by agent X"). On a canvas page the image becomes a card (canvas.md §2.2), placed like `append_to_page`'s.
- `insert: false` only stores it; the agent then writes `![alt](hiki:file/<id>)` on a line of its own with
  `append_to_page` / `update_page`. Uploads no page names stay in the workspace, on its Files page (files.md §5).
- `request_id`: the nonce is `sha256("hiki-mcp-upload|agent|request_id")[0..16)`, so the same bytes give the same file
  id; a page that already has a live block naming it gets no second block (`already_existed: true`).
- Size: the endpoint's request body stays 1 MiB (practices §7.6), so 700 KB decoded. See §3.2 / Q1.

**`read_image`** (read-only)

```
{ page_id, file_id (hex id, hiki:file/<id> or the whole ![..](..)), width? = 1280, info_only? }
→ content: [ text (facts, framed as user content), image {data, mimeType} ]
```

- Readable when the agent can read the page **and** a block of it (live or deleted, not purged) names the file — or
  the agent uploaded it in the last 24 h — exactly the route's rule. Otherwise "not found", as for a hidden page.
- Raster: the smallest stored copy at least `width` wide (copies exist only when an app uploaded them), else the
  original; PNG/JPEG/GIF/WebP as MCP `image` content, AVIF/BMP as an embedded `blob` resource (models don't read
  them), SVG as an embedded `text` resource (its source). Over 5 MB → refused with the copy widths to ask for.
- Pending / stalled files (an app still uploading) answer with that, not with bytes.

Code: `server/.../mcp/McpFileTools.kt`; tests `McpImageTest` (+ the tool list in `McpEndpointTest`).

### 3.2 Large uploads (proposal, Q1)

Models can't stream megabytes of base64 through a tool argument anyway; agents that hold a big file (Claude Code,
code-execution sandboxes) can make an HTTP request. Proposal: `begin_upload {page_id, byte_size, sha256?}` → a
**one-time upload URL** (`PUT /mcp/uploads/<token>`, 15 minutes, bound to agent, page and size, ≤ 10 MB, same checks),
then `finish_upload {upload_id, alt?, insert?…}` inserts as `upload_image` does. The token is a capability URL (like a
share link): never logged, single use. Not built: it adds an HTTP route outside `/mcp` (Q1).

Not proposed: **fetch from a URL** (`source_url`). It turns the server into a fetcher for agents (SSRF), and practices
§7.1 says no tool fetches URLs. (Q2)

### 3.3 P1 proposals (not built)

**`rename_page`** — `{page_id, title, expected_version?}` → `{page_id, title, version}`. `page.rename` needs Edit
(accounts.md access table). destructive: false (the old title stays in history), idempotent: true.

**`move_page`** — `{page_id, parent: {page_id | workspace_id}, after_page_id?, expected_version?}` → `{page_id,
parent_id, path}`. `page.move` needs Edit on the page and create-subpages on the new parent; top level needs
`canCreateTopLevel`. Same workspace only (cross-workspace moves copy ids and files: move-api.md; Q5).
destructive: true (the page's inherited access changes with its parent: the description says so).

**`replace_text`** — `{page_id, expected_version, old_text, new_text, replace_all?: false, dry_run?}`: exact match
inside block text (no Markdown re-parsing of the block), refused if `old_text` is missing or matches more than once
without `replace_all`; returns `warnings` and the edited block ids. Its own tool rather than a new `update_page`
operation, so clients can approve it apart from `replace_all` (Q10; either is backwards compatible).

**`trash_page` / `restore_page`** — §4.

### 3.4 P2 proposals (shape only)

- `resolve_comment {thread_id, resolved: true|false}` (write, idempotent).
- GFM tables in `McpMarkdown.parse` → a table block (ui-tables.md), and back.
- `update_canvas {page_id, expected_version, ops: [{move|resize|connect|delete_item …}]}` (destructive).
- `create_database {parent, title, properties[], view?}`.
- `read_page`: a "Linked from" header line (backlinks the agent can see, ≤ 20).

## 4. Deleting pages an agent created (roadmap 01a23d51, **not built**)

### 4.1 What is true today

- **Pages store no creator.** `pages` has id, parent, position, title, deleted, deleted_at (core `SharedSchema`). The
  operation log knows the author of `page.create` (`devices.author_id`), but the log is **compacted after 90 days**
  (operations.md), so it can't be the record. `create_page`'s `request_id` maps to a page id by HMAC
  (`McpHandles.requestPageId`): nothing is stored.
- **Trash (`page.delete`) needs Edit** on the page (accounts.md access table), so the writer would already accept it
  from an agent at Edit; MCP deliberately has no tool for it (practices §7.4; accounts.md "MCP": "no tool deletes,
  moves or purges pages").
- **Delete forever (`page.purge`) needs Full** on the page and its whole subtree; agents never have Full (Decided 17:
  "no … Delete forever"). So an agent's delete can only ever be the **trash**.
- Trash with subpages: `PageDeleteMode.WithSubpages` (subtree to the trash) or `Flatten` (subpages move up).

### 4.2 Proposed semantics

1. **Trash, never purge.** `trash_page` sends the page (and subtree, see 3) to the trash; people restore or empty it
   as usual. destructiveHint: true.
2. **"Created by this agent" is a new record**, written when the agent's `create_page` (and `create_database`, later)
   is applied: `agent_pages(page_id PK, agent_id, created_at)` in the **workspace database** (it travels with backups;
   a move to another workspace drops it, so a moved page is no longer the agent's). **Workspace schema bump** (Q6).
   No backfill from the log (Q8).
3. **Subpages someone else created:** refused, naming them ("This page has subpages you didn't create: …"). If every
   live page of the subtree is the agent's, the whole subtree goes (Q3).
4. **Pages others have edited since:** refused when any live block of the page was last written by someone other
   than this agent (block `text_device_id` → `devices.author_id`), or its title/properties were (Q4). The agent can
   still empty its own content with `update_page`.
5. **Access:** still needs Edit on the page *now* (capped at the owner's current access, the page's Agents row, at
   most Edit). The record never grants anything: an agent whose access dropped to View can't trash its old pages.
6. **Restore:** `restore_page {page_id}` for a page this agent trashed (while it's in the trash and not purged), at
   Edit on its parent; refused if a person trashed it (Q7).
7. **Audit and visibility:** the call's audit event (`trash_page`, page id); the trash shows "Deleted by <agent> ·
   <owner>'s agent" as it shows people.
8. **Agent removed:** its `agent_pages` rows go with it; its pages stay.

Shapes:

```
trash_page   { page_id, expected_version? }  → { page_id, trashed_page_ids[], version }   destructive, idempotent
restore_page { page_id }                     → { page_id, restored_page_ids[], path }     not destructive, idempotent
```

## 5. Rules kept for every new tool

Access per call, capped (owner, Edit, `hiki:read` → View); hidden = missing; writes are the agent's operations through
`WriterAuthorizer`; new tools appended to `tools/list`; output schema on writes; errors that say what to do; one audit
event per call; user content framed as data; no purge, no sharing, no publishing.

## 6. Open questions (with recommendations)

1. **Large uploads:** build the one-time upload URL (`begin_upload` / `finish_upload`, §3.2) now, or keep 700 KB
   inline only? *Recommend:* inline only for now; build the upload URL when an agent workflow needs bigger files.
   Alternative: raise `/mcp`'s body limit to ~14 MiB (cheap, but every request then may be that big).
2. **Fetch images from a URL** (`source_url`)? *Recommend:* no (SSRF, practices §7.1).
3. **Subpages by others under an agent's page:** refuse, trash them too, or flatten (they move up)? *Recommend:*
   refuse, naming them.
4. **Pages others edited after the agent created them:** refuse, or allow (it's only the trash)? *Recommend:* refuse
   (the roadmap says "pages they created themselves"; once a person worked on it, it is theirs too).
5. **Cross-workspace move for agents** (`move_page` across workspaces)? *Recommend:* not now (copies files and
   changes ids; within a workspace first).
6. **Where the created-by record lives:** workspace DB (travels with the workspace's backups; schema bump) or
   accounts.db (with the agent; no workspace bump)? *Recommend:* workspace DB, one bump, coordinated with other
   branches' bumps.
7. **Restore:** only pages the agent trashed itself, or any trashed page it created? *Recommend:* only its own trashes.
8. **Backfill** "created by" for pages agents made before the record exists (from the not-yet-compacted log)?
   *Recommend:* no; only new pages count.
9. **Confirmation:** require `user_confirmed: true` on `trash_page`, as Notion does for deletes? *Recommend:* no; the
   destructive annotation makes clients ask, and the trash is restorable.
10. **Find & replace** as a new `update_page` operation (`replace_text`) or its own tool `replace_text`?
    *Recommend:* its own tool, so clients can approve it separately from `replace_all` (annotations are per tool).
11. **Attachments (non-image files):** design the app feature (accounts.md G3) before any MCP tool? *Recommend:* yes;
    the MCP tools then follow the image tools' shape (`upload_file`, `read_file`).
12. **Renames of existing tools:** none recommended. All current names are clear and changing them breaks approved
    ChatGPT connectors; aliases only if a rename is ever needed.
13. **Rate limits for uploads:** agents share the people's upload rate (`DosLimits.takeUpload`) on top of the MCP write
    limit. Enough, or a lower agent-only image limit per day? *Recommend:* enough for now; the workspace quota caps
    storage.
14. **Next batch:** P1 = `rename_page`, `move_page`, `replace_text`, and `trash_page`/`restore_page` once §4 is
    answered. Agree?
