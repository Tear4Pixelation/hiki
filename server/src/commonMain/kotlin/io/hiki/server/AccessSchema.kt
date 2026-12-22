package io.hiki.server

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AgentId
import io.hiki.core.access.GroupId
import io.hiki.core.access.LinkId
import io.hiki.core.access.OrgId
import io.hiki.core.access.SchemaLevel
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.access.WorkspaceSettings

/**
 * The workspace's access tables (docs/accounts.md A11, A13, §11.2; server schema 11, M8.3). The workspace file is the
 * authority for its access state (proposed (20)); only its writer changes these tables, between operations, and
 * records every change in `access_log`. Nothing here is ever delivered to a device (A15: server tables are never
 * delivered); devices learn access only through its consequences (rows appearing and leaving, their own levels).
 *
 * - `workspace_settings`: A9's settings the permission core reads (`editorsMayShare`, `editorsMayEditSchema`).
 * - `access_members`: members and their roles. The owner (today the holder of the access token, `u:local`) is an Admin
 *   implicitly and is not stored.
 * - `access_entries`: one explicit entry per (page, subject); `level` None is an explicit restriction.
 * - `type_grants`: one per (type, subject), with the schema and pages facets.
 * - `access_agent_adders` (schema 13, M9.3): people and groups who may add agents ([agentsMigration]).
 * - `access_agent_grants` (schema 14, M9.4): agents' role-like workspace-level grants ([agentGrantsMigration]). Agents'
 *   page entries are ordinary `access_entries` rows (`agent`, the agent id; `agents`, `""` for the Agents row).
 * - `access_log`: every applied access command, after which server sequence, by whom. Its largest id is the **access
 *   version** a feed checks against the access snapshot it filters with (G28).
 * - `bulk_marks`: the origin and row count of every bulk change's mark (A22): `value.revertBulk`'s footprint
 *   follows the origin, and `BulkIntact` is checked against the count.
 * - `replica_scopes.level`: the level a replica was last told for each scope it holds (M8.3 level lines).
 *
 * Not built here: `page_ordinals` (A37's bitsets; the in-memory index uses hash sets until RAM is measured, G18),
 * `devices.session_id` and `operations.author_link_id` (M8.4, M8.5).
 */
internal object AccessSchema {
    val tables: List<String> = listOf(
        "CREATE TABLE workspace_settings(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)",
        """CREATE TABLE access_members(
            user_id TEXT PRIMARY KEY NOT NULL,
            role TEXT NOT NULL,
            added_by TEXT,
            added_at INTEGER NOT NULL)""",
        """CREATE TABLE access_entries(
            page_id TEXT NOT NULL,
            subject_kind TEXT NOT NULL,
            subject_id TEXT NOT NULL,
            level TEXT NOT NULL,
            set_by TEXT,
            set_at INTEGER NOT NULL,
            PRIMARY KEY(page_id, subject_kind, subject_id))""",
        "CREATE INDEX access_entries_subject ON access_entries(subject_kind, subject_id)",
        """CREATE TABLE type_grants(
            type_id TEXT NOT NULL,
            subject_kind TEXT NOT NULL,
            subject_id TEXT NOT NULL,
            schema_level TEXT NOT NULL,
            pages_level TEXT NOT NULL,
            PRIMARY KEY(type_id, subject_kind, subject_id))""",
        """CREATE TABLE access_log(
            id INTEGER PRIMARY KEY,
            after_sequence INTEGER NOT NULL,
            actor TEXT NOT NULL,
            at INTEGER NOT NULL,
            command_json TEXT NOT NULL)""",
        """CREATE TABLE bulk_marks(
            mark TEXT PRIMARY KEY NOT NULL,
            type_id TEXT NOT NULL,
            property_id TEXT,
            page_id TEXT,
            row_count INTEGER NOT NULL)""",
    )

    /** Schema 10 → 11. */
    val migration: List<String> = tables + "ALTER TABLE replica_scopes ADD COLUMN level TEXT"

    /**
     * Schema 11 → 12 (M8.7, accounts.md §7a GR1, GR13): a group's workspace role here (`access_group_members`, written
     * only by the writer; who is in the group is `accounts.db`'s) and the workspace's blocks (`access_blocks`; the note
     * is the admin's own and never leaves this table: not in the access log, not audited).
     */
    val groupsMigration: List<String> = listOf(
        "CREATE TABLE access_group_members(group_id TEXT PRIMARY KEY NOT NULL, role TEXT NOT NULL, added_by TEXT, added_at INTEGER NOT NULL)",
        "CREATE TABLE access_blocks(user_id TEXT PRIMARY KEY NOT NULL, blocked_by TEXT NOT NULL, blocked_at INTEGER NOT NULL, note TEXT)",
    )

    /**
     * Schema 12 → 13 (M9.3, accounts.md 17): "May add agents" for people and groups (`access_agent_adders`, one row per
     * `user` or `group` subject; written only by the writer, `SetMayAddAgents`). Its own table rather than a column of
     * `access_members` / `access_group_members`: the flag is independent of roles (the Add dialog gives it with "No role"
     * too), and those tables' `role` is `NOT NULL`. Admins have it implicitly and are never stored.
     */
    val agentsMigration: List<String> = listOf(
        """CREATE TABLE access_agent_adders(
            subject_kind TEXT NOT NULL,
            subject_id TEXT NOT NULL,
            set_by TEXT,
            set_at INTEGER NOT NULL,
            PRIMARY KEY(subject_kind, subject_id))""",
    )

    /**
     * Schema 13 → 14 (M9.4, accounts.md 17): an agent's role-like workspace-level grant here (`access_agent_grants`,
     * `level` `view` or `edit`; written only by the writer, `SetAgentGrant`, removed by `RemoveAgentAccess`). Who an
     * agent is and whose it is lives in `accounts.db`.
     */
    val agentGrantsMigration: List<String> = listOf(
        """CREATE TABLE access_agent_grants(
            agent_id TEXT PRIMARY KEY NOT NULL,
            level TEXT NOT NULL,
            set_by TEXT,
            set_at INTEGER NOT NULL)""",
    )

    /**
     * Schema 14 → 15 (accounts.md A16 "Property access per share", decided 2026-11-21): an entry's property access
     * (`hidden`, `read`, `edit`; NULL = the subject's default, so existing entries get the defaults without a rewrite),
     * and the row feed's new `pageValues` scope: every value row but the tags, and every preview override, of an ordinary
     * page moves there (description pages' rows stay in their type's scope). Additive; replicas receive the moved rows
     * once again under the new scope (it is "added" for every cursor).
     */
    val propertyAccessMigration: List<String> = listOf(
        "ALTER TABLE access_entries ADD COLUMN property_access TEXT",
        "UPDATE row_versions SET scope_kind = 'pageValues' WHERE scope_kind = 'page' AND (entity_kind = 'preview' OR " +
            "(entity_kind = 'value' AND entity_id NOT IN (SELECT id FROM property_values WHERE path = 'n:tags' OR substr(path, 1, 7) = ('n:tags' || char(31)))))",
    )

    /**
     * Schema 23 → 24 (accounts.md 17, page-level "May add agents", decided 2026-11-30): an entry's flag (`1` on, `0`
     * off; existing entries off). Written only by the writer (`SetEntry`); only people's and groups' entries above None
     * carry it. Additive.
     */
    val pageAgentsMigration: List<String> = listOf(
        "ALTER TABLE access_entries ADD COLUMN may_add_agents INTEGER NOT NULL DEFAULT 0",
    )

    const val SELECT_ENTRIES = "SELECT page_id, subject_kind, subject_id, level, property_access, may_add_agents FROM access_entries"
    const val SELECT_GRANTS = "SELECT type_id, subject_kind, subject_id, schema_level, pages_level FROM type_grants"
    const val SELECT_MEMBERS = "SELECT user_id, role FROM access_members"
    const val SELECT_GROUP_ROLES = "SELECT group_id, role FROM access_group_members"
    const val SELECT_BLOCKS = "SELECT user_id FROM access_blocks"
    const val SELECT_AGENT_ADDERS = "SELECT subject_kind, subject_id FROM access_agent_adders"
    const val SELECT_AGENT_GRANTS = "SELECT agent_id, level FROM access_agent_grants"
    const val UPSERT_AGENT_GRANT = "INSERT OR REPLACE INTO access_agent_grants(agent_id, level, set_by, set_at) VALUES (?, ?, ?, ?)"
    const val DELETE_AGENT_GRANT = "DELETE FROM access_agent_grants WHERE agent_id = ?"
    const val DELETE_AGENT_ENTRIES = "DELETE FROM access_entries WHERE subject_kind = 'agent' AND subject_id = ?"
    const val DELETE_AGENT_TYPE_GRANTS = "DELETE FROM type_grants WHERE subject_kind = 'agent' AND subject_id = ?"
    const val SELECT_BLOCK_DETAILS = "SELECT user_id, blocked_by, blocked_at, note FROM access_blocks ORDER BY blocked_at"
    const val SELECT_SETTINGS = "SELECT key, value FROM workspace_settings"
    const val SELECT_ACCESS_VERSION = "SELECT COALESCE(MAX(id), 0) FROM access_log"

    const val UPSERT_ENTRY =
        "INSERT OR REPLACE INTO access_entries(page_id, subject_kind, subject_id, level, set_by, set_at, property_access, may_add_agents) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
    const val DELETE_ENTRY = "DELETE FROM access_entries WHERE page_id = ? AND subject_kind = ? AND subject_id = ?"

    /** A purged page's entries go with it (A13 "Trash"). */
    const val DELETE_PAGE_ENTRIES = "DELETE FROM access_entries WHERE page_id = ?"
    const val UPSERT_GRANT =
        "INSERT OR REPLACE INTO type_grants(type_id, subject_kind, subject_id, schema_level, pages_level) VALUES (?, ?, ?, ?, ?)"
    const val DELETE_GRANT = "DELETE FROM type_grants WHERE type_id = ? AND subject_kind = ? AND subject_id = ?"
    const val UPSERT_MEMBER = "INSERT OR REPLACE INTO access_members(user_id, role, added_by, added_at) VALUES (?, ?, ?, ?)"
    const val DELETE_MEMBER = "DELETE FROM access_members WHERE user_id = ?"
    const val DELETE_USER_ENTRIES = "DELETE FROM access_entries WHERE subject_kind = 'user' AND subject_id = ?"
    const val DELETE_USER_GRANTS = "DELETE FROM type_grants WHERE subject_kind = 'user' AND subject_id = ?"
    const val UPSERT_GROUP_ROLE = "INSERT OR REPLACE INTO access_group_members(group_id, role, added_by, added_at) VALUES (?, ?, ?, ?)"
    const val DELETE_GROUP_ROLE = "DELETE FROM access_group_members WHERE group_id = ?"
    const val DELETE_GROUP_ENTRIES = "DELETE FROM access_entries WHERE subject_kind = 'group' AND subject_id = ?"
    const val DELETE_GROUP_GRANTS = "DELETE FROM type_grants WHERE subject_kind = 'group' AND subject_id = ?"
    const val UPSERT_BLOCK = "INSERT OR REPLACE INTO access_blocks(user_id, blocked_by, blocked_at, note) VALUES (?, ?, ?, ?)"
    const val DELETE_BLOCK = "DELETE FROM access_blocks WHERE user_id = ?"
    const val UPSERT_AGENT_ADDER = "INSERT OR REPLACE INTO access_agent_adders(subject_kind, subject_id, set_by, set_at) VALUES (?, ?, ?, ?)"
    const val DELETE_AGENT_ADDER = "DELETE FROM access_agent_adders WHERE subject_kind = ? AND subject_id = ?"
    const val INSERT_LOG = "INSERT INTO access_log(after_sequence, actor, at, command_json) VALUES (?, ?, ?, ?)"

    const val SELECT_BULK_MARK = "SELECT type_id, page_id, row_count FROM bulk_marks WHERE mark = ?"
    const val INSERT_BULK_MARK =
        "INSERT OR REPLACE INTO bulk_marks(mark, type_id, property_id, page_id, row_count) VALUES (?, ?, ?, ?, ?)"

    /** Settings keys of `workspace_settings`. */
    const val EDITORS_MAY_SHARE = "editorsMayShare"
    const val EDITORS_MAY_EDIT_SCHEMA = "editorsMayEditSchema"

    /** "Agents allowed" (move-across-workspaces.md decision 4); absent = on. */
    const val AGENTS_ALLOWED = "agentsAllowed"
    const val UPSERT_SETTING = "INSERT OR REPLACE INTO workspace_settings(key, value) VALUES (?, ?)"

    fun settingsOf(values: Map<String, String>): WorkspaceSettings = WorkspaceSettings(
        editorsMayShare = values[EDITORS_MAY_SHARE]?.toBooleanStrictOrNull() ?: true,
        editorsMayEditSchema = values[EDITORS_MAY_EDIT_SCHEMA]?.toBooleanStrictOrNull() ?: true,
        agentsAllowed = values[AGENTS_ALLOWED]?.toBooleanStrictOrNull() ?: true,
    )
}

/** How a [Subject] is stored: a kind and an id (`""` for `WorkspaceMembers`). */
internal object SubjectColumns {
    fun kind(subject: Subject): String = when (subject) {
        is Subject.User -> "user"
        is Subject.Link -> "link"
        is Subject.OrgMembers -> "org"
        Subject.WorkspaceMembers -> "members"
        is Subject.Group -> "group"
        is Subject.Agent -> "agent"
        Subject.Agents -> "agents"
    }

    fun id(subject: Subject): String = when (subject) {
        is Subject.User -> subject.userId.value
        is Subject.Link -> subject.linkId.value
        is Subject.OrgMembers -> subject.orgId.value
        Subject.WorkspaceMembers -> ""
        is Subject.Group -> subject.groupId.value
        is Subject.Agent -> subject.agentId.value
        Subject.Agents -> ""
    }

    fun subject(kind: String, id: String): Subject = when (kind) {
        "user" -> Subject.User(UserId(id))
        "link" -> Subject.Link(LinkId(id))
        "org" -> Subject.OrgMembers(OrgId(id))
        "members" -> Subject.WorkspaceMembers
        "group" -> Subject.Group(GroupId(id))
        "agent" -> Subject.Agent(AgentId(id))
        "agents" -> Subject.Agents
        else -> throw IllegalStateException("unknown subject kind $kind")
    }
}

internal fun AccessLevel.storageName(): String = name.lowercase()

internal fun accessLevelOf(name: String): AccessLevel = AccessLevel.entries.first { it.name.lowercase() == name }

internal fun SchemaLevel.storageName(): String = name.lowercase()

internal fun schemaLevelOf(name: String): SchemaLevel = SchemaLevel.entries.first { it.name.lowercase() == name }

internal fun WorkspaceRole.storageName(): String = name.lowercase()

internal fun workspaceRoleOf(name: String): WorkspaceRole = WorkspaceRole.entries.first { it.name.lowercase() == name }

/** What an access command did, for the log line (ids and levels only, never titles). */
internal fun AccessCommand.describe(): String = when (this) {
    is AccessCommand.SetEntry -> "setEntry ${SubjectColumns.kind(subject)} ${level?.storageName() ?: "inherit"}"
    is AccessCommand.SetTypeGrant -> "setTypeGrant ${SubjectColumns.kind(subject)} ${schema.storageName()}/${pages.storageName()}"
    is AccessCommand.SetMember -> "setMember ${role.storageName()}"
    is AccessCommand.RemoveMember -> "removeMember"
    is AccessCommand.RemoveUserAccess -> "removeUserAccess"
    is AccessCommand.SetGroupRole -> "setGroupRole ${role?.storageName() ?: "none"}"
    is AccessCommand.RemoveGroupAccess -> "removeGroupAccess"
    is AccessCommand.Block -> "block"
    is AccessCommand.Unblock -> "unblock"
    is AccessCommand.SetMayAddAgents -> "setMayAddAgents ${SubjectColumns.kind(subject)} $allowed"
    is AccessCommand.SetAgentGrant -> "setAgentGrant ${level?.storageName() ?: "none"}"
    is AccessCommand.RemoveAgentAccess -> "removeAgentAccess"
}
