# Images and SVGs in pages: design

> Status: **backend design, 2026-11-26** (roadmap item "Images and SVGs in files"). The app-facing seam the Compose UI
> codes against is [images-api.md](images-api.md). The UI (paste, drag and drop, `/image`, the downscale dialog, the
> image block itself) comes after the user approves the HTML mockup. Open questions for the user are at the end.
>
> **Built (backend, 2026-11-26)**: core `files/` (ids, SHA-256, header sniffing, upload rules, SVG allowlist, wire
> types) and `markdown/ImageMarkdown.kt` (`BlockKind.Image`, atomic like a table); export of images (Markdown zip,
> HTML data URIs, PDF pixels); server `files/` (schema 17 tables, routes, pending uploads, variants, collector, moves
> copy files, quota, link sessions, schema fixture `server17-accounts10`); storage `files/` (client schema 15 cache,
> `ClientFiles` = the `PageFiles` seam, `HttpFileTransport`, TEMPORARY `InMemoryPageFiles`); `SessionSync.files`
> wired (uploads after each sync cycle). **No OPS bump**: an image block is ordinary block text.
> **Not built yet**: the UI and `ImageCodec` (UI agent); restoring a collected file from a device's cache when the
> server answers 404 for a referenced id (§3, §7: the client has the bytes and nonce, it just doesn't re-upload on
> its own yet); the "Download and attach" action (§8, open question); `data:` URIs converted on Markdown import (§8,
> there is no Markdown import yet).

## 1. What the user decided (2026-11-26)

- Markdown: `![alt](<hiki file url>){height=480}`, Pandoc/kramdown attribute style; height optional, in dp (first said width; corrected to height on 2026-11-27).
- Insert by paste, drag and drop and `/image`. **No external `http(s)` image is ever loaded** (privacy): uploads only.
- **10 MB** per upload. A bigger image gets an on-device downscale dialog: the client downscales, never the server.
- Keep the original; the app loads a resized copy that fits the shown width (thumbnails).
- Uploads count against the workspace's storage quota, "full" included, and deletes must still work when full.

## 2. The block

An image is **a block of its own** whose whole text is one image:

```
![A cat on a sofa](hiki:file/3f9a0c1e5b7d42a8c6e1f0b2a4d6c8e0 "optional title"){height=480}
```

- `BlockKind.Image` (prefix `![`), derived from the text like every kind (`BlockSyntax.of`). Parsed and written by
  `core/markdown/ImageMarkdown.kt`. The block is **atomic** in the editor (like a table or a database block): no
  caret inside, edited through the UI (alt text, width, replace), never as text.
- The text must be exactly `![alt](target)`, an optional ` "title"` inside the parentheses, and an optional attribute
  list `{…}` right after. Anything else on the line (text before or after, a second image) makes it a plain paragraph,
  shown as written. Images inside a paragraph (inline images) are **not** supported: they stay text.
- `alt`: plain text; `\`, `[` and `]` are escaped with `\`. Line breaks are not allowed (the UI replaces them).
- Target: `hiki:file/<id>`, or an external URL (see §8). A target with spaces or parentheses is written `<…>`.
- Attributes: `height=<int>` in dp (1–10,000; anything else is kept as written but not applied): **the editable size
  is the height** (the user, 2026-11-27, correcting "width"). The width follows from the aspect ratio; an image that
  would then be wider than the column scales down to fit, keeping the ratio. No height ("Reset size" removes it) = the
  natural size, capped to the column. Any other `key=value` (a `width=` too), `#id` or `.class` is **kept verbatim**
  in order, so a round trip never loses what another tool wrote.
- **No new operation kind and no OPS bump.** The block is ordinary block text (`block.create` / `block.edit`). An app
  from before this feature shows the block as a paragraph with the Markdown, and an edit there keeps it intact.

## 3. File ids and the `hiki:file/` URL

`hiki:file/<id>`, consistent with `hiki:page/<uuid>`. The id is **32 lowercase hex digits** (128 bits) and is bound to
the file's bytes:

```
id = hex( SHA-256( "hiki-file-v1" || nonce || bytes )[0 until 16] )
```

`nonce` is 16 random bytes the inserting client makes (sent along with every upload, stored with the file). Why:

- **Offline first.** The client makes the id itself, writes the block at once and uploads when it can.
- **Unforgeable.** Nobody can upload *other* bytes under an id someone already wrote into a page (that would need a
  SHA-256 second preimage), so an upload never needs to be checked against who wrote the block. Uploading the same
  id twice is idempotent.
- **No existence probe.** The random nonce means the id says nothing about the content: knowing a picture does not
  tell you whether a workspace holds it.
- **Restorable.** Anyone who holds the bytes and the nonce (every client that inserted or cached the file) can upload
  it again after it was collected (§7), and every reference works again.

Ids are per workspace in the sense that each workspace's store holds its own copy; the same id may exist in two
workspaces after a move or copy (§6), with the same bytes by construction.

## 4. Formats and limits (`core/files/ImageFormats.kt`, `ImageRules`)

| Format | Magic (sniffed, never the file name) | Notes |
|---|---|---|
| PNG | `89 50 4E 47 0D 0A 1A 0A` | APNG is a PNG |
| JPEG | `FF D8 FF` | |
| GIF | `GIF87a` / `GIF89a` | may be animated |
| WebP | `RIFF….WEBP` | may be animated (VP8X) |
| AVIF | ISO-BMFF `ftyp` with brand `avif`/`avis` | decoded where the platform can (§10) |
| BMP | `BM` | |
| SVG | text, root element `<svg>` (after an optional XML declaration and comments) | §9 |

Anything else (HEIC, TIFF, ICO, PDF…) is refused `fileUnsupportedType`. A client that can decode such a file (HEIC on
Android) converts it to JPEG before the upload; that is a UI choice, not a format Hiki stores.

- **Upload limit: 10 MB** (`ImageRules.MAX_UPLOAD_BYTES = 10_000_000`), enforced by the server before and while it
  reads the body. Larger: the client offers to downscale (the dialog), the server refuses `fileTooLarge`.
- **Pixel limit** (decompression bombs): the header's size must be within 16,384 per side and 64 megapixels in all
  (`ImageRules.MAX_DIMENSION`, `MAX_PIXELS`). The client checks the header before it decodes; the server checks the
  same header and refuses `fileTooManyPixels`. The server reads headers only, it never decodes pixels.
- The server records format, byte size, width and height (SVG: from `width`/`height` or `viewBox`, else 0 × 0).

## 5. Storage

### Server (hosted, and the desktop's embedded local-mode server)

Files live **inside the workspace's own SQLite file** (`workspaces/<id>.db`), in three tables added by server schema
migration 16 → 17 (`FileSchema`, forward-only, additive):

| Table | Holds |
|---|---|
| `file_blobs(sha256 PK, bytes BLOB, byte_size)` | the original bytes, content-addressed: two ids with the same bytes share one blob |
| `files(id PK, state, sha256, nonce, mime, width, height, animated, byte_size, created_by, created_at, ever_referenced, unreferenced_since)` | one row per file id; `state` `ready`, or `pending` (declared by the uploading device, no bytes yet, §11) |
| `file_variants(file_id, width, height, mime, bytes, PK(file_id, width))` | the resized copies (§5.3) |

Why in the database and not as files on disk:

- **Quota for free**: `SyncService.storedBytes` already counts the database's used pages, so images count against
  the quota exactly like text, and a deleted blob frees its pages at once (no `VACUUM` needed for the count).
- **Backups and restores** (A33) already copy the workspace file: images come along, consistently with the pages.
- **Moves**, the admin's "delete workspace" and the read-only VPS rule need nothing new.
- **Atomic**: a file row and its blob commit together; no orphan files after a crash.

10 MB blobs are well within what SQLite handles well; writes go through the workspace's one writer
(`SyncService.runOnWriter`), reads through its reader pool.

### The desktop

The desktop's local workspaces are served by its embedded local-mode server, so they use the server store above
unchanged. Nothing desktop-specific.

### Clients (desktop, Android, web): the file cache

Every client keeps files in its own client database (client schema 14 → 15), the same on every platform (web: the
OPFS database; nothing in IndexedDB or the Cache API):

| Table | Holds |
|---|---|
| `local_files(id PK, nonce, mime, width, height, animated, byte_size, bytes BLOB, state, page_id, failure, created_at, last_used_at)` | originals: `state` = `pending` (inserted here, not uploaded yet), `uploaded`, `cached` (downloaded), `failed` (refused for good) |
| `local_file_variants(file_id, width, mime, bytes, origin, last_used_at)` | thumbnails: `origin` = `upload` (made here, to upload), `server`, `local` (made here for viewing only) |

- **Pending files are never evicted**: they are the only copy until the upload is confirmed.
- Cached originals and variants are evicted least recently used beyond a budget (`ClientFileCache.budgetBytes`:
  default 256 MB desktop, 128 MB Android, 64 MB web), never one used in the last minute.
- The client's own uploads stay as `uploaded` (evictable like cached ones). Keeping its nonce makes the restore of §3
  possible.

### 5.3 Thumbnails: made by the inserting client

The server **never decodes an image** (deploy.md D1, decided 2026-11-18 for icons: no image decoder, C or JVM, runs on
untrusted data). So thumbnails are not made on the server:

- **At insert** the client has decoded the image anyway (to check it, to show it). It makes the variants the image
  needs from the ladder `ImageRules.THUMBNAIL_WIDTHS = 320, 640, 1280, 2560` px (only widths below the original's),
  encodes them (WebP where the platform encodes it, else JPEG for opaque and PNG for transparent images), stores them
  as `origin = upload` and uploads them after the original. **Animated images** (GIF, animated WebP/AVIF) and **SVG**
  get no variants: the original is shown.
- The server accepts variants only from **the principal who uploaded the original**, **first write wins** (a variant
  can't be replaced), only PNG, JPEG or WebP by magic, with a header width equal to the ladder width and a height
  matching the original's aspect ratio (± 1 px), and at most the original's byte size. It cannot check that a
  variant shows the same picture; limiting it to the uploader means it is never anyone else's word.
- **Reading**: the client asks for the smallest ladder width ≥ shown width × density
  (`ImageRules.variantWidthFor`); the server answers that variant, or the next larger one it has, or the original.
- **A file without variants** (inserted by an older app, an import, an agent, or a variant upload that never
  finished): the reading client makes the variant itself from the original and keeps it in its cache as
  `origin = local` (never uploaded). That is also the answer for local data: every client is its own thumbnailer.

## 6. Who may read a file

**A file is readable by exactly those who can read a page that references it.**

- Every file request names the page it is shown on: `GET …/files/{id}?page={pageId}`. The server answers only if the
  principal has at least View on that page (its access snapshot, `visibilityOf(principal).levels`) **and** a block
  of that page (live, or deleted but not purged: the trash) contains `hiki:file/{id}`. One indexed lookup, no scan.
- Without `page` (or when the page doesn't qualify) the answer is 404, as for a file that doesn't exist: nobody learns
  that an id exists in a workspace they can't see into.
- **The uploader's grace**: the principal that uploaded a file may read it for 24 hours whether or not a page names it
  yet (its block may still be in its outbox).
- **Uploading** needs Edit on the page named in `?page=` (the page the image is inserted into). Link holders with an
  edit link and guests upload like members.
- **Shares and links**: a guest or link holder reads files of the pages shared with them by the same rule; nothing
  else. Revoking access to the page revokes the files (the next request is 404), and the device's purge (A21) deletes
  every cached file and variant no remaining block names (`PurgeSql.purgeUnreferencedFiles`); only its own uploads the
  server hasn't confirmed stay, as the user's own work.
- **Accepted edge**: someone who once read an id can write it into a page they edit and read the file through that
  page later. They saw the file already; ids are never listed or guessable, so nothing new leaks.

### Copy, move, templates

- **Within a workspace** (duplicate, copy a block, paste between pages): the text carries `hiki:file/<id>`; the store
  already holds the file, and the new page grants access to its own readers. Nothing to copy.
- **Move or copy to another workspace** (`MoveCoordinator`): before the pages are imported, every file their blocks
  reference is copied from the source store into the target store (same id, nonce and variants; the blob is
  re-hashed on arrival). Its bytes count in the move's quota check (`moveTooLarge` / `quotaExceeded`). The source
  copy is collected later like any unreferenced file (§7), so a move's undo (10 min) finds it still there.
- **Pasting between workspaces in the app** (copying a block from workspace A into B): the client sees a
  `hiki:file/<id>` that B's store doesn't know and uploads the bytes it holds (it can: it shows the image, so it has
  bytes and nonce, or downloads them from A first). Until then B shows "Uploading…".
- **Type templates** (`TemplateBundle`): carry type definitions only, never page blocks, so they carry no files. If a
  template ever carries content, it copies files like a move.

### Export

The app gathers the bytes like it renders math (export.md "Pipeline"): `PageExport.imageSources(page)` lists the file
ids; the app resolves each through `PageFiles` (cache first, else download) into `ExportImage` (bytes, format, size,
and for PDF the decoded pixels it already has). A file it can't get exports as its alt text in a dashed box ("Image not
available").

| Format | Images |
|---|---|
| Markdown, one page | becomes `Title.zip`: `Title.md` plus `files/<id>.<ext>`; the block's target becomes the relative path |
| Markdown with subpages | the same `files/` folder at the root of the zip, linked relatively from every page |
| HTML | `<img>` with a `data:` URI of the original (SVG too: an `<img>` never runs a script), `alt`, the block's `height` and the `width` that follows from the ratio; the page's `max-width:100%; height:auto` scales it down |
| PDF | the decoded pixels the app passes (`ExportImage.pixels`, `ImageCodec.decode`), any format, SVG rasterized; at the block's height (dp), as the same share of the column as in the editor's 720 dp column, times the PDF option's image scale (default 100 %); never wider than the column, at most half a sheet's text height × the scale (all of it at most) |

External images export as a link with the alt text (Markdown keeps the original Markdown).

## 7. Garbage collection (`FileCollector`, server)

A file is **referenced** while any block row of the workspace, live **or deleted** (deleted blocks and trashed pages
keep their rows until a purge), contains `hiki:file/<id>`. So undo of a block or page delete, and restore from the
trash, always find their files: nothing is collected while the trash holds a reference.

- A sweep reads every block text that contains `hiki:file/` once (`instr`), extracts the ids
  (`FileReferences.idsIn`), and compares them with `files`:
  - referenced → `unreferenced_since = NULL`;
  - unreferenced and `unreferenced_since` null → set it to now;
  - unreferenced for longer than the grace → the row, its variants and (if no other id uses it) its blob are deleted.
- **Grace: 30 days** after the last reference went away (text edits that removed an image, and the apps' undo, which
  lives in their own history), **7 days** for a file that was uploaded but never referenced.
- **When the workspace is full** (`QuotaState` Full or OverGrace), the sweep that follows a purge ("Empty trash") uses
  no grace, so emptying the trash frees the images in it at once. Text-edit undo of an image removed meanwhile can
  then find the file gone; the client restores it from its cache (§3) when it still has it.
- Runs from the workspace registry's sweeper (every minute): a workspace is swept the first time after it opens, every 6 hours, and after each commit that held a purge (`FileCollector`). Deletes
  go through the writer in chunks of 100 files, each re-checked inside its transaction (a push may have named it
  since the sweep read the blocks).
- The server's operation log keeps only block text, never file bytes, so compaction is unaffected.

## 8. External image URLs (Markdown import, agents, pasted Markdown)

`![alt](https://example.com/cat.png)` is still an image block, with an **external** source. It is **never fetched**:

- The block shows a placeholder card: an image-off icon, the alt text, the URL's host and the full URL (selectable),
  and **Open link** (the system browser, like any link). Nothing is requested from that host by Hiki.
- Proposal (open question 2): an explicit **Download and attach** action on the card, which fetches the image once
  on the user's click (client side, through the same size and format checks as a paste) and replaces the target with
  the new `hiki:file/` id.
- `data:` URIs in imported Markdown are converted on import to an upload (same checks); other schemes (`file:`,
  `javascript:` …) show the placeholder without the Open action.
- Exports keep the external URL.

## 9. SVG safety

An SVG is a document that can carry scripts, so it is **only ever an image**:

1. **Validated on upload**, by the client (to explain) and the server (to enforce), with the same allowlist checker
   (`core/files/SvgSafety.kt`). Refused (`fileUnsafeSvg`) when it holds: `<script>`, `<foreignObject>`, `<iframe>`,
   `<embed>`, `<object>`, `<audio>`, `<video>`, `<animate*>`/`<set>` that target `href`; any `on…` event attribute; a
   `href`/`xlink:href` that is not a `#fragment` or a `data:image/(png|jpeg|gif|webp)` URI; `url(…)` or `@import` in
   a `style` element or attribute that isn't `url(#…)` or (2026-12-01) a `data:` font or raster image (Excalidraw
   embeds its fonts so); a `<!DOCTYPE` or `<!ENTITY` (XXE, entity bombs); processing instructions other than the XML
   declaration; anything but UTF-8. The one rewrite (2026-12-01) is on the client, before its check
   (`ImageRules.normalized` → `SvgSafety.normalize`): a DOCTYPE with only an external DTD (Excalidraw, older
   Inkscape) is dropped, and an internal subset of plain general entities (Illustrator's `&ns_svg;`) is written out,
   capped at the upload limit; parameter or external entities, or values with markup, leave the file as it is (and
   refused). The server never rewrites: it checks and stores the bytes it is sent. The sniffer skips a DOCTYPE, so an
   SVG with one is never "not an image"; a refusal's message names its kind (scripts, outside content, markup it
   can't check) and the refused part.
2. **Served inert**: every file response has `Content-Type` from the sniffed format (never the client's claim),
   `X-Content-Type-Options: nosniff`, `Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline';
   sandbox`, `Content-Disposition: attachment`, and `Cross-Origin-Resource-Policy: same-origin`. Opening a file URL
   in a browser downloads it; it never runs in Hiki's origin.
3. **Rendered as pixels**: the apps draw SVGs with their own renderer into a bitmap (Compose; the web app draws on its
   canvas like everything else). The web app never puts an SVG into the DOM as markup, `<object>` or `<iframe>`.

### 9.1 Text in SVGs (2026-12-02)

Skia's SVG renderer (Compose's `decodeToSvgPainter`, skiko's `SVGDOM`) **draws no `<text>` at all**: skiko builds its
SVG DOM without a font manager and has no API to give it one, and it has no CSS, so `@font-face` is ignored too.
Measured on the desktop (`SvgTextRenderingTest`, fixture `app/src/jvmTest/resources/svg/excalidraw-text.svg`): an
Excalidraw export drew its shapes and not one text pixel, with its own `font-family`, with `sans-serif`, with no
family and with an installed family alike. Skia also can't read WOFF2 (`FontMgr.makeFromData` gives null), the
format Excalidraw embeds its fonts in.

- **Desktop (and its PDF export)**: before Skia sees the SVG, each plain `<text>` becomes a `<path>` of its glyph
  outlines inside a `<g>` with the text's other attributes (`app/.../images/SvgTextOutlines.kt`). Fonts per character:
  the `font-family` list's fonts embedded as `@font-face` `data:` URLs (`core/files/SvgText.kt`: only base64 `data:`
  fonts in `<style>`, which is all `SvgSafety` lets through; at most 64 fonts, 8 MB each, 24 MB in all; bad base64
  skipped; WOFF2 unpacked by `Woff2.kt` with Google's Brotli decoder `org.brotli:dec`, MIT), then installed fonts of
  the list, then Inter, then any installed font with the character. Layout: one line from `x`/`y`/`dx`/`dy`,
  `font-size`, `letter-spacing`, `text-anchor`, `direction` and `dominant-baseline`; advances without kerning. A
  `<text>` with child elements (`<tspan>`) is left as it was (and draws nothing). The stored file is never changed:
  this happens on every decode.
- **Web**: there are no installed fonts and no Brotli, so a drawing with `<text>` is drawn by the **browser's own SVG
  renderer**: the bytes as a Blob in a detached `<img>` (the web app's CSP allows `img-src blob:` for it, deploy.md;
  an SVG image runs no scripts and loads nothing from
  elsewhere; its `data:` fonts are honoured), drawn into a canvas at twice the drawing's size (at least 2048 px on the
  long edge, at most 4096 px and 8 Mpx), its pixels then shown at the vector drawing's own size. Drawn twice
  120 ms apart, because WebKit may draw an SVG image's embedded fonts only from its second paint. SVGs without text
  stay Skia vectors. The web's PDF export rasterises the same picture.
- **Android**: unchanged (the "Open" card).

## 10. Platform decoding (for the UI agent)

| | PNG JPEG GIF BMP | WebP | AVIF | SVG | Animation |
|---|---|---|---|---|---|
| Desktop (Skia) | yes | yes | Skia build-dependent: decode or show "Can't show this format here" | Skia SVGDOM, text as outlines (§9.1) | GIF/WebP |
| Android | yes | yes | API 31+ | needs a renderer (open question 4) | GIF/WebP via `ImageDecoder` (API 28+) |
| Web (Skiko wasm, or the browser's `createImageBitmap`) | yes | yes | browser | Skiko SVGDOM; with text, the browser's renderer (§9.1) | |

A format a device can't decode shows a card with the alt text, the format and "Open" (download); it is never a
reason to refuse the upload elsewhere.

## 11. Sync and offline

- File bytes never travel in the operation feed. The feed carries the block text; the bytes are fetched on demand.
- **Inserting offline** works: the block is written at once with its id, the original and its variants wait as
  `pending` and are uploaded in order (original first, then variants) whenever the workspace syncs, with the same
  back-off as pushes. A failed upload (`fileTooLarge`, `fileUnsafeSvg`…) can't happen after the client's own checks
  except across versions; it marks the file `failed` and the block shows "Upload failed" with Retry and Remove.
- **Full workspace**: uploads get 413 `quotaExceeded`. The file stays `pending` (the block shows it, marked "Not
  uploaded: the workspace is full"), and is retried when the quota state changes, like pushes.
- **Reading offline**: files in the cache show; others show a placeholder with the alt text ("Not available
  offline"). Prefetch: opening a page prefetches the variants its images need; nothing else is downloaded ahead
  (open question 3).
- **Pending uploads, seen by others** (mockup input, 2026-11-26): a peer may receive the block before the bytes. A
  file a page references whose bytes haven't arrived is **pending**: `GET …/info` answers `state: "pending"`, the
  uploader's user id and since when, and `GET` the bytes answers 404 `filePending`. The UI shows "X is uploading this
  image". The uploader is known from the uploading device's **declaration** (`PUT …/files/{id}/pending` with mime type,
  width, height and size, sent as soon as it is online, before the bytes), which also lets the placeholder keep the
  image's aspect ratio; without one (an older client), it is the user whose device last wrote the referencing block.
- **An upload that never arrives**: after 24 hours pending, `info` says `stalled` and the UI shows "Upload didn't
  finish" with Remove. The uploading device keeps retrying whenever it is online; if it comes back, the image appears.
  A stalled declaration is just a row without bytes; the collector removes it like any file once no page references
  it.
- Client-made ids (§3) make this work offline: the block is written once and never changes when the upload finishes.
  (Asked for UUIDv7 ids; kept content-bound ids instead, agreed 2026-11-26, since a random id would let any editor
  upload different bytes under someone else's pending id.)

## 12. Quota

- Files are database pages, so they are part of `storedBytes` and the existing A35 rules apply unchanged.
- `POST/PUT` of a file or variant runs `refuseOverQuota(service)` **before reading the body** (413 `quotaExceeded`,
  the constant body). An upload when there is room is accepted even if it ends above the quota (like the icon);
  the next request then sees the workspace full.
- Deleting an image block, or a page, is a delete push and still works when full; the space comes back by the
  collector (§7): at once after "Empty trash" when full, else after the grace.
- A file shared by several ids counts once (blobs are content-addressed).

## 13. Server routes

See [images-api.md](images-api.md) "Wire". All under `/api/v1/w/{workspaceId}/files`, behind authentication, through
`withWorkspace` (an unlisted workspace is 404). Link sessions may use them (`LinkHolderRoutes`). Agents (MCP) see
the Markdown only; they can't upload or read files.

## 14. Open questions for the user

1. **Thumbnails on the client, not the server.** The suggestion was server-made thumbnails for synced workspaces.
   Hiki's server never decodes images (deploy.md D1), so this design has the inserting client upload the variants and
   every client fill gaps for itself. OK, or should the server get a decoder after all (a sandboxed one)?
2. **External images**: placeholder card with **Open link** only, or also **Download and attach** on an explicit
   click?
3. **Offline prefetch**: only the pages one opens (proposed), or every image of the workspace on desktop?
4. **SVG on Android**: needs an SVG renderer (Android has none built in; e.g. AndroidSVG, ~100 KB). OK to add, or
   show SVGs as "Open" cards on Android?
5. **Grace periods**: 30 days after the last reference, 7 for never-referenced uploads. OK?
