# Hiki: accounts, organizations, permissions and sharing (M8 backend)

> Status: design for M8, revised 2026-11-16 after the user’s review; 2026-11-19: one server is one organization, personal workspaces, agents ("Decided" 14–18; screens in [ui-agents.md](ui-agents.md)); 2026-11-17: guest icons, several servers and
> accounts, the web app's account screens ("Decided" 10–13, "Built 2026-11-17" after A36). **Built:** M8.1 (the permission core), M8.2
> (the row feed, see "Built in M8.2" under A18), M8.3 (authorization and filtered sync, see "Built in M8.3" after
> A23), M8.4a (the identity backend, see "Built in M8.4a" after A7) and M8.4b (the workspace registry, members and the
> multiplexed socket, see "Built in M8.4b" after it); the rest is design. The user's decisions are
> in "Decided" below and in VISION.md §5 (revised 2026-11-16) and §6 (security); they are not repeated as questions.
> Everything decided here without the user is marked **proposed** and collected, numbered, in "Proposed (decide with
> the user)" at the end. Proposals that were already open before the review and still wait for the user are marked
> **awaiting the user**. End-to-end holes are listed in "Gaps"; the top questions are in "Decisions still for the
> user" at the very end.
>
> Item IDs **A1–A37** are meant to be shared with the UI specs that follow (login, share dialog, switcher, members,
> settings, admin), like D1–D12 in [databases.md](databases.md). The first version of this document (items A1–A25,
> option W) is superseded; its numbers are not reused with the same meaning.

It builds on [operations.md](operations.md) (operations, outbox, `serverSequence`, rebase by unwind and re-apply,
snapshots, conflict copies, §8 security touchpoints), [ui-sync.md](ui-sync.md) (sync states, "Use the server's
workspace?"), [properties.md](properties.md) (types are workspace-global; set-based bulk changes touch every page of a
type, §2.3) and [databases.md](databases.md) (formulas read across pages through `pages(T)` and `page(id)`; the D4
engine runs on the client; the server evaluates nothing; rename follow-ups `formula.rewrite` and
`view.renameSharedField`, D12.4/D12.5). The server code it changes: `server/…/Security.kt` (one static token,
in-memory sessions, a server-wide login throttle, `HostOriginGuard`), `LoginRoutes.kt` (the no-JS login page),
`HikiModule.kt` (one workspace's routes and socket), `SyncService.kt` (one workspace, one writer),
`ServerDatabase.kt` (one `hiki-server.db` with `meta.workspace_id`).

## Decided (the user, 2026-11-16)

1. **Per-page permissions are first-class and can grant write.** "How often do you have a page in your workspace and
   you just want someone to invite someone else to edit it with you without showing them the rest of your
   workspace? … a separate shared workspace seems more like a workaround and less like a solution." So sync is
   **filtered by permission**: a principal's device receives exactly what that principal may see. The leak and
   complexity risks are known and accepted; the design has to contain them (A17–A23, A35).
2. **Real-time collaboration (RTC) comes later, and nothing chosen now may block it**: per-page subscriptions over one
   multiplexed socket, presence per page, fine-grained text operations (CRDT or OT inside block text) that slot in
   without changing the permission or sync layers, and authorization of every operation on the server, never at
   rendering. Every choice is checked in A29.
3. **Share links open the real web app**, a normal editor scoped to exactly what the link grants, not server-rendered
   HTML. Links carry conditions (password, expiry, audience: anyone, signed-in users, members, admins). A link holder
   is a **scoped principal with a grant** (view, edit; comment later). That is the same mechanism as a space whose
   users have different access levels, so **one permission model covers members, guests and link holders**.
4. **TOTP 2FA is optional for everyone, admins included.** Server admins may later be able to require it, as a
   setting.
5. **No email for now**, pluggable later.
6. **Notion-like ownership.** Personal workspaces are owned by a user (personal notes). Organization workspaces are
   owned by an organization, not a person, and administered by all of its admins (centralized knowledge). Both work
   the same way otherwise. Organizations have roles; workspaces have member roles; page-level grants extend or
   override them and are inherited down the page tree with explicit overrides. Enterprise (groups, SSO/SCIM, required
   2FA, audit) is planned for, not built.
7. **Storage and setup:** one SQLite file per workspace plus `accounts.db`; the migration keeps the existing workspace
   id; the first admin comes from a one-time setup link. "No shortcuts": designed properly, not as a stopgap.

Consequence, kept as a proposal: **formulas compute over what the viewer can see** (closed world per principal, as in
Notion), A23.

8. **The remaining design decisions are accepted as recommended** (row feed for everyone, members see the whole
   schema, admins can't be restricted and organization admins read organization workspaces, inheritance rules, who
   edits types, no offline copy for anonymous link holders, app sign-in through the system browser with PKCE).
9. **Backups must be simple and built in** (the user: "built in backups that are not this difficult"): automatic
   daily backups on by default, and everything (download, restore, restore from an uploaded file, restore of the whole
   server) from the admin panel, with no CLI needed. A33 is revised accordingly.

**Decided by the user, 2026-11-17** (built the same day; see "Built 2026-11-17" after A36):

10. **Guests see the workspace icon**, as they see its name (replaces proposal 119's members-only rule). Non-members
    without access still get nothing (404).
11. **The web app gets the account screens now**: the cookie session (`/login` on the same origin), the approved identity
    UI, Sign out through the server's logout, the revoked-session banner, offline editing, CSRF and `Origin` on every
    request. The web app served by a server shows **only that server and one account per browser**; "if you want your
    workspaces from another server, you'll just go to the URL of that server".
12. **Several servers and several accounts per server** (desktop and Android), each with its own tokens and local
    databases, switchable, the active one synced. This **reverses** two earlier rules: "the switcher shows only the
    current server" (ui-app-identity.md decision 5) and "signing in as a different user on the same server is refused"
    (M8.4b). The final switcher UI follows the user's approval of the redesign (ui-settings.md); a TEMPORARY grouped list
    stands in.
13. **A universal, officially hosted web client is planned** (not built): see "Hosted web client (planned)" after A36.
    Keeping logins in the browser is accepted ("that's what all other web apps do, including Bitwarden").

**Decided by the user, 2026-11-19: one server is one organization; personal workspaces share pages only; agents.**
Not built yet. These items supersede the parts of A8–A10, GR-4 / GR12.1 and the UI specs (ui-groups.md,
ui-app-identity.md, ui-share.md) that assume several organizations per server or members of a personal workspace;
those places carry a pointer here.

14. **One server is one organization.** Several organizations on one server only served a shared hosting service, and
    the user found the case for it too small: departments are groups and workspaces inside one organization, never
    separate organizations, or they can't share with each other's groups. So:
    - **Setup creates the organization.** The first admin names it and becomes its Owner. Every account that joins the
      server (invite, sign-up, invite link, later SSO) is a member; an account that isn't a member is a **guest**.
    - **Everything an organization managed belongs to the server:** members, groups, settings, the guest switch, later
      SSO and SCIM (set up once). The code keeps exactly **one `Organization` row** as their anchor (cheaper than
      removing the layer; nothing built breaks); the UI shows it under the server's name ("Ontic").
    - **Removed from the UI:** "New organization", the organization level in the switcher, the separate organization
      scope of the admin frame (merged into the one admin area). "Users may create organizations" goes away.
    - **Hosting later means one server instance per customer**, provisioned when someone subscribes (its own process,
      files and subdomain, a setup link for the first admin). Isolation from the operator is a promise backed by
      structure (no admin route reads content, A30; encryption at rest; audit; separate instances), not a technical
      guarantee: whoever has root reads the files unless content is end-to-end encrypted, which would rule out server
      search, formulas and the filtered feed. Hosting is a rework around the server, not inside it.
    - No migration: the only live instance (hronopik.de) has one user.
15. **Two kinds of workspace.**
    - **Personal workspaces:** one per user, private, even from admins (A30). People, groups and agents get access to
      **pages only, never to the whole workspace**: no workspace roles, no "Everyone in …" members row, invite links
      only for pages. This is stricter than A9's "family workspace": a workspace for several people is a shared
      workspace. **Exception:** the owner's **own agents** may get workspace-level access (they are capped at the owner
      anyway, 17).
    - **Shared workspaces** (formerly organization workspaces): every other workspace. Roles, groups with roles, the
      members row and invite links as built.
    - **Personal groups** ("Family") stay: the owner's own groups, usable for page shares in their personal workspace.
    - **The UI says it.** The switcher lists the personal workspace first with a **Personal** tag. Its Members & Groups
      becomes **Who has access** (the people, groups and agents with access to any page, each with "3 pages"; no role
      buttons, no Add to workspace) under the banner "Personal workspace: you share pages, not the whole workspace."
      with the action **Create a shared workspace**. The Share dialog has no members row and its header reads
      "Personal · only the people you share with".
16. **The server's groups can be shared with from a personal workspace, for pages only** (reverses GR-4 / GR12.1).
    Sharing a personal page with Engineering is the common case, and the alternatives (one person at a time, a copied
    group, moving the page) all go stale. Access follows the group's membership. It always works: the user dropped the
    server setting that could turn it off (2026-11-19; it was built in M9.2 and is to be removed). Someone in that
    personal workspace who isn't a member
    of the server sees the row as "Engineering · 12 people" without the member list.
17. **Agents (MCP).** An agent is a **new kind of subject** in the one permission model (§0), not a parallel system; the
    MCP server is a client of the same API, so `resolveAccess`, the footprint checks (A19, A20) and the row feed apply
    unchanged. Detailed design follows as its own item.
    - **Personal agents:** every agent has one owner, who invites it wherever they have access. **Each person adds
      their own**; a key is never shared between people. One agent may have several keys (one per client). Team bots
      owned by a workspace are out of scope for now.
    - **Adding needs only "may add agents" and access to the page** (the user, 2026-11-19): the owner may add their
      agent to any page they can see, even view-only, at a level no higher than their own there. People without Full
      access who may add agents get the Share dialog's field for **their own agents only** ("Add your agents") and a
      level button only on their own agents' rows.
    - **Explicit access only:** a new agent has none. Its access on a page is its own grants **capped at its owner's
      current access**, so it drops at once when the owner loses access or leaves.
    - **At most Can edit, never Full:** no sharing, links, members, settings or Delete forever. Workspace-level access
      (a role-like grant for agents) lets it create top-level pages and types (and add properties and choices); in a personal workspace only the owner's agents.
      At Edit it also lets it **create types and edit type definitions** while its owner may (role with `EditSchema`, or
      the owner's schema-Edit type grant for one type) (roadmap "MCP adding types", 2026-11-28; core `agentHas`,
      `agentSchemaLevel`). Without it an agent sees only its schema closure and edits no definition.
    - **"May add agents" is its own permission**, separate from roles (you may trust someone to edit but not their
      agent). It is given to people and groups when they are added to a workspace, and changed later on their page;
      the highest route wins, a block beats it. Admins always have it. Defaults: the personal owner yes; in a shared
      workspace only Admins until someone is given it.
    - **Per page, on a share** (the user, 2026-11-30; built on branch `page-agents`): guests, and anyone who doesn't
      have "May add agents" through their workspace role or groups, can be given it **on a person's or group's page
      share**. The flag is part of the entry and is inherited down the subtree like the grant (the nearest entry for
      that subject decides: an own entry on a subpage without it turns it off there; No access never carries it). On a
      page someone may add agents if they have the workspace-level permission **or** one of their shares there (their
      own or a group's) carries the flag. A block, "Agents allowed" off and the page's Agents row (No access) still win;
      **never for link holders** (links, the members rows and agents can't hold it). The agent stays capped at its
      owner's current access and at Can edit. The page flag never gives the role-like workspace-level agent grant (that
      still needs the workspace-level permission and a role).
      - **Who sets it:** whoever may change that share (Full on the page, so workspace Admins too); taking it away
        follows the same rule. Taking it away keeps agents already added (as with the workspace-level switch); they stay
        capped at their owner.
      - **Storage:** `access_entries.may_add_agents` (workspace schema 24, after RTC R5.3 (22) and the device owner (23, security review S1);
        RTC R5.4 moves to 25); existing entries off; no OPS change (entries never travel as
        operations). Core: `AccessState.pageAgentAdders`, `AccessTree.mayAddAgentsOf`, `EffectiveEntry.mayAddAgents`,
        `mayAddAgentsOnPage(facts, page, tree)`; `authorizeAgentGrant` checks it for page entries.
      - **API:** `setEntry`'s `mayAddAgents` (true / false; missing keeps what the subject has here, own or inherited,
        so a level change never drops it; 409 `notAnAgentSubject` for links, members rows and agents; 403
        `needsFullAccess` without the share right). The share dialog sends `mayAddAgents` and `inheritedMayAddAgents`
        on person and group rows, `mayAddAgentsInWorkspace` (only to callers who may change it), `canSetAgentFlags`,
        and the caller's own `mayAddAgents` now counts the page flag. Moves carry the flag with the entry.
      - **Audit:** `page.agentsAllowedSet` (subject id, `allowed`), in the organization's log or, outside
        organizations, the agents' log.
      - **Keys of disabled accounts:** disabling **any** account now revokes its agent keys (`agentKey.revoked`,
        `by=accountDisabled`) as well as its OAuth connections; enabling it again doesn't bring them back (new keys).
        Deleting already removed the agents with their keys and connections.
    - **An "Agents" row in a page's Who has access** (like the members row): Can edit / Can view / No access, inherited,
      so a page can refuse agents whoever brings them.
    - **Access key:** a bearer key (`hiki_agent_…` prefix), stored hashed, shown once, with expiry, last used, revoke and
      rotate, and its own rate limit. OAuth for remote connectors (claude.ai, ChatGPT) later, issuing the same agent
      tokens (built in M9.8: see "MCP" → "OAuth").
    - **A tool to ask what it may do** (`get_access`): reachable roots and, per page, view, edit, create subpages, and
      whether it can create top-level pages, from `capabilitiesOn`. Refused writes return clear errors too.
    - **UI:** agents are managed in the account settings (they belong to a person, across workspaces). The Share dialog
      gets an **Add agent** button segmented to the people field; it lists only your own agents and can create one
      (name, the key once, an MCP config snippet). Agents show in Who has access with an **Agent** tag ("Claude ·
      Jan's agent"); anyone with Full on the page may lower or remove one, only its owner adds it.
18. **Adding to a workspace sets access in the same step.** Members & Groups gets one **Add** for people and groups
    (both kinds of group): pick, then **Role** (Admin / Editor / Viewer / No role, "only pages shared with them") and
    **May add agents**, then Add, with Undo. Every group row gets the role button (today workspace groups have none).
    Invite links carry the agents switch too. Personal workspaces have no Add (15).
    - **Per page, in the Share dialog** (the user, 2026-11-30, alternative A of `mockups/guest-accounts.html`):
      "May add agents" on a share (17, "Per page, on a share") is **its own dropdown** ("No agents" / "May add agents")
      beside the level on person rows (static "May add agents" for people allowed in the whole workspace), and in the
      add-person flow's action row: Can edit | Agents | Cancel | Share (built on branch `guest-invites-members`).
19. **Server administration is its own account; one admin area** (the user, 2026-11-19; screens to be mocked up).
    - **A separate admin account** runs the server: no personal workspace, no organization membership, never reads
      content, signs in only to `/admin`. People's normal accounts hold organization roles (Owner, Admin, Member) and
      never the server role. So nobody holds both, and each account sees only its own sections of the panel.
    - **One admin area** instead of the server and organization scopes: no scope switcher, each page once (one
      Overview, Workspaces, Share links, Audit log; people and invites merged). The admin account sees the server's
      sections, organization Owners and Admins the organization's.
    - **Owners** are managed there by Owners and by the admin account (make Owner, remove), never below one: the last
      Owner can't be removed, disabled or deleted ("Make someone else Owner first"), so there is no recovery state.
    - **Owners set the server's name and image** (organization Settings; read-only for the admin account).
    - **2FA stays optional for the admin account** too (private people run servers); it is offered at setup.
    - Also there: an agents overview (all agents, owner, keys, last used; revoke all keys of a person or of the
      server).
    - **Transition:** today's server admins are also members (the first admin is Owner of the organization since
      M9.1). The update splits them: the existing account keeps its membership, roles and workspaces and loses the
      server role; a new admin account takes it over, created by that person on their next sign-in to `/admin` (or by
      a setup link from the CLI). New servers' setup creates both: the admin account, then the first person's own
      account as Owner.

    **Built in M9.7 (2026-11-19)** (screens: [ui-admin-merged.md](ui-admin-merged.md)). Code: `accounts/AdminViewers.kt`,
    `accounts/AdminAccountRoutes.kt`, `accounts/Enrolment.kt` (the admin account, the transition, setup step 2),
    `workspaces/Organizations.kt` (Owners), `workspaces/AgentService.kt` (agents administration), `admin/` (the pages;
    `admin/AdminViewer.kt`'s `AccountsAdminDirectory` connects them).
    - **`accounts.db` 6 → 7:** `users.kind` (`person` | `admin`). Existing server admins stay people's accounts that
      keep `server_role = 'Admin'` **transitionally**; creating the admin account (transition card or CLI link) moves
      the role off every person's account (audited `user.roleChanged`, reason `adminAccount`) and makes them Owners if
      the organization had none. The admin account has no membership, no workspace, browser sessions only.
    - **The admin cookie:** `hiki_admin` (`__Secure-hiki_admin` over https), `Path=/admin`, `HttpOnly`,
      `SameSite=Lax`. Under `/admin` it is read before a person's session cookie, so both can be signed in in one
      browser; anywhere else the admin account's secret answers 401 `sessionRevoked` reason `adminAccountOnly` (API,
      sync, socket, MCP), and the app shows it signed out with "only administers the server".
    - **CLI:** `hiki-server admin setup-link` prints a one-time link that creates the admin account (new servers, and
      the transition); it stops working once the admin account exists.
    - **Routes:** `GET/POST /admin/login` (the "Server administration" sign-in card; a signed-out `/admin` goes there),
      `POST /admin/logout` (the admin cookie only), `GET/POST /admin/account/transition`,
      `POST /admin/account/transition/later` ("Not now": a cookie for this browser session), `GET/POST
      /admin/account/2fa`, `GET/POST /admin/account/reauth`, `GET /admin/account/ready`, `GET/POST /admin/account/owner`
      (setup step 2, no skip), `GET /admin/account/no-workspaces`; the panel's `POST /admin/owners`, `POST
      /admin/owners/{userId}/remove`, `POST /admin/users/{id}/agent-keys/revoke`, `POST /admin/agent-keys/revoke-all`,
      `POST /admin/agents/{agentId}/revoke`, `POST /admin/agents/people/{userId}/revoke`, `POST
      /admin/notices/moved/dismiss`; the JSON API's `POST|DELETE /api/v1/orgs/{orgId}/owners/{userId}`, `GET
      /api/v1/orgs/{orgId}/agents` (counts of workspaces and pages, no titles), `POST
      /api/v1/orgs/{orgId}/agents/{agentId}/revoke-keys`, `POST /api/v1/orgs/{orgId}/members/{userId}/revoke-agent-keys`.
      `/admin/o/{orgId}/…` redirects to the one admin area.
    - **Viewers:** the admin account (and, until it exists, a person still holding the server role, with the warning
      "This server has no admin account yet") gets the server's sections; Owners and Admins the organization's; anyone
      else 404. A person whose account ran the server before sees on the organization's Overview where the server pages
      went, until "Got it". The agents overview's menu opens Who has access with the agent picked (counts per shared
      workspace). Confirm it's you asks for the authenticator code only for accounts with 2FA.

**MCP: the agents' endpoint (built in M9.5, 2026-11-19; design note `research/mcp-practices.md`).** Code:
`server/…/mcp/` (`McpRoutes`, `McpDispatcher`, `McpTools`, `McpReadTools`, `McpWriteTools`, `McpHandles`).

- **Connect:** `claude mcp add --transport http hiki https://<host>/mcp --header "Authorization: Bearer hiki_agent_…"`
  (the key from Account → Agents; the agent then has only the access its owner gave it), or with OAuth (M9.8, below:
  claude.ai, ChatGPT, Claude Code without a key). Hosted mode only.
- **Transport:** `POST /mcp`, Streamable HTTP with JSON answers only (never SSE), no sessions (`Mcp-Session-Id` is
  neither minted nor read), no redirects; GET and DELETE 405; a notification 202 with no body; a batch 400 `-32600`;
  a foreign `Origin` 403 (the server's `HostOriginGuard`); body at most 1 MiB, JSON nesting at most 64.
- **Auth:** an agent key, or (M9.8) an OAuth access token of one of the agent's connections (see "OAuth" below). No
  credential, a bad, revoked or expired one, an agent or owner deleted or disabled, a user's or a link holder's
  session: 401 with `WWW-Authenticate: Bearer realm="hiki", resource_metadata="<origin>/.well-known/oauth-protected-resource/mcp",
  scope="hiki:read hiki:write"` (plus `error="invalid_token"` when one was sent). Rights are resolved on every call: the
  agent's grants and the Agents rows, capped at its owner's current access and at Edit (item 17); nothing is cached
  between requests.
- **Both protocol eras** on the one URL (checked against the spec pages 2026-11-19): legacy `2025-11-25` / `2025-06-18`
  (`initialize`, `ping`, `tools/list`, `tools/call`; a request without `MCP-Protocol-Version` is served as legacy;
  JSON-RPC errors with HTTP 200, since a legacy client reads 404 as an expired session) and modern `2026-07-28` (told
  by `params._meta["io.modelcontextprotocol/protocolVersion"]`: `server/discover`, `tools/list`, `tools/call`;
  `resultType: "complete"`; `ttlMs` and `cacheScope: "private"` on discover and lists; `MCP-Protocol-Version`,
  `Mcp-Method` and, for `tools/call`, `Mcp-Name` (Base64 sentinel decoded) must match the body, else 400 `-32020`; an
  unsupported version 400 `-32022` with `data.supported`; an unknown method 404 `-32601`). Unknown tool or arguments
  of the wrong shape (unknown name, wrong JSON type, out of range): `-32602`. Business failures are `isError` results
  that say what to do.
- **Tools** (fixed order, strict input schemas, titles, annotations; output schemas and `structuredContent` on the
  writes, also sent as JSON text):

  | Tool | Annotations | What it does |
  |---|---|---|
  | `get_access` | read-only | Agent, owner, each workspace with its roots (view / edit / create subpages), the workspace-level grant, top-level creation (`list_workspaces` is folded in) |
  | `search` | read-only | Case-insensitive substring of titles and text (core `TextSearch`, the app's rules), pages the agent can read only; title matches first; ≤ 25 per call, a signed `cursor` for more; title, path, ids, snippet |
  | `read_page` | read-only | Header (title, path, `version`, access, visible types and properties, tags, subpages) and the blocks as Markdown inside `<page_content>` after an untrusted-content line; `include_block_ids` writes `<!-- block:ID -->`; cut at `max_chars` (20 000 default) with a signed cursor |
  | `create_page` | additive | Under a page the agent can create subpages in, or top level with the workspace-level grant; optional Markdown; `request_id` makes retries return the first page; optional `types` (names or ids) gives the new page existing types with their defaults (`planNewPageOfTypes`; needs the type rights of `set_page_types` on the parent) |
  | `append_to_page` | additive | Markdown blocks at the end or after a block; optional `expected_version` |
  | `update_page` | destructive | `replace_all`, `replace_blocks` (consecutive blocks), `delete_blocks`; `expected_version` required; `dry_run` previews; unchanged blocks keep their ids, changed ones are edited in place |
  | `set_properties` | destructive, idempotent | By property name (the page's own and its visible types' top-level properties): text, number, checkbox, date, date-time, select by label, tag; `null` clears; unknown names come back as warnings with the closest name; groups, lists, embedded items and computed properties aren't settable yet |
| `get_database` | read-only | Step 1 of the filter-first flow (user decision 2026-11-24): a database's setup without rows (`page_id`, optional `block_id`; default every database on the page, at most 10): each view's name, kind, row mode, `view_id`, saved or not, query and row count (with group counts, incomplete pages left out), then the properties of the views' source types as a filter writes them (`it.title()`, `it.status`, `it.group.sub`) with their value types, a select's choices and a computed property's formula, and a filter example; inside `<database_setup>` after an untrusted-content line |
| `query_database` | read-only | Step 2: a view's rows matching a `filter` (a condition on `it` in the formula language) and/or `search` (substring of title and cells); one of them is **required** (else a refusal pointing to `get_database` and, for the exception, `read_database_rows`); `view` by id or name, `sort` (sort keys), `limit` ≤ 100 (default 100), `offset`; Markdown tables per group with each row's page_id inside `<database_rows>` after an untrusted-content line; more than **100** matching rows is refused ("narrow the filter"); a bad filter or sort answers the parser's message with its position and a `^` marker |
| `read_database_rows` | read-only | The exception, titled and described as "not recommended": a view's rows without a required filter (`filter`, `search`, `sort` optional), `limit` ≤ 100 (default 50), `offset`; refused above **500** matching rows; same output as `query_database` |
| `get_formula_docs` | read-only | A short reference of the query and formula language, generated from the syntax tables (`core/…/lang/LanguageDocs.kt`: every function, method, keyword and operator, the Functions sheet's examples) |
| `update_database_view` | destructive, idempotent | A view's `name`, `kind` (table/board) and/or whole `query` (sources, filter, group and sort are all the query); needs Edit on the page (an agent that may edit the page may edit its databases, the user's decision 2026-11-24); a saved view also needs the saved-views right and changes everywhere; the query must check against the agent's schema (else the error with its position, nothing written); `dry_run`, `expected_version`; the answer (and `structuredContent.previous`) holds the previous name, kind and query, to restore them |

  **Type tools** (roadmap "MCP adding types", 2026-11-28; `McpTypeTools`; after the comment tools in the fixed order):

  | Tool | Annotations | What it does |
  |---|---|---|
  | `list_types` | read-only | A workspace's live types the agent can see (`canViewSchema`): name, `type_id`, icon, properties (subproperties indented) with value types and choices, "may be empty"; whether it may create types and edit each one; optional `type` for one; inside `<types>` after an untrusted-content line |
  | `set_page_types` | destructive, idempotent | `add` / `remove` types by name or id (`planAddType` with defaults and adoption, `planRemoveType`); removed values stay as own properties unless `delete_values`; `expected_version`. Needs Edit on the page, workspace access (`canEditPageTypes`: never a guest's, link holder's or outside member's agent) **and** property access Edit (`canEditPropertyValues`) |
  | `create_type` | additive | `name`, optional `icon` (Material Symbols name), `properties` (`name`, `type` text / number / checkbox / date / date_time / tag / select / multi_select, `choices`); refused if a visible type has the name (any case). Needs `canCreateTypes`: for an agent its owner's **Edit workspace-level grant** and an owner with `EditSchema` |
  | `add_to_type` | additive | New `properties` and/or new select `choices` (`{"Status": ["Blocked"]}`, existing labels are warnings) on a type; needs schema Edit on it (the same grant, capped at the owner's level on the type). Choices are a `planRetype` to the longer list with the app's next preset colour |

  **Iteration tools** (docs/iterations.md §11, 2026-12-11; `McpIterationTools`; after the type tools in the fixed order).
  Reads are redacted for the agent like the HTTP routes (`IterationReads`); writes need Edit on the page:

  | Tool | Annotations | What it does |
  |---|---|---|
  | `list_iterations` | read-only | A page's live iterations, newest first (`limit` ≤ 100, default 20): id, kind, time, author ("<agent>, for <owner>"), message, change counts, "waiting" when not captured yet |
  | `read_iteration` | read-only | The page as saved: title, types, properties, blocks as Markdown, subpages, frozen database rows (rows and values the agent can't see now left out, counted); `max_chars` |
  | `diff_iterations` | read-only | `from_iteration_id` → `to_iteration_id` (default now): summary, `[-old-]{+new+}` word marks per changed block, added/removed blocks, properties, types, subpages, rows (with why a row is gone when comparing with now) |
  | `save_iteration` | additive | `message` (required, one line ≤ 500) and optional `description`: a Manual iteration (`page.saveIteration`, author = the agent) |
  | `restore_iteration` | destructive | `expected_version` required. Saves "Before restoring “X”" first (its own operation), then `IterationRestore.plan` as the agent's operations: title, blocks, types and values (rows never). Value and type changes are left out when the agent can't edit property values (a redacted snapshot must not clear hidden values) |

  `update_page` that replaces or deletes **more than 10 blocks** saves an automatic **Agent** iteration ("Before
  <agent>'s edit") as its own operation first (decision 6); if that save is refused, so is the edit.

  Conservative choices (2026-11-28): no tool renames, retypes, removes or deletes a type, property or choice. New
  properties are "may be empty" with an empty default, and pages that already have the type get an explicit empty
  (`ExistingInstances.LeaveEmpty`), so adding one never makes a page incomplete (left out of database views).

- **Reads** follow the agent's `AccessPolicy` over the current snapshot: only pages it can view that are in the tree
  (not trashed, no trashed ancestor, not a description page). A page it can't see, a trashed page and a page that
  doesn't exist answer the **same sentence**, for reads and writes. Properties follow a guest's schema closure: only
  types the agent may view, and the page's own properties; never values of a type it can't see. Paths show only the
  ancestors it can see. Database blocks (their JSON is never served) read as their first view: name, kind, row mode, query,
  `block_id` and view ids, the other views, the row count, and the rows as a Markdown table (a board: one table per
  column) only when tiny: at most `McpDatabaseViews.INLINE_MAX_ROWS` = 20 rows and `INLINE_MAX_CHARS` = 6 000
  characters; beyond that the count and the way on (`get_database`, then `query_database` with a filter). Tiny views
  stay inline (decision 2026-11-24) so a page with a short list reads as it looks; everything bigger goes filter first.
- **Databases are evaluated in the agent's closed world** (A23): `AgentQueryIndex` builds core's D4 `QueryIndex` from
  only what the agent's device would hold: readable pages in the tree (projected: a hidden parent is dropped), types and
  properties of its schema closure, their memberships, and value rows only of pages whose property values it may see
  (A16; tags always), never a value of a property it can't see. Rows, counts, groups, computed properties and
  aggregations are therefore computed from visible data: a hidden row or value never shows, not even as a count or as
  the effect of a filter (a filter on a hidden value matches nothing, like a wrong guess). A page whose values are
  hidden is usually incomplete for its type and so left out (counted as "incomplete pages left out", as on a device).
  Every count says "calculated from the pages you can see" (always, never only when something was cut). `today()` is
  the server's UTC date. A filter or sort is evaluated as `pages(<the view's sources>).where(filter).sort(sort)` with the
  view's row mode, and narrows/reorders the view's own rows; a view without plain source types can be filtered only by
  `title()`/`tags()`.
- **View edits** are D10's settings diff (`diffViewConfig` with `viewTarget`: `database.set`s on a local view,
  `savedView.set`s on a saved one), pushed as the agent like every write. Row values are changed with `set_properties`
  on the row's page_id (the row page's own access applies). Undo: the device-local undo stack doesn't hold the agent's
  operations and operations carry no label, so "undo" is the previous settings in the answer (and the history of A22
  once it is built).
- **Writes are ordinary operations** pushed through the workspace's writer as the agent's principal `a:<agentId>`, from
  one derived device per agent: `WriterAuthorizer` checks each change like any client's (owner cap, Agents row, ≤ Edit),
  quotas apply, the log stores the agent as `author_id` (history shows "Claude (agent) · Jan's agent"), and the owner's
  devices receive the result through their feed. Markdown becomes blocks with the editor's paste rules
  (`BlockEditing.pastedBlocks`): paragraphs, `#`–`###` headings, `-` / `1.` lists (two spaces per level), `- [ ]` to-dos,
  `>` quotes, fenced code, `$$` math, `---`. Tables, images, HTML, deeper headings, multi-paragraph list items arrive as
  plain paragraphs; database blocks can't be written as Markdown (`update_database_view` changes their views). **No hard deletes:** blocks are soft-deleted (restorable from the
  page's history); no tool deletes, moves or purges pages.
- **Versions:** a page's `version` is opaque (an HMAC of the last server sequence that wrote the page's own rows, its
  blocks, values and types, or a row that left it): no sequence leaves the server (A18). A stale `expected_version` is
  refused with the current one ("re-read the page"). Between the check and the write another client may still write;
  then the two meet as any two devices do (the text conflict rule).
- **Handles** (cursors, versions, request ids) are keyed with `server-secret.key` (`hiki/mcp-handles/v1`); cursors are
  bound to the agent and the tool and live an hour; a `request_id` maps to a page id derived per agent, so retries are
  idempotent across restarts without a table.
- **Limits:** 120 requests and 30 writes a minute per agent (`HIKI_LIMIT_MCP_READS_PER_MINUTE`,
  `HIKI_LIMIT_MCP_WRITES_PER_MINUTE`; protocol requests 429 with `Retry-After`, tool calls an `isError` with
  `retry_after`), Markdown ≤ 200 000 characters per write, `search` ≤ 25 results, 30 s per call. No tool fetches URLs.
- **Audit:** one `mcp.toolCall` event per tool call in `accounts.db` (actor kind `agent`, the owner as its user; the
  agent, key, tool, page and workspace ids, outcome, latency, a hash of the arguments, the protocol version and the
  client's name). Never the key, never content.
- **Later:** a tools list without write tools for agents that can only read; `search` by kind; creating own
  properties; nested property paths; adding or removing views and columns, cell edits of embedded instances
  (per-instance rows) through MCP.

**OAuth: connecting claude.ai, ChatGPT and Claude Code (built in M9.8, 2026-11-20: backend, the approved consent page
of [ui-oauth.md](ui-oauth.md), CIMD on, CORS).** Code: `server/…/accounts/OAuthRoutes.kt` (endpoints),
`OAuthService.kt` (requests, consent, codes, tokens, connections), `OAuthClients.kt` (CIMD, DCR, redirect rules, SSRF),
`ClientMetadataFetcher*.kt` (the pinned metadata fetch, per platform), `OAuthConsent.kt` (the consent seam),
`OAuthKnownApps.kt` (the known-apps list), `OAuthPages.kt` (pages), `OAuthCors.kt` (CORS). Checked against the MCP authorization spec 2025-11-25 and
2026-07-28 (incl. its client-registration, discovery and security subpages), RFC 9728, 8414, 8707, 9207, 7591, 7009,
draft-ietf-oauth-client-id-metadata-document-03, Anthropic's connector authentication page and OpenAI's Apps SDK auth
page (fetched 2026-11-20).

- **How to connect:**
  - **claude.ai / Claude Desktop / mobile:** Settings → Connectors → Add custom connector, URL `https://<host>/mcp`.
    Claude finds the metadata from the 401, registers itself (CIMD, which the server advertises; DCR where it can't fetch), and opens
    Hiki's sign-in and consent page; callback `https://claude.ai/api/mcp/auth_callback`.
  - **ChatGPT** (developer mode → Create connector, URL `https://<host>/mcp`, authentication OAuth): ChatGPT uses CIMD
    if advertised, else DCR. With `iss` in every authorization response (we send it), its callback is the stable
    `https://chatgpt.com/connector_platform_oauth_redirect`. Plus and Pro are read-only on ChatGPT's side.
  - **Claude Code:** `claude mcp add --transport http hiki https://<host>/mcp`, then `/mcp` → Authenticate: a loopback
    callback `http://localhost:<port>/callback` (any port matches its registered `http://localhost/callback`). Agent
    keys (`--header "Authorization: Bearer hiki_agent_…"`) still work as before.
- **Discovery:** `GET /.well-known/oauth-protected-resource/mcp` (and the same document at the root) names
  `resource: https://<host>/mcp`, `authorization_servers: [<origin>]`, `scopes_supported: [hiki:read, hiki:write]` (never
  `offline_access`, per the spec). `GET /.well-known/oauth-authorization-server`: `issuer` = the origin, the four
  endpoints, `code_challenge_methods_supported: [S256]`, `token_endpoint_auth_methods_supported: [none]` (public clients
  only), `scopes_supported` with `offline_access`, `authorization_response_iss_parameter_supported: true`,
  `client_id_metadata_document_supported` **only when this server can fetch documents** (below).
- **Scopes:** `hiki:read` caps the agent at **View** on top of every other cap (core `AgentFacts.levelCap`: reads,
  `get_access`, and the writer path refuse writes); `hiki:write` allows up to M9.4's caps and implies read. The 401
  asks for both; the person may narrow it to read on the consent page. A write tool with a read token: **HTTP 403**
  with `WWW-Authenticate: Bearer error="insufficient_scope", scope="hiki:write", resource_metadata=…` and a JSON-RPC
  error body (the spec's "Runtime Insufficient Scope Errors"), so the client can step up. Unknown requested scopes are
  ignored; none means `hiki:read`.
- **Authorization (`/oauth/authorize`):** validated in RFC 6749's order: an unknown client or a redirect URI it didn't
  register gives an error page and **never a redirect**; then `response_type=code`, PKCE **S256 only** (`plain` and a
  missing method refused), `state` (≤ 2 000 characters, echoed), `resource` (absent, or exactly
  `https://<host>/mcp`, scheme and host case-insensitive; else `invalid_target`); errors after that redirect with
  `error`, `state` and `iss`. The validated request is stored 10 minutes (`oauth_requests`, id hashed) and continues at
  `/oauth/authorize?request=<id>`, through `/login?next=…` when signed out. Redirect URIs match exactly, except
  loopback (`127.0.0.1`, `[::1]`, `localhost`) on any port (RFC 8252 §7.3). The consent page (ui-oauth.md screens 1–2)
  names the client, its checked domain and, where it differs, the redirect's host; a loopback redirect gets the row
  "Returns to this computer"; its CSP `form-action` admits that one redirect origin. Signed out, `/login` says "Sign in
  to connect <client> to Hiki." Allow: the **Connected** page (what was set up), which goes on to the redirect with a
  one-time code (60 s), `state` and `iss` by a 1 s `refresh` and a link ("Still here after a few seconds?"); a local
  tool's says "You can close this tab". Cancel: **Not connected**, the same way with `error=access_denied`. An expired
  request offers "Back to <client>" (with `access_denied`) while its row is still stored. CSRF (the session's token) and
  the `Origin` rule (A35) on the post. **The admin account never consents** (its cookie is scoped to `/admin`, so it
  reads as signed out here; the service refuses it too, and its page says it only administers the server).
- **The consent seam** (`ConsentView` → `ConsentDecision`) and the page (ui-oauth.md decisions 1–7): the client (an
  initial, name, checked domain) and its **trust** (`ClientTrust`): a metadata document's host is checked; a
  registration's claims aren't, except that a known app's callback host counts as that app; a loopback redirect is a
  local tool. A built-in **known-apps list** (`KnownOAuthApps`: Claude at claude.ai/claude.com/anthropic.com, ChatGPT at
  chatgpt.com/openai.com) never gets "First time"; any other checked domain no connection came from before does (tag
  and info banner); an unverified client (decision 6) or a known app's name from another domain (decision 5) gets the
  warning banner, the name in quotes and the tonal Allow. **Acts as** the person ("Use another account"). **It may**:
  Read; Edit when asked, a switch the person can turn off. **Agent** (decision 1): one line, "New agent: <client>"
  or the agent already connected to this client, with **Change**, which lists the person's agents (without script a
  link to `?request=<id>&agent=choose`, with `hiki.js` in place); a new agent whose name is taken is "<name>
  (<domain>)" (decision 3). **Access now** (decision 2): "Nothing yet" (default) or "Whole workspaces" (CSS shows the
  picks): No access / Can view / Can edit per workspace, never above the person's role (M9.4: may add agents, a role,
  at most its baseline; applied through `AgentService.setWorkspaceGrant`), Can edit disabled with a reason for a
  read-only request; a workspace where the person may not add agents shows greyed out with a banner; an existing agent
  keeps its own access (picks ignored). **Step-up** (decision 7): read → edit on the same connection, its own page
  ("<client> wants to edit too"). Form fields: `request`, `csrf`, `action` (`allow`/`cancel`), `agent` (`new` or an
  agent id), `agentName`, `allowWrite` (`true`), `accessmode` (`none`/`pick`; absent counts as `pick`),
  `access:<workspaceId>` (`none`/`view`/`edit`). A new agent made here has no key.
- **Connections:** each consent is one connection per agent and client (`oauth_connections`: client name and host,
  redirect host, scope, created, last used). Consenting again for the same agent and client updates its scope (a step
  up or down; tokens are limited to the connection's current scope at once). `GET /api/v1/account/agents/{agentId}/connections`
  lists them (`AgentConnectionsResponse`), `DELETE …/connections/{connectionId}` disconnects (its tokens stop at once).
  `AgentSummary.connectionCount` and `OrgAgentSummary.connectionCount` count them; their last use counts in
  `lastUsedAt`.
- **Tokens (`/oauth/token`, form posts):** `authorization_code` (the code once: a second use revokes what the first
  issued; same client, same redirect URI including the port, PKCE verifier checked in constant time, `resource` if sent
  equal) and `refresh_token`. Access tokens `hiki_oat_…`, 1 hour; refresh tokens `hiki_ort_…`, rotated on every use,
  idle out after 90 days, may narrow but never widen the scope. A rotated refresh token presented again **more than 30
  s later revokes its family** (every token of that consent's code; audited `oauth.refreshReused`); within 30 s it is
  only refused, so a client's own concurrent refresh doesn't disconnect it. Refresh tokens are issued with or without
  `offline_access`. All are SHA-256 hashed at rest (`oauth_tokens`) and checked on every request by joining the
  connection, the agent and the owner (no cache: revocation is immediate). An access token is bound to the resource it
  was issued for and works **only at `/mcp`**: anywhere else (the API, `/api/v1/agent/access`, sync, the socket) it is
  no credential. Errors are RFC 6749's (`invalid_grant` for every bad code or refresh token, `invalid_request`,
  `unsupported_grant_type`, `invalid_scope`, `invalid_target`), `Cache-Control: no-store`.
- **Clients:** **CIMD** (an `https` `client_id` with a path): fetched only through a `ClientMetadataTransport` that
  resolves the host, has **every** address checked against RFC 6890's special-use blocks (loopback, private,
  link-local, CGNAT, documentation, multicast, IPv4-mapped, NAT64, 6to4, Teredo, …) and then connects pinned to that
  address, no redirects, ≤ 10 KB, 5 s, at most 4 fetches at once, a failed URL not again for 30 s; the document must be
  JSON, name exactly its URL as `client_id`, list `https` or loopback redirect URIs, carry no secret and allow `none`;
  cached in `oauth_clients` for its `max-age` within 5 minutes–24 hours (errors never). **The production transport**
  (`PinnedMetadataTransport`) uses Ktor's own client engine per platform: **Curl** on linuxX64 (libcurl 8.20, OpenSSL
  3.6, nghttp2 linked statically by Ktor; the CA bundle named explicitly: `SSL_CERT_FILE`, else the Debian, Fedora,
  openSUSE, Alpine or Arch path), **WinHttp** on mingwX64 (the system's TLS and certificate store), the **Java** engine
  on the JVM. None lets the caller pick the address it connects to, so the engine goes through a **one-shot `CONNECT`
  tunnel** on `127.0.0.1` (a fresh port per fetch, one connection, only `CONNECT` for the URL's own authority), which
  connects **itself to the address the registry checked**, never resolving again (no DNS-rebinding gap); TLS stays end
  to end (SNI, certificate and hostname are the engine's), and an answer that didn't come through the tunnel is thrown
  away. No redirects (Ktor's and the engines' own), ≤ 256 KB through the tunnel, the body capped at 10 KB + 1, the
  whole fetch in 5 s, the name resolved off-thread (`getaddrinfo` on native, every address). `hiki-server` turns it on
  at start; it stays off (not advertised, DCR instead, one line at start) without a CA bundle or with `no_proxy` set
  (libcurl would connect past the tunnel). Tests use a fake transport or the real one against a local HTTPS server.
  **DCR** (`POST /oauth/register`, JSON): public clients only, `https` or loopback redirect URIs (custom schemes
  refused), `authorization_code` (+ `refresh_token`); ids `hiki_dcr_…`; at most 1 000; unused registrations go after
  30 days.
- **CORS** (`OAuthCors`) for browser-based MCP clients such as the MCP Inspector, whose OAuth flow runs in the page:
  on the discovery documents (`GET`), `/oauth/token`, `/oauth/register` and `/oauth/revoke` (`POST`) only,
  `Access-Control-Allow-Origin: *` and never credentials (these endpoints read no cookie), preflights answered (204,
  `Content-Type` and `MCP-Protocol-Version` allowed, 10 minutes); `HostOriginGuard` checks `Host` there but skips the
  `Origin` rule. Never on `/oauth/authorize`, session routes or the API. **`/mcp` keeps its rule** (a foreign `Origin`
  → 403, no CORS): the Inspector reaches it through its own proxy (its default "via proxy" connection), and its
  "direct" browser connection is refused by design.
- **Revocation:** `POST /oauth/revoke` (RFC 7009; always 200): a refresh token revokes its family, an access token
  itself. Disconnecting, deleting the agent, deleting its owner, **disabling** its owner (connections end for good, unlike
  keys, which pause) and an administrator's "Revoke keys" / "Revoke all agent keys" (M9.7) end connections.
- **Limits** per network: authorization requests 30 a minute / 300 an hour, token and revocation 60 / 1 000, registration
  10 / 50 (429, `Retry-After`).
- **Audit:** `oauth.clientRegistered`, `oauth.consented` (agent, connection, client, redirect host, scope, new agent,
  step-up), `oauth.tokenIssued` (code exchanges only, not refreshes), `oauth.codeReused`, `oauth.refreshReused`,
  `oauth.tokenRevoked`, `oauth.disconnected`. Never a code, a token or a verifier.
- **Storage:** `accounts.db` 7 → 8: `oauth_clients`, `oauth_requests`, `oauth_connections`, `oauth_codes`,
  `oauth_tokens`; maintenance removes run-out requests, codes and tokens.
- **Differs from the design note (§6):** the 401 asks for `hiki:read hiki:write` (not `hiki:read` alone; Anthropic's
  docs don't promise a step-up, and the person can still narrow it); `offline_access` stays out of the resource's
  scopes (spec); Claude Code's redirect is `http://localhost:<port>`, so `localhost` is matched port-free like the IP
  forms; ChatGPT's callback is `/connector_platform_oauth_redirect` once `iss` is supported; no static redirect
  allow-list (each client's registration or document is the list); Allow and Cancel answer a page that goes on to the
  client (refresh and link) instead of a 303, so the person sees what was set up (ui-oauth.md screen 4).
- **Agents overview** (Owners/Admins, `/admin/agents`): "N agents, N keys, N connections" per person, "Connected via
  <domain>" per agent (a local tool by its name), "Disconnect and revoke keys" per agent and **Revoke all** per person
  (keys and connections; the dialogs say connected apps are signed out). Counts only, no page titles.
- **Later:** trying CIMD live with claude.ai and ChatGPT on the deployed server.

**Rejected: W, the workspace as the only visibility boundary (2026-11-16).** The first version recommended that every
member receive the whole workspace and that shares be read-only server-rendered pages, with "edit some pages
together" handled by a separate shared workspace. The user rejected it: page-level editing for people who must not
see the rest of the workspace is a core use case, and a separate workspace is a workaround. Option R (read-only scope
replicas) falls with it, since it can't write.

## 0. Overview

1. **One permission model.** A *principal* (a signed-in user, a link holder, or both) holds *subjects* (the user, the
   link, later groups). Each page has an access-control list of `subject → level` entries (None, View, Comment,
   Edit, Full), inherited down the page tree; the nearest explicit entry per subject wins, and the principal gets the
   highest level over its subjects. Workspace and organization roles give the baseline. One pure function,
   `resolveAccess`, computes it (A13, A14).
2. **Filtered sync by rows, not operations.** The server keeps one total order per workspace (the operation log and
   `serverSequence`, unchanged). What a device receives is a **row feed**: the current rows of what its principal may
   see that changed since its cursor, plus removals of what it may no longer see. Every principal, full members
   included, uses the same feed, so there is one filter to get right. Cursors are sealed, rows carry no global
   sequence numbers, and a per-replica record of what was sent makes grants (backfill) and revokes (purge) exact
   (A17, A18, A21).
3. **Authorization of every operation on the server.** Every change kind declares its **footprint** (the pages, types
   and workspace rights it needs) as an abstract member of the sealed `Change` interface, so a new kind can't compile
   without one. The writer checks the footprint at the operation's place in the order, and audits every row the
   operation wrote against it (A19, A20).
4. **Types stay workspace-level.** Members see the whole schema; guests and link holders see the definitions their
   pages use. Editing a definition needs schema rights on the type (workspace editors, or an explicit type grant); a
   page-only editor edits values, not definitions. Schema changes may touch pages the author can't see; the server
   generates the formula follow-ups for those (A16, A22).
5. **Links are subjects in the ACL** with conditions in `accounts.db`. Opening a link starts a **scoped web session**
   of the real app; anonymous holders get an in-memory, on-demand replica, signed-in holders can keep the link
   (A24–A26).
6. **Organizations own workspaces like users do** (A8–A10). Server admins run the server and don't read content;
   organization admins administer and can read their organization's workspaces; nobody but its owner and members
   reads a personal workspace (A30).
7. **RTC-ready**: one socket with page subscriptions, presence per (session, page), per-page relay of page-local
   operations later, text CRDT inside block rows later; nothing in the permission or feed layers depends on whole
   operations reaching clients (A27–A29).

| Item | What | Where | New wire kinds / tables |
|---|---|---|---|
| A1 | Users and passwords (Argon2id) | server `accounts` | `users`, `credentials` |
| A2 | TOTP 2FA (optional), recovery codes | server `accounts` | `credentials` kinds `totp`, `recovery` |
| A3 | Sessions: browser, app, link; rotation, expiry, revoke | server `accounts` | `sessions` |
| A4 | Rate limiting, enumeration, timing | server `accounts` | `users.failed_logins` + memory |
| A5 | Invites and the open sign-up switch | server `accounts` | `one_time_links`, `server_settings` |
| A6 | Reset and recovery without email; the notifier seam | server + CLI | `one_time_links` |
| A7 | Room for passkeys and SSO | server `accounts` | `credentials` kind `webauthn`, `external_identities` (later) |
| A8 | Organizations and organization roles | server `orgs` | `organizations`, `org_members` |
| A9 | Workspaces: owner, members, roles, capabilities | server `workspaces` | `workspaces`, `workspace_index`; per workspace `access_members` |
| A10 | Mapping to Notion | — | — |
| A11 | Storage layout | server | `workspaces/<id>.db` |
| A12 | Migration and the first admin | server startup | `one_time_links` kind `setup` |
| A13 | Access model: subjects, levels, grants, inheritance | core `access` (pure) | per workspace `access_entries`, `type_grants` |
| A14 | `resolveAccess`: the resolution function | core `access` (pure) | none |
| A15 | What a page covers: row scopes | core `access` (pure) | none |
| A16 | Types and schema under partial access | core + server | none |
| A17 | Filtered sync: the choice | — | — |
| A18 | The row feed: cursors, versions, client view records, snapshots | core `sync`, server, storage | per workspace `row_versions`, `replicas`, `replica_scopes`; OPS 14 |
| A19 | Push authorization: footprints and the row audit | core `operations` + server | none |
| A20 | Footprints per change kind | core `operations` | none |
| A21 | Access changes reaching replicas: backfill, purge, offline | server + storage + app | none |
| A22 | Bulk changes, rename follow-ups, undo, conflict copies, history | core + server | per workspace `bulk_marks` |
| A23 | Cross-boundary references: links, formulas, views, backlinks, search | core + app | none |
| A24 | Links: conditions and audiences | server `sharing` | `links` |
| A25 | Link-holder web sessions | server + web app | `sessions` kind `link` |
| A26 | Share dialog semantics; type shares | server + app | none |
| A27 | One multiplexed socket with subscriptions | server + core `sync` | socket messages |
| A28 | Presence | server (memory) | socket messages |
| A29 | RTC readiness | — | — |
| A30 | Admin roles; who reads content | — | — |
| A31 | The server admin panel `/admin` | server `admin` | none |
| A32 | Organization administration (in the app) | app + server | none |
| A33 | Backups (simple, built in, all from the panel) | server `admin` | `backups/` |
| A34 | Audit log | server | `audit_events` |
| A35 | Threat model, hardening, leak tests | server + docs + tests | none |
| A36 | Local and hosted modes; app sign-in | server + app | client `accounts` registry |
| A37 | Memory budget | — | — |

**Change kinds:** permissions, links, memberships and organizations are **not** change kinds and never enter a
workspace's operation log; they are written by the workspace's writer (A11) in the same total order but delivered to
devices only through their consequences (rows appearing and disappearing, A21). `CoreProtocol.OPS_VERSION` goes to
**14** for one semantic change: confirmed text and value versions become row-local counters instead of the
`serverSequence` (A18).

## 1. Identity

### A1. Users and passwords

**Model** (`accounts.db`, §11 for the DDL):

```kotlin
data class User(
    val id: UserId,                 // UUIDv7, never reused
    val username: String,           // unique after normalisation, the login name, shown to other users
    val displayName: String,        // ≤ 64 chars, shown in presence, member lists and share dialogs
    val serverRole: ServerRole,     // Admin | User (A30)
    val status: UserStatus,         // Active | Pending (sign-up approval) | Disabled | Deleted (tombstone)
    val createdAt: Instant,
    val passwordChangedAt: Instant?,
)
```

- **Usernames:** 3–32 chars, `[a-z0-9._-]`, NFKC-folded and lowercased before comparison and storage
  (**proposed** (1)): no email address is needed (decided: no email for now), no Unicode confusables. The username is
  what others type to share with you (A26).
- **Passwords:** a minimum length up to 256 chars, no composition rules (**proposed** (2); NIST SP 800-63B).
  **Minimum (user decision of 2026-12-01):** people's accounts (members and guest accounts) need **8** characters by
  default; an admin can choose 8, 10, 12, 14 or 16 under `/admin/security` ("Passwords", setting `password.minLength` in
  the accounts.db settings table, no migration; audited `settings.changed`, undoable). **The admin account always needs
  at least 12** (or people's minimum if higher), not configurable lower. Enforced server-side wherever a password is set
  (setup link, invite, invite link, open sign-up, `/account/password`, reset) by `PasswordPolicy`; the pages render the
  current minimum in the hint ("At least N characters…"), the field's `minlength` and the strength meter. Existing
  passwords are never invalidated: the rule applies only when a password is set. The bundled common-password list (G37)
  holds the NCSC entries of 8+ characters since 2026-12-01 (46,483), so "password" or "12345678" are refused.
  Refused if in a bundled list
  of the 10,000 most common passwords (~80 KB in the binary; **proposed** (3)) or equal to the username. Any Unicode,
  NFKC-normalised before hashing.
- **Argon2id**, stored as a PHC string in `credentials` (kind `password`):
  `$argon2id$v=19$m=19456,t=2,p=1$<salt>$<hash>`.
  - **m = 19 MiB, t = 2, p = 1, 16-byte salt, 32-byte hash** (**proposed** (4)), the OWASP minimum. ~40–80 ms on one
    VPS core.
  - **At most 2 hashes at once** (a semaphore shared with link passwords, A24); further attempts wait up to 5 s, then
    503.
  - Parameters are read from the stored string; a successful login with lower stored parameters rehashes in the same
    transaction, so parameters can rise without forced resets.
  - **Libraries** (**proposed** (5)): native: **libsodium** `crypto_pwhash` (argon2id), statically linked through
    cinterop like SQLite; JVM: Bouncy Castle `Argon2BytesGenerator`; one `expect fun argon2id(...)`, tested with RFC
    9106 vectors on both. libsodium also gives the AEAD (A2, A18 cursors), the CSPRNG and constant-time comparison.
    HMAC-SHA1 for TOTP: pure Kotlin, tested with RFC 2202 and RFC 6238 vectors.
- **Changing the password** needs the current one, revokes every other session of the user (A3) and writes an audit
  event (A34).

### A2. TOTP two-factor authentication (optional)

- **Optional for everyone, admins included** (decided). The sign-in state machine (A7) already has an "enrolment
  required" transition, so a later server setting **Require 2FA for: nobody | admins | everyone** (default nobody)
  and an organization setting "Members must use 2FA" (enterprise, A8) are a settings row and a check, not a redesign.
  `/admin` shows a warning for admins without 2FA; it does not block them.
- **RFC 6238, HMAC-SHA1, 6 digits, 30 s step**, accepting the previous, current and next step. Replay protection: the
  last accepted step is stored per credential; a code for that step or an earlier one is refused.
- **Secret:** 20 random bytes, **encrypted at rest** with XChaCha20-Poly1305 under `server-secret.key` (32 bytes,
  `0600`, never inside `accounts.db`; **proposed** (6)). A leaked database or backup does not leak second factors.
- **Enrolment** (`/account/2fa`, server-rendered): re-authenticate; a server-rendered QR code (inline SVG of the
  `otpauth://` URI, no JS) plus the base32 secret; confirm with a current code; then **ten recovery codes** (16 base32
  chars, 80 bits, shown once, stored as SHA-256, single use; "Download as text").
- **Sign-in with 2FA:** after a correct password a `login_challenges` row (5 min, 5 attempts) asks for the code or a
  recovery code; the session exists only after both factors.
- **Lost authenticator:** a recovery code, or a **2FA reset** by a server admin (A31) or the CLI (A6). Organization
  admins can't reset a member's 2FA (accounts are server-level, A30).

### A3. Sessions

Sessions move from memory (`SessionStore`, 64 entries, lost on restart) to `accounts.db`.

```kotlin
data class Session(
    val id: SessionId,              // UUIDv7, public handle for listing and revoking
    val secretHash: ByteArray,      // SHA-256 of the 32-byte secret; the secret is never stored
    val kind: SessionKind,          // Browser | App | Link (A25)
    val userId: UserId?,            // null only for an anonymous Link session
    val linkId: LinkId?,            // set for Link sessions (the link it was opened from)
    val deviceName: String,         // "Firefox on Linux" (coarse, from the User-Agent) or the app's own name
    val createdAt: Instant, val lastSeenAt: Instant, val lastSeenIp: String,   // IP coarsened: /24 or /48
    val expiresAt: Instant, val idleExpiresAt: Instant,
    val recentAuthAt: Instant?,     // last password (+TOTP) entry: the "sudo" window, A31
    val revokedAt: Instant?, val revokedReason: String?,
)
```

- **Browser sessions** come from `POST /login`, in `__Host-hiki_session=<secret>; Path=/; Secure; HttpOnly;
  SameSite=Lax` over https (local http keeps `hiki_session`). `Lax`, not `Strict` (**proposed** (7)): a share link
  clicked in a chat must arrive signed in, because it opens the app (A25); every state change is a POST or a socket
  message, both behind the `Origin` check and CSRF tokens (A35), so `Lax` loses nothing here. Lifetime: idle 7 days,
  absolute 30 days; sessions of server admins idle out after 12 h (**proposed** (8)).
- **App sessions** (desktop, Android, later iOS) come from the app sign-in (A36) as `Authorization: Bearer <secret>`,
  kept in the OS keystore where there is one, else a `0600` file. Idle 90 days, no absolute end, **rotated** every 7
  days through `POST /api/v1/session/rotate`; the old secret stays valid for 60 s; a rotated-away secret presented
  later revokes the whole session ("possible theft", audit event) (**proposed** (8)).
- **Link sessions** (A25): created when an anonymous visitor opens a link (after its password, if any), cookie
  `__Host-hiki_link=<secret>` (`SameSite=Lax`, `HttpOnly`), bound to one link. Idle 24 h, absolute = the link's
  expiry or 7 days, whichever comes first (**proposed** (9)). A signed-in visitor gets no link session; the link is
  added to their own principal for the request (A25).
- **Rotation on privilege change:** a new browser session id after login, after 2FA step-up, and after unlocking a
  link password.
- **Revocation** (the user from `/account/sessions` or the app's device list; a server admin from `/admin/sessions`;
  automatically on password change, disable, 2FA reset, and for Link sessions on link revoke, link password change,
  expiry or audience change): sets `revokedAt`, **closes the session's sockets at once** (the socket registry is keyed
  by session id, A27) and answers 401 `sessionRevoked` from then on.
- **Lookup cost:** an LRU of 1,000 validated sessions (secret hash → session, 60 s TTL; revocation evicts), and
  `lastSeenAt` writes batched once a minute.
- **Device link:** a push records `(device_id, session_id)` in the workspace's `devices` table, so the session list
  can show which devices a session synced.

### A4. Rate limiting, lockout, enumeration and timing

Today: 10 failures per minute server-wide, then 429 for everyone (a DoS lever once there are accounts).

- **Per IP** (from the socket, or `X-Forwarded-For` only from `HIKI_TRUSTED_PROXIES`, A35; IPv6 grouped by /64): a
  token bucket of 10 attempts per minute and 100 per hour, shared by `/login`, `/login/2fa`, `/signup`, `/invite/*`,
  `/reset/*`, `/s/*/unlock` and the app token exchange. Over the limit: 429 with `Retry-After`.
- **Per account and per link password** (**proposed** (10)): no hard lockout. After 5 consecutive failures each
  further attempt waits an increasing delay (1 min, 2, 4, … up to 1 h), reset by a success. Attempts during the delay
  are refused without checking the password, with the same message as a wrong password. Counters in `accounts.db`.
- **Global:** the Argon2 semaphore (A1); with 20 waiting, new requests get 503 at once.
- **No user enumeration:** one message for unknown user, wrong password and throttled account; an unknown username
  still runs one Argon2id against a dummy hash (uniform timing). Sign-up and invites must say "That username is
  taken" (rate limited per IP like logins).
- **404, never 403, for anything the caller may not see:** workspaces, pages, links, sessions, organizations. A 403
  (`readOnly`) only where the caller can see the thing but not change it (A19).

### A5. Invites and the open sign-up switch

- **Default: closed.** A server admin creates accounts (username, display name, a one-time setup link instead of a
  password) or **invites**.
- **Invites** (`/admin/invites`; also from an organization's or a workspace's member list for its admins,
  **proposed** (11)): optional fixed username, optional organization role and/or workspace role to join, expiry
  (default 7 days, at most 30), single use. Link `https://<host>/invite/<token>` (32 bytes, stored as SHA-256). The page
  asks for username, display name and password, then offers 2FA enrolment (optional, A2). A server setting
  "Organization and workspace admins may invite new users" (default on) controls the non-admin path.
- **Inviting an existing user** to an organization, workspace or page needs no link: their username (A26).
- **Open sign-up** (`/admin/signup`): off by default; when on, `/signup` with a per-IP limit of 5 accounts per hour
  and an optional approval mode (status `Pending`; **proposed** (12)). No CAPTCHA (no outbound calls).
- **Every new account gets one personal workspace** (A9).

### A6. Reset and recovery without email; the notifier seam

There is no email (decided, for now).

- **Admin-issued reset links** (**proposed** (13)): `/admin/users/{id}` → "Create reset link" (re-authentication, A31).
  `https://<host>/reset/<token>`, 24 h, single use, stored hashed, passed on out of band. Using it revokes all
  sessions; TOTP stays (resetting it is separate).
- **No self-service reset**: recovery codes recover the second factor only.
- **The server CLI** on the same data directory is the root of trust for the last admin: `hiki-server admin
  reset-link <username>`, `reset-2fa <username>`, `create-admin <username>` (prints a setup link), `setup-link`. It
  writes `accounts.db` with SQLite locking (WAL, `busy_timeout`); the running server sees the rows without a restart.
  Each command writes an audit event with actor `cli`.
- **One-time tokens in URL paths** (invite, reset, setup, share links) are an explicit exception to operations.md §8's
  "no secrets in URLs" (**proposed** (14)): high entropy, stored hashed, `Referrer-Policy: same-origin` (no Referer to
  other sites; not `no-referrer`, which makes browsers send `Origin: null` on form posts, see "Built with the real served
  pages"),
  `Cache-Control: no-store`, and the server never logs paths under `/invite/`, `/join/`, `/reset/`, `/setup/`, `/s/`; the proxy
  configs (A35) redact them too. Share links open the app, which **replaces the URL** with `/s/` + a non-secret link id
  handle right after the session exists (`history.replaceState`), so the secret leaves the address bar and the
  browser history (A25). Session and API tokens stay out of URLs.
- **The notifier seam** (email later): `interface Notifier { suspend fun notify(userId: UserId, event:
  NotificationEvent) }` with events `Invited`, `PageShared`, `ResetLinkCreated`, `NewSignIn`, `MentionedLater`. M8
  ships `InAppNotifier` only: events land in a per-user `notifications` table and appear in the app (a bell, later) and
  in "Shared with me". An `SmtpNotifier` later implements the same interface behind a server setting; nothing in the
  flows above assumes email.

### A7. Room for passkeys and SSO

Nothing is built; nothing must need redesign when they come.

- **Credentials are a table**: `credentials(id, user_id, kind, data, …)` with kinds `password`, `totp`, `recovery`,
  later `webauthn`. A user may have no password (SSO-only or passkey-only).
- **Sign-in is a small state machine** of factors on a `login_challenges` row (`firstFactorDone`,
  `secondFactorDone`, `enrolmentRequired`, `method`), so "passkey satisfies both", "SSO then TOTP" or "2FA required by
  the organization" are transitions, not new flows.
- **External identities:** `external_identities(provider, subject, user_id)` for OIDC later, and per organization an
  `org_identity_providers` row (SAML/OIDC, SCIM token) for enterprise SSO and provisioning (A8).
- **All credential entry is in the browser** (the HTML login page; A36 for the apps). Passkeys need one first-party
  script on that page, allowed by hash in its CSP.

### Built in M8.4a (the identity backend, 2026-11-16)

Hosted mode's identity, in `server/…/accounts/` (one package that never touches a workspace: `OutgoingPathsTest`
checks it references no sync service, gate or feed). Local mode (the desktop's in-process server, servers without
`HIKI_PUBLIC_ORIGIN`) is unchanged: one token, no `accounts.db`, no Argon2 at runtime. Not in M8.4a: `WorkspaceRegistry`,
`workspaces/<id>.db`, the multiplexed socket, workspace members (M8.4b, after M8.3), organizations (M8.6), the admin
panel's pages (M8.8). The pages are the approved ui-login.md design since "Built with the real served pages" below;
routes, form fields, CSRF fields and states are the contract.

**What exists**

- `accounts.db` **schema 1** (`AccountsSchema`, forward-only migrations in its own `meta`): §11.1's DDL with the changes
  listed under "Schema 1 as built" below.
- **Argon2id** through `PasswordHasher`: libsodium's `crypto_pwhash` on native, Bouncy Castle 1.87 on the JVM, the same
  bytes (a shared vector on both targets; RFC 9106's and the reference implementation's vectors on the JVM). m = 19 MiB,
  t = 2, p = 1, 16-byte salt, 32-byte hash, PHC strings; at most 2 at once, 20 waiting, 5 s wait, then 503; rehash on
  sign-in when the stored cost is lower. SHA-256 through libsodium/`MessageDigest`; HMAC and SHA-1 in common Kotlin.
- **Sessions** (`SessionService`): browser (`__Host-hiki_session`, `Secure`, `HttpOnly`, `SameSite=Lax`, `Path=/`; plain
  `hiki_session` on a private `http://` origin) and app (bearer) sessions, hashed secrets, A3's lifetimes, a 60 s cache
  of 1,000 validated sessions, `last_seen_at` written at most once a minute, rotation with a 60 s grace and reuse
  detection over **every** rotated-away secret, revocation with reasons, lists. `revocations` (a flow of session ids) is
  the seam for the socket registry.
- **Sign-in** (`SignInService`): the password step, the second step on `login_challenges` (5 min, 5 attempts), `/reauth`
  (`recentAuthAt`, 10 min), password changes (revoke every other session). Per-network buckets (10/min, 100/h; IPv6 by
  /64; `X-Forwarded-For` only from `HIKI_TRUSTED_PROXIES`, right-most untrusted hop), the per-account delay (5 free
  failures, then 1, 2, 4 … 60 min), one Argon2id on every refusal path (counted in tests).
- **2FA** (`TwoFactorService`): optional TOTP (RFC 6238, ±1 step, replay refused at or before the last accepted step),
  secrets sealed with XChaCha20-Poly1305 under a key derived from `server-secret.key`, ten recovery codes (80 bits,
  SHA-256, single use), disable, new codes, admin reset.
- **Enrolment** (`EnrolmentService`): the first-admin setup link (A12), account setup links an admin creates, invites
  (fixed username optional, 7 days default, 30 at most), open sign-up (off by default; approval mode; 5 accounts an hour
  per network), reset links (24 h). One-time tokens are 32 bytes in the path, stored as SHA-256, used by one conditional
  `UPDATE`.
- **App sign-in** (`AppSignInService`): `/login/app` with PKCE `S256`, the three callbacks (loopback, App Link,
  `io.hiki:`), requests living 10 minutes, one-time codes living 60 s and burnt on the first exchange attempt.
- **Admin queries and actions** (`AccountAdmin`) for the panel and the CLI, every action audited (`audit_events`).
- **The CLI** `hiki-server admin setup-link | create-admin <username> [name] | reset-link <username> | reset-2fa <username>`
  on a running server's directory.
- **The Principal seam** (`Principal`, `ApplicationCall.hikiPrincipal`): `LocalOwner` in local mode, `User(userId,
  sessionId, sessionKind, serverRole)` in hosted mode, with `principalKey` = `u:<userId>`. M8.3 swaps the sync routes'
  fixed `LOCAL_OWNER_PRINCIPAL` for it; nothing else in identity changes.
- **`GET /api/v1/health`** reports `mode`, `version`, `opsVersion`, `minOpsVersion`, `formatVersion`, `setupRequired` and,
  hosted, `name`.

**Decided in M8.4a without the user** (also in "Proposed" 89–106 and "Gaps" G37–G42):

- **No Unicode normalization** (proposal (1)'s NFKC): Kotlin/Native has none without ICU, and the JVM and native servers
  must hash identically. Usernames are ASCII-lowercased and anything outside `[a-z0-9._-]` is refused (full-width input
  gets a message instead of a silent fold); passwords are hashed as the UTF-8 of what was typed.
- **The common-password list** is the 8-or-more-character part of a published list since G37 (done with the real
  pages): SecLists' NCSC top 100,000.
- **Second-factor failures count toward the account's delay**, and a right password whose second step is still open does
  not reset it; only a completed sign-in does. Otherwise a password holder could try 5 codes per password entry forever.
- **Pre-session forms** (`/login`, `/login/2fa`, `/setup`, `/invite`, `/signup`, `/reset`) carry a CSRF token too:
  `HMAC(form key, value)` of a random `SameSite=Strict` cookie. Session forms carry the session's synchronizer token.
- **The setup link is printed at every start until setup is done**, each one replacing the last ("used or replaced",
  ui-login.md §1). Setup links never expire.
- **The workspace file is not moved yet** (A12 step 2): it stays `hiki-server.db` with its id; setup registers it in
  `workspaces` and `workspace_index` as the first admin's personal workspace. `WorkspaceRegistry` (M8.4b) renames it.
  Until then, hosted sync routes answer **404 `notFound`** to a signed-in user without a `workspace_index` row, and a socket
  of such a user is closed.
- **`/login/app` requests are stored** (`app_requests`, 10 minutes) and continue at `/login/app?request=<id>` through
  `/login` and `/login/2fa`; the confirm page's CSP widens `form-action` by exactly the callback's origin (ui-login.md §3).
  The app may pass `state` (echoed back) and `login_hint` (prefills the username).
- **401 `sessionRevoked` carries a coarse reason** (`expired`, `revokedByUser`, `revokedByAdmin`, `passwordChanged`,
  `disabled`, `possibleTheft`), `endedAt`, and for `revokedByUser` the revoking device's name (ui-login.md question 8,
  proposed): behind `SessionService.explainEndedSessions`, default on.
- **`http://` public origins** are accepted only for private hosts (loopback, RFC 1918, `100.64/10`, IPv6 ULA, `.local`,
  `.home.arpa`, `.localhost`; ui-login.md question 7); `HIKI_ALLOW_INSECURE=1` still overrides (proposal (61)).
- **A deleted account is a tombstone** that keeps its username reserved (shares by username must never reach a newcomer);
  a rejected sign-up is removed entirely and frees its name. A 2FA reset also signs the account out everywhere.
- **Invites store their organization and workspace part** (`InvitePayload`); M8.6 applies it.
- **The password repeat is required** wherever a new password is set (the user, 2026-11-16): field `confirm`, refusal
  `passwordsDiffer`.
- **Sign-in is independent of the delivery** (an in-app sign-in screen is still open): `SignInService` takes the session
  kind; a native credential endpoint would call it with `App`. Not built.
- **One first-party script by hash** may run on the served pages (the user, 2026-11-16): `AUTH_PAGE_SCRIPT_SOURCES` adds
  it to `script-src` (see "Built with the real served pages").
- **The TOTP QR code** is drawn since the real pages (G38, done).
- **Revoked sessions' sockets are not closed at once**: `SessionService.revocations` announces them; the multiplexed
  socket (M8.4b) closes them (G39). Revocations by the CLI reach the server's session cache within 60 s.
- **`SERVER_VERSION`** is a TEMPORARY constant (`0.8.0-dev`) until the build stamps one (G40).

**Built with the real served pages** (2026-11-16; ui-login.md revision 11, reference `Protiki/login/`):

- **Pages:** `AuthPages` (every page and state of ui-login.md §1–3 and the generic 404) on `AuthKit` (the mockup's
  components) and `Html`/`HtmlBuilder`, a small templating layer that escapes every text and attribute by default. The
  markup is the mockup's own (same classes and structure), so the stylesheet is the approved one.
- **Static files** under `/_hiki/` with content-hashed names and a year's immutable cache: the stylesheet (the mockup's
  CSS without the mockup bar, plus served-only rules), **one first-party script** (`hiki.js`: show/hide, strength line,
  live mismatch, copy, print, countdown, the step motion, the crop preview, the keyboard on phones) and the app's own
  Inter and JetBrains Mono files. `:server:generateAuthAssets` embeds them as base64 in generated common Kotlin (no
  resources on Kotlin/Native, no Node). The script is allowed by the SHA-256 of the served bytes, computed at startup
  (`AuthAssets.scriptSource`), and loaded with the same hash as `integrity`. Icons are a Material Symbols Rounded subset
  as inline SVG (`AuthIcons`, generated from the official variable font by `server/scripts/generate-auth-icons.py`).
- **Motion across page loads:** every step is its own page (PRG). Before leaving, the script keeps the outgoing header
  block and form in `sessionStorage` (field values, codes, the key and the QR code masked) and the next page plays the
  mockup's slide, fade, entrance and height spring from it; the same step again (an error) doesn't move.
- **CSP** as ui-login.md, with `img-src 'self' blob:` on setup step 3 only. **`Referrer-Policy: same-origin`** (header and
  meta) replaces the spec's `no-referrer`: under `no-referrer` browsers send `Origin: null` with form posts, which the
  Origin rule (A35) refuses; `same-origin` still sends no Referer to any other site, so token paths never leave. Tested
  by a form post sent as a browser sends it under the served headers (`Origin` the public origin, the only `Referer` the
  server's own page) in `AccountRoutesTest`.
- **Server image** (ui-login.md "Server image"): `ServerIconStore` keeps our own re-encoded 256 × 256 PNG as
  `server-icon.png` in the data directory (so in the backups, A33), through M8.4b's shared seam
  (`images/ImageUploads.kt`, `normalizeImage`) with `SquarePngEncoder` (EXIF orientation, square crop, area-average
  scaling, our own PNG and deflate writer) and a polyglot check (bytes after the image's end are refused). Routes:
  `GET /server-icon[?v=<hash>]`, `POST`/`DELETE /admin/server-icon` (admin, recent auth, CSRF, audit
  `server.iconChanged`), and in setup step 3 the `multipart/form-data` post of `/setup/server` (deviation: ui-login.md
  names `POST /setup/{token}/icon`, but the token is used up at step 1, and step 3 is an authenticated post already).
  `/api/v1/health` adds `icon: {url, hash}` or `null`. **Codecs:** none on the server since deploy.md D1 (2026-11-18):
  the browser (hiki.js, hiki-admin.js: canvas) and the apps (Compose's decoder) decode the file, crop and scale the
  square and upload the 256 × 256 pixels as `HIKIRGBA` (core `IconUploadFormat`); `normalizeImage` checks that fixed
  format and writes the PNG with the server's own Kotlin encoder (`images/PngWriter.kt`). The stb, libwebp and
  TwelveMonkeys codecs (user decision of 2026-11-16) were removed with it.
- **QR code:** `QrCode`, a port of Project Nayuki's QR Code generator (MIT) reduced to byte mode and level M.
  `io.github.g0dkar:qrcode-kotlin` 4.5.0 (MIT) was checked first: it publishes no linuxX64 or mingwX64 artifacts.

**Third-party code and data of the served pages** (pinned exactly; licences):

| What | Version, pin | Licence | Where |
|---|---|---|---|
| QR Code generator | port of Project Nayuki's library | MIT | `QrCode` |
| Common passwords | SecLists `100k-most-used-passwords-NCSC.txt` at commit `913b327317496d062bcc7cace524aaad8a693be2`, SHA-256 `c2e5696882c603b76bb67a47ee970897e5a76fc4c3f5547abe3d0ca340c576e0`; its 46,483 entries of 8+ characters (12+ until 2026-12-01) | MIT | `PasswordPolicy`, `src/commonMain/data/` |
| Material Symbols Rounded | the official variable font 2.971 (glyph subset as SVG paths) | Apache-2.0 | `AuthIcons` |
| Inter, JetBrains Mono | the app's own font files (`app/…/composeResources/font`) | SIL OFL 1.1 | served fonts |

**Wired with M8.3** (the merge of both, 2026-11-16; proposals (107)–(109)): in hosted mode the sync routes (feed, push,
socket) act as the session's principal (`syncPrincipalKey`: `Principal.User.principalKey`, `u:<userId>`), and
`SyncService` resolves keys through `AccountPrincipals`: the user who owns the served workspace in `accounts.db` (the
first admin, A12 (21); refreshed at startup and when setup completes) is its Admin and sees everything; `u:local` holds
nothing; every other user follows the workspace's own access state (`access_members`, grants), as in local mode. The
debug access API answers 404 `debugRefused` and `Hiki-Debug-Principal` 400 `debugRefused` (a socket carrying it is
closed); sync health answers only the owner. Local mode is unchanged. `HostedSyncEndToEndTest` covers setup, sign-in, a
feed as the admin, a second user without access (404, and with a `workspace_index` row an empty feed by the canary
helpers) and the refused debug paths.

### Built in M8.4b (the server, 2026-11-16): workspace registry, members, the multiplexed socket

Code: server `workspaces/` (`WorkspaceFiles`, `migrateLegacyWorkspace`, `WorkspaceRegistry`, `Workspaces`,
`WorkspaceRoutes`), `SyncSocket.kt` (`SyncSockets`, `PresenceHooks`), `accounts/WorkspaceDirectory.kt` (the `accounts.db`
side; no workspace machinery, `OutgoingPathsTest` still holds), the rewritten `HikiModule.kt`; core
`accounts/AccountWire.kt` (the identity types moved from the server, plus the workspace and member types), `sync/SocketProtocol.kt`,
`SyncApi.workspace…Path`, `previewRoleChange`. **Versions unchanged:** `OPS_VERSION` 14, server workspace schema 11,
`accounts.db` 1 (nothing needed a new column: members' bookkeeping was already in `access_members`).

- **Storage layout (A11) in both modes.** Every workspace is `workspaces/<id>.db`; the file must hold its own id
  (`prepareServerDatabase(expectedWorkspaceId)`, a copied file is refused). Local mode serves exactly one file there (a
  new one on a fresh directory; several refuse to start: "set `HIKI_PUBLIC_ORIGIN`").
- **The migration (A12 step 2)**, `migrateLegacyWorkspace`, runs at every start before anything opens a workspace, in
  both modes: open `hiki-server.db`, bring its schema up to date, `wal_checkpoint(TRUNCATE)`, close, refuse if the WAL
  still has content, delete the empty `-wal`/`-shm`, then **one rename** to `workspaces/<id>.db` (the commit point). Before
  the rename nothing has moved and every step is idempotent; after it the old name is gone. A target that already exists
  while the old file does too is refused, never overwritten. Hosted mode before setup offers the one unregistered file
  as the first admin's workspace (also after a restart). Tested on copies of an old-layout fixture
  (`WorkspaceMigrationTest`), and end to end from a local canary workspace (`HostedSyncEndToEndTest`).
- **`WorkspaceRegistry`** (A11, A37): workspaces open lazily, are reference counted by **leases** (a request holds one
  while it runs, a feed while it streams, a socket per followed workspace), close after 10 minutes without one, and are
  **capped at 32**: one more closes the least recently used idle workspace; when all are in use the answer is 503
  `busy` (`SyncErrors.BUSY`). Local mode's workspace is pinned. An unknown id never touches the disk; a registered id
  whose file is missing is 404 (never re-created empty).
- **Who may use a workspace** (proposal (93), `Workspaces.open`): local mode, the one workspace for the token; hosted,
  in this order, the id is a live registry row, `workspace_index` lists the user (cheap, nothing opened otherwise), and
  **the file agrees now**: owner, member, or at least one visible scope (a guest). Anything else is 404 `notFound`, the
  answer for a workspace that doesn't exist. A refused open repairs the cache (a stale row stops listing the
  workspace). `workspace_index` is rebuilt per workspace after every applied access command (authority first) and on
  every opening, and for every registered workspace at startup (A11's startup check).
- **Guests sync their scope** (the gap after the M8.3/M8.4a merge): a user with a page entry above None or a type grant
  and no membership is a `guest` in `workspace_index`, lists the workspace (`relation: guest`), and gets exactly the
  rows of their pages and their schema closure through the same filtered feed.
- **Routes** (`workspaceRoutes`; the table in its KDoc): `GET/POST /api/v1/workspaces`; per workspace
  `/api/v1/w/{id}/operations`, `/feed`, `/sync/health` (owner only), `/members` (GET for members, POST/PATCH/DELETE for
  Admins), `/pages/{pageId}/access/{userId}` (PUT/DELETE, the share dialog's user rows), `/people?query=`. Bodies and
  answers are `io.hiki.core.accounts` types. The single-workspace `/api/v1/operations` and `/api/v1/feed` remain only on
  local-mode servers (proposal (51)); hosted mode answers them 404. `OPS ≤ 13` paths still answer 426.
- **Members** (A9): the owner of a personal workspace is listed first as `ownerUser` (implicit Admin; its role can't
  change and it can't be removed: 409 `notPossible` + `ownerRole`); stored members are `direct`. Members see the list;
  only Admins see guests (with `pagesVisible`/`pagesEditable`) and last activity. Adding takes an exact username, and
  non-Admins are refused **before** the lookup (no username probing). `commenter` is refused until comments exist.
  Organization roles (`orgAdmin`, "Admins via <organization>") come with M8.6.
- **Personal workspaces** (A9): `GET /api/v1/workspaces` creates the caller's personal workspace on first use if they own
  none ("every user gets one", lazily: the identity code can't touch workspace files); `POST` creates more.
- **The multiplexed socket** (A27; core `SocketProtocol.kt`): one socket per device; `subscribe` replaces the set of
  workspaces with feed nudges (unlisted ids left out silently; local mode subscribes its workspace on connect for old
  clients); page subscriptions `open`/`close` (≥ View now, at most 8, answered `opened`, or `lost` for a hidden or
  missing page, identical); **every published access snapshot re-checks the socket's subscriptions**: `lost` per page
  no longer visible, `changed` for a level change, and when the principal is no longer listed, `lost` for each open page
  and then for the workspace (the next feed is 404). Every message is made by `DeviceGate` and carries only ids the
  client sent. Limits: 20 messages per 10 s (more closes), 100 ids per `subscribe`, 16 sockets per session, 64 per user,
  300 server-wide. Presence messages are accepted for open pages only and handed to `PresenceHooks` (`PresenceRegistry`, M8.9, A28);
  `SyncSockets.subscribersOf(workspace, page)` is the seam for A29's live relay.
- **Workspace metadata and icons** (requested by the user for the sidebar header, footer and switcher, 2026-11-16):
  `GET /api/v1/w/{id}` → `WorkspaceMetadata(id, name, relation, role, ownedByMe, ownerKind, organizationId?,
  organizationName?, icon?)`; `WorkspaceSummary` carries the same `icon` and organization fields. An icon is a 256 × 256 PNG
  stored as `workspaces/<id>.icon.png` beside the workspace file (atomic replace), set by workspace Admins with `PUT
  /api/v1/w/{id}/icon` (the raw image, PNG/JPEG/WebP up to 1 MB, optional `x`, `y`, `size` crop; 422
  `ImageRefusalBody`) and removed with `DELETE`; served to **everyone the workspace lists: members and guests**
  (`GET …/icon?v=<sha256>`, `private`, immutable by hash, `nosniff`; **decided by the user 2026-11-17**: guests see the
  icon as they see the name, replacing M8.4b's members-only rule); outsiders get no icon reference and 404. Uploads go through the
  shared seam `server/…/images/ImageUploads.kt` (`normalizeImage`, `ImageEncoder`): size, no SVG, type by magic bytes,
  no polyglot and no animated WebP, header dimensions ≤ 8000 px, crop bounds, then the encoder: since the served-pages
  merge the real `SquarePngEncoder`, the same as the server image's (PNG, JPEG and WebP re-encoded to a fresh 256 × 256
  PNG; G48 closed). Uploads are the raw image (apps) or `multipart/form-data` (served pages; the first file part, fields `x`,
  `y`, `size`). A change sends `{"workspace":{"workspaceId"}}` to members' sockets following the workspace (G-ID3's
  change notice). Tested by `WorkspaceIconTest` (JVM) and `WorkspaceIconUploadTest` (every target: the route accepts
  PNG, JPEG and WebP, refuses SVG, polyglots, animated WebP and GIF).
- **Local mode's name and icon** (the user's review, 2026-11-17: "Why can't I change the name and icon of a workspace on
  this computer?"). Local mode already served the workspace routes for its one workspace (`Workspaces.open`: the
  token's principal; `LocalOwner` is the workspace's Admin), so **no new route and no change to the single-workspace
  sync paths**: `PUT/DELETE /api/v1/w/{id}/icon` worked as they were, and `PATCH /api/v1/w/{id}` no longer answers 409
  there. Without `accounts.db` the name is kept in `workspaces/<id>.name` beside the workspace file (UTF-8, atomic
  replace, owner-only, like `<id>.icon.png`; in backups with the directory); `GET /workspaces` and `GET /w/{id}` read
  it ("Personal" until renamed). The app sends the rename and icon calls with the server's local credentials
  (`HikiAccountBackend.withWorkspaceApi`; a local 401 is a wrong token, never "signed out"), fetches `GET /w/{id}` on
  opening a local workspace too, and Settings → General is editable for the workspace's Admin on every kind of server.
  `OutgoingPathsTest`, `RouteHardeningTest` and the leak suites are unchanged (no new responses or routes). Tested by
  `LocalWorkspaceSettingsTest` (app against the in-process server: rename, icon, restart, the General page).
- **The switcher's list** (ui-app-identity.md G-ID2): `WorkspacesResponse(workspaces, organizations, joinable)` with
  `WorkspaceSummary.roleSource` and `viewOnly` (a Viewer: the "View only" hint) and an `ETag` (`If-None-Match` → 304);
  `organizations` and `joinable` stay empty until M8.6. Deviations from G-ID2's sketch: `owner` is `ownerKind` +
  `ownedByMe` (the owner's user id isn't sent), `orgAccess` and `updatedAt` come with M8.6, and the routes stay under
  `/api/v1/w/{id}/icon` (proposal (110)) instead of `/workspaces/{id}/icon`. **G-ID1 (user avatars) is deferred** to a
  later milestone (it needs per-user visibility across shared workspaces); the apps show initials and the display name
  from `MeResponse` and `MemberSummary`.
- **G39 closed:** `SessionService.revocations` closes a revoked session's sockets at once (`{"session":"revoked"}`,
  then close); each socket also re-checks its session every 60 s (expiry, revocations by the CLI).
- **Tests:** `WorkspaceMigrationTest`, `WorkspaceRegistryTest`, `HostedSyncEndToEndTest` (owner, outsider, a stale cache
  row, **a guest syncing exactly the granted page**), `WorkspaceIsolationLeakTest` (two workspaces of canaries; suite 1 over
  every route enumerated from the routing tree, a new route fails until listed; the socket never crosses workspaces),
  `RevocationLeakTest` (suite 7: grant revoked, role changed, member removed, session revoked, password changed, session
  expired), `SessionLeakTest` (suite 8: foreign `Origin` and missing CSRF on every enumerated write, form bodies on JSON
  writes, signed-out and expired sessions), `WorkspaceMembersTest`, `MultiplexedSocketTest`, `WorkspaceIconTest`,
  `HostedClientEndToEndTest` (the real storage `SyncClient`, workspace transport and shared socket hub against the hosted
  server: an owner's edits reach a guest by nudge within the grant; a revoked grant stops the guest with `WorkspaceLost`);
  the PKCE test also checks
  rotated-away tokens on the workspace routes.

**Schema 1 as built** (differences from §11.1): secret hashes are lowercase-hex `TEXT` (the server's SQL layer binds
text and integers); `sessions.previous_secret_hash`/`previous_valid_until` became the table
`retired_session_secrets(secret_hash, session_id, valid_until)`; `sessions.rotated_at` and `revoked_by_session`;
`users.last_login_at`; `login_challenges.next_path` (was `app_request_json`) and `session_kind`; `app_codes.redirect`;
the table `app_requests`; `one_time_links.id` (a public handle).

**Audit events written** (A34): `signIn`, `app.signedIn`, `account.setupCompleted`, `account.created`,
`account.signedUp`, `invite.created`, `invite.revoked`, `invite.used`, `signup.approved`, `signup.rejected`,
`setupLink.created`, `resetLink.created`, `password.changed`, `password.reset`, `twoFactor.enabled`,
`twoFactor.disabled`, `twoFactor.reset`, `twoFactor.recoveryCodesRegenerated`, `session.revoked`, `session.revokedAll`,
`session.possibleTheft`, `user.roleChanged`, `user.disabled`, `user.enabled`, `user.deleted`, `settings.changed`.

**Tests** (`server/src/commonTest/…/accounts/`, `…/crypto/IdentityCryptoTest`, `jvmTest/…/crypto/Argon2JvmTest`, on the
JVM and linuxX64): every flow and refusal, no enumeration (identical answers, one Argon2id each, a timing check at the
real cost), the network and account limits, rotation and theft, PKCE, setup-link single use (also concurrent), TOTP
replay, reset links, cookie flags, CSRF on every form kind, the upgrade of a local data directory, the CLI on a live
directory.

### Built in M8.10 (2026-11-18): DoS limits and storage quotas (deploy.md D2), hardening, RAM

Code: server `DosLimits.kt` (`ServerLimits`, `DosLimits`, `FullFeedGate`, `AccessCommandLimit`),
`workspaces/StorageQuotas.kt`, `accounts/Throttling.kt` (`AttemptLimiter.tryAcquire(key, cost)`: a push takes one token
per operation), hooks in `HikiModule.handlePush`/`handleFeed`, `WorkspaceRoutes` (icon upload), the admin panel's
Storage area, `WorkspaceRegistry` (the line) and `Workspaces.reconcileAll`; client: storage `SyncTransport`,
`HttpSyncTransport`, `SyncClient`; core `SyncErrors.RATE_LIMITED`, `QUOTA_EXCEEDED`. **Versions unchanged:**
`accounts.db` 5 (`workspaces.quota_bytes` existed since schema 1; the default is the `server_settings` key
`storage.defaultQuotaBytes`), workspace schema 12, `OPS_VERSION` 14.

- **A35's limits, hosted mode only** (local mode's one owner is never limited), every number configurable
  (`HIKI_LIMIT_*`, `HIKI_WORKSPACE_QUOTA_MB`; deploy.md §2 "DoS limits and the storage quota"; 0 switches one off):
  pushes 600 operations a minute per session (token bucket, burst 600); full diffs 1 per session and 4 server-wide at
  once, waiting in a fair line up to 20 s; incremental feeds 60 a minute per replica; access commands 120 a minute per
  user (every write of the authenticated JSON API except pushes and icon uploads, a route-scoped plugin after
  authentication; `RouteHardeningTest` enumerates the routes); storage 1 GB per workspace. Whether a feed is a full diff
  is decided before the answer starts (`SyncService.continuedReplica`: the cursor opens and names this principal,
  device and a stored replica), so a tampered cursor queues as a full diff instead of escaping the replica's bucket.
- **Refusals:** 429 `rateLimited` with `Retry-After` and the constant `{"error","serverOpsVersion"}` body; 413
  `quotaExceeded`, the same constant body: no size, no quota (a restricted member must not learn how much the hidden
  part holds). A caller not listed for the workspace still gets 404 first. Anonymous link sessions keep A25's push
  buckets (120 per session, 1,000 per link).
- **Quota usage** = the database's used pages (`page_count − freelist_count`, so deletions free space before any
  `VACUUM`) plus the icon file; measured at most every 10 s per workspace on the push path. The admin panel's Storage
  area shows usage of the quota per workspace, the default (a button group; settings key `defaultQuota`, undoable,
  audited `settings.changed`) and each workspace's own quota (its row's menu, `POST /admin/workspaces/{id}/quota`,
  audited `workspace.quotaChanged`). Note: deletes are soft (the trash), so they free nothing until a purge.
- **The limit switch** (2026-11-18, the user's decision): **Storage limits** on `/admin/storage` (settings key
  `storageLimits`, `server_settings` key `storage.limitsOn`, undoable, audited `settings.changed`; the configured
  start value is `HIKI_STORAGE_LIMITS`, on by default). Off: `StorageQuotas.effectiveQuotaOf` is 0 for every workspace,
  nothing is refused for size, usage is still shown (rows show no "of …" and no "full"). Per workspace, **No limit** is
  its own quota 0 (the row's menu; the row says "no limit"). The default's button group no longer offers No limit (the
  switch does), unless 0 is the configured default.
- **Full workspaces** (2026-11-18, "delete data has to work"): `StorageQuotas.stateOf` is `Room`, `Full` (at or over
  the quota) or `OverGrace` (over the quota by more than 1 % of it, at least 1 MB). `Full` accepts a push only if every
  operation passes core `FullWorkspaceRules.mayPushWhenFull`: every change is `page.delete`, `block.delete`,
  `savedView.delete`, `type.delete`, `property.delete`, `value.delete`, `page.removeType` or `type.setIcon` without an
  icon, each a rewrite of one existing row in place (a flag or a cleared field: no new row, no longer row). Everything
  else, and a push mixing both, is the constant 413, nothing applied; uploads too. `OverGrace` refuses every write:
  deletes still add a log line and row versions, and a stream of them (even of the same page) must not grow a full
  workspace without bound. Why this is safe: no accepted change adds stored content; the bookkeeping is bounded by the
  grace and by the push rate limit; the refusal body stays constant (a member learns only that the workspace is full,
  which the app shows anyway).
- **The client when full:** after a 413 the client keeps pushing for the 5-minute pause, but only the outbox's leading
  operations that pass `mayPushWhenFull`, alone (one push of only deletes). After the cycle's feed has settled the
  outbox (everything the server had taken is confirmed, so nothing left in it was ever accepted), storage
  `FullWorkspaceOutbox` reorders it in one rebase (unwind, rewrite, re-apply; the same device sequences, the moved
  operations re-encoded with their new one, operation ids unchanged): a content delete (`page.delete`, `block.delete`,
  `value.delete`, `page.removeType`, `savedView.delete`) moves ahead of the refused operations before it only if it
  names no id they name (every UUID anywhere in either operation: ids, value paths, text references), where a refused
  operation also counts the page of every block it names and every ancestor of every page it names; a bulk or unknown
  change among them stops all moving behind it; schema deletes never move. Disjoint operations commute, so the server
  ends in the same state, and every operation applies or is refused as in the original order. The moved deletes are
  pushed in the next cycle (`requestSync`). If even a push of only deletes is refused (past the grace), nothing is
  pushed until the pause ends (`resume()` retries at once). Residual risk: a push from a cancelled earlier cycle still in
  flight on the server when the outbox is reordered would be answered `duplicate`/`outOfOrder` afterwards; the outbox
  then waits for the next feed's confirmation as for any lost response.
- **Clients:** `SyncTransportException.RateLimited(retryAfter)` and `QuotaExceeded`. A 429 part-way through a long
  outbox stops the push without failing the cycle: the feed confirms what got through (nothing is pushed twice), then
  the loop waits the `Retry-After` and continues: no backoff, no offline state. A 413 keeps the changes in the outbox,
  still runs the feed, sets `SyncStatus.storageFull` and pauses pushing for 5 minutes (`resume()` tries at once).
- **G45, a fairer queue:** at the registry's cap, an opening waits in line (first come first served, up to 5 s, at most
  64 waiting; `WorkspaceLimits.queueWait`/`maxWaiting`) for a workspace to become idle instead of 503 `busy` at once; an
  already open workspace never waits.
- **G43, a plain connection:** the startup reconciliation reads a closed workspace's access tables through one plain
  connection (`WorkspaceFiles.readAccessState`, current schema only) instead of opening its service; open workspaces,
  older files (opening migrates them) and workspaces with kept links (their holders need visibility resolution) open as
  before.
- **RAM (A37):** measured with `server/scripts/measure-ram.mjs` on the native release build (deploy.md §10 "RAM"): idle
  17.8 MB; 1/10/50 simulated sessions 21.8/38.6/44.5 MB (peak 50.2); a 10,000-page, 20,000-block workspace: 108.7 MB
  while pushing, 167.7 MB peak with 10 full feeds at once, 128.4 MB 10 s later.

Tests: `security/DosLimitsTest` and `security/StorageQuotaTest` (commonTest: JVM and linuxX64), `RouteHardeningTest`
(every JSON write under the access-command limit), `WorkspaceRegistryTest` (the line), `WorkspaceReconcileTest`,
`SyncClientTest.pushLimitsStopThePushButNotTheFeed`, `SyncClientTest.aFullWorkspaceStillGetsTheDeletesThatCanSafelyGoFirst`,
core `FullWorkspaceRulesTest`, `HttpSyncTransportErrorsTest`.

**Not built in M8.10:** the app doesn't show `storageFull` or a 413 on an icon upload yet (it reads the latter as an
unknown image problem; the screens are proposed in ui-storage.md, awaiting review); purging the trash (so deleting
frees space); a socket's subscription refused at the registry's cap is still left out silently (G45's other
half, in the socket code); limits are per process (one server).

### Built 2026-11-18: trash purging ("Delete forever", "Empty trash")

Code: core `Change.PagePurge` (`page.purge`), `operations/Purge.kt` (`subtreeOf`, `purgedRows`), `Footprints.pagePurge`,
`FootprintView.subpagesOf`, `FullWorkspaceRules` (`shrinksStorage`); server `SyncService.purgeRows`,
`AccessIndex.removeRow`/`purgeAccess`, `WriterAuthorizer` (the purge's refusal), `StorageQuotas` (re-measure,
`admitsPush`); storage `PendingOperations.deletePurgedRows`; app `PageTreeStore.deleteForever`/`emptyTrash`,
`TrashDialog` + `TrashPurgeConfirmation`, `FREE_UP_SPACE_AVAILABLE` on (Free up space opens the trash).
**Versions:** `OPS_VERSION` **15** (a new kind, Change.kt's rule; 14 clients get 426 as before); workspace schema 12,
client migrations and `accounts.db` 5 unchanged (no new table or column).

- **`page.purge(pageId)`** deletes a page in the trash (itself or an ancestor deleted) forever with its whole subtree
  (subpages trashed separately included), their blocks, type memberships, values and preview overrides, and the pages'
  access entries. Description pages can't be purged. Not undoable (no inverse; the device drops undo groups naming the
  purged rows). An operation with a purge holds only purges (`malformed` otherwise). Apply validates and writes no
  rows; the server's writer and the device's local writer delete `Purge.purgedRows` after it applied.
- **Who may purge (decided here, following A19/A20):** **Full access on the page and on every page of its subtree**
  (A20's row changes from `SystemOnly`). Admins have Full everywhere; Editors when "editors may share" is on; others
  where a page was shared with them at Full. A purge refused for a page below the one named reads `readOnly` whether
  that subpage is hidden or only not Full, so the refusal doesn't tell the two apart; a hidden named page reads
  `notFound` as usual. **Empty trash** is one purge operation per trash entry, so the server purges those the caller
  may purge and refuses the rest (they reappear in the trash, the refusal shown as any other).
- **On the server:** the writer deletes the rows, their `row_versions` entries (with a `row_departures` entry each, no
  current scope) and the pages' `access_entries`, and takes them out of the access index. Every replica that held a
  purged page loses its scope in its next feed (the scope is no longer visible: A21's removal); a replica that never
  held it gets nothing (`PurgeTest`: no removal, row or id).
- **Quota usage drops at once:** usage is the database's used pages (`page_count − freelist_count`), so the freed
  pages count without a `VACUUM`; a purge makes the last measurement stale (`SyncService.purgesCommitted`), so the next
  push is measured afresh. A full workspace takes purges (`FullWorkspaceRules.mayApplyWhenFull`), the outbox may move
  them ahead of refused operations (a refused operation inside the subtree names the purged page as an ancestor, so the
  purge waits for it), and past the grace a push of **only** purges is still taken (`shrinksStorage`).
- **On the device:** the purge deletes the rows locally at once with before-images (a rebase's unwind restores them, a
  refusal brings the page back); the trash dialog has **Delete forever** per entry and **Empty trash**, each behind a
  confirmation ("Delete “Plan” forever?" / "Empty trash?", "… will be deleted permanently. You can't undo this.";
  FilledTonalButton to confirm, Cancel the default).

Tests: core `PurgeTest`, `FootprintTest` (the purge's cases); server `access/PurgeTest` (who may purge, refusals,
feed removals only to holders, usage drop); app `StorePageTreeStoreTest.deleteForeverAndEmptyTrash…`,
`TrashPurgeConfirmationTest`, `StorageFullStateTest`.

**Not built:** retention (purging after 30 days, operations.md §6.6: the same `page.purge` as a server operation);
the app doesn't hide Delete forever for pages the user may not purge (the server refuses them); a client past the
grace with ordinary deletes queued ahead of a purge still sends them together (refused as a whole until an admin
helps); the largest-pages "Free up space" dialog (ui-storage.md) — Free up space opens the trash; share links whose
target was purged aren't deleted from `accounts.db` (A24 says they go; they resolve to nothing, like a missing page).

### Built in M8.8 (2026-11-17): the server admin panel `/admin` and built-in backups

Code: server `admin/` (`AdminRoutes`, `AdminPanel`, `AdminPages`, `AdminDialogs`, `AdminFrame`, `AdminKit`, `AdminAssets`,
`AdminIcons`, `AdminTime`, `AdminSystem`, `MaintenanceGate`), `admin/backups/` (`Backups`, `Tar`, `StreamingSha256`),
`web/hiki-admin.css` and `web/hiki-admin.js`; minimal hooks elsewhere (listed below). Hosted mode only; local mode has no
panel. **Versions unchanged:** `accounts.db` 1, workspace schema 11, `OPS_VERSION` 14 (backup settings are
`server_settings` keys; nothing needed a column).

- **The approved design** (ui-admin.md; reference `Protiki/admin/admin.html`, pane variant A): the mockup's markup and
  CSS, server-rendered on the sign-in pages' stack (`HtmlBuilder` escapes everything; the panel's own stylesheet and **one
  first-party script** under `/admin/assets/`, hashed names, a year's immutable cache, the script allowed by the SHA-256
  of its bytes and loaded with it as `integrity`; the app's Inter and JetBrains Mono from `/_hiki/fonts/`; Material
  Symbols Rounded 2.971 as inline SVG, `AdminIcons`, generated by `server/scripts/generate-admin-icons.py`). CSP:
  `default-src 'none'; script-src 'sha256-…'; style-src 'self'; font-src 'self'; img-src 'self' blob:; connect-src 'self';
  form-action 'self'; frame-ancestors 'none'; base-uri 'none'` (A31's, plus fonts, images, `blob:` for the image crop
  preview and `connect-src 'self'` for the script's dialog fetches). No inline style anywhere: bar widths are `.pN`
  classes (the mockup's `style="width:…"` would be refused).
- **Progressive enhancement:** every area is a page (`/admin/<area>`; `/admin` itself lists first on a phone, A31
  "Narrow"), every dialog a page state (`?dialog=…`, rendered open over the page; Cancel links back), every snackbar a
  redirect's `?m=…` (with Undo forms for settings and role changes), every switch the submit button of its own form,
  every menu a `<details>`. The script fetches dialogs and shows them in place, positions and closes menus (Escape,
  outside clicks), draws the overlay scrollbars, filters the sidebar ("Search settings", Enter opens the first match,
  Ctrl+F) and the user list live, copies links, crops the server image, takes dropped files, and reloads Backups while
  one runs. The server trusts none of it.
- **Access, CSRF, re-authentication, audit:** server admins only; a signed-in non-admin gets 404 on every page and form,
  a signed-out GET the sign-in page (`/login?next=`; **decided here**: A31's "everyone else 404" is kept for signed-in
  users and every POST, but an admin whose session ended must be able to sign in back to `/admin`). Every form carries
  the session's synchronizer token (403 without it, before anything else; the `Origin` rule runs first). Dangerous
  actions (ui-admin.md "Re-authentication", plus backup downloads, the server image and "Include the server key") need
  `recentAuthAt` within 10 minutes: a dialog of one asks first ("Confirm it's you", `POST /admin/reauth` → back to the
  dialog); a form posted without it gets the dialog (403) **carrying the form's own fields**, so the action continues
  once the password (and code) is right; nothing changes before. Every change writes its audit event.
- **Areas** (ui-admin.md "Server scope"): Overview (warnings; RSS and machine memory from `/proc`, disk free by
  `statvfs`/`File`, live sockets and signed-in sessions, live replicas and lag over the last day, last and next
  backup, database count and size; "Sync since start" over the open workspaces; "At a glance"), Users (search, chips,
  rows), User detail (server-admin switch, display name, 2FA reset, reset link shown once, workspaces and reach with
  the reach bar, sessions and "Sign out everywhere", disable/enable, delete), Invites & sign-up (switches, waiting
  accounts, open invites, the invite dialog with optional username, a workspace and expiry ≤ 30 days → link shown
  once), Sessions (chips, grouped by user, revoke one, revoke all), Workspaces (owner, members, guests, pages, size,
  last activity, id; menu: back up this workspace, who has access), Access rules (admins may invite; the rest shown
  as "Later"), Share links (lists `links`; empty until links exist), Who has access (a person's reach per workspace,
  or a workspace's people; "Why?" by role and counts), Backups, Storage, Sign-in & 2FA (Require 2FA stored, "Later"),
  Audit log (categories, paging), Server logs, About (**server name and image** with crop, public origin read-only,
  version, schemas, data directory, CLI, uptime).
- **Organizations (M8.6) are not built:** the scope switcher lists the server only (`AdminScopes.available`, the seam:
  organizations where the admin is Owner or Admin join the menu and open the app's organization screens, A32), and the
  Organizations area says they aren't available yet.
- **Backups (A33)**, `Backups`: `VACUUM INTO` over its own connection per workspace file and `accounts.db` (consistent,
  compacted, writers don't pause) into `backups/.incomplete-<id>/`, icons and the server image copied, the server key
  only with "Include the server key", `manifest.json` (format, versions, per file size, SHA-256, workspace id and name),
  then one rename to `backups/<UTC time>-<kind>/` (`daily`, `weekly` on Sundays, `manual`, `safety`, `uploaded`). The
  schedule (on by default, 03:00 **server time**, `localtime_r`/`java.time`; the Windows build uses UTC) runs once a day
  after its hour; retention keeps the newest 7 daily and 4 weekly (adjustable 1–30 / 0–12); manual, safety and uploaded
  backups stay until deleted. Leftovers of a crash (`.incomplete-`, `.scratch-`, `.upload-`) are removed at startup.
  - **Download:** the `.tar` streamed (exact `Content-Length`, attachment, `no-store`), audited `backup.downloaded`.
  - **Upload:** multipart, the CSRF field before the file (checked before a byte is read), recent auth checked too,
    streamed to `backups/.upload-…` up to `HIKI_BACKUP_UPLOAD_LIMIT_MB` (default 4000 MB; the body limit of that one
    path follows it). Read by a **small, careful ustar reader** (`extractTar`, no dependency): regular files only (links,
    devices, pax and GNU headers refused; `workspaces/` directory entries ignored), names only from the backup's own set
    (`manifest.json`, `accounts.db`, `server-icon.png`, `server-secret.key`, `workspaces/<uuid>.db`, `.icon.png`; so no
    traversal, absolute path or backslash can pass), each at most once, octal sizes only, per-file and total caps,
    header checksums. Then the manifest (`JsonLimits` depth check, strict decoding, format and version), every size and
    SHA-256 (`StreamingSha256`, common Kotlin), and each database **on the scratch copy**: SQLite header,
    `PRAGMA trusted_schema = OFF` before anything else, `PRAGMA quick_check`, the `meta` schema version (newer: "made by
    a newer Hiki"), a workspace file's own id. Accepted uploads become a backup of kind Uploaded (its note says when and
    by which version it was made); refused ones leave nothing behind.
  - **Restore** (from any backup on the server; the dialog offers one workspace or the whole server): the files are
    copied to a scratch directory and checked again (checksums, `quick_check`, versions), older schemas migrated there,
    and every workspace given a **new incarnation** (`startNewIncarnation`). Then a **safety backup** of what is
    replaced. One workspace: `WorkspaceRegistry.replacing` closes it (even with leases) and answers 503 `busy` for it
    during the swap, its sockets are closed (`restoring`), the file is swapped by one rename, its icon set or removed,
    and opening it again rebuilds `workspace_index`. The whole server: **maintenance mode** (`MaintenanceGate`: every
    request 503 `maintenance`, `Retry-After: 30`, except static files), every socket closed, every workspace closed,
    `accounts.db` swapped under its own lock and reopened (`AccountsDatabase.reopenAfter`), workspaces the backup lacks
    removed (they are in the safety backup), icons and the server image restored, caches forgotten (sessions, setup
    state, server image), `workspace_index` reconciled. A different server key in the backup is written and takes
    effect at the next restart (the panel says so). The admin stays signed in only if the backup has the session;
    otherwise the answer is the sign-in page. Devices meet the new incarnation: their old cursor gets a `replace` feed
    ("Use the server's workspace?"), tested end to end.
- **Audit (A34):** every event is also written to stdout as one JSON line (`{"audit":"…","at":…}`, the row's fields,
  never more) **after its transaction commits** (`AccountsDatabase.auditSink`), and kept in `/admin/logs`; `maintenance()`
  deletes events older than a year. New actions: `user.renamed`, `backup.created`, `backup.failed`, `backup.deleted`,
  `backup.expired`, `backup.downloaded`, `backup.uploaded`, `backup.uploadRefused`, `backup.restoreStarted`,
  `backup.restored` (detail: backup, safety backup, scope).
- **Hooks outside `admin/`** (each a few lines): `HikiModule` (wiring, `MaintenanceGate`, the upload path's body limit,
  `ServerLog` for the registry's log), `WorkspaceRegistry.replacing`, `SyncSockets.closeForRestore` (a close without a
  message), `AccountsDatabase.reopenAfter` and `auditSink`, `AccountsSql.audit`'s stdout line, `Accounts.forgetCachedState`
  and the audit retention, `SessionService.evictAll`, `ServerIconStore.reload`, `AccountAdmin.setDisplayName`,
  `AuthAssets.decode`/`fontVersion` made internal, `ICON_UPLOAD_PATHS` + `/admin/server/image`, `AccountsTuning.backupSchedule`
  (tests turn the schedule off).
- **Tests:** `AdminRoutesTest` (every page under the policy, every dialog, non-admin 404, missing CSRF, stale re-auth
  and its continuation, accounts, invites, sign-up approval, the last admin, sessions, disable, delete, reset link, the
  server name and image, audit and settings; JVM and linuxX64), `BackupArchiveTest` (SHA-256 against the platform, tar
  round trip, traversal, absolute paths, links, devices, pax/GNU headers, damaged, truncated, oversized, duplicate,
  base-256; JVM and linuxX64), `BackupRestoreTest` (JVM: back up, download, restore one workspace with the device's
  `replace` feed and undo by the safety backup, upload then restore, damaged / malicious / newer archives refused and
  nothing left, whole-server round trip with re-auth, schedule and retention), `AdminLeakTest` (A30 over the canary
  workspaces), `OutgoingPathsTest` (the admin outputs listed; `adminCodeCannotReadContent`), and the route suites
  (`WorkspaceIsolationLeakTest` category `Admin`, `SessionLeakTest`, `RouteHardeningTest`) over the new routes.

**Not built in M8.8** (kept for later, see Gaps G-A1–G-A5): moving workspaces to the trash, restoring and purging them;
revoking share links from the panel (no links exist before M8.5); per-page "who has access" with `effectiveEntries`;
audit export; organizations (M8.6).

### Built in M8.7 (2026-11-17): groups and blocks (§7a GR-M1 to GR-M3)

Code: core `access/Groups.kt` (`GroupScope`, `GroupRecord`, `BlockedBy`, `groupUsableIn`, `GroupNames`, `GroupLimits`,
`GroupPolicy`, `BlockPolicy`, `MembershipInputs`, `previewGroupChange`, `previewBlock`), `accounts/GroupWire.kt`; server
`accounts/GroupDirectory.kt` (`accounts.db` side and the in-memory `GroupRoster`), `workspaces/Groups.kt` (every group
and block action and check), `workspaces/GroupRoutes.kt`; app `sharing/ShareGroups.kt`. **Versions:** `accounts.db`
**4** (migration 3 → 4; §7a said 3, but M8.5 took 3): `groups`, `group_members`, `group_managers`, `invite_links`,
`invite_link_uses`, `user_hidden`, `user_seen`, `org_blocks`, every existing `workspace_index` relation marked seen;
secrets as hex `TEXT` like the rest of the file (the DDL's `BLOB`). Workspace **schema 12** (migration 11 → 12:
`access_group_members`, `access_blocks`). `OPS_VERSION` 14 and the client migration **unchanged**: groups and blocks add
no row kind and no change kind (GR3); devices see only consequences.

- **Resolution (GR2, GR13):** `PrincipalFacts.blocked` is step 1 (before the description page rule and Admin; schema,
  closure, saved views, capabilities, `feedVisibility` and completeness too). The person-level restriction is step 4:
  the nearest `User(u)` entry None beats groups, the members baseline, `OrgMembers`, type grants and links on the
  subtree, never Admin. `resolveMembership(…, groups, blocked)`: the highest of implicit, stored and group roles; group
  roles count only for organization members in organization workspaces; `MembershipSource.Group` with `viaGroups`; a
  blocked membership has no role and no links. New access commands `SetGroupRole`, `RemoveGroupAccess`, `Block`
  (note never in `access_log`), `Unblock`; `AccessState.groupRoles`, `blocked`. `explainAccess` reasons `ViaGroup`,
  `PersonRestricted`, `Blocked`; `ShareRow.Group(entry, memberCount, members?)` split from people.
- **Server:** `AccountPrincipals` adds the user's **usable** groups (core `groupUsableIn`: the workspace's own, and the
  owning organization's in an organization workspace) with their roles, and the block (organization first, then
  workspace); kept links are never added to a blocked principal; `LocalPrincipals` honours workspace blocks.
  `GroupsChanged` is `Workspaces.principalsChanged`: the directory commits and reloads the roster first, then every
  workspace where the group is usable refreshes its principals (fresh snapshot, nudges, `lost`), rebuilds
  `workspace_index` (group-derived members and guests; a blocked person has no relation) and sends the metadata notice.
  Organization blocks re-evaluate every organization workspace (`organizationChanged`). Leaving or removal from the
  organization leaves its groups in the same step (`group.memberRemoved` reason `orgLeft`). Organization routes, the
  directory, join and organization workspace creation treat an organization-blocked user as an outsider (404); an
  Admin blocked by an Owner becomes a Member (`org.roleChanged` reason `blocked`); promoting or adding a blocked user is
  refused `blocked`.
- **Routes** (`GroupRoutes.kt` table): `GET/POST /api/v1/orgs/{id}/groups`, `GET/POST /api/v1/w/{id}/groups`,
  `GET/PATCH/DELETE /api/v1/groups/{groupId}`, `…/members[/{userId}]`, `…/managers[/{userId}]`, `…/access?workspace=`,
  `…/promote`, `PUT/DELETE /api/v1/w/{id}/members/groups/{groupId}`, `GET /api/v1/w/{id}/members/{userId}`
  (`MemberDetail`), `GET /api/v1/w/{id}/blocks`, `PUT/DELETE …/blocks/{userId}`, `GET …/blocks/{userId}/preview`, and
  the same four under `/api/v1/orgs/{id}/blocks`. Page entries and type grants to groups go through the share dialog's
  `POST …/access/commands` (subject `{"kind":"group"}`), not new `…/access/group:{id}` paths (deviation; one command
  path). The picker takes `?kind=all|people|groups` and answers `groups`; Why takes `subject=group:<id>`.
- **Disclosure (GR7):** a group the caller may not see is 404 like an unknown one; members are null (absent) for guests
  in share rows, never an empty list; the organization's guests (with a role) get no groups in the picker or
  `/w/{id}/groups`; guests can't name groups in commands; `GroupReach` is bounded by the caller's own feed visibility
  (organization Owners and Admins see the organization's workspaces with titles) with one `hidden` boolean; the Blocked
  list and block notes are for Admins; a block never names itself (a blocked caller gets a stranger's bytes).
- **App (GR-M3):** the picker's label "Add people or groups", the All | People | Groups filter chips (alternative A), a
  Groups section ("Engineering · Ontic", "12 members"), group chips with the group avatar (alternative A), Can view by
  default for groups, the info segment and "Nobody gets an invitation" snackbar; Who has access orders groups after
  Everyone in <workspace>, with the group avatar, "Ontic · 12 members · via Projects", a 40 dp expand button
  (`expand_more`, rotating with `fastSpatialSpec`) and 48 dp member rows on the headline edge; a group's level menu
  (No access / Remove, previews through What changes); Why texts for `group`, `personRestricted`, `blocked`.
  "Open <group>" shows only when the host sets `ShareDialogState.onOpenGroup` (no Members & Groups page yet).
  TEMPORARY: `StubShareBackend`'s one stub group "Engineering".
- **Tests:** core `GroupAccessTest` (membership oracle over every combination, random-tree oracle with groups and
  blocks, join never lowers, group = its members' personal entries, block = stranger, unblock restores, usability,
  `GroupPolicy`, `BlockPolicy`, previews, rows, explanations) and the naive oracle's GR13 steps 1 and 4; server
  `GroupLeakTest` (RevocationLeakTest/WorkspaceIsolation/SessionLeak/GroupReachLeak/BlockLeak/BlockPolicy/Promote
  categories of GR3 on a real hosted server, sockets included), `WorkspaceIsolationLeakTest` with every new route,
  `OutgoingPathsTest` helpers, `NoninterferenceTest` hidden group and block steps, `FilteredSyncSimulation` group/block
  class on every third seed; app `ShareGroupsTest`. **Mutation checklist** (GR3): all applicable mutants killed by
  named tests (1–6, 8, 10–18); 7 (hidden set) and 9 (invite-link race) wait for GR-M6 and GR-M5.

**Verified:** JVM `--rerun` core 726, storage 91, server 363, app 599 tests; linuxX64 core 724, server 220; the release
binary; the wasm production distribution and `wasmJsVerifyDistribution`; Android compiles. A browser run on the native
server (headless Chromium) shared a page with an organization group through the picker, a member saw only that page,
and a live workspace block sent `{"access":{…,"status":"lost"}}` on her socket and answered 404 at once; the
organization block hid the organization and the group; unblocking restored both. It found two defects, fixed: the
directory still listed a workspace that blocked the caller, and group members in the organization were tagged Guest.
**Open (app, not groups-specific):** after a workspace-level `lost` the web app shows the sync error over the cached
page instead of the lost-workspace pane (A21), at least while no page subscription is open.

**Deviations:** `accounts.db` 4 (not 3); hex `TEXT` secrets; group page entries and type grants through
`/access/commands`; `MemberDetail` carries `roleReasons` (kinds) instead of a full `AccessExplanation` (the page Why
stays `/pages/{id}/access/explain`); the block preview of the organization scope sums pages lost over its workspaces in
one row; names are unique per scope case-insensitively without NFC normalization (common Kotlin has none).

**Built after GR-M3 (2026-11-17, server and core): GR-M5 invite links, GR-M6 consent, GR-M7 the SSO seam, View as a
group, and the follow-ups of the Members & Groups screens.** Versions: **`accounts.db` 5** (migration 4 → 5:
`org_identity_providers` with `group_mapping_json`, GR9); workspace schema **12**, `OPS_VERSION` 14 and the client
migration unchanged (still no row kind or change kind).

- **Invite links (GR6):** `accounts/InviteLinkDirectory.kt` (rows, sealed tokens under the link-token key with their own
  associated data, the race-safe use), `workspaces/InviteLinks.kt` (payloads, GR7, the use's parts),
  `workspaces/InviteLinkRoutes.kt` (API and `/join`), `accounts/JoinPages.kt`. Routes: `GET/POST
  /api/v1/w/{id}/invite-links` (workspace Admins; Members 403), `GET/POST /api/v1/orgs/{id}/invite-links` (Owners,
  Admins), `GET/PATCH/DELETE /api/v1/invite-links/{id}`, `POST …/reset`, `POST …/restore` (the Undo of Revoke),
  `GET …/address`, `DELETE …/joined/{userId}` (Who joined → Remove: from the organization for an organization link;
  the direct role and the groups the link added for a workspace link; the use isn't given back). A link outside the
  caller's administration is 404 (GR7). Limits: 1–1,000 uses, an expiry in the future and ≤ 30 days (+1 minute of
  slack), ≤ 20 working links per scope (reopening one by raising its limits counts too). The use: the block check
  first (GR13: "no longer works", nothing spent), then one `accounts.db` transaction (`INSERT OR IGNORE … 'reserved'`;
  `UPDATE … WHERE revoked_at IS NULL AND expires_at > ? AND use_count < max_uses`, no row → the reservation is deleted,
  "no longer works"; the organization role never lowered, group rows `source = invite`, `source_id` = the link,
  `user_seen` rows), then the workspace parts only while the creator may still give them (`invite.partDropped`
  otherwise), never lowering a direct role; `applied` / `partDropped`. Startup re-applies `reserved` rows
  (`InviteLinks.reapplyReserved`). `/join/{token}` (GET, POST; `/join/{token}/signup` when the link allows new accounts
  and the server lets admins invite new users; `/join/continue…` after sign-in from `__Host-hiki_pending`, which holds
  `join.<linkId>.<until>.<hmac>`, 10 minutes): unknown or malformed tokens get the generic 404, used-up, expired and
  revoked links 410 "This invite link no longer works"; the join form checks its CSRF token before the link; `/join/`
  paths are redacted in logs; 60 requests a minute per network. Audit: `inviteLink.created`, `.changed`, `.reset`,
  `.revoked`, `.restored`, `.used`, `org.memberAdded` / `org.roleChanged` with `via: inviteLink`, `group.memberAdded`
  with `source: invite`, `invite.partDropped`, `account.signedUp` with `via: inviteLink`.
- **The organization scope** (`admin/AdminOrgGroupPages.kt`, `AdminOrgGroupHandler.kt`): areas **Groups** (organization
  and workspace groups; a group's page with members, managers, where it has access with titles, its invite links;
  New group with managers and members by username; Add people / manager; Rename; Delete with What changes from
  `Groups.deletePreview` (core `previewGroupChange(RemoveGroupAccess)` per workspace); Promote with the outsiders
  warning and a new name on a clash), **Invite links** (list, New invite link whose answer shows the address once, a
  link's page with Copy, the uses meter, Allow more, limits, Who joined with Remove, Reset, Revoke / Restore), and
  **Blocked** (organization and workspace blocks, Unblock); Members rows gain **Block from <organization>…** with What
  changes; Settings gains **Members may create organization groups**.
- **Consent (GR5):** core `feedVisibility(facts, tree, hidden)` subtracts each hidden page and the pages reached only
  under it (a page that names one of the principal's subjects itself, or is under such a page below the hidden one,
  stays); the schema closure and the saved views shown on pages are recomputed for guests; `HiddenFeedTest` checks
  `feed(hidden) ⊆ feed(∅)` (same levels) on 3,000 random trees. Server: `accounts/ConsentDirectory.kt` (the hidden sets
  in memory, versions), `PrincipalDirectory.hiddenPagesOf` feeding the visibility cache, `workspaces/ConsentRoutes.kt`:
  `GET /api/v1/me/hidden`, `PUT/DELETE /api/v1/me/hidden/workspaces/{id}` (409 `ownWorkspace` for one's own personal
  workspace; 404 if not reached), `PUT/DELETE /api/v1/me/hidden/pages/{workspaceId}/{pageId}` (only where the user is a
  guest: 409 `notAGuestPage`; a page change re-evaluates the workspace at once), `POST /api/v1/me/seen/workspaces/{id}`,
  `POST /api/v1/me/seen/pages/{workspaceId}/{pageId}`; PUT and POST take a JSON body (`{}`). Seen rows are written for
  workspaces the user created (personal, organization), joined (Open join) or entered through an invite link.
  `WorkspaceSummary.isNew` (no seen row, not owned), `hidden`, `reachedVia` (only for New ones: usable groups giving a
  role or named by entries or grants there). Socket: `{"me":{"hiddenChanged":<version>}}` to every socket of the user
  (`DeviceGate.socketHiddenChanged`), and no nudges for a hidden workspace (a subscribe leaves it out; hiding drops its
  nudges). Not audited (GR-6). `FilteredSyncSimulation`'s group seeds gain `hide` / `unhide`.
- **SSO seam (GR9):** `accounts/GroupService.kt`: `GroupActor` `User | Sso | Scim`; every API membership write goes
  through it; a linked group refuses `User` writes (`ssoManaged`), provider writes need the group linked to that
  provider and route (`claim` / `scim`); `reconcileClaims` for sign-in claims; `registerProvider` and `link`
  (`group.ssoLinked`) as the setup seam (nothing calls them outside tests until SSO exists). The wire: `SsoRef.providerName`
  (from `org_identity_providers.name`) and `syncLock`.
- **View as a group (G-GR3):** `GET …/access/preview?pageId=&subject=group:<id>`: the group as the only extra subject
  (its entries and grants, and its workspace role with the members' baseline, as View as a role); the gate of View as a
  person (Full on the page); a group not usable here, or a caller who isn't a member (GR7), is 404.
- **Follow-ups for the Members & Groups screens:** `GET /api/v1/w/{id}/members/groups/{groupId}/preview?role=<role|none>`,
  `GET /api/v1/w/{id}/members/{userId}/preview?role=<role|none>`, `GET /api/v1/groups/{id}/preview?workspace=&delete=true`
  (`AccessPreviewResponse`; unchanged people as `AccessUnchangedRow(level = "unchanged", why = "otherRoutes")`),
  `DELETE /api/v1/w/{id}/groups/{groupId}` (`group.removedFromWorkspace`), `DELETE /api/v1/w/{id}/guests/{userId}`
  (`workspace.guestRemoved`; 409 `notAGuest`); wire: `BlockedSummary.scope` (`workspace` | `org`) and `.groups`,
  `GroupDetail.createdBy/createdByName/createdAt`, `ReachEntry.sharedByName`, `GuestSummary.viaGroups`,
  `InviteLinkSummary.lifetime` (`1d` | `7d` | `30d` | `date`, also in the create and update requests).
- **Tests:** `InviteLinkTest` (both levels, limits, blocked users, used up / expired / revoked / reset / unknown, the
  pending join and a new account, concurrent uses through the routes and the counter, the startup re-apply),
  `AdminOrgGroupPagesTest`, `GroupSsoSeamTest`, `GroupLeakTest` (hiding, View as a group, the follow-ups), core
  `HiddenFeedTest`; `OutgoingPathsTest` (the join page's helpers in the workspaces package) and
  `WorkspaceIsolationLeakTest` list every new route. **Mutations:** 9 (`use_count <= max_uses`) killed by
  `InviteLinkTest.concurrentUsesNeverOverrunTheCount` (3 of 6 joined with 2 uses); 16 (use without the block check)
  killed by `InviteLinkTest.blockedUsersAreRefusedBeforeAUseIsSpent` (303 instead of 410); 7 (hidden set added) killed
  by both `HiddenFeedTest` tests; each reverted. `FilteredSyncSimulation` at 200 seeds after GR-M5 and after GR-M6
  (with hide/unhide): green.
- **Fix (2026-11-17, `FilteredSyncSimulation` seed 693 at 5,000 seeds):** a hidden set naming a page of a workspace where
  the user is an **Admin** (in the simulation an organization Admin; in real use a set kept from when they were a guest)
  was subtracted by `feedVisibility`, but an Admin is `complete` and the complete feed reads every scope, so it never
  sends a removal: the device that had created (so held) the page kept it, the user's other devices never got it. Per
  GR5 hidden pages are guests' only (a member's pages are in their tree), so `feedVisibility` now ignores a **member's**
  hidden set; `complete` again means "holds every scope". Tests: `HiddenFeedTest.aMembersHiddenSetIsIgnored` (and the
  property: a member's set changes nothing, a complete principal loses no scope), server `HiddenPageSyncTest` (an
  Admin's own hidden page: both devices hold everything; failed before the fix; a guest's hidden page leaves the device
  that created a subpage there and comes back on Show).
- **Share dialog links (decided 2026-11-17):** `ShareApi.linksOn` also returns **expired** and **switched-off** links
  with their `status`, after the working ones; revoked links stay out; still only for Full holders (`canShare`).
  Tests: `ShareApiTest.expiredAndSwitchedOffLinksAreListedBelowWorkingOnesAndRevokedOnesStayOut`, `LinkLeakTest`
  (the expired kept link is listed for the Admin, not for its former holder (404) or a caller without Full).

**Deviations:** `POST …/invite-links/{id}/restore` added (the Undo of Revoke); revoked and expired links leave the lists
(ui-groups.md §1.5), so `InviteLinksResponse` holds active and used-up ones; the join page's lines lead with the
served pages' `check` / `person_add` glyphs (`group`, `corporate_fare`, `workspaces` aren't in the generated subset);
"Not you?" opens `/account`; a hidden workspace's feed is still served (GR5: hiding never refuses; only nudges stop),
the app doesn't open it; `GET /groups/{id}/preview` answers one workspace at a time.

**Not built** (HANDOFF.md): the app's GR-M6 screens (New pill, banner, Hide with Undo, Browse "Hidden by you", Shared
with me hiding); SSO and SCIM themselves (claims at sign-in, `/scim/v2`, "Stop syncing"); `MemberDetail.roleReasons`
stay kinds.

### Built in M8.6 (2026-11-17): organizations

Code: core `access/Organizations.kt` (`OrgRole`, `OrgAccess`, `WorkspaceOwner`, `resolveMembership`, `membershipFacts`,
`directoryListing`, `OrgPolicy`), `AccessCommand.RemoveUserAccess`, `properties/TypeTemplates.kt` (`buildTemplateBundle`,
`planImportTemplate`), `accounts/OrgWire.kt`; server `accounts/OrgDirectory.kt` (`accounts.db` side, the in-memory
`OrgRoster`), `workspaces/Organizations.kt` (every organization action and check, shared by the API and the panel),
`workspaces/OrganizationRoutes.kt`, `admin/AdminOrgRoutes.kt` and `AdminOrgPages.kt`; app switcher, New workspace, Browse,
Settings → Administration, Members. **Versions:** `accounts.db` **2** (migration 1 → 2: `workspaces.org_access`,
`workspaces.join_role`, `template_shares`, two indexes); workspace schema 11, `OPS_VERSION` 14 and the client migration
unchanged (organizations need no workspace-file or client-database change).

- **Resolution (A13–A15, A30):** who a user is in a workspace comes from one pure function, `resolveMembership(user,
  owner, storedRole, orgRole)`: a personal workspace's owner is its Admin and organization roles play no part there;
  in an organization workspace its Owners and Admins are implicit Admins (`MembershipSource.OrgAdmin`), a stored member
  row counts only while its user is an organization member (removal from the organization ends memberships at once), and
  `OrgMembers(o)` is held only for the owning organization `o`. `AccountPrincipals` builds `PrincipalFacts` with it from
  the roster in memory (no query on the sync threads). Oracle: exhaustive comparison with a naive restatement, 3,000
  random trees through `resolveAccess`/`resolveAll`, isolation properties (`OrganizationAccessTest`).
- **Role changes (A11 `OrgRolesChanged`):** `SyncService.refreshPrincipals()` publishes a fresh access snapshot between
  operations; visibility caches start over, the notifier nudges exactly the devices whose visibility changed, sockets
  re-check their pages (`lost`); `workspace_index` is rebuilt for every workspace of the organization.
- **Directory (A9 `orgAccess`):** `GET /api/v1/workspaces` adds `organizations` (with `canCreateWorkspaces`,
  `administers`, `adminUrl`), `joinable` (Open, not joined) and `listed` (Closed, not in it); Private workspaces appear
  only to their members. `POST /api/v1/w/{id}/join` (Open only; Closed 403 `needsInvitation`; everything else 404),
  `POST /api/v1/w/{id}/leave` (stored members), `PATCH /api/v1/w/{id}/settings` (`orgAccess`, `joinRole`).
  `POST /api/v1/workspaces` takes `organizationId`/`orgAccess` (Owners, Admins; Members if allowed; a Member who
  creates one becomes its Admin).
- **Guests (A8):** tracked, not invited: `org_members` rows with role `guest` follow the guest relations of the
  organization's workspaces after every reconcile. Page and type grants to people outside the organization need
  `allowGuests` (403 `guestsNotAllowed`, checked after the share right so a caller without Full learns nothing).
  ~~Workspace members of an organization workspace must be organization members (403 `notInOrganization`).~~ Since
  2026-11-17 someone outside the organization added to its workspace becomes its guest there (below).
- **Organization API** (`OrganizationRoutes.kt`, table in its KDoc): `/api/v1/orgs` (list; create when "Users may
  create organizations" is on), `/orgs/{id}` (details; rename by Owners; switches by Admins; delete by Owners with a
  password entry in the last 10 minutes, else 403 `reauthRequired`), members (add by exact username, role changes by
  `OrgPolicy.canChangeRole`: Admins never touch Owners, the last Owner stays), guests (remove = one `RemoveUserAccess`
  per workspace), workspaces. Outsiders get 404 before any body is read.
- **Implicit admins are visible and audited (A30):** members lists carry them with `roleSource: orgAdmin` and
  `MembersResponse.organizationName` ("Admins via Ontic"); their role can't be changed there (409 `orgAdminRole`); an
  organization admin's first feed of a workspace where they aren't a stored member writes `org.adminAccess` once.
- **Type grants and template shares (A16, A26):** `GET/PUT /api/v1/w/{id}/types/{typeId}/grants` (Admins; subjects
  `user`, `orgMembers`, `workspaceMembers`); `POST/GET /api/v1/w/{id}/templates`, `DELETE …/templates/{shareId}`
  (Admins; audience `signedIn` or `organization`), `GET /api/v1/templates/{shareId}` → `TemplateBundle` (404 outside the
  audience). A bundle carries only the shared types: a property whose value type or default names an unshared type is
  left out with its subproperties (`omittedProperties`), so no unshared type's id or name travels; formula text is kept
  as written. `planImportTemplate` copies a bundle with new ids, rewrites references between its types and renames
  collisions ("Book 2"); the app has no import screen yet.
- **Invites (A5):** an accepted invite now applies its organization part (never Owner) and workspace part, each only
  while the inviter may still do it; dropped parts are audited `invite.partDropped`.
- **Admin panel:** the server scope's Organizations area (create with a first owner, add an owner (re-auth), delete
  (re-auth), "Users may create organizations"), and **the organization scope in the same frame** (`/admin/o/{id}`:
  Overview, Members, Guests, Workspaces with `orgAccess` menus, New workspace, rename, trash (re-auth) and restore, Share
  links "Later", Settings, Audit log) for the organization's Owners and Admins, server admins or not. The switcher lists
  the server (server admins only) and every organization the user administers. Deviation from ui-admin.md ("app
  screens over the JSON API"): served pages, as the M8.6 brief asked; the app's Settings → Administration rows open them.
- **App:** a switcher group per organization with "Browse <org> workspaces" (Join; Closed ones say "ask an admin"), New
  workspace with an owner choice (you, or organizations where you may create), Settings → Administration rows per
  administered organization (open the organization scope in the browser), Members' "Admin via <org>".
- **Tests:** `OrganizationAccessTest`, `TypeTemplatesTest` (core), `OrganizationLeakTest`, `OrganizationApiTest`, the route
  suites (`WorkspaceIsolationLeakTest` category `Organization`, `SessionLeakTest`, `OutgoingPathsTest`,
  `RouteHardeningTest`), `FilteredSyncSimulation` (odd seeds run an organization workspace with changing organization
  roles and `RemoveUserAccess`), app `OrganizationSwitcherTest` and two `IdentityUiTest` flows.

### Decided and built 2026-11-17: organization follow-ups and a web privacy fix

The user's decisions on M8.6, all built (branch of 2026-11-17, after the M8.6 merge):

1. **Guests see the organization's name.** `GET /api/v1/workspaces` and `GET /api/v1/w/{id}` give an organization
   workspace's guests its `organizationName` (never `organizationId`, `orgAccess`, `organizations`, `joinable` or
   `listed`); the app's footer shows it instead of "Personal" and the switcher writes it as the hint of the workspace
   under "Shared with me". `OrganizationLeakTest.aGuestGetsOnlyTheirPages` allows exactly the name: no id, no member
   names, no other workspace.
2. **Adding someone outside the organization to one of its workspaces makes them its guest** (it was refused
   `notInOrganization`). Core `resolveMembership` counts a stored member row for the organization's **guests** too
   (rule 3; a removed member's leftover row still counts for nothing, as their organization row is gone); the index
   lists such a row as a guest relation, so the organization tracks them as `Guest` (and drops them with their last
   row or grant, as before). "Allow guests" off refuses the guest (403 `guestsNotAllowed`). Server:
   `Organizations.admitToWorkspace`, used by `POST /w/{id}/members`, `POST /w/{id}/members/add`, an accepted invite's
   and an invite link's workspace part. **Superseded 2026-12-01 (one server is one organization, item 14):** the
   "also add to the organization" choices are gone. `AddMemberRequest.addToOrganization`,
   `AddToWorkspaceRequest.addToOrganization` and `MembersResponse.canAddToOrganization` are removed (an old client's
   flag is ignored as an unknown key: the person joins as a guest). Making an outsider a member is the organization's
   own step: People → **Make member** (a guest account, guest-accounts.md §9) or People → **Add people** (anyone else,
   e.g. a member removed from the organization). **Invites:** the panel's invite dialog has no organization checkbox;
   its Account choice says it all: **Member** = a member account, which joins the server's organization as a Member at
   sign-up (`joinServerOrganization`), so its optional workspace ("Also join a workspace", Editor) is joined as a
   member; **Guest** = a guest account (guest-accounts.md §2). New member invites carry no organization part; old
   invites in `one_time_links` (JSON payloads, `orgMember` was only a form field) need no migration: a member invite
   joins the organization at sign-up either way. **Audit:** `workspace.memberAdded` (`role`, `as` = `member` |
   `guest`, `via` = `api` | `invite` | `inviteLink` | `add`). A guest with a role gets the workspace's pages by that
   role, but **no member list** (`GET …/members` 404) and only exact-username matches in `GET …/people`. App: Members'
   Add people notes that people outside the organization join as guests and that Owners and Admins make them members
   on the organization's People page; such members are tagged "Guest".
3. **Page-access changes go to the organization's audit log** (organization workspaces): `page.accessGranted`,
   `page.accessChanged`, `page.accessRestricted` (an explicit None), `page.accessRevoked` (the entry removed), with the
   actor, the page id (target), `subject` (`user:<id>`, `link:<id>`, `workspaceMembers`, `orgMembers`, `group:<id>`),
   `from` and `to` (`inherited` for no entry). No title, no content (`Workspaces.applyAccessCommand`, the hook every
   API change of an entry goes through). Tested in `OrganizationApiTest`; the organization's audit page stays
   content-free.
4. **New workspace lets the creator pick Open, Closed or Private** for an organization workspace (Closed preselected;
   TEMPORARY-for-review radio rows "Who sees it" under the owner, shown only while an organization is the owner). The
   admin panel's organization scope had it already.
5. **Privacy: signing out of the web app no longer leaves that account's names for the next person.** On Sign out,
   and when another account signed in on this browser (G-W1, at the next page load or in an open tab), the web
   account is **parked**: its username, display name, workspace names, organizations and directory leave browser
   storage (`RegisteredAccountSlot.parkedUserId`, `parkedWorkspaces`: the user's opaque id and each workspace's id and
   database name, nothing that names them), its workspace closes in that tab, and parked accounts are never listed
   (one stands for the home server, nameless, only while no other account is there, for the sign-in card). **Its local
   databases are kept** (desktop's rule: keep the local copy, removing it is the explicit choice) and found again when
   that user signs in on this browser; "Also remove this account's pages from this device" deletes them. Desktop and
   Android are unchanged (a signed-out account stays listed: several accounts are theirs by design). The sign-in
   card's "Sign in" no longer carries a `login_hint` for a parked account (no username is kept). Tested in
   `WebAccountsTest` (sign in as Jan, sign out, Maria signs in: no trace of Jan in the UI flows or in the stored
   registry; Jan back: his own slot and databases).

Not changed: per-account editor preferences are stored under `account/<serverKey>:<username>/…` (TEMPORARY until
`/me/preferences`), so a username can remain in a localStorage **key** (not shown); search's recent page ids and the
sidebar's expanded and pinned page ids are per browser, ids only.

**Not built in M8.6:** share links in the organization scope (M8.5), moving a personal workspace into an organization
(A9 transfer, shown "Later"), invite links from the organization scope, purging trashed workspaces, organization images,
required 2FA (stored, "Later"), the template import screen and the type share dialog in the app.

### Decided and built 2026-11-21: property access per share

**Decided by the user 2026-11-21** (mockup `mockups/property-access.html`); the rules are in A16 "Property access per
share", the model in A13. Built (backend; the share dialog's panel is the app's):

- **Core:** `PropertyAccess { Hidden, Read, Edit }` (wire `hidden`, `read`, `edit`); `AccessState.propertyAccess` and
  `AccessTree.propertyAccessOf(page, subject)`; `SetEntry(page, subject, level, propertyAccess = null)` (null stores
  none: the subject's default; caps, agents and the Agents row never store one); `EffectiveEntry.propertyAccess`;
  `resolvePropertyAccessAll` / `resolvePropertyAccess`, `defaultPropertyAccess`, `propertyAccessAt`;
  `AccessPolicy.propertyAccess / canViewPropertyValues / canEditPropertyValues / canEditPageTypes / hasWorkspaceAccess`;
  `Need.PageValues`, `Need.PageShape`; `Scope.PageValues`, `FeedScopeKind.PageValues` (`pageValues`). The device's
  replica learns its property access from the `pageValues` level lines (`ReplicaAccessState.pageValuesLevel`; none:
  Hidden for a guest). **OPS_VERSION 16** (a client of 15 is told to update: it can't parse the new scope kind).
- **Server schema 15** (additive): `access_entries.property_access` (NULL for every existing entry, so they get the
  defaults), and existing value and preview rows of ordinary pages rescoped to `pageValues` in `row_versions` (each
  replica receives them once more under the new scope). The complete fast path lists a `pageValues` scope per page.
  Fixture `schema-fixtures/server15-accounts8`.
- **Wire (share dialog, `ShareWire.kt`):** `ShareSubjectRow.propertyAccess` (the stored value or the default),
  `.inheritedPropertyAccess` (with `changedHere`), `.outsideWorkspace` (show the property panel: a guest, an
  organization member outside the workspace, Everyone in <organization>, a group without a role), `.fromOrganization`
  (the "From <organization>" tag); `ShareYouRow.propertyAccess`; `LinkSummary.propertyAccess` (on its own page) and
  `.propertyAccessHere` (on a subpage), `.propertyAccessExplicit` (stored, not the audience default; missing = false); `CreateLinkRequest.propertyAccess`
  (sent only when the user touched it), `UpdateLinkRequest.propertyAccess`;
  `AccessCommandBody.propertyAccess` (`setEntry`); `SetPageAccessRequest.propertyAccess`. A missing value keeps an
  existing own entry's stored value (a level change doesn't reset it) and gives a new entry its default; a link's
  level change keeps its property access and the other way round. Unknown names answer 400 `invalidPropertyAccess`.
- **MCP:** an agent is capped at its owner's property access: `read_page` lists types and tags with "properties:
  hidden", `set_properties` is refused without Edit, and every value write it pushes is checked like any other.
- **Tests:** core `PropertyAccessTest` (the table Hidden/Read/Edit × level × subject kind, inheritance, union, agents,
  feed scopes, state, what-if overlay, an oracle over 200 random trees); `FootprintTest`, `FootprintFuzzTest` (the
  oracle's row rule includes property access), `ScopeTest`, `RowFeedTest`; server `PropertyAccessSyncTest` (a Hidden
  guest's device holds memberships and tags, no values or previews; Read backfills, Hidden purges; refused value write
  at Read, refused `page.removeType` / `page.moveType` and new own property at Edit) and `McpPropertyAccessTest`.

### Built in M8.5 (2026-11-17): share links, link sessions, the share dialog's API

Code: server `accounts/ShareLinks.kt` (`accounts.db` side: conditions, sealed tokens, the per-link unlock delay, kept
links, anonymous link sessions, the in-memory `LinkRoster`), `links/LinkService.kt` (the workspace side: create, settings,
reset, revoke, restore, address; reacting to every change; the expiry scheduler; `AnonymousPushLimiter`),
`links/LinkGateRoutes.kt` (the gate, link sessions, kept links), `workspaces/ShareApi.kt` and `ShareRoutes.kt` (the share
dialog's JSON API), `Principal.LinkHolder` + `LinkHolderRoutes`, admin `Share links` areas; core `accounts/ShareWire.kt`
(every wire type), `syntheticMemberFacts`; storage `AccountHttpApi.getJson/sendJson` (refusal reasons); app
`sharing/ShareBackend.kt` (the seam), `HttpShareBackend.kt`, `HikiAccountBackend.shareBackend/linkSessionBackend`.
**Versions:** `accounts.db` **3** (migration 2 → 3: `links.token_sealed`, `links.last_used_at`, index `kept_links_link`);
workspace schema 11, `OPS_VERSION` 14 and the client migration **unchanged** (a link's level is an access entry, which
exists since M8.3; an anonymous author is the principal key `l:<linkId>` in `operations.author_id`, so
`operations.author_link_id` wasn't needed).

- **Links (A24):** the conditions in `accounts.db`, the level only in the workspace (`Link(id) → View | Edit` on the target
  page, or a type grant's pages facet for `typePages`; a `typeTemplate` link has no level). A11's write order: `pending`
  row, the entry through the writer, `active`; pending rows are deleted at startup. Checks: Full on the page (Admin for
  type targets); Anyone only where the server (`links.allowPublic`, the admin panel's Access rules) and the organization
  allow it and never for a guest; Members of the organization only in organization workspaces; at most 10 live links per
  target; passwords 8–200 characters (Argon2id, A1's hasher and semaphore); expiry in the future and within the server's
  longest lifetime (`links.maxLifetimeDays`). **Default audience** (decided): Members of the organization, Signed-in users
  in personal workspaces. Reset gives a new token for the same id; revoke and restore (Undo) keep the id.
- **Tokens (G-SH1 closed):** 32 random bytes; stored as SHA-256 (lookup) and **sealed** (XChaCha20-Poly1305 under
  `hiki/link-tokens/v1` derived from the server key, bound to the link id), so `GET …/links/{id}/address` gives Full holders
  the address any time. The token appears only in the `/s/<token>` path and the unlock form's action on it, and in the
  creator's own answers (create, reset, address): never in a list, the dialog, a redirect, a cookie, an audit event or a
  log line (`LinkLeakTest`).
- **Resolution (A13, A14):** `AccountPrincipals` (with `workspaceId` and the roster) gives `l:<id>` the subject `Link(id)`
  only while that **Anyone** link of this workspace works (status, expiry, the audience still allowed); otherwise the
  principal is inactive. A signed-in user also holds `Link(id)` for each kept link here that works and whose audience they
  meet (Admins: the organization's Owners and Admins, or the server's admins for a personal workspace). Every change of a
  link (create, settings, reset, revoke, restore, keep, forget, a server or organization switch, expiry at its time)
  re-evaluates the workspace (`refreshPrincipals`: feeds, open pages and sockets re-check), rebuilds `workspace_index`
  (kept links make guests) and closes the ended anonymous sessions' sockets (through `SessionService.evict`).
- **The gate (A25, ui-share.md §3):** `GET /s/{token}`: unknown, revoked, expired, switched off, target missing or in the
  trash, template links, an audience not met → **the** generic 404 page (identical bytes but the form token); Anyone
  without a password → a new anonymous session (`hiki_link` / `__Host-hiki_link`, HttpOnly, `SameSite=Lax`) and **303 to
  `/s/l/<linkId>`** (deviation: a redirect instead of the app's `history.replaceState`, so the token is never in the
  app's address or history at all); a password → the gate page (`AuthPages`, "Enter the password", the field, the note,
  Open); other audiences signed out → the sealed `hiki_pending` cookie (10 minutes, HMAC under `hiki/pending-links/v1`)
  and `/login?next=/s/continue` (the sign-in lede "Sign in to open the page shared with you."), then `/s/continue`; signed
  in → the link is **kept** (no new session) and 303 to `/s/l/<linkId>`. `POST /s/{token}/unlock`: the form token, then
  per network 10/min and 100/h, then the per-link delay (A4's schedule from the 5th failure), then exactly one Argon2id
  (a dummy one for an unknown or unusable token: the same cost); "Wrong password" in the field; "Too many attempts. Try
  again after 14:32" with the countdown. `/s/…` is limited to 60 requests a minute per network. Every response carries
  `X-Robots-Tag: noindex, nofollow`. A new password, a narrower audience or an earlier expiry ends the link's anonymous
  sessions; a new password also drops its kept links.
- **Link sessions:** `sessions` rows of kind `Link` (idle 24 h, at most 7 days), valid only while the link works and (with
  a password) its unlock exists. An anonymous session reaches **only** `GET /api/v1/w/{id}`, `/icon`, `/feed`,
  `POST /operations`, the socket and `/api/v1/link-session` (`LinkHolderRoutes`; anything else 401). `Hiki-Expect-User:
  l:<linkId>` pins a tab to its link. Pushes: 120 operations a minute per session, 1,000 per link (429 `rateLimited`).
  `GET /api/v1/link-session[?linkId=]` → `LinkSessionResponse` (anonymous, or a signed-in holder of a kept link);
  `PATCH /api/v1/link-session {displayName}` (1–40 characters, the session only; **G-SH4 closed**). `GET /s/l/{linkId}`
  serves the web app's shell to its holder only. Kept links: `GET /api/v1/shared-with-me`, `DELETE /api/v1/links/{id}/keep`.
- **The share dialog's API** (`ShareRoutes`, table in its KDoc; core types `ShareWire.kt`): the page dialog
  (`ShareDialogResponse`: you, admins, the members cap with "changed here" and the inherited cap, people members-first
  with sources and "changed here", type shares, links with their level here and "Excluded from this page", link rules,
  the schema note's types, guests allowed, the visible subtree size; links and rules only for Full); **Why** with who set
  an entry and when (`access_entries.set_by/set_at`, already written since M8.3; **G-SH2 closed**) and a guest's reach
  bounded by the caller's pages (others' reasons only for member callers); **What changes** over a batch
  (`previewCommand` generalised: you, every affected principal of the subject, who keeps access and why, lock-out flags);
  **commands as one** (`SyncService.applyAccessCommands`: authorized progressively in one writer transaction, all or
  nothing, one snapshot; **G-SH3 closed**); **View as** (`…/access/preview?pageId=&subject=user:|link:|role:viewer|editor`,
  Full on the page, within the caller's visibility, schema types intersected with the caller's; `role:` is core
  `syntheticMemberFacts`, never more than a real member, property-tested; **G-SH6 closed**); the **type share dialog**
  (`TypeShareDialogResponse`: grants with "can change the type", type links, template links, counts, dependencies;
  **G-SH7 closed**); **template links** with `TemplateOptions` (**G-SH5 closed**; the bundle endpoint for template links
  and the import screen are not built, see below). Groups: `SubjectRef.kind = group` is reserved and refused (400) until
  groups exist; the picker answer has room for a `groups` list.
- **People picker** (A26 (49), extended): workspace members by name or username prefix (with their role), organization
  members and existing guests by prefix, anyone else by exact username, "Everyone in <organization>" (`EveryoneSummary`),
  and `guestsAllowed`. Members only.
- **Admin panel:** Share links (server scope: page id and workspace, audience, level, password, expiry, creator, last use;
  Revoke with Undo; Revoke all public with re-authentication), the organization scope's Share links (with page titles,
  A30) and its public-link count, and the Access rules "Allow public links" (re-authentication, Undo) and "Longest link
  lifetime" (7, 30, 90 days, a year, no limit). An organization's "Allow public links" re-judges its links at once.
- **Audit:** `link.created`, `link.changed` (field names only), `link.reset`, `link.revoked`, `link.restored`,
  `settings.changed` for the link rules.
- **Tests:** `LinkLeakTest` (anonymous view link: exactly its pages, every other route refused, revoked while its socket is
  open; password edit link: the gate shows nothing, uniform cost, per-link delay, per-network limit, edits only on its
  pages, a new password ends sessions; signed-in link: pending sign-in, kept, expired at its time, revoked; View as bounds;
  tokens never in lists, audit, redirects, cookies or in clear; push limits), `ShareApiTest` (dialog contents, Why with who
  and when, What changes and Keep my access as one, an all-or-nothing batch, the picker, the type dialog and template
  links, the anonymous name, the admin panel's links and rules), core `AccessQueriesTest` (G-SH6 property), the route
  suites (`WorkspaceIsolationLeakTest` category `Link`, `SessionLeakTest`, `OutgoingPathsTest` with the `links` package,
  `RouteHardeningTest`), `FilteredSyncSimulation` (link holders through hosted mode's directory, links revoked, expired,
  switched off and restored between steps, a kept signed-in link).

**Built 2026-11-24 (template links):** the gate admits template links (signed-in holders only, never kept: a kept link
would make its holder a guest of the source workspace); `GET /api/v1/templates/{id}` serves held template links too;
`GET /api/v1/templates/targets`, `GET …/templates/{linkId}/preview`, `POST …/templates/{linkId}/import` and the share
dialog's `POST /api/v1/w/{id}/types/{typeId}/template/import`; the server plans with `planImportTemplate` and
pushes the copy as the user's own operations through the target's writer (`TemplateImports`, `TemplateLinkTest`).

**Template follow-ups (the user, 2026-11-24):** (1) bundles carry the shared type's **saved views that are
self-contained** (`TemplateBundle.savedViews`: query and Custom… footers check against the template's types alone;
`omittedSavedViews` counts the rest, "2 views use other types"); the import creates them with type and property ids
rewritten, renamed types rewritten in their formulas and columns of left-out properties dropped, and skips them in a
target without the saved-views right (`TemplateImportResponse.savedViews`, `savedViewsLeftOut`). The dialog gets
`TypeShareDialogResponse.templateSavedViews` (name, the Types it uses it needs, `usesOtherTypes`). (2) The **description
page** is copied (`TemplateBundle.description`: block texts, database blocks left out) onto the new type's description
page. Both follow `TemplateOptions.description` / `savedViews` (a link: its creator's choice; the dialog: its switches).
(3) The dialog's import is open to **anyone who can see the type** (was Admins), into any of their workspaces where
they may create types; the bundle is then limited to what they may see (dependencies of their schema closure, saved
views they can view). Creating template **links** still needs Admin. New fields have defaults: no format or OPS bump.

**Not built in M8.5:** ~~the bundle endpoint of template *links* and the import screen~~ (built 2026-11-24, above);
the `og:title` preview of Anyone links (the switch is stored, A25 (48)); the workspace-level `linkAudiences` setting;
search-engine indexing (stays "Later": every link response sends `noindex`); history labels for anonymous authors (G6).

## 2. Organizations and workspaces

### A8. Organizations and organization roles

> **Superseded in part (the user, 2026-11-19, "Decided" 14–16):** one server is one organization. Several
> organizations per server, "Users may create organizations" and the separate organization scope go away; the single
> `Organization` row stays as the anchor of members, groups and settings.

```kotlin
data class Organization(
    val id: OrgId,                  // UUIDv7
    val name: String,               // ≤ 100 chars
    val createdAt: Instant,
    val deletedAt: Instant?,        // soft delete: its workspaces go with it (30 days)
    val settings: OrgSettings,
)
data class OrgSettings(
    val allowGuests: Boolean = true,              // page grants to non-members of the organization
    val allowPublicLinks: Boolean = true,         // links with audience Anyone (A24)
    val membersMayCreateWorkspaces: Boolean = true,
    val require2fa: Boolean = false,              // later (A2); stored now, not enforced in M8
)
data class OrgMember(val orgId: OrgId, val userId: UserId, val role: OrgRole, val addedBy: UserId?, val addedAt: Instant)
enum class OrgRole { Owner, Admin, Member, Guest }
```

| Org role | Can |
|---|---|
| **Owner** (at least one) | everything an Admin can; add and remove owners and admins; delete or rename the organization |
| **Admin** | manage members and guests, create and delete the organization's workspaces, change organization settings, see every link of the organization (A32); **implicit Admin of every organization workspace** (A9, A30) |
| **Member** | see Open and Closed organization workspaces in the directory, join Open ones (A9); create workspaces if `membersMayCreateWorkspaces` |
| **Guest** | nothing at organization level; access through page or type grants (A13) and, since 2026-11-17, the workspaces an admin added them to (with that role there); sees the organization's name only |


- **Guests are tracked, not invited as such** (**proposed** (15)): the `Guest` row is created when a user who isn't a
  member gets a grant on a page of an organization workspace (refused if `allowGuests` is off), and removed with the
  last such grant. So admins see every outsider with access in one list and can remove one with all their grants in
  one action (A32). A personal workspace has no organization; its outside collaborators are simply users with grants.
- **Who creates organizations** (**proposed** (16)): server admins, and users if the server setting "Users may create
  organizations" is on (default off). The creator becomes Owner.
- **The last owner** can't leave, be demoted or be removed; ownership is shared by adding another owner first.
- **Enterprise later**, all attached to `Organization` without changing the model: **groups** (`groups`,
  `group_members`, and a `Group` subject in ACLs, A13), **SSO and SCIM** (`org_identity_providers`, A7; SCIM creates
  users and memberships through the same services), **required 2FA** (`require2fa`), **audit** for org admins (A34,
  export later), domain-claimed sign-up.

### A9. Workspaces: owner, members, roles, capabilities

```kotlin
data class Workspace(
    val id: WorkspaceId,            // the existing meta.workspace_id for migrated data (A12)
    val name: String,               // ≤ 100 chars
    val owner: WorkspaceOwner,      // User(userId) = personal workspace | Org(orgId) = organization workspace
    val createdAt: Instant,
    val deletedAt: Instant?,        // soft delete, 30 days, then the file is removed
    val settings: WorkspaceSettings,
)
data class WorkspaceSettings(
    val orgAccess: OrgAccess = OrgAccess.Closed,  // organization workspaces only: Open | Closed | Private
    val joinRole: WorkspaceRole = WorkspaceRole.Editor, // the role of members joining an Open workspace
    val editorsMayShare: Boolean = true,          // editors' baseline is Full (may change page access) instead of Edit
    val editorsMayEditSchema: Boolean = true,     // editors may change types and properties (A16)
    val linkAudiences: Set<LinkAudience> = all,   // which link audiences may be created here (A24), within the org's settings
)
data class WorkspaceMember(val workspaceId: WorkspaceId, val userId: UserId, val role: WorkspaceRole, val addedBy: UserId?)
enum class WorkspaceRole { Admin, Editor, Commenter /* reserved, A13 */, Viewer }
```

- **Personal workspaces** are owned by a user, who is their implicit, irremovable Admin. They are for personal notes,
  but may have members and guests like any workspace (a family workspace, a shared project between friends); that is
  the same mechanism, not a special case (**proposed** (17)). **Every user gets one** on account creation; more with
  "New workspace" (quota, A35).
- **Organization workspaces** are owned by an organization and have no owner person. Every organization Owner and
  Admin is an implicit Admin; ordinary members join by role. `orgAccess` (**proposed** (18)), as Notion's teamspace
  types: **Open** (listed to all organization members, who may join themselves with `joinRole`), **Closed** (listed,
  join by invitation or by an admin), **Private** (listed only to its members). Default **Closed**: an organization
  workspace is never readable by every member unless an admin opens it.
- **Transfer:** a personal workspace can be moved to an organization where its owner is Owner or Admin (one action,
  re-authentication; the former owner stays as Admin member). Organization workspaces can move between organizations
  only by a server admin. No other ownership changes.

**Capabilities** (**proposed** (19)). The workspace role sets the **baseline level** on every page (A13); page grants
extend it, explicit entries can restrict it, except for Admins:

| Capability | Admin | Editor | Commenter (later) | Viewer | Guest (grants only) | Server admin, not a member |
|---|---|---|---|---|---|---|
| Baseline level on pages | **Full, can't be restricted** | Full if `editorsMayShare`, else Edit | Comment | View | None | — |
| Read and edit pages | per level (A13) | per level | per level | per level | per grant | **no** |
| Property values (A16 "Property access per share") | per level | per level | per level | per level | per entry: Hidden, Read or Edit | — |
| Add, remove, reorder a page's types; new own properties | with Edit | with Edit | — | — | **never** (A16) | — |
| Create top-level pages | ✓ | ✓ | — | — | — | — |
| See the whole schema (types, properties, saved views) | ✓ | ✓ | ✓ | ✓ | only what their pages use (A16) | — |
| Edit types and properties | ✓ | if `editorsMayEditSchema` | — | — | only with a type grant (A16) | — |
| Create and edit saved views | ✓ | ✓ | — | — | — | — |
| Change a page's access (share) | Full on the page | Full on the page | — | — | Full on the page (if granted) | — |
| Create links (A24) | ✓ (audiences allowed by settings) | with Full on the page | — | — | with Full on the page, never `Anyone` | — |
| Members, roles, workspace settings, rename | ✓ | — | — | — | — | — |
| Delete, transfer the workspace | owner user, or org Owner/Admin (re-auth) | — | — | — | — | ✓ (re-auth, A31) |
| Export the whole workspace | ✓ | — | — | — | — | metadata only |
| Leave | ✓ (not the owner user) | ✓ | ✓ | ✓ | remove own grants | — |

### A10. Mapping to Notion

| Notion | Hiki | Where we deliberately differ |
|---|---|---|
| Workspace (the company unit with members, guests, billing, settings) | **Organization** | Organizations are optional: a user can use Hiki with personal workspaces only. One server hosts many organizations. |
| Teamspace (default / open / closed / private) | **Organization workspace** (`orgAccess` Open / Closed / Private) | Each workspace is its own sync, storage, backup and **schema** unit: types are per workspace (properties.md), as Notion databases live in one teamspace. |
| Private section of a member | **Personal workspace** | Owned by the user, not by the organization: organization admins can't read it, and it survives leaving the organization. It can have members and guests (A9). |
| Workspace owner / membership admin / member / guest | Org **Owner / Admin / Member / Guest** | Guests are tracked automatically from their grants (A8). |
| Teamspace owner / member | Workspace **Admin / Editor / Viewer** (Commenter later) | Notion gives teamspace members one default permission; we have a role per member. |
| Page access: Full access / Can edit / Can comment / Can view, inherited by subpages, overridable per subpage | **Full / Edit / Comment / View**, nearest explicit entry per subject wins (A13) | Workspace Admins can't be restricted (Notion lets teamspace owners lose access to a restricted page only in some plans; we chose administrability, A13). |
| Database rows inherit the database's access; "Can edit content" | Items are pages anywhere in the tree with their own access; an optional **type grant** gives access to every page of a type (A13, A16) | Databases are queries over types, not containers (databases.md), so there is no "content of a database" to inherit from. |
| Share to web / public link, with expiry, password (paid), search indexing | **Links** with audience Anyone / SignedIn / Members / Admins, level View or Edit, password, expiry, indexing off by default (A24) | A link opens the real app, also for editing; audiences beyond "anyone". |
| "Everyone at <workspace>" access on a page | Subject `OrgMembers` (A13) | — |
| Groups, SAML SSO, SCIM, audit log, enforced 2FA | Later, attached to `Organization` (A8) | Planned for, not built. |
| Workspace owners can't see members' private pages | Org admins can't see personal workspaces | Same. |
| Workspace owners manage all teamspaces | Org Owners/Admins are implicit Admins of every organization workspace (A30) | Same idea; it is shown in member lists ("via organization"). |

### A11. Storage layout

```
<data dir>/
  accounts.db                  identities, sessions, organizations, the workspace registry, links (conditions and
                               token hashes), one-time links, notifications, settings, audit (§11)
  server-secret.key            A2, A18 (0600)
  server-token                 local mode only (A36)
  workspaces/<workspaceId>.db  the M3–M7 content schema, unchanged, plus this workspace's access state:
                               access_members, access_entries, type_grants, row_versions, replicas,
                               replica_scopes, bulk_marks (§11)
  backups/<timestamp>/         A33
```

One SQLite file per workspace and `accounts.db` are decided. Reasons it stays the right layout with filtered sync:
a workspace's `SyncService` only holds its own file, so cross-workspace reads can't happen by mistake; backup,
restore, export, quota and delete are file operations; the M3 code (writer, compaction, conflict copies, `core.sql`)
is per workspace already.

**The workspace file is the authority for its own access state** (**proposed** (20)). Members and roles, ACL entries,
type grants and the ACL entries of links live in the workspace file and are changed **only by its writer**, in the
same total order as operations. So "was this operation allowed?" has one answer: the access state at the operation's
place in the order. A grant that races an edit is either before it or after it, never both. `accounts.db` holds what
spans workspaces: identities, sessions, organizations and org roles, the registry (name, owner, deleted), link
conditions and token hashes (a token is looked up before its workspace is known), and `workspace_index(user_id,
workspace_id, role)`, a cache for "my workspaces" that startup rebuilds from the workspace files when it disagrees.

- **Cross-file writes** go authority first: add a member = the writer commits `access_members`, then
  `workspace_index` is updated; a crash in between is repaired by the startup check. Create a link = `links` row
  `pending` in `accounts.db`, then the writer adds the ACL entry, then the row becomes `active`. Revoke a link =
  `revoked` in `accounts.db` first (lookups refuse at once, link sessions are revoked, A25), then the writer removes
  the entry.
- **Organization roles** live in `accounts.db` (they span workspaces). A change sends an `OrgRolesChanged(orgId)`
  event into the writer queue of each open workspace of that organization, which re-evaluates access in order (A21);
  closed workspaces read the current roles when they open.
- **`WorkspaceRegistry`** owns the open services: `suspend fun open(workspaceId): WorkspaceService` (the
  `SyncService`, the access state, the live replicas), reference counted by requests and sockets, opened lazily,
  closed after 10 minutes idle, capped (A37).

### A12. Migration and the first admin

Today's data directory holds `hiki-server.db` (with `meta.workspace_id`) and `server-token`. On the first start of an
M8 server:

1. **Create `accounts.db`** and `server-secret.key`.
2. **Move the workspace:** checkpoint, then rename `hiki-server.db` (with `-wal`/`-shm`) to
   `workspaces/<workspace_id>.db`, keeping the **same id**. Run the workspace migration (server schema 10): the access
   tables, `row_versions` filled with every existing row at the current `latestSequence` (A18), `devices.session_id`.
   Existing `textVersion` and value `version` numbers stay: from now on they count up per row from where they are
   (A18), so they stay monotonic and offline clients' pending edits still detect conflicts.
3. **Hosted mode** (`HIKI_PUBLIC_ORIGIN` set): the server prints a **setup link** once (`https://<host>/setup/<token>`,
   valid until used, also from `hiki-server admin setup-link`). The page creates the first server admin (username,
   password, optional 2FA enrolment). **The migrated workspace becomes that admin's personal workspace**
   (**proposed** (21)); moving it into an organization later is one action (A9). Until then every API answers 503
   `setupRequired`, and once the admin exists **`server-token` stops being accepted** and is renamed
   `server-token.old` (**proposed** (22)).
4. **Local mode** (no public origin) keeps the token as its only credential (A36).
5. **Old operations** keep `authorId = null` ("before accounts"). Device rows stay.
6. **Clients** with the old token get 401 → "Sync stopped: sign in". After signing in, the same local database
   continues (same workspace id): its first pull has an empty cursor, so it receives a full row diff, applied like a
   snapshot with the outbox re-applied on top (A18). Old builds (OPS 13) get `upgradeRequired` (operations.md §1.4).

Test: an M7 fixture data directory (schema 9, operations, token) upgrades, keeps every row, and a client with an
outbox resumes after signing in, with its pending text edits still raising conflict copies where they should.

## 3. The permission model

### A13. Subjects, levels, grants, inheritance

```kotlin
// core io.hiki.core.access (pure, common code)
enum class AccessLevel { None, View, Comment, Edit, Full }   // ordered; Comment reserved until comments exist (G12)

sealed interface Subject {
    data class User(val userId: UserId) : Subject
    data class Link(val linkId: LinkId) : Subject             // A24
    data class OrgMembers(val orgId: OrgId) : Subject         // "everyone in <organization>" (role Member or above)
    data object WorkspaceMembers : Subject                    // the members' baseline, see below
    data class Group(val groupId: GroupId) : Subject          // later (A8); in the model now so ACLs need no migration
}

data class AccessEntry(val pageId: PageId, val subject: Subject, val level: AccessLevel,  // one per (page, subject)
                       val propertyAccess: PropertyAccess? = null)                     // A16; null: the subject's default
enum class PropertyAccess { Hidden, Read, Edit }                                          // decided 2026-11-21
data class TypeGrant(val typeId: TypeId, val subject: Subject, val schema: SchemaLevel, val pages: AccessLevel)
enum class SchemaLevel { None, View, Edit }
```

- **Entries live on pages** (`access_entries` in the workspace file, A11). An entry is explicit: `level = None` is an
  explicit restriction for that subject, and removing an entry means "inherit". An entry of a person, link,
  organization or group also carries a **property access** (A16 "Property access per share", **decided by the user
  2026-11-21**), inherited with it: a "changed here" entry carries both its level and its property access, and Restore
  (`SetEntry(…, null)`) removes both.
- **Inheritance: the nearest explicit entry per subject wins** (**proposed** (23)). For each subject, walk from the
  page up its parent chain; the first page with an entry for that subject gives the subject's level for this page; with
  none, the subject contributes nothing. Like Notion: a grant on a page covers its subpages, a subpage can override it
  (up or down) for that subject, and a page moved elsewhere takes the access of its new place (its own explicit
  entries move with it).
- **A principal gets the highest level over its subjects** (union; no subject's restriction removes what another
  subject grants). A restriction is always "for this subject": restricting `WorkspaceMembers` on a private subpage
  doesn't remove a colleague's explicit `User` grant. So "who can see this page" is the union of the dialog's rows,
  which is what the share dialog shows (A26).
- **`WorkspaceMembers` is a cap, not a grant** (**proposed** (24)): members get their role's baseline (A9), and an
  entry `WorkspaceMembers → L` caps that baseline at `L` for the subtree. To give a Viewer edit rights on a subtree,
  grant the user. **Workspace Admins are never capped** (**proposed** (25)): an organization's or owner's
  administrators must be able to administer every page; privacy from them is what personal workspaces are for (A30).
- **Type grants** (**proposed** (26)): a **schema** facet (View or Edit the type's definition, A16) and a **pages**
  facet (a level on every page with a live top-level membership of the type; not inherited by those pages' subpages,
  which follow the tree). Use cases: "my colleague maintains the Book type" (schema Edit), "the reading club sees every
  Book" (pages View, which replaces the old "type view" share), "the team edits every Task" (pages Edit). Only
  workspace Admins set type grants, because a pages facet reaches pages anywhere in the tree.
- **Links are subjects** (A24): a link's entry on its root page is inherited by the subpages like any grant, and a
  subpage can exclude it with `Link(id) → None`. Links can't carry `Full` (a link holder can't change access); a link
  whose conditions fail (revoked, expired, audience not met, public links switched off) contributes nothing at resolve
  time, so switching a setting takes effect at once without rewriting entries.
- **Who may change access:** `Full` on the page changes its entries (including lowering other Full holders, as in
  Notion; lowering oneself asks first). Type grants, members and roles: workspace Admins. Organization roles:
  organization Owners and Admins (A8).
- **Access commands, not operations.** `SetEntry(page, subject, level?, propertyAccess?)`, `SetTypeGrant`, `SetMember`,
  `RemoveMember`, `OrgRolesChanged`, `LinkChanged` arrive through the JSON API (A26, A32), are authorized by
  `resolveAccess`, and are queued into the workspace's writer, which applies them between operations and records
  `access_log(after_sequence, command, actor)`. They never go through an outbox, are never offline and are never
  rebased: an access change that took effect can't be undone by a device that was offline.
- **Trash** doesn't change access: a trashed page keeps its entries, and the trash list shows what the principal can
  see. A purged page's entries are deleted with it.

### A14. `resolveAccess`: one pure function

```kotlin
// core io.hiki.core.access
interface AccessTree {                                   // the server's in-memory access state (A37), or a test fixture
    fun exists(pageId: PageId): Boolean                  // false once purged
    fun parent(pageId: PageId): PageId?                  // the real parent, trashed or not
    fun entries(pageId: PageId): Map<Subject, AccessLevel>
    fun liveTypesOf(pageId: PageId): Set<TypeId>         // live top-level memberships
    fun typeGrants(typeId: TypeId): Map<Subject, TypeGrant>
    fun descriptionOf(pageId: PageId): TypeId?           // type description pages (properties.md T1)
}

data class PrincipalFacts(
    val subjects: Set<Subject>,              // User(u); OrgMembers(o) if an org member; WorkspaceMembers if a member; Link(l) per active link
    val workspaceRole: WorkspaceRole?,       // direct, or Admin implicitly (owner user, org Owner/Admin)
    val settings: WorkspaceSettings,
    val active: Boolean,                     // false: disabled user, revoked session
)

fun resolveAccess(facts: PrincipalFacts, pageId: PageId, tree: AccessTree): AccessLevel
fun resolveSchema(facts: PrincipalFacts, typeId: TypeId, tree: AccessTree, visible: AccessMap): SchemaLevel   // A16
fun resolveAll(facts: PrincipalFacts, tree: AccessTree): AccessMap   // every page at once, top-down, O(pages × subjects)
```

**The algorithm** for one page `p`:

1. `!active` or `!exists(p)` → **None**. A type description page → its type's schema level mapped to View/Edit (A16).
2. `workspaceRole == Admin` → **Full**.
3. Per subject `s` in `subjects`, `nearest(s)` = the level of the first entry for `s` on `p` or its ancestors (depth
   bounded by 256, as `parentChain`), or nothing.
4. Candidates:
   - the baseline (members only): `roleBaseline(workspaceRole, settings)`, capped by `nearest(WorkspaceMembers)` if
     there is one;
   - `nearest(s)` for every other subject;
   - for every type `T` in `liveTypesOf(p)` and every subject: `typeGrants(T)[s].pages`.
5. Result: the maximum candidate, **None** if there is none. A `Link` subject's candidates are capped at Edit.

**Capabilities** are derived in one place, `AccessPolicy` (pure), never re-derived by callers: `canView(p)` = level ≥
View; `canEdit(p)` ≥ Edit; `canShare(p)` = Full; `canCreateTopLevel` = role Admin or Editor; `canEditSchema(T)` =
`resolveSchema(…) == Edit`; `canEditSavedViews` = role Admin or Editor; `canCreateLink(p, audience)` (A24).

**Tests** (core, `AccessResolutionTest`, the most heavily tested code of M8):

- Table tests for each rule above, and each row of A9's capability table.
- **Oracle:** a deliberately naive reference implementation (enumerate all ancestors, all subjects, all types, no
  caching) agrees with `resolveAccess` and `resolveAll` on random trees (≤ 300 pages, ≤ 8 subjects, random entries,
  types, type grants, roles, trash, moves), 10,000 seeds.
- **Properties:** `resolveAll` equals pointwise `resolveAccess`; adding an entry `s → L` never lowers anyone's access
  where `s` had less than `L`; an entry on `p` changes nothing outside `p`'s subtree; a page without own entries, moved,
  has exactly its new parent's access; Admins always get Full; a principal without any of an entry's subjects is
  unaffected by it; the function is total (no exceptions on cycles in corrupt input: bounded walk, then None).

### A15. What a page covers: row scopes

Delivery and purging work on **rows**, and every row belongs to exactly one **scope**: a page, a type or a saved view.

```kotlin
sealed interface Scope {
    data class Page(val pageId: PageId) : Scope
    data class Type(val typeId: TypeId) : Scope
    data class SavedView(val savedViewId: SavedViewId) : Scope
}
fun scopeOf(row: Row): Scope = when (row) { … }   // exhaustive over the sealed Row hierarchy: a new row kind doesn't compile without a scope
```

| Row (`EntityKind`) | Scope | Notes |
|---|---|---|
| `Page` | Page(itself) | A visible page whose parent isn't visible is **projected**: `parentId = null`, position kept, a client-only `detachedRoot` flag; it appears under "Shared with me" (**proposed** (27)). The hidden parent's id (a UUIDv7 with a creation time) never reaches the device. |
| `Block` (text, database blocks, code, conflict copies) | Page(block.pageId) | A `block.move` between pages moves the row between scopes: removed from the old for those who can't see the new. |
| `TypeMembership` | Page(pageId) | Also makes its type schema-visible to guests (A16). |
| `PropertyValueRow` (own, ad-hoc, shareable, embedded instances at any depth) | **PageValues(pageId)**; the tags (`n:tags…`) Page(pageId) | Embedded instances are values of the page, not pages. Own scope since schema 15 (A16 "Property access per share"). |
| `PagePreviewOverride` | PageValues(pageId) | Goes with the values (A16). |
| `TypeDefinition`, `PropertyDefinition` | Type(typeId) | Schema visibility (A16). |
| A type description page and its blocks | Type(typeId) | Through `Page.descriptionOf`. |
| `SavedView` | SavedView(id) | Members: all. Others: those referenced by a database block on a page they can see (A16). |
| Server tables (`devices`, `meta`, access tables, log) | never delivered | The log is served only through the history API (A22). |
| Attachments (later) | Page(pageId) | G3. |

So **"a page" covers**: its own row, its blocks (including database blocks, inline formulas and conflict copies), its
type memberships, its property values including embedded instances, and its preview overrides. **Child pages** are
pages with their own scope, reached by inheritance (A13). **Database rows** are pages wherever they live in the tree,
each with its own access; a database block shows the items its viewer can see (A23). **Inline and embedded content**
is part of the page that holds it; what a formula in it *computes* depends on the viewer (A23).

### A16. Types and schema under partial access

Types are workspace-level (properties.md §1.1) and stay so. The question is who sees and who edits a definition.

**Seeing** (`resolveSchema` → View) (**proposed** (28)):

- **Members** (every role) see the whole schema: all types, properties, description pages and saved views. The
  schema is the workspace's structure, like the sidebar's top level, and members need it to build databases.
- **Guests and link holders** see the **schema closure** of what they can see:
  1. types with a live membership on a visible page;
  2. types they have a type grant for (schema or pages facet);
  3. the source types of database blocks and saved views on visible pages (to draw their columns, even when no item
     is visible);
  4. closed over property value types: `instance(U)`, `list(instance(U))` and `Type`-valued properties referencing `U`
     (values can't be drawn or validated without `U`).
- Seeing a type means its whole definition: name, icon, properties (names, value types, select choices, defaults,
  preview flags, **formula source text**) and its description page. Formula text may name other types and properties;
  it shows names, never values. The share dialog says "People you share with also see the definitions of the types
  these pages use" (A26).

**Editing** (`resolveSchema` → Edit) (**proposed** (29)): workspace Admins; Editors if `editorsMayEditSchema` (default
on, as today); anyone with a type grant `schema = Edit`. Everything else is View at most.

**What a page-only editor can do** (Edit on a page, schema View on its types): every value change on that page
(`value.set`, `declare`, `move`, `delete`, `restore`, `rekey`), own ad-hoc properties (`n:<name>`), `page.addType`,
`page.removeType`, `page.moveType` with types they can see (defaults are written on that page only),
`page.setPreview`. **For a principal without workspace access** (guests, link holders, organization members outside the
workspace, and their agents; **decided by the user 2026-11-21**, below) the value changes and `page.setPreview` need
property access Edit, and `page.addType`, `page.removeType`, `page.moveType` and creating own properties are refused
whatever the property access. **Not**: anything that changes a definition, including adding a select choice (the choice list
is part of the property: "Only people who can edit the type Book can add choices"), renaming a property, changing a
default or a formula. Values are validated against the definitions on the client and again on the server, and the
closure above guarantees the client has every definition its values need.

**Schema edits reach pages the author can't see.** A set-based bulk change (properties.md §2.3) applies to every
container of its type, so an author with schema Edit changes hidden pages too. That is what editing a type means, and
the right to do it comes from the schema grant, not from page access (**proposed** (30)). The author learns nothing
about hidden pages: the planner's dry run counts the rows on the device, and for any author who isn't complete
(doesn't see every page) the dialog **always** adds "Pages you can't see are changed the same way", whether or not
such pages exist. Formula follow-ups on hidden targets are generated by the server (A22).

**Refusals** come from the footprint check (A19): a page-only editor's `property.rename` → `readOnly` (they see the
type); a `type.rename` of a type outside their schema closure → `notFound`.

**Property access per share** (**decided by the user 2026-11-21**; mockup `mockups/property-access.html`). For every
subject **without workspace access** to the page (guests, link holders, organization members who aren't members of
this workspace, and agents whose owner is one of them), each page entry carries `PropertyAccess` next to its level; the
share dialog shows it as "Can view properties" and "Can edit properties" (edit needs view). Workspace members (any role)
and their agents are unaffected: their values follow their level.

- **Values:** `Hidden`: the type chips (type names) and the tags are visible, no property value; `Read`: values visible,
  every value write refused; `Edit`: value writes as a page editor today. `Edit` only means something at level Edit
  (at View it acts as `Read`); Full implies `Edit`; no access: irrelevant.
- **Always, whatever the property access:** no `page.addType` / `removeType` / `moveType`, no new own property
  (`n:<name>` without a live row, `value.declare`, a `value.restore` or `value.rekey` onto a new name). The tags count
  as values for editing (Edit) but stay visible with `Hidden`.
- **Defaults for an entry that stores none** (also every entry from before schema 15): guests `Read`;
  organization members outside the workspace (a person who is an organization member, `Everyone in <organization>`,
  an organization group) `Edit`. The share dialog adds such a person at Can edit (the UI's choice).
- **Link defaults by audience** (**decided by the user 2026-11-21**): Anyone with the link and Signed-in users →
  `Hidden`; Members of <organization> and Admins of <organization> → `Read`; never `Edit` (core
  `defaultLinkPropertyAccess`). Read at resolve time, so a link that stores none **follows its audience** (an audience
  change moves it along); once set explicitly (`createLink` / `updateLink` with `propertyAccess`, or `setEntry`) it is
  stored and kept through audience changes. The server puts each held link's audience default into
  `PrincipalFacts.linkPropertyDefaults` (link holders, kept links, View as, previews); facts without it give links
  `Read` (callers that don't know the audience). There is no "back to the default" call (not asked for; it would need a
  clear field in `UpdateLinkRequest`).
- **Resolution** (`resolvePropertyAccessAll`, core `PropertyAccessResolution.kt`): per subject, the nearest entry gives
  `propertyAccessAt(its level, its stored value or default)`: Full → Edit, Edit → the value, View → at most Read; a type
  grant's pages facet gives its level's (View → Read, Edit → Edit); the highest wins (union, like levels), capped by the
  page's level. An agent of a non-member: the lower of its own level's and its owner's.
- **One place:** `AccessPolicy.propertyAccess`, `canViewPropertyValues`, `canEditPropertyValues`, `canEditPageTypes`,
  `hasWorkspaceAccess`, and `PageCapabilities.propertyAccess / viewPropertyValues / editPropertyValues /
  editPageTypes`. Footprints ask `Need.PageValues(page)` (value changes, `page.setPreview`, a page-limited
  `property.adoptValues` / `value.revertBulk`) and `Need.PageShape(page)` (type changes, new own properties); both
  refuse `readOnly` on a visible page, `notFound` otherwise. The row audit requires property access Edit for every value
  and preview row it writes, tags included.
- **Not just a UI hide:** a page's value rows (all but the tags) and its preview overrides form their own row scope,
  `PageValues(page)` (feed scope kind `pageValues`, A15), delivered only with `Read` or `Edit` (level `view` / `edit`).
  A `Hidden` share never receives a value; switching to `Read` backfills them, back to `Hidden` purges them (the
  page stays). Preview overrides go with the values (they only make sense with them and their paths name own
  properties). Description pages' values stay in their type's scope. MCP `read_page` shows "properties: hidden" and no
  values, `set_properties` is refused without Edit; the server's search reads titles and block text only (no values).
  Inline formulas and database blocks compute on the device from the values it holds, so they show nothing for a
  `Hidden` page.

## 4. Filtered sync

### A17. The choice

**The requirement:** a principal's device holds exactly `filter(server state, what the principal may see)`, edits
what it may edit, and learns nothing else: no rows, no titles, no counts, no ids, no activity timing from pages it
can't see. Writes are authorized per operation on the server (A19). It must also stay open for RTC (A29).

Four ways to deliver, compared:

| | (1) Global sequence with gaps; operations filtered, projections for mixed ones (the old option F) | (2) Per-principal sequences: a re-numbered log per recipient | (3) Per-page streams: a sequence per page, a cursor vector per client | **(4) Row feed: current rows since a sealed cursor, client view records** |
|---|---|---|---|---|
| Hidden activity visible? | yes: sequence jumps and their timing | no | no | **no** (sealed cursor, row-local versions, notify only on visible change) |
| Work per future change kind | an `affectedPages` + projection branch, forever | same as (1) | a page partition of every kind; cross-page kinds need multi-stream commits | **none for delivery** (rows); a footprint for authorization (A19), compiler-enforced |
| Client re-validates confirmed changes over a partial state | yes: `page.move`'s cycle check walks hidden ancestors, `AlreadyExists` on hidden ids → divergence risk | yes | yes | **no**: the client takes the server's rows |
| Atomic multi-page changes (moves, bulk changes over 10k pages) | yes | yes | no, or a cross-stream protocol | **yes**: one diff is one consistent state |
| Storage | none extra | a log per principal (log × principals) | per-page sequence columns | a version row per row + a scope set per replica |
| Long offline, compaction | `410` → full resync | `410` | per page | **no `410`**: state-based, an old cursor costs a bigger diff |
| Grants and revokes | special merge protocol | special | per page | **the same diff**: scopes added (backfill) and removed (purge) |
| RTC | fine | fine | natural | fine: per-page live relay on top (A29) |
| Costs | — | — | — | bulk changes travel as rows (gzip); clients no longer see other devices' operations (history becomes a server query, A22) |

**Chosen: (4), for every principal** (**proposed** (31)). Full members use the same feed as a guest with one page:
one filter, one code path, one test suite; a fast path for principals who see everything must produce byte-identical
feeds (A35). What stays from M3: push, outbox, idempotency, device sequences, the one writer, `serverSequence` as the
**internal** total order, server-side conflict copies, compaction of the log, and rebase by unwind and re-apply (with a
row diff in place of the pulled operations). What changes: the client never applies confirmed operations; the pull
and the snapshot become one endpoint, the feed.

### A18. The row feed

**Server tables** (workspace file, §11):

- `row_versions(entity_kind, entity_id, scope_kind, scope_id, changed_at)`: one row per content row, written by the
  writer for every `RowWrite` with `changed_at = serverSequence`; indexed by `(scope_kind, scope_id)` and
  `changed_at`. A row that changes scope (a block moved between pages) also gets a `row_departures(entity_kind,
  entity_id, from_scope, at)` entry.
- `replicas(id, principal_key, device_id, mode, acked_generation, last_pull_at)` and `replica_scopes(replica_id,
  generation, scope_kind, scope_id)`: the **client view record** (CVR): which scopes this replica holds. Two
  generations are kept, the acknowledged one and the pending one.
- `principal_key` is `u:<userId>` or `l:<linkId>`; a replica is bound to it.

**The cursor** (**proposed** (32)) is `seal(incarnation, replicaId, generation, throughSequence)` (the incarnation
changes when a workspace is restored from a backup, A33): XChaCha20-Poly1305 under
`server-secret.key`, base64url, fixed length, opaque to clients. A cursor presented by another principal, or one that
fails to open, counts as empty (a full diff). **No global sequence number ever leaves the server**:

- confirmed text and value versions become **row-local counters**: a confirmed `block.editText` sets `textVersion =
  before.textVersion + 1` (and `textDeviceId`), a confirmed value write sets `version = before.version + 1`, a
  database config records its text version the same way. Conflict detection (`textVersion > baseTextVersion` and a
  different device, operations.md §6.5) means the same as before. `OPS_VERSION` **14**. Existing numbers stay and count
  on (A12).
- push responses answer `Accepted`/`Duplicate` **without** `serverSequence`; the client doesn't need it any more.

**`GET /api/v1/w/{workspaceId}/feed?cursor=…&want=…`**, NDJSON, gzipped, streamed from **one read transaction** at
`S = latestSequence`:

1. Authenticate; build `PrincipalFacts`; take the workspace's **access snapshot at `S`** (the writer publishes an
   immutable access state with every commit, so a reader at `S` never mixes access from another moment).
2. Open the cursor → `(replica, g, S_old)`, or create a replica for an empty cursor.
3. `now` = the scopes visible at `S` (`resolveAll`, `resolveSchema`, saved views, A16), intersected with the replica's
   **wanted** scopes (mode below). `A` = the CVR of generation `g` (empty for a new replica).
4. Write the stream:
   - `{"access":{…}}` header: workspace name, the principal's role, `complete` (sees every page and type), schema
     rights per visible type, settings the UI needs. No one else's grants.
   - **added** = `now − A`: every row of those scopes (live and tombstoned), the **backfill**.
   - **removed** = `A − now`: `{"remove":{"scope":…}}` per scope: the client deletes everything in it (A21).
   - **kept** = `now ∩ A`: the rows with `changed_at > S_old`, and `{"removeRow":…}` for departures from kept scopes
     to scopes not in `now`.
   - page rows whose **projection** changed (A15: a parent became visible or hidden) are re-sent.
   - `{"end":{"cursor":seal(replica, g+1, S),"confirmedDeviceSequence":n,"rejected":[…]}}`: `n` is the highest
     `deviceSequence` of this replica's device committed (accepted or rejected) at or before `S`.
5. Store `now` as pending generation `g+1`. When the replica next presents a cursor of `g+1`, it becomes the
   acknowledged one and `g` is deleted; if it presents `g` again (the response was lost), the diff is recomputed
   against `g` and the pending generation overwritten. So a lost response never loses a backfill or a removal.

**Client integration** (one transaction; operations.md §6.4 with rows):

1. Unwind `pending_before_images` (the tables now hold the last confirmed state).
2. Apply the diff: upsert rows, delete removed scopes and rows (A21).
3. Drop outbox entries with `deviceSequence ≤ confirmedDeviceSequence` (accepted ones are now in the rows; rejected
   ones go to `rejected_operations`, as today).
4. Re-apply the remaining outbox in `deviceSequence` order (optimistic, `ApplyContext.Local`); an operation that no
   longer applies stays in the outbox for the server to judge.
5. Store the cursor.

Large diffs (a first pull, a big grant) are written to staging tables while they stream and applied in one transaction
at the end, as the M3 snapshot import does; the UI shows "Loading shared pages…".

**Replica modes** (**proposed** (33)):

- **Full** (signed-in users' devices with a local database): wanted = everything visible.
- **OnDemand** (anonymous link sessions, A25; later perhaps phones with huge workspaces): wanted = the **skeleton**
  (page rows of every visible page, so the tree and titles show; the schema closure) plus the pages listed in `want`
  (opened pages, kept in an LRU of 200). The CVR handles both identically.

**Notifications:** after each commit the writer intersects the commit's touched scopes (from its `RowWrite`s) and any
access change with each live replica's scope set and sends `{"feed":{"workspaceId":…}}` (no sequence, conflated per
100 ms) only to replicas with a visible change. A replica's scope set in memory is a bitset over page ordinals plus
small sets of types and saved views (A37).

**Compaction:** the operation log compacts as today (it now serves idempotency, history and audit only).
`row_versions` keeps one row per content row (updated in place), so it never grows with history. `row_departures` and
purge records are dropped after 90 days; a replica whose cursor is older gets a full diff, silently (its outbox
survives), instead of the old `410` dialog.

**The snapshot endpoint goes away:** a feed with an empty cursor is the snapshot. Limits: one full diff per session,
four server-wide at once (A35).

**Built in M8.2 (2026-11-16)**, every principal complete, on today's single-workspace server. Code: core
`io.hiki.core.sync` (`RowFeed.kt`: `FeedScope`, `feedScopeOf` = M8.1's `scopeOf`, `planFeed`, `computeFeed`;
`SyncProtocol.kt`: the wire types; `RecoverableChanges.kt`), server `SyncService.kt`, `RowFeedSchema.kt`,
`FeedWriter.kt`, `FeedCursors.kt`, `DeviceGate.kt`, `crypto/`, storage `SyncClient.kt`, `PendingOperations.kt`. What it
decided where the text above was silent (each also in "Proposed", (66)–(74)):

- **Endpoint:** `GET /api/v1/feed?cursor=…` with the headers `Hiki-Device-Id` (required), `Hiki-Ops-Version` and
  `Hiki-Workspace-Id` (409 `workspaceChanged` like a push); M8.4 moves it to `/w/{id}/feed`. One SQL statement
  (`RowFeedSchema.FEED_QUERY`) reads the header, the scopes added and removed against the acknowledged set (passed as
  JSON), the departures and the device's rejections, then the candidate rows (written after the cursor, or in an
  added scope): one consistent WAL read, on native too (SQLDelight's native driver can't hold a read transaction on a
  reader connection). Kotlin plans with core's `planFeed` and streams through the gate; nothing is collected but the
  scope sets. The scopes that exist are read from their anchors (pages that aren't description pages, types, saved
  views). **Seam for M8.3:** pass the principal's visible scopes instead and check that the statement's S is the access
  snapshot's S (retry otherwise), G28.
- **Lines:** `{"access":{workspaceId, serverOpsVersion, complete, replace}}`, `{"remove":{"scope":{kind,id}}}`,
  `{"removeRow":{entityKind, entityId}}`, one line per row (`{"page":…}` … `{"savedView":…}`), `{"end":{cursor,
  confirmedDeviceSequence, rejected:[{operationId, deviceSequence, reason, detail}], rowCount, removalCount}}`. The
  counts are of this device's own lines (they let it check the stream is complete), never of anything hidden.
- **`replace`** (**proposed** (67)): a feed for a request without a usable cursor (a new device, an unreadable or
  foreign cursor, a restored workspace, a replica forgotten after 90 days) is the whole state; the client makes its
  confirmed rows exactly the feed's and re-applies its outbox on top. That is how a restore can't leave phantom rows on
  a device, and why no `410` is needed.
- **The cursor** (**proposed** (66)): `seal(replicaId, generation, throughSequence, confirmedDeviceSequence)`, 41 bytes
  sealed with XChaCha20-Poly1305 under `server-secret.key` with the associated data `hiki-feed-cursor/1/<workspaceId>/
  <incarnation>`: 108 base64url characters, always. The confirmed device sequence is the floor of the next feed's
  `rejected` list (only rejections the device may not have heard of are repeated). A cursor that doesn't open, names
  an unknown replica, or another principal's or device's, counts as none.
- **Crypto:** `expect object XChaCha20Poly1305` in `server/…/crypto`: Google Tink 1.24 on the JVM; libsodium 1.0.22 on
  native, built by Gradle from the release whose minisign signature was verified (SHA3-256 pinned), portable C only,
  linked statically (advapi32 on Windows). Tested with the draft-irtf-cfrg-xchacha A.3.1 vector on the JVM and
  linuxX64; mingwX64 links.
- **CVR generations** (**proposed** (71)): `replicas.pending_generation` names the pending one. A feed stores a new
  generation only when the scope set changes (new pages, types, views; removals in M8.3); otherwise the cursor keeps
  its generation, so most feeds write one small row (the replica's statistics). A generation the server no longer
  has gives the acknowledged scopes with every row again.
- **Retention, offline-first** (**proposed** (68)): departures are kept 90 days **by time** (dated through the log,
  pruned before the log is compacted), independent of the 1M-operation log limit; a weeks-old cursor syncs
  incrementally. A cursor older than the departures (its replica still known) gets every row of its kept scopes,
  still exact for removals, never a reset. Replicas unused for 90 days are forgotten (their device gets `replace`).
- **Restore** (**proposed** (69)): `startNewIncarnation(driver)` (A33 calls it): new incarnation in `meta`, the CVRs
  are dropped; every cursor sealed before is refused (`replace`), and `devices.incarnation` makes every device new
  again, so an outbox whose device sequences run far beyond what the backup saw is accepted, not `outOfOrder`.
  Operations confirmed after the backup are lost with it (G26).
- **Old clients** (**proposed** (70)): `Hiki-Ops-Version` < 14 gets 426 `upgradeRequired` on push; `GET /operations`
  and `GET /snapshot` answer 426 to everyone. Push results are `{"status":"accepted"}` / `"duplicate"` without a
  sequence.
- **Notifications:** `{"feed":{"workspaceId":…}}` after every commit that wrote rows, conflated to one per 100 ms per
  socket. **Seam for M8.3:** only replicas whose scopes the commit touched.
- **Row-local versions:** a value moved onto a key (rekey, bulk moves) counts on from the row stored at that key, so a
  key's version never goes back (**proposed** (74)). Existing sequence-valued versions count on (no migration).
- **The choke point** (**proposed** (72); the user, 2026-11-16: a device never receives data it may not view):
  `DeviceGate` makes every byte the sync API sends to a device (feed lines, push responses, socket nudges; error
  bodies are constants). Rows pass only if their scope is admitted, removals only for scopes and rows the replica
  held, rejection details only for principals who see everything (M8.3: rule (35)). `OutgoingPathsTest` reads the
  server's sources and fails on any response, stream write or socket message that bypasses the gate unless it is
  listed with a reason (login pages, the web bundle, health, the TEMPORARY sync health). M8.3 builds gates from the
  access snapshot (`DeviceGate.forScopes`) and changes nothing else on the outgoing side.
- **Sync health** (**proposed** (73)): `SyncService.health()` → `SyncHealth` (replicas with last seen, lag, scope count,
  last feed size; devices with last sequence, kept rejections, last push; counters since start: feeds, full feeds,
  rows, aborted feeds, refused and stale cursors, pushes by outcome, conflict copies), and `GET /api/v1/sync/health`
  (TEMPORARY behind the access token until M8.8's `/admin`).
- **Client** (storage): one rebase per feed (unwind; `removeScope`/`removeRow`; `applyFeedRows`, or `applyStagedFeed`
  above 2,000 rows and always with `replace`; `confirmThrough`; re-apply; `storeFeedPosition`). The client never
  applies a confirmed operation; `operation_log` keeps only its own confirmed operations (client migration 13; the
  cursor is `sync_state.feed_cursor`). A newer server's `serverOpsVersion` blocks sync before anything is applied
  (`UpdateRequired`). `SyncClient.overview` is the documented UI state (online, offline with N pending changes,
  syncing, needs attention); see "UI-facing API: Sync".
- **Tests:** core `RowFeedTest` (unit and property: applying the diff gives exactly the rows of `now`); server
  `SyncRoutesTest`, `SyncServiceTest` (cursors, generations, lost responses, compaction without `410`, retention,
  restore), `DeviceGateTest`, `OutgoingPathsTest`, `XChaCha20Poly1305Test` (JVM and linuxX64); `SyncClientTest` (a
  long-offline device with 3,000 operations across an app restart, a restore, a newer server, export of refused
  changes); the convergence simulation on the feed with lost feed requests and responses, cut-off feeds and long
  offline phases.

### A19. Push authorization: footprints and the row audit

```kotlin
sealed interface Change {
    val kind: String
    /** What this change needs, evaluated at its place in the order, before it applies (A20). */
    fun footprint(view: FootprintView): Footprint          // abstract: every subclass must implement it
}
data class Footprint(val needs: List<Need>)
sealed interface Need {
    data class Page(val pageId: PageId, val level: AccessLevel) : Need
    data class Schema(val typeId: TypeId, val level: SchemaLevel) : Need
    data class Workspace(val capability: WorkspaceCapability) : Need   // CreateTopLevel, EditSchema, EditSavedViews
    data object SystemOnly : Need                                       // server-generated kinds
}
```

**The contract** (**proposed** (34)), enforced at compile time, in the writer, and by tests:

1. **Compile time.** `footprint` is an abstract member of the sealed `Change` interface, so a new kind does not compile
   without one (`Change.Unknown` → `SystemOnly`, i.e. refused). `scopeOf(row)` is exhaustive over the sealed `Row`
   hierarchy (A15). The "Adding a kind" note in `Change.kt` gains: a footprint, its row in A20's table, and its case in
   `FootprintTest`.
2. **Writer check.** For each change of an operation, in order, against the overlay view (a `page.create` followed by
   a `block.create` on the new page: the new page already inherits its parent's access), the writer evaluates every
   need with `AccessPolicy` at the operation's place in the order. Any unmet need rejects the whole operation, nothing
   written.
3. **Row audit, the runtime catch-all.** After apply, every `RowWrite` must be covered by the footprint: a row in a
   page scope needs `Need.Page(p, ≥ Edit)`, or must be a set-based effect on a container of a type covered by
   `Need.Schema(T, Edit)` (bulk kinds); a type-scope row needs `Need.Schema(T, Edit)` or `Workspace(EditSchema)`; a
   saved-view row needs `Workspace(EditSavedViews)`. A violation rejects the operation (`internalError`), logs
   `footprintViolation(kind)` and fails every test. So a **wrong footprint can refuse a legitimate edit but can never
   let an unauthorized write through**.
4. **Fuzz.** `RandomChanges` × random trees, ACLs, type grants and principals: (a) the audit never trips for an
   accepted operation (footprints are not too weak), (b) an operation is accepted exactly when the reference oracle,
   derived from the `RowWrite`s and the naive resolution (A14), says every written row is writable (footprints are not
   too strict).
5. **Server-generated operations** (conflict copies, purge, rename follow-ups A22) run as the system principal and are
   audited for scope consistency only.

`footprint` and `AccessPolicy` are pure core code, so the client evaluates the same footprint before queueing: the UI
disables what would be refused, and a pending operation that became unauthorized while offline is recognised locally.

**Refusals and what they reveal** (**proposed** (35)):

- A need on a page, type or saved view the principal **can't view** → `notFound`, with **no detail**.
- A need it can view but not meet → `readOnly` (the page or type is view-only for you).
- Apply's own validation runs only after the footprint passed. Its detail (e.g. "the page would become its own
  subpage", `AlreadyExists`) is returned only if every row it refers to is visible to the principal; otherwise the
  reason becomes `notPossible` with no detail. A cycle through a hidden ancestor, or an id that exists in a hidden
  scope, therefore reads the same as any other impossible change.

### A20. Footprints per change kind

The level is the minimum; "page of b" is the block's page at that point in the operation.

| Kinds | Needs |
|---|---|
| `page.create(p, parent)` | Edit on `parent`; top level: `Workspace(CreateTopLevel)` |
| `page.rename(p)`, `page.delete(p)` | Edit on `p` |
| `page.move(p, parent)` | Edit on `p` and Edit on the new `parent` (top level: `CreateTopLevel`). Moving under a parent shared more widely widens the page's audience; Edit suffices, as in Notion, and the move dialog says "Visible to the people who can see <parent>" (**proposed** (36)) |
| `page.restore(p, parent?)` | Edit on `p`; with a new parent, as `page.move` |
| `page.purge(p)` | Full on `p` and on every page of its subtree (built 2026-11-18, "Trash purging"; was `SystemOnly`) |
| `block.create(b, page)`, `block.editText(b)`, `block.delete(b)`, `block.restore(b)` | Edit on the page of `b` |
| `block.move(b, page)` | Edit on the old and the new page |
| `page.copyBlocks(from, to)` | View on `from`, Edit on `to` |
| `canvas.set(b, field, value)` | Edit on the page of `b` (a frame or head it names is a block of the same page; docs/canvas.md §2.4) |
| `database.set(b, …)` | Edit on the page of `b`; Schema View on every type the new config names |
| `savedView.create / set / delete / restore` | `Workspace(EditSavedViews)`; Schema View on every type the view names |
| `formula.rewrite(target)` | `Computed(property)`: Schema Edit on its type; block targets: Edit on the page; saved-view targets: `EditSavedViews` |
| `view.renameSharedField(target)` | block: Edit on the page; saved view: `EditSavedViews` |
| `type.create` | `Workspace(EditSchema)` (a type grant can't cover a type that doesn't exist yet) |
| `type.rename / delete / restore / setIcon / releaseValues / createDescription` | Schema Edit on the type |
| `property.*` (all 26 kinds, including the select choice kinds `moveChoice`, `setChoiceColor`, `setChoiceIcon`, `renameChoice` (properties.md §1.11) and the bulk kinds `fillMissing`, `deleteValues`, `convertValues`, `nestValues`, `relocateValues`, `renameWithValues`, `adoptValues`, `releaseValues`, `setNestedInto`) | Schema Edit on the property's type; the bulk effects on every container of the type are covered by it (A16) |
| `value.revertBulk(mark)` | Schema Edit on the type whose bulk change wrote `mark` (`bulk_marks`, A22) |
| `page.addType(p, T)`, `page.moveType`, `page.removeType` | Edit on `p`; Schema View on `T` |
| `page.setPreview(p, path)` | Edit on `p` |
| `value.set / declare / move / delete / restore / rekey(p, path…)` | Edit on `p`; Schema View on every type the path or value names (`p:<property>` → its type; `instance(U)` → `U`) |
| `comment.create(t, page, author)` | Comment on `page`; `Author(author)` (the change names its principal); with `importedAt` (a move bringing comments) also `SystemOnly` |
| `comment.reply(t, author)` | Comment on the thread's page; `Author(author)`; with `importedAt` also `SystemOnly` |
| `comment.edit(c)` | Comment on the comment's page; `Author` of the comment (only its author edits) |
| `comment.delete(c, deletedBy)` | View on the page and `Author(deletedBy)`, plus `AnyOf`: the comment's author with Comment, or Full on the page once the thread is resolved |
| `comment.restore(c, restoredBy)` | Comment on the page; `Author(restoredBy)` and `Author` of whoever deleted it (the snackbar's Undo, by the deleter only) |
| `comment.deleteThread(t, deletedBy)` | View on the page and `Author(deletedBy)`, plus `AnyOf`: Full on a resolved thread, or Comment and the author of every live comment in it |
| `comment.resolve(t, resolved, by)` | Comment on the page; `Author(by)`; `Person` (agents never resolve or reopen) |
| `comment.react(c, emoji, user)` | Comment on the page; `Author` of the reacting person; `Person` |
| `comment.reanchor(t, level, b?)` | Edit on the thread's page and, with a block, Edit on the page of `b` (split, merge, paste of a cut; the server's healing pass writes it as a system operation) |
| `page.saveIteration(p, i, message, author, kind)` (iterations.md, OPS 27) | Edit on `p`; `Author(author)`; kind `published` only from the system (publishing), kind `agent` only with an agent author |
| `iteration.edit(i, message, by)` / `iteration.delete(i, by)` | View on the iteration's page; `Author(by)`; and either Edit + `Author` of the iteration, or Full access; a `published` one is deleted only by the system |
| `iteration.keep(i, keep)` | Edit on the iteration's page (automatic kinds only, checked by apply) |
| `iteration.setPublished(i, published)` | the server only (system operation): a published version deleted ("Unpublished", automatic) or restored |
| `block.textDelta(b)` (RTC R2, A29, OPS 21) | Edit on the page of `b`; plus what `database.set` needs for the references the delta **adds** (those of the text after it that the text before it lacked) |
| `block.reseed(b, v)` (RTC R5.2, OPS 23) | System only: the server's epoch reset (rtc-r5.md §3.1); refused from every device |
| `block.split(b, n, after?)` (RTC R5.4, OPS 25) | Edit on the page of `b` (where `n` goes); a deleted `n` it restores also needs Edit on its page. The moved text was on the page already |
| `block.merge(b, into)` (RTC R5.4, OPS 25) | Edit on the pages of `b` and `into`; a `b` without live text only goes to the trash: Edit on its page |

**As built in M8.1** (`core/…/operations/Footprint.kt`; `FootprintTest` has one case per kind). The `comment.*` rows
(OPS 22, docs/comments.md §5, §8, §12) use three needs added with comments: `Need.Author` (the change names the
principal writing it), `Need.Person` (no agents) and `Need.AnyOf` (one of several sets of needs); their rows,
`commentThread` and `comment`, live in the page's scope like its blocks. Decisions that
deviate from or extend the table above (the M8.1 agent, 2026-11-16; to confirm with the user):

1. **`property.adoptValues` with a page** needs Edit on that page and Schema View on the property's type, not Schema
   Edit. `planAddType` emits it with `page.addType`, which a page-only editor may do (A16); with Schema Edit every
   `page.addType` of a type with a shareable property would be refused for them. Without a page it stays a bulk change
   (Schema Edit, set-based).
2. **`value.revertBulk(mark)`** follows the mark's origin: `bulk_marks` gains a **`page_id`** column (A22; null for
   type-wide changes). A page-limited origin needs Edit on the page and Schema View; a type-wide one Schema Edit on the
   type. An unknown mark needs `Workspace(EditSchema)` (never too weak). `bulkMarkOriginOf(change, view)` gives the
   writer what to record.
3. **`block.create` and `block.editText`** of a database block's text need what `database.set` needs: Schema View on
   every type and property its fields name, and **`Need.SavedView`** (new) on every saved view its slots show. Without
   it, a guest could write a config naming a hidden type or saved view by id and pull it into their schema closure.
4. **Configs reference types by id only.** "The types a config names" are the `FieldRef.Property` types and properties
   of columns, footer cells, footer splits and group headers, and the saved views of saved slots. Query code names
   types by *name*; names are resolved on the device over its replica (closed world, A23) and never count for the
   closure, otherwise a guest could probe for type names (`pages(Salaries)`). Closure rule 3 uses the same id-only
   references; a block whose sources are in its query only shows a guest no columns for types outside their closure.
5. **New needs:** `Need.SavedView(id)` (see 3) and `Need.Missing(kind, id)` for a block or property that doesn't exist,
   refused as `notFound` like a hidden one, so a change naming a missing row and one naming a hidden row read the
   same (A23). Footprints are `suspend` (they read the state through `FootprintView`).
6. **Placement includes reordering.** `page.move` within the same parent (a new position only) needs Edit on the parent
   (or `CreateTopLevel`), like any move; the row audit counts a new position as placement (`isPlacement`).
7. **Schema View on named types** is also asked by `property.create`, `property.createChild`, `property.setValueType`
   (`instance(U)`, `Type` → View on `U`), `property.setDefault`, `property.fillMissing` and `property.convertValues`
   (instance values and target types), and `value.declare` (its value type). `page.setPreview` stays Edit on the page
   only, as specified.
8. **Set-based reach** (`Footprint.setBasedReach`): the bulk kinds (`property.fillMissing`, `deleteValues`,
   `convertValues`, `nestValues`, `relocateValues`, `releaseValues`, `renameWithValues`, `adoptValues` without a page,
   `type.releaseValues`, `value.revertBulk`) declare `ContainersOf(T)`. The row audit accepts value and preview rows on
   pages the author can't edit only for those, only on containers of `T` (a membership of `T`, or a path through an
   instance of `T`), and only with Schema Edit on `T`. The other schema kinds write schema rows only.

### A21. Access changes reaching replicas: backfill, purge, offline

**Server.** An access command (A13) or an `OrgRolesChanged` event is applied by the writer between operations. For
every live replica of the workspace the writer recomputes its scope set; a changed set gets a `{"feed"}`
notification; a page the replica has **open** (A27) that is no longer visible gets `{"access":{"pageId":…,"status":
"lost"}}`, and the server drops that page subscription at once (no more presence or live updates). Session
revocation closes the sockets (A3). The next feed does the rest. A page **moved to another workspace**
([move-across-workspaces.md](move-across-workspaces.md)) leaves the same way; for a signed-in user who can view it in
the target, the `lost` notice and the feed's `remove` line also carry `targetWorkspaceId` (nobody else learns of the
target).

**Backfill** is the "added" part of the feed: the client receives every row of the new scopes, staged if large.

**Purge** is the "removed" part; for each removed scope the client deletes in one transaction:

- the rows (page, blocks, memberships, values, previews; for a type: the type, its properties, its description page
  and blocks; for a saved view: the row);
- derived data: search entries, the D4 index and the formula reference index for those rows, `local_block_state`,
  caches; an open editor on the page closes with "You no longer have access to this page";
- its own history: `operation_log` entries touching the scope, before-images in `pending_before_images` and
  `rejected_operations` that quote the scope's rows (stripped), undo groups that reference it (dropped);
- pending outbox operations touching the scope **stay** (they are the user's own work) until the server rejects them
  (`notFound` or `readOnly`); then they move to `rejected_operations` without before-images, and the app says "3
  changes couldn't be saved because you no longer have access" with **Export my changes** (Markdown of the user's own
  typed text and titles: `recoverableChangesMarkdown`, built in M8.2) and **Discard** (`SyncStorage.discardRejected`).
  The rejected operations stay in `rejected_operations` until then, so nothing typed is lost.

**Losing the workspace entirely** (removed, workspace deleted, link revoked): the feed answers 404; the app offers
**Export my changes** if the outbox isn't empty, then deletes the workspace's local database file, the most complete
purge there is (A27).

**Offline** (**proposed** (37); offline is first-class, the user 2026-11-16): editing never waits for the network;
every signed-in principal's device holds a full replica of what it may see; the outbox survives restarts, weeks offline
and a server restore (A18 "Built in M8.2"). A device keeps what it had until it reconnects. Revocation stops future access; it is
not a remote wipe (nothing can be, for data a user could already read). Offline edits on pages it lost, or that became
view-only, are refused on reconnect and kept as the user's own text, as above.

**Test:** every client table and cache is enumerated (a test fails when a new one appears without a purge rule), and
after a removal no byte of the scope survives: a canary scan of the database file after `VACUUM`, and of in-memory
caches through test hooks.

### A22. Bulk changes, rename follow-ups, undo, conflict copies, history

- **Bulk changes** stay set-based (properties.md §2.3): the server applies them to every container of the type,
  hidden ones included (A16); each replica receives the rows of its own scopes. The writer records
  `bulk_marks(mark, type_id, property_id, row_count)` so the server can judge their undo.
- **Undo on a partial replica.** Undo still builds inverses of the user's own operations from local before-images
  (operations.md §4), and its preconditions are checked on the device for the rows it has. Two changes
  (**proposed** (38)):
  - `BulkIntact(mark, count)` can't be checked on a device that doesn't see every marked row: the device checks its
    rows (a hint for the dialog), the **server** checks the real count from `bulk_marks` and answers `undoConflict` when
    rows were changed since; "Undo anyway" then reverts the rows still marked, as today.
  - An undo whose footprint is no longer met (access lost) is refused locally: "Can't undo: you no longer have access
    to <page>".
- **Rename follow-ups** (`formula.rewrite`, `view.renameSharedField`, D12.4/D12.5). Step 1 (the rename's own
  compare-and-sets) is planned by the renaming device over every formula target it can see. **Targets it can't see**
  are planned by the **server**, with the same pure planners over its full view, as a server-authored operation in the
  same commit right after the rename, like a conflict copy (**proposed** (39)). Since they are compare-and-sets in the
  same commit, they always find `from` and write. Step 3 (follow-ups after a concurrent edit) stays on devices: a
  device detects renames from the **row diff** (its local property row is the before-image, the feed's row the
  after-image) instead of from pulled operations, and follows up on the targets it sees. Every target is seen by its
  page's viewers, who see its types through the schema closure (A16), with one exception listed as G4.
- **Client logic that reacted to pulled operations** must react to row diffs instead: the rename follow-ups above, the
  D4 and reference-index invalidation (already row events), `classifyRejection` (own operations, unchanged). G5 lists
  the audit.
- **Conflict copies** are server-generated `block.create`s on the same page (operations.md §6.5), so they reach exactly
  the page's viewers. The text they quote was on that page.
- **History** (**proposed** (40)): devices keep only their own operations; page history becomes a server query,
  `GET /api/v1/w/{id}/pages/{pageId}/history`, returning confirmed operations that touched the page, each with its
  author, time and payload **only if every need of its footprint is visible to the caller**; otherwise "Changed by
  <name>" without detail. Nothing of the kind is built yet (G6).

### A23. Cross-boundary references

A principal's formulas, views, backlinks and search run on its device over its replica, so they **can't** see what
the replica doesn't hold. That gives the **closed world per principal** (**proposed** (41), a consequence of filtered
sync, as in Notion): the same formula can show the owner 4.2 and a guest 3.8.

| Reference to something the viewer can't see | What the viewer sees |
|---|---|
| A link in text, `[Label](hiki:page/<id>)` | The label the author typed (it is part of a visible block), styled as an unavailable link, tooltip "Unavailable page". The target's current title (editor.md §7) never. The id is in the text and can't be hidden without rewriting the author's text (G7). |
| `page(id)` in a formula, link values later | The language's missing-page error, shown "–" with "Unavailable page" |
| `pages(T)` | The viewer's visible items of `T` |
| Database blocks | The items the viewer can see; counts, aggregations and groups over those; "No pages" when none |
| Computed properties, aggregations, inline `{= … }` | Evaluated over the replica |
| Saved views | Members: all; others: those used on their pages (A16) |
| Backlinks | Only visible referrers (computed locally) |
| Search (Ctrl+K) | Local, over the replica |
| Trash | Pages the viewer can see |
| Presence | Only on pages the viewer can see (A28) |

Rules (**proposed** (42)):

- **Hidden and missing look the same.** A link or `page(id)` to a hidden page, a trashed page the viewer can't see, a
  purged page and an id that never existed all render "Unavailable page". Otherwise "hidden" would confirm existence.
- **The closed-world note never depends on whether something was cut.** For any principal who isn't `complete` (A18),
  every computed value carries the same small marker "Calculated from pages you can see" (in its tooltip). Showing it
  only where inputs were hidden would reveal that hidden inputs exist.
- **"View as"** in the share dialog (A26): a Full holder can preview what a subject would see. The server returns the
  subject's visible page ids **within the caller's own visibility** (`GET …/access/preview?subject=…`), and the
  caller's device renders over that subset, so the owner sees the guest's numbers before sharing.
- **Publishing the owner's values** to viewers (materialized, consented per formula) is not designed (G8).

### Built in M8.3 (2026-11-16): authorization and filtered sync

On today's single-workspace server, with principals named by key until M8.4 brings sessions (`u:local`, the access
token's owner, is an Admin; `u:<id>` and `l:<id>` resolve through `access_members` and the access lists). Code: core
`access/AccessDisclosure.kt`, `ReplicaAccess.kt`, `sync/FeedVisibility.kt`, the `ChangeAuthorizer` hook of
`applyOperation`; server `AccessSchema.kt`, `AccessIndex.kt`, `Principals.kt`, `WriterAuthorizer.kt`,
`ServerRenameFollowUps.kt`, `FeedNotifier.kt`, `AccessResults.kt`, `DebugAccessRoutes.kt`, changes to `SyncService.kt`,
`FeedWriter.kt`, `RowFeedSchema.kt`, `DeviceGate.kt`; storage `PurgeSql.kt`, client migration 14, `SyncStorage.replicaAccess`;
app `SessionSync.accessNotice`. What it decided where the text above was silent (each also in "Proposed", (75)–(88)):

- **Access tables** (server schema 11, [§11.2](#112-workspace-files-server-schema-10)): `workspace_settings`,
  `access_members`, `access_entries`, `type_grants`, `access_log`, `bulk_marks` (with `page_id`, A20 deviation 2) and
  `replica_scopes.level`. Not built: `page_ordinals` (A37's bitsets; hash sets until RAM is measured, G18, G32).
  `OPS_VERSION` stays 14: the wire gained only optional fields and line kinds a 14 client of this build reads (`level`
  lines, `FeedAccess.role`/`capabilities`, `FeedEnd.levelCount`, `value.revertBulk.intact`, left out when false) and
  three rejection reasons (`readOnly`, `notPossible`, `undoConflict`). No M8.2 client exists outside development; one
  would stop at the first `level` line (an unknown line kind) instead of misapplying anything.
- **The in-memory access state** (`AccessIndex`): pages (parent, description), live memberships, the references the
  schema closure follows (database blocks' live slots, saved views, value types, embedded instances when G22's switch
  allows), the access lists and members; no titles, text or values. The writer keeps one current with every row it
  writes and every access command, **journaled**: a refused operation and a failed group commit roll it back. After
  each commit it publishes an immutable copy as an `AccessSnapshot(sequence, accessVersion)`, a fresh copy only when
  anything resolution reads changed (O(pages) then; G18). It is rebuilt from the tables at startup.
- **Access commands** (`SyncService.applyAccessCommand(actor, command)` → `AccessCommandResult`): `SetEntry`,
  `SetTypeGrant`, and new in core `SetMember` / `RemoveMember` (their JSON API comes with M8.4), authorized with
  `AccessPolicy.authorize` on the writer between operations, written with `access_log(after_sequence, actor, at,
  command_json)`. The TEMPORARY local-mode debug API `POST/GET /api/v1/debug/access` and the header
  `Hiki-Debug-Principal` (local mode only, under the owner's token) let the desktop's debug actions act as a guest.
- **The writer's check** (A19): `applyOperation(…, authorizer)` calls `beforeChange` (the footprint against the overlay
  of the earlier changes, at the operation's place in the order) and `afterChange` (the row audit against the state just
  before the change, then the rows go into the access index). Server-generated operations (conflict copies, rename
  follow-ups) run without it (system principal). A row-audit violation refuses the operation as `notPossible`, logs
  `footprintViolation(kind)` and counts `SyncCounters.footprintViolations` (every suite asserts 0). The footprint comes
  first for every principal, Admins included: an id that can't exist reads `notFound` like any missing row; an unknown
  kind still answers `unsupportedKind`.
- **Refusals** (A19 (35)): footprint refusals are `notFound` / `readOnly` without detail. Apply's own reasons reach a
  principal who isn't complete as `notPossible` (`alreadyExists`, `cycle`, `treeTooDeep`) or with their reason but no
  detail (envelope problems); complete principals keep the detail. Rejections are **stored redacted** (the feed repeats
  them), and the gate applies the same rule again.
- **Complete** ([`AccessDisclosure.COMPLETE_MEANS_ADMIN`](#unconfirmed-switches-m83)): workspace Admins only. The
  filtered feed, the gate and the refusals use it; the "Calculated from pages you can see" note shows for everyone else.
- **The filtered feed** (A18): one `FeedVisibility` per (snapshot, principal) (`feedVisibility(facts, tree)`: page
  scopes with their level, the type scopes of the schema closure or all types for members, visible saved views),
  cached per snapshot. The feed statement takes the scopes as JSON (`?5`); a complete principal's feed reads them from
  their anchors instead (**fast path**, byte-identical, tested). **G28**: the header reads `(S, access_log max id)`; if it
  isn't the snapshot's pair, nothing has been sent, and the feed reads again with the newer snapshot (up to 50 times;
  `SyncCounters.staleAccessSnapshots`). Page rows are **projected in the gate** (`FeedVisibility.project`): under a hidden
  parent `parentId = null`; kept pages whose parent became visible or hidden are sent again (`FeedPlan.resent`, `?6`).
  Removals and level lines go out sorted.
- **Level lines** (new): `{"level":{"scope":{kind,id},"level":"view|comment|edit|full"}}` for every added scope and every
  kept scope whose level changed, recorded in the CVR (`replica_scopes.level`; a generation is also stored when only a
  level changed). The header adds the principal's own `role` and `capabilities`. The device stores them (client
  migration 14, `access_levels`) and builds its own `AccessPolicy` from them (`ReplicaAccessState.policy`, a
  `ReplicaAccessTree`: the delivered level as explicit entries; pages created offline inherit from their parent).
- **Per-replica notifications** (`FeedNotifier`): the writer hands each commit's touched scopes (every written row's
  scope before and after) and the new snapshot to every subscription; a principal is nudged only if its visibility or
  levels changed or a touched scope is visible to it. Commits are merged, never dropped.
- **Rename follow-ups** (A22 (39)): after every operation that renamed a type, property or choice, the writer runs core's
  planners over every formula site (database blocks, inline formulas, saved views, computed properties, shared fields)
  and commits what they find right after, as a server operation. The planners touch only formulas that fail now, so
  the author's own rewrites are left alone; targets the author couldn't see are fixed in the same commit.
- **`BulkIntact` on the server** (A22 (38)): `value.revertBulk` gained `intact` (the undo planner sets it unless the user
  chose "Undo anyway"); the writer compares the rows still carrying the mark with `bulk_marks.row_count` and refuses
  with `undoConflict`. The device's own precondition checks only its rows (a hint).
- **Purge on the device** (A21, **G29**): `removeScope` also deletes the scope's level, this device's confirmed
  operations naming any removed row (`operation_log`), the details of refused operations naming one (the operations stay:
  the user's own work), and page and block state; a `replace` feed purges the same for every row it leaves out.
  `StoreEvent.Rebased` carries `removedScopes`, `removedIds`, `accessChanged`; the session drops undo groups naming a
  removed id (`UndoManager.dropGroupsMentioning`) and the D4 and reference indexes rebuild (`touched == null`).
  `CLIENT_TABLE_PURGE_RULES` lists every client table with its rule; the test fails on a table without one, and scans
  the VACUUMed database file for the revoked scope's canaries.
- **Revoked while offline** (**G31**): tested end to end (`ClientAccessTest`): the offline edit and page are refused
  (`notFound` after a revoke, `readOnly` after a lowering), kept in `rejected_operations`, exported by
  `recoverableChangesMarkdown`, explained by `explainRefusedChange` with the device's policy before and after
  (`AccessLost` / `BecameViewOnly`, `levelWhenMade`, `levelNow`), and discarded on request. A row the device no longer
  holds after a purge, refused `notFound`, is explained as `AccessLost` (M8.1 said `ItemMissing`; hidden and missing read
  the same).
- **Tests (the gate):** `CanaryLeakTest` (a canary in every row kind and field, eight principal kinds, every cursor state,
  crafted pushes, moves, grants and revokes, nudges, errors, health; expectations from core's resolution and a
  hand-written never-visible list), `FilteredSyncSimulationTest` (several principals, access changes, a projection check
  after every sync and at quiescence; `:server:filteredSyncSimulation` runs 5,000 seeds), `NoninterferenceTest`
  (byte-identical feeds, push answers and nudges with and without hidden activity, for a guest, a restricted member and
  a link holder), `FastPathEquivalenceTest` (incremental index = `StateAccessTree` = reloaded index; cached visibility =
  from scratch; fast feed = filtered feed), `FilteredFeedTest`, `ServerFollowUpsTest`, `ClientAccessTest`,
  `DeviceGateTest`, core `AccessDisclosureTest`, `ReplicaAccessTest`.

#### Unconfirmed switches (M8.3)

The questions the user hasn't confirmed are single `const` switches in core `AccessDisclosure`, each set to what
reveals less:

| Switch | Value | Question |
|---|---|---|
| `CLOSURE_INCLUDES_EMBEDDED_INSTANCE_TYPES` | false | G22: embedded instances among visible values don't pull their type into a guest's closure |
| `DELETED_TYPES_COUNT` | false | G23: a deleted type's memberships and grants count for nothing |
| `LINKS_MAY_EDIT_SCHEMA` | false | G24: a link's type grant gives schema View at most |
| `CLOSURE_COUNTS_DELETED_SLOTS` | false | G25: only live view slots count for the closure and the saved views shown |
| `COMPLETE_MEANS_ADMIN` | true | M8.3: only Admins are `complete` (the flag never tells a member that something was hidden) |
| `SEND_DETACHED_ROOT_FLAG` | false | M8.3: a detached root reads like a top-level page; `pages.detached_root` not built |

The M8.1 deviations (A20 "As built in M8.1") change who may write, not what is disclosed; they stay as built.

## 5. Sharing

### A24. Links: conditions and audiences

```kotlin
data class Link(
    val id: LinkId,                         // UUIDv7, a handle (not secret)
    val workspaceId: WorkspaceId,
    val target: LinkTarget,                 // Page(pageId) | TypePages(typeId) | TypeTemplate(typeId, options) (A26)
    val audience: LinkAudience,             // Anyone | SignedIn | OrgMembers | Admins
    val passwordHash: String?,              // Argon2id PHC string (A1 parameters, the same semaphore)
    val expiresAt: Instant?,
    val createdBy: UserId, val createdAt: Instant,
    val status: LinkStatus,                 // Pending | Active | Revoked (A11's write order)
    val tokenHash: ByteArray,               // SHA-256 of the 32-byte token in https://<host>/s/<token>
)
```

- **Split storage, one source per fact** (A11): `links` in `accounts.db` holds the conditions (audience, password,
  expiry, status, token hash), because a token is looked up before its workspace is known; the **level** lives only
  in the workspace file, as the ACL entry `Link(id) → View | Edit` on the target page (or a type grant with
  `subject = Link(id)`). So access is resolved from one place, and the conditions decide whether the link subject is
  active (A13).
- **Audiences** (**proposed** (43)):
  - **Anyone**: no account; the visitor becomes an anonymous link principal (A25).
  - **SignedIn**: any active account on this server that has the link.
  - **OrgMembers**: members (Member or above) of the owning organization who have the link; not offered in personal
    workspaces. (Different from the `OrgMembers` subject, A13, which needs no link.)
  - **Admins**: the owner's administrators who have the link: organization Owners and Admins for an organization
    workspace, server admins for a personal one ("send this page to the admin").
  - An audience that isn't met reads exactly like an unknown token (one 404 page).
- **Levels:** View or Edit; Comment when comments exist; **never Full**, so a link can't change access or create
  links. A page link's entry also carries its **property access** (A16 "Property access per share", decided
  2026-11-21), set with the link (`CreateLinkRequest.propertyAccess`, `UpdateLinkRequest.propertyAccess`). Without a
  stored value it is the **audience's default** (decided by the user 2026-11-21): Anyone and Signed-in users `Hidden`,
  Members and Admins of <organization> `Read`, following later audience changes; an explicit value is kept (A16).
- **Conditions:** an optional **password** (unlocked once per session, A25), an optional **expiry** (checked at
  every resolve), **revocation** (immediate), and **Reset link** (a new token for the same link id; the old URL dies,
  the grant stays).
- **Who may create which link:** Full on the target page; `Anyone` only where the server setting "Allow public links",
  the organization's `allowPublicLinks` and the workspace's `linkAudiences` all allow it; guests never create `Anyone`
  links; type targets need workspace Admin (type grants, A13). At most **10 links per page** (**proposed** (44)), so a
  page can have, say, a public view link and a password-protected edit link.
- **Inheritance:** a link covers the subpages of its page like any grant; a subpage leaves it with an explicit
  `Link(id) → None` ("Exclude from link" in that subpage's share dialog).
- **Switching a setting off** (public links, an audience) deactivates the affected links at resolve time (A13) and
  revokes their anonymous sessions; switching it on again brings them back. Nothing is rewritten.
- **Lifetime:** a trashed target page makes the link resolve to nothing (the page is in the trash for its viewers
  too); restoring brings it back; `page.purge` deletes its links.
- **Revoked links** (decided 2026-12-02): a revoked link is kept **30 days** (`LinkLimits.REVOKED_RETENTION`) so it
  can be restored (the share dialog's Undo, the workspace links list's Restore, the admin panel); then
  `Accounts.maintenance` deletes it with its kept-link and unlock rows (`ShareLinks.purgeRevoked`). Its `Link(id)`
  entry stays in the workspace and resolves to nothing, as a purged page's links do. No schema change: `revoked_at`
  already exists.
- **Revoking:** those who may manage a link (above), and **always its creator**, even after losing Full on the page:
  revoking only takes access away. Restoring gives it back, so it needs the right to manage the link.
- **The workspace's links** (ui-share.md §7, decided 2026-12-02): `GET /api/v1/w/{id}/links/overview` →
  `WorkspaceLinksResponse(links, seesAll, you)`. Workspace Admins (organization Owners and Admins are implicit Admins,
  A30) get every page, type and template link of the workspace, revoked ones within the 30 days; Editors and Viewers
  only the links they created, even where they have Full on pages with other people's links; anyone who isn't a member
  (guests included) gets 404, so the answer never tells that the workspace exists; link holders never reach the route. The caller's own links come first, then the others,
  newest first. Each `LinkSummary` carries `targetTitle` (the page's title or the type's name, null where the caller
  can't see it), `mayManage` (false for a creator who lost Full: listed read-only, Revoke only) and `revokedAt`.

### A25. Link-holder web sessions

Opening `https://<host>/s/<token>` (server routes; every outcome but success is the same 404 page):

1. **Look up** the token hash; unknown, revoked, expired or target trashed → 404.
2. **Audience.** `Anyone` → go on. Otherwise a user session is needed: the browser cookie arrives because it is
   `SameSite=Lax` (A3). Signed out → the server stores the pending link in a short-lived `__Host-hiki_pending`
   cookie (sealed link id, 10 minutes) and redirects to `/login` (no token in the query string, so nothing to log);
   after sign-in the link continues. Signed in but not in the audience → 404.
3. **Password.** If the link has one and this session hasn't unlocked it: a server-rendered gate page (no JS, CSRF
   token, A4's per-IP and per-link throttle), `POST /s/<token>/unlock`, Argon2id check, then `link_unlocks(session_id,
   link_id)` and a new session id (A3).
4. **Principal.**
   - **Anonymous:** a `Link` session (A3) bound to this link; its principal's subjects are `{Link(id)}` only.
   - **Signed in:** no new session. The link is recorded in `kept_links(user_id, link_id)` and becomes one of the
     user's subjects while it stays active (**proposed** (45)); it appears in **Shared with me**, and the user's own
     apps get it too. The user can remove it there.
5. **Open the real app.** The server answers with the normal web app (`index.html`). The app calls
   `GET /api/v1/session`, learns `{kind, workspaceId, rootPageId, level}`, replaces the address with
   `/s/l/<linkId>` (`history.replaceState`, so the secret token leaves the address bar and history; reloading
   `/s/l/<id>` works while the session lasts), and opens in **scoped mode**: no workspace switcher or workspace tree;
   the link's pages as the tree, the root page open, the normal editor at the link's level (A16 for what an editor of
   values can do), presence (A28) and live updates (A27).

**Offline and local-first for link holders** (**proposed** (46)):

- **Anonymous:** an **OnDemand replica in memory** (A18), no OPFS file, nothing persisted on the visitor's machine.
  Edits go out at once through an in-memory outbox; while disconnected the app shows "Not connected. Changes will be
  lost if you close this tab" and warns on close. Reasons: a public computer must not keep a copy, there is no
  identity to bind a local database to, and the session can be revoked at any time.
- **Signed in:** the normal local-first app: a Full replica of what the user can see in that workspace (A27's one
  database per server and workspace), offline included, purged when access ends (A21).

**Anonymous editors** (**proposed** (47)): the session gets an ephemeral device id; operations record `authorId =
null` and `author_link_id` in the log; history and presence show "Visitor", or a name the visitor typed when
asked "Your name (shown to others)" (unverified, stored in the session only).

**Revocation is immediate:** revoking the link, changing its password, audience or expiry, or switching public links
off marks it in `accounts.db` (new requests refuse), revokes its anonymous sessions and **closes their sockets**
(A27); the writer removes the entry, so signed-in holders' feeds remove the scopes and their open pages get `access
lost` (A21).

**Rate limits:** `/s/*` 60 requests per minute per IP; anonymous pushes 120 operations per minute per session and
1,000 per link (A35). Anonymous writes count against the workspace quota.

**Server-rendered fallback** (**proposed** (48)): no content rendering. The `/s/<token>` response is the app shell; for
`Anyone` links whose creator ticked "Show a preview in chats", the shell carries the page title as `<title>` and
`og:title` (nothing else), for link previews. Every link response sends `X-Robots-Tag: noindex, nofollow`. Pages meant
for search engines are **published** instead (G9, [publish.md](publish.md)): the server generates static HTML from a
snapshot with `core`'s `SiteExport`. Links never use it, so a link always shows the live page in the app.

### A26. The share dialog; type shares

**The page share dialog** (needs a mockup) shows "who has access", which is exactly the union A13 computes:

- Rows: **Workspace members** (their role levels, with a cap selector: "Members can view / No access"), "Admins of
  <workspace> always have full access" (not editable), **Everyone in <organization>** (the `OrgMembers` subject),
  each **person** with a level (Full / Edit / View; Comment later; Remove), groups later, and each **link** (audience,
  level, password set, expiry, Copy link, Reset link, Revoke).
- Inherited rows say "From <parent page>" ("From a parent page" if the caller can't see that parent). Changing an
  inherited row creates an explicit entry on this page; "Restore inherited" removes it.
- **Add people** by exact username, or from the members of the caller's organizations and workspaces
  (`GET /api/v1/users/lookup?username=` answers a display name or 404, rate limited; no prefix search of all users;
  **proposed** (49)). Adding someone outside the organization makes them a guest (A8) where allowed.
- Notes: "People you share with also see the definitions of the types these pages use" (A16); **View as** (A23).
- Callers without Full see their own level and the list of people (not the links), read-only.
- Every change is an access command (A13), effective at once; the share dialog of a subpage shows the result.
- With the notifier (A6), adding a person writes an in-app notification and the page appears in their **Shared with
  me**.

**Type shares** (VISION: "Share" on a type asks what to share):

1. **Its pages** (the published-database-view case): a type grant (A13) with a pages facet View or Edit, to people,
   to `OrgMembers`, or to a **type link** (`LinkTarget.TypePages`). The scoped app opens on the type's default
   database view over the items the link sees. Values of other types on those pages are visible as page content, so
   the dialog warns "Shows the whole pages, including properties of other types" (a per-property filter would be a
   new kind of partial page and is not designed; G10). Needs workspace Admin.
2. **Its definition as a template** (unchanged in substance from the first version): `LinkTarget.TypeTemplate`,
   `GET /api/v1/templates/{linkId}` returns a bundle `{formatVersion, types: [definitions with properties, formulas,
   defaults, choices, subproperties, preview names], descriptionBlocks, savedViews, dependsOn}` to anyone in the
   link's audience; nothing live. The recipient's app imports it as ordinary operations with new ids through the
   pure planner `planImportTemplate(bundle, view, nameChoices)` into a workspace where they may edit the schema; name
   collisions ask ("Book" exists: Import as "Book 2"); one undo group (**proposed** (50)). Dependencies ("Also share
   Subject and Deadline?") as before. Built 2026-11-24: the import is planned and pushed by the server
   (`TemplateImports`); `description` and self-contained `savedViews` travel per `TemplateOptions` (see "Template
   follow-ups" in M8.5's build notes).

## 6. Socket, presence, real-time readiness

### A27. One multiplexed socket with subscriptions

- **Paths:** sync moves under the workspace: `POST /api/v1/w/{workspaceId}/operations`, `GET …/feed`, `GET
  …/pages/{pageId}/history`. The old `/api/v1/operations` and `/api/v1/snapshot` remain only on a local-mode server
  (A36), mapped to its single workspace through the same code (**proposed** (51)).
- **One WebSocket per client and server**, `WS /api/v1/sync` (one per tab on the web):
  - client → server: `{"subscribe":{"workspaces":[…]}}` (feed notifications; ids without any visible scope are left
    out silently, never an error that confirms existence); `{"open":{"workspaceId","pageId"}}` and `{"close":…}`
    (**page subscriptions**, authorized with `resolveAccess ≥ View` at that moment; at most 8 open per socket);
    `{"presence":…}` (A28); `{"hello":…}` and `{"op":…}` (RTC R3 pushes, A29, built 2026-11-24).
  - server → client: `{"feed":{"workspaceId"}}` (A18, no sequence), `{"presence":…}`, `{"access":{"workspaceId",
    "pageId"?, "status":"lost"|"changed"}}` (A21), `{"session":"revoked"}` then close; `{"hello"}`, `{"ack"}`,
    `{"live":{"workspaceId","pageId","operation"}}` and `{"liveOff":{}}` (RTC R3, docs/rtc.md "Built: R3").
  - **Every inbound message is authorized** against the current access snapshot, and every access change re-checks
    the socket's subscriptions (A21). Nothing is authorized once at connect time and trusted afterwards.
  - The registry is keyed by session (revocation closes, A3) and by `(workspace, page)` (presence, relay).
  - Limits: 20 inbound messages per 10 s, a subscribe message ≤ 100 ids; sockets: 16 per session, 64 per user,
    server-wide cap (A35). `{"op"}` frames (RTC R3) have their own budget: 30 a second (more closes), and the HTTP
    push's checks (`PushAdmission`); batches of only text deltas take a live text budget of 1,500 a minute per session.
- **`authorId`** (operations.md §1.1, reserved for this) is set by the server from the session's user on every
  accepted operation; link sessions set `author_link_id` (A25). Conflict copies carry the author whose edit caused them.
- **Client storage: one local database per (server, workspace)** (**proposed** (52)): `client-<serverKey>-<workspaceId>.db`
  on desktop and Android, one OPFS file per workspace on the web. Each has its own device row, outbox, cursor and
  purge-by-delete; a guest's database holds only its visible subset. The app keeps a small `accounts` registry
  (servers, signed-in user, workspaces and organizations, last opened) in its settings store. Search, the D4 engine,
  undo and the trash are per open workspace.

### A28. Presence

- **Client → server:** `{"presence":{"workspaceId","pageId"|null}}` when the open page changes or the window is hidden,
  plus a heartbeat every 25 s while visible; at most 1 per second. It requires an open page subscription (A27).
- **Server:** in memory only, `workspaceId → pageId → {sessionId → (principal, lastSeen)}`; entries expire after 60 s
  or when the socket closes; nothing is persisted or logged.
- **Server → client:** `{"presence":{"workspaceId","pageId","viewers":[{"id","displayName","colorIndex"}]}}` for the
  pages the client has open, on change, conflated per second. `id` is the user id, or an opaque per-session id for
  link guests.
- **Privacy** (**accepted** (53)): presence on a page is sent only to principals who can view that page **now**
  (checked per message and on every access change); the user's own other devices are left out; "Show others when I'm
  on a page" (default on) hides oneself one-sidedly; link guests appear as "Visitor" or their typed name. Open
  page only in M8; sidebar dots later.
- Per session, not per user, because RTC adds a block and a selection to the same message (A29).
- **Built (M8.9):** core `SocketProtocol.kt` (`SocketPresenceList`, `PresenceViewer {id, displayName, colorIndex,
  guest?}`, `PresenceTiming`, `PresenceColors` (8, FNV-1a of the id), `linkGuestName`); server `PresenceRegistry.kt`
  (the `PresenceHooks` implementation). Kept **per socket** (one page in view each; a session's tabs are separate),
  listed per person (one user on several sockets once). Recipients are the sockets holding the page subscription,
  announced or not (hiding is one-sided); viewers are sockets that announced the page while holding it. A flush once a
  second sends each recipient its list when it changed; the message is made by the recipient's `DeviceGate`
  (`presence(…)`, null unless the page is visible at the current snapshot) and lists only viewers whose own gate admits
  the page now, so a revoke, block, group removal or link revocation acts in the next flush even before the socket's
  re-check drops the subscription (which then removes it for good). Own devices: the same user, or for a link guest
  the same link session. Link guests get a random id per link session (forgotten with their last socket), never the
  link's or session's id; their name is "Visitor" or "Lukas (visitor)" (G-SH4, read from the session, refreshed
  with heartbeats). Faster messages than one per second only move the socket's page (latest wins); names are read at
  most once per heartbeat. A user's hidden set (GR5) is part of their visibility, so a hidden page carries no presence
  for them; hiding a workspace changes nothing else. Tests: `PresenceRegistryTest` (incl. 200 random histories
  against a model), `PresenceSocketTest` (local mode: hiding, block, revoke), `PresenceLeakTest` (hosted: a link
  guest, a page outside the link, revocation). **Client:** storage `SyncSocketHub.announce(page?)` (sent only with
  the page's subscription, paced to one per second, heartbeats every 25 s, re-sent after a reconnect, `pageId` null once
  when withdrawn) and `viewers` / `viewersOf(workspace, page)` (cleared on close, loss and disconnect); app
  `SessionSync.showPage(pageId?, announce)` (one page subscription for the page in view; a `lost` before the first
  `opened`, e.g. a page not pushed yet, is retried, not reported) and `viewersOf(pageId)`; `AppShell` announces while
  `AppVisibility` (web: `visibilitychange`) and Settings → Editing → "Show others when I'm on a page" (per account, on)
  allow; desktop (a minimized window) and Android (`onStop` / `onStart`) report it too. **UI:** the facepile
  (ui-presence.md alternative A, approved 2026-11-18) in `app/.../presence/`: `facepileModel` and `PresenceFacepile`.
- **Carets (RTC R4, 2026-11-24; rtc.md §5, ui-rtc-carets.md).** A presence message may carry the socket's caret
  (character ids with a side, never offsets); it lives on the socket's announcement in memory and is relayed as
  `{"carets":…}` under exactly this gate: made by the recipient's `DeviceGate` (null unless the page is visible now),
  listing only carets of viewers whose own gate admits the page now, never the recipient's own devices, nothing of a
  socket that withdrew (hidden users send and show no caret; their edits still arrive). Session ids are random per
  socket. Carets of a changed page go out within 100 ms; the 1 s flush re-checks every page, so a revoke, block or link
  revocation drops a caret like the viewer. Caret frames have their own budget (`SocketLimits.CARET_BURST`) before the
  control limit. Tests: `PresenceRegistryTest` (permitted viewers per session, own devices, hiding, revoke, conflation,
  malformed carets, the budget), `PresenceLeakTest.caretsReachOnlyViewersOfThePageAndRevocationRemovesThem` (hosted,
  a link guest; no block id of a page outside the link leaks).

### A29. RTC readiness

The user's rule: nothing chosen now may get in the way of real-time co-editing. Each choice, checked:

| Choice | Why it doesn't block RTC | What RTC adds later |
|---|---|---|
| One writer and one total order per workspace (A11, A18) | RTC edits are operations like any other; the writer already commits pushes in groups. Authorization needs only the access snapshot, not the commit, so live relay can even happen right after the check if commit latency matters. | A throughput target (≈ 500 small operations per second per workspace on the VPS) measured with the RTC prototype; relay-before-commit if needed. |
| Authorization of every operation on the server by footprint (A19) | A text delta is one more kind with footprint "Edit on the page of the block" (A20). **Built in R2** (2026-11-24): the footprint as in A20. | The relay flag (R3). |
| Row feed for durable sync (A18) | The feed is the catch-up and offline path; the live path is separate (below). CRDT text state lives in the block row, so a reconnecting client gets merged text from rows. **Built in R2**: `Block.textState` (`blocks.text_state`, client schema 15, server schema 16); feed rows still overwrite (the join comes with R3); the header carries `feedCompatibleSince`. **R3:** live text joins older feed rows (`LiveJournal`). | — |
| Page subscriptions over one multiplexed socket (A27) | They are RTC's channel: per page, authorized, dropped at once on access loss. | **Built in R3:** `{"hello"}` handshake, `{"op"}` batches acknowledged with the HTTP push's results, `{"live"}` relay, `{"liveOff"}`. |
| **Live relay rule** | A committed operation is relayed **as an operation** to the subscribers of page P only if its kind is marked `relayable` (page-local kinds: `block.textDelta`, `block.create`/`delete`/`restore`/`move` within P), its footprint touches P only, and the subscriber can view P. Everything else reaches subscribers as a `feed` nudge. A page-local operation contains only P's content, so relaying it reveals nothing the feed wouldn't. **Built in R3** (2026-11-24, `LiveRelayRule`, `SyncSockets.relay`): the footprint's needs must all be page needs on P and every written row a block of P in P's scope, with nothing appended for it; `block.editText` is not relayed (its diff ids depend on where it applies, rtc.md "Built: R3"); each recipient's `DeviceGate` at the commit's snapshot; never back to the pushing socket; sockets that got a commit's rows live get a lazy nudge (2 s quiet, at most 10 s); kill switch `HIKI_RTC_LIVE=off` / admin "Live editing". | — |
| Presence per (session, page) (A28) | Already per session and per page. | `blockId` and a selection range; awareness throttling. |
| Row-local versions, sealed cursors, no sequences on the wire (A18) | Live operations carry no sequence either; per-page order is the commit order of the relay. | — |
| Access commands outside the operation log (A13) | A revoke drops subscriptions at once; live operations stop with it. | — |
| Closed-world evaluation on the device (A23) | Independent of how text arrives. | — |
| Link principals and in-memory OnDemand replicas (A25) | Same socket, same subscriptions, same relay. | — |
| Conflict copies (operations.md §6.5) | Stay for non-text fields and for non-CRDT clients. | Unnecessary for CRDT text blocks. |

**What RTC will need** (none of it changes the permission or feed layers): a text CRDT inside block text (a sequence
CRDT such as Fugue or RGA, or a Yjs-compatible encoding), deterministic merge in `applyOperation` on the server and the
clients, a `block.textDelta` kind (OPS bump), local undo of one's own deltas, socket pushes for low latency, cursor and
selection presence, and CRDT garbage collection during compaction.

**Verdict:** no M8 choice blocks RTC. The one thing to keep true while building M8: **no client code may assume that
it sees other devices' operations** (A22, G5); RTC adds live operations only for page-local, relayable kinds.

## 7. Administration

### A30. Admin roles; who reads content

| Role | Administers | Reads content |
|---|---|---|
| **Server admin** | the server: accounts, sessions, organizations (create, delete, owners), the workspace registry (metadata), backups, settings, audit | **No** (**proposed** (54)): not through the panel or the API. A server admin who needs to read a page needs a grant like anyone else. |
| **Organization Owner / Admin** | its organization: members, guests, workspaces, settings, links | **Yes, every organization workspace** (implicit workspace Admin). **Never personal workspaces**, not even of the organization's members. |
| **Workspace Admin** (incl. the owner of a personal workspace) | its workspace: members, roles, settings, schema, type grants | Yes, all of it (can't be restricted, A13) |

- **Why organization admins read** (the rethink of "admins don't read content"): an organization workspace is the
  organization's knowledge, not a person's. Its admins must be able to hand it over when people leave, clean up
  restricted pages, and answer for what is shared publicly; a boundary they can lift by adding themselves would be
  theatre. Privacy from them is what personal workspaces are for. It is **visible**: member lists show "Admins via
  <organization>: …", and an organization admin's first feed of a workspace where they aren't a direct member writes
  an audit event (`org.adminAccess`).
- **Why server admins don't:** a server admin runs infrastructure for possibly unrelated organizations. The panel
  shows names, sizes, counts and ids, never titles or text. This is a policy, not a security boundary: root on the VPS
  can read the files (A35; encryption at rest later, G11).

### A31. The server admin panel `/admin` (built in M8.8, see "Built in M8.8")

Server-rendered like the login page: HTML forms that work on their own, plus **one first-party script** (decided below),
CSP `default-src 'none'; script-src 'sha256-<hash of /admin/admin.js>'; style-src 'self'; form-action 'self';
frame-ancestors 'none'`, `Cache-Control: no-store`; server admins only, everyone else 404.

**Design (the user, 2026-11-16):** served HTML from the server, but with **the same design as the app**: Material 3
Expressive, Inter, the app's colour tokens (light/dark), a desktop-settings layout with a sidebar of grouped areas
(connected list) and the content in a raised container, overlay scrollbars that take no space. Spec:
[ui-admin.md](ui-admin.md), approved 2026-11-16; reference `Protiki/admin/admin.html` (it also shows the organization scope of A32 in the same frame). **Decided (the user,
2026-11-16):** one first-party script, a static file served by the Hiki server under `/admin/`, allowed by its hash; no
inline or third-party scripts and no `eval`. It drives menus, dialogs, overlay scrollbars and filtering; every action
still works as a form post without it, and the server checks CSRF, re-authentication and permissions on every request.

| Page | Shows | Actions |
|---|---|---|
| `/admin` | version, uptime, RSS, open workspaces, live replicas, sockets, sessions, disk free, database sizes, last backup, warnings (admins without 2FA, no backup for 7 days, disk < 10 %) | — |
| `/admin/users` | username, display name, role, status, 2FA, last sign-in, personal workspaces, organizations | create (setup link), disable/enable, make/remove admin, delete (re-auth; personal workspaces deleted after retention or transferred first), reset link, reset 2FA |
| `/admin/invites`, `/admin/signup` | open invites; the sign-up switch, approval mode, pending accounts | create, revoke; switch, approve, reject |
| `/admin/sessions` | all sessions: user or link id, kind, device, created, last seen (coarse IP) | revoke one, revoke all of a user or a link |
| `/admin/organizations` | name, owners, member and guest counts, workspaces, storage | create (assign an owner), add an owner (recovery when all owners are gone), delete (re-auth) |
| `/admin/workspaces` | name, owner (user or organization), members, storage, last activity, deleted | move between organizations, delete (soft), restore, purge now (re-auth) |
| `/admin/links` | active links per workspace: audience, level, password yes/no, expiry, creator (no titles) | revoke one, revoke all public links of a workspace |
| `/admin/backups` | backups, sizes, contents | create, download, restore (A33), delete, schedule |
| `/admin/settings` | allow public links, users may create organizations, admins of organizations and workspaces may invite, require 2FA (later), quotas, caps | change |
| `/admin/logs`, `/admin/audit` | the last 1,000 log lines (never content); the audit log with filters | — |

- **CSRF:** a per-session synchronizer token in every form, plus the `Origin` check on every POST; GET never changes
  anything.
- **Re-authentication** (**proposed** (55)) for dangerous actions (delete user, organization or workspace, make admin,
  reset 2FA, reset link, restore or download a backup, settings, purge): `recentAuthAt` within 10 minutes, else an
  interstitial asks for the password and, if enrolled, a TOTP code, then continues the action.
- **The last server admin** can't be demoted, disabled or deleted. Every action writes an audit event before its
  response.

### A32. Organization administration (in the app)

Organization admins manage content-adjacent things and use the app daily, so their screens are **app screens over the
JSON API** (needs mockups), not more server-rendered pages (**proposed** (56)):

- **Members:** role changes, remove, invite (by username or invite link, A5).
- **Guests:** every guest with the number of pages they can access and from which workspaces; remove (deletes all
  their grants in the organization in one access command per workspace).
- **Workspaces:** create, rename, `orgAccess`, join role, delete (re-auth), move a personal workspace in (A9).
- **Settings:** `allowGuests`, `allowPublicLinks`, `membersMayCreateWorkspaces`; later required 2FA, groups, SSO.
- **Links:** every active link in the organization's workspaces, with page titles (organization admins can read
  them), audience, level, creator, expiry; revoke.
- **Audit:** the organization's events (A34).
- **Dangerous actions** answer `reauthRequired`; the app opens `/reauth` in the browser (desktop/Android) or the
  same page in the web app, then retries.

### A33. Backups (simple and built in; decided 2026-11-16; built in M8.8, see "Built in M8.8")

The user wants backups that need no thought and no command line. Everything below is in the server binary and
reachable from `/admin/backups`; the CLI offers the same commands for scripting only.

- **On by default:** the first-run setup turns on daily backups at 03:00 (keep 7 daily and 4 weekly, adjustable on
  the page). Nothing to configure. A failed or missing backup (none for 2 days) shows as a warning on `/admin`.
- **Create:** for each workspace file and `accounts.db`, `VACUUM INTO` a new file inside one read transaction
  (consistent, compacted, no pause for writers) into `backups/<UTC timestamp>/` with a `manifest.json` (versions,
  workspace ids and names, sizes, SHA-256). "Back up now" is one button. `server-secret.key` is included only if the
  admin ticks "Include the server key" (without it, TOTP secrets and cursors can't be opened on another machine: users
  re-enrol 2FA and devices do a full diff).
- **Download:** one `.tar` per backup, streamed; re-authentication and an audit event. Workspace admins can also
  export their own workspace from the app (the same format, one workspace).
- **Restore, one workspace or everything, from the panel:** pick a backup (on the server or **uploaded** as a `.tar`),
  pick "this workspace" or "the whole server", confirm with re-authentication.
  - **Uploads are validated before anything is replaced:** size cap, manifest and SHA-256 check, each SQLite file
    opened read-only in a scratch directory with `trusted_schema = OFF`, `PRAGMA quick_check`, and a schema-version
    check (older versions are migrated on the copy; newer ones are refused with "made by a newer Hiki").
  - **One workspace:** the workspace is closed for writes for the few seconds of the swap, then reopened.
  - **The whole server** (`accounts.db` too): the server enters maintenance mode (sockets closed with "restoring",
    requests answered 503), swaps all files, reopens, and leaves maintenance mode. No restart by hand. The admin's
    own session survives only if it exists in the restored `accounts.db`; otherwise the panel says "Sign in again".
  - **An automatic safety backup** of what is being replaced is taken first, so a restore can itself be undone from
    the same page.
- **Clients go through "Use the server's workspace?"** (ui-sync.md) instead of silently going back in time. The
  restore bumps the workspace's **incarnation** (in `meta`, sealed into every cursor, A18), so the id stays the same.
  A cursor of an older incarnation gets a feed with `reset: true`; the app asks, then replaces its confirmed rows with
  the restored state and pushes its outbox (operations on pages the backup lacks are refused and kept as the user's
  text). Keeping the id keeps links and memberships valid: links created after the backup have no ACL entry in the
  restored file and are inactive; links revoked since stay revoked (`accounts.db`), unless the whole server was
  restored.
- **Encryption of backups at rest:** later (G11); the panel says backups contain everything, including password
  hashes.

### A34. Audit log

- `audit_events(id, at, actor_user_id?, actor_session_id?, actor_kind (user|link|admin|org_admin|cli|system), ip_coarse,
  org_id?, workspace_id?, action, target_kind, target_id, detail_json)` in `accounts.db`, append-only for the server
  code, kept 1 year and also written to stdout (**proposed** (60)).
- **Actions:** sign-in success and failure, 2FA enrol/disable/reset, recovery code used, password changed, reset link
  created/used, sessions created/rotated/revoked/theft suspected, invites, users, sign-up switch, organizations
  (created, deleted, roles), workspaces (created, renamed, deleted, restored, moved, settings), members and roles,
  **access commands** (entry set or removed, type grants), **links** (created, changed, reset, revoked, unlock
  failures beyond the throttle), `org.adminAccess`, backups, settings, **cross-workspace moves**
  (`page.movedOut` in the source and `page.movedIn` in the target, `page.copiedIn` for a copy, each with the move id
  and the other workspace's id; [move-across-workspaces.md](move-across-workspaces.md) §5.4).
- **Never in `detail_json`:** passwords, tokens, codes, cursors, page titles or text (ids only). The organization's
  audit view in the app resolves page ids to titles **on the admin's device**, from its own replica.
- Server admins see everything on `/admin/audit`; organization admins see their organization's events (A32);
  workspace Admins see their workspace's access events in the share dialog's history (later, G12).

## 7a. Groups (decided 2026-11-17)

> Status: **design approved by the user 2026-11-17** ("Groups looks good"); GR-M1, GR-M2, GR-M3 and the server and core parts of GR-M5 to GR-M7 built in M8.7 (see
> "Built in M8.7 (groups)"), the rest in HANDOFF.md of that branch. The concept is the user's
> (handwritten notes and answers, 2026-11-17); the details marked **proposed (GR-n)** and the open questions of GR12 were
> **all accepted as recommended** with the approval, and the person-level "No access" beating groups was answered
> "yes" (GR12 question 6, GR13 step 4), so GR13's rule is decided as written. Screens: [ui-groups.md](ui-groups.md)
> (approved), reference `Protiki/groups/groups.html` (frozen), mockup `mockups/groups.html`. Items **GR1–GR13** are shared with that spec (GR13, blocks, added in round 1 the same day). This
> replaces "groups later" in A8, A10 and A13 (the `Subject.Group` placeholder stays as written: no ACL migration).

**The user's decisions:**

1. **A group is a list of users whose access can be managed as a collective.**
2. **Two levels.** **Organization groups** are created and managed by the organization's Owners and Admins and by
   **per-group managers**; everyone in the organization can use them when sharing. **Workspace groups** are created by
   the workspace's owner or Admins and exist only in that workspace ("a workspace owner is probably not an admin… wants to
   manage access to the workspace"). An organization admin can **promote** a workspace group to an organization group.
   The organization setting **"Members may create organization groups"** is off by default. Workspace owners **use**
   organization groups but don't create or edit them.
3. **No confusion:** the people picker and the rows label groups with their scope ("Engineering · Ontic", "Reviewers ·
   this workspace") and can filter by kind.
4. **Workspace-level management is in the app** (Settings → Workspace → Members & Groups), not on the admin website, which
   stays for server and organization admins. Organization settings move into the app later (A32), not now.
5. **Membership:** added by managers; through **invite links** at both levels (organization links set the organization
   role, organization groups and optionally workspaces; workspace links set joining the workspace, workspace groups and a
   role; both have a **maximum number of uses**, an expiry, a list of who joined, and revocation); later **SSO group claims
   and SCIM**, whose groups are read-only in Hiki (only the seam now).
6. **Access:** a group is a subject everywhere a person is: page entries with inheritance and overrides, workspace
   membership with a role ("Engineering → Editor"), and type grants. **The highest level wins** across a person's routes.
7. **Consent:** granting a group access sends **no per-person invitation**. A workspace reached through a group appears
   with a **New** mark and a notice and can be **hidden** in one click (it stays hidden, syncs nothing, the group
   membership is untouched, and Browse workspaces brings it back). Pages shared through a group land in **Shared with
   me** and can be hidden the same way. Nobody is forced in, and someone who declined can return without an admin.
8. **Revoke means block** (round 1, 2026-11-17): "even if their groups grant them access, I tell that specific person to
   get out of here." A **block** is an explicit deny on a person that beats every grant: groups, organization roles,
   "Everyone in…", links they hold, page grants. An **organization admin** blocks from the whole organization; a
   **workspace owner or admin** from that workspace. Owners can't be blocked; workspace admins can't block organization
   admins; the last-owner rule holds. Blocked people are listed with who and when, with Unblock; their group memberships
   stay but have no effect there. Access ends at once, it is audited, and invite links and Browse refuse them. Members
   lists and the Why view let an admin add someone to groups, change their direct role or block them (GR13).
9. Related organization decisions of the same day (guests see the organization's name; a non-member added to an
   organization workspace becomes a guest, with an option to add them to the organization; page-access changes go to the
   organization's audit log; New workspace picks Open, Closed or Private) are built separately; groups rely on them
   where noted.

### GR1. Data model

```kotlin
data class Group(
    val id: GroupId,                 // UUIDv7; the id of Subject.Group in every ACL entry and type grant, kept on promotion
    val scope: GroupScope,           // Org(orgId) | Workspace(workspaceId)
    val name: String,                // 1–60 chars, unique per scope (case-insensitive, NFC), GR11
    val description: String?,        // ≤ 200, optional
    val createdBy: UserId?, val createdAt: Instant,
    val sso: SsoGroupLink?,          // null: managed in Hiki; else name and members are read-only (GR8)
    val promotedFrom: WorkspaceId?,  // set by promotion, for the audit trail
)
sealed interface GroupScope { data class Org(val orgId: OrgId) : GroupScope; data class Workspace(val workspaceId: WorkspaceId) : GroupScope }
data class GroupMember(val groupId: GroupId, val userId: UserId, val source: MemberSource /* Manual | InviteLink(linkId) | Sso */, val addedBy: UserId?, val addedAt: Instant)
data class GroupManager(val groupId: GroupId, val userId: UserId, val addedBy: UserId?, val addedAt: Instant)
data class SsoGroupLink(val providerId: String, val externalId: String, val via: SsoVia /* Claim | Scim */, val syncedAt: Instant?)
```

- **Where it lives** (**proposed (GR-1)**): every group, both scopes, in **`accounts.db`**, like organization roles: a
  group spans workspaces (organization groups) or must survive promotion with the same id (workspace groups), and group
  membership is looked up per principal before a workspace is known (the picker, `GET /workspaces`). The workspace file
  stays the authority for **what a group reaches there**: its entries (`access_entries` with `subject_kind = 'group'`,
  already allowed), its type grants, and its **workspace role** in a new table `access_group_members(group_id, role,
  added_by, added_at)` written only by the writer (A11). So a group's **membership** changes like an organization role
  (an event into the writers, GR3) and its **reach** changes like any access command.
- **No nesting:** groups contain users, never groups (**proposed (GR-2)**: resolution stays one level; SCIM nested groups
  are flattened by the provider or refused).
- **Who can be in a group** (**proposed (GR-3)**):
  - an **organization group** holds members of the organization (Member, Admin, Owner), never guests; leaving or being
    removed from the organization removes the user from its groups in the same transaction (audited
    `group.memberRemoved` with `reason: orgLeft`);
  - a **workspace group** holds anyone the workspace may share with: its members, and, where guests are allowed, other
    users of the server, who then become guests of whatever the group reaches (Family in "Jan's notes"; Anna in
    Reviewers). In an organization workspace, a group's **workspace role** counts only for organization members (A9's
    `notInOrganization` rule); others in the group get only its page and type grants.
- **Organization setting:** `OrgSettings.membersMayCreateGroups: Boolean = false`.
- **Invite links** (both scopes) and their uses: GR6. **Per-user hidden and seen state:** GR5.

```sql
-- accounts.db 4 (migration 3 → 4; M8.5 took version 3 for share links, so groups are 4: built in M8.7)
CREATE TABLE groups(id TEXT PRIMARY KEY, scope_kind TEXT NOT NULL,           -- org | workspace
  scope_id TEXT NOT NULL, name TEXT NOT NULL, name_key TEXT NOT NULL, description TEXT, created_by TEXT,
  created_at INTEGER NOT NULL, sso_provider_id TEXT, sso_external_id TEXT, sso_via TEXT, sso_synced_at INTEGER,
  promoted_from TEXT);
CREATE UNIQUE INDEX groups_name ON groups(scope_kind, scope_id, name_key);
CREATE UNIQUE INDEX groups_sso ON groups(sso_provider_id, sso_external_id) WHERE sso_provider_id IS NOT NULL;
CREATE TABLE group_members(group_id TEXT NOT NULL REFERENCES groups(id) ON DELETE CASCADE,
  user_id TEXT NOT NULL REFERENCES users(id), source TEXT NOT NULL, source_id TEXT, added_by TEXT,
  added_at INTEGER NOT NULL, PRIMARY KEY(group_id, user_id));
CREATE INDEX group_members_user ON group_members(user_id);
CREATE TABLE group_managers(group_id TEXT NOT NULL REFERENCES groups(id) ON DELETE CASCADE,
  user_id TEXT NOT NULL REFERENCES users(id), added_by TEXT, added_at INTEGER NOT NULL, PRIMARY KEY(group_id, user_id));
CREATE TABLE invite_links(id TEXT PRIMARY KEY, scope_kind TEXT NOT NULL, scope_id TEXT NOT NULL,   -- org | workspace
  token_hash BLOB NOT NULL UNIQUE, token_sealed BLOB NOT NULL,       -- sealed as G-SH1: copy any time, Admins only
  payload_json TEXT NOT NULL, max_uses INTEGER NOT NULL CHECK(max_uses BETWEEN 1 AND 1000),
  use_count INTEGER NOT NULL DEFAULT 0, allow_new_accounts INTEGER NOT NULL DEFAULT 0, expires_at INTEGER NOT NULL,
  created_by TEXT NOT NULL, created_at INTEGER NOT NULL, revoked_at INTEGER, revoked_by TEXT);
CREATE INDEX invite_links_scope ON invite_links(scope_kind, scope_id);
CREATE TABLE invite_link_uses(link_id TEXT NOT NULL REFERENCES invite_links(id), user_id TEXT NOT NULL,
  used_at INTEGER NOT NULL, new_account INTEGER NOT NULL, state TEXT NOT NULL,   -- reserved | applied | partDropped
  applied_json TEXT, PRIMARY KEY(link_id, user_id));
CREATE TABLE user_hidden(user_id TEXT NOT NULL, kind TEXT NOT NULL,              -- workspace | page
  workspace_id TEXT NOT NULL, page_id TEXT NOT NULL DEFAULT '', hidden_at INTEGER NOT NULL,
  PRIMARY KEY(user_id, kind, workspace_id, page_id));
CREATE TABLE user_seen(user_id TEXT NOT NULL, kind TEXT NOT NULL, workspace_id TEXT NOT NULL,
  page_id TEXT NOT NULL DEFAULT '', seen_at INTEGER NOT NULL, PRIMARY KEY(user_id, kind, workspace_id, page_id));
CREATE TABLE org_blocks(org_id TEXT NOT NULL REFERENCES organizations(id), user_id TEXT NOT NULL REFERENCES users(id),
  blocked_by TEXT NOT NULL, blocked_at INTEGER NOT NULL, note TEXT, PRIMARY KEY(org_id, user_id));   -- GR13
-- workspace files, server schema 12 (built in M8.7)
CREATE TABLE access_group_members(group_id TEXT PRIMARY KEY, role TEXT NOT NULL, added_by TEXT, added_at INTEGER NOT NULL);
CREATE TABLE access_blocks(user_id TEXT PRIMARY KEY, blocked_by TEXT NOT NULL, blocked_at INTEGER NOT NULL, note TEXT);  -- GR13
```

The migration marks every existing workspace and Shared-with-me page as seen (`user_seen`), so nothing turns "New".

### GR2. Permission resolution

- **Subjects** (A13, unchanged code): `Subject.Group(groupId)` in `PrincipalFacts.subjects` for every group the user is
  a member of **and that is usable in this workspace**: the workspace's own groups, and, in an organization workspace,
  the owning organization's groups (**reversed 2026-11-19, "Decided" 16: usable for page shares in personal
  workspaces**; the original rule: **proposed (GR-4)**: organization groups are not usable in personal workspaces or in
  other organizations' workspaces; a personal workspace uses its own groups, such as Family). An entry or grant naming a
  group that isn't usable there is refused `notFound` (it reads like an unknown subject).
- **Membership** (M8.6 `resolveMembership`): gains `groupRoles: Set<WorkspaceRole>` (the `access_group_members` roles of
  the user's usable groups). The workspace role is the **highest** of the stored role, the group roles and the implicit
  Admin; `MembershipSource` gains `Group(groupIds)`; in an organization workspace group roles count only while the user
  is an organization member (as stored rows). A member only through a group is a member (`WorkspaceMembers` subject,
  baseline, the members cap, A13) and appears in members lists with the source (G-GR1).
- **`resolveAccess` itself doesn't change:** a group is one more subject; nearest explicit entry per subject, union over
  subjects, Admins never capped. `Group(g) → None` on a subpage restricts only that route, never a person's own grant or
  another group's (the A13 rule, now with more routes). `explainAccess` gains the reason `ViaGroup(groupId, entry)`.
- **`AccessPolicy`:** `canManageGroup(g)` (managers; Owners and Admins of the organization for organization groups;
  Admins of the workspace for workspace groups; never for SSO groups' name and members), `canCreateGroup(scope)`,
  `canDeleteGroup(g)` (the scope's admins only, **proposed (GR-5)**), `canUseGroup(g, workspace)`. Giving a group a
  workspace role or a type grant needs workspace Admin (as for people); sharing a page with it needs Full on the page.
- **Managers grant what they can't see:** adding someone to a group gives them what the group reaches, including pages
  the manager can't see. That is what managing a collective means (as in Google Groups and Notion); the group's page
  shows "And places you can't see" to such managers (GR7), and every change is audited (GR8).
- **Removal cuts access at once:** a membership change (add, remove, group deleted, user left the organization, SSO sync)
  commits in `accounts.db`, updates the in-memory `GroupRoster` (as `OrgRoster`, no query on the sync threads) and sends
  **`GroupsChanged(groupIds)`** into the writer queue of every **open** workspace where those groups are usable; each
  writer runs `refreshPrincipals()` between operations (as `OrgRolesChanged`), publishes a fresh snapshot, nudges exactly
  the replicas whose visibility changed, and sends `lost` for open pages (A21). Closed workspaces read the roster when
  they open. The change takes effect **at a place in each workspace's order**, like organization roles: a push already
  queued before the event is judged with the old facts; anything after it, with the new. Sessions are not revoked.
- **Delete a group:** first one access command per workspace removes its entries, type grants and
  `access_group_members` row (as guest removal, M8.6), then the `groups` row and its members go; the share dialog shows
  nothing left behind. No undo (the UI previews with What changes).
- **Promote** (organization Owners and Admins): one `accounts.db` transaction changes `scope_kind`/`scope_id`, removes
  members who aren't organization members (GR-3; each audited) and records `promoted_from`; the id stays, so every entry
  in the original workspace stays valid; then `GroupsChanged` (the group is now usable in every workspace of the
  organization, which grants nothing by itself). A name clash with an organization group is refused `groupNameTaken`.

### GR3. Sync and leaks

Groups add **no row kind and no change kind**: nothing about a group reaches a device as content. Devices see only the
consequences (scopes added or purged, A21) and, through the JSON API, group names and member lists **for callers allowed
to see them**. The risks and their defences:

| Risk | Defence | Test |
|---|---|---|
| A membership change of someone else becomes observable (feed bytes, nudges, timing of `lost`) | Nudges only to replicas whose visibility changed (`FeedNotifier`, M8.3) | `NoninterferenceTest`: adding and removing Mira from Engineering, deleting Reviewers, promoting it: byte-identical feeds, push answers and nudges for a guest, a restricted member and a link holder who aren't in those groups |
| A removed member keeps data or a live page | `GroupsChanged` → refresh → purge (A21) and `lost`; the roster is updated before the event is sent | `RevocationLeakTest` (new category Group): remove from group, delete group, leave organization, SSO sync removal; after each, the canary scan of the VACUUMed client file and the socket `lost` |
| A group of another organization (or a personal workspace's group) is used to reach a workspace | `canUseGroup` in `authorize`; `notFound` for unusable subjects; the roster resolves only usable groups | `WorkspaceIsolationLeakTest` category Group: entries, type grants and roles naming foreign groups refused; facts never contain them |
| Group names or members leak through the picker or the API | Picker: members only (proposal 118), usable groups only, prefix match; group details: members of the scope (organization members for organization groups, workspace members for workspace groups); guests get names and counts in the share dialog's rows, never members; outsiders 404 before reading a body | `SessionLeakTest`, `RouteHardeningTest`, `OutgoingPathsTest` extended with every group route |
| "Where this group has access" lists places the caller can't see | `GroupReach` is computed within the caller's `AccessMap`; other workspaces only for organization admins; the rest is one boolean `hidden`, no count (GR7) | `GroupReachLeakTest`: a manager who is a guest elsewhere sees no title, id or count of hidden places |
| Hidden state leaks to others or into the workspace file | Kept in `accounts.db` per user, never in a feed as content, never audited, never in a member list | Canary in `user_hidden`, scanned for in every other principal's feeds and API answers |
| Hiding becomes a way to *gain* something | The hidden set is only ever **subtracted** from a principal's page scopes (GR5) | Property: `feed(hidden) ⊆ feed(∅)` for random hidden sets; unhide backfills exactly `feed(∅) \ feed(hidden)` |
| Fast path vs filtered path disagree when a group gives Admin | Group-derived Admin is `complete` like any Admin | `FastPathEquivalenceTest` with group roles |
| A block is bypassed by another route (a group, the role, `OrgMembers`, a held link, a type grant, a page entry, an implicit Admin) | `blocked` is step 1 of resolution, before Admin; exempt users can't be blocked (GR13) | `BlockLeakTest`: for each route alone and all together, a blocked user's feed, socket, push answers, picker, directory, join and invite-link use read as for a stranger; unblock restores exactly the previous `resolveAll` |
| A block shows itself to the blocked person, or to other members | Refusals read `notFound`; the Blocked list is for Admins; no notification | `NoninterferenceTest`: a block and unblock of Lea is invisible to a guest and a restricted member; `SessionLeakTest`: Lea's answers equal a stranger's byte for byte |
| A person-level `None` is ignored when a group grants (with GR12 q6) | Step 4 of the rule | Oracle and table tests: `User(u) → None` beats `Group`, baseline, `OrgMembers`, type grants and links, never Admin |

- **`FilteredSyncSimulation`:** a new seed class (every third seed) with two organization groups and one workspace
  group, random workspace roles for groups, page entries and type grants to groups, and the operations `addMember`,
  `removeMember`, `deleteGroup`, `promote`, `setGroupRole`, `leaveOrganization`, `hide`, `unhide`, **`blockWorkspace`,
  `unblockWorkspace`, `blockOrg`, `unblockOrg`** (on users who hold groups, a role, a kept link and page grants at once),
  and person-level `None` entries, interleaved with pushes; the projection check after every sync and at quiescence
  (every replica equals `resolveAll` of its facts minus its hidden set; a blocked principal's replica is empty and its
  workspace lost).
- **`CanaryLeakTest`:** two new principal kinds, "member only through a group" and "guest only through a group".
- **Core:** `AccessResolutionTest`'s oracle gets random groups (members, roles, entries, type grants); properties: adding
  a user to a group never lowers anything; removing them never raises anything; a group entry changes nothing for
  non-members; resolution with a group equals resolution with each member's equivalent personal entries (the "group is a
  shorthand" property); `OrganizationAccessTest` with `groupRoles`.
- **Mutation plan** (hand-made mutants, each must fail at least one named test before GR-M2 is called done; run as a
  scripted checklist on the core and server modules):
  1. `PrincipalFacts` built without group subjects → `AccessResolutionTest` oracle, `CanaryLeakTest`;
  2. group roles ignored in `resolveMembership` (or `min` instead of `max`) → `OrganizationAccessTest`, simulation;
  3. a group usable outside its scope (`canUseGroup` returns true) → `WorkspaceIsolationLeakTest`;
  4. `GroupsChanged` not sent after a removal, or sent before the roster update → `RevocationLeakTest`;
  5. the roster cache not invalidated on organization leave → simulation (`leaveOrganization`);
  6. delete removes the `groups` row but not the entries → resolution of a dangling group grants (oracle), simulation;
  7. the hidden set **added** instead of subtracted → the `⊆` property;
  8. picker returns groups to guests, or groups of another organization → `SessionLeakTest`, picker tests;
  9. `use_count < max_uses` written as `<=` → the concurrent-use test (GR6);
  10. promotion keeps a guest in an organization group → `PromoteTest`;
  11. `GroupReach` counts hidden places → `GroupReachLeakTest`;
  12. block checked **after** the Admin step, or only for the `User` subject → `BlockLeakTest` (implicit Admin case is
      refused at creation, so the test injects the state directly), oracle;
  13. block ignored when a **group** grants (the check sits in `resolveMembership` only) → `BlockLeakTest` route "group";
  14. block ignored for a **held link** (link subjects resolved before the block) → `BlockLeakTest` route "kept link";
  15. org block not applied to a workspace opened after the block (roster read at open skipped) → simulation (`blockOrg`
      then reopen);
  16. invite-link use or Browse join not checking the block → `InviteLinkTest`, `WorkspaceIsolationLeakTest`;
  17. blocking an organization Admin by an Admin, or an Owner, accepted → `BlockPolicyTest`;
  18. person-level `None` loses to a group (union kept) → oracle (with GR12 q6).

### GR4. Routes and the UI-facing API

JSON (`/api/v1`, bearer or cookie, `Origin` checked; refusals as `AccessRefusalBody(error, reason)` with the new reasons
`needsGroupManager`, `ssoManaged`, `groupNameTaken`, `groupNotUsableHere`, `notInOrganization`):

| Route | Purpose | Who |
|---|---|---|
| `GET/POST /orgs/{id}/groups` | list, create organization groups | members of the organization (list); Owners, Admins, members if `membersMayCreateGroups` (create) |
| `GET/POST /w/{id}/groups` | the workspace's own groups and the organization groups with access here; create a workspace group | members (list); Admins (create) |
| `GET/PATCH/DELETE /groups/{groupId}` | detail; rename, description; delete | the scope's members; managers; the scope's admins |
| `GET/POST/DELETE /groups/{groupId}/members[/{userId}]`, `…/managers[/{userId}]` | membership | managers (not for SSO groups) |
| `GET /groups/{groupId}/access?workspace=` | "Where this group has access", bounded by the caller | managers and the scope's members |
| `POST /groups/{groupId}/promote` | workspace group → organization group | organization Owners, Admins |
| `PUT/DELETE /w/{id}/members/groups/{groupId}` | a group's workspace role | workspace Admins |
| `POST /w/{id}/access/commands` with `setEntry` / `setTypeGrant` and subject `{"kind":"group","id":…}` | page entries and type grants to groups (the share dialog's one command path; decided 2026-11-17: no dedicated `…/access/group:{id}` routes) | Full on the page; workspace Admins for type grants |
| `GET /w/{id}/people?query=&kind=` | the picker: people and usable groups | members |
| `GET/POST /orgs/{id}/invite-links`, `GET/POST /w/{id}/invite-links`, `GET/PATCH/DELETE /invite-links/{id}`, `GET /invite-links/{id}/address`, `POST /invite-links/{id}/reset` | invite links (GR6) | the scope's admins |
| `GET /me/hidden`, `PUT/DELETE /me/hidden/workspaces/{id}`, `PUT/DELETE /me/hidden/pages/{workspaceId}/{pageId}`, `POST /me/seen/workspaces/{id}`, `POST /me/seen/pages/{workspaceId}/{pageId}` | hide, show, New (GR5) | the user |

HTML (served): `GET/POST /join/{token}` (the join page, GR6; logged path redacted like `/invite/`), and in the admin
frame's organization scope `/admin/o/{id}/groups`, `/admin/o/{id}/groups/{groupId}`, `/admin/o/{id}/invite-links`,
`/admin/o/{id}/invite-links/{linkId}`, with their form posts (CSRF, `Origin`; no re-authentication: nothing here is
dangerous in A31's sense, deletions preview instead). Socket: `me.hiddenChanged {version}` and `me.groupsChanged`
(the picker and Settings refetch).

**UI-facing rows** (the app's seam `AccountBackend`, TEMPORARY stubs first: in-memory groups resolved through core's
real `resolveAccess`, as the share dialog's stub):

| Needs | Function | Milestone |
|---|---|---|
| Members with their source | `MembersResponse.members[]`: `roleSource` adds `group`, `viaGroups: [GroupRef(id, name, scope)]`, `directRole?` | GR-M2 |
| Groups of a workspace | `WorkspaceGroupsResponse(own: [GroupSummary], organization: [GroupWithRole(group, role?, pageCount)], canCreate, canCreateOrgGroups)`; `GroupSummary(id, name, scope: GroupScopeRef(kind, id, name), memberCount, managedByMe, sso: SsoRef?)` | GR-M2 |
| A group's page | `GroupDetail(summary, members: [GroupMemberSummary(user, source, addedAt, isGuestHere)], managers, canManage, canDelete, canPromote)`; `GroupReach(entries: [ReachEntry(kind: Role\|Page\|Type, workspace, title?, level, subpageCount)], hidden: Boolean)` | GR-M2 |
| Previews (delete, lower a group's role, remove it, lower its page level) | core `previewGroupChange(command, actor, tree, affected)` → `AccessChangePreview` (`affected` are the group's members, bounded like `previewCommand`) | GR-M1 |
| Share dialog rows and expand | `ShareDialogModel.groups: [ShareRow.Group(entry: EffectiveEntry, memberCount, members: [PersonSummary]?)]` (members null for callers who may not see them); `AccessExplanation` reason `ViaGroup` | GR-M1 (model), GR-M3 (API) |
| Picker | `PeopleResponse(people, groups: [GroupSummary])`, `kind = all \| people \| groups` | GR-M3 |
| Invite links | `InviteLinkSummary(id, scope, payload, maxUses, useCount, expiresAt, createdBy, createdAt, status: Active \| UsedUp \| Expired)`, `InviteLinkDetail(summary, joined: [JoinedUser(user, at, newAccount)], address)` | GR-M5 |
| Switcher New, Hide, Browse; Shared with me | `WorkspaceSummary.isNew`, `hidden`, `reachedVia: [GroupRef]`; `SharedPage.isNew`, `hidden`, `via: GroupRef?`; `AccountBackend.hideWorkspace(id)`, `showWorkspace`, `markSeen`, `hidePage`, `showPage` | GR-M6 |

### GR5. Consent: New, Hide, and the per-user state

- **New** = the user has a relation to a workspace (member, or guest with a Shared-with-me page) and **no `user_seen`
  row**. The server writes `user_seen` itself for relations the user created (created the workspace, joined an Open one,
  accepted an invite link), so those are never New (G-GR4). Opening the workspace, Got it or Hide write it. Pages in
  Shared with me use the same table with `kind = page`.
- **Hidden** is a per-user, per-account preference in `accounts.db`, synced to the user's devices through `GET /me/hidden`
  and `me.hiddenChanged`; it is **never workspace content** and never enters a workspace file, a feed, an audit event or
  anyone else's view (**proposed (GR-6)**: not audited, it is the user's private choice).
- **A hidden workspace:** `GET /workspaces` returns it with `hidden: true`; the app leaves it out of the switcher, doesn't
  open its database or subscribe to it, and deletes its local copy once the outbox is empty (with unsent changes it first
  offers Export my changes, as A21's lost workspace). The server does **not** refuse it: access is unchanged, a link or a
  direct open still works, and Show brings it back with a full feed. Browse workspaces lists hidden workspaces.
- **A hidden page** (Shared with me: pages in workspaces where the user is not a member): the server subtracts the page
  and the pages reached only under it from the principal's page scopes before the feed (`feedVisibility(facts, tree,
  hidden)`), so the scope is purged from every device and nothing syncs; the schema closure is recomputed from what is
  left (only ever smaller). Members can't hide pages of their own workspaces (they're in the tree, not Shared with me).
- Hiding never grants, never revokes, and never tells anyone (GR3's subtraction property).

### GR6. Invite links (both levels)

- **Payload** (JSON, validated on create and on use): organization link `{orgRole: Member | Admin, groups: [orgGroupId],
  workspaces: [{workspaceId, role}]}`; workspace link `{role: Admin | Editor | Viewer | null, groups: [workspaceGroupId],
  alsoJoinOrg: Boolean}` (`role: null` = "Groups only": join the groups, not the workspace, for a personal workspace's
  Family). Never Owner, never Guest (A8 tracks guests from grants).
- **Who creates:** organization links, the organization's Owners and Admins; workspace links, the workspace's Admins
  (`alsoJoinOrg` only when the creator is also an organization Owner or Admin). Creating needs the server setting
  "Organization and workspace admins may invite new users" only when `allow_new_accounts` is set.
- **Limits:** `max_uses` 1–1,000, required; `expires_at` required, at most 30 days (A5's bound; **proposed (GR-7)**);
  at most 20 active links per scope.
- **Blocked users** (GR13) can't use a link in a scope where they're blocked: the use is refused before step 1 below,
  with the same "This invite link no longer works", and no use is spent.
- **Use, race-safe:** `POST /join/{token}` for a signed-in user (or right after sign-up) runs, in one `accounts.db`
  transaction:
  1. `INSERT INTO invite_link_uses(link_id, user_id, used_at, new_account, state) VALUES (?, ?, ?, ?, 'reserved')`;
     the primary key makes a second use by the same user a no-op that answers "You've already joined" (no use spent);
  2. `UPDATE invite_links SET use_count = use_count + 1 WHERE id = ? AND revoked_at IS NULL AND expires_at > ?now AND
     use_count < max_uses`; if it changed no row, roll back and answer "This invite link no longer works";
  3. the `accounts.db` parts: organization membership (never lowering an existing role), organization or workspace
     group memberships (`source = invite`), `workspace_index` rows; commit.
  Then the **workspace parts** go to each workspace's writer (`SetMember` with the link's role, A11's cross-file order),
  each **only while the link's creator may still do it** (as M8.6's invites; dropped parts audited `invite.partDropped`);
  then the use row becomes `applied`. A crash between the two leaves `reserved` rows that the startup check re-applies
  (every part is idempotent). SQLite serializes writers, so the `UPDATE … WHERE use_count < max_uses` is the only
  counter and can't be overrun.
- **The join page** shows what the link gives and asks for **Join** (joining is the person's own act, so the result is
  never New). Unknown tokens get the generic 404; known but used up, expired or revoked links say "This invite link no
  longer works" (whoever holds the token learns only that). Throttled with `/invite/*` (A4); the token never appears in
  logs or query strings; sign-in in between keeps the pending join in `__Host-hiki_pending` (A25).
- **Revoke** stops new uses at once; people who joined stay. **Reset** issues a new token, keeps the count. Raising
  `max_uses` or the expiry reopens a used-up or expired link (until it is revoked).
- The existing single-use invites for **new accounts** (A5, `one_time_links`) stay as they are; invite links are the
  multi-use, scoped kind, and may also create accounts when allowed.

### GR7. Who sees what

| | Organization members | Workspace members | Guests | Group managers (not admins) | Organization Owners and Admins |
|---|---|---|---|---|---|
| Organization groups: names, sizes (picker, rows) | ✓ | ✓ (usable groups) | names and sizes in share rows only | ✓ | ✓ |
| Members of an organization group | ✓ | ✓ if organization members | — | ✓ | ✓ |
| Workspace groups: names, sizes | in that workspace | ✓ | names and sizes in share rows only | ✓ | ✓ (every workspace group of the organization) |
| Members of a workspace group | — | ✓ | — | ✓ | ✓ |
| Where a group has access | — | within their own view | — | within their own view, plus "and places you can't see" | everything in the organization's workspaces, with titles |
| Invite links and who joined | — | Admins of that workspace | — | — | organization links; workspace links per workspace |

(**proposed (GR-8)**.)

### GR8. Audit events

Written before the response (A34), with ids only: `group.created`, `group.renamed`, `group.deleted` (with the number of
entries removed per workspace), `group.promoted` (`promoted_from`), `group.memberAdded`, `group.memberRemoved` (with
`reason: manual | orgLeft | sso | invite`), `group.managerAdded`, `group.managerRemoved`, `group.ssoLinked`,
`group.ssoSynced` (counts only), `group.roleSet` (a group's workspace role), `org.settingsChanged`
(`membersMayCreateGroups`), access commands with a group subject (existing `access.*` events; page-access changes go
to the organization's audit log, decision 8), `inviteLink.created`, `inviteLink.changed`, `inviteLink.reset`,
`inviteLink.revoked`, `inviteLink.used` (user, new account), `invite.partDropped`, `access.blocked`,
`access.unblocked`, `org.blocked`, `org.unblocked` (GR13). Not audited: hide, show, seen (GR5).
Organization admins see the organization's group and invite events; workspace Admins see their workspace's (later, G12).

### GR9. The SSO and SCIM seam (plan only)

- `groups.sso_*` columns (GR1) and `SsoGroupLink`; `org_identity_providers` (A7) gains `group_mapping_json` (claim value
  → group id) for the claim route. Nothing else in resolution, sync or the UI changes when SSO arrives.
- Every membership write goes through one `GroupService` with an actor `User(userId) | Sso(providerId) | Scim(providerId)`.
  For a linked group, `User` actors are refused `ssoManaged` for the name and members; access (entries, roles, type
  grants) stays editable in Hiki. Managers don't apply to linked groups.
- **Claims:** at an SSO sign-in the mapping reconciles the user's memberships of linked groups in one transaction
  (adds and removes, `source = sso`), then `GroupsChanged`. **SCIM** (`/scim/v2/Groups`, later) calls the same service.
- Linking an existing Hiki group makes it managed: its manual members are replaced at the first sync (the dialog warns
  with What changes). Unlinking ("Stop syncing", later) keeps the current members as manual ones.
- A group deleted at the provider is marked orphaned and keeps its access until an admin deletes it in Hiki (no silent
  revocation from a provider outage).

### GR13. Blocks: revoking a person (round 1, decided 2026-11-17)

**What it is.** A block is an explicit deny on one user for one scope. It is not a subject in the ACL and not a level;
it is a fact about the principal that resolution checks **before anything else**.

```kotlin
sealed interface BlockScope { data class Org(val orgId: OrgId) : BlockScope; data class Workspace(val workspaceId: WorkspaceId) : BlockScope }
data class Block(val scope: BlockScope, val userId: UserId, val blockedBy: UserId, val blockedAt: Instant, val note: String?)
data class PrincipalFacts(…, val blocked: BlockedBy? /* null, or Org(orgId) | Workspace */)   // new field, from the roster and the access state
```

- **Storage:** organization blocks in `accounts.db` (`org_blocks`: they span workspaces, like organization roles);
  workspace blocks in the **workspace file** (`access_blocks`, written only by the writer as the access commands
  `Block(user)` / `Unblock(user)`, A13): the workspace file stays the authority for its own access. Both are kept in
  memory (`OrgRoster`, `AccessIndex`).
- **Who may block whom** (checked by `AccessPolicy.authorize`, refused `readOnly` + `cannotBlock` otherwise):

  | Scope | Who blocks | Can't be blocked |
  |---|---|---|
  | Organization | organization Owners and Admins | Owners (any Owner, so the last-owner rule holds); an **Admin** only by an Owner, and the block ends their Admin role in the same transaction (audited `org.roleChanged`, reason `blocked`) |
  | Workspace | the workspace's Admins (incl. the owner of a personal workspace; implicit Admins) | the personal workspace's owner; organization Owners and Admins of the owning organization ("admins can't be restricted", A13) |

  And the invariant both ways: **an exempt user is never blocked.** Promoting a blocked user to organization Owner or
  Admin is refused (`blocked`: unblock first), so resolution never meets an Admin with a block.
- **What is kept:** the person's stored member row, organization role, group memberships, entries, type grants, kept
  links. They are **inert** while the block lasts and apply again on Unblock (no reconstruction needed). Members lists
  show the person only in **Blocked**; group pages tag them "Blocked: group access ignored" in that scope.

**The resolution rule (precise).** For a user principal `u` (any session of `u`, link sessions of a signed-in `u`
included) and a workspace `w`:

```
blockedIn(u, w) =  (∃ org_blocks(o, u)        where o = owner organization of w)
                 ∨ (∃ access_blocks(u) in w)
facts(u, w).blocked = blockedIn(u, w)

resolveMembership(u, w):  if blockedIn(u, w) → no membership (role null, source none)        // before implicit Admin
resolveAccess(facts, p):
  0. if !facts.active or !exists(p)              → None
  1. if facts.blocked != null                    → None      // before step 2 (Admin), the description page rule,
                                                              // every subject (User, Group, OrgMembers,
                                                              // WorkspaceMembers, Link) and every type grant
  2. if description page of T                    → schema level of T mapped (as A14)
  3. if workspaceRole == Admin                   → Full
  4. if nearestExplicit(User(u), p) == None      → None      // person-level deny (GR12 question 6, decided: yes)
  5. max over the A14 candidates                  (unchanged)
resolveSchema(facts, T): blocked → None.  feedVisibility(facts, …): blocked → nothing (the workspace is lost, A21).
canUseGroup / picker / directory (GET /workspaces joinable, listed) / join / invite-link use: blockedIn → as if the
  workspace does not exist for u (404, "This invite link no longer works", never "you are blocked").
In the organization: an org block also makes every organization-level route answer as for a non-member (404), hides
  the organization's groups from u, and makes u's organization groups resolve without u.
```

- **Anonymous holders** of an `Anyone` link are not identified, so a block can't follow a person who opens a public link
  signed out; it applies to everything opened as `u` (all other audiences need a session, A24). The block dialog says
  "Links they hold" and the Share dialog shows that a page has an `Anyone` link (unchanged).
- **Effect at once:** `Block` is an access command (workspace) or a roster change plus `OrgBlocksChanged(orgId)` into
  every open workspace writer of the organization (organization), handled exactly like a revoke: `refreshPrincipals()`,
  fresh snapshot, nudges, `lost` for open pages, the workspace-level `lost` (the device deletes its local copy after
  Export my changes, A21), the socket's workspace subscription dropped. Sessions are not revoked (the person keeps other
  workspaces and organizations).
- **Person-level No access** (GR12 question 6, decided "yes" by the user 2026-11-17): an explicit `User(u) → None` entry on a page
  beats the person's groups, the members baseline, `OrgMembers`, type grants and links on that subtree (step 4), so
  "No access for Ben here" means Ben, whatever routes he has. Admins stay unrestricted (step 3 comes first). This
  changes A13's "a restriction is always for this subject" for `User` subjects only; restrictions on groups,
  `WorkspaceMembers` and links keep affecting only their own route. The share dialog's text becomes "Restricts Ben here
  and in subpages, even through groups".
- **UI** (ui-groups.md §1.6, §1.7, §2.4, §3.4): members list and member page actions (add to a group, direct role, block),
  the Why view with actions, the Block dialog with What changes, the Blocked section with Unblock, the organization
  scope's Blocked area and Members menu.

| API | Who |
|---|---|
| `GET /w/{id}/blocks`, `PUT /w/{id}/blocks/{userId}` `{note?}`, `DELETE /w/{id}/blocks/{userId}` | workspace Admins |
| `GET /orgs/{id}/blocks`, `PUT/DELETE /orgs/{id}/blocks/{userId}` | organization Owners and Admins (Admins: not on Admins) |
| `GET /w/{id}/blocks/{userId}/preview`, `GET /orgs/{id}/blocks/{userId}/preview` → `AccessChangePreview` (core `previewBlock(user, scope, actor, tree)`), bounded by the caller's view | the same |
| `GET /w/{id}/members/{userId}` → `MemberDetail(summary, explanation: AccessExplanation, groups: [GroupRef + canRemove], directRole?, reach, blockable, canAddToGroups)` | workspace members (Admins get the actions) |

Audit: `access.blocked`, `access.unblocked` (workspace; also in the organization's log for organization workspaces),
`org.blocked`, `org.unblocked` (organization), with `note` length only, never its text.

### GR10. Build order

UI and backend run in parallel; the UI works against TEMPORARY stubs in `AccountBackend` until each endpoint lands.

1. **GR-M1 core:** groups in `PrincipalFacts`, `resolveMembership(…, groupRoles)`, `MembershipSource.Group`,
   `AccessPolicy` group capabilities, `previewGroupChange`, `ShareRow.Group`, `ViaGroup`; **`PrincipalFacts.blocked`,
   steps 1 and 4 of GR13's rule, `Block`/`Unblock` commands, `previewBlock`, the block policy**; the oracle and property
   tests.
2. **GR-M2 server:** `accounts.db` 4 and server schema 12, `GroupService`, `GroupRoster`, `GroupsChanged`, **`org_blocks`,
   `access_blocks`, `OrgBlocksChanged`, the block and member-detail routes**, the group routes, promotion, delete, audit;
   the leak suites and the simulation class of GR3; the mutation checklist.
3. **GR-M3 sharing:** the picker with groups and the kind filter, group rows with expand, previews and Why (ui-groups.md §2).
4. **GR-M4 Members & Groups** in Settings (ui-groups.md §1, without invite links).
5. **GR-M5 invite links** at both levels, `/join/{token}`, the organization scope's Groups and Invite links pages.
6. **GR-M6 consent:** `user_seen`, `user_hidden`, the feed subtraction, New, the notice, Hide, Browse workspaces,
   Shared with me (ui-groups.md §5).
7. **GR-M7 the SSO seam:** the columns, the actor rule, the read-only UI; claims and SCIM come with SSO itself.

### GR11. Smaller decisions (proposed, no answer needed unless you disagree)

- Group names 1–60 characters, unique per scope, case-insensitive; descriptions optional.
- Deleting a group, lowering or removing its access preview first (What changes); removing one member applies with Undo.
- A user added to a group gets no notification (decision 7); the managers see changes in the group's page and the audit.
- The picker offers groups to members only; guests with Full on a page can share with people by exact username, not
  with groups.
- At most 2,000 members per group and 200 groups per scope (soft limits, configurable); `GroupRoster` RAM is part of A37.

### GR12. Open questions, decided (the user, 2026-11-17: all as recommended)

1. **Reversed 2026-11-19 ("Decided" 16):** the server's groups may be shared with from personal workspaces, for pages
   only. The original question and answer:
   **Where organization groups can be used** (GR-4): only in the organization's workspaces, or also in members' personal
   workspaces? **Recommendation: the organization's workspaces only.** Using them in a personal workspace would show the
   organization's membership to that workspace and make colleagues guests of private notes; personal workspaces have
   their own groups.
2. **Who can be in a group** (GR-3): organization groups hold organization members only, workspace groups also outsiders
   (who become guests)? **Recommendation: yes, as written.** Guests in organization groups would make "everyone in
   Engineering" quietly include outsiders.
3. **Who sees a group's members** (GR-8): everyone who can use the group (recommended), or managers and admins only?
   **Recommendation: everyone who can use it**, so people know whom they share with; guests see names and sizes only.
4. **Who may delete a group** (GR-5): the scope's admins only (recommended), or managers too? Deleting cuts access in
   every workspace the group reaches, so it stays with the admins; managers can empty and rename it.
5. **Invite link limits** (GR-7): uses always limited (1–1,000) and expiry always set (≤ 30 days)? **Recommendation: yes**:
   a forgotten unlimited link is an open door. Raising the limit later is one click.
6. **Does a person-level "No access" on a page also beat their group grants?** (round 1) **Decided by the user: yes**, for
   consistency with blocks: an explicit `User(u) → None` beats every route of that person on the subtree (groups, the
   members baseline, `OrgMembers`, type grants, links they hold), never Admin (GR13 step 4). It changes A13's "a
   restriction is only for its subject" for person entries; group, members and link restrictions stay per route.
   (Hide scope, formerly here, is now a smaller decision: any workspace except your own personal ones; New for anything
   that appeared without your own action.)
7. **Hidden pages stop syncing** (server-side subtraction, GR5) **or are only dismissed from the list?**
   **Recommendation: stop syncing**, as the decision says "syncs nothing"; it is a subtraction, so it can't leak.
8. **"Groups only" workspace links** (join a group without joining the workspace): keep (recommended; it is how a
   family is invited to Family without seeing all of Jan's notes) or require a workspace role?

## 8. Threat model

### A35. Threats, defences, leak tests

**Assets:** page content (now also **parts** of workspaces, against people who may see other parts), credentials,
sessions, link tokens and passwords, the server itself (VISION §6). **Attackers:** anonymous internet clients; anonymous
link holders; guests and restricted members trying to read the rest of a workspace; signed-in users attacking other
users; a malicious web page in a user's browser; a thief of a device or a backup; a compromised dependency.

**Deployment** (documented in `docs/deploy.md` since the security review of 2026-11-17, which **supersedes the two
sketches below**: HSTS and the other baseline headers now come from the server, the proxies redact `/app-callback` and
`Referer` too, and the body limit is 16 MB for the server image's form): `hiki-server` binds 127.0.0.1 behind a TLS
reverse proxy; `HIKI_PUBLIC_ORIGIN=https://hiki.example.com`, `HIKI_TRUSTED_PROXIES=127.0.0.1`. The review's findings
(S1–S10 fixed, D1–D3 open) and their regression suite (`server/…/security/`) are in deploy.md §10.

```caddyfile
hiki.example.com {
    encode gzip
    header {
        Strict-Transport-Security "max-age=63072000; includeSubDomains"
        -Server
    }
    log {
        output file /var/log/caddy/hiki.log
        format filter {
            request>uri regexp ^/(s|invite|reset|setup)/[^/?]+ /$1/REDACTED
        }
    }
    reverse_proxy 127.0.0.1:18740 {
        header_up X-Forwarded-For {remote_host}
    }
}
```

```nginx
server {
    listen 443 ssl http2;
    server_name hiki.example.com;
    ssl_certificate     /etc/letsencrypt/live/hiki.example.com/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/hiki.example.com/privkey.pem;
    add_header Strict-Transport-Security "max-age=63072000; includeSubDomains" always;
    client_max_body_size 1m;                      # the server's own limit is 1 MB as well
    gzip on; gzip_types application/json application/x-ndjson text/css;
    location ~ ^/(s|invite|reset|setup)/ { access_log off; proxy_pass http://127.0.0.1:18740; include hiki_proxy.conf; }
    location / { proxy_pass http://127.0.0.1:18740; include hiki_proxy.conf; }
}
# hiki_proxy.conf
proxy_set_header Host $host;
proxy_set_header X-Forwarded-For $remote_addr;      # replace, never append a client-supplied header
proxy_http_version 1.1;
proxy_set_header Upgrade $http_upgrade;             # WebSocket /api/v1/sync
proxy_set_header Connection $connection_upgrade;    # map $http_upgrade $connection_upgrade { default upgrade; '' close; }
proxy_read_timeout 90s;                             # > the 60 s socket ping timeout
```

| Threat | Defence |
|---|---|
| Eavesdropping, cookie theft | TLS at the proxy, HSTS, `Secure` + `__Host-` cookies; hosted mode refuses an `http://` public origin unless `HIKI_ALLOW_INSECURE=1` (**proposed** (61)) |
| DNS rebinding, CSRF, cross-site sockets | `HostOriginGuard` (Host must match; `Origin` on every POST and upgrade), JSON-only API bodies, CSRF tokens on every HTML form, `SameSite=Lax` (A3) |
| CORS | none: no `Access-Control-Allow-*` ever |
| XSS | the app draws on a canvas; the HTML pages (login, account, gate, admin) have no scripts (`default-src 'none'`), escaping by construction; the app's own CSP below |
| Brute force, enumeration, timing | A4; 256-bit link tokens; one 404 for every inaccessible thing; constant-time comparisons |
| **A guest or restricted member reading hidden pages** | the row feed's scope filter (A18), one per-row rule (A15), sealed cursors, row-local versions, notifications only on visible change, footprint-first refusals without detail (A19), hidden = missing (A23), the leak suites below |
| **A collaborator crafting operations** to probe or write hidden pages | footprints checked in the writer at the operation's place in the order, the row audit, `notFound` without detail for anything not visible (A19); operations never return data |
| A link escaping its scope | link principals hold only `Link(id)`; links can't carry Full; the same feed and checks as everyone |
| A revoked person keeping access | revocation closes sockets and drops page subscriptions at once; every request re-resolves (A21, A25); offline copies stay (honest limit, A21) |
| Session theft | HttpOnly cookies, idle limits, app-token rotation with reuse detection, session lists, revoke |
| Stolen device or backup | hashed secrets, encrypted TOTP secrets and sealed cursors under a key outside the databases; content in clear until encryption at rest (G11; full-disk encryption meanwhile) |
| DoS | the limits below |
| Compromised server process | non-root user, systemd sandboxing (`ProtectSystem=strict`, `ReadWritePaths=<data dir>`, `NoNewPrivileges`, `MemoryMax=512M`, `IPAddressDeny=any` except loopback; no outbound calls are needed while there is no email) |
| Dependencies | libsodium, SQLite, Ktor, kotlinx; pinned, no runtime downloads, no telemetry |

**CSP for the web app** (also for link sessions; **built and verified against the wasm bundle** 2026-11-17, G14):
`default-src 'self'; script-src 'self' 'wasm-unsafe-eval'; worker-src 'self'; connect-src 'self' wss://<host>;
img-src 'self'; style-src 'self' 'sha256-<Compose's shadow-root style>'; font-src 'self'; object-src 'none'; base-uri
'none'; form-action 'self'; frame-ancestors 'none'; require-trusted-types-for 'script'; trusted-types default` (no
`'unsafe-inline'`, no `data:`/`blob:`: the bundle needs neither), Subresource Integrity on `index.html`'s tags, plus
`Cross-Origin-Opener-Policy: same-origin`, `Cross-Origin-Resource-Policy: same-origin`, `Referrer-Policy: same-origin`
(ResponseHardening). Each directive's reason and the browser verification: deploy.md §10 "The web app's CSP (D3)".

**DoS limits** (decided (62); **built in M8.10**, see "Built in M8.10"; configurable, deploy.md §2; operations.md §7's kept):

| Limit | Value |
|---|---|
| Request body | 1 MB |
| Pushes | 600 operations per minute per session; anonymous link sessions 120, and 1,000 per link |
| Feeds | full diffs: 1 per session, 4 server-wide at once; incremental feeds: 60 per minute per replica |
| Access commands | 120 per minute per user; ≤ 200 entries per page; ≤ 10 links per page |
| Storage | 1 GB per workspace (admin-adjustable), 413 `quotaExceeded` |
| Workspaces, organizations | 20 owned workspaces per user; organizations per the admin setting |
| Sockets | 16 per session, 64 per user, 300 server-wide by default (A37) |
| Argon2 | 2 at once, 20 waiting (logins and link passwords) |
| `/s/*` | 60 per minute per IP |
| Open workspaces | 32 by default (A37) |

**Leak tests** (a dedicated suite, a CI gate; its skeleton starts with the first build step and grows with each):

1. **Route isolation:** every route, enumerated from the routing tree (a new route without a test fails the suite), is
   called by B with A's ids: 404 or 401, never A's data.
2. **Canaries:** a generated workspace with a unique canary string in every title, block, value, type and property
   name, select choice, formula text, saved-view name and description page. Principals: a restricted member, a guest
   with View, a guest with Edit, an anonymous link holder (with and without password), a signed-in link holder, an
   admin of another organization, a server admin. **Every byte each can obtain** is scanned for canaries of scopes it
   can't see: feeds from every cursor state (empty, current, stale, replayed, foreign), push responses including
   rejections of crafted operations naming hidden ids, history, socket messages (feed, presence, access, live), the
   share dialog API, lookup, View as, template bundles, error pages, `/admin` for non-admins.
3. **`FilteredSyncSimulation`** (the M3 convergence simulation extended; 1,000 seeds in CI, 20,000 nightly): several
   principals with random roles, entries, type grants and links; `RandomChanges` including bulk changes and renames;
   access commands interleaved; disconnects, lost feed responses (cursor replays), offline edits. Checked after every
   step and at quiescence: every row in a replica lies in a scope visible at its cursor; at quiescence every replica
   equals the projection of the server state; no canary of a hidden scope in any received byte; the row audit never
   trips; unauthorized operations are refused and change nothing.
4. **Noninterference:** two runs that differ **only** in activity a principal can't see (hidden edits, pages created
   and deleted, grants to others, schema changes on types outside its closure, a busy writer) must give that principal
   **identical** feeds, push answers and socket messages, after replacing cursors by placeholders, and the same number
   of `feed` notifications. This catches sequence, count and timing leaks no canary can.
5. **Fast-path equivalence:** for a principal who sees everything, the unfiltered fast path produces byte-identical
   feeds to the filtered path.
6. **Cursors:** fixed length, opaque, tampered → full diff, another principal's → full diff, old incarnation →
   `reset`.
7. **Revocation:** after a revoke, expiry, password change, role change or removal, every previously working request
   fails within the same second, and sockets are closed or their subscriptions dropped.
8. **Sessions, CSRF, timing:** rotated-away secrets, revoked and expired sessions, cookie flags, a CSRF token required
   on every form POST (enumerated), login timing for unknown users vs. wrong passwords (statistical, nightly).

**Built in M8.3:** suites 2 (`CanaryLeakTest`, `ClientAccessTest`'s scan of the device's file), 3
(`FilteredSyncSimulationTest`, 200 seeds in `jvmTest`, 5,000 in `:server:filteredSyncSimulation`), 4
(`NoninterferenceTest`) and 5 (`FastPathEquivalenceTest`), over principal keys instead of sessions; suite 6's cursor
cases are in M8.2's tests and the canary suite (foreign, tampered, stale, replayed). Suites 1, 7 and 8 need the routes
and sessions of M8.4–M8.5. The mutation check of M8.3 (each break caught, then restored) is in the M8.3 report.

## 9. The local server and the apps

### A36. Local and hosted modes; how the apps sign in

**One server module, two modes** (**proposed** (63)):

```kotlin
sealed interface ServerMode {
    data class Local(val token: String) : ServerMode         // no HIKI_PUBLIC_ORIGIN: 127.0.0.1 or LAN, one workspace, one implicit Admin
    data class Hosted(val publicOrigin: String) : ServerMode // accounts.db, organizations, many workspaces, links, /admin
}
interface Authenticator { suspend fun authenticate(call: ApplicationCall): Principal? }
```

- **Shared:** the workspace services, the writer with footprint checks, the feed, the socket, the web app routes,
  limits. In local mode `LocalTokenAuthenticator` turns the token into the implicit Admin of the one workspace, which
  is `complete`, so local mode runs **the same** access and feed code (on its fast path), not a separate path.
- **Hosted only:** `accounts.db`, login, 2FA, account pages, invites, sign-up, organizations, links and `/s/`,
  `/admin`, backups schedule, audit; in the binary, not routed in local mode.
- **The desktop's in-process server** (JVM, 127.0.0.1:18741) stays local mode: single user, token, no links (a
  localhost server can't serve links to others), no Argon2 at runtime. A standalone server without a public origin is
  local too; setting the origin switches to hosted with A12's migration.

**How the apps sign in to a hosted server** (**decided** 2026-11-16, old proposal 51;
(64)): through the **system browser** with PKCE, never an in-app password field.

1. Settings → **Add server** → URL; the app checks `GET /api/v1/health` (`{"mode":"hosted","name":…}`).
2. The app opens `https://<host>/login/app?challenge=<S256(code_verifier)>&redirect=<…>&device=<name>` in the system
   browser (desktop: a loopback redirect `http://127.0.0.1:<random port>/callback`, RFC 8252; Android: an App Link
   `https://<host>/app-callback`, or a custom scheme `io.hiki:/callback` where the host can't serve
   `assetlinks.json`, G13).
3. The user signs in on the HTML login page (password manager, TOTP if enrolled, later passkeys or SSO) and confirms
   "Sign in to Hiki on <device>?".
4. The browser is redirected with a one-time code (60 s); the app exchanges code + verifier at `POST
   /api/v1/auth/app/token` for an app session (A3).

Why: password managers and passkeys work in browsers and not on the canvas; SSO needs a browser anyway; credentials
are typed in one place. Cost: a browser hop at sign-in and per-platform redirect plumbing. The alternative, an in-app
form posting to a JSON endpoint, is simpler now but must be replaced when passkeys or SSO arrive. **The web app** signs
in with the same `/login` page (cookie).

**App screens** (need mockups): **settings** (servers and accounts, sign out, "Account & security…" opening `/account`,
devices with revoke), the **workspace and organization switcher** (sidebar header: personal workspaces, then each
organization with its workspaces, then **Shared with me** (guest access and kept links), "New workspace…", "Add
server…"; switching closes one local database and opens another, A27), **members** (A9, A32), the **share dialog**
(A26), and **access-change dialogs** (A21).

**Built in M8.4b (app, 2026-11-16).** One local database per (server, workspace), `client-<serverKey>-<workspaceId>.db`
(OPFS file on the web; `serverKey` is random, never the host); the old `client.db` / `hiki-client.db` moves to its name
once its stored workspace id is known (never-synced or unclean: kept until a later start; the web maps it in place).
Accounts registry in the settings store (no tokens). Browser sign-in with PKCE S256: desktop loopback
(`com.sun.net.httpserver`), Android `io.hiki:/callback` (App Links need a per-host intent filter). Tokens: Android
Keystore AES-GCM, desktop `0600` file (no keystore without a dependency), web cookie only. Rotation persists before use;
a lost rotate response is retried inside the grace. One shared socket per server (`SyncSocketHub`). ~~One account per
server per device: another account is refused and its new session logged out.~~ (Replaced on 2026-11-17 by several
accounts per server, below; per account since then: one token, one socket.) Seam: "UI-facing API: App identity".

### Built 2026-11-17: several servers and accounts (desktop, Android); the web app's account screens

Code: app `accounts/AccountRegistry.kt` (account slots), `HikiAccountBackend.kt`, `AccountBackend.kt` (additive),
`identity/AccountShellIdentity.kt` (TEMPORARY grouped switcher), `wasmJsMain/…/WebStoreOpening.kt`, `Main.kt`,
`accounts/WebIdentityPlatform.kt`; server `AccountApiRoutes.kt` (logout clears a browser cookie), guest icons (decision
10).

**The model.** A server this device knows (`RegisteredServer`) holds **account slots** (`RegisteredAccountSlot`): the
account (`/me`), its signed-out record, its workspaces with their databases, its last workspace. Every account has an
**account key** (random, file-name safe): the token store's key (desktop `accounts/<accountKey>.json`, Android Keystore
entry; the web keeps none) and part of the database names, `client-<serverKey>-<accountKey>-<workspaceId>.db`. The
**first account of a server has the server's key**, so its database names stay M8.4b's `client-<serverKey>-<workspaceId>.db`
and its token file `accounts/<serverKey>.json`: nothing on disk moves. The same workspace listed for two accounts (a member
and a guest of it, say) has two databases; they never mix. M8.4b's registry (one account per server) is read into the first
slot at load and written back in the new shape (`AccountRegistry.normalized`); servers without accounts (embedded, local)
have one empty slot.

**Signing in** (A36's browser sign-in, unchanged on the wire): `signIn(server)` (Add server) and `addAccount(serverKey)`
("Add account to <server>…") **resume** the account of the user who approved in the browser if it is on this device,
fill an empty slot, or **add a new account**; `addAccount` sends no `login_hint`, so the server's confirm page offers "Use
another account". `signInAgain(accountKey)` resumes **that** account and still refuses another user
(`DifferentAccount`, the new session logged out at once): resuming is about one account's pages, and an account added by
mistake there would surprise. `removeAccount(accountKey)` signs out, deletes that account's databases and forgets it; the
server's other accounts stay.

**Switching and sync** (recommendation adopted): only the **open workspace's account syncs live**: its session's
`SyncClient` registers with that account's `SyncSocketHub`, which opens the socket; switching closes the session, the
previous account's hub has no listeners left and its socket closes after the linger. Accounts that aren't open are
checked by `runBackgroundRefresh()` every **15 minutes** (desktop and Android launch it): `GET /workspaces` with their own
token, which keeps the switcher current, rotates the token when due and notices an ended session (the account shows
signed out at once; the open account's banner is untouched). Their **pages** sync when one of their workspaces is opened
(a background replica sync of closed databases is G-MA1). Why: one live socket bounds server load (A37's sockets, the
32-workspace cap) and battery; offline-first means a closed workspace loses nothing by waiting.

**The seam** (additive; existing members keep their names and also accept an account key, a server key naming the
server's first account): `ServerSummary.accountKey` (one row per account), `accountKey` on `WorkspaceEntry`,
`WorkspaceOpening`, `CurrentIdentity`, `SignedOutState`, `WorkspaceLostEvent`; `capabilities: AccountCapabilities`;
`accountSwitcher: StateFlow<AccountSwitcher>` (server → account → personal / organizations / shared, `canAddAccount`,
`canAddServer`, the active account); `addAccount`, `beginAddAccount`, `removeAccount`; `HikiAccountBackend.runBackgroundRefresh`.
The switcher's TEMPORARY grouped list (until the redesign is approved) and the account menu's per-account rows use them.

**The web app** (decision 11). It is one copy of the universal client whose **home server** (its origin) is the first and
only server: `HikiAccountBackend` with `AccountCapabilities.homeServerOnly` (no Add server, no Add account; the account
menu has no server submenu, the sign-in card no "Change") and the **same-origin cookie strategy** (`ServerKinds.WEB`,
`CookieSignInPlatform`): "Sign in" leaves the app for `/login?next=/&login_hint=<user>`; at start `/me` with the cookie
names the account (`adoptBrowserSession`). Sign out is `POST /api/v1/session/logout` from the app's fetch, which now
also clears a browser session's cookie (server change; tested in `SessionLeakTest`). A revoked session arrives as the
socket's `{"session":"revoked"}`, then `/me`'s 401 gives the reason: the "Sync stopped" banner, the account menu's Sign in
again, and editing goes on in the OPFS database. Guests see workspace icons there too.

- **One account per browser profile per server** (the cookie is one per origin). Several accounts on one origin would
  need server work: per-account cookies (`__Host-hiki_s<n>`) plus a header choosing the account on every request and
  socket, and an account chooser on `/login`. **Recommendation: don't build it**; use a second browser profile, or the
  desktop app. If wanted later, the universal client's token strategy (below) gives several accounts on any origin
  without new cookie machinery.
- **Two users of one browser never share a database**: a different user signing in gets their own slot (and databases);
  the previous account is marked signed out, its pages stay editable here but its workspaces get **no sync target** while
  the cookie isn't theirs (tested by `WebAccountsTest`). The race of a tab that is open while another user signs in
  is closed by the user pin of G-W1 (built 2026-11-17).
- **CSRF and `Origin`**: every web request is a same-origin `fetch` or WebSocket; browsers send `Origin` on every
  non-GET and on the socket, `HostOriginGuard` requires it with a cookie, and JSON writes need `application/json`
  (A35 suite 8). Verified end to end (below).
- Local-mode servers' web app (the desktop's built-in server) keeps the plain header: it has no accounts.

**Verified end to end** (2026-11-17): a hosted JVM server (`HIKI_PUBLIC_ORIGIN=http://127.0.0.1:18790`, the freshly built
`wasmJsBrowserDistribution`) in headless Chromium over the DevTools protocol (the desktop app's browser pane refused the
new local origin): setup of the first admin, then the app at `/`: `/me`, `/workspaces`, `/w/{id}`, the feed and a push
with the cookie, the socket and the push carrying `Origin: http://127.0.0.1:18790`; the header (workspace icon, name,
switcher without Add server), the user row ("Jan Test · Personal", synced), the account menu (status, Account & security,
Settings, Sign out; no server submenu); Sign out (logout with `Origin`, the cookie gone: the next `/me` went without it),
the "You signed out" card; signing in again on `/login` back into the same database; the CLI's 2FA reset signing the
account out everywhere → the socket's revocation, `/me` 401 `revokedByAdmin`, the banner "A server admin signed you out."
with Details and Sign in, "Sync stopped · Signed out" and "Sign in again" in the menu, and a page created while signed
out. Not driven in the browser: the icon upload's file picker (the picker is `WebIdentityPlatform`, untested headless).

### Hosted web client (planned; not built)

The user's plan (2026-11-17): **one static web client** (the Compose web build, no backend of its own), served centrally
from Hiki's website for free **and by every Hiki server** (the same files). From any copy, people sign in to **several
servers and accounts**, like the desktop. A server's own copy keeps its **home server** on the cookie strategy; every
other server is added with the **token strategy**.

**Seams already in place** (so this is a switch, not a restructuring):

- `HikiAccountBackend` keeps a list of servers and accounts on every platform; the web's home server is just the first
  entry (`ServerKinds.WEB`). `AccountCapabilities.homeServerOnly` is **the switch** that limits the web today.
- Sign-in strategy by server kind: `ServerKinds.WEB` = same-origin cookie (`CookieSignInPlatform`);
  `ServerKinds.HOSTED` = tokens (`BrowserSignInPlatform` + `SecureTokenStore` + `AppSessionTokens` with rotation and
  reuse detection). The web needs a `BrowserSignInPlatform` that opens `/login/app` (top-level navigation or a popup)
  with a **new callback kind "web origin"** (`redirect=<client origin>/app-callback`), and a web `SecureTokenStore`.
- `KtorSyncSocketConnector` already authenticates with the token as the socket's first message (never in the URL).

**Server hooks** (where they go; nothing opened now):

- **A per-server allow-list of trusted client origins** (`ServerConfig`, admin panel setting): default **empty plus the
  official client origin only when the admin turns it on**; admins may add their own. Nothing is open by default.
- **CORS** for `/api/v1/*` from allowed origins only: in `HikiModule` (a CORS plugin before the routes), credentials
  **not** allowed (bearer tokens only; no cookies cross origins), preflight for `Authorization` and JSON.
- **`HostOriginGuard`**: today a foreign `Origin` is 403 on every state-changing request and socket upgrade. It would
  accept an allowed client origin **only with a bearer token and no cookie** (a cookie with a foreign `Origin` stays 403).
  The socket's upgrade check (`SyncSocket.kt`) the same way.
- **`/login/app`**: `AppSignInService.open` gets the callback kind "web origin" (the redirect must be an allowed origin's
  `/app-callback`), and the confirm page's CSP `form-action` widens by exactly that origin, as for the loopback today.
- `/health` stays open to all origins (it is already public); its versions drive the compatibility check below.

**Consequences:**

- **Each copy is its own browser origin** with its own storage, tokens and OPFS databases: signing in on
  `hiki.example.com/` and on the official client are separate devices to the server ("Your devices" lists both).
- **Third-party cookies can't be used** (browsers block them, and `SameSite=Lax` keeps them home anyway): other servers
  are reached with bearer tokens only, never with their cookie.
- **Versioning:** the client must work with servers of different versions. The existing check stays the gate: `/health`'s
  `opsVersion`, `minOpsVersion` and `formatVersion` against the client's (`ServerTooOld`, `AppTooOld`), per server; the
  central client is updated continuously, so `minOpsVersion` bumps must be rare and announced.
- **Trust per server:** an admin who allows the official origin trusts the code served there with their users' tokens;
  the allow-list is that decision, visible in the admin panel and audited (`settings.changed`).

**Token storage in the browser** (the most secure design available; the user accepted browser-held logins):

| Measure | Protects against | Doesn't protect against |
|---|---|---|
| **Short-lived access tokens with rotating refresh tokens** (today's app sessions: rotation every 7 days, reuse detection over every rotated-away secret, `possibleTheft`); for the web: access tokens of minutes, refresh rotated at each use | a copied token being useful for long; a stolen refresh token used alongside the real client (reuse ends the session for both, the user sees "possible theft") | a thief who uses the token **before** the client does and then keeps rotating it alone (until the user notices in "Your devices") |
| **Refresh tokens in IndexedDB, encrypted with a non-extractable WebCrypto key** (AES-GCM, `extractable: false`, kept in IndexedDB as a `CryptoKey`) | disk, backup or profile-copy theft (the key can't be exported, so copied files don't decrypt elsewhere), other origins | **script running on the same origin** (XSS, a malicious extension): it can call `decrypt` with the key like the app does |
| **A strict CSP with Trusted Types and SRI** on the static client: `script-src` by hash, no inline script, `require-trusted-types-for 'script'`, `connect-src` limited to the user's servers, `frame-ancestors 'none'`; SRI on every file; **no third-party scripts** | most XSS (injected markup can't run script or reach the token APIs), tampered CDN files | a compromised build or hosting of the client itself (the central origin is a high-value target: signed releases and reproducible builds are the answer) |
| **Per-server revocation from `/account`** ("Your devices" signs out one client; admins revoke users' sessions) | a lost or stolen device; a suspicious session | nothing it doesn't see: it depends on people checking |

**The same rules apply to the server-served web app's local data where relevant:** its pages live in OPFS in plain
SQLite (as the desktop's `client-*.db` files do on disk); a profile copy reveals them. Encrypting OPFS databases with a
non-extractable key is possible later (SQLite page encryption in the worker) and is noted, not built. The web app holds
no token today (HttpOnly cookie).

## 10. Memory

### A37. Server RAM with filtered sync

**Measured in M8.10** (2026-11-18, native release build, deploy.md §10 "RAM"): idle 17.8 MB; 50 simulated sessions 44.5 MB
(peak 50.2); a 10,000-page workspace streamed as 10 full feeds at once peaks at 167.7 MB, 128.4 MB 10 s later. Earlier,
in M3: idle ~12 MB, peak 47–60 MB under 20k pushes and 10 pulling clients. Estimates for M8 (**to be
measured**, like every server milestone):

| Part | Estimate | Bound by |
|---|---|---|
| `accounts.db` connection, session LRU (1,000), throttle buckets, presence | 2–4 MB | caps |
| Per open workspace: writer thread, 2 reader connections, SQLite page caches | 2–6 MB (readers' caches at 1 MB) | idle close after 10 min; 32 open by default |
| Per open workspace: **access state** (page ordinals, parent array, live type memberships, ACL entries, type grants) | ~0.5–1 MB at 10k pages; copy-on-write snapshots per commit share all unchanged parts | open workspaces |
| Per **live replica**: scope set (a bitset over page ordinals: 1.25 KB at 10k pages, plus small type and saved-view sets), notification bookkeeping | ~2–4 KB → 300 replicas < 1.5 MB | sockets |
| `resolveAll` per feed or access change | O(pages) CPU, ~50 KB transient | feed limits |
| Feed streams | ~64 KB buffers + ~256 KB gzip state each, rows streamed from SQLite | 4 full diffs at once, socket cap |
| Rename follow-ups planned by the server (A22) | one scan of formula-bearing rows per rename, a few MB transient at 10k pages, rare | one writer |
| Argon2id | 19 MiB per hash → ≤ 38 MB transient | semaphore of 2 |
| WebSockets (CIO buffers) | ~50–100 KB each → 300 ≈ 15–30 MB | 300 server-wide |
| **Disk**, not RAM: `row_versions` (~60 B per content row: 300k rows ≈ 18 MB), CVRs (two generations of scope ids per replica), departures | — | compaction |

- **Gone from the first version:** server-side share rendering (≤ 24 MB) and its 16 MB cache.
- **Small team** (10 users, 20 workspaces of which 5 open, 30 sockets, a few anonymous link viewers): idle **~25–35
  MB**; peak with two logins, a full diff and a bulk change **~90–120 MB**.
- **Ceiling at the default caps** (32 open workspaces, 300 sockets, 2 hashes, 4 full diffs): **~180–220 MB**, under the
  `MemoryMax=512M` of the deploy doc and comfortable on a 1 GB VPS. Admins can raise the caps (**proposed** (65)).
- **Measurements to add:** idle with 0/5/32 open workspaces; 300 sockets with live replicas; 20 parallel logins; 4
  concurrent full diffs of a 10k-page workspace; a grant of a 5,000-page subtree to 20 online guests; RSS after 1 h
  idle.

## 11. Data model, API, tests

### 11.1 `accounts.db` (schema version 1; forward-only migrations in `meta`)

```sql
CREATE TABLE users(id TEXT PRIMARY KEY, username TEXT NOT NULL UNIQUE, display_name TEXT NOT NULL,
  server_role TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL, password_changed_at INTEGER,
  failed_logins INTEGER NOT NULL DEFAULT 0, next_attempt_at INTEGER, settings_json TEXT NOT NULL DEFAULT '{}');
CREATE TABLE credentials(id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id), kind TEXT NOT NULL,
  data TEXT NOT NULL, created_at INTEGER NOT NULL, last_used_at INTEGER, used_at INTEGER);
CREATE INDEX credentials_user ON credentials(user_id, kind);
CREATE TABLE sessions(id TEXT PRIMARY KEY, secret_hash BLOB NOT NULL UNIQUE, previous_secret_hash BLOB,
  previous_valid_until INTEGER, kind TEXT NOT NULL, user_id TEXT REFERENCES users(id), link_id TEXT,
  device_name TEXT NOT NULL, created_at INTEGER NOT NULL, last_seen_at INTEGER NOT NULL, last_seen_ip TEXT,
  expires_at INTEGER NOT NULL, idle_expires_at INTEGER NOT NULL, recent_auth_at INTEGER, csrf_token TEXT NOT NULL,
  display_name TEXT, revoked_at INTEGER, revoked_reason TEXT);
CREATE INDEX sessions_user ON sessions(user_id, revoked_at);
CREATE INDEX sessions_link ON sessions(link_id, revoked_at);
CREATE TABLE login_challenges(id TEXT PRIMARY KEY, user_id TEXT NOT NULL, state TEXT NOT NULL, attempts INTEGER NOT NULL,
  expires_at INTEGER NOT NULL, app_request_json TEXT);
CREATE TABLE app_codes(code_hash BLOB PRIMARY KEY, user_id TEXT NOT NULL, challenge TEXT NOT NULL, device_name TEXT NOT NULL,
  expires_at INTEGER NOT NULL);
CREATE TABLE organizations(id TEXT PRIMARY KEY, name TEXT NOT NULL, created_at INTEGER NOT NULL, deleted_at INTEGER,
  settings_json TEXT NOT NULL DEFAULT '{}');
CREATE TABLE org_members(org_id TEXT NOT NULL REFERENCES organizations(id), user_id TEXT NOT NULL REFERENCES users(id),
  role TEXT NOT NULL, added_by TEXT, added_at INTEGER NOT NULL, PRIMARY KEY(org_id, user_id));
CREATE INDEX org_members_user ON org_members(user_id);
CREATE TABLE workspaces(id TEXT PRIMARY KEY, name TEXT NOT NULL, owner_kind TEXT NOT NULL, owner_id TEXT NOT NULL,
  created_at INTEGER NOT NULL, deleted_at INTEGER, quota_bytes INTEGER);       -- the registry; settings live in the file
CREATE INDEX workspaces_owner ON workspaces(owner_kind, owner_id);
CREATE TABLE workspace_index(user_id TEXT NOT NULL, workspace_id TEXT NOT NULL, relation TEXT NOT NULL,
  PRIMARY KEY(user_id, workspace_id));                                          -- member | guest; a rebuildable cache (A11)
CREATE TABLE links(id TEXT PRIMARY KEY, workspace_id TEXT NOT NULL, target_kind TEXT NOT NULL, target_id TEXT NOT NULL,
  options_json TEXT NOT NULL DEFAULT '{}', audience TEXT NOT NULL, password_hash TEXT, expires_at INTEGER,
  token_hash BLOB NOT NULL UNIQUE, status TEXT NOT NULL, created_by TEXT NOT NULL, created_at INTEGER NOT NULL,
  revoked_at INTEGER, failed_unlocks INTEGER NOT NULL DEFAULT 0, next_unlock_at INTEGER);
CREATE INDEX links_target ON links(workspace_id, target_kind, target_id);
CREATE TABLE link_unlocks(session_id TEXT NOT NULL, link_id TEXT NOT NULL, at INTEGER NOT NULL, PRIMARY KEY(session_id, link_id));
CREATE TABLE kept_links(user_id TEXT NOT NULL, link_id TEXT NOT NULL, at INTEGER NOT NULL, PRIMARY KEY(user_id, link_id));
CREATE TABLE one_time_links(token_hash BLOB PRIMARY KEY, kind TEXT NOT NULL,   -- invite | reset | setup
  user_id TEXT, payload_json TEXT NOT NULL, created_by TEXT, created_at INTEGER NOT NULL, expires_at INTEGER,
  used_at INTEGER, revoked_at INTEGER);
CREATE TABLE notifications(id TEXT PRIMARY KEY, user_id TEXT NOT NULL, kind TEXT NOT NULL, payload_json TEXT NOT NULL,
  created_at INTEGER NOT NULL, read_at INTEGER);                                -- InAppNotifier (A6)
CREATE TABLE server_settings(key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE audit_events(id INTEGER PRIMARY KEY, at INTEGER NOT NULL, actor_user_id TEXT, actor_session_id TEXT,
  actor_kind TEXT NOT NULL, ip_coarse TEXT, org_id TEXT, workspace_id TEXT, action TEXT NOT NULL, target_kind TEXT,
  target_id TEXT, detail_json TEXT NOT NULL DEFAULT '{}');
CREATE INDEX audit_at ON audit_events(at);
CREATE INDEX audit_org ON audit_events(org_id, at);
CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT NOT NULL);
```

### 11.2 Workspace files (server schema 10)

```sql
CREATE TABLE workspace_settings(key TEXT PRIMARY KEY, value TEXT NOT NULL);     -- A9's WorkspaceSettings
CREATE TABLE access_members(user_id TEXT PRIMARY KEY, role TEXT NOT NULL, added_by TEXT, added_at INTEGER NOT NULL);
CREATE TABLE access_entries(page_id TEXT NOT NULL, subject_kind TEXT NOT NULL, subject_id TEXT NOT NULL,
  level TEXT NOT NULL, set_by TEXT, set_at INTEGER NOT NULL, PRIMARY KEY(page_id, subject_kind, subject_id));
  -- schema 15: + property_access TEXT (hidden | read | edit; NULL = the subject's default), A16
CREATE INDEX access_entries_subject ON access_entries(subject_kind, subject_id);
CREATE TABLE type_grants(type_id TEXT NOT NULL, subject_kind TEXT NOT NULL, subject_id TEXT NOT NULL,
  schema_level TEXT NOT NULL, pages_level TEXT NOT NULL, PRIMARY KEY(type_id, subject_kind, subject_id));
CREATE TABLE access_log(id INTEGER PRIMARY KEY, after_sequence INTEGER NOT NULL, actor TEXT NOT NULL, at INTEGER NOT NULL,
  command_json TEXT NOT NULL);
CREATE TABLE page_ordinals(page_id TEXT PRIMARY KEY, ord INTEGER NOT NULL UNIQUE);   -- bitset positions (A37)
CREATE TABLE row_versions(entity_kind TEXT NOT NULL, entity_id TEXT NOT NULL, scope_kind TEXT NOT NULL,
  scope_id TEXT NOT NULL, changed_at INTEGER NOT NULL, PRIMARY KEY(entity_kind, entity_id));
CREATE INDEX row_versions_scope ON row_versions(scope_kind, scope_id, changed_at);
CREATE TABLE row_departures(entity_kind TEXT NOT NULL, entity_id TEXT NOT NULL, from_scope_kind TEXT NOT NULL,
  from_scope_id TEXT NOT NULL, at INTEGER NOT NULL);
CREATE INDEX row_departures_at ON row_departures(from_scope_kind, from_scope_id, at);
CREATE TABLE replicas(id TEXT PRIMARY KEY, principal_key TEXT NOT NULL, device_id TEXT, mode TEXT NOT NULL,
  acked_generation INTEGER NOT NULL, created_at INTEGER NOT NULL, last_feed_at INTEGER NOT NULL);
CREATE TABLE replica_scopes(replica_id TEXT NOT NULL, generation INTEGER NOT NULL, scope_kind TEXT NOT NULL,
  scope_id TEXT NOT NULL, PRIMARY KEY(replica_id, generation, scope_kind, scope_id));
CREATE TABLE bulk_marks(mark TEXT PRIMARY KEY, type_id TEXT NOT NULL, property_id TEXT, row_count INTEGER NOT NULL);
ALTER TABLE devices ADD COLUMN session_id TEXT;
ALTER TABLE operations ADD COLUMN author_link_id TEXT;      -- author_id exists already (reserved in M3), now filled
-- meta gains 'incarnation' (A33)
```

Replicas unused for 90 days are deleted with their scope sets (their device gets a full diff if it returns).

**Built in M8.2:** schema 10 holds `row_versions` (backfilled with `changed_at = 0`), `row_departures` (plus an index on
`at`), `replicas` (plus `pending_generation`, `last_through_sequence`, `last_feed_rows`, `last_feed_removals`,
`feed_count` for sync health) and `replica_scopes`, `devices.incarnation`, and `meta.incarnation` /
`meta.departures_kept_from`. The access tables, `page_ordinals`, `bulk_marks`, `workspace_settings`,
`devices.session_id` and `operations.author_link_id` come with M8.3/M8.4 as schema 11 and later. The client
(migration 13) stores the cursor in `sync_state.feed_cursor` and its own confirmed operations in `operation_log`
(`device_sequence` key); `pages.detached_root` comes with M8.3.
**Built in M8.3:** schema 11 adds `workspace_settings`, `access_members`, `access_entries`, `type_grants`, `access_log`,
`bulk_marks` (with `page_id`) and `replica_scopes.level`; `operations.author_id` is filled with the principal key
(`system` for server operations). `page_ordinals`, `devices.session_id` and `operations.author_link_id` are not built
(G32, M8.4, M8.5). Client migration 14 adds `access_levels(scope_kind, scope_id, level, changed_at)`; the feed header's
role, rights and `complete` go to `sync_state`. `pages.detached_root` is not built while
`AccessDisclosure.SEND_DETACHED_ROOT_FLAG` is false (a detached root reads like a top-level page).
**Client:** content tables unchanged; `sync_state` stores the cursor instead of `last_applied_sequence`; pages gain a
client-only `detached_root` column (A15); staging tables for feeds; the app's settings store gains the accounts
registry.

### 11.3 HTTP API

HTML (server-rendered, no JS, CSRF tokens on every form):

| Route | Purpose |
|---|---|
| `GET/POST /login`, `GET/POST /login/2fa`, `POST /logout`, `GET/POST /reauth` | browser sign-in, step-up |
| `GET /login/app`, `POST /login/app/confirm` | app sign-in in the browser (A36) |
| `GET/POST /setup/{token}`, `GET/POST /invite/{token}`, `GET/POST /signup`, `GET/POST /reset/{token}` | A5, A6, A12 |
| `GET /account`, `POST /account/password`, `GET/POST /account/2fa`, `POST /account/2fa/disable`, `POST /account/recovery-codes`, `GET /account/sessions`, `POST /account/sessions/{id}/revoke` | the user's own security settings |
| `GET /s/{token}`, `POST /s/{token}/unlock`, `GET /s/l/{linkId}` | links: gate, then the app shell (A25) |
| `GET/POST /admin/**` | A31 |

JSON (`/api/v1`, bearer or cookie; JSON bodies; `Origin` checked):

| Route | Purpose |
|---|---|
| `GET /health` | adds `mode`, `name` |
| `POST /auth/app/token`, `POST /session/rotate`, `POST /session/logout`, `GET /session` | A3, A25, A36 |
| `GET /me`, `GET /sessions`, `DELETE /sessions/{id}`, `POST /sessions/revoke-others` | account, devices |
| `GET /orgs`, `POST /orgs`, `PATCH /orgs/{id}`, `GET/POST/PATCH/DELETE /orgs/{id}/members[/{userId}]`, `GET /orgs/{id}/guests`, `DELETE /orgs/{id}/guests/{userId}`, `GET /orgs/{id}/links`, `GET /orgs/{id}/audit` | A8, A32 |
| `GET /workspaces`, `POST /workspaces`, `PATCH /workspaces/{id}`, `POST /workspaces/{id}/leave`, `POST /workspaces/{id}/join`, `POST /workspaces/{id}/transfer` | A9 |
| `GET/POST/PATCH/DELETE /workspaces/{id}/members[/{userId}]` | workspace Admins |
| `GET /w/{id}/pages/{pageId}/access`, `PUT /w/{id}/pages/{pageId}/access/{subject}`, `DELETE …/access/{subject}`, `GET /w/{id}/access/preview?subject=` | share dialog, View as (A23, A26) |
| `GET/PUT/DELETE /w/{id}/types/{typeId}/grants[/{subject}]` | type grants (A13) |
| `POST /w/{id}/links`, `PATCH /links/{id}`, `POST /links/{id}/reset`, `DELETE /links/{id}`, `POST /links/{id}/keep`, `DELETE /links/{id}/keep` | A24, A25 |
| `GET /users/lookup?username=` | exact match (A26) |
| `GET /shared-with-me` | pages granted to the user and kept links |
| `GET /notifications`, `POST /notifications/{id}/read` | A6 |
| `GET /templates/{linkId}` | type template bundle (A26) |
| `POST /w/{id}/operations`, `GET /w/{id}/feed`, `GET /w/{id}/pages/{pageId}/history` | sync (A18, A22) |
| `WS /sync` | feed notifications, page subscriptions, presence, access changes (A27, A28) |

New error codes: `notFound`, `readOnly`, `notPossible`, `undoConflict`, `sessionRevoked`, `setupRequired`,
`reauthRequired`, `quotaExceeded`, `rateLimited`, `upgradeRequired`.

### 11.4 Tests

- **Core:** `AccessResolutionTest` with the oracle (A14); `FootprintTest` (one case per kind, enumerated from
  `ChangeSerializer.knownKinds`, so a new kind without a case fails); the footprint fuzz (A19); `scopeOf` for every
  row kind; the pure feed diff (`computeFeed(acked, now, changed, departures)`) unit and property tests;
  schema-closure tests (A16); row-local versions (conflict detection unchanged on the M3 conflict tests); the
  server-side rename follow-up planner (hidden targets rewritten in the same commit; G23's race tests on rows);
  `BulkIntact` on the server; template bundle round trip and `planImportTemplate`.
- **Crypto:** Argon2id RFC 9106 vectors (native, JVM), PHC, rehash; TOTP RFC 6238, window, replay; recovery codes;
  AEAD round trip and tamper; cursor sealing.
- **Server:** login flows, sessions with a fake clock, rotation and theft detection, revoke closes sockets, CSRF on
  every form, re-auth, invites, sign-up, reset links, the CLI against a running server's directory, migration (A12),
  organizations and roles, guests appearing and disappearing with grants, the A11 write order with crashes injected
  between files, link gate (audiences, password, throttle, expiry, revoke kicks sockets), kept links, backups and
  incarnation reset, audit events for every action (enumerated).
- **Leak suites** (A35): route isolation, canaries, `FilteredSyncSimulation`, noninterference, fast-path equivalence,
  cursors, revocation.
- **App:** feed integration with rebase (rows instead of operations), staging of large diffs, purge completeness (A21),
  scoped mode for link sessions with the in-memory replica, workspace switching, read-only and value-only editing
  (A16), access-lost dialogs, sign-in per platform.
- **RAM measurements** (A37).

## 12. Build order, mockups, stubs

**Backend milestones** (each green and committed before the next; the order the user asked for: the permission core
and filtered sync first, scoped web sessions next, then organizations and the admin panel):

1. **M8.1 Permission core** (core only, no server change): `AccessLevel`, `Subject`, `resolveAccess` and
   `resolveAll` with the oracle tests (A14); `Scope` and `scopeOf` (A15); `Footprint` for all 58 kinds, `AccessPolicy`,
   `FootprintTest` and the footprint fuzz against in-memory states (A19, A20); the schema closure (A16); the pure
   `computeFeed`. The leak-suite skeleton starts here.
2. **M8.2 The row feed** (**built** 2026-11-16, A18 "Built in M8.2") on today's single-workspace server, every principal complete: row-local versions (OPS 14),
   `row_versions`, replicas and CVRs, sealed cursors (libsodium AEAD through the crypto `expect`/`actual`), the feed
   endpoint, client integration with rebase on rows and staging, the snapshot endpoint and `410` removed, the
   convergence simulation on the feed. The desktop keeps working.
3. **M8.3 Authorization and filtering** (**built** 2026-11-16, "Built in M8.3" after A23): the access tables and in-memory access state with per-commit snapshots,
   access commands (driven by tests and a local-mode debug API first), the footprint check and row audit in the
   writer, the filtered feed with backfill and purge, per-replica notifications, server-side rename follow-ups,
   `BulkIntact` on the server, refusal rules. **Gate:** canaries, `FilteredSyncSimulation`, noninterference and
   fast-path equivalence green.
4. **M8.4 Accounts, minimal:** `accounts.db`, users, Argon2id, sessions, throttling, `/login`, the setup link and the
   migration (A12), `WorkspaceRegistry`, workspace paths, the multiplexed socket with page subscriptions, workspace
   members and roles, the app's per-workspace databases, the app sign-in (after the user's decision, A36; the web app
   signs in by cookie meanwhile).
5. **M8.5 Links and scoped web sessions:** `links`, the gate with password and throttle, link sessions, kept links,
   scoped mode with the in-memory OnDemand replica, revocation that kicks sockets; the share dialog API and View as.
6. **M8.6 Organizations:** organizations and roles, organization-owned workspaces, implicit admins, guests, `orgAccess`,
   the organization admin API; type grants and type shares (pages, template).
7. **M8.7 Identity completion:** TOTP and recovery codes, `/account`, invites, sign-up, reset links, the CLI, the
   in-app notifier.
8. **M8.8 Administration:** the server admin panel, the audit log, backups (A33: on by default, everything from the panel).
9. **M8.9 Presence** (A28).
10. **M8.10 Hardening:** the web app's CSP, the deploy doc with the proxy configs, the limits, the RAM measurements
    (A37). **Built** 2026-11-18 (the limits, the storage quota, G43, G45 and the RAM measurements: "Built in M8.10"; the CSP
    and the deploy doc came with the security review of 2026-11-17).

**Screens that need mockups from the user** (UI is reviewed before it is built):

| Screen | Contents | Backend |
|---|---|---|
| Login and 2FA (HTML) | `/login`, `/login/2fa`, `/reauth`, `/login/app` confirm, `/setup`, `/invite`, `/signup`, `/reset`, `/account` (password, optional 2FA enrolment with QR and recovery codes, sessions). **Draft:** [ui-login.md](ui-login.md), mockup `mockups/login.html` (awaiting review) | A1–A6 |
| Link password gate (HTML) | the password page, the generic 404 | A25 |
| Scoped link view (app) | what a link holder sees: header, the link's page tree, level, "Visitor" name prompt, not-connected banner | A25 |
| Share dialog (app) | who has access with inherited rows, levels, members cap, people picker, links (audience, level, password, expiry, copy, reset, revoke), View as, schema note; the type share dialog (pages / template) | A13, A23–A26 |
| Workspace and organization switcher (app) | personal workspaces, organizations and their workspaces, Shared with me, New workspace, Add server, view-only badges | A9, A27, A36 |
| Members (app) | workspace members and roles, "Admins via <organization>", guests, invite | A9, A32 |
| Organization settings (app) | members, guests, workspaces, settings, links, audit | A32, A34 |
| Settings (app) | servers and accounts, devices, Account & security; also first run, Add server, signed out. **Draft:** [ui-login.md](ui-login.md) §4 | A3, A36 |
| Access-change dialogs (app) | lost access to a page or workspace, became view-only with unsaved changes, Export my changes | A21 |
| Presence (app) | initials on the page header, colours, guests | A28 |
| Server admin panel (HTML) | the pages of A31 | A30–A34 |

**TEMPORARY stubs** for the UI (one seam, `app/…/accounts/AccountBackend.kt`, like databases.md §14):

| UI can stub (TEMPORARY) | How | Replaced by |
|---|---|---|
| Signed-in account, `/me` | a fixed user "you" | A1, A3 |
| Servers, sign-in, devices | the configured server plus "This device"; "Sign in" sets the stub user; two fake devices | A3, A36 |
| Workspaces, organizations, switcher | one workspace per server, one fake organization with an in-memory workspace entry | A8, A9 |
| Levels and value-only editing | debug toggles "view-only page" and "page-only editor" on the open page, using core's `AccessPolicy` for what to disable | A13, A16 |
| Members, guests | in-memory lists; lookup accepts anything | A9, A32 |
| Share dialog | an in-memory ACL per page, resolved with core's real `resolveAccess`; links get `https://example.invalid/s/<random>` | A13, A24, A26 |
| Scoped link view | debug action "Open as link holder" runs scoped mode over the current workspace filtered by core's `resolveAll` for a fake link subject | A25 |
| Shared with me | empty, or the stub links | A25 |
| Access-change dialogs | debug actions "simulate lost access", "simulate view-only" | A21 |
| Presence | a fake second viewer | A28 |

Not stubbable: the HTML pages are server code from the start; their mockups are static HTML the server reproduces.

## UI-facing API

The functions the screens of §12 are built against, designed from what each screen shows and lets the user do. Pure
permission queries live in core `io.hiki.core.access` and are **built in M8.1** (each has KDoc with an example); the
server serves the same answers through its JSON API in the milestone named. Functions of later milestones are given as
signatures here so those milestones implement exactly them. Every answer that can be refused carries a **reason** the
UI explains (`CommandRefusalReason`, `Refusal`, `RefusedChangeCause`), and anything about hidden things reads as
"not found" without detail (A19, A23).

**Offline is first-class** (the user, 2026-11-16). `AccessPolicy` decides **locally**, over the device's replica of its
own grants (`AccessPolicy(facts, tree, AccessBasis.replica(connected, asOf))`); the UI enables and disables controls
from it with no online check, ever. `policy.isPossiblyStale` (and `PageCapabilities.possiblyStale`) says the answer may
be behind the server, so the UI can show "Access as of 10:42"; it never blocks editing. Edits made offline under access
that was revoked meanwhile are judged by the server on reconnect and kept as the user's work (A21, M8.2/M8.3); the UI
explains each refusal with `explainRefusedChange`.

### Editor and page header (every screen that edits)

| Needs | Function | Milestone |
|---|---|---|
| My level on this page; read-only editor; hide "Share" if I can't | `AccessPolicy.level(page)`, `capabilitiesOn(page)` → `PageCapabilities(level, view, comment, edit, share, createSubpages, possiblyStale)` | M8.1 |
| Value-only editing: which schema menus to disable (add choice, rename property) | `AccessPolicy.canEditSchema(type)`, `canViewSchema(type)`, `schemaLevel(type)` | M8.1 |
| New top-level page, new type, saved views | `canCreateTopLevel`, `canCreateTypes`, `canEditSavedViews` | M8.1 |
| Would this edit be refused? (disable before queueing) | `AccessPolicy.check(change.footprint(view))` → `FootprintVerdict.Allowed` / `Refused(NotFound \| ReadOnly \| SystemOnly)` | M8.1 |
| "Why can't I edit this?" | `explainAccess(facts, page, tree)` → `AccessExplanation(level, reasons, decisive)`; reasons: role baseline (with the members cap and its page), entries (own or "via <page>"), type shares, Admin, description page | M8.1 |
| Is this based on stale access? | `AccessPolicy.isPossiblyStale`, `AccessBasis(current, asOf)` | M8.1 |

### Share dialog (A26)

| Needs | Function | Milestone |
|---|---|---|
| Who has access, own and inherited rows ("via Projects"), with source and level | `shareDialog(page, policy)` → `ShareDialogModel.people: List<ShareRow.Person(EffectiveEntry(subject, level, EntrySource(page, inherited)), editable)>`; raw list `effectiveEntries(page, tree)` | M8.1 |
| The members row and its cap | `ShareDialogModel.members: ShareRow.Members(cap: EffectiveEntry?)` | M8.1 |
| Access through type shares ("via the type Book") | `ShareDialogModel.typeShares` | M8.1 |
| My own access and why ("You have full access") | `ShareDialogModel.yourAccess: AccessExplanation`, `canShare` | M8.1 |
| May I change this row? If not, why | `ShareRow.editable: CommandVerdict` (`NeedsFullAccess`, `LinkCannotHaveFull`, `DescriptionPage`, `TooManyEntries`, `NotVisible`) | M8.1 |
| Grant, change a level, restrict, revoke (back to inherited) | `AccessCommand.SetEntry(page, subject, level?)`; check with `AccessPolicy.authorize(command)`; apply with `AccessState.applying(command)` (stub: in memory); server `SyncService.applyAccessCommand(actorKey, command)` → `AccessCommandResult.Applied \| Refused(reason)` (`reason.refusal` is what the API answers); TEMPORARY local-mode `POST /api/v1/debug/access {"command", "actor"}` and `GET …?principal=` (what a principal may see), with `Hiki-Debug-Principal` on feeds and pushes; the share dialog's JSON API comes with M8.4/M8.5 | M8.1 (pure), M8.3 (writer, debug API) |
| Members and roles (the members screen, later) | `AccessCommand.SetMember(userId, role)`, `RemoveMember(userId)`; `authorize` refuses non-Admins (`NeedsWorkspaceAdmin`) | M8.3 (core and writer), M8.4 (API) |
| What changes if I lower someone's level? Am I locking myself out? | `previewCommand(command, actor, tree, affected)` → `AccessChangePreview(verdict, actor, affected: List<PrincipalImpact(pageBefore, pageAfter, pagesGained, pagesLost, pagesChanged)>, lowersOwnAccess, losesOwnShareRight)`; counts only pages the actor can see | M8.1 |
| "People you share with also see these type definitions" | `ShareDialogModel.typesSharedAlong` | M8.1 |
| View as (a subject's view within mine) | `viewAs(subjectFacts, callerPolicy)` → `AccessMap` | M8.1; API `GET …/access/preview?subject=` M8.5 |
| People picker (lookup) | `GET /api/v1/w/{id}/people?query=` → `PeopleResponse(people: [PersonSummary(userId, username, name, kind: member \| user)])` (members by prefix, plus the exact username; members only) | **built M8.4b** |
| Links: audience, level, password, expiry, copy, reset, revoke | `LinkSummary(linkId, pageId, level, audience, hasPassword, expiresAt, createdBy, lastUsedAt)`; `POST/PATCH/DELETE …/links` | M8.5 |
| Type share dialog (pages / template) | `AccessCommand.SetTypeGrant(type, subject, schema, pages)`; `authorize` refuses non-Admins (`NeedsWorkspaceAdmin`) | M8.1 (pure), M8.6 (API) |

### Members (A9, A32)

| Needs | Function | Milestone |
|---|---|---|
| Members and roles, "Admins via <organization>", guests | `GET /api/v1/w/{id}/members` → `MembersResponse(members: [MemberSummary(userId, username, name, role, roleSource: direct \| ownerUser \| orgAdmin, addedBy, addedAt, lastActiveAt)], guests: [GuestSummary(userId, username, name, pagesVisible, pagesEditable)], canAdminister)`; guests and `lastActiveAt` for Admins only; 404 for guests | **built M8.4b** (members, guests); M8.6 (`orgAdmin`) |
| What each member or guest can reach ("12 pages, 3 editable") | `reachOf(facts, tree)` → `AccessReach(levels, countsByLevel, roots, schemaTypes, savedViews)` | M8.1 |
| Change a role, remove a member, invite | `POST …/members` `AddMemberRequest(username, role, mayAddAgents)`, `PATCH …/members/{userId}` `ChangeMemberRoleRequest(role)`, `DELETE …/members/{userId}` → the `MembersResponse` after it; refusals `AccessRefusalBody(error, reason)` (`readOnly` + `needsWorkspaceAdmin`, `notPossible` + `ownerRole`, 404 unknown user or not a member; organization workspaces: `guestsNotAllowed`, `needsOrgAdmin`); `canAdministerWorkspace` / `MembersResponse.canAdminister` gates the controls; `canAddToOrganization`, `guestsAllowed`, `MemberSummary.orgGuest` | **built M8.4b** (organization guests 2026-11-17) |
| What a role change would do | `previewCommand` for entries; for roles: `previewRoleChange(member, newRole, tree, actor?): PrincipalImpact` (same counts, facts with the new role; `newRole` null previews a removal) | **built M8.4b** (core) |

### Workspace header, footer and switcher (server side; the app's seam is `AccountBackend`)

| Needs | Function | Milestone |
|---|---|---|
| The switcher: my workspaces, personal / organizations / Shared with me | `GET /api/v1/workspaces` → `WorkspacesResponse(workspaces: [WorkspaceSummary(id, name, relation, role, ownedByMe, ownerKind, organizationId, organizationName, icon)])` (members first, then guests, by name) | **built M8.4b** (organizations M8.6) |
| The sidebar header and footer: name, icon or initials, "Personal" or the organization | `GET /api/v1/w/{id}` → `WorkspaceMetadata` (the icon for members and guests; `organizationName` null → "Personal"; guests of an organization workspace get its name too, 2026-11-17) | **built M8.4b** (guests since 2026-11-17) |
| The icon itself | `GET /api/v1/w/{id}/icon?v=<hash>` (PNG, members and guests, cache by hash; 404 for anyone else) | **built M8.4b** (guests since 2026-11-17) |
| Set or remove the icon (workspace Admins) | `PUT /api/v1/w/{id}/icon` (raw image; `x`, `y`, `size`) → `WorkspaceMetadata`; 422 `ImageRefusalBody(error: imageTooLarge \| imageUnsupportedType \| imageSvg \| imageTooManyPixels \| imageUndecodable, bytes)`; `DELETE` → `WorkspaceMetadata` | **built M8.4b** (real encoder since the served-pages merge, G48) |
| New workspace | `POST /api/v1/workspaces` `CreateWorkspaceRequest(name)` → 201 `WorkspaceSummary` | **built M8.4b** |

### App identity (sidebar header, footer, switcher, sign-in card; the app's `AccountBackend`, built M8.4b)

The seam `app/…/accounts/AccountBackend.kt` (real `HikiAccountBackend`, TEMPORARY `StubAccountBackend`); KDoc on each.

| Needs | Function | Milestone |
|---|---|---|
| Sign-in card: one button, the browser, waiting, signed in | `signInState: StateFlow<AppSignInState>` = `NotSignedIn` \| `WaitingForBrowser(serverName, url)` with `cancel()`, `reopenBrowser()` \| `SignedIn(server, workspaces)` \| `Failed(SignInFailure: Cancelled \| TimedOut \| BrowserUnavailable(url) \| DifferentAccount(username) \| RateLimited(s) \| NotAvailable \| Error)`; `beginSignIn(ServerCheck.Found)`, `beginSignInAgain(serverKey)`, `resetSignIn()` | **built M8.4b** |
| Add server: check the address | `checkServer(address)` → `ServerCheck` (`Found`, `Unreachable`, `CertificateNotTrusted`, `NotHiki`, `SetupRequired`, `LocalMode`, `ServerTooOld`, `AppTooOld`, `AlreadyConnected`, `InsecurePublicAddress`, `InvalidAddress`) | **built M8.4b** |
| Sidebar footer and header | `currentIdentity: StateFlow<CurrentIdentity?>` (`user: IdentityUser(displayName, username, initials)`, `workspace: IdentityWorkspace(id, name, initials, iconHash)`, `organizationLabel` (organization or "Personal"), `status: IdentityStatus` = `SignedOut(SignedOutState)` \| `UpToDate` \| `Syncing` \| `Offline` \| `NeedsAttention` \| `LocalOnly`) | **built M8.4b** |
| Switcher | `switcher: StateFlow<List<SwitcherSection(server, personal, organizations: [OrganizationWorkspaces], sharedWithMe)>>`; `workspaces(serverKey, refresh)`, `createWorkspace`, `openWorkspace(serverKey, id)` → `WorkspaceOpening`, `currentWorkspace` | **built M8.4b** |
| Workspace icon | `workspaceIcon(serverKey, id)` → `WorkspaceIconImage.Image(png, hash)` \| `Initials(text)` (fetched with the session, cached by hash per server); `setWorkspaceIcon(serverKey, id, bytes, IconCrop?)`, `removeWorkspaceIcon` → `IconChange` (`Done`, `Refused(IconProblem, bytes)`, `NotAllowed`, `SignedOut`, `Unavailable`) | **built M8.4b** |
| Signed out with the reason; sign in again | `signedOut: StateFlow<SignedOutState?>` (`SignedOutReason`, `endedByDevice`, `username`, `canSignIn`); `signInAgain`, `signOut(serverKey, removeLocalData)`, `removeServer` | **built M8.4b** |
| Servers and accounts; devices | `servers: StateFlow<List<ServerSummary>>`; `account(serverKey)`, `devices`, `signOutDevice`, `signOutOtherDevices` → `AccountCallResult`; `browserPageUrl(serverKey, AccountPage)` | **built M8.4b** |
| Workspace lost (A21) | `workspaceLost: SharedFlow<WorkspaceLostEvent(…, unsyncedChanges, exportChanges())>`; `discardLostWorkspace(event)` | **built M8.4b** |
| Workspace settings → General → Name | `renameWorkspace(serverKey, id, name)` → `AccountCallResult<WorkspaceEntry>` (`Refused("invalidName" \| "readOnly")`); `PATCH /api/v1/w/{id}` `RenameWorkspaceRequest(name)`, Admins, 1–100 characters | **built** (app side, 2026-11-17) |
| "…then approve jan-thinkpad." | `AppSignInState.WaitingForBrowser.deviceName` (the `device` parameter of its URL) | **built** (app side, 2026-11-17) |
| Page subscriptions for the editor (A27) | `SessionSync.openPageSubscription(pageId)` / `closePageSubscription` (≤ 8; `PageSubscriptionResult`); lost pages arrive in `accessNotice` | **built M8.4b** |
| Several accounts: which row is which account | `ServerSummary.accountKey` (one row per account; the server's first account has the server's key), `accountKey` on `WorkspaceEntry`, `WorkspaceOpening`, `CurrentIdentity`, `SignedOutState`, `WorkspaceLostEvent`; every account call (`account`, `devices`, `signOut`, `signInAgain`, `workspaces`, `openWorkspace`, icons…) takes the account key (a server key names the first account) | **built** 2026-11-17 |
| The switcher grouped server → account → workspaces; Add account; Add server | `accountSwitcher: StateFlow<AccountSwitcher(servers: [SwitcherServer(serverKey, kind, origin, host, displayName, accounts: [SwitcherAccount(summary, section, isActive)], canAddAccount)], canAddServer)>`; pure `AccountSwitcher.of(sections, activeAccountKey, capabilities)` | **built** 2026-11-17 (TEMPORARY grouped list in the UI) |
| "Add account to <server>…" | `addAccount(serverKey, onWaiting)` → `SignInOutcome` (`SignedIn` with the new or resumed account's row; `NotAvailable` without `canAddAccounts`); `beginAddAccount(serverKey)` into `signInState` | **built** 2026-11-17 |
| "Remove this account from this device" | `removeAccount(accountKey)` (sign out, its databases deleted, forgotten; the server's other accounts stay) | **built** 2026-11-17 |
| What may be added (web: home server only) | `capabilities: AccountCapabilities(canAddServers, canAddAccounts)`; `AccountCapabilities.homeServerOnly` | **built** 2026-11-17 |
| Accounts that aren't open stay current | `HikiAccountBackend.runBackgroundRefresh(interval = 15 min)`, `refreshBackgroundAccounts()` | **built** 2026-11-17 |

### Organization settings (A32, A34)

| Needs | Function | Milestone |
|---|---|---|
| Members, roles, guests across workspaces | `GET /api/v1/orgs/{id}/members`, `…/guests` → `OrgMemberSummary(userId, name, orgRole, workspaces: Int)`, `GuestSummary` per workspace | M8.6 |
| Workspaces, `orgAccess`, settings | `OrgWorkspaceSummary(workspaceId, name, orgAccess, members: Int, guests: Int, links: Int)` | M8.6 |
| Links and their conditions | `LinkSummary` list per organization | M8.6 |
| Audit | `GET …/audit?cursor=` → `AuditEvent(at, actor, action, target)` | M8.8 |

### Scoped link view (A25)

| Needs | Function | Milestone |
|---|---|---|
| What the link shows: its page tree, the roots | `reachOf(PrincipalFacts(setOf(Subject.Link(id)), null), tree).roots`; stub: "Open as link holder" runs `resolveAll` for a fake link | M8.1 (pure), M8.5 (sessions) |
| View or edit (no share) | `AccessPolicy.capabilitiesOn(page)`; links never get Full | M8.1 |
| The type definitions the pages use | `AccessReach.schemaTypes` (the schema closure) | M8.1 |

### Access-change dialogs (A21)

| Needs | Function | Milestone |
|---|---|---|
| "You no longer have access to this page" / "became view-only" | app `SessionSync.accessNotice: StateFlow<AccessNotice?>` (`lostPages`, `nowViewOnly`, merged until `consumeAccessNotice(notice)`); storage `StoreEvent.Rebased.removedScopes`, `removedIds`, `accessChanged`; an open editor whose page is in `lostPages` closes. The socket's per-page `{"access":{"workspaceId","pageId","status":"lost"\|"changed"}}` and the workspace-level `lost` (core `SocketServerMessage`) | M8.3 (feed and notice), **built M8.4b** (socket) |
| My own access on this device (read-only editor, value-only editing, offline) | `SyncStorage.replicaAccess(): ReplicaAccessState?` (`complete`, `role`, `capabilities`, `levels`, `changedAt`, `confirmedAt`; null: never synced, no limits known); `ReplicaAccessState.policy(SyncStorage.pageNodes(), connected)` → the device's `AccessPolicy` (new offline pages inherit their parent's level); app `SessionSync.accessPolicy()` | M8.3 |
| Why was my offline change refused? | `explainRefusedChange(change, view, serverRefusal, whenMade, now, changedAt)` → `RefusedChangeExplanation(cause: AccessLost \| BecameViewOnly \| SchemaRightLost \| WorkspaceRightLost \| ItemMissing \| Unknown, pageId, typeId, levelWhenMade, levelNow, changedAt)`; `whenMade`/`now` from `ReplicaAccessState.policy` before and after the feed, `changedAt` from `ReplicaAccessState.changedAt[scope]`; a row purged from the device and refused `notFound` reads `AccessLost` | M8.1 (pure), M8.3 (inputs) |
| Export my changes / Discard | `recoverableChangesMarkdown(operations, titleOf)`, `SyncStorage.rejectedOperations()` (reasons now include `NotFound`, `ReadOnly`, `NotPossible`, `UndoConflict`, never a detail about hidden rows), `discardRejected(id)` (see "Sync") | M8.2 (functions), M8.3 (dialog reasons) |
| "Can't undo: you no longer have access" / undo after someone changed bulk values | undo groups naming purged rows are dropped (`UndoManager.dropGroupsMentioning(ids)`, wired by the session); a bulk undo refused `UndoConflict` offers "Undo anyway" (`UndoManager.force`, which sends `value.revertBulk` without `intact`) | M8.3 |

### Sync (M8.2; the sync indicator, its details, the offline banner, "Use the server's workspace?", conflicts)

Offline is a normal state, never an error: the UI reads one observable and never waits for the network.

| Needs | Function | Milestone |
|---|---|---|
| Indicator: synced, syncing, offline with N changes on this device, needs attention | `SyncClient.overview: StateFlow<SyncOverview>`: `UpToDate(lastSyncedAt)`, `Syncing(pendingChanges)`, `Offline(pendingChanges, lastSyncedAt, retryAt, error)`, `NeedsAttention(pendingChanges, reason: BlockedReason?, unsavedChanges)`; pure `SyncStatus.overview()`; the app's `SessionSync.details` (`SyncIndicator`) | M8.2 |
| Details dialog: last sync, pending changes, live connection | `SyncClient.status: StateFlow<SyncStatus>` (`pendingOperations`, `lastSyncedAt`, `rejectedOperations`, `connected`, `warning`) | M8.2 |
| "Sync now", "Try again" | `SyncClient.requestSync()`, `resume()`; app `SessionSync.syncNow()` | M3, M8.2 |
| "Use the server's workspace?" (a reset or another server) | `BlockedReason.WorkspaceChanged(localWorkspaceId, serverWorkspaceId)` in `overview`/`status`; confirm with `SyncClient.adoptServerWorkspace()` (pending changes are pushed first, refused ones kept); app `SessionSync.workspaceChange`, `adoptServerWorkspace()`, `dismissWorkspaceChange()` | M3, M8.2 |
| "Update Hiki" / "Update the server" / "Sign in again" | `BlockedReason.UpdateRequired`, `ServerTooOld`, `Unauthorized` | M8.2 |
| "N changes couldn't be saved": Show, **Export my changes**, Discard | `SyncClient(onOperationsRejected = …)`; `SyncStorage.rejectedOperations(): List<RejectedOperation(operation, reason, detail, rejectedAt)>`; `recoverableChangesMarkdown(operations, titleOf, pageOfBlock)`; `SyncStorage.discardRejected(operationId)`; app `SessionSync.rejectionNotice`, `keptUnsavedOperations()` | M8.2 (M8.3 adds the access reasons, `explainRefusedChange`) |
| Conflict copies appear | rows like any other (blocks starting with `⚠ Conflict copy:`, values of a `⚠ Conflict copy: <name>` property), arriving through `StoreEvent.Rebased` | M3, M8.2 |
| Views refresh after a sync | `LocalOperationWriter.events`: `StoreEvent.Rebased(touched, pulled, reapplied)` (the row diff, G5) | M8.2 |
| Access-change dialogs (M8.3 drives them) | the feed's `remove` and `level` lines → `RebaseScope.removeScope`, `storeAccess`; `Rebased.touched == null`, `removedScopes`, `removedIds`, `accessChanged` after a removal; see "Access-change dialogs" | M8.3 |
| "Calculated from pages you can see" (A23) | `ReplicaAccessState.complete == false` (only workspace Admins are complete, `AccessDisclosure.COMPLETE_MEANS_ADMIN`) | M8.3 |
| Admin dashboard: per-workspace and per-device sync health | server `SyncService.health(): SyncHealth` (`replicas: ReplicaHealth(deviceId, principalKey, lastFeedAtMillis, lagOperations, scopeCount, lastFeedRows, lastFeedRemovals, feedCount)`, `devices: DeviceHealth(lastDeviceSequence, rejectedOperations, lastPushAtMillis)`, `counters: SyncCounters(feedsServed, fullFeeds, feedRowsSent, feedsAborted, cursorsRefused, staleCursors, operationsAccepted/Duplicate/Rejected, pushesOutOfOrder, conflictCopies, footprintViolations, staleAccessSnapshots, renameFollowUps)` (the last three M8.3; `footprintViolations` must stay 0)); JSON `GET /api/v1/sync/health`; desktop `EmbeddedHikiServer.syncService` | M8.2 (data), M8.8 (panel, admin roles) |
| Feed progress ("Loading shared pages…") | not yet (G27) | — |

### Sign-in, setup and account pages (served HTML; built in M8.4a, the approved ui-login.md pages since the real pages)

Every form posts `csrf` (the session's token, or the pre-session form token) and needs our `Origin`; a missing or wrong
token is 403 `formExpired`. The pages word refusals as ui-login.md does (`AuthPages.fieldMessage`, `refusalBanner`; the
JSON API keeps `AuthRefusal.code`). Rate-limited answers carry `Retry-After` (seconds) and show the absolute time
("Try again after 14:32", the script adds the countdown). Route docs: `accountRoutes` KDoc. Since the real pages, the
flows also have: the 2FA offer `GET /account/2fa?flow=setup|join` (then `&step=scan`), setup step 3 as
`multipart/form-data` with the server image, `GET /setup/done`, `GET /welcome` (after an invite or sign-up),
`/account?m=` notes after PRG, `GET /login/app/done?result=approved|cancelled&device=` (where the desktop app's loopback
page sends the browser) and `GET /app-callback` (Android, when the App Link didn't open the app).

| Screen needs | Route / function | States and errors (status: meaning) |
|---|---|---|
| Server not set up yet | `GET /login`, `GET /` | 503 page "isn't set up yet" (`Accounts.isSetupRequired`) |
| Sign in | `GET /login?next=&login_hint=&m=`, `POST /login` (`username`, `password`, `next`); `SignInService.signIn` | 303 `next` with the session cookie; 303 `/login/2fa`; 401 `wrongCredentials` (unknown user, wrong password, no password, account in its delay: one answer); 403 `accountDisabled` / `accountPending` (right password only); 429 `rateLimited` (10/min, 100/h per network); 503 `busy`. `m` notes: `signedOut`, `ended`, `expired`, `passwordReset` |
| Second step ("who" chip, code or recovery code) | `GET /login/2fa[?method=recovery]`, `POST /login/2fa` (`code`); `challengeUser`, `completeSecondFactor` | 303 `next`; a "N recovery codes left" page at ≤ 3 (`SignedIn.recoveryCodesLeft`); 401 `wrongCode` (also a replay); 303 `/login?m=expired` after 5 min or 5 wrong codes (`challengeExpired`); 429 |
| Confirm it's you | `GET/POST /reauth` (`password`, `code`, `next`); `reauthenticate` | 303 `next`; 401 `wrongPassword` / `wrongCode`; 429. Opens 10 minutes (`SessionService.hasRecentAuth`) |
| Sign out | `POST /logout` (`next`) | 303 `/login?m=signedOut` |
| Initial setup, step 1 | `GET/POST /setup/{token}` (`username`, `displayName`, `password`, `confirm`); `setupView` (`firstAdmin`, `account`, `hasMigratedWorkspace`), `completeSetup` | 303 `/account/2fa?setup=1` signed in; 422 by field (`usernameInvalid`, `displayNameInvalid`, `passwordTooShort`, `passwordTooLong`, `passwordTooCommon`, `passwordIsUsername`, `passwordsDiffer`); 409 `usernameTaken`; 404 page for a used or replaced link (`linkInvalid`) |
| Setup step 2 (2FA, optional) | `/account/2fa?setup=1` (below); "Skip for now" → `/setup/server` | |
| Setup step 3 (server name, open sign-up, daily backups) | `GET/POST /setup/server` (`serverName`, `signupOpen`, `dailyBackups`); `AccountAdmin.identitySettings`, `updateSettings` | 303 `/`; 422 `displayNameInvalid` for the name; admins only (else 404) |
| Join by invite | `GET/POST /invite/{token}`; `inviteView` (`invitedBy`, `fixedUsername`, `payload`, `expiresAt`), `acceptInvite` | 303 `/account/2fa`; field errors as setup; 409 `usernameTaken`; 404 invalid link |
| Create account | `GET/POST /signup`; `isSignupOpen`, `signUp` | 404 while off; 303 `/account/2fa`; "Waiting for approval" page (`PendingApproval`); 429 `signupLimit` (5/h per network) |
| New password from a reset link | `GET/POST /reset/{token}` (`password`, `confirm`); `resetView` (`account`, `createdBy`, `expiresAt`), `completeReset` | 303 `/login?m=passwordReset&login_hint=…` (signed out everywhere; 2FA unchanged); 422 field errors; 404 invalid link |
| Account & security | `GET /account`; `TwoFactorService.status` (`enabled`, `recoveryCodesLeft`), `User.passwordChangedAt` | |
| Change password | `GET/POST /account/password` (`current`, `password`, `confirm`); `changePassword` | page "Password changed. Your other devices were signed out." (`Changed.otherSessionsSignedOut`); 401 `wrongPassword` on `current`; 422 field errors; 429 |
| Two-step verification | `GET /account/2fa` (recent auth to enrol; else 303 `/reauth?next=…`), `POST /account/2fa` (`code`, `setup`); `beginEnrolment` (`secretBase32`, `keyUri`), `confirmEnrolment` | recovery codes page (shown once); 401 `wrongCode`; 409 `notPossible` (no enrolment pending) |
| Turn off 2FA, new recovery codes | `POST /account/2fa/disable`, `POST /account/recovery-codes` (recent auth); `disable`, `regenerateRecoveryCodes` | 303 `/account`; the codes page |
| Where you're signed in | `GET /account/sessions`, `POST /account/sessions/{id}/revoke`, `POST /account/sessions/revoke-others`; `SessionService.listFor` (`SessionSummary`, `current`), `revoke`, `revokeAllOf` | 404 for an id that isn't one of the user's live sessions |
| App sign-in in the browser | `GET /login/app?challenge&redirect&device[&state][&login_hint]` → 303 `/login/app?request=<id>`; `GET /login/app?request=<id>`; `POST /login/app/confirm` (`request`, `action` = `approve` \| `cancel`); `AppSignInService.open`, `request`, `approve`, `cancel`, `formActionSource` | 400 invalid request (no detail); 303 `/login?next=…` when not signed in; the confirm page (CSP `form-action 'self' <callback origin>`); 303 to the callback with `code`, `state` or `error=access_denied`; 410 after 10 minutes or once used |

### Apps: server check, sign-in and devices (JSON, built in M8.4a)

Times are epoch milliseconds. Errors are `{"error": code}`; 401 `sessionRevoked` adds `reason`, `endedAt` and
`endedByDevice` (`SessionEndedBody`). Route docs: `accountApiRoutes` KDoc.

| App screen needs | Endpoint | Answers |
|---|---|---|
| Add server: is it Hiki, which mode, set up, too old or too new? | `GET /api/v1/health` | `{status, platform, mode: local \| hosted, version, opsVersion, minOpsVersion, formatVersion, setupRequired, name?}`. Server too old: its `opsVersion` < the app's; app too old: the app's < `minOpsVersion` |
| Finish the browser sign-in | `POST /api/v1/auth/app/token` `{code, verifier, redirect}` | 200 `AppTokenResponse {token, sessionId, rotateAfter, idleExpiresAt, user: MeResponse}`; 400 `invalidGrant` (any problem; the code is burnt); 429 `rateLimited` + `Retry-After`; 503 `setupRequired` |
| Stay signed in | `POST /api/v1/session/rotate` (bearer) | `RotateResponse {token, rotateAfter, idleExpiresAt}`; the old token works 60 s more, later it ends the session (`possibleTheft`) |
| The account (Servers and accounts, security summary rows) | `GET /api/v1/me` | `MeResponse {id, username, displayName, serverRole, createdAt, passwordChangedAt, twoFactor, recoveryCodesLeft}` |
| This session | `GET /api/v1/session` | `SessionResponse {sessionId, kind, deviceName, createdAt, lastSeenAt, expiresAt, idleExpiresAt, recentAuthAt, rotateAfter}` |
| Your devices; sign out one; all others | `GET /api/v1/sessions`, `DELETE /api/v1/sessions/{id}`, `POST /api/v1/sessions/revoke-others` | `SessionsResponse {sessions: [SessionSummary]}` (`current` marks this device); `RevokedResponse {revoked}`; 404 `notFound` |
| Sign out on this device | `POST /api/v1/session/logout` | `RevokedResponse {revoked: 1}` |
| Sync stopped: why? | any authenticated call | 401 `sessionRevoked` with `reason` = `expired` \| `revokedByUser` \| `revokedByAdmin` \| `passwordChanged` \| `disabled` \| `possibleTheft`, and `endedByDevice` for `revokedByUser` from another device (switch `SessionService.explainEndedSessions`, default on, proposed) |

### Server admin panel `/admin` (A31; server-rendered, no app UI)

Counts and summaries are computed on the server from `accounts.db` and the in-memory access state, never by loading
every page into the panel.

| Needs | Function | Milestone |
|---|---|---|
| Per-user overview: workspaces, roles, guest access, sessions, 2FA | `AccountDetail` (M8.4a) + `AdminPanel.reachOf(user)` → `Reach(workspace, role, source, full, edit, view, guest)` per `workspace_index` row | **built M8.8** |
| Per-workspace overview: owner, members, guests, links, size | `AdminPanel.workspaceRows()` → `WorkspaceRow(workspace, ownerName, members, guests, links, bytes, pages, lastActivity)`: members/guests from `workspace_index`, pages from the access tree's page ids, last activity from the newest push (5-minute cache); `lastBackupAt` is the Backups list instead | **built M8.8** |
| Everything one person can reach | `adminReachOf(userId)` = `AdminPanel.reachOf(user)`: per workspace, counts by level from `SyncService.visibilityOf("u:<id>")` (the resolver behind the share dialog) | **built M8.8** |
| Who has access to what (per workspace) | `AdminPanel.peopleIn(workspace)`: everyone `workspace_index` lists, with their reach (counts, no titles, A30). Per-page `whoHasAccessTo(workspaceId, pageId)` with `effectiveEntries` is **not built** (the panel never names pages; the share dialog has it) | **built M8.8** (per workspace) |
| Accounts and sessions | `AccountSummary`, `SessionSummary(sessionId, kind: Browser \| App \| Link, createdAt, lastSeenAt, ipPrefix)`; revoke | M8.4 (sessions), M8.7 (accounts), **built M8.8** (panel) |
| Display name of a user (User detail "Change") | `AccountAdmin.setDisplayName(userId, displayName, actor)` (1–64 characters, `user.renamed`) | **built M8.8** |
| Backups (A33): list, schedule, back up now, download, upload, restore one workspace or the whole server, delete | `Backups.list()`, `schedule()`/`updateSchedule(…)`, `start(…)`/`backUp(…)`, `runScheduled()`, `prune()`, `archiveSize`/`writeArchive`, `import(channel)` → `ImportResult`, `verify(id)`, `restoreWorkspace(id, workspaceId)`/`restoreServer(id)` → `RestoreResult`, `delete(id)` | **built M8.8** |
| Overview tiles and warnings | `AdminPanel.warnings()` (admins without 2FA, backup failed / off / none for 2 days, disk < 10 %, pending sign-ups), `syncTotals()` (counters of the open workspaces' `SyncService.health()`), `ProcessInfo.memory()`, `diskSpaceOf(dir)` | **built M8.8** |
| Server logs | `ServerLog` (the last 1,000 lines of the server's own log paths and the audit lines) | **built M8.8** |
| Users list: search, chips All / Admins / No 2FA / Disabled / Pending; rows with tags, 2FA, last sign-in, counts; the server-admin switch disabled for the last admin | `AccountAdmin.listUsers(filter: UserFilter, search)` → `AccountSummary(user, twoFactor, sessions, workspaces, organizations, isLastAdmin)` | **built M8.4a** |
| User detail: account, 2FA, password, sessions | `userDetail(userId)` → `AccountDetail(summary, recoveryCodesLeft, hasPassword, sessions)`; null = 404 | **built M8.4a** |
| Make/remove admin; disable/enable; delete (tombstone) | `setServerRole`, `setDisabled`, `deleteUser` → `AdminResult.Done` or `Failed(lastAdmin \| notYourself \| notFound)`; re-auth first (route) | **built M8.4a** |
| Create account (setup link), reset link, reset 2FA | `createAccount(username, displayName, role)` → `(User, IssuedLink)`; `createResetLink(userId)` → `IssuedLink` (24 h, shown once); `resetTwoFactor(userId)` (signs out everywhere) | **built M8.4a** |
| Invites & sign-up: open invites, create, revoke; waiting accounts, approve, reject; the switches | `listInvites()` → `InviteSummary(id, fixedUsername, payload, createdBy, createdAt, expiresAt)`; `createInvite(InvitePayload, lifetime)`; `revokeInvite(id)`; `pendingSignups()`, `approveSignup`, `rejectSignup`; `signupSettings()` | **built M8.4a** |
| Sessions: chips All / Browser / App / Link, grouped by user; revoke one; revoke all of a user | `listSessions(kind)` → `SessionSummary` with `userId`, `username`, `linkId`; `revokeSession(id)`; `revokeAllSessionsOf(userId)` | **built M8.4a** |
| Overview warning: admins without 2FA | `adminsWithoutTwoFactor()` | **built M8.4a** |
| Settings: server name, open sign-up, approval, admins may invite, Require 2FA for (stored, "Later"), daily backups | `identitySettings()` → `IdentitySettings`; `updateSettings(…)` (each change audited) | **built M8.4a** |
| Audit log (first cut) | `auditEvents(limit, actionPrefix)` → `AuditEvent(at, actorKind, actorUserId, action, targetKind, targetId, ipCoarse, detailJson)` | **built M8.4a**; the panel's category chips and paging by id (100 per page) **built M8.8**; export later |

## Gaps

- **G1. Moving pages between workspaces** (a personal page into an organization workspace): no cross-workspace
  operation exists. Later: the app copies a page tree with the template machinery (A26) extended to pages and values
  (new ids, types imported or matched by name, internal links remapped), then trashes the originals.
  **Superseded by the design in [move-across-workspaces.md](move-across-workspaces.md)** (2026-11-24, awaiting the
  user's decisions): same ids, a server-side move across the two files, page grants carried as if set in the target.
  **Closed (2026-11-24):** built as designed (decisions in its §10): Move for admins and personal owners, Copy for
  members, conflicts resolved in the dialog, Undo for 10 minutes, link forwarding (`GET /pages/{id}/location`), the
  workspace's "Agents allowed" switch. API: [move-api.md](move-api.md); the app's client is `HttpMoveBackend`.
  Remaining gaps are listed in move-across-workspaces.md "Status".
- **G2. Comments.** The level exists (Comment); `comment.*` kinds, their footprints and the UI are not designed.
- **G3. Attachments** must live in a page scope and be served through the same checks, never public bucket URLs.
- **G4. A rename follow-up nobody can make.** Step 3 of D12.4 runs on devices that see both the target and the
  renamed type. An inline formula on a page visible only to a guest (and to admins), naming a type outside the guest's
  closure, is followed up only when an admin's device syncs. Options when it is built: also run step 3 on the server,
  or accept the delay (the formula shows its error until then).
- **G5. Client code that consumes pulled operations: audited and moved to row diffs (M8.2, 2026-11-16).** Found:
  1. `SqlRebaseScope.applyConfirmed` and `SyncClient.integrate` applied pulled operations: **removed**; the feed's rows
     go through `applyFeedRows` / `applyStagedFeed`, the outbox is settled by `confirmThrough`.
  2. `StoreEvent.Rebased.pulled` carried the row writes of pulled operations: **now the row diff** (each feed row with
     the confirmed row it replaced as before-image; for a staged feed, the type and property rows). Same type, so every
     consumer below works unchanged.
  3. Rename follow-ups (`DatabaseEngine.followRenames`: D12/G23 formula rewrites, G22 shared fields, D5 computed
     sites) read `pulledRenames(event.pulled + event.reapplied)`, i.e. before-images of type and property rows:
     **already row-based**. Change: they now also run after a large (staged) feed; after a snapshot they did not.
  4. The D4 index and the formula reference index (`DatabaseEngine.process`, `updateReferences`) react to touched rows:
     unchanged.
  5. UI stores (`StorePageTreeStore`, `DatabaseBackend`, `PagePropertiesBackend`, `EditorStore.rebases`) reload on
     `Rebased` or read its touched rows: never operations. Unchanged.
  6. `classifyRejection` / `StoreSubpropertyConflicts` judge the device's **own** rejected operations: unchanged.
  7. The TEMPORARY "simulate remote edit" (`SessionSync.submitAsOtherDevice`) pushes as another device; its effect now
     comes back as rows. `InMemoryPageTreeStore.simulateRemoteEdit` never synced.
  8. `Change.Unknown` in pulled operations ("Update Hiki to keep syncing" at a sequence) and the contiguity check:
     **removed**; a newer server is recognised by the feed's `serverOpsVersion` before anything is applied.
  9. The client's `operation_log` held every device's confirmed operations: now only its own (A22; client migration 13).
  10. Core's `InMemoryReplica` / `shouldApplyPulled` remain only as the server's model in core tests; no client code uses
      them. Tests that simulated remote edits by applying operations on the client now deliver rows (`applyAsFeed`).

  Result: no client code sees or assumes another device's operations (A29's rule holds).
- **G6. Page history** has a server API shape (A22) but no UI or retention design.
- **G7. Page ids inside link text** reach viewers who can't see the target (the author's text is visible; a UUIDv7
  carries a creation time). Rewriting ids per viewer would break editing. Accepted for now.
- **G8. Publishing the owner's computed values** to viewers (materialized, consented per formula) is not designed.
- **G9. Publishing pages for search engines:** designed in [publish.md](publish.md) (approved 2026-11-27, built
  2026-11-28). Published pages are server-generated static HTML snapshots under `/p/<slug>`, separate from links: a
  link (A24) still opens the real app and stays `noindex`; a publication is read-only, sessionless and crawlable when
  its "List in search engines" switch is on.
- **G10. Type shares showing only the type's properties** would be a new kind of partial page; not designed.
- **G11. Encryption at rest** (server files, backups, client databases): later; full-disk encryption meanwhile.
- **G12. Access history in the app** (who shared what, when) for workspace Admins: data exists (A34), no UI.
- **G13. Android App Links** need `assetlinks.json` per self-hosted server; the custom-scheme fallback is weaker.
- **G14. The web app's CSP** must be verified against the actual wasm bundle. **Closed** (2026-11-17): built
  (`WebAppPolicy`, with Trusted Types and SRI) and verified in Chromium with no violation; deploy.md §10 (D3).
- **G15. Access requests** ("Request access" on an unavailable page, Notion-style) need the notifier and a UI.
- **G16. Search across workspaces** (Ctrl+K searches the open workspace only).
- **G17. Display names in old content:** authors are ids; link guests show "Visitor". ~~Deleted users show
  "Deleted user".~~ Since 2026-11-28 a deleted account keeps its name, marked: "Name (deleted)" (`User.shownName`,
  [guest-accounts.md](guest-accounts.md) §8).
- **G18. Very large workspaces** (*deferred by the user 2026-11-16: skip for now*): `resolveAll` is O(pages × subjects) per feed and access change; fine at 10k pages,
  to be measured at 100k (incremental maintenance of scope sets if needed).
- **G19. The optional server bootstrap index** (databases.md D4.5) must be per principal or limited to complete
  principals.
- **G20. Workspace names and settings** are outside the operation log: no offline renames (as before).
- **G21. "Shared with me" for guests** collects detached roots from several workspaces and organizations; its tree
  and sorting need a UI decision.
- **G22. Embedded instances in own values and the closure** (M8.1): a guest's closure includes the types of live
  embedded instances among a visible page's values (rule 4's reason, "values can't be drawn without U"), not only of
  property value types. Confirm.
- **G23. Live type** (M8.1): a membership counts for type grants' pages facet and closure rule 1 only if the
  membership isn't deleted **and its type exists and isn't deleted**; grants on a deleted type are inert. Confirm.
- **G24. Schema grants to links** are not capped (a link subject's type grant may carry schema Edit); page levels of
  links are capped at Edit. Decide whether a link may ever carry schema Edit.
- **G25. Database blocks in the closure** use their deleted slots too (a restore brings them back), so a slot deleted
  on a visible page still shows its saved view's types to guests. Decide whether only live slots count.

- **G26. A restore loses operations confirmed after the backup** on every device (they left the outboxes when they
  were confirmed). Devices now keep their own confirmed operations (`operation_log`, A22); after an incarnation change
  they could re-push those the restored server lacks (dedupe by operation id). Not built; decide whether a restore
  should recover them.
- **G27. No progress for a large feed:** a first feed of a big workspace shows `Syncing` without a count ("Loading
  shared pages… 4,000 of 12,000"). `SyncStatus` could carry rows received so far; the server would have to send a
  total first (it streams without knowing it).
- **G28. M8.3: one consistent S for SQL and access.** The feed statement reads the rows at its own S; the visible
  scopes must come from the access snapshot published with that same commit, or a revoke between them could let a
  just-hidden row through. Retry when the header's S differs from the access snapshot's (seam in `RowFeedSchema`).
  **Built in M8.3:** the header reads (S, access version); a mismatch reads again before any byte is sent (an access
  command doesn't change S, so the access version is part of the check). Tested by injecting a revoke and a new text
  between the snapshot and the read.
- **G29. Removing a scope on the client** (`RebaseScope.removeScope`) deletes the rows and the device's page and block
  state now; search entries, undo groups, before-images and rejected operations quoting the scope are M8.3's purge
  (A21), with the "every client table enumerated" test. **Built in M8.3** ("Built in M8.3", purge): search runs over the
  tables (no separate index to purge); before-images are empty while a rebase purges; refused operations stay (the
  user's work) with their details cleared.
- **G30. The feed is not compressed** (Ktor's compression plugin doesn't exist for Kotlin/Native); hosted servers
  compress at the reverse proxy, as the snapshot did.
- **G31. Revocation while offline** can only be tested with M8.3's access model. M8.2 tests the same client path (an
  offline operation refused on reconnect, kept, exported) with a validation refusal. **Built in M8.3:** tested end to
  end (`ClientAccessTest`).
- **G32. Bitsets and page ordinals** (*deferred with G18, 2026-11-16*) (A37) are not built: the access index uses hash maps and the published snapshot is
  a copy, O(pages) per commit that changes the tree or the access lists; notifications resolve each subscriber's
  visibility per such commit. Fine at test sizes; to measure at 10k and 100k pages with G18 before hosting large
  workspaces.
- **G33. Ids known from link text** (*accepted by the user 2026-11-16*) (G7) let a guest tell "exists somewhere" from "never existed" by creating a row
  with that id (`notPossible` vs. accepted). Ids are random UUIDv7s, so only ids already in visible text can be probed.
  Accepted with G7.
- **G34. `undoConflict` to schema editors** (*accepted by the user 2026-11-16*) reveals one bit about hidden rows (some row the bulk change marked was
  changed since). The schema editor already had the right to change those rows (A16); accepted with proposal (38).
- **G35. The access-change dialogs' times** (*accepted by the user 2026-11-16*) are when the device learned of the change (`ReplicaAccessState.changedAt`),
  not when it took effect on the server; the feed could carry the latter for the device's own scopes if the dialog
  needs it.
- **G36. OnDemand replicas** (A18 replica modes, the skeleton and `want`) are not built; every replica is Full until the
  anonymous link sessions of M8.5.
- **G37. The common-password list** (proposal (3)) is a TEMPORARY curated set; bundle the ≥ 12-character entries of a
  published top-100k list (a few KB) with its source and licence recorded. *Decided by the user 2026-11-16:* bundle a
  well-known published, licence-compatible list (for example a SecLists top-N list) as a resource file with a lookup,
  its source and licence noted, instead of the curated set. **Done** (built with the real served pages): SecLists'
  `100k-most-used-passwords-NCSC.txt` (MIT) at commit `913b327…`, its entries of 8+ characters (46,483; 12+ until 2026-12-01) in
  `server/src/commonMain/data/common-passwords.txt` (source, commit and both SHA-256 next to it), embedded at build
  time, matched case-insensitively on the password as typed.
- **G38. The TOTP QR code** (inline SVG of the `otpauth://` URI) needs a small QR encoder in common Kotlin (byte mode,
  error correction M); the TEMPORARY page shows the key and the URI. *Decided by the user 2026-11-16:* it waits for
  the real login pages and is built with them, with a QR encoder in common Kotlin. **Done** with the real pages
  (`QrCode`: byte mode, level M, the smallest version, mask by penalty; module for module the same as libqrencode).
- **G39. Revoked sessions keep their open socket** (**closed in M8.4b**: the socket registry collects
  `SessionService.revocations` and closes at once, plus a 60 s re-check per socket) until the multiplexed socket (M8.4b) subscribes to
  `SessionService.revocations`; every request they make is refused meanwhile. The CLI's revocations reach a running
  server within the session cache's 60 s.
- **G40. No release version:** `/health`'s `version` is a TEMPORARY constant until the build stamps one.
- **G41. Unicode in usernames and passwords:** without NFKC (no ICU on Kotlin/Native), usernames are ASCII and passwords
  are hashed as typed. A pure-Kotlin NFKC (or NFC) table would allow proposal (1) as written. *Decided by the user
  2026-11-16:* usernames stay ASCII only and passwords are hashed as typed; no NFKC for now (proposal (89)).
- **G42. The setup page's origin warning** (ui-login.md §1) can't trigger: `HostOriginGuard` refuses any other `Host`
  before the page, so a mismatched address never reaches it. The page can only show the configured public address.
  *Decided by the user 2026-11-16:* the warning is dropped (ui-login.md §1 to follow).

- **G43. Startup reconciliation opens every registered workspace** once (within the cap) to rebuild
  `workspace_index` (A11). Fine for small servers; a server with thousands of workspaces would read `access_members` and
  `access_entries` with a plain connection instead (M8.10, with the RAM measurements). **Closed** in M8.10: closed
  workspaces at the current schema are read through one plain connection ("Built in M8.10").
- **G44. Leave, transfer and delete a workspace** (`POST /workspaces/{id}/leave`, `/transfer`, soft delete with A9's 30
  days) are not built: members leave by being removed; organizations (M8.6) and the panel (M8.8) need them.
- **G45. A registry at its cap (32 open, all in use)** answers 503 `busy` to requests and leaves a socket's new
  subscription out silently (no nudge until the next `subscribe`); the app retries with backoff and re-subscribes on
  reconnect. A fairer queue is M8.10's. **Requests closed** in M8.10: openings wait in a first-come line up to 5 s
  ("Built in M8.10"); the socket's silent omission remains (socket code).
- **G46. Opening a workspace holds the registry's lock** (other workspaces' first openings wait, open ones don't); fine
  at today's sizes, to measure with G18.
- **G47. Type grants and page entries can be set for users who don't exist in `accounts.db`** through core and tests;
  the routes refuse them (404). `workspace_index` ignores the old local owner (`u:local`) of migrated workspaces.

- **G48. No image codec yet:** workspace icons (and the server image) need decode, crop, scale and PNG re-encoding;
  until an `ImageEncoder` exists the TEMPORARY sanitizer accepts only 256 × 256 PNGs. A pure-Kotlin codec or a native
  library is a new dependency for the user to approve. **Closed** at the merge of the served pages: `SquarePngEncoder`
  (stb + libwebp on native, ImageIO + TwelveMonkeys on the JVM, approved 2026-11-16) is `normalizeImage`'s default for
  the server image and workspace icons alike; the sanitizer and the `imageNeedsEncoder` answer are gone (the wire
  constant stays only while the app's `AppIdentity` maps it).
- **G49. Icon changes are pushed only to sockets following the workspace** (`{"workspace":{"workspaceId"}}`, members
  and, since 2026-11-17, guests);
  other devices learn the new hash from `GET /api/v1/workspaces` (with its `ETag`) on start or switching.
- **G-MA1. Accounts that aren't open don't sync their pages in the background** (2026-11-17): `runBackgroundRefresh`
  checks their workspace list and session every 15 minutes, but their databases sync only when opened. A background
  replica sync would open closed databases one at a time (desktop and Android; the web has one OPFS handle pool per tab)
  with the account's token and no socket. Proposal: do it when "notifications" or "offline on a plane" needs it.
- **G-W1. A cookie switching users under an open web session** (2026-11-17): if user A's session ends and user B signs in
  in **another tab** before A's tab notices (the socket's revocation usually arrives within milliseconds), a sync request
  of A's tab could carry B's cookie. A's sync is blocked from the first 401 on and never resumes in that tab, and at the
  next start B gets their own account, but the window exists. **Closed** (2026-11-17): the web account's credentials pin
  its user (`SyncCredentials.BrowserSession(expectedUserId)`), so every request of the tab sends `Hiki-Expect-User:
  <userId>` and its socket upgrade `?expectUser=<userId>` (browsers can't set socket headers; a user id is no
  credential). `ServerSecurity.authenticateDetailed` answers a valid session of another user with
  `Authentication.AnotherAccount`: 401 `{"error":"sessionRevoked","reason":"anotherAccount"}` (always with the reason,
  even with `explainEndedSessions` off: nothing ended, and the app must tell it apart), and on the socket
  `{"session":"revoked"}` and close; the request is never served as the cookie's user. The app shows the account signed
  out with "Another account signed in on this browser, so this one was signed out here." (`SignedOutReason.AnotherAccount`);
  its pages stay editable. Only the start's `/me` (which finds out whose cookie it is) is unpinned; a runtime made
  before the account's user was known is replaced on adoption. Tests: `AccountRoutesTest`
  `.aRequestPinnedToAnotherUserIsRefusedNotServed`, `HostedClientEndToEndTest.aTabPinnedToItsUserIsNeverServedAsTheCookiesNewUser`
  (real server and client stack: the push is refused and never applied), `WebAccountsTest`
  `.aCookieSwitchingUsersUnderAnOpenTabSignsItsAccountOut`; seen in Chromium: every request after `/me` carries the pin.
  **With RTC's live socket** (2026-11-28): a socket reads the cookie only at its upgrade, so an edit the tab makes
  between the switch and its first refused request goes out over its still-open socket **as the tab's own user** (the
  admin, whose session is still valid; `author_id` is theirs, never the new cookie's user), and nothing goes out after
  that request (the client is blocked; `pushLive` checks it). Correct, not a leak: it is that user's edit in that
  user's tab. `HostedClientEndToEndTest.anEditOverTheTabsOpenSocketIsTheTabUsersNeverTheCookiesNewUsers`; the HTTP
  test above now runs without a socket (it took either path before, failing ~5 % looped, ~30 % under CPU load).
- **G-MA2. The registry is plain JSON in the settings store** (as in M8.4b): with several accounts it names more users and
  workspaces on the device. No secrets (tokens are elsewhere), but a shared OS account reveals who uses which server.
- **G50. Icon changes aren't audited** (`workspace.iconChanged`, A34). Icons are in backups since M8.8
  (`workspaces/<id>.icon.png`, restored with their workspace).
- **G-A1. Workspace trash (M8.8):** the Workspaces area has no "Move to trash", trash list, "Restore" or "Purge now" yet
  (`workspaces.deleted_at` exists, nothing sets it; deleting a user leaves their personal workspaces in place). Needs: soft
  delete (registry row + `workspace_index` hidden, sockets told `lost`), 30-day purge in `maintenance()`, re-auth for
  purge, and the menu items of ui-admin.md.
- **G-A2. Share links in the panel:** the Share links area lists `links` rows read-only; "Revoke" and "Revoke all public"
  come with the links themselves (M8.5), as do the Access rules tagged "Later" (public links, indexing, link lifetime,
  users may create organizations, workspaces per user).
- **G-A3. Server logs** shows the lines the server writes through its own log paths (registry, backups, restores, audit)
  since start, not Ktor's request log or anything printed by libraries; a full journal view would need a logging
  backend on both targets.
- **G-A4. Backups are not encrypted** (G11) and stay on the server's disk; copying them elsewhere is the admin's job
  (deploy.md §7). An off-site target (S3, SFTP) would need outbound connections the server deliberately doesn't make.
- **G-A5. A whole-server restore of a backup with another server key** writes the key and asks for a restart; until then
  2FA codes of accounts enrolled under the restored key fail and the apps' cursors are refused (they get a `replace`
  feed anyway).

## Proposed (decide with the user)

1. **Usernames, no email:** `[a-z0-9._-]`, 3–32, NFKC-folded; sign-up reveals whether a name is taken (A1, A4).
2. **Passwords 8–256 chars** for people (admin-configurable 8/10/12/14/16), at least 12 for the admin account, no composition rules (A1; 2026-12-01).
3. **A bundled list of 10,000 common passwords** is refused (A1).
4. **Argon2id m = 19 MiB, t = 2, p = 1**, at most 2 at once, rehash when parameters rise (A1).
5. **libsodium** (native) and **Bouncy Castle** (JVM); pure-Kotlin HMAC-SHA1 for TOTP (A1). *Decided by the user
   2026-11-16:* bundling Bouncy Castle in the desktop app (about 8 MB) is accepted.
6. **TOTP secrets encrypted** with a server key file outside the databases (A2).
7. **`SameSite=Lax` session cookies**, so a share link from a chat opens signed in; CSRF tokens and `Origin` checks
   carry the protection (A3).
8. **Session lifetimes:** browser idle 7 d / absolute 30 d; server admins idle 12 h; apps idle 90 d, rotated every
   7 d with reuse detection (A3).
9. **Link sessions:** idle 24 h, absolute = link expiry or 7 days (A3).
10. **No hard lockout:** per-account and per-link-password delays doubling to 1 h, plus per-IP buckets (A4).
11. **Organization and workspace admins may invite new users** (server setting, default on) (A5). **Guests** (the user,
    2026-11-30, guest-accounts.md Q2): any organization member may also invite a **guest account**, only from a page
    they can share (Full), the invite carrying that page share (level, "May add agents" and, since 2026-12-02, its
    property access, A16); the inviter is its sponsor ("Invited by …"). Organization
    settings "Members may invite guests" (default on) and "Guests per member" (default 20: active guest accounts plus open
    guest invites; Owners, Admins and the admin account have no limit). A guest account with no access left for 30 days
    is disabled and listed as due for removal. No admin approval step.
12. **Open sign-up** off by default, with an optional approval mode (A5).
13. **Password reset only through admin-issued links** and the server CLI (A6).
14. **One-time tokens in URL paths** as an exception, never logged; the app replaces a share link's token in the
    address bar right after opening (A6, A25).
15. **Guests are tracked automatically** from their grants as organization role Guest (A8).
16. **Organizations are created by server admins**, or by users if a setting allows (default off) (A8).
17. **Personal workspaces may have members and guests**, the same mechanism as organization workspaces (A9).
18. **Organization workspaces are Open, Closed or Private**, default **Closed** (A9).
19. **Capabilities** as in A9's table: role baselines Admin Full (unrestrictable), Editor Full or Edit, Viewer View
    (A9).
20. **The workspace file is the authority for its access state**, written only by its writer; `accounts.db` holds
    rebuildable indexes (A11).
21. **The migrated workspace becomes the first admin's personal workspace** (A12).
22. **The static token stops working in hosted mode** once the first admin exists (A12).
23. **Inheritance:** the nearest explicit entry per subject wins; a principal gets the highest level over its
    subjects (A13).
24. **`WorkspaceMembers` entries cap the members' baseline**; extending a member's rights takes a user grant (A13).
25. **Workspace Admins are never restricted** (A13).
26. **Type grants** with a schema facet and a pages facet, set by workspace Admins only (A13).
27. **Detached roots:** a visible page under a hidden parent is delivered with `parentId = null` (A15).
28. **Members see the whole schema; guests and link holders see the schema closure** of their pages (A16).
29. **Schema Edit** for Admins, Editors (if `editorsMayEditSchema`) and type grants; page-only editors edit values, not
    definitions, not even select choices (A16).
30. **Schema edits apply to pages the author can't see**; the dry run always says so to authors who aren't complete
    (A16).
31. **The row feed for every principal**, full members included; the operation log stays internal (A17).
32. **Sealed cursors, row-local versions** (`OPS_VERSION` 14), no sequence numbers on the wire (A18).
33. **Replica modes Full and OnDemand** (A18).
34. **The footprint contract:** an abstract member of `Change`, checked in the writer, backed by a row audit and a fuzz
    test (A19).
35. **Refusals reveal nothing hidden:** `notFound` without detail; apply details only about visible rows, else
    `notPossible` (A19).
36. **Moving a page needs Edit on the page and on the destination**, even when it widens the audience (A20).
37. **Revocation is not a remote wipe**; refused offline edits are kept as the user's own text (A21).
38. **`BulkIntact` checked on the server**; undo refused locally when access is gone (A22).
39. **The server plans rename follow-ups for targets the author can't see**, in the same commit (A22).
40. **Page history is a server query** with per-footprint redaction (A22).
41. **Closed world per principal:** formulas, views and backlinks compute over what the viewer can see (A23).
42. **Hidden and missing look the same**; the "Calculated from pages you can see" marker on every computed value for
    principals who aren't complete; View as in the share dialog (A23).
43. **Link audiences** Anyone / SignedIn / OrgMembers / Admins as defined in A24 (A24).
44. **At most 10 links per page** (A24).
45. **Signed-in link holders keep the link** in Shared with me until they remove it or it is revoked (A25).
46. **Anonymous link holders get an in-memory OnDemand replica**, nothing persisted; signed-in holders are
    local-first (A25).
47. **Anonymous editors appear as "Visitor"** or a typed, unverified name (A25).
48. **No server-rendered content for links**: the app shell, an opt-in title preview for public links, always
    `noindex` (A25).
49. **User lookup by exact username**, plus members of one's organizations and workspaces (A26).
50. **Templates are imported by the recipient's app** as ordinary operations with new ids (A26).
51. **Workspace-scoped sync paths**; old paths on local-mode servers only (A27).
52. **One local database per (server, workspace)** on every client (A27).
53. **Presence only to current viewers of the page**; own devices hidden; one-sided hiding (A28).
54. **Server admins don't read content**; organization admins read their organization's workspaces, visibly and
    audited; nobody but members reads a personal workspace (A30).
55. **Re-authentication within 10 minutes** for dangerous actions (A31).
56. **Organization administration in the app**, server administration on server-rendered pages (A32).
57. **Daily backups**, keep 7 daily + 4 weekly (A33).
58. **Decided:** backups are on by default and everything happens in the panel, uploads and whole-server restores
    included, with validation and a safety backup first (A33).
59. **Decided:** a restore asks clients "Use the server's workspace?", through a new incarnation instead of a new
    workspace id (A33).
60. **Audit log kept 1 year**, also on stdout (A34).
61. **Hosted mode refuses an `http://` public origin** unless explicitly allowed (A35).
62. **DoS limits** as in A35's table (A35).
63. **One server module with Local and Hosted modes**; the desktop's in-process server stays local (A36).
64. **Decided:** apps sign in through the system browser with PKCE (A36).
65. **Default caps for a small VPS:** 32 open workspaces, 300 sockets (A37).
66. **The feed cursor also carries the device's confirmed device sequence**, the floor of the next feed's `rejected`
    list (A18, built in M8.2).
67. **`replace`:** a feed without a usable cursor is the whole state and replaces the device's confirmed rows under its
    outbox (A18; no `410`, no phantom rows after a restore).
68. **Departures kept 90 days by time**, independent of the log's operation count; a stale cursor of a known replica
    gets every row of its kept scopes; replicas unused 90 days are forgotten (A18).
69. **A restore starts a new incarnation:** cursors refused, CVRs dropped, every device's next push accepted at any
    device sequence (A18, A33).
70. **Clients older than `OPS_VERSION` 14 get 426 `upgradeRequired`** (A18).
71. **CVR generations only when the scope set changes**, with `replicas.pending_generation` (A18).
72. **`DeviceGate`, the one choke point** for every byte sent to a device; until rule (35) is built, principals who
    don't see everything get rejections without detail (A18, A35).
73. **Sync health** (`SyncService.health`, `GET /api/v1/sync/health`) TEMPORARY behind the access token until M8.8 (A18,
    A31).
74. **A value moved onto a key counts on from the version stored at that key** (row-local versions, A18).
75. **Only workspace Admins are `complete`** (switch `COMPLETE_MEANS_ADMIN`): the flag, the closed-world note and
    rejection details never depend on whether something is hidden from a member (built in M8.3).
76. **No `detachedRoot` flag on the wire** (switch `SEND_DETACHED_ROOT_FLAG`): a visible page under a hidden parent reads
    like a top-level page (M8.3).
77. **Level lines:** the feed tells each device its own level per scope (and its role and rights in the header), kept
    in the CVR and on the device (`access_levels`), so the device decides locally what may be edited (M8.3).
78. **Footprints first for every principal:** an id that can't exist reads `notFound`; an unknown kind keeps
    `unsupportedKind`; a row-audit violation reads `notPossible` (M8.3).
79. **Rejections are stored redacted** for principals who aren't complete (the feed repeats them as they were told).
80. **The server runs the rename follow-up planners after every rename**, not only for hidden targets: they touch only
    formulas that fail now, so the author's rewrites stay and devices' step 3 finds nothing (M8.3).
81. **`value.revertBulk.intact`** carries "refuse if changed since" (`BulkIntact` on the server); left out of the JSON
    when false, so `OPS_VERSION` stays 14 (M8.3).
82. **TEMPORARY local-mode debug access API** (`/api/v1/debug/access`, `Hiki-Debug-Principal`), under the owner's
    token, until M8.4–M8.6 (M8.3).
83. **The device purges what is derived from a removed scope** (own confirmed operations naming its rows, details of
    refused operations, page and block state, levels, undo groups) and keeps the user's pending and refused work; a
    `replace` feed purges the same for rows it leaves out (M8.3).
84. **A purged row refused `notFound` is explained as lost access** (M8.1 had `ItemMissing`) (M8.3).
85. **G22–G25 as single switches set to what reveals less** (`AccessDisclosure`, see "Unconfirmed switches") (M8.3).
86. **Members and roles are access commands** (`SetMember`, `RemoveMember` in core), applied by the writer like entries;
    the members API is M8.4's (M8.3).
87. **Nudges only for visible change:** a subscriber is nudged when its visibility or levels changed or a touched scope
    is visible to it; commits are merged, never dropped (M8.3).
88. **Server-generated operations** (conflict copies, rename follow-ups) are logged with `author_id = system` and run
    without footprints (A19 item 5) (M8.3).
89. **Usernames ASCII, no NFKC; passwords hashed as typed** (M8.4a; G41). *Decided by the user 2026-11-16.*
90. **Second-factor failures count toward the per-account delay**; only a completed sign-in resets it (M8.4a, A4).
91. **CSRF tokens on pre-session forms** too: HMAC of a random `SameSite=Strict` cookie (M8.4a, A35).
92. **The first-admin setup link is reprinted at every start until setup**, each replacing the last (M8.4a, A12).
93. **Hosted sync answers 404 to users without the served workspace** until `WorkspaceRegistry` (M8.4a, A11). M8.4b:
    404 on every `/w/{id}/…` route unless the registry knows the id, `workspace_index` lists the user, **and** the file
    agrees (owner, member, or a visible scope); a refused open repairs the cache.
94. **`/login/app` requests live 10 minutes** in `app_requests`, with `state` and `login_hint` (M8.4a, A36;
    ui-login.md §3).
95. **The confirm page widens `form-action` by exactly the callback's origin** (M8.4a; ui-login.md §3).
96. **401 `sessionRevoked` names a coarse reason and the revoking device** behind a switch, default on (M8.4a;
    ui-login.md question 8).
97. **`http://` origins only for private hosts**, `HIKI_ALLOW_INSECURE=1` still overrides (M8.4a; ui-login.md
    question 7; proposal (61)).
98. **Every rotated-away app token is remembered** (`retired_session_secrets`) so reuse of any old one ends the session,
    not only the last one (M8.4a, A3).
99. **A deleted account keeps its username reserved** (tombstone); a rejected sign-up frees it (M8.4a, A31).
    *Decided by the user 2026-11-16.*
100. **A 2FA reset signs the account out everywhere** (M8.4a, A2).
101. **An app code is burnt by its first exchange attempt**, right or wrong (M8.4a, A36).
102. **Setup links never expire**; they are "used or replaced" (M8.4a, A12; ui-login.md).
103. **The setup's step 3** stores the server name, open sign-up and daily backups as server settings (M8.4a;
     ui-login.md §1).
104. **`/health` reports versions and the setup state** for the app's Add server checks (M8.4a; ui-login.md §4).
105. **`GET /api/v1/me` carries the security summary** (`passwordChangedAt`, `twoFactor`, `recoveryCodesLeft`) (M8.4a;
     ui-login.md question 5 A).
106. **The audit log starts with M8.4a's identity events**, written in the action's transaction (A34).
107. **Hosted principals come from the session only:** the served workspace's owner in `accounts.db` (the first admin,
     A12) resolves as its Admin, `u:local` as nobody, everyone else by the workspace's own access state
     (`AccountPrincipals`; M8.3 + M8.4a).
108. **Hosted mode refuses the debug access API and `Hiki-Debug-Principal`:** 404 / 400 `debugRefused`, and a socket
     upgrade carrying the header is closed (proposal (82) stays local-only) (M8.3 + M8.4a).
109. **Hosted sync health only for the workspace's owner** (its counts cover rows others may not see; proposal (73))
     until M8.8's `/admin` (M8.3 + M8.4a).

110. **Workspace routes live under `/api/v1/w/{id}/`**, members included (`/w/{id}/members`, not §11.3's
     `/workspaces/{id}/members`): one prefix, one 404 rule (M8.4b).
111. **The personal workspace is created on first use** (`GET /api/v1/workspaces`), not at account creation: identity
     code never touches workspace files, and a fresh hosted server's first admin gets one the same way (M8.4b, A9).
112. **Local mode uses `workspaces/<id>.db` too**, and refuses a directory holding several workspaces (M8.4b, A11).
113. **Listed = cache and file:** a hosted user may use a workspace only if `workspace_index` lists them **and** the file
     agrees now (owner, member, or a visible scope); a guest whose last visible page went away gets 404 like a removed
     member (M8.4b, A21).
114. **Socket protocol details** (M8.4b, A27): `subscribe` replaces the set; `open` is answered `opened`, or `lost` for a
     hidden or missing page (identical); errors `invalidMessage`, `tooManyOpenPages`, `tooManyWorkspaces`; a lost
     workspace gets `lost` for each open page, then `{"access":{"workspaceId","status":"lost"}}`; local mode subscribes
     its workspace on connect.
115. **Members' visibility** (M8.4b, A9): members see the members list; guests get 404; only Admins see guests and last
     activity; non-Admins are refused before a username lookup; `commenter` is refused until comments exist; the owner's
     role is immutable (409 `ownerRole`).
116. **Sockets hold workspace leases**, so the 32-workspace cap also bounds what sockets follow (G45) (M8.4b, A37).
117. **A 60 s session re-check per socket** backs up the revocation flow (expiry, CLI revocations) (M8.4b, A3).
118. **The people picker** lists members whose username or name starts with the query, plus the active user named
     exactly by it, at most 20, for members only (M8.4b, A26, proposal (49)).

119. ~~Workspace icons are members only~~ **Replaced by the user's decision (2026-11-17): guests see the workspace
     icon,** as they see its name. Everyone the workspace lists (members and guests with page or type grants) gets the
     icon reference (`WorkspaceSummary.icon`, `WorkspaceMetadata.icon`), the PNG and the change notice on the socket;
     anyone else gets 404, so a guest gets the icon of a workspace where they have pages and never of any other. Tested
     by `WorkspaceIconTest`, `WorkspaceIsolationLeakTest` (suite 1: both workspaces carry icons; a guest of A reads A's
     icon and gets 404 and no hash for B) and `RevocationLeakTest` (the icon stops with the guest's last grant).
120. **The icon file sits beside the workspace file** (`workspaces/<id>.icon.png`), not in `accounts.db` or the
     workspace's SQLite: no writer round trip, an atomic rename, and it travels with the workspace (M8.4b, A11).
121. **The first account of a server keeps the server's key** as its account key, so M8.4b's token files and database
     names belong to it unchanged; added accounts get random keys and `client-<server>-<account>-<workspace>.db`
     (2026-11-17).
122. **`signInAgain` still refuses another user**; adding accounts is `addAccount` / Add server's. Resuming is about one
     account's pages; an account added by an absent-minded Approve would surprise (2026-11-17).
123. **Only the open account syncs live; the others are checked every 15 minutes** (workspace list, session, token
     rotation), pages sync when opened (G-MA1) (2026-11-17).
124. **The web app: home server only, one account per browser profile**; several web accounts are not built (use another
     profile or the desktop; the universal client's tokens would give them) (2026-11-17).
125. **A second user in the same browser gets their own account slot and databases**; the previous one is marked signed
     out and its workspaces get no sync target while the cookie isn't theirs (2026-11-17).
126. **`POST /api/v1/session/logout` clears a browser session's cookie**, so the web app signs out through the JSON API
     (with its `Origin`) instead of a served form (2026-11-17).
127. **Hosted web client (planned):** per-server allow-list of client origins, empty by default; CORS without credentials;
     a foreign `Origin` accepted only with a bearer token and no cookie; a "web origin" callback kind for `/login/app`;
     refresh tokens in IndexedDB under a non-extractable WebCrypto key; strict CSP with Trusted Types and SRI (2026-11-17).

## Decisions still for the user

None open. All eight were accepted as recommended on 2026-11-16; backups were simplified on the user's request
(Decided 9, A33). New questions go to "Proposed" and "Gaps".
