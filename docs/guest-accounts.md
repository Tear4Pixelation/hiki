# Guest accounts

> Status: **design, waiting for the user's review** (2026-11-28), from the roadmap item "Guest Account Role" (Feature,
> Medium, "needs discussing"). Mockup: `mockups/guest-accounts.html` (served on 18735), with an Alternatives panel for
> every open choice. **Built already** (any account type, approved by the item's text): §8, a deleted account keeps its
> name on what it wrote. Everything else waits for approval.
>
> Builds on [accounts.md](accounts.md) (A5 invites, A9 workspaces, decisions 14–19: one server is one organization, an
> account that isn't a member is a guest; personal workspaces; agents; the admin account), [ui-admin-merged.md](ui-admin-merged.md)
> (one admin area), [ui-share.md](ui-share.md) (the Guest tag), [comments.md](comments.md) and
> [notifications-api.md](notifications-api.md) (authors, @mentions), [ui-login.md](ui-login.md) (the join pages),
> [publish.md](publish.md).

The user's text: invite someone to sign up **without a personal workspace**, **meant for later deletion**; a new choice
in the admin panel, some backend, and a page for a user who has no access yet. A deleted guest keeps their comments
under their name, and so should every deleted account. A guest has no access by default and is added to pages or
workspaces.

## 1. What a guest account is

Hiki has three kinds of outsider today. A guest account is a fourth, the only one that is fixed at sign-up.

| | Member account | Organization guest (exists) | **Guest account (new)** | Link holder (exists) |
|---|---|---|---|---|
| How it starts | invite, sign-up, invite link, setup link | a member removed from the organization, or someone outside it added to one of its workspaces | **an invite marked Guest** (§2) | opens a share link |
| Account, password, 2FA, sessions | yes | yes | **yes** | no (a link session, a typed name) |
| Organization member | yes | no (`org_members` role `guest`, tracked from their grants) | **no, never by itself** | no |
| Personal workspace | one, made on first use | keeps the one they had | **none, and can't create one** | no |
| Sees | their workspace, Open workspaces, what's shared | only what's shared with them | **only what's shared with them** | the linked pages |
| Shown as | name | name + **Guest** tag | name + **Guest** tag (same tag) | "Lukas (visitor)" / "Visitor" |
| Ends | deleted by the admin account | deleted, or becomes a member again | **deleted by hand, optionally on a date** (§7) | link revoked or expired |

So a guest account **is** an organization guest from the first second, plus three rules: no personal workspace, no
workspace creation, and a marker (`account_type = guest`) so the admin area can list, convert and remove them. All
existing guest behaviour applies unchanged: exact-username search only (`GET …/people`), no member lists, no groups in
the picker, "Allow guests" gates them (403 `guestsNotAllowed`), the schema closure for types, the Guest tag.

## 2. Creating a guest invite

**The admin account** (Accounts → Sign-up & invites → **Invite**): the existing dialog "Invite someone" gets one new
first row, **Account**, a connected button group **Member | Guest** (Member selected). Choosing Guest:

- hides "Also join a workspace" (a guest joins nothing by itself; people share with them afterwards, §5), unless ★Q3
  says otherwise. (The old checkbox "Also add them to the workspace's organization as a member" is gone, 2026-12-01:
  one server is one organization, so Member always joins it as a Member and its workspace as a member of it);
- shows **Remove after**: a select *Never · In 30 days · In 90 days · On a date…* (★Q6);
- keeps Username (optional) and Expires (the link's own expiry, ≤ 30 days).

The link page ("Invite link ready") says "Single use · guest account · expires in 7 days". The open-invites list shows
a **Guest** tag on guest invites.

**Owners and Admins** (People → **Add people**): Add people already takes a username; for "someone new" it offers an
invite link. That link gets the same **Member | Guest** group (★Q2: Owners and Admins may invite guests; the server
setting "Owners and Admins may invite new people" covers both). A guest invite made from a workspace's or page's
context can carry **one** share: "and give them access to <page> · Can comment" (★Q3).

**Open sign-up never makes guests**; a guest always comes from an invite.

## 3. Sign-up

The invite page (`/invite/<token>`, ui-login.md's two-zone card) is the same form (username unless fixed, display name,
password, then the optional 2FA offer). Only the left zone changes:

- step label "Joining as a guest", title **"Join Ontic as a guest"**, lede "**Mira Kovač** invited you. You'll see only
  what people share with you." If a remove-after date is set: "This account is meant to be temporary: it's removed on
  12 January." (★Q6)

On submit the server creates the user with `account_type = 'guest'`, **does not** add an `org_members` row and **does
not** create a personal workspace. The audit event `account.signedUp` gains `as: guest`. The 2FA offer follows; then
`/welcome` → the app.

## 4. "No access yet": the guest's landing page

A guest with nothing shared lands in the **app** (web, desktop, phone), not on a served page (★Q4, Alternative B: a
served `/welcome` page until something is shared). The app shell has no workspace to open, so it shows a full-pane
empty state instead of a page:

- sidebar: the account header (name, avatar, Guest tag), **Inbox**, a "Shared with me" section that's empty;
  no New page, no Templates, no workspace switcher entries, no "Create workspace";
- pane: an icon tile (`hourglass_empty`), **"Nothing shared with you yet"**, "You're a guest on Ontic. When someone shares
  a page or a workspace with you, it appears here and in your inbox." Then a copy row **"Your username @lukas.g"** with
  Copy, since people add guests by exact username, and "Invited by Mira Kovač" (Hiki has no messaging, so the page
  only says who to ask);
- the inbox works from the start: a share notifies (existing `share.added` items), and the socket's workspace list
  nudge makes the shared workspace appear without a reload (as today for organization guests).

Phone: the same content in the single pane; the sidebar is the drawer. Once anything is shared the empty state is never
shown again; if every grant is later removed, the same page comes back with "Nothing is shared with you any more".

## 5. Giving a guest access

Nothing new in the permission model: a guest account is a user subject.

- **Pages: Share dialog.** Add by **exact username** (as for every non-member); the row shows the **Guest** tag. The
  dialog's existing info segment "Lukas isn't in Ontic and becomes a guest" applies. "Allow guests" off: refused as now.
- **Workspaces: Members & Groups → Add**, by exact username, with a role. A guest with a role sees the workspace's pages
  by that role but no member list (built 2026-11-17 for organization guests). ★Q5: cap a guest account's role at
  **Editor** and its page level at **Can edit**.
- **@mentions:** a guest is found by exact username only (they are never listed in the @ menu by prefix for others,
  unless they already have access to the page, the existing `hasAccess` rule). "Share and mention" works as for anyone.
- **Groups:** a guest may be put in a group by an Owner or Admin (existing behaviour for organization guests).

## 6. What a guest account can't do

| Action | Guest account | Why |
|---|---|---|
| Create a workspace (personal or shared) | **no** (403 `guestAccount`; the UI hides it) | the item's core rule |
| Get a personal workspace on first `GET /api/v1/workspaces` | **no** | same |
| Search people by prefix, see member lists, see groups in the picker | no (existing organization-guest rules) | |
| Own agents, MCP keys, OAuth connections | **only where a page share allows it** (Q7, decided 2026-11-30) | the per-page "May add agents" on their share; keys and OAuth connections end when the account is disabled or deleted |
| Full access, workspace Admin | **no** ★Q5 (capped at Can edit / Editor) | no sharing onward, no links, no publishing, no Delete forever |
| Publish (publish.md needs Full) | no, follows from ★Q5 | |
| Create share links, invite links | no, follows from ★Q5 | |
| Comment, react, be mentioned, use the inbox | yes, where shared with Can comment or more | |
| Change own name, password, 2FA, sessions | yes (`/account`) | |
| Delete own account | ★Q9 | |

## 7. Ending a guest account

- **Manual delete** (always): the admin account's Accounts page gets a **Guests** filter chip; a guest's account page
  shows "Guest account · invited by Mira Kovač · remove after 12 January" and the existing **Delete** (re-auth).
- **Remove after** (optional, ★Q6): a date set on the invite or later on the account page. 7 days before, the admin
  account's Overview lists "1 guest account is due for removal". On the date the account is **disabled** (sessions end,
  shares stay inert), not deleted; the Overview then offers **Delete 1 expired guest** (re-auth). Alternative B: delete
  automatically on the date.
- Deleting a guest is the existing `deleteUser` (tombstone). ★Q8: on delete, also remove the account's page entries and
  workspace member rows (today they stay and render "Name (deleted)" in Share and Members).

## 8. Deleting an account keeps its name (all accounts) — **built**

Before: the tombstone kept `users.display_name`, but every place that named a user swapped it: "Deleted user" (share
dialog, members list, admin Workspaces' owner), "Former user" (inbox actors); the MCP `list_comments` showed the bare
name. In the app, comment authors are resolved from the people the client knows, so a deleted author fell to "Someone".

Now (commit on branch `guest-accounts`): **`ShownNames.of` / `User.shownName`** gives "**Name (deleted)**" for a
tombstone and the plain name otherwise, used by: the share API's names, `GET …/members`, the admin Workspaces owner,
MCP `list_comments` (person and agent owner), inbox actor names, conflict copies' "from <name>", the move dialog's
subjects. No migration (the column was always kept). Tests: `AccountAdminTest.disablingSignsOutAndDeletingLeavesATombstone`
(name kept, marked), `McpCommentsTest.aDeletedAccountsCommentsKeepItsName` (a person comments, is deleted, the comment
still reads "Maria (deleted)").

What keeps the name: comments and replies, reactions' "who reacted", inbox items, @mention chips (the Markdown keeps the
name typed; the chip renders the current shown name), conflict copies, page history authors, members/share rows until
removed (★Q8), the audit log (by id, rendered with the shown name). What does **not** list a deleted account: people
search, the @ menu, Add people, groups' member pickers (all `status = Active` already).

**Gap found (app, not built):** `StoreCommentsRepository` fills its author names **only** from the @ menu's people
search, so in the app every other person's comment reads "Someone" until the @ menu has been opened, deleted or not.
Fix with the members list (`MemberNames`, as images use) plus a small names endpoint for authors who aren't listed
(`GET /api/v1/w/{id}/names?ids=…`: shown names of users who authored visible comments, deleted ones included). Needed
for §8 to be true in the app; it is a client change, so it waits for approval with the rest.

★Q10 display: "Name (deleted)" as text (built; works in every surface, MCP and plain text) vs the plain name with a
greyed avatar and a "Deleted" tag where there's room. ★Q11: an "Also erase the name" choice on delete, for a person who
asks to be forgotten: the display name becomes "Former user" (the tombstone keeps only the id and username).

## 9. Converting

- **Guest → member** (Owners and Admins: People → a guest account's menu → **Make member**; the admin account cannot,
  roles are the organization's): adds the `org_members` row (Member), sets `account_type = member`, clears remove-after.
  The personal workspace appears on the next `GET /api/v1/workspaces`. Audited `account.madeMember`.
- **Member → guest account:** not offered (★Q12). Removing someone from the organization keeps making them an
  organization guest with their personal workspace, as today.

## 10. Data model, API, migration

- **`accounts.db` 13** (renumbered at the 2026-11-30 merge from the placeholder 14):
  `ALTER TABLE users ADD COLUMN account_type TEXT NOT NULL DEFAULT 'member'` (`member` | `guest`; the admin account
  stays `kind = admin`), `ALTER TABLE users ADD COLUMN remove_after INTEGER`, index on `remove_after`.
  No workspace schema, OPS or client migration (none
  needed).
- `InvitePayload` / `InvitePayloadOfLink` (JSON, no migration): `guest: Boolean = false`, `removeAfter: Long? = null`,
  optional `share: {workspaceId, pageId, level}` (★Q3).
- `User.accountType`, `User.removeAfter`; `Enrolment` skips the organization join for guests;
  `Workspaces.ensurePersonal` and `POST /api/v1/workspaces` refuse guests (403 `guestAccount`); role and level caps
  in the access commands (409 `guestCap`, ★Q5); agents only where a page share carries "May add agents" (Q7, built on
  branch `page-agents`: workspace schema 24).
- Wire: `AccountSummary.accountType` (the app hides workspace creation and Settings → Agents);
  `PersonSummary.kind = guest` already exists; admin pages: Guests chip, account facts, Overview notices.
- Daily job: disable guests past `remove_after` (★Q6), audit `account.expired`.
- Audit: `invite.created` (`guest`), `account.signedUp` (`as: guest`), `account.madeMember`, `account.expired`.

### 10.1 The seam as built (branch `guest-accounts-backend`, 2026-11-30)

Wire types: `core/accounts/GuestWire.kt` (`AccountTypes`, `GuestRefusals`, `GuestLimits`, `GuestInviteShare`,
`CreateGuestInviteRequest`, `GuestInviteCreated`, `DeleteOwnAccountRequest`), plus new fields on `MeResponse` and
`OrgGuestSummary`. "Guest" = someone with an account who isn't an organization member; link holders are never called
guests here.

**Migration:** `accounts.db` 13 (renumbered from the placeholder 14 at the 2026-11-30 merge;
no security branch took an accounts.db number): `users.account_type TEXT NOT NULL DEFAULT 'member'`, `users.remove_after INTEGER`,
`users.invited_by TEXT` (who made the invite; "Invited by …" on the empty state and the account page), index
`users_remove_after(remove_after) WHERE remove_after IS NOT NULL`. No workspace schema, OPS or client migration.

**App API** (JSON, session or app token):

| Endpoint | Who | Answer |
|---|---|---|
| `GET /api/v1/me` | anyone | `MeResponse` + `accountType` (`member`/`guest`), `removeAfter`, `invitedBy` (shown name), `mayInviteGuests`, `mayHaveAgents` |
| `POST /api/v1/guest-invites` `CreateGuestInviteRequest` | Q2 (decided 2026-11-30, one check: `GuestInvitePolicy`): organization Owners and Admins while "may invite new people" is on (share optional, no limit); any other member only **with a page share** while "Members may invite guests" is on and below "Guests per member" | 201 `GuestInviteCreated` (link shown once); 403 `mayNotInvite` (guests, outsiders, disabled), 403 `membersMayNotInvite`, 400 `shareRequired`, 409 `guestLimitReached`; 400 `invalidRemoveAfter`, `invalidLevel` (`full` included, ★Q5), `invalidPropertyAccess` (share `propertyAccess` not `hidden` / `read` / `edit`), `invalidExpiry`; 409 `usernameTaken` / 400 `usernameInvalid`; share: 404 `notFound` (page not visible), 403 `needsFullAccess`, 403 `guestsNotAllowed` |
| `GET …/pages/{pageId}/share` | — | also `mayInviteGuests` (the share right here, guests allowed, the policy above), `guestInviteRefusal` (why not, to callers with the share right) and `guestsPerMember` (with `guestLimitReached`) |
| `PATCH /api/v1/orgs/{id}` | Owners, Admins | also `membersMayInviteGuests`, `guestsPerMember` (5, 10, 20, 50 or 100; else 409 `notPossible` + `invalidLimit`); audited `org.settingChanged` |
| `DELETE /api/v1/guest-invites/{id}` | the invite's creator | 200 `{"revoked":true}`; 404 otherwise |
| `DELETE /api/v1/account` `DeleteOwnAccountRequest` | a guest account, re-auth within 10 min | 200 `{"deleted":true}`; 403 `reauthRequired`; 409 `notPossible` for members |
| `POST /api/v1/workspaces` | — | guest accounts: 403 `{"error":"readOnly","reason":"guestAccount"}` |
| `GET /api/v1/workspaces` | — | guest accounts never get a personal workspace; the list holds only shared workspaces (`relation: guest`) |
| access commands, `PUT …/access/{userId}`, members | — | Full / Admin for a guest account: 409 `{"error":"notPossible","reason":"guestCap"}` |
| `POST /api/v1/account/agents`, `…/keys`, OAuth consent | — | a guest account without any page share carrying "May add agents": 403 `guestAccount` (keys of existing agents and OAuth consent alike) |
| `GET /api/v1/orgs/{id}/guests` | Owners, Admins | also lists guest accounts with nothing shared; each row has `accountType`, `removeAfter`, `invitedBy`, `active` |
| `POST /api/v1/orgs/{id}/guests/{userId}/make-member` | Owners, Admins | `OrgMembersResponse`; 409 `alreadyMember` (any non-member account may be made a member, a former member too); audited `account.madeMember` |

Adding a guest account to the organization any other way (People → Add people with its username, Make Owner) also
converts it (`account_type = member`, remove-after cleared, `account.madeMember`).

**Admin area** (server-rendered forms; the pages' markup is the UI side):

- `POST /admin/invites`: `account=guest` and `removeAfter` = `never` | `30` | `90` | `date` with `removeAfterDate`
  (`yyyy-mm-dd`); a guest invite carries no org/workspace part. `AccountAdmin.listInvites` rows carry the payload's
  `guest` and `removeAfter` (the Guest tag, "account removed after …").
- `GET /admin/users?filter=guests` (`UserFilter.Guests`); `AccountSummary.user.accountType`, `.removeAfter`,
  `.invitedBy`.
- `POST /admin/users/{id}/remove-after`: `removeAfterDate` (`yyyy-mm-dd`) or empty to clear; guest accounts only;
  audited `account.removeAfterSet`.
- `POST /admin/users/{id}/delete`: `eraseName=on` erases the name (★Q11, "Former user"); every delete removes the
  account's page entries and workspace memberships (★Q8).
- Overview: `AccountAdmin.guestsDueForRemoval()` (within 7 days) and `expiredGuests()` (disabled by the job);
  `POST /admin/guests/delete-expired` (re-auth) deletes them.
- `POST /admin/guests/{userId}/make-member` (organization Owners and Admins, the org People page).

**Expiry job:** `GuestAccounts.expireDue` runs in the server's hourly maintenance loop (idempotent) and disables active
guest accounts whose `remove_after` has passed, audited `account.expired` (actor `system`); disabling revokes sessions,
agent keys and OAuth connections as for every account. Shares stay (inert while disabled).

**No access for 30 days (Q2, 2026-11-30):** `GuestAccounts.expireWithoutAccess`, in the same loop: an active guest
account no workspace lists (nothing shared with it directly, through a group or a role) is marked
`users.no_access_since` on the first run that sees it so; access again clears the mark; after 30 days it is disabled,
audited `account.noAccessExpired` (actor `system`), and listed with the expired ones (Overview: "disabled after 30 days
without access", Delete). Enabling the account clears the mark. **Migration: `accounts.db` 14** (`users.no_access_since
INTEGER`, null for everyone; fixture `server24-accounts14`). No workspace schema, OPS or client migration.

**Sponsor:** the inviter is `users.invited_by` (already stored): "Invited by …" on the admin account's Guests list, a
guest's account page, the Overview notices, the organization's guests list (`OrgGuestSummary.invitedBy`) and the
guest's own "No access yet" page.

**Share dialog (app, built 2026-11-30):** an unknown name typed by someone with `mayInviteGuests` shows "No account named
“…”" with **Invite as guest** instead of the error; the invite view (People zone, cross-fade) takes the username
(prefilled from a typed username; an email leaves it to the guest), the page share's level (never Full) with its
Properties panel ("Can view properties" / "Can edit properties", guest default Can view; 2026-12-02) and agents
dropdown, Remove the account (Never / 30 / 90 days) and Link expires (1 / 7 / 30 days), then shows the single-use link
once. Without the right, the field's error says why (`guestInviteRefusal`).

**Caps, how:** core `PrincipalFacts.levelCap` (Edit for guest accounts, set by `AccountPrincipals` from the in-memory
`GuestAccounts` set; a stored Admin row counts as Editor), so no grant, group, Editor baseline or type grant gives a
guest account Full; and the writer refuses Full entries / type grants and the Admin role for them
(`PrincipalDirectory.capRefusalOf`, `CommandRefusalReason.GuestCap`, pre-authorized server commands included).

**Not built / open:** multi-use invite links (`/join/…`) never make guest accounts (only single-use invites do); the
§8 app gap (comment author names) is unchanged. Who may invite is decided (Q2, 2026-11-30) and lives in
`GuestInvitePolicy`.

**Audit:** `invite.created` (`guest=true`, `removeAfter`, `share` page id), `account.signedUp` (`as=guest`, on invite
use), `account.madeMember`, `account.expired`, `account.removeAfterSet`, `user.deleted` (`by=self`, `nameErased`).

## 11. Tests (when built)

Server: guest invite → sign-up → no `org_members` row, no personal workspace after `GET /workspaces`, 403 on create;
share to a guest → the workspace lists with `relation: guest`; caps (★Q5); remove-after disables; Make member gives the
personal workspace; leak suite: a guest account sees only its grants (`OrganizationLeakTest` style). App: the empty
state with no workspaces, then a share arriving by socket; guests see no workspace creation or Agents.

## 12. Open questions (★ = recommendation)

1. **Name of the role in the UI.** ★ "Guest" (the tag already used for organization guests; one word for both, since
   they behave the same). Alternative: "Guest account" in the admin area only.
2. **Who may invite guests?** **Decided 2026-11-30:** any organization member, but **only from a page they can share**
   (Full): the invite always carries that page share (level + agents choice). The inviter is the guest's **sponsor**
   ("Invited by …"). A guest with no access left for 30 days is disabled and listed as due for removal. Organization
   settings **Members may invite guests** (default on) and **Guests per member** (default 20, active guest accounts plus
   open guest invites), enforced by the server (`membersMayNotInvite`, `shareRequired`, `guestLimitReached`). No admin
   approval step. The admin account and Owners and Admins keep their rights (Owners and Admins: while "may invite new
   people" is on, with or without a share, no limit). Built on branch `guest-invites-members` (§10.1).
3. **Can the invite carry access?** ★ yes, one optional page share ("give them access to <page> · Can comment") when
   the invite is made from a page or workspace; the admin account's dialog carries none. Alternative: never, always
   share afterwards. **Property access (2026-12-02):** the share also carries `GuestInviteShare.propertyAccess`
   (`hidden` | `read` | `edit`, accounts.md A16), kept in the invite's `payload_json` (no schema change) and applied with
   the level at sign-up (`SetEntry` with it; stored as given, so `edit` counts only with Can edit). None: no stored
   value, the guest default (`read`) applies; invites made before keep that.
4. **Landing page.** ★ the app's empty state (A). Alternative: a served `/welcome` page until something is shared (B).
5. **Caps.** ★ guest accounts are capped at Can edit on pages and Editor in workspaces (no Full, no Admin): no sharing
   onward, links, publishing or Delete forever. Alternative: no caps (as organization guests today).
6. **Remove after.** ★ optional date; on the date the account is disabled and admins are offered Delete (A).
   Alternatives: delete automatically on the date (B); no dates at all, manual only (C).
7. **Agents and MCP for guests.** **Decided 2026-11-30:** per-page May add agents for guests and anyone without it;
   keys/OAuth of a guest end immediately when disabled or deleted. Built on branch `page-agents` (accounts.md 17 "Per
   page, on a share"): the flag on a person's or group's page share, inherited like the grant; disabling **any**
   account now revokes its agent keys and OAuth connections (deleting already did). The share dialog's switch awaits
   the mockup (Share screen of `mockups/guest-accounts.html`).
8. **On delete, remove the account's grants and memberships?** ★ yes for every account (rows of a deleted person are
   noise and keep counting in "Who has access"). Alternative: keep them, shown "Name (deleted)".
9. **Can a guest delete their own account?** ★ yes, from `/account` (re-auth), since it's meant to be temporary.
   Alternative: only the admin account deletes (as for members today).
10. **Deleted-account display.** ★ "Name (deleted)" as text (built). Alternative: plain name + greyed avatar + tag.
11. **"Also erase the name" on delete.** ★ yes, a checkbox in the delete confirmation, off by default.
12. **Member → guest account.** ★ not offered. Alternative: "Make guest account" (keeps the personal workspace
    read-only for the admin to delete).
13. **The app gap of §8** (comment authors "Someone"). ★ fix now as its own small item (members list + names endpoint),
    since it affects everyone, not only deleted accounts.

## 13. Invite discoverability (decided and built, 2026-12-01)

The user (2026-12-01): today a guest invite is found only by typing an unknown username in Share's people field and
pressing Enter; owners go People → Add people → "Someone new?" → Invite, admins `/admin` → Invite someone. "That is
TERRIBLE for discoverability." Mockup: `mockups/guest-invite.html` (Share, People page, Palette; states can invite /
setting off / limit reached; desktop and phone; light and dark; an Alternatives panel; `?screen=…&step=…` links).

Every entry below opens the **same existing views**: in the Share dialog the invite view of §10.1 (username, page
access with level and agents dropdown, Remove the account, Link expires → Create invite link → the link once with
Copy); on the People page the existing **Invite someone** dialog (Member | Guest).

1. **★ Invite row in the people field's suggestions.** As soon as anything is typed, the suggestions end with their own
   menu group: `person_pin_circle` **Invite "lukas.g" as a guest…**, supporting "A guest account sees only what you
   share". It shows **with matches too** (last, after Everyone in …), and at once for an email address (no search then:
   the email isn't a username, so the invite view leaves the username to the guest). Whatever is typed prefills the
   invite view's username when it is a valid username. Enter keeps today's behaviour (picks the first match, or shows
   the "No account named …" segment). The dropdown becomes as wide as the field **with** its joined buttons (today: the
   field only), so the row doesn't wrap. The field's resting label becomes **"Add people, or invite someone new"**
   (★Q-D1); the focused placeholder "Name, username, group or email".
2. **A visible entry without typing** (alternatives in the mockup):
   - **A ★ joined button**: **Invite** (`person_pin_circle`) joined after **Agent** at the field's end, 2 dp apart, same
     tone and height (FieldWithJoinedButton gets a second button). On a phone Agent and Invite become 56 dp icon
     buttons with tooltips, so the field keeps its room. Variant: Agent becomes **Add ▾** with Agent… / Invite a
     guest… (one button, one more click).
   - **B** a text button "Invite a guest…" in the People zone's foot, under the list.
   - **C** a row "Invite someone new" under Who has access, only while nobody is shared individually.
3. **People page (Owners, Admins):** a tonal **M3 split button** **Invite | ▾** before the filled **Add people**. The
   leading part opens Invite someone on Member; ▾ opens a menu **Invite a member…** / **Invite a guest…** (the dialog's
   Account group preselected). Alternative: one plain **Invite** button (Member | Guest chosen in the dialog). "Someone
   new?" in Add people stays.
4. **Command palette:** **Share: Invite a guest** (with a page open that the caller may share; opens the Share dialog
   straight on the invite view, username empty) and **People: Invite someone** (Owners and Admins; opens the People
   page with Invite someone). Both need new `CommandScope`s (★Q-D3).
5. **When the caller may not invite**, every entry still shows, **disabled, with the reason**: the suggestion row and
   palette rows as supporting text, the joined button / split button / text button as a tooltip (in B also as a 12/16
   note beside it), the C row as its supporting line. Reasons (from `guestInviteRefusal` / `GuestRefusals`):
   - `membersMayNotInvite`: "Your organization doesn't let members invite guests" (replaces "Only owners and admins
     invite guests in …");
   - `guestLimitReached`: "You've reached the limit of 20 guests" (the org's Guests per member; replaces "You've
     invited 20 guests, the most members may");
   - Owners and Admins with the server's "Owners and Admins may invite new people" off: "Invites by owners and admins
     are turned off on this server" (People page, palette).
   Without the share right on the page (`needsFullAccess`), the Share dialog has no picker at all, so nothing changes.

**Decided (the user, 2026-12-01):** every ★ below (D1–D5), with one change: the joined Invite button of entry A is a
**plus** (`add`), a 56 dp icon button joined after Agent (tooltip and accessible name "Invite a guest"; disabled, the
tooltip is the reason). Person rows keep the agents dropdown left of the level (levels aligned at the row end); the add
row stays level | Agents | Cancel | Share. Open invites count toward the guests-per-member limit (as built).

**Built (branch guest-invites-final; mockup frozen at Protiki/guest-invite/):**
- Share (`SharePeople.kt`, `ShareAgentsUi.kt` `InviteJoinedButton`, `ShareGuestInvite.kt`, `ShareDialogState`
  `inviteEntryShown` / `inviteDisabledReason` / `openGuestInvite`): the label, the plus button (on a phone Agent is an
  icon button too), the invite row (last; at once for an email, no search then; the dropdown as wide as the field with
  its buttons), the lede "For someone who isn't on <org> yet." when nothing was typed. The entries show when
  `GET …/share` sends `mayInviteGuests` or a `guestInviteRefusal` (guests off for the workspace: neither, no entry).
- Palette: `CommandScope.Share` and `People`; `PaletteCommand.disabledReason` (listed, reason under the label, never
  runs). "Share: Invite a guest" with a page open that the caller may share (`capabilities.share`), opening the dialog
  on the invite view (`ShareDialogState.opensOnGuestInvite`); "People: Invite someone" for Owners and Admins of the
  organization, opening `/admin/people?dialog=invite` in the browser.
- **One server addition** (the palette needs the reasons before any dialog loads): `MeResponse.guestInviteRefusal`,
  `guestsPerMember` and `peopleInviteRefusal` (`GuestRefusals.ADMIN_INVITES_OFF`, Owners and Admins only), kept in the
  app's account registry.
- People page: the split button (`AdminOrgPages.inviteSplitButton`); `?dialog=invite&account=guest` preselects Guest.
- Workspace invite links: **Member | Guest** replaces "Also add them to <org>" (ui-groups.md §1.5): Guest links make
  guest accounts (invited by the link's creator, so each counts toward their guests per member), at most Editor, with
  a removal date; stored links without the field keep today's behaviour and read as Member.

### Open questions (★ = recommendation)

- **D1. Field label.** ★ "Add people, or invite someone new" (the user's words; groups and agents are still found by
  typing). Alternative: keep "Add people or groups". On a phone the new label is cut ("Add people, or invite s…") with
  A; ★ accept it, since the joined Invite button says the same.
- **D2. Entry without typing.** ★ A (joined button, own button rather than the Add ▾ menu). B is easy to miss under a
  long list; C disappears after the first share.
- **D3. Palette names.** ★ "Share: Invite a guest" and "People: Invite someone" as asked (two new scopes, Share and
  People). Alternative within today's scopes: "Page: Invite a guest" and "Settings: Invite someone".
- **D4. Disabled vs hidden.** ★ disabled with the reason everywhere (as asked), except the palette for members, where
  "People: Invite someone" isn't listed at all (it's an Owners and Admins page).
- **D5. Typed text that isn't a valid username** ("to", an email): ★ the invite view opens with the username empty
  ("they choose one") and the lede names what was typed. Alternative: show the row only for 3+ characters.
