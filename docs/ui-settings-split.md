# Settings split: your Settings and Workspace settings — UI spec

> Status: **Approved 2026-11-28, all ★** (every recommendation in §3 taken). Phase 2 built on branch `settings-split`.
> Roadmap item "Separate Workspace and Client/Account Settings" (Change, Medium). **Mockup: `mockups/settings-split.html`**,
> frozen reference copy of the approved mockup: `Protiki/settings-split/settings-split.html`. Where the mockup and this
> document disagree, this document wins.
>
> **Phase 2 notes (as built):** Menu colours and Inline comments kept their keys (`ui.colorStyle`, `comments.inline`);
> every workspace's local settings already lived in the same device store, so `DevicePreferences` reads the stored value
> as it is (no migration step) and the per-workspace in-memory copies are gone. "Settings: Agents" in the palette shows
> for hosted accounts (the agents API is only probed while the dialog is open).
>
> **Builds on** (nothing approved there changes unless this document says so):
> [ui-settings.md](ui-settings.md) (the dialog frame, rows, search, phone flow, every setting's control and storage),
> [ui-app-identity.md](ui-app-identity.md) (switcher, account menu, workspace General page),
> [ui-groups.md](ui-groups.md) / [ui-agents.md](ui-agents.md) (Members & Groups, Who has access, Agents allowed, Account → Agents),
> [publish.md](publish.md) §1 ("Allow publishing"), [ui-storage.md](ui-storage.md) (who sees storage numbers),
> [ui-admin.md](ui-admin.md) (`/admin` server scope, organization scope), [comments.md](comments.md) §3 (Inline comments).

## The user's request

"The current settings are hugely confusing. It isn't clear why the workspace settings also shows personal settings and
vice versa. They should be split in two."

**Why it is confusing today:** one dialog (`SettingsDialog`) has three sidebar groups: *the workspace's name* (General,
Members & Groups), **Account** (the server's name, Agents, Servers and accounts) and **App** (Appearance, Editing, About).
"Workspace settings" in the switcher and "Settings" in the account menu open **the same dialog** at different pages, so
both look like "everything". Two further mix-ups: the **Account** group's main page is titled with the *server's* name
("Ontic cloud"), and **App** pages mix device-only rows with rows that follow the account, without saying which.

---

## 1. Inventory: every setting today, and where it belongs

**Scope:** **Device** = this device/app only, never synced. **Account** = mine, follows my account to every device
(built TEMPORARY as device storage until `/api/v1/me/preferences` exists, ui-settings.md §8). **Workspace** = the open
workspace, for everyone in it. **Server admin** = stays in `/admin` (browser) or the organization settings.

**Who:** *Anyone* = whoever uses the app; *Me* = the signed-in account holder; *WS Admin* = workspace Admins (incl.
implicit "Admin via <org>" and a personal workspace's owner); *Members* = Admin, Editor, Viewer of the workspace (not
page guests); *Server admin*, *Org Owner/Admin* as in accounts.md.

| # | Setting (row headline) | Today: page → section | Stored | Belongs to | Sees | Changes |
|---|---|---|---|---|---|---|
| 1 | Theme | App → Appearance → Theme and colour | Device | **Device** | Anyone | Anyone |
| 2 | Wallpaper colours (Android 12+) | Appearance → Theme and colour | Device | **Device** | Anyone | Anyone |
| 3 | Menu colours | Appearance → Theme and colour | **per workspace** on this device (`ui.colorStyle` in the workspace's local settings) | **Device** (move the key to `DevicePreferences`; today it changes when you switch workspace) | Anyone | Anyone |
| 4 | Font theme (+ custom theme) | Appearance → Font theme | Account (custom theme: Device) | **Account** | Me | Me |
| 5 | Text size | Appearance → Text and layout | Device | **Device** | Anyone | Anyone |
| 6 | Interface scale | Appearance → Text and layout | Device | **Device** | Anyone | Anyone |
| 7 | Animations | Appearance → Motion | Device | **Device** | Anyone | Anyone |
| 8 | Page width (default) | App → Editing → Pages | Account (TEMP device) | **Account** | Me | Me |
| 9 | Smart quotes and dashes | Editing → Typing | Account | **Account** | Me | Me |
| 10 | Close brackets and quotes | Editing → Typing | Account | **Account** | Me | Me |
| 11 | Slash and link menus | Editing → Typing | Account | **Account** | Me | Me |
| 12 | Spelling, Grammar, Keyboard autocorrect (languages, words, rules: Account) | Spelling, its own page ([ui-spelling.md](ui-spelling.md)) | Device | **Device** | Anyone | Anyone |
| 13 | Tab width | Editing → Code blocks | Account | **Account** | Me | Me |
| 14 | Ligatures | Editing → Code blocks | Account | **Account** | Me | Me |
| 15 | Date format | Editing → Dates and times | Account | **Account** | Me | Me |
| 16 | Time format | Editing → Dates and times | Account | **Account** | Me | Me |
| 17 | Show others when I'm on a page | Editing → (presence) | Account | **Account** (a privacy choice, not an editing one) | Me | Me |
| 18 | Inline comments: Beside the text / Icons only | *not in Settings*; the sidebar's ⋮ menu | Device | **Device** | Anyone | Anyone |
| 19 | Your account (name, @username, tags) | Account → *server name* → Your account | Server | **Account** | Me | Me (in the browser) |
| 20 | Password · Two-step verification · Recovery codes | *server* → Account & security | Server | **Account** | Me | Me (in the browser) |
| 21 | Your devices (sessions, sign out others) | *server* → Your devices | Server | **Account** | Me | Me |
| 22 | Server identity · Version · Sync | *server* → Server | Server / device | **Account** (the server this account lives on) | Me | — |
| 23 | Sign out · Remove from this device | *server* → On this device | Device | **Account** (on this device) | Me | Me |
| 24 | Server administration (link to `/admin`) | *server* → Administration | — | **Server admin** (link stays in my account) | Server admin | Server admin |
| 25 | Organization settings (link, e.g. "Ontic") | *server* → Administration | — | **Org admin** (link) | Org Owner/Admin | Org Owner/Admin |
| 26 | Agents (list, keys, May read my inbox) | Account → Agents | Server | **Account** | Me | Me |
| 27 | Servers and accounts (desktop, Android) | Account → Servers and accounts | Device | **Device** (which accounts this device holds) | Anyone | Anyone |
| 28 | About Hiki (version, shortcuts, licences, data on this device) | App → About | — | **Device** | Anyone | — |
| 29 | Workspace name | *workspace* → General | Workspace | **Workspace** | Members | WS Admin |
| 30 | Workspace icon | *workspace* → General | Workspace | **Workspace** | Members | WS Admin |
| 31 | Agents allowed | *workspace* → General → Agents | Workspace | **Workspace** | Members | WS Admin |
| 32 | Allow publishing | *workspace* → General | Workspace (also server and org level) | **Workspace** | Members | WS Admin (disabled when server or org says no) |
| 33 | Members & Groups / Who has access (roles, May add agents, groups, invite links, blocked, guests) | *workspace* → Members & Groups | Workspace | **Workspace** | Members (guests, links, blocked: WS Admin only) | WS Admin |
| 34 | Storage used ("1.02 GB of 1 GB") | *not in Settings*; only the full-workspace notice | Server | **Workspace** | WS Admin, Server admin (ui-storage.md) | Server admin (`/admin/storage`) |
| 35 | Server-wide: users, quotas, Allow publishing / public links (server), backups, logs | `/admin` | Server | **Server admin** — unchanged | Server admin | Server admin |
| 36 | Organization: members, guests, Allow guests / public links / publishing (org), workspaces | organization scope (in the app) | Server | **Org admin** — unchanged | Org Owner/Admin | Org Owner/Admin |

Not settings (stay where they are): sidebar width, expanded pages, pinned pages, last page (workspace UI state), the
Export dialog's last choices, tips shown.

## 2. The split

### 2.1 Two dialogs with one look ★

The same frame (ui-settings.md §1: sidebar + raised pane; full screen and list-first on phones) opens as one of two
dialogs that never show each other's pages:

| | **Settings** (yours) | **Workspace settings** |
|---|---|---|
| What | You and this device: Account, Agents, Appearance, Editing, Servers and accounts, About | The open workspace, for everyone in it: General, Members & Groups (Who has access), Sharing |
| Sidebar header | "Settings" (small app title, centred, as today) | "Workspace settings", and under it the **workspace chip**: 24 dp workspace avatar + the name (16 sp medium), 48 dp, on the 16 dp start edge |
| Opens from | Account menu (the user row at the sidebar's foot) → **Settings** · Ctrl+, (⌘, on macOS) · palette | Switcher (workspace button) → **Workspace settings** · Ctrl+Shift+, (desktop) · palette · links (Publish tab's "Publishing is off", a group chip, the storage notice) |
| Opens at | The page last shown in this session, else **Account** (Appearance without an account) | **General**, or the page a link names |
| Icon (menus, palette) | `settings` | `tune` (the General icon today) |

- **The pages keep every approved control** (ui-settings.md §2): this is a reshuffle of where pages live, not a redesign
  of rows.
- **Cross-link:** the last item of each sidebar (after a 16 dp gap, no group label) goes to the other dialog:
  "Workspace settings" with the 20 dp workspace avatar and its name as the support text in Settings; "Your settings"
  with the 20 dp user avatar in Workspace settings. `arrow_forward` trailing. The dialog swaps in place (cross-fade,
  `fastEffectsSpec`); Back on phones returns to the list of the new dialog.
- **Search finds both** ★: matches in the other dialog show after this dialog's own results under the group label
  "In Workspace settings" / "In your settings"; choosing one swaps the dialog and reveals the row (highlight + pulse, as
  today). Without it, "publish" typed in Settings would say "No settings match", the exact confusion we're removing.

### 2.2 Settings (yours): pages and groups

| Group | Item (icon) | Page content |
|---|---|---|
| **Account** · the group label is the account: "Jan · Ontic cloud" | **Account** (`account_circle`; the 20 dp user avatar) | Head: 64 dp avatar, display name, "@jan · Ontic cloud", tags (Server admin, Owner of Ontic). Sections: **Account & security** · "opens in your browser" (#20); **Your devices** (#21); **Privacy** (#17 "Show others when I'm on a page"); **Server** (#22: identity row, Version, Sync); **Administration** (#24, #25; only when it applies); **On this device** (#23) |
| | **Agents** (`smart_toy`) | Unchanged (#26, ui-agents.md §4) |
| **Preferences** | **Appearance** (`palette`) | #1–#7 |
| | **Editing** (`edit_note`) | #8–#16, plus **Comments** section: #18 Inline comments (the same preference as the ⋮ menu's) |
| **This device** (desktop, Android) / **App** (web) | **Servers and accounts** (`switch_account`; not on the web) | #27 |
| | **About Hiki** (`info`) | #28 |
| — | → **Workspace settings** · Ontic Labs | cross-link |

- **Which rows follow the account** ★ (alternative "Section notes"): every section header carries a trailing note,
  12 sp `onSurfaceVariant`: **"On all your devices"** (`cloud`, 14 dp) or **"Only on this device"** (`devices`, 14 dp),
  the pattern the Font theme section already uses. Sections are regrouped so each holds one kind: Appearance → Theme and
  colour (device) · Font theme (account) · Text and layout (device) · Motion (device); Editing → Pages, Typing, Code
  blocks, Dates and times (account) · Spelling, Comments (device).
- **Several accounts on the device:** Settings shows the account **of the open workspace** (its rows, its agents, its
  synced preferences); the group label names it. Other accounts are reached from Servers and accounts (their account
  page, breadcrumb "Servers and accounts ›"), as today.
- **"Account" replaces the server-named item.** The page is the same page as today's §2.2 (This server), retitled with
  your name, with the server shown as a section instead of the title. The Servers and accounts → account page uses the
  same page.

### 2.3 Workspace settings: pages

| Item (icon) | Sections and rows | Sees | Changes |
|---|---|---|---|
| **General** (`tune`) | **Workspace**: Name (segmented field), Icon (as approved). **Storage** (WS Admin and server admins only): "Storage used · 412 MB of 1 GB" with a 4 dp linear bar; at ≥ 90 % `error`, and the row links to Free up space (ui-storage.md). **Organization** (organization workspaces): "Part of Ontic", for org Owners/Admins a link row to the organization settings | Members | WS Admin |
| **Members & Groups** (`group`) / **Who has access** (personal workspace) | Unchanged (ui-groups.md, ui-agents.md §1–2) | Members (guests, invite links, blocked: WS Admin) | WS Admin |
| **Sharing** (`share`) ★ | **Publishing**: Allow publishing (#32); "Public site" link row tagged **Later** (publish.md decision 1). **Agents**: Agents allowed (#31). Later: workspace-level "Allow public links" | Members | WS Admin |
| — | → **Your settings** | cross-link | |

- **Not an admin:** every page is readable; controls are read-only exactly as today: the name is plain text (headline
  "Name", the value as the row's trailing text), icon actions replaced by the `info` tooltip "Only workspace admins can
  change the icon", switches disabled with the support line ending "Only workspace admins can change this.", no Add
  people, no Guests/Invite links/Blocked sections, no Storage section.
- **Page guests** (a workspace only in "Shared with me") have **no Workspace settings**: the switcher item hides, the
  palette command doesn't exist, Ctrl+Shift+, does nothing.
- **Personal workspace:** Members & Groups is "Who has access"; Sharing as above; no Organization section.

### 2.4 Local workspaces ("On this computer", desktop)

- **Workspace settings** has one page, **General** (name, icon: the owner is the Admin, as today), plus a **Sharing**
  section on it with one link row: "Share this workspace" · "Move these pages to a server to share them" tagged
  **Later** (accounts.md "Local mode"). No Members, no Sharing page, no Storage (local mode has no quota). The sidebar
  still shows (General selected, the cross-link), so the dialog looks like every other workspace's.
- **Settings** with a local workspace open: the **Account** group becomes **"On this computer"** with one item,
  **This computer** (`computer`): the local server's page as today (Server: Local tag; On this device: Connect to a
  server). No Agents. Account-following preferences (Font theme, Editing) are stored on the device; their section
  notes read **"On this computer"** (`computer`) instead of "On all your devices".
- **Web app:** no local workspaces; the This device group is labelled **App** and has only About Hiki.

### 2.5 Entry points

| Where | Today | Proposed |
|---|---|---|
| Account menu (user row) | Settings · Ctrl+, | **Settings** · Ctrl+, (unchanged label; now opens only your settings) |
| Workspace switcher | Workspace settings | **Workspace settings** · Ctrl+Shift+, (hidden for Shared-with-me workspaces) |
| Command palette | "Settings: Open" | "Settings: Open" (Ctrl+,) · "Settings: Account" · "Settings: Appearance" · "Settings: Editing" · "Settings: Agents" · "Workspace: Open settings" (Ctrl+Shift+,) · "Workspace: Members & Groups" (or "Who has access") · "Workspace: Sharing". Existing "Appearance: …" scale commands unchanged |
| Ctrl+, | Settings | your Settings; pressed again while Workspace settings is open it swaps to yours |
| Publish tab "Publishing is off" | reveals Allow publishing (General) | reveals Allow publishing on **Workspace settings → Sharing** |
| Group chip, member link | Settings → Members subpage | Workspace settings → Members subpage |
| Storage notice (admins) | `/admin/storage` | also Workspace settings → General → Storage |

### 2.6 Phone (compact)

- Both dialogs are full-screen, list first (ui-settings.md §4). The list screen's title is "Settings" or "Workspace
  settings"; Workspace settings shows the workspace chip under the title, above the search field.
- **Openers:** the modal drawer's user row → account menu → Settings; the drawer's workspace button → switcher →
  Workspace settings. The palette isn't on phones.
- The cross-link is the last list item. System back: page → list → close.

### 2.7 Migration and code notes (for phase 2)

- `SettingsDestination` gains a **scope** (`Personal` / `Workspace`); `SettingsController.open(scope, destination)`;
  `settingsAreas` and `settingEntries` split by scope; search runs over both and tags foreign results.
- `SettingsDestination.Server` becomes the **Account** page (same composable); the item label is "Account".
- `SHOW_PRESENCE` moves from Editing to Account → Privacy; `ALLOW_PUBLISHING` / `AGENTS_ALLOWED` move from
  WorkspaceGeneral to a new `WorkspaceSharing` destination (`AllowPublishingEntry` follows).
- `ui.colorStyle` moves from the workspace's local settings to `DevicePreferences` (read the old key once).
- Inline comments gets a row in Editing → Comments (the same `InlineCommentsPreference`).
- Workspace Storage section reads `GET /api/v1/w/{id}/storage` (built), shown only when it answers.

## 3. Open questions (★ = recommendation; switch them in the mockup's Alternatives panel)

1. **Two dialogs or one?** ★ **A · Two dialogs** (2.1), each with its own title and openers, a cross-link and shared
   search. **B · One dialog with a scope switch**: a connected button group **Workspace | You** under the "Settings"
   title replaces the sidebar groups; both openers open it at their scope. B is fewer moving parts but keeps
   "everything in one box", the thing the user found confusing.
2. **Workspace pages:** ★ **General · Members & Groups · Sharing** (Sharing grows with Public site and public links).
   Alternative: **General · Members & Groups**, with Allow publishing and Agents allowed as sections of General (today's
   layout).
3. **Marking what follows the account:** ★ **Section notes** ("On all your devices" / "Only on this device") on pages
   grouped by topic. Alternative: **Groups by storage**: "Your account" (Account, Agents, Fonts, Editing) and "This
   device" (Appearance, Servers and accounts, About) — exact, but splits fonts from the rest of Appearance.
4. **Cross-link items in the sidebars:** ★ **Shown**. Alternative: hidden (only the openers).
5. **Search:** ★ **Both dialogs** (foreign results under "In Workspace settings"). Alternative: this dialog only.
6. **Changing another workspace's settings:** ★ **Only the open workspace** (the chip is static; switch workspace
   first). Alternative: the chip is a **menu** listing my workspaces where I'm a member; picking one shows its settings
   without switching the app.
7. **Name of the personal dialog:** ★ **"Settings"** (short; the account menu item and Ctrl+, keep their names). Alternatives
   "Your settings", "Account settings" (wrong for device rows).
8. **Shortcut for Workspace settings:** ★ **Ctrl+Shift+,** (⌘⇧, on macOS; desktop only; web browsers leave it free).
   Alternative: none, palette only.
9. **Storage on General:** ★ **Yes, for WS Admins and server admins** (the only people who get the numbers,
   ui-storage.md). Alternative: keep it in the notice and `/admin` only.
10. **Show presence:** ★ **Account → Privacy** (it's about you, on all devices). Alternative: keep in Editing.

## 4. Mockup

`mockups/settings-split.html`. Top bar (connected button groups): **Open** (App, Settings, Workspace settings),
**Workspace** (Ontic Labs (organization), Jan’s notes (personal), On this computer (local)), **Role** (Admin, Editor,
Viewer), **Accounts** (One, Several), **Device** (Desktop, Phone), **Theme** (Light, Dark). The **Alternatives** panel
(bottom right) switches questions 1–7 side by side. Everything is clickable: the account menu and switcher in the app,
sidebar items, search (try "publish", "dark", "agents", "storage"), button groups, switches, the Date format and
Interface scale menus, the cross-links, Sign out (dialog).
