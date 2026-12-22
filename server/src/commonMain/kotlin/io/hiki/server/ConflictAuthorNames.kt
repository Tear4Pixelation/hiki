package io.hiki.server

/**
 * The names conflict copies are labelled with (`⚠ Conflict copy from Anna: …`, docs/rtc.md §2.5, operations.md §6.5):
 * the display name of the principal who wrote the copied text (the writer maps the text's device to the principal
 * that pushed with it). The writer asks only when it makes a copy, so a lookup per conflict, never per push.
 * [sessionId] is that device's last pushing session when the writer still knows it (a link guest's typed name lives
 * in their session, G-SH4); null after a restart, so a guest is then "Visitor".
 *
 * Null: no name is known, the copy keeps the unnamed form `⚠ Conflict copy: …`. That is local mode's answer (no
 * accounts, so no names) and the system principal's.
 */
fun interface ConflictAuthorNames {
    suspend fun nameOf(principalKey: String, sessionId: String?): String?

    companion object {
        /** No names: every copy is unnamed (local mode, tests that don't care). */
        val NONE: ConflictAuthorNames = ConflictAuthorNames { _, _ -> null }
    }
}

/**
 * Hosted mode's [ConflictAuthorNames], from `accounts.db`: a user's display name, an agent's name, a link guest's
 * "Visitor" or "Lukas (visitor)" (the name they typed in their session, G-SH4), the same names presence shows.
 */
internal fun hostedConflictAuthorNames(accounts: io.hiki.server.accounts.Accounts): ConflictAuthorNames =
    ConflictAuthorNames { principalKey, sessionId ->
        when {
            principalKey.startsWith(LocalPrincipals.LINK_PREFIX) -> {
                val typed = sessionId?.let { accounts.links.sessionDisplayName(it) }
                io.hiki.core.sync.linkGuestName(typed)
            }
            principalKey.startsWith(AGENT_PREFIX) ->
                accounts.agents.current().agent(io.hiki.core.access.AgentId(principalKey.removePrefix(AGENT_PREFIX)))?.name
            else -> io.hiki.server.workspaces.Workspaces.userIdOf(principalKey)?.let { userId -> accounts.user(userId)?.shownName }
        }
    }
