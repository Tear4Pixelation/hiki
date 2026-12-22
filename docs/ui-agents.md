# Agents, adding to a workspace, and personal workspaces: UI spec

> Status: **approved by the user 2026-11-19** ("Looks good"). **Reference HTML: `Protiki/agents/agents.html`**, a frozen
> copy of the approved mockup; `mockups/agents.html` (served on 18736, `http://192.168.0.51:18736/agents.html`) may keep
> changing. Where the reference and this document disagree, this document wins. Nothing here is built yet.
>
> Builds on:
> - [accounts.md](accounts.md) "Decided by the user, 2026-11-19" (items 14–18): one server is one organization,
>   personal workspaces share pages only, agents, adding sets access at once. The behaviour lives there; this document
>   is the screens.
> - [ui-groups.md](ui-groups.md) and [ui-share.md](ui-share.md) (approved): every component, row, menu and dialog is
>   theirs unless said otherwise. This spec lists only what changes.

## Common rules

- **Agents** use the `smart_toy` glyph: a 40 dp circle in `secondaryContainer` for one agent; a 40 dp rounded square
  (12 dp) for the **Agents** row of a page (it stands for every agent, as the workspace's square stands for every
  member). Keys use `key`.
- An agent's row always says whose it is: "Jan’s agent", or "Your agent" in your own lists. The tag **Agent** follows
  the name wherever people and agents are mixed.
- Agents never get **Full access**: their level menus offer Can edit, Can view and Remove only.
- **May add agents** is a switch row with the support line "Their own AI agents can be invited to pages they can see, never with more access than they have".
  For Admins it is static: "Always, as an admin". Rows of people and groups who may add agents carry a small **Agents**
  tag (`smart_toy`), Admins included.
- **The Add dialog's role defaults to Viewer** (as approved in the mockup).
- **Agents allowed** (decided 2026-11-24, [move-across-workspaces.md](move-across-workspaces.md) §4.4): Settings →
  the workspace's General page has an **Agents** group with one switch row, on by default. Off is a cap above every
  page's entries: no agent opens any page of the workspace, and pages moved there leave their agents behind (the Move
  dialog's "Agents aren’t allowed in X" pop-up). Admins change it; others see it read-only with "Only workspace admins
  can change this." Shown for hosted (signed-in) workspaces only, through `GET`/`PUT /api/v1/w/{id}/settings/agents`.

## 1. Members & Groups (shared workspace)

Changes to ui-groups.md §1:

- **One Add** (FilledTonal, page action) on the Members and Groups tabs replaces "Add a group" and "Add people". The
  dialog "Add to Ontic Labs":
  1. **People or groups**: one picker for people, workspace groups and the server's groups, each labelled with its
     scope; picks become chips. After a pick, the list hides until you type again.
  2. **Role**: the connected button group Admin | Editor | Viewer | **No role**, the selected role's description as
     the support line; No role reads "Only pages shared with them".
  3. **May add agents** (off; on and disabled for Admin).
  4. Note "People and groups you pick get both at once. Nobody gets an invitation."; Cancel / **Add**. A snackbar
     with Undo.
- **No role** is its own section on the Members tab (people with access to some pages only; guests are listed there).
  A member's own role menu stays Admin / Editor / Viewer.
- **Every group row** has the role button, workspace groups included: the four roles, a **May add agents** toggle,
  then Remove from Ontic Labs (Delete group… for a workspace group).
- **A member's page** and **a group's page** get the May add agents switch row. A member's page also lists
  **"<name>’s agents here"**: their agents with access in this workspace.
- **Invite links:** the editor has the May add agents switch under the role; "Groups only" is renamed **No role**.

## 2. Who has access (personal workspace)

Replaces Members & Groups in a personal workspace (settings sidebar item **Who has access**):

- Head "Who has access", subtitle "Jan’s notes · personal workspace · 3 people, 2 groups, 2 agents".
- Info banner: "Personal workspace: you share pages, not the whole workspace." with **Create a shared workspace**.
- **People:** "3 pages, 1 editable" (guests tagged); **Groups:** the server's groups ("Engineering · Ontic · 12 members
  · 2 pages") and personal groups ("Family · Your group · 4 members · 5 pages"), with **New group**; a note under it
  that a server group's membership is managed by its managers; **Agents:** your agents here ("Claude · Your agent ·
  Can edit on 4 pages", "Sorting bot · Your agent · Whole workspace").
- No role buttons. A row opens a **Pages** dialog listing the pages and levels; Family opens its group page.
- **No Agents row** on personal pages: only the owner adds agents there, so it would cap nothing.

## 3. Share dialog: Add agent, agent rows, the Agents row

Changes to ui-share.md §1 (and ui-groups.md §2):

- **Add agent** (alternative A, approved): a button **Agent** (`smart_toy`) joined to the people field, the same 56 dp
  height, 2 dp gap, the field's tone. (Alternative B, an Agents filter chip in the picker, was not chosen.)
- It opens a menu of **your own agents** (those already here disabled with "Here"), then **New agent…**.
- **New agent** opens inside the People zone, as the link editor does in the Links zone: a back arrow and "New agent",
  the **Name** field, then the created state: the key once (monospace, **Copy**), the warning banner "Shown once. Store
  it now; you can create another key later.", the **MCP config** snippet with Copy and the hint to paste it into the
  client's MCP settings, then the level (Can view | Can edit, Can view by default) and **Share** or **Not now** (keeps
  the agent without access here).
- **Agent rows** in Who has access: name + **Agent**, support "Jan’s agent · via Projects", level button (Can edit /
  Can view / Remove). Why explains the grant and the cap ("Never more than Jan can do here").
- **The Agents row**, after the members row: "Agents", "Any agent people bring · via Projects", level button Can edit /
  Can view / **No access** ("No agents here or in subpages"), with a Why.
- **Disabled Add agent**, its reason as a tooltip: "Admins decide who can add agents in Ontic Labs" (no permission),
  "Agents are off on this page" (the Agents row is No access).

- **Per-page "May add agents"** (decided 2026-11-30, accounts.md 17; backend built on branch `page-agents`, **the UI
  waits for the mockup's approval**: `mockups/guest-accounts.html`, Share screen). A person's or group's row gets a
  **May add agents** switch item in its level menu (below the levels, before Restore / Remove) for callers with the
  share right (`canSetAgentFlags`): "Their own agents can be added here and in subpages". Static "Allowed in the
  workspace" when `mayAddAgentsInWorkspace`; hidden for links and the members rows. Rows with it on append "Can add
  agents" to the supporting line. Sent as `setEntry` with `mayAddAgents`.

**Personal page:** no "Everyone in …" row and no Admins row; the page line reads "Personal · only the people you share
with"; the picker offers personal groups ("Family · Your group") and the server's groups ("Engineering · Ontic"); Add
agent works the same.

## 4. Account settings → Agents

A new item in the settings sidebar's account group:

- **List:** head "Agents", subtitle "AI agents that act for you through MCP. They only reach pages you share with them,
  and never more than you can."; **New agent**; a **Connect** row with the server's MCP address (Copy); one row per
  agent: "Claude · 2 keys · last used 2 hours ago · 6 pages in 2 workspaces". Empty state with New agent.
- **An agent's page:** **Rename**; **Keys** (rows "Claude Code · created 3 November · last used 2 hours ago" with
  **Revoke**; expiring keys say "expires 1 December"), **New key**: a dialog with the name and the expiry Never | 30
  days | 90 days, then the key once with the MCP snippet; **Where it has access**: one row per workspace and page with
  its level (changed from each page's Share dialog); **Delete agent** (danger, asks: every key stops working and every
  grant is removed).

## 5. Switcher

Per ui-app-identity.md, without the organization level: the personal workspace first with a **Personal** tag, then the
shared workspaces under the server's name ("Ontic"), then Browse workspaces.
