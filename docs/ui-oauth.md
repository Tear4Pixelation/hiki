# OAuth consent and agent connections: UI spec

> Status: **approved by the user 2026-11-20** ("Looks good", with the recommendations below); **screens 1–5 built
> 2026-11-20** in the server (`OAuthPages.kt`, `hiki-auth.css`, `hiki.js`; `OAuthPagesTest`). **Reference HTML:
> `Protiki/oauth-consent/oauth-consent.html`**, a frozen copy; `mockups/oauth-consent.html` (served on 18736) may keep
> changing. Where the reference and this document disagree, this document wins.
>
> Builds on [accounts.md](accounts.md) item 17 and the MCP section's "OAuth" part (the backend, M9.8),
> [ui-login.md](ui-login.md) (the login card: the consent page is a served page in it) and [ui-agents.md](ui-agents.md)
> §4 (Account → Agents).

## Decisions (the user, 2026-11-20)

1. **Which agent: variant A.** One line "New agent: Claude" with **Change**, which opens the person's agents in place
   (without script: a plain link). The agent already connected to this client is preselected (that is the step-up).
2. **Access now: variant C.** Both offered, **"Nothing yet" by default** ("share pages with it from their Share
   button"); choosing "Whole workspaces" shows the person's workspaces with No access / Can view / Can edit, never
   above their own role; with a read-only request Can edit is disabled with a tooltip. An existing agent keeps its own
   access: no workspace picks for it.
3. **Name taken:** a new agent whose client name is already one of the person's agent names is called
   **"<name> (<domain>)"**, e.g. "Claude (claude.ai)".
4. **Known apps:** a short built-in list (claude.ai, chatgpt.com) never gets the "First time" tag and banner.
5. **Name doesn't match the domain** (a well-known app name from another domain, e.g. "ChatGPT" not from chatgpt.com):
   the warning tone of the unverified state.
6. **Unverifiable details** (no verifiable metadata): allowed, with the warning banner, "Not verified", the name in
   quotes and the tonal (softer) Allow.
7. **Step-up** only from read to edit ("Claude wants to edit too"); page levels stay what was shared.

## Screens (as the reference)

1. **Consent** (`/oauth/authorize`): the client as a rounded square with its initial (no logo), name and domain
   (the domain is the verified part, always shown); **Acts as** the person (@username · host) with "Use another
   account"; what it may do (Read; Read and edit, which the person can turn off); the agent (decision 1); access now
   (decision 2); the promise "It gets only what you share with it, never more than you can, never more than edit";
   **Cancel** / **Allow**. Phone: the pinned bottom column of the login card.
2. **Unusual clients**: first time (a domain **this person** never connected, decided per person, never from others' connections, the user 2026-11-20: tag and the info banner "You haven’t connected <domain> before."); a local tool (loopback redirect: allowed,
   a row saying it returns to this computer); unverified or mismatched (decisions 5, 6).
3. **Signed out**: the normal sign-in with "Sign in to connect <client> to Hiki.", 2FA, then consent.
4. **Done**: "Connected. Returning to <client>…" with a manual link; step-up allowed; a local tool: "You can close
   this tab"; Cancelled, returning.
5. **Errors**: an invalid or mismatched redirect gets one generic page that names no app and links nowhere; expired
   request ("Back to <client>"); the admin account ("It only administers the server", Switch account); a workspace
   where the person may not add agents is greyed out in the picks with a banner.
6. **Account → Agents**: list rows say "Connected via claude.ai · …"; the Connect note says to add the server as a
   connector in claude.ai or ChatGPT, other clients use a key. An agent's page lists **Connections** above Keys:
   client, "Read and edit" / "Read only" tag, domain, connected on, last used, **Disconnect** (asks; keeps the agent
   and its access). The Owners/Admins agents overview counts connections ("4 agents, 2 keys, 3 connections"), and
   "Revoke all" covers connections too.
