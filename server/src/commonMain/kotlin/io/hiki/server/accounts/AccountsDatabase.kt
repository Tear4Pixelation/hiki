package io.hiki.server.accounts

import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import io.hiki.core.sql.SqlRow
import io.hiki.core.sql.SqlValue
import io.hiki.server.DriverSqlExecutor
import io.hiki.server.openSqlDriver
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** File name of the accounts database inside the data directory (accounts.md A11). */
const val ACCOUNTS_DATABASE_FILE = "accounts.db"

/**
 * `accounts.db`'s schema (accounts.md §11.1). Its own version in `meta` (`schema_version`), independent of the
 * workspace files' server schema and of `OPS_VERSION`; forward-only migrations; a newer file is refused.
 *
 * **Schema 1** is §11.1's DDL with these changes, recorded in accounts.md ("Built in M8.4a"):
 * - secret hashes (`sessions.secret_hash`, `app_codes.code_hash`, `one_time_links.token_hash`, `links.token_hash`) are
 *   lowercase hex `TEXT`, not `BLOB` (the server's SQL layer binds text and integers only);
 * - `sessions.previous_secret_hash` / `previous_valid_until` are replaced by the table `retired_session_secrets`, which
 *   keeps **every** rotated-away secret of a live session, so reuse of any old app token is detected (A3), not only of
 *   the last one; `sessions.rotated_at` records the last rotation;
 * - `users.last_login_at` (the admin panel's "last sign-in", A31);
 * - `login_challenges.app_request_json` is `next_path` (the local path to continue to after sign-in, e.g. the app
 *   sign-in's `/login/app?…`), and `session_kind` is the kind of session the sign-in will create (browser today; an
 *   app session if a native credential endpoint is ever added, see [SignInService]);
 * - `app_codes.redirect` (the code is bound to the redirect it was issued for, RFC 6749 §4.1.3);
 * - `one_time_links.id`, a public handle to list and revoke invites without exposing the token's hash;
 * - `sessions.revoked_by_session` (which session revoked it: the 401 `sessionRevoked` can name that device, ui-login.md
 *   question 8);
 * - `app_requests`: a validated `/login/app` request lives 10 minutes (ui-login.md §3), across the sign-in in between.
 */
internal object AccountsSchema {
    const val VERSION: Int = 17

    /** M8.6 (organizations): directory settings of organization workspaces, template shares, the org audit lookups. */
    private val organizationStatements: List<String> = listOf(
        "CREATE INDEX workspaces_org_access ON workspaces(owner_kind, owner_id, deleted_at)",
        """CREATE TABLE template_shares(id TEXT PRIMARY KEY, workspace_id TEXT NOT NULL, type_ids_json TEXT NOT NULL,
          audience TEXT NOT NULL, created_by TEXT NOT NULL, created_at INTEGER NOT NULL, revoked_at INTEGER)""",
        "CREATE INDEX template_shares_workspace ON template_shares(workspace_id, revoked_at)",
        "CREATE INDEX audit_actor_action ON audit_events(actor_user_id, action, workspace_id)",
    )

    /**
     * Key `v` migrates from version `v` to `v + 1`, in one transaction.
     * - 1 → 2 (M8.6): `workspaces.org_access` (`open` | `closed` | `private`; null for personal workspaces) and
     *   `workspaces.join_role` (Open workspaces' join role; null = editor), `template_shares`, two indexes.
     * - 2 → 3 (M8.5, share links): `links.token_sealed` (the token sealed under the server key, so Full holders can copy
     *   a link's address any time, gap G-SH1) and `links.last_used_at` (the dialog's "last used 2 hours ago"); an index
     *   for kept links by link.
     * - 3 → 4 (M8.7, groups, accounts.md §7a GR1, GR5, GR6, GR13): `groups`, `group_members`, `group_managers`,
     *   `invite_links`, `invite_link_uses`, `user_hidden`, `user_seen`, `org_blocks`. The migration marks every
     *   workspace a user already has (`workspace_index`) as seen, so nothing turns "New" (GR1). Secret columns are hex
     *   `TEXT` as everywhere in this file (`invite_links.token_hash`, `token_sealed`), not `BLOB` as the spec's DDL says.
     * - 4 → 5 (M8.7 GR-M7, the SSO seam, A7 and §7a GR9): `org_identity_providers` with `group_mapping_json`.
     * - 5 → 6 (M9.4, agents, accounts.md 17): `agents`, `agent_keys` (hashed `hiki_agent_…` keys, hex `TEXT` as the
     *   rest) and `agent_workspaces` (a cache of the workspaces where an agent was granted something, for "Where it has
     *   access", the agent's own `get_access` and the cleanup on deletion; the workspace files are the authority).
     * - 6 → 7 (M9.7, the admin account, accounts.md item 19): `users.kind` (`person` | `admin`, default `person`). Every
     *   existing account is a person's; server admins keep `server_role = 'Admin'` **transitionally** until the admin
     *   account exists (its creation moves the role off people's accounts), so the server is never without an
     *   administrator. Nothing else changes: memberships, Owner roles and workspaces stay as they are.
     * - 7 → 8 (M9.8, OAuth for the MCP endpoint, accounts.md "MCP" → "OAuth"): `oauth_clients` (DCR registrations and
     *   the cache of fetched client metadata documents), `oauth_requests` (validated authorization requests across the
     *   sign-in, 10 minutes), `oauth_connections` (one per agent and client: the consent), `oauth_codes` (one-time, 60 s)
     *   and `oauth_tokens` (access and refresh tokens). Every secret is a SHA-256 hex hash as elsewhere in this file.
     * - 8 → 9: `workspace_moves` (see [moveStatements]).
     * - 9 → 10 (account preferences, ui-settings.md §8.2, 2026-11-25): `user_preferences`, one row per user and
     *   allowlisted key. Only adds an empty table: existing rows are untouched, and an older server refuses the file.
     * - 10 → 11 (the Inbox, notifications-api.md §6, §7, 2026-11-27): see [inboxStatements]. Only adds nullable or
     *   defaulted columns, tables and indexes; existing notifications keep `kind`, `payload_json` and `read_at` and get
     *   the key `legacy:<id>`, so the new unique index holds for them.
     * - 11 → 12 (published sites, docs/publish.md §2.2, 2026-11-28): see [publishStatements]. Only adds empty tables and
     *   indexes: nothing existing changes, and an older server refuses the file.
     * - 12 → 13 (guest accounts, docs/guest-accounts.md §10, 2026-11-30): see [guestStatements]. Only adds columns with
     *   defaults (every existing account is a `member`, no remove-after, no inviter) and an index.
     * - 13 → 14 (guest invites by members, guest-accounts.md Q2, 2026-11-30): see [guestNoAccessStatements]. One
     *   nullable column: no account is marked as without access until the hourly job looks.
     * - 14 → 15 (scheduler, reminders and checks, docs/scheduler.md §3.1, §4.1, §4.2, 2026-12-04): see
     *   [schedulerStatements]. Only adds empty tables and indexes: nothing existing changes, and an older server refuses
     *   the file.
     * - 16 → 17 (custom addresses and page addresses, docs/publish.md §11.7, 2026-12-19): see [addressStatements]. Only
     *   adds tables, nullable or defaulted columns and indexes (the site slug's unique index becomes per address).
     */
    val migrations: Map<Int, List<String>> = mapOf(
        1 to listOf(
            "ALTER TABLE workspaces ADD COLUMN org_access TEXT",
            "ALTER TABLE workspaces ADD COLUMN join_role TEXT",
        ) + organizationStatements,
        2 to linkStatements,
        4 to identityProviderStatements,
        5 to agentStatements,
        6 to listOf("ALTER TABLE users ADD COLUMN kind TEXT NOT NULL DEFAULT 'person'"),
        7 to oauthStatements,
        8 to moveStatements,
        9 to preferenceStatements,
        10 to listOf(
            "ALTER TABLE notifications ADD COLUMN source_key TEXT",
            "ALTER TABLE notifications ADD COLUMN workspace_id TEXT",
            "ALTER TABLE notifications ADD COLUMN page_id TEXT",
            "ALTER TABLE notifications ADD COLUMN thread_id TEXT",
            "ALTER TABLE notifications ADD COLUMN archived_at INTEGER",
            "ALTER TABLE notifications ADD COLUMN version INTEGER NOT NULL DEFAULT 0",
            "UPDATE notifications SET source_key = 'legacy:' || id WHERE source_key IS NULL",
        ) + inboxStatements,
        11 to publishStatements,
        12 to guestStatements,
        13 to guestNoAccessStatements,
        14 to schedulerStatements,
        15 to iterationStatements,
        16 to addressStatements,
        3 to groupStatements + listOf(
            "INSERT OR IGNORE INTO user_seen(user_id, kind, workspace_id, page_id, seen_at) SELECT user_id, 'workspace', workspace_id, '', 0 FROM workspace_index",
        ),
    )

    /**
     * Schema 9 (moves across workspaces, docs/move-across-workspaces.md §2.4, 2026-11-24): `workspace_moves`, the
     * coordinator's durable record of each move or copy. `state`: `prepared` → `exported` → `imported` → `done` |
     * `aborted`. `record_json` holds what recovery and the undo need (the export's page ids, the old parent and positions,
     * the entries the move removed, the import's page ids in the target). `undo_of` names the move an undo reverses.
     */
    private val moveStatements: List<String>
        get() = listOf(
            """CREATE TABLE workspace_moves(id TEXT PRIMARY KEY, source_id TEXT NOT NULL, target_id TEXT NOT NULL,
              mode TEXT NOT NULL, actor_user_id TEXT NOT NULL, state TEXT NOT NULL, record_json TEXT NOT NULL,
              undo_of TEXT, created_at INTEGER NOT NULL, finished_at INTEGER)""",
            "CREATE INDEX workspace_moves_state ON workspace_moves(state)",
        )

    /**
     * Schema 10 (account preferences, ui-settings.md §8.2): the user's own preferences, keys from
     * [io.hiki.core.accounts.AccountPreferences.ALLOWED_KEYS], values of at most 256 bytes. `updated_at` is the server's
     * receive time (last write wins) and strictly increases per user, so its maximum is the set's version. The keys
     * `spelling/…` are the user's words, rules and languages, with an `updated_at` of their own ([SpellingDirectory]).
     */
    private val preferenceStatements: List<String>
        get() = listOf(
            """CREATE TABLE user_preferences(user_id TEXT NOT NULL REFERENCES users(id), key TEXT NOT NULL,
              value TEXT NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(user_id, key))""",
        )

    /**
     * Schema 11 (the Inbox, notifications-api.md §6–§8): `notifications` gains `source_key` (unique per user: a second
     * event with the same key upserts), the workspace, page and thread it is about, `archived_at` and `version` (the
     * user's change counter at its last write). `inbox_versions` holds each user's counter (it only grows, also when
     * rows go) and `floor`, the newest version whose tombstone was pruned: a delta older than it is a full snapshot.
     * `notification_tombstones` records retracted and purged ids for deltas (30 days). `page_follows` and
     * `thread_mutes` are §6's tables. `agents.may_read_inbox` is §10's "May read my inbox". An agent's own items use the
     * recipient key `agent:<agentId>` in `user_id` (user ids are UUIDs, so the keys never meet).
     */
    private val inboxStatements: List<String>
        get() = listOf(
            "CREATE UNIQUE INDEX notifications_source ON notifications(user_id, source_key)",
            "CREATE INDEX notifications_page ON notifications(workspace_id, page_id)",
            "CREATE INDEX notifications_version ON notifications(user_id, version)",
            "CREATE TABLE inbox_versions(user_id TEXT PRIMARY KEY, version INTEGER NOT NULL, floor INTEGER NOT NULL DEFAULT 0)",
            // §10: an agent's "May read my inbox" (off by default).
            "ALTER TABLE agents ADD COLUMN may_read_inbox INTEGER NOT NULL DEFAULT 0",
            """CREATE TABLE notification_tombstones(user_id TEXT NOT NULL, id TEXT NOT NULL, version INTEGER NOT NULL,
              at INTEGER NOT NULL, PRIMARY KEY(user_id, id))""",
            "CREATE INDEX notification_tombstones_at ON notification_tombstones(at)",
            """CREATE TABLE page_follows(user_id TEXT NOT NULL, workspace_id TEXT NOT NULL, page_id TEXT NOT NULL,
              state TEXT NOT NULL, reason TEXT NOT NULL, at INTEGER NOT NULL, PRIMARY KEY(user_id, workspace_id, page_id))""",
            "CREATE INDEX page_follows_page ON page_follows(workspace_id, page_id, state)",
            """CREATE TABLE thread_mutes(user_id TEXT NOT NULL, workspace_id TEXT NOT NULL, thread_id TEXT NOT NULL,
              at INTEGER NOT NULL, PRIMARY KEY(user_id, workspace_id, thread_id))""",
        )

    /**
     * M8.7 GR-M7 (accounts.md A7, §7a GR9, the SSO seam): an organization's identity providers, with
     * `group_mapping_json` (a claim value → a Hiki group id, for the claim route). Nothing writes rows yet: SSO and SCIM
     * come later; the table exists so that nothing needs a redesign then. `scim_token_hash` is hex `TEXT` as the rest.
     */
    private val identityProviderStatements: List<String>
        get() = listOf(
            """CREATE TABLE org_identity_providers(id TEXT PRIMARY KEY, org_id TEXT NOT NULL REFERENCES organizations(id),
              kind TEXT NOT NULL, name TEXT NOT NULL, config_json TEXT NOT NULL DEFAULT '{}', scim_token_hash TEXT,
              group_mapping_json TEXT NOT NULL DEFAULT '{}', created_at INTEGER NOT NULL)""",
            "CREATE INDEX org_identity_providers_org ON org_identity_providers(org_id)",
        )

    /** M9.4 (agents, accounts.md 17): agents, their keys, and where they were granted something. */
    private val agentStatements: List<String>
        get() = listOf(
            """CREATE TABLE agents(id TEXT PRIMARY KEY, owner_user_id TEXT NOT NULL REFERENCES users(id), name TEXT NOT NULL,
              created_at INTEGER NOT NULL, deleted_at INTEGER)""",
            "CREATE INDEX agents_owner ON agents(owner_user_id, deleted_at)",
            """CREATE TABLE agent_keys(id TEXT PRIMARY KEY, agent_id TEXT NOT NULL REFERENCES agents(id), name TEXT NOT NULL,
              secret_hash TEXT NOT NULL UNIQUE, created_at INTEGER NOT NULL, expires_at INTEGER, last_used_at INTEGER,
              revoked_at INTEGER)""",
            "CREATE INDEX agent_keys_agent ON agent_keys(agent_id, revoked_at)",
            """CREATE TABLE agent_workspaces(agent_id TEXT NOT NULL REFERENCES agents(id), workspace_id TEXT NOT NULL,
              PRIMARY KEY(agent_id, workspace_id))""",
        )

    /** M9.8 (OAuth for the MCP endpoint): clients, pending requests, connections, codes, tokens. Hashes as hex `TEXT`. */
    private val oauthStatements: List<String>
        get() = listOf(
            """CREATE TABLE oauth_clients(id TEXT PRIMARY KEY, kind TEXT NOT NULL, name TEXT NOT NULL, client_uri TEXT,
              redirect_uris_json TEXT NOT NULL, created_at INTEGER NOT NULL, expires_at INTEGER, last_used_at INTEGER)""",
            """CREATE TABLE oauth_requests(id_hash TEXT PRIMARY KEY, client_id TEXT NOT NULL, redirect_uri TEXT NOT NULL,
              state TEXT, code_challenge TEXT NOT NULL, scope TEXT NOT NULL, resource TEXT NOT NULL, created_at INTEGER NOT NULL,
              expires_at INTEGER NOT NULL)""",
            """CREATE TABLE oauth_connections(id TEXT PRIMARY KEY, agent_id TEXT NOT NULL REFERENCES agents(id),
              client_id TEXT NOT NULL, client_name TEXT NOT NULL, client_host TEXT NOT NULL, redirect_host TEXT NOT NULL,
              scope TEXT NOT NULL, created_at INTEGER NOT NULL, last_used_at INTEGER, revoked_at INTEGER)""",
            "CREATE INDEX oauth_connections_agent ON oauth_connections(agent_id, revoked_at)",
            """CREATE TABLE oauth_codes(code_hash TEXT PRIMARY KEY, connection_id TEXT NOT NULL, family_id TEXT NOT NULL,
              client_id TEXT NOT NULL, redirect_uri TEXT NOT NULL, code_challenge TEXT NOT NULL, scope TEXT NOT NULL,
              resource TEXT NOT NULL, expires_at INTEGER NOT NULL, used_at INTEGER)""",
            """CREATE TABLE oauth_tokens(token_hash TEXT PRIMARY KEY, kind TEXT NOT NULL, connection_id TEXT NOT NULL,
              family_id TEXT NOT NULL, scope TEXT NOT NULL, resource TEXT NOT NULL, created_at INTEGER NOT NULL,
              expires_at INTEGER NOT NULL, rotated_at INTEGER, revoked_at INTEGER)""",
            "CREATE INDEX oauth_tokens_connection ON oauth_tokens(connection_id)",
            "CREATE INDEX oauth_tokens_family ON oauth_tokens(family_id)",
        )

    /** M8.7 (groups, invite links, consent, blocks; accounts.md §7a). */
    private val groupStatements: List<String>
        get() = listOf(
            """CREATE TABLE groups(id TEXT PRIMARY KEY, scope_kind TEXT NOT NULL, scope_id TEXT NOT NULL, name TEXT NOT NULL,
              name_key TEXT NOT NULL, description TEXT, created_by TEXT, created_at INTEGER NOT NULL, sso_provider_id TEXT,
              sso_external_id TEXT, sso_via TEXT, sso_synced_at INTEGER, promoted_from TEXT)""",
            "CREATE UNIQUE INDEX groups_name ON groups(scope_kind, scope_id, name_key)",
            "CREATE UNIQUE INDEX groups_sso ON groups(sso_provider_id, sso_external_id) WHERE sso_provider_id IS NOT NULL",
            """CREATE TABLE group_members(group_id TEXT NOT NULL REFERENCES groups(id) ON DELETE CASCADE,
              user_id TEXT NOT NULL REFERENCES users(id), source TEXT NOT NULL, source_id TEXT, added_by TEXT,
              added_at INTEGER NOT NULL, PRIMARY KEY(group_id, user_id))""",
            "CREATE INDEX group_members_user ON group_members(user_id)",
            """CREATE TABLE group_managers(group_id TEXT NOT NULL REFERENCES groups(id) ON DELETE CASCADE,
              user_id TEXT NOT NULL REFERENCES users(id), added_by TEXT, added_at INTEGER NOT NULL, PRIMARY KEY(group_id, user_id))""",
            """CREATE TABLE invite_links(id TEXT PRIMARY KEY, scope_kind TEXT NOT NULL, scope_id TEXT NOT NULL,
              token_hash TEXT NOT NULL UNIQUE, token_sealed TEXT NOT NULL, payload_json TEXT NOT NULL,
              max_uses INTEGER NOT NULL CHECK(max_uses BETWEEN 1 AND 1000), use_count INTEGER NOT NULL DEFAULT 0,
              allow_new_accounts INTEGER NOT NULL DEFAULT 0, expires_at INTEGER NOT NULL, created_by TEXT NOT NULL,
              created_at INTEGER NOT NULL, revoked_at INTEGER, revoked_by TEXT)""",
            "CREATE INDEX invite_links_scope ON invite_links(scope_kind, scope_id)",
            """CREATE TABLE invite_link_uses(link_id TEXT NOT NULL REFERENCES invite_links(id), user_id TEXT NOT NULL,
              used_at INTEGER NOT NULL, new_account INTEGER NOT NULL, state TEXT NOT NULL, applied_json TEXT,
              PRIMARY KEY(link_id, user_id))""",
            """CREATE TABLE user_hidden(user_id TEXT NOT NULL, kind TEXT NOT NULL, workspace_id TEXT NOT NULL,
              page_id TEXT NOT NULL DEFAULT '', hidden_at INTEGER NOT NULL, PRIMARY KEY(user_id, kind, workspace_id, page_id))""",
            """CREATE TABLE user_seen(user_id TEXT NOT NULL, kind TEXT NOT NULL, workspace_id TEXT NOT NULL,
              page_id TEXT NOT NULL DEFAULT '', seen_at INTEGER NOT NULL, PRIMARY KEY(user_id, kind, workspace_id, page_id))""",
            """CREATE TABLE org_blocks(org_id TEXT NOT NULL REFERENCES organizations(id), user_id TEXT NOT NULL REFERENCES users(id),
              blocked_by TEXT NOT NULL, blocked_at INTEGER NOT NULL, note TEXT, PRIMARY KEY(org_id, user_id))""",
        )

    /**
     * Schema 12 (published sites, docs/publish.md §2.2): looked up before any workspace is opened, like link tokens.
     * - `publications`: one site per workspace and root page (null root: the whole workspace). `slug` is NULL once an
     *   unpublished site's 90 days of reservation are over; `listed` is "List in search engines".
     * - `publication_slugs`: a site's earlier slugs (301 to the current one until another site takes the slug).
     * - `published_versions`: the bundle as received (`model_json`, the source of truth: the HTML is regenerated from
     *   it), its label, who and when; `deleted_at` answers 410 and lets Undo restore it.
     * - `published_files`: each version's files by path, as content-hashed blobs on disk (shared across versions).
     * - `published_pages`: each version's pages (slug, title, the hash of the page's own content for `lastmod`).
     * - `published_page_slugs`: every slug a page had in a site (301 to its current one).
     * - `workspace_publish_settings`: the workspace's "Allow publishing" (no row: allowed).
     */
    private val publishStatements: List<String>
        get() = listOf(
            """CREATE TABLE publications(id TEXT PRIMARY KEY, workspace_id TEXT NOT NULL, root_page_id TEXT, scope TEXT NOT NULL,
              slug TEXT, status TEXT NOT NULL, live_version_id TEXT, listed INTEGER NOT NULL DEFAULT 0,
              properties_shown INTEGER NOT NULL DEFAULT 0, site_name TEXT NOT NULL, language TEXT NOT NULL,
              created_by TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, unpublished_at INTEGER)""",
            "CREATE UNIQUE INDEX publications_slug ON publications(slug) WHERE slug IS NOT NULL",
            "CREATE UNIQUE INDEX publications_root ON publications(workspace_id, COALESCE(root_page_id, ''))",
            "CREATE TABLE publication_slugs(slug TEXT PRIMARY KEY, publication_id TEXT NOT NULL, retired_at INTEGER NOT NULL)",
            """CREATE TABLE published_versions(id TEXT PRIMARY KEY, publication_id TEXT NOT NULL, label TEXT NOT NULL,
              note TEXT NOT NULL DEFAULT '', created_by TEXT NOT NULL, created_at INTEGER NOT NULL, model_json TEXT NOT NULL,
              model_hash TEXT NOT NULL, page_count INTEGER NOT NULL, deleted_at INTEGER)""",
            "CREATE UNIQUE INDEX published_versions_label ON published_versions(publication_id, label)",
            """CREATE TABLE published_files(version_id TEXT NOT NULL, path TEXT NOT NULL, blob_hash TEXT NOT NULL,
              content_type TEXT NOT NULL, size INTEGER NOT NULL, PRIMARY KEY(version_id, path))""",
            "CREATE INDEX published_files_blob ON published_files(blob_hash)",
            """CREATE TABLE published_pages(version_id TEXT NOT NULL, page_id TEXT NOT NULL, slug TEXT NOT NULL,
              title TEXT NOT NULL, parent_id TEXT, description TEXT, first_image TEXT, content_hash TEXT NOT NULL,
              file TEXT NOT NULL, position INTEGER NOT NULL, PRIMARY KEY(version_id, page_id))""",
            "CREATE INDEX published_pages_slug ON published_pages(version_id, slug)",
            """CREATE TABLE published_page_slugs(publication_id TEXT NOT NULL, slug TEXT NOT NULL, page_id TEXT NOT NULL,
              PRIMARY KEY(publication_id, slug))""",
            "CREATE TABLE workspace_publish_settings(workspace_id TEXT PRIMARY KEY, allow_publishing INTEGER NOT NULL)",
        )

    /**
     * Schema 13 (guest accounts, docs/guest-accounts.md §10): `users.account_type` (`member` | `guest`; the admin account
     * stays `kind = admin` and type `member`), `users.remove_after` (a guest account is disabled on that day, epoch ms),
     * `users.invited_by` (who made the invite the account came from; null for older accounts), and the index the daily
     * expiry job reads.
     */
    private val guestStatements: List<String>
        get() = listOf(
            "ALTER TABLE users ADD COLUMN account_type TEXT NOT NULL DEFAULT 'member'",
            "ALTER TABLE users ADD COLUMN remove_after INTEGER",
            "ALTER TABLE users ADD COLUMN invited_by TEXT",
            "CREATE INDEX users_remove_after ON users(remove_after) WHERE remove_after IS NOT NULL",
        )

    /**
     * Schema 14 (guest-accounts.md Q2, decided 2026-11-30): `users.no_access_since`, when the hourly job first saw a
     * guest account with no access left (epoch ms; null: it has access, or isn't a guest account). After 30 days the
     * account is disabled and listed as due for removal; access again (or enabling it) clears it.
     */
    private val guestNoAccessStatements: List<String>
        get() = listOf("ALTER TABLE users ADD COLUMN no_access_since INTEGER")

    /**
     * Schema 15 (docs/scheduler.md): `scheduled_jobs`, the durable job table of the one runner (§3.1; reminders and the
     * daily checks), `link_usage` (opens per link and ISO week, no identity, §4.1) and `check_findings` (one row per check
     * and subject, §4.2). Beyond the spec's DDL, `scheduled_jobs.subject_state` holds the subject's own lifecycle where
     * it differs from the runner's state (a reminder: `upcoming` | `snoozed` | `fired` | `done`), so "my reminders" is
     * one indexed query; `check_findings.never_ask` is the ⋯ menu's "Don't ask again" (Q12).
     */
    /**
     * Schema 16 (iterations, docs/iterations.md §12): `published_versions.iteration_id`, the "Published" iteration the
     * version saved of its root page (null: a workspace site, or a version from before). Only adds a column.
     */
    private val iterationStatements: List<String>
        get() = listOf("ALTER TABLE published_versions ADD COLUMN iteration_id TEXT")

    /**
     * Schema 17 (custom addresses and page addresses, docs/publish.md §11.7): only new tables, nullable or defaulted
     * columns and indexes; no row changes.
     * - `publish_addresses`: hosts the server admin added; `state` `checking` | `ready` | `wrong`, `warning_since` when
     *   the daily check found a Ready address no longer pointing here (it stays served); `https_state` the HTTPS check
     *   of a Ready address (`ok` | `pending` | `missing` | `unreachable` | `elsewhere`, null: not checked),
     *   `https_failing_since` when HTTPS stopped working after it had worked.
     * - `publish_address_grants`: the one workspace an address is granted to (one server is one organization).
     * - `publications.address_id` (null: `/p/`; the site path stays in `slug`, empty only on a custom address, several
     *   words allowed), `offline_reason` / `offline_from` (a site that lost its address, §11.6). The site path is unique
     *   per address (`publications_address_slug` replaces `publications_slug`).
     * - `published_page_slugs.pinned`: the page's current address was edited by hand (11.8.3).
     * - `slug_history`: earlier site paths on custom addresses (301 to the site's current URL), keyed by address;
     *   `/p/` keeps `publication_slugs`.
     * - `workspace_publish_settings.last_address_id`: where the workspace last published (11.8.6; null: `/p/`).
     */
    private val addressStatements: List<String>
        get() = listOf(
            """CREATE TABLE publish_addresses(id TEXT PRIMARY KEY, host TEXT NOT NULL UNIQUE, state TEXT NOT NULL,
              checked_at INTEGER, warning_since INTEGER, added_at INTEGER NOT NULL, added_by TEXT, https_state TEXT,
              https_checked_at INTEGER, https_failing_since INTEGER)""",
            """CREATE TABLE publish_address_grants(address_id TEXT PRIMARY KEY, workspace_id TEXT NOT NULL,
              granted_at INTEGER NOT NULL, granted_by TEXT)""",
            "CREATE INDEX publish_address_grants_workspace ON publish_address_grants(workspace_id)",
            "ALTER TABLE publications ADD COLUMN address_id TEXT",
            "ALTER TABLE publications ADD COLUMN offline_reason TEXT",
            "ALTER TABLE publications ADD COLUMN offline_from TEXT",
            "DROP INDEX publications_slug",
            "CREATE UNIQUE INDEX publications_address_slug ON publications(COALESCE(address_id, ''), slug) WHERE slug IS NOT NULL",
            "CREATE INDEX publications_address ON publications(address_id) WHERE address_id IS NOT NULL",
            "ALTER TABLE published_page_slugs ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0",
            """CREATE TABLE slug_history(address_id TEXT NOT NULL, path TEXT NOT NULL, publication_id TEXT NOT NULL,
              retired_at INTEGER NOT NULL, PRIMARY KEY(address_id, path))""",
            "ALTER TABLE workspace_publish_settings ADD COLUMN last_address_id TEXT",
        )

    private val schedulerStatements: List<String>
        get() = listOf(
            """CREATE TABLE scheduled_jobs(id TEXT PRIMARY KEY, kind TEXT NOT NULL, owner_id TEXT, workspace_id TEXT,
              page_id TEXT, block_id TEXT, run_at INTEGER NOT NULL, state TEXT NOT NULL, subject_state TEXT,
              payload_json TEXT NOT NULL DEFAULT '{}', attempts INTEGER NOT NULL DEFAULT 0, lease_until INTEGER,
              last_run_at INTEGER, last_error TEXT, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)""",
            "CREATE INDEX scheduled_jobs_due ON scheduled_jobs(state, run_at)",
            "CREATE INDEX scheduled_jobs_owner ON scheduled_jobs(owner_id, state, run_at)",
            "CREATE INDEX scheduled_jobs_page ON scheduled_jobs(workspace_id, page_id)",
            """CREATE TABLE link_usage(link_id TEXT NOT NULL, week TEXT NOT NULL, opens INTEGER NOT NULL,
              PRIMARY KEY(link_id, week))""",
            """CREATE TABLE check_findings(check_name TEXT NOT NULL, subject_id TEXT NOT NULL, org_id TEXT, workspace_id TEXT,
              found_at INTEGER NOT NULL, detail_json TEXT NOT NULL, state TEXT NOT NULL, kept_until INTEGER, kept_by TEXT,
              never_ask INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(check_name, subject_id))""",
            "CREATE INDEX check_findings_org ON check_findings(org_id, state)",
        )

    /** M8.5 (share links): the sealed token, last use, kept links by link. */
    private val linkStatements: List<String>
        get() = listOf(
            "ALTER TABLE links ADD COLUMN token_sealed TEXT",
            "ALTER TABLE links ADD COLUMN last_used_at INTEGER",
            "CREATE INDEX kept_links_link ON kept_links(link_id)",
        )

    val createAll: List<String> = listOf(
        """CREATE TABLE users(id TEXT PRIMARY KEY, username TEXT NOT NULL UNIQUE, display_name TEXT NOT NULL,
          server_role TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL, password_changed_at INTEGER,
          failed_logins INTEGER NOT NULL DEFAULT 0, next_attempt_at INTEGER, last_login_at INTEGER,
          settings_json TEXT NOT NULL DEFAULT '{}', kind TEXT NOT NULL DEFAULT 'person')""",
        """CREATE TABLE credentials(id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id), kind TEXT NOT NULL,
          data TEXT NOT NULL, created_at INTEGER NOT NULL, last_used_at INTEGER, used_at INTEGER)""",
        "CREATE INDEX credentials_user ON credentials(user_id, kind)",
        """CREATE TABLE sessions(id TEXT PRIMARY KEY, secret_hash TEXT NOT NULL UNIQUE, kind TEXT NOT NULL,
          user_id TEXT REFERENCES users(id), link_id TEXT, device_name TEXT NOT NULL, created_at INTEGER NOT NULL,
          last_seen_at INTEGER NOT NULL, last_seen_ip TEXT, expires_at INTEGER NOT NULL, idle_expires_at INTEGER NOT NULL,
          recent_auth_at INTEGER, rotated_at INTEGER, csrf_token TEXT NOT NULL, display_name TEXT, revoked_at INTEGER,
          revoked_reason TEXT, revoked_by_session TEXT)""",
        "CREATE INDEX sessions_user ON sessions(user_id, revoked_at)",
        "CREATE INDEX sessions_link ON sessions(link_id, revoked_at)",
        """CREATE TABLE retired_session_secrets(secret_hash TEXT PRIMARY KEY, session_id TEXT NOT NULL,
          valid_until INTEGER NOT NULL)""",
        "CREATE INDEX retired_session_secrets_session ON retired_session_secrets(session_id)",
        """CREATE TABLE login_challenges(id TEXT PRIMARY KEY, user_id TEXT NOT NULL, state TEXT NOT NULL,
          attempts INTEGER NOT NULL, expires_at INTEGER NOT NULL, next_path TEXT, session_kind TEXT NOT NULL DEFAULT 'Browser')""",
        """CREATE TABLE app_requests(id TEXT PRIMARY KEY, challenge TEXT NOT NULL, redirect TEXT NOT NULL,
          device_name TEXT NOT NULL, state TEXT, login_hint TEXT, created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL)""",
        """CREATE TABLE app_codes(code_hash TEXT PRIMARY KEY, user_id TEXT NOT NULL, challenge TEXT NOT NULL,
          device_name TEXT NOT NULL, redirect TEXT NOT NULL, expires_at INTEGER NOT NULL)""",
        """CREATE TABLE organizations(id TEXT PRIMARY KEY, name TEXT NOT NULL, created_at INTEGER NOT NULL,
          deleted_at INTEGER, settings_json TEXT NOT NULL DEFAULT '{}')""",
        """CREATE TABLE org_members(org_id TEXT NOT NULL REFERENCES organizations(id),
          user_id TEXT NOT NULL REFERENCES users(id), role TEXT NOT NULL, added_by TEXT, added_at INTEGER NOT NULL,
          PRIMARY KEY(org_id, user_id))""",
        "CREATE INDEX org_members_user ON org_members(user_id)",
        """CREATE TABLE workspaces(id TEXT PRIMARY KEY, name TEXT NOT NULL, owner_kind TEXT NOT NULL,
          owner_id TEXT NOT NULL, created_at INTEGER NOT NULL, deleted_at INTEGER, quota_bytes INTEGER, org_access TEXT,
          join_role TEXT)""",
        "CREATE INDEX workspaces_owner ON workspaces(owner_kind, owner_id)",
        """CREATE TABLE workspace_index(user_id TEXT NOT NULL, workspace_id TEXT NOT NULL, relation TEXT NOT NULL,
          PRIMARY KEY(user_id, workspace_id))""",
        """CREATE TABLE links(id TEXT PRIMARY KEY, workspace_id TEXT NOT NULL, target_kind TEXT NOT NULL,
          target_id TEXT NOT NULL, options_json TEXT NOT NULL DEFAULT '{}', audience TEXT NOT NULL, password_hash TEXT,
          expires_at INTEGER, token_hash TEXT NOT NULL UNIQUE, status TEXT NOT NULL, created_by TEXT NOT NULL,
          created_at INTEGER NOT NULL, revoked_at INTEGER, failed_unlocks INTEGER NOT NULL DEFAULT 0,
          next_unlock_at INTEGER)""",
        "CREATE INDEX links_target ON links(workspace_id, target_kind, target_id)",
        """CREATE TABLE link_unlocks(session_id TEXT NOT NULL, link_id TEXT NOT NULL, at INTEGER NOT NULL,
          PRIMARY KEY(session_id, link_id))""",
        "CREATE TABLE kept_links(user_id TEXT NOT NULL, link_id TEXT NOT NULL, at INTEGER NOT NULL, PRIMARY KEY(user_id, link_id))",
        """CREATE TABLE one_time_links(token_hash TEXT PRIMARY KEY, id TEXT NOT NULL UNIQUE, kind TEXT NOT NULL,
          user_id TEXT, payload_json TEXT NOT NULL, created_by TEXT, created_at INTEGER NOT NULL, expires_at INTEGER,
          used_at INTEGER, revoked_at INTEGER)""",
        "CREATE INDEX one_time_links_kind ON one_time_links(kind, used_at, revoked_at)",
        """CREATE TABLE notifications(id TEXT PRIMARY KEY, user_id TEXT NOT NULL, kind TEXT NOT NULL,
          payload_json TEXT NOT NULL, created_at INTEGER NOT NULL, read_at INTEGER, source_key TEXT, workspace_id TEXT,
          page_id TEXT, thread_id TEXT, archived_at INTEGER, version INTEGER NOT NULL DEFAULT 0)""",
        "CREATE INDEX notifications_user ON notifications(user_id, created_at)",
        "CREATE TABLE server_settings(key TEXT PRIMARY KEY, value TEXT NOT NULL)",
        """CREATE TABLE audit_events(id INTEGER PRIMARY KEY, at INTEGER NOT NULL, actor_user_id TEXT,
          actor_session_id TEXT, actor_kind TEXT NOT NULL, ip_coarse TEXT, org_id TEXT, workspace_id TEXT,
          action TEXT NOT NULL, target_kind TEXT, target_id TEXT, detail_json TEXT NOT NULL DEFAULT '{}')""",
        "CREATE INDEX audit_at ON audit_events(at)",
        "CREATE INDEX audit_org ON audit_events(org_id, at)",
        "CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT NOT NULL)",
    ) + organizationStatements + linkStatements + groupStatements + identityProviderStatements + agentStatements + oauthStatements + moveStatements + preferenceStatements + inboxStatements + publishStatements + guestStatements + guestNoAccessStatements + schedulerStatements + iterationStatements + addressStatements

    const val SCHEMA_VERSION_KEY = "schema_version"
}

/** `accounts.db` was written by a newer server; opening it could lose data. */
class NewerAccountsDatabaseException(message: String) : IllegalStateException(message)

/**
 * `accounts.db` on one dedicated thread (SQLDelight binds a transaction to its thread; one thread also means one
 * connection on the JVM driver). Every read and write goes through [transaction] under a mutex: identity traffic is
 * small (session lookups are cached by [SessionService]), and one writer makes "check, then write" sequences atomic
 * within this process. Other processes (the admin CLI, A6) write the same file under SQLite's own locking (WAL,
 * `busy_timeout`); statements whose effect must be exactly-once across processes are single conditional `UPDATE`s
 * checked with `changes()` ([AccountsSql.update]).
 */
@OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
class AccountsDatabase private constructor(
    private var driver: SqlDriver,
    /** Opens the same file again (a whole-server restore, [reopenAfter]); null for a database opened from a driver. */
    private val reopen: (() -> SqlDriver)? = null,
) : AutoCloseable {
    private val mutex = Mutex()
    private val context = newSingleThreadContext("hiki-accounts")
    private var transacter: TransacterImpl = object : TransacterImpl(driver) {}

    /**
     * Where audit events also go once their transaction committed (A34: "also written to stdout"): one JSON line each,
     * with what the table holds (never secrets, never page titles or text).
     */
    var auditSink: (String) -> Unit = ::println

    /** Runs [block] in one transaction on the accounts thread. [block] must not suspend (it runs inside SQLite's transaction). */
    suspend fun <Result> transaction(block: AccountsSql.() -> Result): Result = mutex.withLock {
        val sql = AccountsSql(driver)
        val result = withContext(context) { transacter.transactionWithResult { sql.block() } }
        sql.auditLines.forEach { line -> runCatching { auditSink(line) } }
        result
    }

    /**
     * A whole-server restore (A33): closes the connection, runs [replace] (which swaps the file and its companions), and
     * opens, checks and migrates the file again, all under the database's lock (nothing reads or writes meanwhile).
     */
    suspend fun reopenAfter(replace: () -> Unit) {
        val opener = checkNotNull(reopen) { "this accounts database can't be reopened" }
        mutex.withLock {
            withContext(context) {
                driver.close()
                replace()
                val fresh = opener()
                try {
                    prepare(fresh)
                } catch (failure: Throwable) {
                    fresh.close()
                    throw failure
                }
                driver = fresh
                transacter = object : TransacterImpl(fresh) {}
            }
        }
    }

    override fun close() {
        driver.close()
        context.close()
    }

    companion object {
        /** Opens (creating or migrating) [ACCOUNTS_DATABASE_FILE] in [dataDirectory]. */
        fun open(dataDirectory: String): AccountsDatabase {
            val opener = { openSqlDriver(dataDirectory, ACCOUNTS_DATABASE_FILE) }
            val driver = opener()
            try {
                prepare(driver)
            } catch (failure: Throwable) {
                driver.close()
                throw failure
            }
            return AccountsDatabase(driver, opener)
        }

        fun open(driver: SqlDriver): AccountsDatabase {
            try {
                prepare(driver)
            } catch (failure: Throwable) {
                driver.close()
                throw failure
            }
            return AccountsDatabase(driver)
        }

        /** Creates or checks and migrates the schema of [driver]'s file (also a restore's copy, A33). */
        internal fun prepare(driver: SqlDriver) {
            val transacter = object : TransacterImpl(driver) {}
            val sql = AccountsSql(driver)
            val tables = sql.query("SELECT name FROM sqlite_master WHERE type = 'table'") { it.text(0) }.toSet()
            if (tables.isEmpty()) {
                transacter.transaction {
                    AccountsSchema.createAll.forEach { sql.execute(it) }
                    sql.setMeta(AccountsSchema.SCHEMA_VERSION_KEY, AccountsSchema.VERSION.toString())
                }
            }
            check("meta" in tables || tables.isEmpty()) { "accounts.db has tables but no meta table; move it away to start fresh" }
            var version = sql.meta(AccountsSchema.SCHEMA_VERSION_KEY)?.toInt() ?: 0
            if (version > AccountsSchema.VERSION) {
                throw NewerAccountsDatabaseException("accounts.db schema $version is newer than this server (${AccountsSchema.VERSION})")
            }
            while (version < AccountsSchema.VERSION) {
                val statements = AccountsSchema.migrations[version] ?: throw IllegalStateException("No migration from accounts.db schema $version")
                transacter.transaction {
                    statements.forEach { sql.execute(it) }
                    sql.setMeta(AccountsSchema.SCHEMA_VERSION_KEY, (version + 1).toString())
                }
                version++
            }
        }
    }
}

/** Statements on the accounts thread, inside [AccountsDatabase.transaction]. Arguments are `String`, `Long`, `Int`, `Boolean` or null. */
class AccountsSql internal constructor(private val driver: SqlDriver) {
    private val executor = DriverSqlExecutor(driver)

    /** Audit events written in this transaction, as stdout lines (A34), printed after it commits. */
    internal val auditLines = ArrayList<String>()

    fun execute(sql: String, vararg arguments: Any?) = executor.executeBlocking(sql, arguments.map(::toSqlValue))

    /** Runs a write and returns how many rows it changed (`changes()` on the same connection). */
    fun update(sql: String, vararg arguments: Any?): Long {
        executor.executeBlocking(sql, arguments.map(::toSqlValue))
        return driver.executeQuery(null, "SELECT changes()", { cursor ->
            cursor.next()
            QueryResult.Value(cursor.getLong(0) ?: 0L)
        }, 0).value
    }

    fun <Result> query(sql: String, vararg arguments: Any?, readRow: (SqlRow) -> Result): List<Result> =
        executor.queryBlocking(sql, arguments.map(::toSqlValue), readRow)

    fun <Result> queryOne(sql: String, vararg arguments: Any?, readRow: (SqlRow) -> Result): Result? =
        query(sql, *arguments, readRow = readRow).firstOrNull()

    fun count(sql: String, vararg arguments: Any?): Long = queryOne(sql, *arguments) { it.long(0) } ?: 0L

    fun meta(key: String): String? = queryOne("SELECT value FROM meta WHERE key = ?", key) { it.text(0) }

    fun setMeta(key: String, value: String) = execute("INSERT OR REPLACE INTO meta(key, value) VALUES (?, ?)", key, value)

    fun setting(key: String): String? = queryOne("SELECT value FROM server_settings WHERE key = ?", key) { it.text(0) }

    fun setSetting(key: String, value: String) = execute("INSERT OR REPLACE INTO server_settings(key, value) VALUES (?, ?)", key, value)

    private fun toSqlValue(value: Any?): SqlValue = when (value) {
        null -> SqlValue.Null
        is String -> SqlValue.Text(value)
        is Long -> SqlValue.Integer(value)
        is Int -> SqlValue.Integer(value.toLong())
        is Boolean -> SqlValue.Integer(if (value) 1 else 0)
        else -> throw IllegalArgumentException("unsupported SQL argument ${value::class}")
    }
}

/** The column, or null if it is NULL. */
internal fun SqlRow.longOrNull(column: Int): Long? = if (isNull(column)) null else long(column)
