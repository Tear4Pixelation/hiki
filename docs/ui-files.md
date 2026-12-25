# Files — UI spec

> Status: built 2026-12-24 after the approved mockup `Protiki/files/files.html` (its recommended options). Data, rights
> and rules: [files.md](files.md). Pictures as blocks: images-api.md. Code: `app/.../files/`, chips in
> `app/.../editor/FileChips.kt`.

One `FilesController` per session (`editing.files`, `LocalFiles`) holds names, states, the list and the open details or
dialog. The shell places `FileOverlays` once, over everything. `HikiSession` wires it to the workspace’s files and refreshes it when files change elsewhere.

## The chip

- `[name](hiki:file/<id>)` in text: 24 dp high, 8 dp corners, 1 dp `outlineVariant` outline, 16 dp type icon in `primary`,
  the **current** name (labelLarge, shortened in the middle to 28 characters, ending kept),
  then the size (bodySmall).
- States:

| State | Icon | Word | Outline |
|---|---|---|---|
| Uploading (here or by someone else) | ring, 108° arc turning; still with reduced motion | Uploading | normal |
| Waiting (offline) | `cloud_off` | Waiting | normal |
| Workspace full · Upload failed | `error` | Workspace full · Not uploaded | error |
| Deleted | `draft`, name struck through | Deleted | error |

- **Atomic**: the caret jumps over it, Backspace and Delete select it first and remove it second, copy and paste keep the
  Markdown. Enter with the chip selected opens it like a click. Touch reaches 12 dp around it (48 dp target).
- Drawn in blocks, table cells, embeds, read-only pages and canvas cards. On a canvas it opens only while its card is
  edited. In comments a file is a clickable name without outline. The outline panel and Find use the current name.

## Details

- A click opens a 400 dp popover under the chip; below 600 dp window width a bottom sheet.
- Tile and name; "Type · size · person, day", or what is wrong ("The upload didn't finish.").
- **Text files** (`FilePreview`): the first 9 lines, coloured, 148 dp high, fading out; the whole area opens the preview.
- The pages it is on (hidden when that is only this page), "You're here"; "On these and other pages" when some can't be
  opened. On none: since when, who sees it, and Keep while it is warned about.
- Actions, 48 dp: Rename (if allowed) · Copy · Show in Files · Remove from this page (chips in editable text) · Delete
  file (on Files, if allowed) · **Download**, or **Try again** for an upload that failed.

## The preview

- Dialog up to 920 × 680 dp, full-screen on phones: name, "Type · size · N lines", Wrap lines, Copy all, Download, Close.
- Line numbers; only visible rows are laid out. ↑ ↓, Page Up/Down, Home and End scroll, Esc closes.
- Colours as in code blocks. Longer than `CodeHighlighting.MAX_LENGTH`: in windows cut at line starts between tokens, so
  the result is that of one scan. CSS, LaTeX and texts without such a line start stay plain then. Lines over 2,000
  characters go on in unnumbered rows.

## Adding

- **`/file`**, also in the + menu of the docked bar: a 336 dp menu at the caret with a search field. Rows (files.md §7):
  nothing typed: "Upload from this device…", Recent files (8); a good match: Files, Other matches, "Upload as “…”…";
  otherwise "Upload as “…”…" first. Enter takes the first row, ↑ ↓ move, Esc goes back to the text. "Upload as" keeps the
  picked file's ending. Files still uploading aren't offered.
- **Paste** puts files at the caret, **drop** into a paragraph of its own where it was dropped. Pictures Hiki draws become
  image blocks as before (in table cells and embeds: chips); everything else a chip. Several files at once work.
- Over 20 MB: "File is too big" with "Choose another file" after a picker, OK after paste or drop. The other files go in.
  Empty files: a snackbar.

## The Files page

- Sidebar header "Files" under "Types", a "Files" item in the collapsed rail, the palette's "Files: Open" and "Files:
  Upload". It is part of back and forward. Hidden in link sessions.
- Title, "12 files, 34.5 MB", **Upload** (if allowed); the whole page takes drops (2 dp `primary` outline).
- **Warning** (files.md §5) while files are on no page: how many, how much, **Review** → filter "Not on a page".
- 48 dp search field (name, type, person, page), filter group All · Documents · Images · Other · Not on a page, order menu
  Newest · Largest · Name.
- Rows of at least 72 dp: tile, name, "size · person, day", pages (a 200 dp column from 621 dp content width, else in the
  second line; a warned file's comes first there, in `error`), ⋮: Download · Rename · Copy · Keep · Delete…, only what is
  allowed. A click opens the details.
- Files on their way are listed first with their state, Try again and Remove.
- **Delete file?** names the pages where the chip stays as deleted, saved versions, and that it can't be undone.
- No files · no match · loading · "You're offline" and "The files couldn't be loaded" with Try again.

## Inbox

`files-unused`, in a group "Files" with the type's icon as avatar: "**name** hasn't been on any page for a week", Delete (asks first) · Keep · Show in Files (switches the
workspace if needed and searches Files for the name).

## Differences from the mockup

- The upload has no percentage: `PageFiles.uploads` doesn't tell the progress.
- Pictures show the type icon on Files, not a thumbnail: chips' pictures have no small variant to load.
- The filter's selected segment is `secondary`, like the app's other connected groups; the order is a menu.
- The Inbox item names neither the size nor the last page: `CheckFacts` doesn't have them.
