# A full workspace — UI spec

> Status: **approved 2026-11-18** with every recommendation below (alternative **A**, the banner), plus the user's
> snackbar rule for **Ask an admin** ("Decisions" below). Built in the app (`app/.../shell/StorageFullUi.kt`, the sync
> indicator's `SyncIndicator.StorageFull`, the icon upload's `IconProblem.QuotaExceeded`). Frozen reference:
> `Protiki/storage/storage-full.html`. Mockup: `mockups/storage-full.html`
> (http://192.168.0.51:18733/storage-full.html, NetBird http://100.79.14.26:18733/storage-full.html): screens
> "Workspace full", "Image upload" and "Admin: Storage", desktop and phone, light and dark, with a switch between the
> three alternatives for the main notice and **Compare A·B·C** side by side.
>
> Backend (built 2026-11-18): deploy.md §2 "When a workspace is full", accounts.md "Built in M8.10" ("The limit
> switch", "Full workspaces", "The client when full"). The app reads `SyncStatus.storageFull`; an icon upload gets
> `413 {"error":"quotaExceeded"}`.

## Decisions (the user, 2026-11-18)

- **Alternative A** (the banner), not dismissible while full.
- **Members (and workspace admins) only get "Ask an admin"** until trash purging exists ("Empty trash" / delete
  forever, open question 1). "Free up space" is behind `FREE_UP_SPACE_AVAILABLE` (false) in `StorageFullUi.kt`; it is
  offered, to members and server admins, once the purge ships. Server admins meanwhile get **Make room** only, guests
  **Details** only.
- **Make room** opens `/admin/storage` in the browser (no admin API, no in-app dialog yet).
- **Ask an admin copies a message** ("Ontic Labs on hiki.onticlabs.io is full; could you raise its storage limit?") to
  the clipboard, with no dialog, and shows the standard M3 snackbar **"Message for an admin copied. No admin has been
  notified — send it to one yourself"** (no action). **Snackbar rule:** a copy that stands in for notifying someone
  says in its snackbar that nobody was notified, so the user doesn't wait for an answer that won't come.
- **Upload image** stays enabled when the app knows the workspace is full: try, then the inline error.
- **`cloud_off` in `error`** is the full state's symbol (no new icon).
- **Non-delete edits stay refused while full** (shorter text edits and restores included).
- Built 2026-11-18 (follow-up): the account menu's **Workspace full** status item and the account row's `cloud_off`
  in `error` (`SyncOverview.WorkspaceFull` → `IdentityStatus.WorkspaceFull`), and the details dialog's **Storage** row
  from `GET /api/v1/w/{id}/storage` (`WorkspaceStorage`: usage, quota, limit switch). **Who gets the numbers:** only
  callers who see everything in the workspace — its **Admins** (Full everywhere, never restricted, ResolveAccess) and
  **server admins** (who see them in `/admin/storage` anyway); other members 403, guests and outsiders 404, so members
  and guests never get a Storage row. Workspace admins see the row too (an extension of "server admins only" above,
  since nothing hidden leaks to them). Format: "1.02 GB of 1 GB"; own No limit "88 MB · No limit"; limits off usage only.

## What the user has to know

A workspace is **full** when its usage reaches its storage quota (1 GB by default; the server admin sets the default,
each workspace's own quota or **No limit**, or turns limits off). Then:

- **Changes stay on the device.** Everything the user does still works and is saved locally; it syncs by itself once
  there's room (within 5 minutes of an admin raising the limit, at once after "Try again").
- **Deleting still syncs.** Deletes reach the server and the other devices (the app pushes them ahead of the waiting
  changes where that can't change anything). Restores, renames, moves and new content wait.
- **Deleting doesn't free space yet.** Deleted pages go to the trash and still count until the trash is emptied
  (open question 1).
- **Uploads are refused** (the workspace icon): an inline error, the chosen image kept.
- **Nobody learns sizes they can't see.** The server's refusal names no size. Server admins see the real usage; others
  see only estimates of the pages on their device.

## The notice (three alternatives)

Common to all three:

- **The sync indicator** (ui-sync.md, the content top bar) gets a new state **Workspace full**: `cloud_off` in `error`
  (the same symbol as Offline, since changes wait on the device; `error` because it won't fix itself). Tooltip: "Ontic
  Labs is full: changes are kept on this device". The account row's trailing status icon (ui-app-identity.md) shows it
  too, and the account menu's Status group shows **Workspace full** · "4 changes waiting on this device".
- **Clicking** either opens the **details dialog** (ui-sync.md's, title "Workspace full"): "Ontic Labs has reached its
  storage limit. Your 4 changes stay on this device and sync once there's room. Deleting still syncs.", then Server,
  Last synced, Waiting to sync, and (server admins only) **Storage** "1.02 GB of 1 GB". Buttons: the role's actions as
  text buttons, **Done** (tonal).
- **Buttons are vertically centred in the notice's surface** (the user, 2026-11-18): the banner, the sidebar card, the
  snackbars and the inline upload error lay out as one row with the buttons centred (equal space above and below the
  button row, equal padding at the top and bottom of the surface). Where two actions don't fit beside the text (phones),
  they stack in a column that is itself centred. The mockup checks this in every state at 1440 and 412 wide.

| | A · Banner | B · Chip | C · Sidebar card |
|---|---|---|---|
| Where | top of the content pane, under the top bar, every page | a chip "Workspace full" before the sync icon; a one-time snackbar "Ontic Labs is full. Changes stay on this device." with **Details** | a card above the account row (desktop); on phones at the top of the page |
| Look | `errorContainer`, 16 dp corners, `cloud_off` 24 dp, title "Ontic Labs is full" (16/24 medium) and the sentence; the actions as text buttons at the end, centred vertically (phones: stacked, centred) | `errorContainer` chip, 8 dp corners, `error` icon filled | `surfaceContainerHighest` card, `cloud_off` in `error`, "4 changes waiting on this device", the usage bar for server admins; the main action on the right, centred vertically |
| Strength | can't be missed; actions in place | calm; easy to overlook while changes pile up | calm and always in reach on desktop; on phones it is a banner after all |

**Recommendation: A.** Being full blocks everyone's work from syncing, and changes pile up on the device; the user
should see that while it lasts, on every device. The banner is not dismissible while full (it leaves by itself when
there's room); on phones it sits under the top app bar and scrolls away with the page. B is the fallback if A feels
too loud in daily use.

## Roles

| | Member (and workspace admin) | Server admin | Guest |
|---|---|---|---|
| Notice text | "Your 4 changes stay on this device and sync once there's room. Deleting still syncs." | same | "Your 4 changes stay on this device and sync once there's room." |
| Actions | **Ask an admin** (later also **Free up space**) | **Make room** (later also **Free up space**) | **Details** only |
| Usage shown | no (estimates of their own pages in Free up space) | "1.02 GB of 1 GB" | no |

Workspace admins can't change quotas (only server admins can), so they get the members' actions.

### Free up space (dialog; full-screen dialog on phones)

- "Sizes are what this device holds of pages you can see. Deleted pages free space once they're removed from the trash."
- **Largest pages**: the device's largest pages the user can see (size estimate, blocks, subpages), each with a delete
  icon button ("Move Research archive to the trash"); a deleted row shows "In the trash" and **Restore**.
- **Trash**: "12 pages · Kept 30 days, then removed", **Empty trash** (text; a confirmation dialog, not drawn) for
  those who may empty it. **Needs the purge** (open question 1).
- **Done** (tonal).

### Ask an admin (as built: copy and snackbar)

The button copies "Ontic Labs on hiki.onticlabs.io is full; could you raise its storage limit?" and shows the snackbar
"Message for an admin copied. No admin has been notified — send it to one yourself" (see Decisions). The mockup's
dialog listing the server admins is not built (the client has no list of server admins); it may come back with
notifications.

### Make room (server admins; dialog — later; for now `/admin/storage` in the browser)

"Uses 1.02 GB of 1 GB. Pick a larger limit for this workspace:" a button group **1 GB | 5 GB | 20 GB | No limit**,
then "Limits for the whole server are in Administration › Storage, where they can also be turned off." (a link).
**Cancel** (text), **Save** (tonal) → snackbar "Ontic Labs can now use 5 GB. Waiting changes sync in a moment".

## Image upload refused (Settings › General › Icon)

The existing image errors (ui-app-identity.md §3) are **one inline error line under the Icon group** (`error`, the
`error` icon 18 dp, 12/16). The quota refusal joins them:

- workspace admins (only they upload the icon): "Ontic Labs is full, so the image can't be uploaded. Ask a server admin
  to make room." (as built; "Free up space or ask a server admin." once Free up space ships)
- server admins: "Ontic Labs is full, so the image can't be uploaded." with a **Make room** link-button at the end of
  the line, centred vertically on it (the line has equal padding above and below).
- too large: "That file is 2.4 MB. Use an image up to 1 MB" (unchanged); not an image: "Use a PNG, JPEG or WebP image
  (that was an SVG)" (unchanged).

On the quota refusal the **crop stays open** (Cancel / Use image), so the same image can be sent again once there's
room. No supporting text under the fields otherwise. Removing the icon always works (it isn't an upload).

## Admin panel: /admin/storage (built)

- **Quota** section: the switch row **Storage limits** ("A full workspace takes no new content or uploads; deleting
  still works, and its members keep their changes on their devices." / off: "Off: no workspace is refused for its
  size. Usage is still shown."), undoable like every setting. Then **Default quota per workspace** (250 MB | 1 GB |
  5 GB | 20 GB; disabled while limits are off).
- Each workspace row: usage bar (red when full), "1.02 GB of 1 GB", a **Full** tag; with limits off "1.02 GB" only;
  with its own No limit "88 MB · no limit". The row menu: **Default (1 GB)**, 250 MB, 1 GB, 5 GB, 20 GB, **No limit**.
- Built as specified except the **Full** tag (the panel says "· full" in the row's supporting line) and the hint line.

## Open questions and recommendations

1. **Deleting doesn't free space.** Deletes are soft (the trash); `page.purge` after 30 days is designed but not built,
   and there is no "Empty trash". So today "Free up space" can't actually free space, and a full workspace needs an
   admin. **Recommendation:** build "Empty trash" / delete forever (a purge command that a full workspace accepts), then
   ship "Free up space"; until then show members only **Ask an admin**. **Built 2026-11-18:** "Delete forever" and
   "Empty trash" (`page.purge`, accounts.md "Trash purging"; a full workspace takes it, usage drops at once); "Free up
   space" is shown and opens the trash for now.
2. **Make room in the app** needs an admin API for quotas (the panel is HTML forms). **Recommendation:** first version
   opens `/admin/storage` in the browser (no new API); an in-app dialog later.
3. **Ask an admin:** copy a message, or notify the admins in Hiki/by mail? **Recommendation:** copy now; notifications
   when Hiki has them.
4. **Sizes for members** in Free up space are estimates from the device, of pages they can see. Fine, or no sizes at
   all for non-admins? **Recommendation:** keep the estimates (nothing hidden leaks).
5. **Disable "Upload image" up front** when the app already knows the workspace is full? **Recommendation:** no; try,
   and show the inline error (the state may be minutes old, an admin may have made room).
6. **The grace** above the quota for deletes: 1 % (at least 1 MB). Enough?
7. **Symbol:** `cloud_off` in `error` (no new icon), or a distinct one such as `cloud_alert` / `hard_drive`?
   **Recommendation:** `cloud_off`, since the effect is the same as offline: changes wait on the device.
8. **Shorter text edits when full** are refused (a new value; the server can't tell cheaply that it's smaller), as are
   restores. Keep it that strict? **Recommendation:** yes; it keeps the rule simple and the quota firm.
