package io.hiki.app.sharing

import io.hiki.core.access.AccessLevel
import io.hiki.core.access.LinkId
import io.hiki.core.access.OrgId
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.GroupId
import io.hiki.core.accounts.EntrySourceRef
import io.hiki.core.accounts.LinkAudiences
import io.hiki.core.accounts.LinkSummary
import io.hiki.core.accounts.SubjectKinds
import io.hiki.core.accounts.SubjectRef

/*
 * The words of the sharing screens (hiki/docs/ui-share.md "Common rules"): levels as the share dialog says them, the
 * audiences short and long, the "via <page>" support lines, refusal reasons. Pure functions, so the dialog, its tests
 * and the stub agree on every string.
 */

/** The levels on the wire (`none`, `view`, `comment`, `edit`, `full`), in order. */
object WireLevels {
    const val NONE: String = "none"
    const val VIEW: String = "view"
    const val COMMENT: String = "comment"
    const val EDIT: String = "edit"
    const val FULL: String = "full"
}

/** The wire form of this level: `AccessLevel.Edit.wire()` = `"edit"`. */
fun AccessLevel.wire(): String = name.lowercase()

/** The level of a wire string; unknown strings read as [AccessLevel.None]. Example: `levelOfWire("view")` = View. */
fun levelOfWire(level: String?): AccessLevel = AccessLevel.entries.firstOrNull { it.wire() == level } ?: AccessLevel.None

/**
 * A level as the share dialog says it (ui-share.md "Common rules"): **Full access**, **Can edit**, **Can view**,
 * **Can comment**, **No access**. Example: `levelLabel("edit")` = "Can edit".
 */
fun levelLabel(level: String?): String = levelLabel(levelOfWire(level))

/** [levelLabel] of a core level. */
fun levelLabel(level: AccessLevel): String = when (level) {
    AccessLevel.Full -> "Full access"
    AccessLevel.Edit -> "Can edit"
    AccessLevel.Comment -> "Can comment"
    AccessLevel.View -> "Can view"
    AccessLevel.None -> "No access"
}

/** A level in running text, lower case after the first word: "Full access → no access" ("no access", "can view"). */
fun levelPhrase(level: String?): String = levelLabel(level).lowercase()

/** The members cap as the members row says it: null reads **By role** (A13 proposed (24)). */
fun capLabel(cap: String?): String = if (cap == null) "By role" else levelLabel(cap)

/** The menu description of each level of a person's menu (§1.4). */
fun levelDescription(level: AccessLevel): String = when (level) {
    AccessLevel.Full -> "Edit and share"
    AccessLevel.Edit -> "Edit, but not share"
    AccessLevel.View -> "Read only"
    AccessLevel.Comment -> "Read and comment"
    AccessLevel.None -> ""
}

/** The menu description of each members cap item (§1.4 "The members cap menu"). */
fun capDescription(cap: AccessLevel?, editorsMayShare: Boolean): String = when (cap) {
    null -> if (editorsMayShare) "Admins and editors: full · viewers: view" else "Admins: full · editors: edit · viewers: view"
    AccessLevel.Edit -> "Editors can't share here"
    AccessLevel.View -> "Editors can only read here"
    AccessLevel.Comment -> "Later"
    AccessLevel.None -> "Only the people and links listed"
    AccessLevel.Full -> ""
}

/** The audience's short name for link rows and the editor title (§1.7): "Anyone", "Members of Ontic". */
fun audienceShort(audience: String, organizationName: String?): String = when (audience) {
    LinkAudiences.ANYONE -> "Anyone"
    LinkAudiences.SIGNED_IN -> "Signed-in users"
    LinkAudiences.ORG_MEMBERS -> "Members of ${organizationName ?: "the organization"}"
    LinkAudiences.ADMINS -> if (organizationName != null) "Admins of $organizationName" else "Admins"
    else -> audience
}

/** The long form for menus and why dialogs: "Anyone with the link". */
fun audienceLong(audience: String, organizationName: String?): String = "${audienceShort(audience, organizationName)} with the link"

/** The audience's description line in the editor's radio list (§1.7 step 2). */
fun audienceDescription(audience: String, organizationName: String?, serverName: String): String = when (audience) {
    LinkAudiences.ANYONE -> "No account needed"
    LinkAudiences.SIGNED_IN -> "Anyone with an account on $serverName"
    LinkAudiences.ORG_MEMBERS -> "Members of the organization ${organizationName ?: ""}".trimEnd()
    LinkAudiences.ADMINS -> if (organizationName != null) "Owners and admins of $organizationName" else "The workspace's admins"
    else -> ""
}

/** Why an audience is disabled, from [io.hiki.core.accounts.LinkRules.reasons] (§1.7: the reason is the support line). */
fun audienceRefusal(reason: String?): String = when (reason) {
    "publicLinksOff", "publicLinksOffServer" -> "Public links are off for this server"
    "publicLinksOffOrganization" -> "Public links are off for this organization"
    "personalWorkspace" -> "Only in shared workspaces"
    "guestsNever" -> "Guests can't create links for anyone"
    null -> "Not allowed here"
    else -> "Not allowed here"
}

/**
 * Where a row's level comes from, as its support line ends: "via Projects", "via a parent page" (hidden source),
 * "changed here", or null for an entry on this page. [titleOf] names a page id.
 */
fun sourcePhrase(source: EntrySourceRef?, changedHere: Boolean, titleOf: (String) -> String?): String? = when {
    changedHere -> "changed here"
    source == null || !source.inherited -> null
    else -> "via ${source.pageId?.let(titleOf) ?: "a parent page"}"
}

/** "via Projects" for an inherited source, "via a parent page" when hidden. */
fun viaPhrase(source: EntrySourceRef?, titleOf: (String) -> String?): String = "via ${source?.pageId?.let(titleOf) ?: "a parent page"}"

/** The support line of a link row (§1.7): "Password · Until 1 December", "via Projects", "Created by Jan". */
fun linkSupport(link: LinkSummary, titleOf: (String) -> String?, formatDate: (Long) -> String, propertyRestriction: String? = null): String {
    if (link.excludedHere) return "Excluded from this page"
    val parts = mutableListOf<String>()
    if (link.target.kind == io.hiki.core.accounts.LinkTargetKinds.TYPE_PAGES) parts += "Opens as a table"
    if (link.inherited) parts += viaPhrase(EntrySourceRef(true, link.setOn), titleOf)
    if (link.hasPassword) parts += "Password"
    link.expiresAt?.let { parts += "Until ${formatDate(it)}" }
    if (parts.isEmpty()) parts += "Created by ${link.createdByName ?: "someone"}"
    // §1.10: what the link leaves out of properties comes first ("Properties read-only · Password").
    if (propertyRestriction != null) parts.add(0, propertyRestriction)
    return parts.joinToString(" · ")
}

/** The level a link row shows: No access when excluded, its level here on a subpage, else its own. */
fun linkLevelHere(link: LinkSummary): String = when {
    link.excludedHere -> WireLevels.NONE
    link.levelHere != null -> link.levelHere!!
    else -> link.level
}

/** How a refused share call reads in a snackbar or banner. */
fun refusalText(reason: String?): String = when (reason) {
    "needsFullAccess" -> "Only people with full access change who has access"
    "needsWorkspaceAdmin" -> "Only workspace admins can share a type"
    "linkCannotHaveFull" -> "Links can give view or edit access"
    "descriptionPage" -> "Share the type instead"
    "tooManyEntries" -> "This page is shared with too many people and links"
    "tooManyLinks" -> "A page can have at most 10 links"
    "guestsNotAllowed" -> "Guests are off for this workspace"
    "audienceNotAllowed" -> "This audience isn't allowed here"
    "passwordTooShort" -> "Use at least 8 characters"
    "passwordTooLong" -> "That password is too long"
    "expiryInPast" -> "Pick a date in the future"
    "expiryTooLate" -> "That's later than links may last on this server"
    "publicLinksOffServer" -> "Public links are off for this server"
    "publicLinksOffOrganization" -> "Public links are off for this organization"
    "guestsNever" -> "Guests can't create links for anyone"
    "personalWorkspace" -> "Only in shared workspaces"
    "linkRevoked" -> "This link was revoked"
    "noAddress" -> "This link's address can't be shown. Reset the link to get a new one"
    "invalidSubject" -> "That person or group can't be added here"
    "adminsNotRestricted" -> "Admins can't be restricted"
    // M9.6 agents (ui-agents.md §3, §4).
    "agentsNeverFull" -> "Agents can never have full access"
    "mayNotAddAgents" -> "You can't add agents here"
    "agentsOff" -> "Agents are off on this page"
    "notYourAgent" -> "Only its owner adds it to pages"
    "nameRequired" -> "Give it a name"
    "nameTooLong" -> "Use at most 60 characters"
    "tooManyKeys" -> "An agent can have at most 10 keys"
    // M9.4's refusals (core `CommandRefusalReason`, `AgentWire.kt`).
    "agentAtMostEdit" -> "Agents can view or edit, never more"
    "agentGrantNeedsOwner" -> "Only its owner adds it or gives it more"
    "agentsOffHere" -> "Agents are off on this page"
    "agentAboveOwner" -> "An agent never gets more than its owner can do here"
    "agentGrantNeedsRole" -> "Its owner needs a role here to give it the whole workspace"
    "agentTypeGrant" -> "Agents get pages, never types"
    "tooManyAgents" -> "You can have at most 20 agents"
    "invalidName" -> "Use 1 to 60 characters"
    "invalidExpiry" -> "Pick Never, 30 days or 90 days"
    io.hiki.app.groups.NOT_AVAILABLE_YET -> "That isn't available on this server yet"
    else -> "That change wasn't possible"
}

/** The text of a share call that didn't succeed, or null for [ShareCall.Ok]. */
fun ShareCall<*>.failureText(): String? = when (this) {
    is ShareCall.Ok -> null
    // A refusal without a reason (`invalidName`) is worded by its error.
    is ShareCall.Refused -> refusalText(reason ?: error)
    ShareCall.NotFound -> "This page isn't available any more"
    ShareCall.Offline -> "You're offline. Sharing needs a connection."
    ShareCall.SignedOut -> "You were signed out"
    is ShareCall.RateLimited -> "Too many changes. Try again in $retryAfterSeconds seconds."
}

/** The core subject of a wire [SubjectRef]; null for a malformed one. */
fun SubjectRef.toSubject(): Subject? = when (kind) {
    SubjectKinds.USER -> id?.let { Subject.User(UserId(it)) }
    SubjectKinds.LINK -> id?.let { Subject.Link(LinkId(it)) }
    SubjectKinds.ORG_MEMBERS -> id?.let { Subject.OrgMembers(OrgId(it)) }
    SubjectKinds.WORKSPACE_MEMBERS -> Subject.WorkspaceMembers
    SubjectKinds.GROUP -> id?.let { Subject.Group(GroupId(it)) }
    SubjectKinds.AGENT -> id?.let { Subject.Agent(io.hiki.core.access.AgentId(it)) }
    SubjectKinds.AGENTS -> Subject.Agents
    else -> null
}

/** The wire form of a core subject. */
fun Subject.toRef(): SubjectRef = when (this) {
    is Subject.User -> SubjectRef(SubjectKinds.USER, userId.value)
    is Subject.Link -> SubjectRef(SubjectKinds.LINK, linkId.value)
    is Subject.OrgMembers -> SubjectRef(SubjectKinds.ORG_MEMBERS, orgId.value)
    Subject.WorkspaceMembers -> SubjectRef(SubjectKinds.WORKSPACE_MEMBERS)
    is Subject.Group -> SubjectRef(SubjectKinds.GROUP, groupId.value)
    is Subject.Agent -> SubjectRef(SubjectKinds.AGENT, agentId.value)
    Subject.Agents -> SubjectRef(SubjectKinds.AGENTS)
}

/** First name for titles ("Why Ben can edit"): the text before the first space. */
fun firstName(name: String): String = name.substringBefore(' ')

/** The why dialog's title (§1.5): "Why you have full access", "Why Ben can edit", "Why Anna has no access". */
fun whyTitle(name: String?, level: String): String {
    val who = name?.let(::firstName)
    return when (levelOfWire(level)) {
        AccessLevel.Full -> if (who == null) "Why you have full access" else "Why $who has full access"
        AccessLevel.None -> if (who == null) "Why you have no access" else "Why $who has no access"
        else -> "Why ${who ?: "you"} ${levelPhrase(level)}"
    }
}

/** "Budget and its 2 subpages", "Budget and its subpage", or "Budget" (§1.6). */
fun pageWithSubpages(title: String, subtreePages: Int): String = when (val subpages = subtreePages - 1) {
    in Int.MIN_VALUE..0 -> title
    1 -> "$title and its subpage"
    else -> "$title and its $subpages subpages"
}

/** "3 pages", "1 page". */
fun pagesCount(count: Int): String = if (count == 1) "1 page" else "$count pages"

/** "1 type", "2 types" (Add to workspace's snackbar: "Added Budget line and 1 type to Personal"). */
fun typesCount(count: Int): String = if (count == 1) "1 type" else "$count types"

private val MonthNames = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")

/** "1 December" for an epoch-millisecond time (UTC day; the dialog's dates are days). */
fun dayMonth(epochMillis: Long): String {
    val days = epochMillis.floorDiv(86_400_000L)
    // Civil-from-days (Howard Hinnant), UTC.
    val shifted = days + 719_468
    val era = shifted.floorDiv(146_097L)
    val dayOfEra = shifted - era * 146_097
    val yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
    val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
    val monthPart = (5 * dayOfYear + 2) / 153
    val day = dayOfYear - (153 * monthPart + 2) / 5 + 1
    val month = if (monthPart < 10) monthPart + 3 else monthPart - 9
    return "$day ${MonthNames[(month - 1).toInt()]}"
}

/** True for a page of a personal workspace (M9.2), as the server says ([io.hiki.core.accounts.ShareDialogResponse.workspaceKind]). */
fun isPersonalWorkspace(response: io.hiki.core.accounts.ShareDialogResponse): Boolean =
    response.workspaceKind == io.hiki.core.accounts.WorkspaceKinds.PERSONAL

/** The page line of a personal page (ui-agents.md §3): it replaces the workspace path. */
const val PERSONAL_PAGE_LINE: String = "Personal · only the people you share with"
