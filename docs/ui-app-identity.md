# Workspace and user identity, the switcher, and the in-app sign-in card: UI spec

> **Changes decided 2026-11-19 (accounts.md "Decided" 14–15); the screens are approved in [ui-agents.md](ui-agents.md), which wins where they differ from this spec:** one server is one
> organization, so the switcher loses the organization level; the personal workspace is listed first with a
> **Personal** tag, then the shared workspaces.
>
> Status: **approved by the user 2026-11-16** ("these mockups look good"), with every open question decided as recommended (see "Decided" below). **Reference HTML: `Protiki/app-identity/app-identity.html`**, a frozen copy; `mockups/app-identity.html` may keep changing. Where this document and the HTML disagree, this document wins. Nothing here is built yet.
>
> **Mockup:** `mockups/app-identity.html`, served on 18733 (`http://192.168.0.51:18733/app-identity.html`). The bar at the top switches:
> - the screen (sidebar, workspace icon settings, sign-in card) and its state;
> - **Current / With workspace and user identity** (the sidebar as approved, or with this proposal);
> - the alternatives (Header, User row, Card) and the content (workspace icon image or initials, user avatar, server image);
> - Desktop or Phone, and the theme.
>
> **Measure** prints the start edges (`getBoundingClientRect`). Each state can be linked: the URL hash holds the whole view, e.g. `app-identity.html#screen=signin&state=waiting&width=phone`.
>
> `mockups/sidebar.html` is untouched. The approved sidebar is ui-sidebar.md; this document only adds to its top row and its bottom. Once approved, a frozen copy goes to `Protiki/app-identity/` and this document becomes the contract.
>
> **Builds on:**
> - [ui-sidebar.md](ui-sidebar.md): rail, rows, menus, dialog buttons;
> - [ui-login.md](ui-login.md): server identity, server image, browser sign-in states, pinned bottom column, motion, Sign out dialog, Sync stopped banner;
> - [ui-admin.md](ui-admin.md): settings frame, scope switcher;
> - [ui-sync.md](ui-sync.md): indicator states;
> - [accounts.md](accounts.md): A8–A10, A36, §11.3, §12, "UI-facing API".

## The user's requests

1. "the login in the app needs to work. (A simple card with a button to open the browser)". See §4.
2. "an icon at the top left next to the workspace name for the icon of the workspace". See §1, plus the switcher (§2) and where the icon is set (§3).
3. "my user at the bottom of the sidebar, along with the name and the org name". See §5.

## Shapes: places are rounded squares, people are circles

| Avatar | Shape | Sizes | Fallback |
|---|---|---|---|
| **Server** (ui-login.md) | rounded square | 48 dp / 14 dp corners; 40 / 12; 64 / 16 | initials in `primaryContainer` |
| **Workspace** (new) | rounded square | **32 dp / 10 dp** (sidebar header); **24 dp / 7 dp** (menus, settings nav); **64 dp / 16 dp** (upload row) | initials in `primaryContainer` / `onPrimaryContainer`, 600 weight (13 sp at 32 dp, 10 sp at 24 dp, 22 sp at 64 dp) |
| **User** (new) | circle | **40 dp** (sidebar footer, account rows) | the first letter in `primaryContainer`, 16 sp 600 |

- **Corner ratio:** 10/32 and 7/24 keep the server avatar's ratio, about 0.3 (14/48, 12/40).
- **Initials:** the first letters of the first two words, with the possessive dropped ("Ontic Labs" → OL, "Jan's notes" → JN), or one letter for one word ("Engineering" → E). This is the same rule as the server's "HH".
- **Images:** always shown square, cropped by the avatar's shape (`object-fit: cover`). They sit on a `surfaceContainerHighest` underlay while loading.
- **Colour:** `primary` stays an accent (ui-login.md "Tones"), and avatars are one of the allowed accents.
- **In menus:** workspace initials stay in `primaryContainer`. They sit on the vibrant menu's `tertiaryContainer` and keep their contrast there.

## 1. Sidebar header: workspace icon and name

The approved top row is menu toggle · workspace name · search (ui-sidebar.md "Top row"). This proposal makes the workspace **icon and name one button** that opens the switcher (§2).

**The workspace button:**

| Part | Value |
|---|---|
| Container | 48 dp tall, fully round (24 dp corners), transparent; state layer `onSurface` 8 % hover, 10 % focus, press and while its menu is open |
| Padding | 12 dp start (alternative A) or 8 dp start (alternative B), 4 dp end |
| Icon | 32 dp workspace avatar, 8 dp from the top and bottom |
| Gap, icon to name | 12 dp |
| Name | 16 sp medium (as approved), `onSurface`, one line, ellipsis; it shrinks before the chevron does |
| Chevron | `unfold_more` 20 dp, `onSurfaceVariant`, 2 dp after the name (as the admin scope switcher) |
| Semantics | button, `aria-haspopup="menu"`; label "Workspace: Ontic Labs. Switch workspace"; tooltip with the full name when ellipsized |

**Alternatives** (switch "Header"):

- **A · Icon first, toggle at the end (recommended).** Order: workspace button · search · menu toggle. The icon sits literally "top left".
  - Its left edge measures **24 dp from the rail's edge**. That is the same x as the top-level row icons, the Trash icon and the footer avatar, so the top and bottom of the rail share one start edge.
  - The cost: the approved menu toggle moves to the end of the row.
- **B · Toggle first (the approved row).** Order: menu toggle · workspace button · search. Nothing approved moves.
  - The icon then sits at 64 dp. The toggle's glyph keeps the 24 dp edge, but the icon aligns with nothing.

**Measured** (default 288 dp rail, `getBoundingClientRect`, 1 px = 1 dp):

- **Left edges from the rail's edge:**
  - workspace icon 24 (A) or 64 (B);
  - top-level row icons 24, Trash 24, footer avatar 24;
  - section header text 28 (the approved 12 dp row padding versus the 16 dp header padding; unchanged).
- **Name room:** 86 dp in both alternatives (the button is 168 dp: 264 dp content width minus two 48 dp icon buttons).
  - "Ontic Labs" needs 82 dp and "Jan's notes" 86 dp: both fit.
  - Longer names ellipsize (state "Long names"). Widening the rail (220–480 dp) gives the name more room.
- **Centres:** workspace icon 40, user avatar 44, row icons 34. The left edges align; the centres can't, because the three elements have different sizes (32, 40, 20 dp).

**Collapsed rail (96 dp):** the menu toggle at the top as approved, then the workspace icon alone as a 48 dp round button (32 dp icon), which opens the switcher to the right of the rail.

**Compact windows** (the modal rail, ui-sidebar.md "Narrow windows"): the same row; the toggle closes the modal.

**Current version** (switch "Current"): the approved row, with the real workspace name instead of the TEMPORARY "My workspace".

## 2. Workspace switcher (accounts.md A36, §12)

The workspace button opens an M3 Expressive vertical menu: **vibrant**, `HikiMenu` (ui-sidebar.md "Menus").

**Geometry:**

- Groups are separate surfaces with 2 dp gaps; corners 8 dp, outer corners 16 dp; padding 4 dp.
- Items are 44 dp with 16 dp side padding and Label Large; corners 4 dp, 12 dp at the menu's top and bottom.
- Selected item: `tertiary` / `onTertiary`, 12 dp corners.
- Section labels: 12 sp medium, 0.5 spacing, 10/6 dp, 16 dp start.
- Width: the rail's content width plus up to 16 dp, at most 280 dp.
- Position: 4 dp below the button, left-aligned with it. From the collapsed rail it opens beside the rail, top-aligned with the icon.

**Groups, top to bottom:**

1. **"Personal":** the user's personal workspaces (A9; there is always at least one), e.g. Jan's notes, Family.
2. **One group per organization**, labelled with the organization's name ("Ontic"):
   - the organization workspaces the user is a member of (Ontic Labs, Engineering, Research);
   - then **"Browse Ontic workspaces"** (`travel_explore`, hint with the count). It shows only when Open workspaces exist that the user hasn't joined (A9 `orgAccess` Open), and lists them for joining (`POST /workspaces/{id}/join`).
3. **"Shared with me"** (`folder_shared`, hint "4 pages"): pages from guest grants and kept links (A25, `GET /shared-with-me`). Hidden when empty.
4. **Actions:**
   - **Workspace settings** (`settings`, §3; admins see the editable page, others a read-only one);
   - **New workspace…** (`add`; a dialog with the name and the owner: you, or an organization where you may create workspaces);
   - **Add server…** (`dns`; the approved Add server flow, ui-login.md §4).

**Items and states:**

- **Workspace items:** a 24 dp workspace avatar in the leading slot. Every leading slot is 24 dp wide, so plain icons (20 dp) are centred in it and **all labels start at the same x** (48 dp from the item's edge).
- **The current workspace** is the selected item (`menuitemradio`, checked).
- **View only:** a workspace where the role is Viewer gets the trailing hint **"View only"** (the "view-only badges" of §12). The hint is 12 sp regular at 80 % opacity, like the menu's shortcut hints.
- **Choosing a workspace** closes the menu, closes this workspace's local database and opens the other one (A27). The page and the sidebar state come back as left in that workspace. A snackbar is not needed (the header changes).
- **Keyboard:**
  - Enter, Space or ↓ on the button opens the menu with the first item focused;
  - ↑ and ↓ move between items, Enter chooses;
  - Escape closes and returns focus to the button.
- **Long names** ellipsize in the item. The organization label ellipsizes too.

**Servers are not in this menu (open question 5).** The switcher lists the workspaces of the **current server and account**. Other servers are reached through the account menu's "Switch account or server" (§5).

## 3. Setting the workspace icon (workspace Admins)

**Where:** Settings (ui-admin.md frame, ui-login.md "Settings"). The settings sidebar gets a group named after the **current workspace** at the top, with **General** (name and icon) and **Members** (A9, A32; its own mockup later), above Account, General and About. It is reached from the switcher's "Workspace settings" or from Settings.

**Page "General":**

- **Title:** "General", 32/40 SemiBold.
- **Subtitle:** "Ontic Labs · workspace in Ontic" ("· personal workspace" for a personal one).
- **Group "Workspace":** the segmented field **Name**. It saves on blur or Enter (`PATCH /workspaces/{id}`), and errors appear inside the segment (ui-login.md).
- **Group "Icon"**, intro "PNG, JPEG or WebP, up to 1 MB.":
  - **No image:**
    - the 64 dp avatar with the initials;
    - the text "No image / The initials stand in";
    - **Upload image** (tonal, `upload` icon), which opens the platform file picker (PNG, JPEG, WebP).
  - **Image chosen (crop):**
    - the avatar shows the crop, with "ontic-labs.png / 412 KB · shown as a square";
    - below it the **square crop preview**: the whole image (at most 240 dp tall) with the square outlined in white and the outside dimmed;
    - the square can be dragged sideways (or moved with ←/→ when focused, as a slider);
    - **Cancel** (text) and **Use image** (tonal).
  - **Uploading:** an indeterminate linear indicator below the row; the buttons are disabled.
  - **Image set:** "Workspace image / Shown as a square", with **Remove** (text; snackbar "Icon removed. The initials stand in") and **Replace** (tonal).
  - **Preview row** (always last in the group): the 48 dp sidebar header and the 24 dp menu avatar exactly as they will look.
  - **Errors** (one line below the group, `error`, with the error icon, as in ui-login.md):
    - "That file is 2.4 MB. Use an image up to 1 MB";
    - "Use a PNG, JPEG or WebP image (that was an SVG)".
  - **Not an admin:**
    - the name field is read-only;
    - the icon row shows the current icon without buttons, and a trailing `info` icon button whose plain tooltip says "Only workspace admins can change the icon";
    - there is no group intro.
- **Phone:** the page alone with a top app bar (back arrow, the workspace name). The upload row wraps: its buttons go on their own line, aligned to the end.

**The rules are the server image's** (ui-login.md "Server image"):

- at most 1 MB, refused before decoding;
- the type is sniffed from the magic bytes: PNG, JPEG or WebP only, never SVG;
- the first frame only, at most 8000 × 8000 px;
- the server decodes, crops the square (posted as `x, y, size`, or the centre), scales to 256 × 256 and re-encodes as PNG, so no metadata or scripts pass through.

**Who:** workspace Admins (A9 "Members, roles, workspace settings, rename"): the owner user of a personal workspace, and the organization's Owners and Admins for an organization workspace. Each change is an audit event `workspace.iconChanged` (A34).

## 4. The sign-in card in the app (request 1)

**When:** the app has a hosted server configured but no session, and therefore no workspace to show:

- **Not signed in yet:** a server was added, but the browser sign-in never finished. Or the app was configured outside Add server, e.g. `sync.properties`, or the desktop's first start after an upgrade.
- **You signed out:** after a deliberate **Sign out** (§5, the approved Sign out dialog). See open question 6.
- **Not this card:** a session that ended without the user (`sessionRevoked`) keeps the workspace open with the approved **Sync stopped** banner (ui-login.md "Signed out or session revoked"), because offline editing keeps working. The card is only for "no session and nothing open".

**Content:**

| State | Overline · title · line | Body | Actions |
|---|---|---|---|
| **Not signed in yet** | Signing in to · **Sign in** · "You sign in on the server's page in your browser." | — | **Sign in with browser** (filled, trailing `open_in_new`) |
| **You signed out** | Signed out of · **You signed out** · "Your pages wait on this device until you sign in." | — | **Sign in with browser** |
| **Waiting for your browser…** (approved) | Signing in to · **Waiting for your browser…** · "Sign in on the page that opened, then approve jan-thinkpad." | M3 indeterminate **circular** indicator, 48 dp, 4 dp track, centred, 24 dp above | **Cancel** (text, start; back to the previous state) · **Open browser again** (text, end, `open_in_new`) |
| **Sign-in cancelled** / **timed out** (approved) | "Sign-in was cancelled in the browser." / "Nothing came back within 10 minutes." | 40 dp `block` / `timer_off`, `onSurfaceVariant` | **Try again** (filled) |
| **That's a different account** (approved, after signing out) | "You signed in as **@mira.k**. The pages on this device belong to **@jan**." | — | **Sign in as @jan** (filled) |
| **You're signed in** (approved) | Signed in to · **You're signed in** | the account row (40 dp avatar, Jan, @jan); "Getting your workspaces: 412 of 1,284 pages" with a determinate linear indicator | **Done** (filled) opens the workspace |

**Simplified from the approved Add server flow:**

- No step label, and no Back from the first state (there is nothing to go back to).
- Cancelled and timed out have only Try again: Cancel would return to a card that is identical apart from its title.
- Change on the server identity stays (approved: "in the app a trailing Change"). It opens Add server at the address step. It is hidden while waiting and on success.

**Desktop and medium: one card** (the approved card language, without the second zone). Alternatives behind the switch "Card":

- **A · Simple, identity below (recommended).** Decision 23 ("the server identity goes below the content, everywhere") is kept.
  - **The card:** 440 dp wide (the approved right zone and medium card width), `pane` tone (`surfaceContainerLowest` light, `surfaceContainerHigh` dark) on the `surfaceContainer` window, 28 dp corners, padding 40 dp top and bottom and 24 dp sides.
  - **Inside:** title headlineLarge (via `appTitle`; ui-settings.md §2.1.1), line 14/20 `onSurfaceVariant` 8 dp below, body, then the actions 24 dp below (main action at the trailing end, text button at the start).
  - **The identity:** the approved plain identity follows **24 dp below the card on the window**, exactly as in the approved medium layout. It has the 48 dp server avatar (image or initials), the overline, the name 22/28, the host 14 sp and a trailing Change.
  - **Centring:** card and identity are centred together.
- **B · Simple, identity first.** The same card with the identity inside at the top (24 dp above the title). It reads "this server: sign in", but contradicts decision 23.
- **C · The approved two zones.** The approved Add server "Server found" layout: 360 + 2 + 440 dp, with the header centred on the left and the identity at its bottom, and the actions on the right. Its right zone holds only one button, which shows why a simple card fits better here.

**Phone (all alternatives):** the approved **pinned bottom column** (ui-login.md):

- **The scroll area** holds the title (headlineLarge via `appTitle`, as on wider screens), the line and the body, 16 dp from the top.
- **The bottom column** holds:
  - the **server container**: one lone 88 dp segment, `surfaceContainerLow`, 16 dp corners; the whole container is the Change row;
  - below it the action row.
- The column never scrolls and sits above the keyboard.

**Web app:** served by the server, it already has the cookie sign-in. Its "Sign in" goes to `/login?next=/` in the same tab instead of opening a browser. The card is the same.

**Measured** (mockup, desktop 1280 × 800, all three alternatives):

- **Left edges from the card's edge:** title text, line text and server avatar all **40**. The leading text button's label is 40 too (the button is offset 4 dp).
- **Alternative C:** each zone has its own edge (the right zone's button label at 402 = 362 + 40).
- **Phone:** title text, line text and the container's avatar all at **32** from the screen edge (16 dp margin + 16 dp).
- **Centring:** 420/420 px left and right; 213/213 px (first state) and 131/131 px (waiting) top and bottom.

**Motion** (ui-login.md "Motion"):

- **Between states:** the card's content slides out to the left and the next slides in from the right (`defaultSpatialSpec`, clipped by the card). Cancel slides back the other way.
- **Card height:** goes straight from the old to the new height with the same spring; the outgoing content is out of flow.
- **The identity never moves.**
- **Phone:** the scroll area's content slides over the screen width; the column stays still and its action row cross-fades (`fastEffectsSpec`) when the labels change.
- **First appearance:** the search entrance (120 ms + 30 ms per item, fade, scale from 0.88).
- **Reduced motion:** state changes are instant.

**Backend:**

- The same A36 browser flow as Add server: `GET /login/app?challenge&redirect&device[&login_hint]` in the system browser (or a Custom Tab), then `POST /api/v1/auth/app/token`, then `GET /api/v1/me` for the account row.
- After a sign-out the app passes `login_hint=jan`.
- Health (`GET /api/v1/health`) and the server image (`icon` in health, `GET /server-icon`) as in ui-login.md.

## 5. Sidebar footer: the user row and the account menu (request 3)

**The row** is pinned at the bottom of the rail, below the Pages scroll area, and never scrolls:

| Part | Value |
|---|---|
| Container | 56 dp tall, the rail's content width; **A (recommended): plain**, fully round (28 dp), state layer only; **B: in a container**, `surfaceContainerHigh`, 16 dp corners (the phone server container's shape) |
| Padding | 12 dp start and end, so the avatar's left edge is **24 dp from the rail's edge** (row icons, header icon: same x) |
| Avatar | 40 dp circle: the user's image or initials (§ "Shapes") |
| Gap | 12 dp |
| Line 1 | display name, 14 sp medium (labelLarge), `onSurface`, ellipsis |
| Line 2 | the **organization** of the current workspace, or **"Personal"** for a personal workspace; 12 sp, `onSurfaceVariant`, ellipsis |
| Trailing | the sync status **only when it needs a glance**: `sync_problem` in `error` (Sync stopped) or `cloud_off` (Offline), each with its ui-sync.md tooltip; then `unfold_more` 20 dp `onSurfaceVariant`. Synced shows nothing, because the content's top bar already shows it. |
| Whole row | one button (`aria-haspopup="menu"`), label "Jan, Ontic. Account menu" |
| Gap above | 8 dp (the rail's bottom padding stays 16 dp) |

**Collapsed rail:** only the avatar, as a 48 dp round button. An 8 dp `error` badge marks Sync stopped or Offline (M3 small badge). The menu opens to the right of the rail, bottom-aligned with the avatar.

**Measured:** avatar left edge 24, name text 76 (header name text: 68 in alternative A; the 32 dp icon and the 40 dp avatar can't share a text edge as well as a start edge).

**Account menu** (vibrant `HikiMenu`):

- It opens **above** the row, 4 dp away, left-aligned with it, as wide as the row plus up to 16 dp (at most 280 dp).
- Groups, top to bottom:
  1. **Status**, labelled "@jan on Hiki at home":
     - **Synced** (`cloud_done`, hint "just now");
     - **Offline** (`cloud_off`, hint "3 changes waiting");
     - **Sync stopped** (`sync_problem` in `error`, hint "Signed out"), followed by **Sign in again** (`login`).
     - The status item opens the ui-sync.md details dialog. Sign in again opens the approved browser waiting dialog (ui-login.md "Sign in again").
  2. **Account & security** (`manage_accounts`, trailing `open_in_new`): opens `https://<host>/account` in the browser (open question 4). **Settings** (`settings`, hint "Ctrl+,").
  3. **Switch account or server** (`switch_account`, trailing `arrow_right`) opens a **cascading submenu** beside it (top-aligned, 4 dp gap; it opens on hover or click and flips left when there is no room; on phones it opens over the parent menu). The submenu holds:
     - a "Servers" group: each configured server with its avatar and the account as a hint ("Hiki at home · @jan", checked), and "This computer only" (`computer`, desktop);
     - then **Add server…**.
     - Choosing another server opens its last workspace. One account per server per device (ui-login.md proposals).
  4. **Sign out** (`logout`): the approved **Sign out dialog** (ui-login.md "On this device"):
     - title "Sign out of Hiki at home?";
     - the checkbox "Also remove Hiki at home's pages from this device";
     - when ticked, the `errorContainer` banner and "Sign out and remove" in `errorContainer`;
     - Cancel (text), Sign out (tonal).
     - Signing out then shows the **sign-in card** in the "You signed out" state (§4).
- It is not a danger item: signing out keeps the local copy and is undone by signing in.
- **Keyboard** as in the switcher, plus → and ← to open and close the submenu.

**Signed out or Sync stopped variant:** the row keeps the name and organization and adds the trailing `sync_problem` (`error`). The menu's first group says why and offers Sign in again. The content keeps the approved banner ("This device was signed out of Hiki at home from another device… 3 changes are waiting." with Details and Sign in), so the footer is a second, quieter entrance, never the only one.

**Local mode / This computer only:** the row shows "This computer" as line 1, with a `computer` icon avatar, and line 2 "Not syncing". Its menu has Settings, Connect to a server…, and no account items. (Not in the mockup.)

## Backend data, mapped to accounts.md's UI-facing API

| UI needs | Source | Status |
|---|---|---|
| Display name, username (footer, account row, menu label) | `GET /api/v1/me` → `MeResponse {id, username, displayName, …}` | built (M8.4a) |
| The user's avatar image | — | **gap G-ID1** |
| Current workspace name, its organization (or personal), my role (View only hint) | `GET /api/v1/workspaces` (§11.3, A9) | route listed; **response shape not defined, gap G-ID2** |
| Organization names for the switcher's groups | `GET /api/v1/orgs` (A8, M8.6) | route listed, shape not defined (part of G-ID2) |
| Open workspaces I could join ("Browse") | A9 directory; `POST /workspaces/{id}/join` | route listed; listing **gap G-ID2** |
| "Shared with me" count | `GET /shared-with-me` (A25) | route listed (M8.5) |
| Workspace icon, upload, remove | — | **gap G-ID3** |
| Rename the workspace | `PATCH /workspaces/{id}` (A9) | route listed |
| May I edit settings and the icon? | workspace role Admin (A9); core `canAdministerWorkspace` (UI-facing API "Members") | M8.4 |
| Sync status in the footer and the menu | `SyncClient.overview: StateFlow<SyncOverview>` (`UpToDate`, `Syncing`, `Offline`, `NeedsAttention(reason)`), app `SessionSync.details` | built (M8.2) |
| Why the session ended (Sync stopped) | 401 `sessionRevoked` with `reason`, `endedAt`, `endedByDevice` | built (M8.4a) |
| Sign in (card, Sign in again) | `GET /login/app…`, `POST /api/v1/auth/app/token` (A36) | built (M8.4a) |
| Sign out | `POST /api/v1/session/logout` | built |
| Account & security | `/account` (served HTML) | built (M8.4a); markup per ui-login.md |
| Servers in "Switch account or server" | local: the app's configured servers and sessions (per-device settings) | app-side |
| Server avatar | `GET /api/v1/health` `icon`, `GET /server-icon` (ui-login.md) | proposed in ui-login.md |
| Switching workspace | the app closes one local database and opens another (A27); `WorkspaceRegistry` on the server | M8.4b |

**TEMPORARY stubs** (accounts.md §12, `AccountBackend.kt`):

- the switcher uses the stub "one workspace per server, one fake organization";
- the user row uses the stub user;
- workspace and user images are absent (initials) until G-ID1 and G-ID3.

## Gaps (for accounts.md)

- **G-ID1. User avatar image.** accounts.md has no profile image: `User` has `displayName` only (A1). The user asked for "image or initials". Proposal, mirroring the server image:
  - routes:
    - `GET /api/v1/users/{id}/avatar?v=<hash>` (signed-in users who can see that user, i.e. share a workspace or organization; 404 otherwise, A23);
    - `PUT /api/v1/me/avatar` (multipart, the same validation and PNG re-encode, 256 × 256);
    - `DELETE /api/v1/me/avatar`;
  - `MeResponse` and member summaries add `avatar: {url, hash} | null`;
  - storage: `accounts.db` keeps the hash, and the file lives in the data directory, included in backups (A33);
  - where it is set: `/account` (served), a row "Profile picture".
- **G-ID2. The switcher's list.** Define `GET /api/v1/workspaces` → `WorkspacesResponse {workspaces: [WorkspaceSummary], organizations: [OrgSummary], joinable: [WorkspaceSummary]}`:
  - `WorkspaceSummary(id, name, owner: User(userId) | Org(orgId), myRole, roleSource, orgAccess?, icon: {url, hash} | null, updatedAt)`;
  - `OrgSummary(id, name, myRole)`;
  - joinable entries are Open workspaces of the user's organizations that the user hasn't joined;
  - with a cheap `ETag` so the app can refresh it on every start and after socket events.
  - The app keeps the last answer locally (offline is first-class), so the switcher works offline (switching to a workspace that has no local replica yet needs the network).
- **G-ID3. Workspace icon storage and routes** (like the server image):
  - `GET /api/v1/workspaces/{id}/icon?v=<hash>`: visible to anyone who can see the workspace in their switcher or directory (members, and organization members for Open and Closed ones), else 404;
  - `PUT /api/v1/workspaces/{id}/icon` (multipart, optional `x, y, size` crop) and `DELETE …/icon`, for workspace Admins;
  - audit `workspace.iconChanged`;
  - validation and PNG re-encoding as the server image;
  - storage: `icon.png` next to the workspace's database file (A11 workspace paths), so it moves with exports, transfers and backups;
  - the hash in `WorkspaceSummary.icon`;
  - change notice: a socket event `workspace.changed {id}` (A27) so open apps refetch the summary.
- **G-ID4. Organization avatar.** Organizations use initials only (as in the admin scope switcher). An organization image is not needed for this UI; it is noted for later.
- **G-ID5. Server image in the admin panel:** still the follow-up from ui-login.md (unchanged).

## Decided (the user, 2026-11-16: all recommendations accepted)

1. Header order **A**: workspace icon first (top left, on the row icons' edge), the sidebar toggle moved to the end.
2. User row **plain** (no tonal container).
3. Sign-in card **A**: the server identity below the card.
4. Account & security opens `/account` in the browser.
5. ~~The switcher lists only the current server's workspaces; other servers go through "Switch account or server".~~
   **Reversed by the user on 2026-11-17:** several servers and several accounts per server (desktop and Android); the
   switcher redesign is in ui-settings.md, and a TEMPORARY grouped list stands in (see "Built").
6. After a deliberate Sign out the app shows the sign-in card; a session revoked elsewhere keeps the "Sync stopped" banner.

## Open questions (with recommendations), now decided above

1. **Header order.** A: icon first, toggle at the end, or B: the approved order (toggle, icon and name, search)? **Recommendation: A.** The icon is literally top left and shares the measured 24 dp start edge with the row icons and the footer avatar. B keeps the approved row untouched, but the icon then aligns with nothing.
2. **User row style.** A: a plain row, or B: in a tonal container? **Recommendation: A, plain**, matching the plain header and the calm rail. The container is the phone server container's shape and may read as a card on desktop.
3. **Sign-in card layout.** A: the identity below the card, B: the identity first inside the card, or C: the approved two zones? **Recommendation: A.** It is "a simple card" and keeps decision 23 (identity below the content, as on medium widths). Phones use the approved pinned column in every case.
4. **"Account & security" target.** Open `https://<host>/account` in the browser directly, or open Settings → Servers and accounts → this server (the in-app summary rows, which link onwards)? **Recommendation: the browser**: one hop to where the password, 2FA and sessions are changed. The in-app summary stays one item below, under Settings.
5. **Other servers in the switcher.** List only the current server's workspaces (other servers under "Switch account or server"), or every server's workspaces in one switcher? **Recommendation: the current server only.** Each server has its own account, sign-in and sync state, and one account per server per device is decided. A combined list would mix signed-out servers into everyday switching.
6. **What a deliberate Sign out shows.** The sign-in card ("You signed out", with the local copy kept for signing back in), or the workspace staying open read-write with the Sync stopped banner, as after a revoked session? **Recommendation: the card.** The user asked to sign out, so hiding the workspace matches that intent. The pages stay on the device and reappear after signing in. A revoked session that the user didn't cause keeps the banner (approved).

## Smaller proposals (no answer needed unless you disagree)

- The workspace name in the header shows the real name (the TEMPORARY "My workspace" goes away).
- Menus use 24 dp leading slots, so workspace avatars and 20 dp icons share one label edge. This is a small deviation from the spec's 20 dp icon slot.
- The footer shows sync only when it needs attention; "Synced" stays in the content's top bar (ui-sync.md).
- The sign-in card's main button says **"Sign in with browser"**, and the approved Add server flow keeps "Continue in browser" (it follows a step).
- On the web, "Sign in with browser" reads **"Sign in"** and navigates to `/login?next=/`.

## Built (app side, 2026-11-17)

In `app/…/identity/` and `sidebar/SidebarIdentity*.kt`, against `AccountBackend` (`HikiAccountBackend` on desktop and
Android). Tests: `IdentityUiTest` (flows with the stub), `IdentityLayoutTest` (the measured edges above, asserted),
`IdentityScreenshotTest` (build/identity-screenshots/, light and dark, desktop and phone), and the opt-in
`HostedEndToEndUiTest` (a real hosted server, the loopback redirect, sync).

Differences from this document and ui-login.md, for review:

- ~~The switcher has no "Browse … workspaces" item and no organization owner choice in "New workspace…".~~ Since M8.6
  (2026-11-17) both exist: "Browse <org> workspaces" (`travel_explore`, the count as hint) opens a **TEMPORARY-for-review**
  dialog (no mockup): Open workspaces with Join, Closed ones with "Closed · ask an admin to add you"; "New workspace…"
  has **TEMPORARY-for-review** owner radio rows under the name ("You", then organizations where the account may create
  workspaces) and, while an organization is the owner, **"Who sees it"**: Open, **Closed** (preselected) or Private
  (the user's decision of 2026-11-17; the same three as the admin panel). An organization's guests see its workspaces
  under "Shared with me", each with the **organization's name as its hint**, and the footer names the organization
  for them, not "Personal" (decided 2026-11-17: the name only; no member list, no other workspaces). "Shared with me"
  lists the guest workspaces rather than one item with a page count.
- Settings has the workspace's General, Servers and accounts, and About; Members, Appearance, Editor and Keyboard are
  not built (no content yet). Add server from Settings opens the full-window flow, not a dialog.
- "You're signed in" shows "Getting your workspaces…" (indeterminate) until the opened workspace is up to date, not a
  page count: the seam has no feed progress.
- Server avatars show initials: the app doesn't fetch the health `icon` yet.
- ~~The web app keeps the plain header (workspace name and initials) without the account screens: it has no
  `AccountBackend` yet.~~ Since 2026-11-17 the web app served by a hosted server has the account screens (below).

**Since 2026-11-17** (accounts.md "Decided" 10–12 and "Built 2026-11-17"):

- **Guests see the workspace icon** in the header and the switcher (the server sends it to guests now).
- **Several accounts (desktop, Android): TEMPORARY grouped switcher.** With one account on the device the switcher is the
  approved one. With several, it lists every server and account: a group per account labelled "<server> · @<user>"
  ("· signed out" when its session ended) with its personal workspaces, then "<organization> · @<user>" and "Shared with
  me · @<user>" groups; choosing a workspace of another account switches account (that account syncs; the previous one's
  socket closes). The actions add "Add account to <server>…" per server with accounts (the browser waiting dialog,
  then the new account's first workspace and a snackbar "Signed in to <server> as @<user>."). The account menu's "Switch
  account or server" lists one row per account ("Hiki at home · @jan", "Hiki at home · @maria") plus "Add account to
  <server>…" and Add server…. This stands in until the user approves the redesign (ui-settings.md).
- **The web app** (served by a hosted server): the workspace icon and switcher (its own server's workspaces; no Add
  server, no Add account), the user row and account menu (no "Switch account or server" submenu: there is nothing to
  switch to), the sign-in card after a deliberate Sign out (its button reads "Sign in" and goes to the server's
  `/login`; no "Change"), the "Sync stopped" banner after a revoked session, Account & security. **Privacy (2026-11-17):**
  after Sign out, or once another account signed in on this browser, nothing of the previous account shows any more
  (no name in the switcher, the footer or the card; its workspace closes in that tab) and browser storage keeps only
  what finds its local pages again for its own next sign-in (accounts.md "Decided and built 2026-11-17"). Workspace icons are

  picked with the browser's file picker. First run never shows on the web. A local-mode server's web app (the desktop's
  built-in server) keeps the plain header.

## Mockup-only behaviour

- The automatic "Uploading → Image set" step.
- "Mockup: approve in the browser →" links in the waiting state.
- Snackbars that stand in for navigation ("Would open …").
- Every switch in the mockup bar.
- HTML menus approximate `HikiMenu`; the Compose component is the source of truth (ui-properties.md "Row menu").
