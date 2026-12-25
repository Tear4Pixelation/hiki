package io.hiki.app.inbox

import io.hiki.core.notifications.NotificationKind

/*
 * What the Inbox list shows (hiki/docs/ui-inbox.md "List"), computed from the filtered items ([InboxSearch]): groups by
 * page (most recent first), inside a page one row per thread, the row's first line, its relative time and the empty
 * state. Pure, so it is tested without Compose.
 */

/** A finding about a file on no page (docs/files.md §5): it belongs to no page, so to the group "Files". */
internal val InboxItem.isFileCheck: Boolean get() = check?.check == io.hiki.core.checks.CheckNames.FILES_UNUSED

/** What a group heading is. */
enum class InboxGroupKind { Page, Files, Account, Invitations }

/** One group of the list: a page (heading opens it), or the "Files" / "Account" / "Invitations" groups without a page. */
data class InboxGroup(
    val key: String,
    val kind: InboxGroupKind,
    val workspaceId: String?,
    val workspaceName: String?,
    val pageId: String?,
    val pageTitle: String?,
    val pageIcon: String?,
    val rows: List<InboxRow>,
)

/**
 * One row: the items of one thread on a page (newest first), or a single item. The [lead] decides the row's sentence
 * (a mention outranks a reply, a reply a followed-page comment; ties go to the newest).
 */
data class InboxRow(val items: List<InboxItem>) {
    init {
        require(items.isNotEmpty())
    }

    /** Stable while the row exists: the thread, or the single item. */
    val key: String = items.first().let { first ->
        val threadId = first.target?.threadId
        if (threadId != null && first.kind in ThreadKinds) "thread:${first.workspaceId}:${first.pageId}:$threadId" else "item:${first.id}"
    }
    val ids: List<String> get() = items.map { it.id }
    val newest: InboxItem get() = items.first()
    val lead: InboxItem get() = items.maxWith(compareBy<InboxItem> { kindRank(it.kind) }.thenBy { it.at })
    val at: Long get() = items.maxOf { it.at }
    val unread: Boolean get() = items.any { it.unread }

    /** An unread mention in the row: its dot and time use `error`. */
    val unreadMention: Boolean get() = items.any { it.unread && it.kind.isMention }
    val archived: Boolean get() = newest.archived

    /** The row's people, newest first, without repeats (the avatar stack shows the first two). */
    val actors: List<InboxActor> get() = items.mapNotNull { it.actor }.distinctBy { it.id }
    val threadId: String? get() = items.first().target?.threadId
}

/** The kinds that belong to a comment thread (one row per thread). */
internal val ThreadKinds = setOf(
    NotificationKind.MentionInComment,
    NotificationKind.CommentReply,
    NotificationKind.CommentOnFollowedPage,
    NotificationKind.ThreadResolved,
)

/** The mockup's KIND_RANK: a mention leads its thread's row, then a reply, then a followed-page comment. */
internal fun kindRank(kind: NotificationKind): Int = when (kind) {
    NotificationKind.MentionInComment, NotificationKind.MentionInPage -> 3
    NotificationKind.CommentReply -> 2
    NotificationKind.CommentOnFollowedPage -> 1
    else -> 0
}

object InboxList {
    /** Groups [items] (newest first) by page, then by thread; group order follows each group's newest item. */
    fun group(items: List<InboxItem>): List<InboxGroup> {
        val groups = LinkedHashMap<String, MutableList<MutableList<InboxItem>>>()
        val firstOfGroup = HashMap<String, InboxItem>()
        val threadRows = HashMap<String, MutableList<InboxItem>>()
        for (item in items.sortedByDescending { it.at }) {
            val groupKey = groupKeyOf(item)
            val rows = groups.getOrPut(groupKey) {
                firstOfGroup[groupKey] = item
                mutableListOf()
            }
            val threadId = item.target?.threadId
            if (threadId != null && item.kind in ThreadKinds) {
                val threadKey = "$groupKey|$threadId"
                val existing = threadRows[threadKey]
                if (existing != null) {
                    existing += item
                    continue
                }
                val created = mutableListOf(item)
                threadRows[threadKey] = created
                rows += created
            } else {
                rows += mutableListOf(item)
            }
        }
        return groups.map { (groupKey, rows) ->
            val first = firstOfGroup.getValue(groupKey)
            val kind = when {
                first.pageId != null -> InboxGroupKind.Page
                first.isFileCheck -> InboxGroupKind.Files
                first.kind == NotificationKind.Invited -> InboxGroupKind.Invitations
                else -> InboxGroupKind.Account
            }
            InboxGroup(
                key = groupKey,
                kind = kind,
                workspaceId = first.workspaceId,
                workspaceName = first.workspaceName,
                pageId = first.pageId,
                pageTitle = if (kind == InboxGroupKind.Page) first.pageTitle?.ifBlank { null } ?: "Untitled" else null,
                pageIcon = first.pageIcon,
                rows = rows.map(::InboxRow),
            )
        }
    }

    private fun groupKeyOf(item: InboxItem): String = when {
        item.pageId != null -> "page:${item.workspaceId}:${item.pageId}"
        item.isFileCheck -> "files:${item.workspaceId}"
        item.kind == NotificationKind.Invited -> "invitations"
        else -> "account"
    }

    /** The rows of [groups] in list order (keyboard ↑/↓). */
    fun rows(groups: List<InboxGroup>): List<InboxRow> = groups.flatMap { it.rows }
}

/** One part of a row's first line: [strong] parts (names) are bold. */
data class InboxTextPart(
    val text: String,
    val strong: Boolean = false,
    /** A reminder's "2 hours late" (`error` colour, docs/scheduler.md §3.2). */
    val late: Boolean = false,
)

object InboxText {
    /**
     * The row's first line (the mockup's `whatHTML`): "**Anna Novak** mentioned you in a comment", "**Ben** and
     * **Mira** replied in a thread you’re in", "**New sign-in** · Firefox on Linux". Agents add "(Anna’s agent)".
     */
    fun what(row: InboxRow): List<InboxTextPart> {
        val lead = row.lead
        val actors = row.actors
        val names: List<InboxTextPart> = when (actors.size) {
            0 -> listOf(InboxTextPart("Someone", strong = true))
            1 -> listOf(InboxTextPart(actors[0].name, strong = true))
            2 -> listOf(InboxTextPart(actors[0].name, strong = true), InboxTextPart(" and "), InboxTextPart(actors[1].name, strong = true))
            else -> listOf(InboxTextPart(actors[0].name, strong = true), InboxTextPart(" and ${actors.size - 1} others"))
        }
        val agentNote = lead.actor?.takeIf { it.isAgent && it.ownerName != null }?.let { InboxTextPart(" (${it.ownerName}’s agent)") }
        val leadName = listOf(InboxTextPart(lead.actor?.name ?: "Someone", strong = true))
        fun sentence(vararg parts: InboxTextPart) = names + listOfNotNull(agentNote) + parts
        return when (lead.kind) {
            NotificationKind.MentionInComment -> if (row.items.size == 1) {
                sentence(InboxTextPart(" mentioned you in ${levelWord(lead)}"))
            } else {
                val others = row.items.size - 1
                leadName + listOfNotNull(agentNote) + InboxTextPart(" mentioned you · $others ${if (others == 1) "reply" else "replies"}")
            }
            NotificationKind.CommentReply -> sentence(InboxTextPart(" replied in a thread you’re in"))
            NotificationKind.CommentOnFollowedPage -> sentence(InboxTextPart(if (row.items.size > 1) " commented" else " commented on a page you follow"))
            NotificationKind.ThreadResolved -> sentence(InboxTextPart(" resolved a thread"))
            NotificationKind.MentionInPage -> sentence(InboxTextPart(" mentioned you on the page"))
            NotificationKind.PageShared -> sentence(InboxTextPart(" shared this page with you" + (lead.excerpt?.let { " · $it" } ?: "")))
            NotificationKind.Invited -> sentence(InboxTextPart(" invited you to "), InboxTextPart(lead.workspaceName ?: "a workspace", strong = true))
            NotificationKind.NewSignIn -> listOf(InboxTextPart("New sign-in", strong = true)) + listOfNotNull(lead.excerpt?.let { InboxTextPart(" · $it") })
            NotificationKind.ResetLinkCreated -> listOf(InboxTextPart("Password reset link created", strong = true))
            NotificationKind.Reminder -> reminderWhat(lead)
            NotificationKind.FileCheck, NotificationKind.LinkCheck, NotificationKind.GuestCheck, NotificationKind.AgentKeyCheck, NotificationKind.CommentDigest -> checkWhat(lead)
        }
    }

    /** "**Reminder** · Fri 5 Dec, 09:00 · 2 hours late" (docs/scheduler.md §2.5, §3.2). */
    private fun reminderWhat(item: InboxItem): List<InboxTextPart> {
        val facts = item.reminder
        val times = io.hiki.app.reminders.ReminderTimes()
        val now = kotlin.time.Clock.System.now().toEpochMilliseconds()
        val link = facts?.url?.let(io.hiki.core.reminders.DateLink::parseUrl)
        val whenText = when {
            link != null -> times.label(times.wallOf(link), now)
            facts != null -> times.label(times.wallAt(facts.dueAt), now)
            else -> null
        }
        return listOfNotNull(
            InboxTextPart("Reminder", strong = true),
            whenText?.let { InboxTextPart(" · $it") },
            facts?.takeIf { it.isLate }?.let { InboxTextPart(" · " + lateText(it.lateMillis), late = true) },
        )
    }

    /**
     * A check's first line (docs/scheduler.md §4.3, mockup "Link check"): "**Your public link to Q1 launch plan** hasn’t
     * been opened in 90 days".
     */
    private fun checkWhat(item: InboxItem): List<InboxTextPart> {
        val facts = item.check
        val page = item.pageTitle ?: "a page"
        val days = facts?.thresholdDays
        return when (facts?.check) {
            io.hiki.core.checks.CheckNames.LINKS_UNUSED -> listOf(
                InboxTextPart("Your public link to $page", strong = true),
                InboxTextPart(if (facts.lastUsedAt == null) " hasn’t been opened since it was made" else " hasn’t been opened in ${days ?: 90} days"),
            )
            io.hiki.core.checks.CheckNames.LINKS_NO_EXPIRY -> listOf(
                InboxTextPart("Your public link to $page", strong = true),
                InboxTextPart(" has no expiry" + (facts.createdAt?.let { " and is ${monthsSince(it)} old" } ?: "")),
            )
            io.hiki.core.checks.CheckNames.LINKS_EXPIRING -> listOf(
                InboxTextPart("Your link to $page", strong = true),
                InboxTextPart(facts.expiresAt?.let { " expires on ${dayText(it)}" } ?: " expires soon"),
            )
            io.hiki.core.checks.CheckNames.GUESTS_REMOVAL -> listOf(
                InboxTextPart(facts.subjectName ?: "A guest", strong = true),
                InboxTextPart(facts.expiresAt?.let { " will be removed on ${dayText(it)}" } ?: " will be removed soon"),
            )
            // docs/files.md §5; the check runs weekly, so the days are counted from when the file left its last page.
            io.hiki.core.checks.CheckNames.FILES_UNUSED -> listOf(
                InboxTextPart(facts.subjectName ?: "A file", strong = true),
                InboxTextPart(" hasn’t been on any page for " + unusedFor(facts.lastUsedAt, days)),
            )
            io.hiki.core.checks.CheckNames.AGENT_KEYS -> listOf(
                InboxTextPart(facts.subjectName ?: "An agent", strong = true),
                InboxTextPart(facts.expiresAt?.let { "’s key expires on ${dayText(it)}" } ?: "’s key expires soon"),
            )
            else -> listOf(InboxTextPart("Quiet threads", strong = true)) + listOfNotNull((facts?.subjectName ?: item.excerpt)?.let { InboxTextPart(" · $it") })
        }
    }

    /** The second line of a link check: "Anyone with the link · created 14 Mar · last opened 2 Sep · 0 opens in 13 weeks". */
    fun checkDetail(item: InboxItem): String? {
        val facts = item.check ?: return null
        val parts = ArrayList<String>()
        when (facts.audience) {
            io.hiki.core.accounts.LinkAudiences.ANYONE -> parts += "Anyone with the link"
            io.hiki.core.accounts.LinkAudiences.SIGNED_IN -> parts += "Signed-in people with the link"
        }
        when (facts.check) {
            io.hiki.core.checks.CheckNames.LINKS_UNUSED -> {
                facts.createdAt?.let { parts += "created ${dayText(it)}" }
                facts.lastUsedAt?.let { parts += "last opened ${dayText(it)}" }
                parts += "${facts.opens13Weeks ?: 0} ${if (facts.opens13Weeks == 1) "open" else "opens"} in 13 weeks"
            }
            io.hiki.core.checks.CheckNames.LINKS_NO_EXPIRY, io.hiki.core.checks.CheckNames.LINKS_EXPIRING ->
                parts += "${facts.opens4Weeks ?: 0} ${if (facts.opens4Weeks == 1) "open" else "opens"} in the last 4 weeks"
        }
        return parts.joinToString(" · ").ifEmpty { null }
    }

    /** "3 weeks", "a week": how long a file has been on no page ([since], or at least the check's [days]). */
    private fun unusedFor(since: Long?, days: Int?): String {
        val passed = since?.let { ((kotlin.time.Clock.System.now().toEpochMilliseconds() - it) / 86_400_000L).toInt() } ?: days ?: io.hiki.core.files.FileRules.UNUSED_AFTER_DAYS
        val weeks = passed / 7
        return if (weeks <= 1) "a week" else "$weeks weeks"
    }

    private fun dayText(epochMillis: Long): String {
        val date = io.hiki.app.reminders.ReminderTimes().wallAt(epochMillis).date
        return "${date.day} ${io.hiki.app.reminders.ReminderTimes.month(date)}"
    }

    private fun monthsSince(epochMillis: Long): String {
        val months = ((kotlin.time.Clock.System.now().toEpochMilliseconds() - epochMillis) / (30L * 86_400_000L)).coerceAtLeast(1)
        return if (months == 1L) "1 month" else "$months months"
    }

    /** "20 minutes late", "2 hours late", "3 days late". */
    fun lateText(lateMillis: Long): String {
        val minutes = lateMillis / 60_000
        return when {
            minutes < 60 -> "$minutes minutes late"
            minutes < 48 * 60 -> "${minutes / 60} ${if (minutes / 60 == 1L) "hour" else "hours"} late"
            else -> "${minutes / 1440} days late"
        }
    }

    private fun levelWord(item: InboxItem): String =
        if (item.target?.level == io.hiki.core.notifications.CommentLevel.Page) "a page comment" else "a comment"

    /** The sentence as plain text (the row's accessibility label). */
    fun plain(parts: List<InboxTextPart>): String = parts.joinToString("") { it.text }

    /**
     * The excerpt lines of a row: one for a single item; for a thread the latest two, oldest of them first, each with
     * the author's first name ("Ben: Two weeks…"), and "N earlier" when there are more.
     */
    fun excerpts(row: InboxRow): List<Pair<String?, String>> {
        if (row.lead.kind == NotificationKind.Invited) return emptyList()
        if (row.lead.kind == NotificationKind.PageShared) return emptyList()
        if (row.items.size == 1) return listOfNotNull(row.lead.excerpt?.let { null to it })
        return row.items.take(2).reversed().mapNotNull { item -> item.excerpt?.let { (item.actor?.name?.substringBefore(' ') ?: "Someone") to it } }
    }

    /** "N earlier" above a thread's two latest comments, or null. */
    fun earlier(row: InboxRow): String? = if (row.items.size > 2) "${row.items.size - 2} earlier" else null

    /** The commented text, shown only for text-level comments. */
    fun quote(row: InboxRow): String? =
        row.lead.quote?.takeIf { row.lead.target?.level == io.hiki.core.notifications.CommentLevel.Text }

    /** The relative time of the mockup: "Now", "5 min", "3 h", "Yesterday", "4 d", then "27 Nov". */
    fun time(epochMillis: Long, nowEpochMillis: Long): String {
        val minutes = (nowEpochMillis - epochMillis).coerceAtLeast(0L) / 60_000L
        val days = minutes / (60 * 24)
        return when {
            minutes < 1 -> "Now"
            minutes < 60 -> "$minutes min"
            days < 1 -> "${(minutes + 30) / 60} h"
            days < 2 -> "Yesterday"
            days < 7 -> "$days d"
            else -> io.hiki.app.settings.HikiDateTime.dayOf(epochMillis).let { date -> "${date.day} ${ShortMonths[date.month - 1]}" }
        }
    }

    private val ShortMonths = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    /** "99+" above 99; null at 0 (nothing shown). */
    fun count(unread: Int): String? = when {
        unread <= 0 -> null
        unread > 99 -> "99+"
        else -> unread.toString()
    }
}

/** Which empty state the list shows (ui-inbox.md "Filters": per case). */
enum class InboxEmptyState { CaughtUp, NoUnread, NoMentions, NoUnreadMentions, NothingArchived, NoMatches, NoReminders }

/** The empty state for [query] when nothing (not even an archived match) is listed; [hasAnyItems]: the inbox isn't empty. */
fun inboxEmptyState(query: InboxQuery, hasAnyItems: Boolean): InboxEmptyState = when {
    query.isSearch -> InboxEmptyState.NoMatches
    query.unread && query.mentions && hasAnyItems && !query.archived -> InboxEmptyState.NoUnreadMentions
    query.archived -> InboxEmptyState.NothingArchived
    query.unread && hasAnyItems -> InboxEmptyState.NoUnread
    query.mentions && hasAnyItems -> InboxEmptyState.NoMentions
    query.reminders -> InboxEmptyState.NoReminders
    else -> InboxEmptyState.CaughtUp
}

/** The search field's `@` or `in:` token being typed at the end of the text, if any. */
data class InboxSuggestToken(val kind: InboxChipKind, val needle: String, val start: Int)

enum class InboxChipKind { Person, Page }

/** An input chip in the search field: "@Anna Novak" or "in: Budget 2027". */
data class InboxChip(
    val kind: InboxChipKind,
    val id: String,
    val label: String,
    val avatarUrl: String? = null,
    val isAgent: Boolean = false,
    val pageIcon: String? = null,
    /** The suggestion menu's trailing text: "Anna Novak’s agent", or a page's workspace when it isn't the current one. */
    val detail: String? = null,
)

object InboxSearchText {
    private val tokenPattern = Regex("(^|\\s)(@|in:)(\\S*)$")

    /** The `@…` or `in:…` the user is typing at the end of [text] (the suggestion menu's query), or null. */
    fun token(text: String): InboxSuggestToken? {
        val match = tokenPattern.find(text) ?: return null
        val marker = match.groupValues[2]
        val start = match.range.first + match.groupValues[1].length
        return InboxSuggestToken(if (marker == "@") InboxChipKind.Person else InboxChipKind.Page, match.groupValues[3], start)
    }

    /** [text] without the token being typed (what is left when a suggestion becomes a chip). */
    fun withoutToken(text: String): String {
        val token = token(text) ?: return text
        return text.substring(0, token.start).trimEnd()
    }

    /** The words of [text] that search, leaving out an unfinished `@` / `in:` token. */
    fun words(text: String): String = withoutToken(text)
}

/** The rows of the `@` menu: people with items in the inbox first, then the others, at most [limit]. */
fun inboxPeopleSuggestions(
    needle: String,
    items: List<InboxItem>,
    others: List<InboxPerson>,
    taken: Set<String>,
    limit: Int = 8,
): List<InboxPerson> {
    val folded = io.hiki.core.notifications.InboxMatching.fold(needle)
    val fromInbox = items.mapNotNull { it.actor }.distinctBy { it.id }
        .map { actor -> InboxPerson(actor.id, actor.name, actor.avatarUrl, actor.isAgent, actor.ownerName) }
    val inboxIds = fromInbox.map { it.userId }.toSet()
    fun matches(person: InboxPerson) = person.userId !in taken &&
        io.hiki.core.notifications.InboxMatching.fold(person.name).split(' ').any { part -> part.startsWith(folded) }
    return (fromInbox.filter(::matches) + others.filter { it.userId !in inboxIds && matches(it) }).take(limit)
}

/** A page the `in:` menu offers: from the inbox's items (pages the user may see), newest first. */
data class InboxPageChoice(val pageId: String, val title: String, val icon: String?, val workspaceId: String?, val workspaceName: String?)

/** The rows of the `in:` menu: pages with items whose title contains [needle], at most [limit]. */
fun inboxPageSuggestions(needle: String, items: List<InboxItem>, taken: Set<String>, limit: Int = 8): List<InboxPageChoice> {
    val folded = io.hiki.core.notifications.InboxMatching.fold(needle)
    return items.filter { it.pageId != null }.distinctBy { it.pageId }
        .map { InboxPageChoice(it.pageId!!, it.pageTitle?.ifBlank { null } ?: "Untitled", it.pageIcon, it.workspaceId, it.workspaceName) }
        .filter { it.pageId !in taken && io.hiki.core.notifications.InboxMatching.fold(it.title).contains(folded) }
        .take(limit)
}
