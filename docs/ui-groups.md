# Groups: Members & Groups, groups in the Share dialog, organization groups, invite links, and the "New" notice: UI spec

> **Changes decided 2026-11-19 (accounts.md "Decided" 14–18); the screens are approved in [ui-agents.md](ui-agents.md), which wins where they differ from this spec:** one server is one
> organization, so "Ontic groups" are the server's groups and the organization scope merges into the one admin area;
> they can be shared with from personal workspaces (pages only, reverses GR-4); Members & Groups gets one **Add** for
> people and groups that sets the role and **May add agents** at once, and every group row gets a role button; a
> personal workspace shows **Who has access** instead, with no roles.
>
> Status: **approved by the user 2026-11-17** ("Groups looks good"), with every open question decided as recommended
> (see "Open questions", now decided) and the person-level "No access" beating groups ("yes", question 8). **Reference
> HTML: `Protiki/groups/groups.html`**, a frozen copy of the approved mockup (with the round 2 motion fix); the mockup
> below may keep changing. Where the reference and this document disagree, this document wins. The concept was decided
> by the user on 2026-11-17 (accounts.md "Groups (decided 2026-11-17)"); this document is the screens.
>
> **Round 2 (the user: "when switching the tabs the entire dialog animates"), fixed before the freeze:** see "Motion" under
> Common rules. **Mockup: `mockups/groups.html`**, served on 18733
> (`http://192.168.0.51:18733/groups.html`; NetBird `http://100.79.14.26:18733/groups.html`). Pick a screen and a state,
> the alternatives (purple selects), Desktop, Medium (760 dp) or Phone, a window **Height** and the theme in the bar.
> **Measure** reports the start edges. Every state can be linked: the URL hash holds the whole view, for example
> `groups.html#screen=share&state=add-groups&filter=chips`. Where the mockup and this document disagree, this document wins.
> The recommendations below were accepted with the approval and are the build defaults.
>
> **Round 1 (the user's feedback, 2026-11-17):** add people to groups from the member view (§1.1, §1.6); actions in the
> Why view (§1.6, §2.4); **revoke means block**, an explicit deny on a person that beats every grant (§1.7, §3.4,
> accounts.md GR13). Open the mockup with a fresh query string to skip the cache: `groups.html?v=3`.
>
> **Builds on (and reuses exactly):**
> - [ui-settings.md](ui-settings.md): the Settings dialog (sidebar, raised pane, rows, the 16 dp start edge, the phone list-first flow, close button A) and §2.6 Members, which this replaces;
> - [ui-share.md](ui-share.md) (approved): the three-zone card, the picker, Who has access rows, level menus, What changes (§1.6), Why (§1.5), the members cap, read-only (§1.9), the height rules (§1.1a). Reference `Protiki/share/share.html`;
> - [ui-admin.md](ui-admin.md) (approved): the frame and its organization scope (served pages since M8.6), connected lists, tags, switch, button groups, dialogs, scrollbars;
> - [ui-app-identity.md](ui-app-identity.md) (approved): avatar shapes, the switcher, "Browse <org> workspaces", Shared with me;
> - [ui-login.md](ui-login.md): the two-zone card and the pinned phone column (the join page), segmented fields;
> - [accounts.md](accounts.md): "Groups (decided 2026-11-17)" (GR1–GR12), A8, A9, A13, A24–A26, A32.

## The user's decisions (2026-11-17), as they reach the screens

1. A group is a list of users whose access is managed as a collective.
2. Two levels: **organization groups** (Owners, Admins and per-group managers; members too if the organization setting "Members may create organization groups" is on, default off; everyone in the organization can use them when sharing) and **workspace groups** (made by the workspace's Admins, used only there). An organization admin can promote a workspace group. Workspace owners use organization groups but don't create or edit them.
3. **No confusion:** the picker and the rows label every group with its scope ("Engineering · Ontic", "Reviewers · this workspace") and can filter by kind.
4. Workspace-level management lives **in the app**: Settings → Workspace → **Members & Groups**. Organization groups are managed in the admin frame's organization scope for now (served pages, M8.6); in-app organization settings come later (A32).
5. Membership: added by managers; through **invite links** at both levels (maximum uses, expiry, who joined, revocation); later SSO/SCIM groups that are read-only in Hiki.
6. A group is a subject wherever a person is: page shares (inherited, overridable), workspace membership with a role, type grants. The highest level wins.
7. **Consent:** granting a group access sends no invitation. A workspace reached that way shows **New** and a notice, and can be **hidden** in one click (it stops syncing; membership is untouched; Browse workspaces brings it back). Pages shared through a group land in **Shared with me** and can be hidden the same way.

## Common rules

- **A group's avatar** (alternatives, switch "Group avatar"):
  - **A · A circle with the `group` glyph (recommended):** 40 dp (24 dp in menus and chips), `secondaryContainer`. A group is people, and people are circles (ui-app-identity.md "Shapes"); the glyph tells it apart from a person's initials.
  - **B · A rounded square with initials** (12 dp corners, 7 dp at 24 dp). Reads like a place, which a group isn't.
- **The scope label** (decision 3; switch "Scope label"):
  - **A · First in the supporting line (recommended):** "Ontic · 12 members · via Projects", "This workspace · 3 members". In menus the label itself carries it: "Engineering · Ontic", "Reviewers · this workspace".
  - **B · A tag after the name:** `tertiaryContainer` "Ontic", `secondaryContainer` "This workspace". Louder; it wraps on narrow rows.
  - A workspace group seen from another workspace (only possible after promotion is undone, never in M-builds) would read its workspace's name.
- **SSO groups** carry a neutral tag with `sync_lock` and the provider ("Okta"). Their name and members are read-only everywhere in Hiki; who they reach is set in Hiki.
- **No invitation, ever, for a group:** every confirmation that gives a group access says so ("Its 12 members have access now; nobody gets an invitation").
- **Lowering or removing a group's access always previews** (What changes, ui-share.md §1.6), because it reaches several people. Raising applies at once with a snackbar.
- Everything else follows the approved specs: one 16 dp start edge, whole rows clickable, `HikiMenu` (vibrant), FilledTonal confirms, `errorContainer` for destroying, no supporting text under fields, no italic.
- **Motion (round 2, the user: "when switching the tabs the entire dialog animates"):** a dialog, card or full-screen sheet animates **only when it opens**. Switching a tab or a segment never re-runs its entrance (no fade, scale or slide of the container):
  - **Members | Groups | Invite links**, the Share dialog's **People | Links** (stacked and phone), and every segmented choice inside a page or a dialog (role, maximum uses, expiry, Use it in, Block from, Role in Ontic) change only their content. The Settings dialog, its sidebar, the page head and the tabs stay still.
  - The new tab's content **cross-fades in** with `fastEffectsSpec` (150 ms); nothing slides. Page navigation inside Settings (a group's, a member's or a link's page, and back) keeps the approved shared-axis slide of the page content only.
  - **Height:** the Settings dialog is fixed-size and its pane scrolls, so nothing moves. The Share card and small dialogs are content-sized: their height animates to the new height (`animateContentSize`, `defaultSpatialSpec`; the mockup uses a 350 ms emphasized curve) while they stay centred, instead of jumping.
  - In Compose: keep the container composable stable across tab changes (the tab is state inside it, not a key around it), `AnimatedContent` with `fadeIn(fastEffectsSpec) togetherWith fadeOut(fastEffectsSpec)` for the tab body, `Modifier.animateContentSize(defaultSpatialSpec)` on content-sized cards and dialogs.
  - Checked in the mockup (headless Chromium): every tab and segmented control at desktop, medium and phone, and the admin frame, keeps the same container element.

## 1. Settings → Workspace → Members & Groups (replaces ui-settings.md §2.6)

- **Sidebar:** the workspace group's second item is **Members & Groups** (`group`). Search keywords add "group team invite link join".
- **Head:** "Members & Groups", subtitle "Ontic Labs · 8 members, 2 guests, 3 groups" (personal: "Jan’s notes · only you, 3 guests, 1 group").
- **Layout** (alternatives, switch "Page"):
  - **A · Tabs (recommended):** a full-width connected button group under the head, **Members | Groups | Invite links** (Invite links for Admins only), 24 dp above the first section. The page action follows the tab: **Add people** (`person_add`), **New group** (`group_add`), **Create invite link** (`add_link`), tonal. The view is remembered while Settings is open. Why: three long lists on one page bury the last one, which was the user's complaint about the Share dialog.
  - **B · One page:** the three sections stacked, each with a trailing text button in its header (Add people, New group, Create link).
- **Opens from** the switcher's Workspace settings (then the sidebar), a group's "Open <group>" in the Share dialog (opens that group's page), and the "New" notice's "Why?" (later).

### 1.1 Members

- Rows (72 dp, 40 dp avatar) as ui-settings.md §2.6, with the **source** in the supporting line:
  - direct: "@mira.k · since 3 October";
  - through a group: "@lea · Viewer via Engineering";
  - both: "@tomas · since 12 October · also Viewer via Engineering" (the highest role is the one shown);
  - implicit: "Admin via Ontic", "Owner" (static, with the approved tooltip).
- **Role button** (Admins): Admin / Editor / Viewer with their descriptions, then **Remove from Ontic Labs** (asks, with `previewRoleChange`). For someone who is a member only through a group the menu's label reads "Viewer via Engineering"; picking a role gives them a **direct** role ("Gives Lea a direct role; the highest wins"), and the second group offers **Open Engineering** instead of Remove (removing them is the group's business).
- The role menu's third group (round 1): **Add to a group…** (the group menu of §1.6) and **Block from Ontic Labs…** (danger, §1.7). Implicit admins and the personal owner have no menu.
- When a group brings many people, the list shows the first rows and then **"4 more through Engineering"** (opens the group).
- A row opens the **member's page** (§1.6), whose first section is the Why view.
- **Blocked** (Admins; round 1), after Guests: "Noah Fischer · **Blocked** · @noah.f · Blocked by Mira, 16 November · Engineering: group access ignored", trailing **Unblock**; an organization block reads "Blocked from all of Ontic by Jan, 14 November" and its Unblock shows only to Ontic's owners and admins (others see a lock with the tooltip "Only Ontic’s owners and admins unblock this"). Note: "Blocked people have no access to Ontic Labs, whatever their groups, role, links or shared pages give. Their groups keep them; it’s ignored here." The subtitle counts them ("7 members, 2 guests, 3 groups, 2 blocked").
- **Guests** (Admins): "@anna.n · 2 pages, 1 editable · via Reviewers". A guest only through a group is removed by taking them out of the group; Remove here asks and lists the groups.

### 1.2 Groups

- **Groups of Ontic Labs** (workspace groups): "Reviewers · This workspace · 3 members · 2 pages", trailing `chevron_right`; the row opens the group.
- **Ontic groups with access here** (organization groups with a workspace role or page shares here): "Engineering · Ontic · 12 members · Viewer of Ontic Labs · 1 page" with a trailing **role button** (Admins): Admin, Editor, Viewer, **No role** ("Only the pages shared with Engineering"), then **Remove from Ontic Labs** (danger). Lowering the role or removing previews (What changes: "Lea Brandt · Viewer → no role · 214 pages"; No change: "Tomás Ruiz · Keeps Editor, his own role"). The header's **Add a group** opens a menu of Ontic's groups ("Engineering · 12 members", "Board · 4 members · from Okta"; those already here are disabled with "Here"); picking one gives it **Viewer** with the snackbar "Design guild: Viewer of Ontic Labs. Its 5 members have access now; nobody gets an invitation" and Undo.
- Note under it: "Ontic’s admins and each group’s managers change who’s in an Ontic group. Anyone in Ontic can share with it."
- **Personal workspace** (Jan’s notes): only **Groups of Jan’s notes** (Family); the note "Share a page with Family from its Share button. Everyone in Family gets it at once, and nobody gets an invitation." Organization groups never appear in a personal workspace (accounts.md GR4).

### 1.3 A group's page

Breadcrumb "Members & Groups ›", title the group's name, subtitle "Group in Ontic Labs · 3 members · created by Mira Kovač, 4 November" (organization: "Ontic group · 12 members · created by Jan, 2 October"; SSO: "Ontic group from Okta · 4 members"). Page actions for managers: **Add people** (tonal) and a 40 dp **More** (`more_vert`): **Rename**, **Make it an Ontic group…** (workspace groups, shown to organization Owners and Admins; opens the organization scope's Promote, §3.3), **Delete group** (danger).

| Section | Rows | Notes |
|---|---|---|
| (SSO only) banner | `sync_lock` "Board comes from Okta. Its name and members change there; who it reaches is set in Hiki." | No Add people, no Remove, no Managers section |
| **Members** | avatar, name (+ **You**, **Guest**), "@user"; trailing **Remove** (managers) | Remove applies at once: "Removed Ben from Reviewers. They lose what they reached only through it", with Undo. Long groups end with "6 more · Show everyone" |
| **Managers** | the managers, **Remove**; then the link row **Add a manager** | Note: "Managers add and remove members. Admins of Ontic Labs always can." (organization: "Owners and admins of Ontic always can.") |
| **Where Reviewers has access** | one row per reach: a workspace role (workspace avatar, "Ontic Labs", static "Viewer", "Workspace role"), a page share (page tile, "Design review", "Can edit", "and its 3 subpages · shared by Mira"), a type share ("Every Task", "Research · type share") | Bounded by what the caller sees (accounts.md GR7): others get one last row **"And places you can’t see"** without a count. Note: "Each member gets the highest level of all their routes: their own shares, their groups and their role." |
| **Invite links that add people to it** | the link rows of §1.5 | Only when one exists |
| Danger | **Delete group** (`errorContainer` tile) | Managers who are Admins of the scope; see §1.4 |

- **Not a manager** (state "Not an admin"): the same page without actions or Remove buttons, ending with the lock note "Only Engineering’s managers and Ontic’s admins change who’s in it."

### 1.4 Create, rename, delete, add people

- **New group** (dialog, max 440 dp): a **Name** field (1–60 characters, unique in its scope, error inside the segment: "Ontic Labs already has a group called Reviewers"); for organization Owners and Admins (or members when Ontic allows it) a full-width button group **Use it in: Ontic Labs | All of Ontic** (the second creates an organization group directly); an **Add people** field with chips; the note "You manage it. Nobody gets an invitation: people get access when something is shared with the group." Actions Cancel · **Create**.
- **Rename**: one field; note "Everyone who can share with it sees the new name at once." Cancel · **Rename**.
- **Delete** (wide dialog, What changes): lede "Everything shared with Reviewers goes away: 2 pages in Ontic Labs. People keep what they have in other ways. This can’t be undone."; **What changes** ("Anna Novak · Guest · Can edit → no access · 2 pages"); **No change** ("Ben Hartmann · Keeps can edit, shared with him directly"); note "Counts only pages you can see"; Cancel · **Delete** (`errorContainer`). No Undo (accounts.md GR2: the entries are deleted with the group).
- **Add people** (dialog): the segmented picker field with chips and, below it, **Members of Ontic Labs** as rows with check boxes; note "Others: type their exact username. Someone outside Ontic becomes a guest." Cancel · **Add**. Snackbar: "Noah Fischer added to Reviewers. No invitation is sent; they have access now."

### 1.5 Invite links (workspace)

- **List:** rows with the approved link tile (`tertiaryContainer`, `link`): headline "Editor · Reviewers" (the role, then the groups), supporting "3 of 10 used · until 1 December · by Jan", trailing **Copy** (`content_copy`, hidden when used up) and `chevron_right`. A used-up link gets the tag **Used up** (`errorContainer`). Revoked and expired links leave the list (they stay in the audit log). Note: "People who open a link and sign in join Ontic Labs. A link stops after its last use or when it expires."
- **New invite link** (a page in the pane, breadcrumb "Members & Groups ›"):
  - **People who join get:** "Role in Ontic Labs" with a button group **Admin | Editor | Viewer | Groups only** (the supporting line is the role's description; "Groups only" reads "Join Reviewers only; they see what the groups reach, not the whole workspace"); then one switch row per **workspace group**. Note: "Only groups of this workspace. Ontic’s invite links add people to Ontic groups."
  - **Limits:** **Maximum uses** **1 | 10 | 50 | Custom** (Custom shows a number field, at most 1,000) and **Expires** **1 day | 7 days | 30 days | Pick a date** (at most 30 days, the A5 bound), with "On 24 November" as the supporting line.
  - **Account: Member | Guest** (shared organization workspaces; 2026-12-01, replacing "Also add them to Ontic"): a full-width connected button group, the first row of "People who join get", as Invite someone's Account group.
    - **Member** (default): they join Ontic and Ontic Labs ("They join Ontic and Ontic Labs"; made by someone who isn't an Owner or Admin of Ontic, outsiders join Ontic Labs only, as before).
    - **Guest**: new accounts are **guest accounts** (guest-accounts.md: no workspace of their own, invited by the link's creator); the role group drops Admin ("Role in Ontic Labs, at most Editor"; Admin turns into Editor); a **Remove the account** row **Never | In 30 days | In 90 days** (default 90, counted from when each account joins). Each account made from the link counts toward the creator's **guests per member** (Owners and Admins: no limit, as invites). Only people who may invite guests choose it; otherwise Guest is disabled and the Account row's supporting line says why (guest-accounts.md §13's reasons). People who already have an account join the workspace as with Member, without joining Ontic.
    - **Stored links** made before carry no Member | Guest: they keep their behaviour (the workspace, plus Ontic when "Also add them" was on) and read as Member. API: `CreateInviteLinkRequest.account` / `removeAfterDays`, `InviteLinkSummary.account` / `removeAfterDays`, `InviteLinksResponse.mayInviteGuests` / `guestInviteRefusal`; the older `alsoJoinOrg` is still taken.
  - **New people:** **People without an account can create one** (Member: only when the server setting "Organization and workspace admins may invite new users" is on; Guest: whenever Guest may be chosen, "A guest account each, counted toward your guests"). A Guest link's join page adds "A guest account, if you’re new" for signed-out visitors.
  - Actions at the page's end: Cancel · **Create link** (FilledTonal).
- **Created:** the page becomes "Invite link created" with the URL segment (`cloud.onticlabs.io/join/T7vQ2mXp9LkA`, mono) and a tonal **Copy**, the note "It works until it’s used up or expires, and you can copy it again from Invite links.", the summary, and **Done**.
- **A link's page:** URL segment with Copy (the token is kept sealed, as G-SH1); **Uses** "3 of 10 used" with a 4 dp meter (`error` when full); **People who join get** (static rows); **Limits** (editable at once; note "Changes apply to the next people who join."); **Who joined** (avatar, "Joined 15 November · new account", trailing **Remove**, which asks; note "Removing someone here doesn’t give the use back."); **Manage**: Reset link, Revoke link (with Undo; "People who joined stay").
- **Used up:** a warning banner "All 10 uses are taken. Nobody else can join with this link." with **Allow 10 more**.
- **Personal workspace:** the role group is **Groups only | Viewer | Editor**, Groups only first and selected: a family link joins Family without making anyone a member of Jan’s notes.

### 1.6 A member's page: Why, with actions, and their groups (round 1)

Breadcrumb "Members & Groups ›", title the person's name, subtitle "@lea · Viewer of Ontic Labs through Engineering". Page actions (Admins): **Add to a group** (tonal, `group_add`, opens the group menu) and **More** (Remove from Ontic Labs, disabled with "Ends the direct role; groups still count" when there is none; **Block from Ontic Labs…**).

| Section | Rows |
|---|---|
| **Why Lea is a viewer** | the `explainAccess` reasons as in the Share dialog's Why (40 dp tiles; a group reason uses the group's avatar; **Decides** on the decisive one); note "The highest role wins: a direct role and the roles of a person’s groups. A block beats them all." |
| **Change it** (Admins) | **Direct role** with a trailing role button ("None", support "None: the role comes from Engineering. A direct role adds to it; the highest wins"); **Add to a group** (opens the menu); **Block from Ontic Labs** (`errorContainer` tile, "Beats every group, role, link and share") |
| **Groups** | one row per group the person is in, with scope and what it gives here ("Ontic · 12 members · Viewer of Ontic Labs"), trailing **Remove** (takes them out of the group, with Undo; Admins, for workspace groups and the Ontic groups they manage; SSO groups show a lock with "From Okta: change it there"); the row opens the group; last, **Add to a group** |
| **Reach** | "214 pages, 12 editable · Within what you can see" (`reachOf`) |

- **The group menu** (`HikiMenu`): "Groups of Ontic Labs" and "Ontic groups" (the latter only for groups the caller manages, or every Ontic group for Ontic's owners and admins); each item "Engineering · Ontic" with its size; groups the person is in show "In it" and are disabled; SSO groups are disabled ("From Okta: change it there"). Picking one: "Lea added to Design guild. Access applies now; nobody gets an invitation" with Undo.
- Implicit admins and the personal owner get the page without actions, ending with the lock note "Owners and admins of Ontic can’t be blocked or restricted here."

### 1.7 Block (round 1; accounts.md GR13)

- **From:** a member's page (Change it, More), the members list's role menu, the Share dialog's Why (§2.4), and the organization scope (§3.4).
- **The dialog** (wide, What changes, the body scrolls between the pinned headline and actions): "Block Lea from Ontic Labs?", lede "Lea loses all access to **Ontic Labs** at once, even through groups, their role, links and pages shared with them. Unblock any time to give it back."
  - For Ontic's owners and admins, a full-width button group **Block from: Ontic Labs | All of Ontic** (its support: "This workspace only" / "Every workspace and group of Ontic").
  - **What changes**: "Ontic Labs · Viewer via Engineering → blocked · 214 pages", "Design review · Can edit via Reviewers → no access", "Link “Members of Ontic” on Budget · Can edit → no access, even though they hold it"; for All of Ontic also each other workspace and "Ontic · Member → blocked".
  - **Kept, but ignored**: their groups, "Stays a member · ignored in Ontic Labs, still works in other workspaces".
  - A warning banner: "Lea can’t rejoin through invite links or Browse while blocked. They aren’t told why: they get the same “not found” as anyone without access."
  - An optional **Note for admins** field (shown in the Blocked list's Why, never to the person).
  - Note "Counts only pages you can see"; Cancel · **Block** (`errorContainer`).
- **After:** the person leaves Members and appears in Blocked; snackbar "Lea Brandt is blocked from Ontic Labs. Access ended on every device" with Undo (= Unblock).
- **Elsewhere:** a group's page tags a blocked member "**Blocked**" with "Blocked from Ontic Labs: Engineering gives Noah nothing there"; the Share dialog's expanded group shows "Blocked: group access ignored".
- **Not offered** for exempt people (organization Owners; organization Admins inside a workspace; the personal owner); the menus leave the item out rather than disabling it, except in the organization scope, where "Owners can’t be blocked" explains the disabled item.

### 1.8 Phone and medium

- Phone: the approved list-first flow; Members & Groups is a page with the back arrow; the tabs are the full-width group; a group's page and a link's page are one level deeper (back returns to Members & Groups, then to the list). Page actions go under the head.
- Medium (760 dp): the full-screen two-pane dialog (sidebar 280 dp).

## 2. The Share dialog with groups (ui-share.md, approved; additions only)

### 2.1 The picker

- The field's label becomes **"Add people or groups"**; the placeholder "Name, username or group".
- **The dropdown** (`HikiMenu`, as wide as the field):
  - **Kind filter** (alternatives, switch "Kind filter"):
    - **A · Filter chips at the top (recommended):** **All | People | Groups** (M3 filter chips, 32 dp, the selected one with a check, in the menu's tertiary tones). The choice is kept while the dialog is open.
    - **B · Sections only:** no chips; the sections below are the only separation.
  - **Members of Ontic Labs**: people as approved (24 dp avatar, name, "@lea").
  - **Groups**: each item's label carries its scope, "Engineering · Ontic", "Reviewers · this workspace", with "12 members" (and "· from Okta") as its second line. Only groups usable here are offered: this workspace's groups and, in an organization workspace, the organization's groups (accounts.md GR4). Matching is by name prefix and word prefix.
  - **Everyone in Ontic** stays last (it is a group-like subject), in the Groups filter too.
  - No match: "No member or group matches" / "No group matches", with "Others: type their exact username".
- **A picked group** is an input chip with the group's 24 dp avatar. An info segment follows the field: "Board’s 4 members get access at once. Nobody gets an invitation; people outside Ontic Labs find it in Shared with me." The default level for groups is **Can view** (people keep Can edit), because a group is many people.
- After Share: "Shared with Board. Nobody gets an invitation; they have access now."

### 2.2 Who has access

- **Order:** You, Admins via Ontic, Everyone in Ontic Labs, **groups**, people, type shares (as approved, with groups where "Groups (later)" was).
- **A group row:** group avatar, name (+ SSO tag), supporting "Ontic · 12 members · via Projects" / "This workspace · 3 members"; trailing a 40 dp **expand** icon button (`expand_more`, rotates 180° with `fastSpatialSpec`; "Show members") and the level button.
- **Expanded members** sit under the row in the same connected list: 48 dp rows, the 24 dp avatar on the group's headline edge (72 dp in), name (+ **Guest**), "@user" trailing in 12 sp. The last row is **"6 more · Open Engineering"** (opens the group's page in Settings). A member row opens **Why** for that person. Measured: the avatar starts exactly at the group's headline (0).
- **Everyone in Ontic Labs** says "8 members, 4 of them through Engineering": members through a group's role count as members, and the members cap limits them too (accounts.md GR5).
- **People who have access only through a group** have no row of their own; the group row covers them.

### 2.3 A group's level menu

- Label: "Shared on Projects" (inherited), "Changed here · Can edit via Projects", or "Reviewers · this workspace".
- Full access, Can edit, Can view, Can comment (Later); then **No access** ("Restricts Engineering here and in subpages", inherited rows) or **Remove** ("Its members keep what they have in other ways", own rows), and **Open Engineering** ("Members, managers, where it has access").
- Lowering, No access and Remove go through **What changes** (§1.6 of ui-share.md already listed "No access on a group"): "Let Engineering only view?", lede "Engineering’s 12 members can then at most view **Budget** and its 2 subpages, unless they have more in other ways."; **What changes**: four members "Can edit → can view · 3 pages" and "6 more in Engineering · The same change"; **No change**: "Tomás Ruiz · Keeps full access: Editor of Ontic Labs", "Mira Kovač · Keeps full access: Admin of Ontic Labs", "Admins via Ontic"; Cancel · **Limit**.

### 2.4 Why

- **A group's row:** "Why Engineering can edit": "Can edit via Projects · Shared with Engineering on Projects by Jan, 3 October" (**Decides**), "Viewer of Ontic Labs · Engineering’s workspace role: every member can view"; note "Each member gets the highest level of all their routes: their own shares, their groups and their role."
- **A person reached through groups:** "Why Lea can edit": "Can edit via Engineering · Lea is in Engineering; shared with it on Projects" (**Decides**, with the group's avatar as the reason's tile), "Viewer of Ontic Labs · Through Engineering’s workspace role", "Can view via Reviewers"; note "Taking Lea out of Engineering takes this away at once. The highest level wins, and a block beats them all."
- **Actions in Why** (round 1; callers with Full, and the workspace actions for workspace Admins): a section **Change it** under the reasons, link rows: **Add Lea to a group**, **Give Lea a direct role** ("None now: her role comes from Engineering"), **No access to Budget for Lea** ("Beats her groups here and in subpages", question 8), **Block from Ontic Labs** (`errorContainer` tile; opens §1.7 over the Share dialog). The dialog keeps its single Done action.
- A person's level menu's **No access** now reads "Restricts Ben here and in subpages, even through groups" (question 8).

### 2.5 Without full access

- Group rows are static: no expand button, no level menu. Guests (Anna) see the group's **name and member count, never its members** (accounts.md GR7). Your own row says how you have access ("@anna.n · via Reviewers").

### 2.6 Elsewhere in sharing

- **View as** offers each group ("Engineering · as a member of the group"), computed with the group as the only extra subject.
- **Share on a type** (§2 of ui-share.md): its picker offers groups the same way (type grants to a group, Admins only).
- **Links** are unchanged.

## 3. Organization groups (the admin frame's organization scope; served pages, ui-admin.md)

The organization scope gains two areas under **People**: **Groups** (`groups`) and **Invite links** (`add_link`) (shown with a "New" tag in the mockup only). Organization Owners and Admins see them; a group's managers who aren't admins manage their groups from the app (§1.3, reached through any workspace where the group has access, or a later in-app organization screen, A32).

### 3.1 Groups

- Head "Groups", subtitle "Groups of Ontic. Anyone in Ontic can share with them; their managers and Ontic’s owners and admins change who’s in them."; page action **New group** (filled, `group_add`).
- Toolbar: search (40 dp) and filter chips **All | In Hiki | From Okta** (the last only when an identity provider exists).
- **Ontic groups**: rows (72 dp) "Engineering", "12 members · managed by Mira Kovač · in 2 workspaces"; Board with the Okta tag, "4 members · from Okta · in 2 workspaces"; trailing `chevron_right`. Note: "Only owners and admins create Ontic groups. Settings can let members create them too."
- **Workspace groups** · made inside one workspace: "Reviewers" with the workspace as a tag (`secondaryContainer` "Ontic Labs"), "3 members · managed by Jan, Mira", trailing **Promote** (text). Note: "Promote one to use it anywhere in Ontic. It keeps its id, members, managers and what it reaches." Organization admins see every workspace group of the organization's workspaces (they read those workspaces anyway, A30).

### 3.2 A group

As §1.3, with titles everywhere (organization admins read the organization's workspaces), plus:
- **Single sign-on** (SSO groups): "Okta group “board” · Synced 10 minutes ago · 4 members"; **Stop syncing from Okta** (tag **Later**, disabled): "Keeps the members it has; Hiki manages it from then on".
- **Danger zone**: Delete group (`errorContainer` button; What changes first). SSO groups can't be deleted while linked.

### 3.3 New group, Promote, Settings

- **New group** (served dialog): Name; **Managers** (chips; default the creator); **Members**; note "Anyone in Ontic can share with it. Nobody gets an invitation…"; Cancel · **Create**.
- **Promote** (wide dialog): "Make Reviewers an Ontic group?", lede "Anyone in Ontic can then share with it. It keeps its name, managers and what it reaches in Ontic Labs."; when it holds people outside Ontic, a warning banner "Anna Novak isn’t in Ontic, so she leaves the group. Ontic groups hold members of Ontic only." and **What changes** ("Anna Novak · Can edit → no access · 2 pages in Ontic Labs"); **No change** for the rest; Cancel · **Promote**. A name clash with an existing Ontic group shows the error in the dialog and asks for a new name.
- **Settings → Members**: the switch row **Members may create organization groups** (off: "Owners and admins create Ontic groups; managers keep managing theirs"; on: "Any member can create an Ontic group and manages the ones they create").

### 3.4 Members and Blocked (round 1)

- **Members** (the approved area) gains, per row, a 40 dp **More** after the role button: **Add to a group…** and **Block from Ontic…** (danger; "Every Ontic workspace and group"; for an Admin "An admin of Ontic: ends the admin role too (owners only)"; disabled for Owners: "Owners can’t be blocked"). The supporting line lists the person's Ontic groups. The Block dialog is §1.7 with the scope fixed to All of Ontic.
- **Blocked** (new area under People, `block`): head "Blocked", subtitle "People who can’t reach anything in Ontic or one of its workspaces, whatever their groups, roles, links or shared pages give. Nobody is told."; sections **Blocked from all of Ontic** (rows as §1.1 with Unblock) and **Blocked in one workspace** (the workspace as a tag, "by Mira, 16 November · Engineering: group access ignored there", Unblock; organization admins administer every workspace). Unblock applies at once with Undo.

## 4. Organization invite links and the join page

### 4.1 Invite links (organization scope)

- Head "Invite links", subtitle "Links that add people to Ontic, its groups and its workspaces. Each stops after its last use or when it expires."; **New invite link** (filled). Rows as §1.5 ("Member · Engineering · Ontic Labs", "4 of 25 used · until 30 November · by Jan"). Note: workspace admins' links live in each workspace's Members & Groups.
- **New invite link** (served wide dialog, the body scrolls between the pinned headline and actions):
  - **Role in Ontic**: **Member | Admin** (never Owner; never Guest: guests are tracked from grants, A8);
  - **Groups**: switch rows per organization group; SSO groups disabled ("From Okta: add people there");
  - **Workspaces** · optional: switch rows ("Ontic Labs · Joins as Editor · Closed"; Research, Leadership (Private)); the role is chosen per workspace (Viewer by default, the row's menu changes it);
  - **Limits**: Maximum uses **1 | 10 | 25 | Custom**, Expires as §1.5;
  - **New people**: People without an account can create one;
  - Cancel · **Create link**; then the "Invite link created" dialog with the URL and Copy.
- **A link's page**: as §1.5, with "People who join get": "Member of Ontic", the groups, the workspaces with their roles; **Who joined** offers **Remove from Ontic**; used up: "Its only use is taken." with **Allow 1 more**.

### 4.2 The join page (`/join/<token>`, served HTML in the approved login design)

- **Signed in:** the two-zone card. Left: "Join Ontic" (headlineLarge via `appTitle`; ui-settings.md §2.1.1), "Jan invited you to the organization Ontic on Ontic cloud.", the server identity at the bottom. Right: **You’ll get** (Member of Ontic; Engineering · Ontic group · 12 members; Ontic Labs · Editor), **Signed in as** (Felix Wong, "@felix.w", **Not you?**), the note "Nothing changes until you join. You can leave later.", then **Not now** (text) and **Join Ontic** (filled). Joining is the person's own act, so nothing is "New" afterwards; the app opens the first workspace.
- **Signed out:** the same list, then **Create an account** (tonal, only when the link allows new accounts) and **Sign in to join** (filled). Sign-in keeps the pending join in a short-lived `__Host-hiki_pending` cookie, as links do (A25), so no token goes into a query string.
- **No longer works** (used up, expired, revoked): "This invite link no longer works", "It was used up, it expired or it was revoked. Ask whoever sent it for a new one.", a 56 dp `link_off` tile, **Go to Ontic cloud**. An unknown token gets the generic 404 of ui-login.md instead, so guessing reveals nothing.
- A workspace link's page reads "Join Ontic Labs" with its role and groups.
- **Phone:** one page on `surface`, the pinned bottom column with the server container and the actions.

## 5. The "New" notice, Hide, Browse workspaces, Shared with me

### 5.1 New

- A workspace that appeared **without the person's own action** (through a group, or added by an admin) carries a **New** mark in the switcher: a 20 dp pill in `tertiary`/`onTertiary`, 11 sp semibold, trailing the item. It goes away once the workspace is opened, Got it is pressed, or it is hidden.
- **The notice** (alternatives, switch "Notice"):
  - **A · A banner in the pane on first open (recommended):** the approved sync banner shape (16 dp corners) in `tertiaryContainer` under the top bar: the `group` icon, the New pill, "You can see **Research** because you’re in **Engineering**, an Ontic group. It now syncs to this device.", then **Hide** and **Got it** (text buttons). It stays until one is pressed.
  - **B · In the switcher:** a first menu group "New for you" with the workspace ("Research", "Through the group Engineering · syncs to this device", New) and **Hide Research** ("Stops syncing it; bring it back from Browse").
- Several at once: one banner per opened workspace; the switcher group lists them all.

### 5.2 Hide

- **Hide** removes the workspace from the switcher on **all the person's devices**, stops syncing it, and deletes its local copy once its outbox is empty (with unsent changes it first asks to export, as A21's lost workspace). Snackbar: "Research is hidden on all your devices. Bring it back from Browse Ontic workspaces." with **Undo**.
- Nothing changes on the server's side of access: the group membership, the role, the shares stay; nobody is told.
- Hiding is available for every workspace except your own personal workspaces (the switcher's item menu, later, offers it too); only "New" ones show the notice.

### 5.3 Browse workspaces

- The TEMPORARY M8.6 dialog becomes "Ontic workspaces" (M3 dialog, connected lists):
  - **Hidden by you**: "Research · Through Engineering · hidden today · not synced", trailing **Show** (tonal); note "Hidden workspaces keep your access. Show one to sync it again; nobody is told either way."
  - **Open to join**: "Design system · Open · 8 members", **Join**;
  - **Closed**: "Finance · Closed · ask an admin of Ontic to add you" (disabled row).
  - **Done**.
- The switcher's "Browse Ontic workspaces" hint counts hidden plus joinable workspaces, and shows whenever either exists.
- Personal workspaces shared with you (Family's pages) are not workspaces you're a member of; their pages are §5.4.

### 5.4 Shared with me

- A page shared with you through a group lands in **Shared with me** (rail section and switcher group) with the **New** pill, and opening it shows the same banner: "Jan shared **Holidays 2027** with **Family**, a group in Jan’s notes. It now syncs to this device." **Hide** · **Got it**.
- **Hide** (also from the row's menu: Open, Hide "Stops syncing it; your access stays") removes it and stops syncing it. The section ends with **"1 hidden"** (`visibility_off`), whose menu lists hidden pages with **Show**.
- Hiding a page only applies where you're a guest (pages in workspaces you aren't a member of); members find shared pages in their tree.

## 6. Backend: what each screen reads and calls (accounts.md "Groups", GR9)

| Screen element | Function | Milestone |
|---|---|---|
| Members with their source | `MembersResponse.members[].roleSource` gains `group` with `viaGroups: [GroupRef]`; `MemberSummary.directRole` | GR-M2 |
| Groups of the workspace, Ontic groups here, their roles | `GET /api/v1/w/{id}/groups` → `WorkspaceGroupsResponse(own: [GroupSummary], organization: [GroupWithRole(group, role?, pageCount)], canCreate, canCreateOrgGroups)` | GR-M2 |
| A group's page | `GET /api/v1/groups/{groupId}` → `GroupDetail(summary, members, managers, canManage, canDelete, sso)`; `GET …/access?workspace=` → `GroupReach(entries: [ReachEntry(kind, workspaceId, title?, level, subpages)], hidden: Boolean)` | GR-M2 |
| Create, rename, delete, members, managers | `POST /api/v1/w/{id}/groups`, `POST /api/v1/orgs/{id}/groups`, `PATCH`/`DELETE /api/v1/groups/{groupId}`, `POST`/`DELETE …/members[/{userId}]`, `…/managers` | GR-M2 |
| Delete and role previews | core `previewGroupChange(command, actor, tree, affected)` → `AccessChangePreview` (as `previewCommand`) | GR-M1 |
| A group's workspace role | `PUT`/`DELETE /api/v1/w/{id}/members/groups/{groupId}` `{role}` | GR-M2 |
| Picker | `GET /api/v1/w/{id}/people?query=&kind=all\|people\|groups` → `PeopleResponse(people, groups: [GroupSummary(id, name, scope, memberCount, sso)])` | GR-M3 |
| Group rows, expand, why | `ShareDialogModel.groups: [ShareRow.Group(EffectiveEntry, memberCount, members?)]` (members only for callers who may see them); `explainAccess` reasons gain `ViaGroup(groupId, entry)` | GR-M1, GR-M3 |
| Invite links | `GET`/`POST /api/v1/w/{id}/invite-links`, `/orgs/{id}/invite-links`; `GET`/`PATCH`/`DELETE /api/v1/invite-links/{id}` (uses, joined); `GET …/address` | GR-M5 |
| Join page | `GET`/`POST /join/{token}` (served) | GR-M5 |
| New, Hide, Browse, Shared with me | `WorkspaceSummary.isNew`, `hidden`, `reachedVia`; `PUT`/`DELETE /api/v1/me/hidden/…`; `POST /api/v1/me/seen/workspaces/{id}`; socket `me.hiddenChanged` | GR-M6 |
| Member page: why, groups, actions | `GET /api/v1/w/{id}/members/{userId}` → `MemberDetail(summary, explanation, groups, directRole?, reach, blockable, canAddToGroups)` | GR-M2 |
| Block, unblock, the Blocked lists, the preview | `PUT`/`DELETE /api/v1/w/{id}/blocks/{userId}`, `/orgs/{id}/blocks/{userId}`; `GET …/blocks`; `GET …/blocks/{userId}/preview` → `AccessChangePreview` (core `previewBlock`) | GR-M1, GR-M2 |
| Organization scope pages | `/admin/o/{id}/groups[/{groupId}]`, `/admin/o/{id}/invite-links[/{linkId}]`, `POST …/groups/{groupId}/promote` | GR-M5 |

**Gaps (for accounts.md):**
- **G-GR1:** members lists need the group source per member (`viaGroups`), and the direct role separately, so "also Viewer via Engineering" can be drawn.
- **G-GR2:** "Where this group has access" needs a reach query bounded by the caller (`GroupReach.hidden` instead of counts).
- **G-GR3:** View as a group needs a synthetic subject (as G-SH6).
- **G-GR4:** the "New" state needs `user_seen` written by the server for joins the person made themselves (create, join, accept a link), so those never show New.

## Open questions, decided (the user, 2026-11-17: all as recommended)

1. **Members & Groups layout:** A (tabs Members | Groups | Invite links) or B (one page)? **Recommendation: A**, the lists stay short and the page action follows the tab.
2. **Group avatar:** A (circle with the group glyph) or B (rounded square with initials)? **Recommendation: A**: a group is people.
3. **Scope label:** A (first in the supporting line; "Engineering · Ontic" in menus) or B (a tag)? **Recommendation: A**, calmer; the tag repeats on every row.
4. **Kind filter in the picker:** A (All | People | Groups chips) or B (sections only)? **Recommendation: A**, as the user asked for a filter; B if the chips feel heavy in a dropdown.
5. **The notice:** A (banner in the pane on first open) or B (a "New for you" group in the switcher)? **Recommendation: A**: it explains where the workspace came from at the moment you look at it, and stays until answered.
6. **Default level for a picked group:** Can view (recommended) or Can edit like members?
7. **Invite link role "Groups only"** (join the groups, not the workspace): keep it (recommended; it is how Family works) or require a workspace role?
8. **Does a person-level "No access" on a page beat their groups?** (round 1) **Decided by the user: yes** (recommended), for consistency with blocks: it beats every route of that person on the subtree (groups, role baseline, Everyone in…, type shares, links they hold), never Admin. Details: accounts.md GR13 and GR12 question 6.

## Interpretations of the user's concept (to confirm)

- "Members & Groups" replaces Members in Settings; organization groups are created in the organization scope (or from the app's New group by organization admins with "All of Ontic").
- Workspace invite links can also be "Groups only", so a personal workspace can invite family into Family without making them members of the whole workspace.
- "New" also marks workspaces an admin added you to directly (they also arrive without your action); only joins you made yourself are never New.
- Hiding works for any workspace that isn't your own personal workspace, not only those reached through groups; page hiding applies to pages where you're a guest (Shared with me).
- Guests see a group's name and size in the Share dialog, never its members.

## Smaller proposals (no answer needed unless you disagree)

- Group names: 1–60 characters, unique per scope (case-insensitive); groups don't contain groups.
- Removing one member applies at once with Undo; deleting a group, lowering or removing its access previews first.
- Promote keeps the group's id, so every share stays valid.
- Invite link expiry at most 30 days (A5), uses at most 1,000; Reset keeps the count.

## Mockup-only behaviour

- People, counts, pages and tokens are fixed; "Would open …" snackbars stand in for navigation.
- Menus approximate `HikiMenu`; the Compose component is the source of truth.
- The organization scope shows "New" tags on Groups and Invite links to point them out.
- Every state is reachable from the bar; **Reset state** re-applies it.
