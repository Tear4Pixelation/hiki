# Administration (server `/admin` and organization settings): UI spec

> Status: mockup approved by the user 2026-11-16 ("this looks good"). **Reference HTML: `Protiki/admin/admin.html`**, a frozen copy of `mockups/admin.html`, which is served on 18733 and may keep changing. Open it in a browser. Its defaults are the approved design: pane variant **A**, system theme. This document is the contract on the hiki side; where it and the HTML disagree, this document wins. Backend: [accounts.md](accounts.md) A30–A34, plus "UI-facing API" (sections "Server admin panel", "Organization settings", "Members").

> **Delivery:** the server admin panel stays **served HTML**, rendered by the server (A31), but it must look exactly like the app: Material 3 Expressive, Inter, the app's colour tokens in light and dark. The organization screens (A32) are app screens over the JSON API in the same frame. **Decided (the user, 2026-11-16):** `/admin` runs **one first-party script**, a static file served by the Hiki server itself under `/admin/` and allowed in the CSP by its hash (no inline scripts, no third-party scripts, no `eval`). It drives menus, dialogs, overlay scrollbars and live filtering exactly as in the mockup. Every action still works as a plain form post when the script fails to load (progressive enhancement), and the server never trusts the script: it checks CSRF tokens, re-authentication and permissions on every request.

> **Approximations in the mockup.** Menus: in the app, `HikiMenu` (ui-sidebar.md "Menus"); in served HTML, as close to it as CSS allows. Still to check against m3.material.io before implementation: the corners of the connected list (16/4, pill when selected), the connected button group, and the switch.

## Frame

- A desktop-settings layout. On the left a **sidebar** of grouped areas; on the right a **content pane**.
- Window background `surfaceContainer`.
- **Sidebar:** 304 dp wide, padding 12 dp horizontal, 12 dp top, 16 dp bottom. From top to bottom:
  - **Scope switcher**, 56 dp:
    - a 40 dp square avatar with 12 dp corners: `primaryContainer` for the server, `tertiaryContainer` for an organization;
    - a name (16 sp medium) and a subtitle (12 sp, `onSurfaceVariant`): "Hiki server · Server administration" or "<Org> · Organization · Owner";
    - an `unfold_more` icon;
    - it opens a vibrant menu listing the server and every organization where the user is Owner or Admin.
  - **Search field:** "Search settings", 48 dp, fully round, `surfaceContainerHighest`. It filters the area list by label and group; Enter opens the first match; Ctrl+F focuses it.
  - **Groups:**
    - group headers as in ui-sidebar.md: 14 sp medium, `onSurfaceVariant`, padding 16 dp start, 16 dp top, 6 dp bottom;
    - items as a **connected list** (below), 48 dp, with a 20 dp icon and a 14 sp medium label;
    - an optional trailing badge: `error` for things to act on (pending sign-ups), a soft badge for warnings.
  - **Footer:** the server's host and version (12 sp), and a close button back to the workspace.
- **Content pane:**
  - a raised container with 28 dp corners and 8 dp margin on the top, end and bottom;
  - content max width 920 dp, padding 32 dp top and 40 dp horizontal;
  - page title 32/40 sp SemiBold, subtitle 14 sp `onSurfaceVariant`, page actions at the trailing end;
  - detail pages have a breadcrumb above the title (for example "Users ›").
  - **Tones (variant A, approved):**

    | | Light | Dark |
    |---|---|---|
    | Pane | `surfaceContainerLowest` | `surfaceContainerHigh` |
    | Items inside the pane | `surfaceContainerLow` | `surfaceContainerHighest` |
    | Sidebar items | `surfaceBright` | `surfaceBright` |

    (Not chosen: B, a higher tonal pane on a `surface` window; C, an elevated `surface` pane with level 1 shadow.)
- **Narrow windows (< 760 dp):** list first, as on a phone. The sidebar fills the width; picking an area shows the pane full screen with a back arrow. No horizontal scrolling.

## Connected list

Used for sidebar items and every list in the pane.

- Items are separate surfaces with a **2 dp gap** and no dividers.
- Corners: **16 dp** at the outer ends of a group, **4 dp** between items.
- Hover: corners go to 12 dp and the `onSurface` state layer shows at 8 %.
- Selected (sidebar): `secondaryContainer` / `onSecondaryContainer`, fully round, filled icon.
- Corners animate with `fastSpatialSpec()`, colours with `fastEffectsSpec()`.
- **Pane items:**
  - min 56 dp (72 dp for two-line rows with a 40 dp leading avatar or icon), padding 16 dp;
  - headline 16 sp, supporting text 14 sp `onSurfaceVariant`, which **wraps** (no ellipsis);
  - trailing: a switch, a button, metadata (12 sp) or a chevron;
  - whole rows are clickable where they lead somewhere.
- Tags (role, status, 2FA, audience) are 24 dp, 8 dp corners, 12 sp medium. Tonal colours:
  - `primaryContainer`: server admin;
  - `tertiaryContainer`: guest, link;
  - `errorContainer`: disabled, in trash;
  - a warning container: pending, public, later;
  - a success container: 2FA on, backup OK.

## Scrollbars

- **No reserved space**: the native scrollbars are hidden.
- A 6 dp, fully round **overlay thumb**: `outline`, or `onSurfaceVariant` while hovered or dragged.
- It shows while the pointer is over the scroll area, while scrolling and while dragging; it fades out 600 ms later with `fastEffectsSpec()`. It is draggable.
- **Sidebar:** flush against the sidebar's trailing edge, inside its 12 dp padding. Items keep 12 dp on both sides (symmetric) and the thumb never covers them (user, 2026-11-16).
- **Pane:** 4 dp from the pane's trailing edge, 20 dp from its top and bottom, over the content.

## Components

- **Buttons:** 40 dp, fully round; when pressed the shape morphs to 8 dp corners. The page's main action is filled; the secondary is tonal; quiet ones are outlined or text; destructive ones `errorContainer`.
- **Switch:** M3, 52 × 32 dp, with a check icon when on.
- **Connected button group** for small exclusive choices (Require 2FA for, backup time, link lifetime, workspaces per user):
  - 40 dp, 2 dp gaps, 8 dp inner corners;
  - the selected button is fully round, in `secondary`.
- **Filter chips:** 32 dp, 8 dp corners, with a check when selected.
- **Search field** in toolbars: 40 dp, fully round.
- **Stat tiles:**
  - 20 dp corners, pane item tone;
  - a label (12 sp medium, icon) and a value (28/36 sp SemiBold);
  - optionally a 4 dp progress bar and a supporting line.
- **Banners:** 16 dp corners, connected like the list, used on Overview:
  - warning tone: admins without 2FA;
  - `secondaryContainer`: pending sign-ups;
  - each has a trailing text button "Review".
- **Dialogs:** follow the app's rule: the confirming action is a FilledTonalButton, others TextButton; destructive confirmations use `errorContainer`.
- **Snackbar:** after every change, with Undo where it is reversible (revoke a link, role changes, settings).
- **Menus:** the vibrant M3 Expressive vertical menu (ui-sidebar.md "Menus"). Items with a supporting line grow beyond 44 dp. Escape always closes in one press.

## Re-authentication

- **Dangerous actions** first show "Confirm it's you": password, plus an authenticator code if enrolled. After that, nothing asks again for 10 minutes (A31, `recentAuthAt`).
- **The dangerous actions:**
  - make or remove a server admin;
  - reset 2FA, create a reset link;
  - delete a user, an organization or a workspace;
  - revoke all public links;
  - change the 2FA requirement, public links or open sign-up;
  - download or restore a backup;
  - purge;
  - move a workspace into an organization.
- Irreversible ones then show a second, destructive confirmation.

## Server scope (A31; server admins only, everyone else 404)

**Server admins never see page titles or text** (A30): pages appear as ids, counts and workspace names.

| Group | Area | Shows | Actions |
|---|---|---|---|
| — | **Overview** | Warnings (banners); health tiles: RSS, disk free, live sockets, live replicas, last backup, databases; "Sync since start" from `SyncService.health()`; "At a glance" rows linking to areas | — |
| People | **Users** | Search; chips All, Admins, No 2FA, Disabled, Pending; rows: avatar, name, tags, @username, workspaces, organizations, 2FA tag, last sign-in | Create account (setup link), Invite |
| | **User detail** | Profile header (72 dp avatar with 24 dp corners, tags) | **Account:** server-admin switch (disabled for the last admin), display name, 2FA (Reset), password (Create reset link, shown once in a copy row). **Workspaces and reach:** per workspace, role, source (Personal / Direct / via org) and counts by level with a reach bar (Full / Edit / View), guest access by page grants (`adminReachOf`). **Sessions** with revoke and "Sign out everywhere". **Danger zone:** disable/enable, delete (not yourself, not the last admin) |
| | **Invites & sign-up** | Switches: open sign-up, approval first, organization and workspace admins may invite. Waiting for approval. Open invites (username or "any", what it joins, creator, expiry) | Approve, Reject; Revoke invite; Invite (dialog: Account Member \| Guest, optional username, Member: an optional workspace as Editor, Guest: remove after; expiry ≤ 30 days → link shown once; a Member joins the server's organization as a Member, no organization checkbox, 2026-12-01) |
| | **Sessions** | Chips All, Browser, App, Link; grouped by user, anonymous link holders last; device, since, last seen, coarse IP (mono) | Revoke; Revoke all of a user |
| Structure | **Organizations** | Switch "Users may create organizations"; rows: owners, members, guests, workspaces, storage | Create; Manage (switches scope if you're an owner); menu: Add an owner (recovery), Delete |
| | **Workspaces** | Owner (user or organization), `orgAccess`, members, guests, pages, size, last activity, id; workspaces in the trash with remaining days | Menu: Back up, Move to organization, Who has access, Move to trash (Undo); in the trash: Restore, Purge now |
| Access | **Access rules** | Allow public links; search indexing; longest link lifetime; users may create organizations; admins may invite; workspaces per user; an info banner on what server admins can't read | Switches and groups (re-auth where listed above) |
| | **Share links** | Page id + workspace, level, audience, password, expiry, creator, last used | Revoke (Undo); Revoke all public |
| | **Who has access** | Person picker; per workspace the role or guest status, counts by level, reach bar | "Why?": explanation dialog (`explainAccess`): role baseline, restrictions, page grants and inheritance, type definitions shared along; ids instead of titles |
| Data | **Backups** | Schedule (switch, time, retention); list: when, kind (Daily / Weekly / Manual / Safety), size, workspaces, checksums; a running backup shows progress | Back up now; Restore from file (validated upload); Download; Restore (dialog: one workspace or the whole server, with what each does; a safety backup first) |
| | **Storage** | Tiles: workspaces, accounts.db, backups, disk free; per workspace size bar | — |
| Security | **Sign-in & 2FA** | **Passwords** (2026-12-01): "Minimum password length" select, 8 (default) / 10 / 12 / 14 / 16 characters, applied on change (Save fallback without script), support line "For members and guest accounts… The admin account always needs at least 12."; Require 2FA for Nobody / Admins / Everyone (stored, enforced later, tagged "Later"); session lifetimes; protection (rate limits, no lockout, re-auth); passkeys and SSO "Later" | Change the requirement |
| | **Audit log** | Category chips (Sign-in, Accounts, Access, Sharing, Sessions, Backups, Settings); action (mono), actor, target, time | Export (later) |
| | **Server logs** | Last 1,000 lines, mono, warnings and errors coloured | Copy |
| Server | **About this server** | Editing: switch "Live editing" (RTC R3 kill switch, `server_settings` `rtc.liveEditing`; disabled with "Off for this server" when `HIKI_RTC_LIVE=off`); version, data directory, server key, CLI commands, uptime | The switch (Undo; audited `settings.changed`) |

## Organization scope (A32; organization Owners and Admins, in the app)

Organization admins read their organization's workspaces, so **titles are shown** here (resolved on the admin's device).

| Group | Area | Shows | Actions |
|---|---|---|---|
| — | **Overview** | Tiles: members, guests, workspaces, public links; recent activity; a note that admins read every workspace ("Admins via <org>") | All events |
| People | **Members** | Rows: avatar, name, "You", @username, workspaces; a role button (Owner / Admin / Member) opening a vibrant menu with role descriptions and "Remove from organization"; the last owner's button disabled | Invite ▾ (a member or a guest; every account that joins is a member, item 14). Every guest row has Make member |
| | **Guests** | Every guest with pages visible and editable per workspace, who added them; switch "Allow guests" | Pages (explanation dialog); Remove (confirms with counts; removes all their grants) |
| Content | **Workspaces** | Rows: members, guests, links, pages; an `orgAccess` button (Open / Closed / Private, with descriptions) | New workspace; menu as in the server scope; "Move a personal workspace in" (re-auth) |
| | **Share links** | As in the server scope, with **page titles** | Revoke; Revoke all public |
| Organization | **Settings** | Name; Allow guests; Allow public links (disabled with "Off for the server" when the server disallows them); Members may create workspaces; Members must use 2FA ("Later", disabled); Danger zone: Delete organization | Rename; switches; Delete (re-auth) |
| | **Audit log** | The organization's events, with titles | Export (later) |

## Keyboard and accessibility

- Ctrl+F focuses "Search settings"; Enter opens the first match.
- Rows that lead somewhere are focusable; Enter or Space activates them.
- Escape closes the topmost menu or dialog in one press.
- Switches have `role="switch"` and `aria-checked`; the selected area has `aria-current="page"`.
