# Files of any type

> Status: **built 2026-12-24** (branch `file-uploads`, not merged or released; server schema 28, client
> schema 22). The mockup is approved
> ([Protiki/files/files.html](../../Protiki/files/files.html)); the UI's spec is [ui-files.md](ui-files.md). Pictures in
> pages are [images.md](images.md); this page widens the same store to every type and changes images.md §7 (nothing is
> deleted automatically any more). KDoc is the reference for signatures.

## 1. What it is

Any file up to 20 MB can be put into a page as a **chip**, uploaded on the workspace's **Files** page, and reused from
there with `/file`. The name belongs to the file: renaming changes it everywhere.

## 2. Limits and names (core, `io.hiki.core.files`)

- `FileRules.MAX_UPLOAD_BYTES` = 20 000 000. Any type. `FileRules.check` also says whether the bytes are a **safe
  image** (`ImageRules`): only those are ever drawn. A refused SVG or an oversized picture is still a file, stored as
  `application/octet-stream`. Pictures inserted *as pictures* keep the 10 MB rule and the downscale dialog.
- `FileNames.clean` runs on the client and again on the server: last path segment, no control characters, no invisible
  direction marks, no characters a file system refuses, at most 200 long with the ending kept.
- `FileType` (icon, word, filter group) comes from the ending. It is a hint and never decides how bytes are served.

## 3. In a page

`[name](hiki:file/<id>)`, inline and atomic (`InlineStyle.File`, `FileLinkSyntax`). The label is a snapshot; chips show
the current name. `![…](hiki:file/<id>)` stays an image. `FileReferences.idsIn` finds both. No operation or
`OPS_VERSION` change: a chip is block text; an older app shows the Markdown.

Copying a chip to another page puts the file on that page too. Whoever can edit a page and see a file can do this, just
as they could download and upload it again.

## 4. Rights (decided 2026-12-24)

A file has a **home**: the page it was uploaded on, or **Files**. `FileAccess` is the one rule set; the server applies
it, the app only shows `mayRename` / `mayDelete`.

| | on at least one page | on no page |
|---|---|---|
| **See, download** | View on a page it is on, or on its home | View on its home, its uploader, workspace Full |
| **Rename** | Edit on **every** page it is on | its uploader, workspace Full |
| **Delete** | Full on **every** page it is on | its uploader, workspace Full |

- *Workspace Full*: the workspace's Admins. They also pass every "every page" test.
- Home **Files** is visible to every member of the workspace (any role). Guests, who only have single pages, open Files
  too and see the files their pages give them. Link holders have no Files page and keep only the page routes.
- Uploading: Edit on the page; on Files, a workspace role of Editor or higher.
- "On a page": a live block of a page, including a page in the trash (restoring it must bring the file back). A deleted
  block doesn't count. A page the person can't open counts for "every page"; the answer says only `onOtherPages`.
- Home page purged: the home is gone; on no page, its uploader and Admins remain.
- A page moved to another workspace takes along the files it is on, with names. Home: the page it moved with, else the
  first moved page the file is on. A move keeps the uploader, a copy is the copying person's. The source's file goes
  after a move when nothing there names it any more, unless it was uploaded on Files or on a page that stays.
- Everything not visible is 404 `notFound`, the same as a file that doesn't exist.

**Deleting** removes the bytes and variants for good, in saved versions too. The row stays as a tombstone (`state =
deleted`, name kept) so chips show struck through and the id can't be uploaded again (410 `fileDeleted`). There is no
trash for files; the dialog says so.

## 5. Files on no page (decided 2026-12-24)

**Nothing is deleted automatically, neither files nor pictures.** This replaces images.md §7. The collector keeps
tracking `unreferenced_since` and still removes *pending* rows without bytes that nothing names. Emptying the trash of a
full workspace doesn't delete files either: the workspace-full message points to Files.

After 7 days on no page (`FileRules.UNUSED_AFTER_DAYS`; not while a saved version shows the file):

- the **uploader** gets one Inbox item (`NotificationKind.FileCheck`, check `files-unused`, subject
  `CheckNames.fileSubject`, key `check:files-unused:<ws>/<id>`) with Delete, Keep and Show in Files. It is retracted
  when the file is on a page again, kept or deleted;
- **everyone who may delete it** sees it in the Files page's warning (`FileEntry.warn`).

"Keep" silences both for everyone for 90 days; whoever may delete the file may keep it. Uploaders who can no longer see
the file get no item, and nobody gets one for files of agents, link holders and removed accounts. `CheckFacts.subjectName` carries the file name; the title is checked against access at read time.
A file uploaded on Files and never used counts from its upload. Existing unreferenced pictures start counting at the
upgrade, so nobody gets a flood of old ones on day one.

## 6. Wire (`FileApi`, all under `/api/v1/w/{workspaceId}`)

| Route | Answer |
|---|---|
| `PUT files/{id}[?page=]`, `Hiki-File-Nonce`, `Hiki-File-Name` (hex of UTF-8) | 201/200 `FileInfo`; 400 `fileIdMismatch`; 410 `fileDeleted`; 413 `fileTooLarge` / `quotaExceeded`; 403 `readOnly` |
| `GET files/{id}[?page=][&width=]` | the bytes; always `attachment` with the current name (RFC 6266 `filename*`), `nosniff`, sandboxed CSP; the type is an image's or `application/octet-stream` |
| `GET files/{id}/info[?page=]` | `FileInfo`, also `deleted` with its name for a page that still has the chip |
| `GET files` | `FileList` |
| `POST files/names` `FileNamesRequest` | `FileNamesAnswer`: only files the page references |
| `POST files/{id}/rename` `RenameFile` | `FileEntry`; 422 `fileNameInvalid`; 403 `fileForbidden` |
| `POST files/{id}/keep` | `FileEntry` |
| `DELETE files/{id}` | 204; 403 `fileForbidden`; 404 |

Without `?page=` the rights of §4 decide. Re-uploading an id keeps its first name, home and uploader. All answers go
through `DeviceGate`; `files`, `rename`, `keep` and `DELETE` are closed to link sessions. A cached body carries no name
of its own on the client: downloads use the current name.

Renames and deletes reach open apps with an additive socket nudge (`{"files":{"workspaceId":…}}`, "files changed", no
ids; older apps ignore it) after which they refresh the names they show; without it, on opening a page or Files. Only
people who see one of the changed files are nudged.

## 7. `/file`

Search matches with `FileSearch.match`: *good* when every typed word starts a word of the name, *weak* when the words are
only inside the name or in the type, the uploader or a page title. Enter takes the first row:

| Typed | Rows |
|---|---|
| nothing | **Upload from this device…**, then recent files |
| good matches | files, other matches, **Upload as "…"** last |
| none or only weak | **Upload as "…"** first, then other matches |

"Upload as" gives the picked file the typed name and keeps its own ending (`FileNames.uploadAs`).

## 8. The app's seam

`WorkspaceFiles` (storage), next to `PageFiles`: `add`, `known`, `refresh`, `list`, `reload`, `bytes`, `rename`, `keep`,
`delete`. Upload states stay in `PageFiles.uploads`; retry and discard too. `ClientFiles` implements both;
`InMemoryWorkspaceFiles` is for previews and tests.

On the device (client schema 22): `local_files.name` for uploads on their way, `known_files` for the last known name,
size and state of each chip seen. A deleted file's bytes leave the device as soon as the names, the list or a download
say so; a list also drops cached files it doesn't name. An access purge (A21) removes the names and bytes no remaining
block names, but never an upload still on its way, also one to Files that no page names. Link sessions, which can't use
`files/names`, ask `info` file by file.

Previews: `FilePreview.of` (strict UTF-8, up to 2 MB, language from the ending).

## 9. Elsewhere

- **Export** (Markdown, HTML, PDF) and **published pages**: the chip's current name as plain text; the file isn't
  included. A published page never links to a file.
- **MCP**: agents read chips as Markdown. Tools for files are not part of this.
- **Local mode**: one person, Admin of everything.
