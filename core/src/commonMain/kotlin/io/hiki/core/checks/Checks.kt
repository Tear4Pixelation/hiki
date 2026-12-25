package io.hiki.core.checks

import kotlinx.serialization.Serializable

/*
 * Scheduled checks (docs/scheduler.md §4): daily system jobs that find things worth a look (unused public links, links
 * without an expiry, links expiring soon, guests about to be removed, agent keys expiring) and tell the creator in the
 * Inbox and the organization's Owners and Admins on Organization › Checks.
 *
 * | Route | Answers |
 * |---|---|
 * | `POST /api/v1/me/checks/action` [CheckActionRequest] | 204; 404 when the finding isn't the caller's |
 */
object ChecksApi {
    const val ACTION_PATH: String = "/api/v1/me/checks/action"
}

/** The checks' names (`check:<name>` jobs, `check:<name>:<subject>` Inbox keys). */
object CheckNames {
    const val LINKS_UNUSED: String = "links-unused"
    const val LINKS_NO_EXPIRY: String = "links-no-expiry"
    const val LINKS_EXPIRING: String = "links-expiring"
    const val GUESTS_REMOVAL: String = "guests-removal"
    const val AGENT_KEYS: String = "agent-keys"
    const val QUIET_COMMENTS: String = "quiet-comments"

    /** docs/files.md §5: files on no page; its subject is [fileSubject]. */
    const val FILES_UNUSED: String = "files-unused"

    fun fileSubject(workspaceId: String, fileId: String): String = "$workspaceId/$fileId"

    /** The Inbox source key of [check]'s item about [subjectId]. */
    fun sourceKey(check: String, subjectId: String): String = "check:$check:$subjectId"
}

/** One check's switch and threshold in days (§4.2's defaults). */
@Serializable
data class CheckRule(val on: Boolean = true, val days: Int)

/**
 * An organization's check settings (§4.4, Q10: on the Checks page), kept in its settings (`OrgSettingsBody.checks`).
 * Personal workspaces' links are checked with the defaults.
 */
@Serializable
data class CheckSettings(
    /** C1: Anyone links not opened for this many days (never opened: created that long ago). */
    val linksUnused: CheckRule = CheckRule(true, 90),
    /** C1 setting: Signed-in links too. */
    val includeSignedIn: Boolean = false,
    /** C2: Anyone links without an expiry older than this. */
    val linksNoExpiry: CheckRule = CheckRule(true, 182),
    /** C3: links expiring within this many days that were opened in the last 4 weeks. */
    val linksExpiring: CheckRule = CheckRule(true, 7),
    /** C4: guest accounts whose remove-after date is this close. */
    val guestsRemoval: CheckRule = CheckRule(true, 7),
    /** C5: agent keys expiring within this many days. */
    val agentKeys: CheckRule = CheckRule(true, 14),
    /** C6: open threads quiet for this long; a weekly digest to the thread's starter. Off by default (Q14). */
    val quietComments: CheckRule = CheckRule(false, 30),
    /** "Tell: Creator and Admins" (Q13): the Inbox item goes to Owners and Admins too. */
    val tellAdmins: Boolean = false,
) {
    fun rule(check: String): CheckRule? = when (check) {
        CheckNames.LINKS_UNUSED -> linksUnused
        CheckNames.LINKS_NO_EXPIRY -> linksNoExpiry
        CheckNames.LINKS_EXPIRING -> linksExpiring
        CheckNames.GUESTS_REMOVAL -> guestsRemoval
        CheckNames.AGENT_KEYS -> agentKeys
        CheckNames.QUIET_COMMENTS -> quietComments
        else -> null
    }

    fun with(check: String, rule: CheckRule): CheckSettings = when (check) {
        CheckNames.LINKS_UNUSED -> copy(linksUnused = rule)
        CheckNames.LINKS_NO_EXPIRY -> copy(linksNoExpiry = rule)
        CheckNames.LINKS_EXPIRING -> copy(linksExpiring = rule)
        CheckNames.GUESTS_REMOVAL -> copy(guestsRemoval = rule)
        CheckNames.AGENT_KEYS -> copy(agentKeys = rule)
        CheckNames.QUIET_COMMENTS -> copy(quietComments = rule)
        else -> this
    }

    companion object {
        /** The thresholds the page offers per check. */
        val CHOICES: Map<String, List<Int>> = mapOf(
            CheckNames.LINKS_UNUSED to listOf(30, 60, 90, 180),
            CheckNames.LINKS_NO_EXPIRY to listOf(91, 182, 365),
            CheckNames.LINKS_EXPIRING to listOf(3, 7, 14),
            CheckNames.GUESTS_REMOVAL to listOf(3, 7, 14),
            CheckNames.AGENT_KEYS to listOf(7, 14, 30),
            CheckNames.QUIET_COMMENTS to listOf(14, 30, 60),
        )
    }
}

/**
 * What an Inbox item of a check says (docs/scheduler.md §4.3): the [check], its [subjectId] (a link, a guest, an agent
 * key) and the facts the row shows. No content: page titles are resolved at read time like every Inbox item's.
 */
@Serializable
data class CheckFacts(
    val check: String,
    val subjectId: String,
    /** A link's audience (`anyone`, `signedIn`, …). */
    val audience: String? = null,
    val createdAt: Long? = null,
    val lastUsedAt: Long? = null,
    /** Opens in the last 13 weeks, and in the last 4 (§4.1). */
    val opens13Weeks: Int? = null,
    val opens4Weeks: Int? = null,
    val expiresAt: Long? = null,
    /** A guest's or agent's name (not content). */
    val subjectName: String? = null,
    /** The threshold the finding was made with (days). */
    val thresholdDays: Int? = null,
    /** Who the subject is of (a link's creator, a guest's inviter, an agent's owner): they may act on it. */
    val creatorId: String? = null,
)

/** An action on a check's finding from the Inbox (§4.3). */
@Serializable
data class CheckActionRequest(val check: String, val subjectId: String, val action: String)

/** [CheckActionRequest.action]'s values. */
object CheckActions {
    const val REVOKE: String = "revoke"
    const val KEEP: String = "keep"
    const val NEVER_ASK: String = "neverAsk"
    const val SET_EXPIRY: String = "setExpiry"
    const val EXTEND: String = "extend"
    const val LET_EXPIRE: String = "letExpire"

    /** [CheckNames.FILES_UNUSED] only: deletes the file, on the terms of the delete route. */
    const val DELETE: String = "delete"
}
