package io.hiki.server.checks

import io.hiki.core.access.AgentId
import io.hiki.core.access.UserId
import io.hiki.core.checks.CheckActions
import io.hiki.core.checks.CheckFacts
import io.hiki.core.checks.CheckNames
import io.hiki.core.notifications.NotificationKind
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.AdminResult
import io.hiki.server.accounts.AgentChange
import io.hiki.server.accounts.UserStatus
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * The account checks of S3 (docs/scheduler.md §4.2): **C4 guests about to be removed** (remove-after within the
 * threshold; told to whoever invited them, Extend 30 days or Let it happen) and **C5 agent keys expiring** (told to the
 * agent's owner; Revoke or Keep). Both are the server organization's: its Owners and Admins see them on Checks.
 */
internal object AccountChecks {
    fun install(accounts: Accounts, checks: ScheduledChecks) {
        checks.addCheck(CheckNames.GUESTS_REMOVAL, "Guests about to be removed", "person_remove") { now -> guestCandidates(accounts, now) }
        checks.addActions(CheckNames.GUESTS_REMOVAL) { finding, action, actor ->
            when (action) {
                CheckActions.EXTEND -> {
                    val current = finding.facts.expiresAt ?: return@addActions false
                    val base = maxOf(current, accounts.clock.now().toEpochMilliseconds())
                    accounts.guests.setRemoveAfter(UserId(finding.subjectId), Instant.fromEpochMilliseconds(base) + 30.days, actor) is AdminResult.Done
                }
                else -> false
            }
        }
        checks.addCheck(CheckNames.AGENT_KEYS, "Agent keys expiring", "key") { now -> agentKeyCandidates(accounts, now) }
        checks.addActions(CheckNames.AGENT_KEYS) { finding, action, actor ->
            when (action) {
                CheckActions.REVOKE -> {
                    val owner = finding.facts.creatorId?.let(::UserId) ?: return@addActions false
                    val agentId = finding.subjectId.substringBefore('/')
                    val keyId = finding.subjectId.substringAfter('/')
                    accounts.agents.revokeKey(owner, AgentId(agentId), keyId, actor) is AgentChange.Done
                }
                else -> false
            }
        }
    }

    private suspend fun serverOrgId(accounts: Accounts): String? = accounts.organizations.current().serverOrganizationId?.value

    private suspend fun guestCandidates(accounts: Accounts, now: Long): List<CheckCandidate> {
        val orgId = serverOrgId(accounts)
        val rule = accounts.checks.settingsOf(orgId).guestsRemoval
        if (!rule.on) return emptyList()
        val until = now + rule.days.days.inWholeMilliseconds
        val rows = accounts.database.transaction {
            query(
                """SELECT id, display_name, remove_after, invited_by FROM users WHERE account_type = 'guest' AND status = ?
                  AND remove_after IS NOT NULL AND remove_after > ? AND remove_after <= ?""",
                UserStatus.Active.name, now, until,
            ) { row -> listOf(row.text(0), row.text(1), row.long(2).toString(), row.textOrNull(3)) }
        }
        return rows.map { (id, name, removeAfter, invitedBy) ->
            CheckCandidate(
                subjectId = id!!, orgId = orgId, workspaceId = null, pageId = null, kind = NotificationKind.GuestCheck,
                facts = CheckFacts(CheckNames.GUESTS_REMOVAL, id, expiresAt = removeAfter!!.toLong(), subjectName = name, thresholdDays = rule.days, creatorId = invitedBy),
                creator = invitedBy?.let(::UserId),
            )
        }
    }

    private suspend fun agentKeyCandidates(accounts: Accounts, now: Long): List<CheckCandidate> {
        val orgId = serverOrgId(accounts)
        val rule = accounts.checks.settingsOf(orgId).agentKeys
        if (!rule.on) return emptyList()
        val until = now + rule.days.days.inWholeMilliseconds
        val rows = accounts.database.transaction {
            query(
                """SELECT k.id, k.agent_id, a.name, a.owner_user_id, k.expires_at, k.last_used_at FROM agent_keys k JOIN agents a ON a.id = k.agent_id
                  WHERE k.revoked_at IS NULL AND a.deleted_at IS NULL AND k.expires_at IS NOT NULL AND k.expires_at > ? AND k.expires_at <= ?""",
                now, until,
            ) { row -> AgentKeyRow(row.text(0), row.text(1), row.text(2), row.text(3), row.long(4), if (row.isNull(5)) null else row.long(5)) }
        }
        return rows.map { key ->
            val subject = "${key.agentId}/${key.keyId}"
            CheckCandidate(
                subjectId = subject, orgId = orgId, workspaceId = null, pageId = null, kind = NotificationKind.AgentKeyCheck,
                facts = CheckFacts(CheckNames.AGENT_KEYS, subject, expiresAt = key.expiresAt, lastUsedAt = key.lastUsedAt, subjectName = key.agentName, thresholdDays = rule.days, creatorId = key.ownerId),
                creator = UserId(key.ownerId),
            )
        }
    }

    private class AgentKeyRow(val keyId: String, val agentId: String, val agentName: String, val ownerId: String, val expiresAt: Long, val lastUsedAt: Long?)
}
