# One admin area and the admin account: UI spec

> Status: **approved by the user 2026-11-19** ("Yes this seems fine, go nuts"). **Reference HTML:
> `Protiki/admin-merged/admin-merged.html`**, a frozen copy; `mockups/admin-merged.html` (served on 18736) may keep
> changing. Where the reference and this document disagree, this document wins. **Built in M9.7 (2026-11-19).**
>
> Builds on [accounts.md](accounts.md) "Decided by the user, 2026-11-19" (items 14, 16, 19), the approved
> [ui-admin.md](ui-admin.md) (frame, components), [ui-groups.md](ui-groups.md) §3–§4 (organization pages) and
> [ui-login.md](ui-login.md) (the login card). This spec lists what changes.

## Common rules

- **Two kinds of viewer, never both.** The **admin account** (runs the server, no workspaces, never reads content;
  sidebar avatar `admin_panel_settings`; the footer button is **Sign out**) and **organization Owners and Admins**
  (normal accounts). `/admin` takes both; the account decides the sections. There is **no scope switcher**.
- The admin account's session has its **own cookie, scoped to `/admin`**, so a person's own sign-in in the same browser
  stays.
- **Confirm it's you** (re-authentication) before making an Owner and before revoking all agent keys. It asks for the
  password, plus the authenticator code only if the account has 2FA.
- Variants: the mockup's purple selects were left at their first option (**A**), which is what's approved: People as
  one page with filter chips; the admin account sees role tags read-only in Accounts; only the admin account disables
  accounts and resets sign-in; the admin account gets only "Revoke all agent keys" (no Agents page); agents grouped by
  person.

## 1. The admin account's sections

Overview (server health) · **Accounts**: Accounts (create, disable, delete, reset sign-in; role tags read-only, no
content), **Owners**, Sign-up & invites (pending sign-ups with Reject / Approve, 8 dp apart; on narrow lists two or
more trailing buttons wrap below the text, end-aligned), Sessions · **Data**: Backups, Storage · **Security**: Sign-in
& 2FA (incl. **Revoke all agent keys**, with Confirm it's you), Audit log (server events only), Server logs ·
**Server**: About (the server's name and image read-only: "set by its Owners in Ontic's Settings").

- **Owners** (admin account): the Owners, **Make someone an Owner** (picker, confirmation, Confirm it's you), **Remove
  Owner**. With one Owner, Remove is disabled with "Make someone else Owner first" and a warning suggests a second
  Owner. On an account page, Disable and Delete of the only Owner are disabled with the same reason and a banner links
  to Owners. **There is no "no Owner" state**: the organization never has fewer than one Owner.

## 2. Owners' and Admins' sections

Overview · **People**: People (one page, chips All / Owners & Admins / Members / Guests / Blocked; an **Owners**
section with Make someone an Owner and Remove Owner, the same last-Owner rule; role menu Owner / Admin / Member, Add to
a group, Block, Remove; Admins see Owners read-only), Groups, Invite links · **Content**: Workspaces (personal
workspaces as a count only), Share links (links to personal pages without titles) · **Access**: Who has access,
**Agents** · **Organization**: Settings (name and image, sharing and link policy; **no** personal-page sharing switch,
dropped), Audit log (organization events). "Require two-factor authentication" keeps Nobody / Owners & Admins /
Everyone and says it doesn't cover the admin account.

## 3. Agents overview (Owners and Admins)

All agents grouped by person: name, owner, keys, last used, workspaces and pages (counts); per agent **Revoke keys**,
per person **Revoke all keys**; an empty state. No page titles beyond what the viewer may see.

## 4. Transition (today's admins)

After the update, a person whose account holds the server role opens `/admin` and sees, in the login card, "Server
administration now has its own account": create it (username, password, then 2FA offered with **Skip**; the note that
their own account keeps its workspaces and Owner role but no longer runs the server; the CLI alternative
`hiki-server admin setup-link` as a note). Then "The admin account is ready", signed in as it. Their own account
opening `/admin` later sees the organization's sections with a banner saying where the server pages went. **Not now**
keeps the old account's server role until the admin account exists (a warning says so); the server is never without an
administrator.

## 5. New server setup

Step 1 the admin account (2FA offered, skippable) · Step 2 **your own account** (name, username, password), which
becomes the organization's Owner — **no Skip** (the user, 2026-11-19: never a state without an Owner; Ownership can be
handed over later) · Step 3 your server (name; the existing `/setup/server` step) · Done.

## 6. Sign-in to /admin

The approved login card with the identity overline "Server administration": sign in, wrong password, 2FA. A Member
without an organization role opening `/admin` gets the generic "nothing here" card. The admin account opening the app
(`/`) gets a card saying it only administers the server, with a link to `/admin`.
