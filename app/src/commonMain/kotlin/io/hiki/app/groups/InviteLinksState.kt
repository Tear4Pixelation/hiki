package io.hiki.app.groups

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.identity.civilDate
import io.hiki.app.identity.dayAndMonth
import io.hiki.app.sharing.ShareCall
import io.hiki.app.sharing.valueOrNull
import io.hiki.core.accounts.CreateInviteLinkRequest
import io.hiki.core.accounts.InviteLinkCreated
import io.hiki.core.accounts.InviteLinkDetail
import io.hiki.core.accounts.InviteLinkAccounts
import io.hiki.core.accounts.InviteLinkLimits
import io.hiki.core.accounts.InviteLinkStatuses
import io.hiki.core.accounts.InviteLinkSummary
import io.hiki.core.accounts.InviteLinksResponse
import io.hiki.core.accounts.UpdateInviteLinkRequest
import kotlinx.coroutines.launch

/*
 * Invite links of a workspace (hiki/docs/ui-groups.md §1.5): the list, New invite link and its Created view, a link's
 * page (Uses, Limits applied at once, Who joined, Reset, Revoke with Undo, "Allow N more"). Over the
 * [InviteLinksBackend] part of the groups seam; snackbars and navigation through the Members & Groups state.
 */

/** Maximum uses (§1.5 "Limits"): 1 | 10 | 50 | Custom (at most 1,000). */
enum class MaxUsesChoice(val label: String, val uses: Int?) { One("1", 1), Ten("10", 10), Fifty("50", 50), Custom("Custom", null) }

/** Expires (§1.5 "Limits"): 1 day | 7 days | 30 days | Pick a date (at most 30 days, the A5 bound). */
enum class ExpiryChoice(val label: String, val days: Int?) { OneDay("1 day", 1), Week("7 days", 7), Month("30 days", 30), Pick("Pick a date", null) }

private const val DAY_MILLIS: Long = 86_400_000L

/** The day [expiresAt] falls on, as a choice: 1, 7, 30 days from [now] (to the day), else a picked date. */
internal fun expiryChoiceOf(expiresAt: Long, now: Long): ExpiryChoice {
    val days = ((expiresAt - now + DAY_MILLIS / 2) / DAY_MILLIS).toInt()
    return ExpiryChoice.entries.firstOrNull { it.days == days } ?: ExpiryChoice.Pick
}

/** The wire value of a choice ([io.hiki.core.accounts.InviteLinkLifetimes]: `1d`, `7d`, `30d`, `date`). */
internal fun ExpiryChoice.lifetime(): String = when (this) {
    ExpiryChoice.OneDay -> io.hiki.core.accounts.InviteLinkLifetimes.ONE_DAY
    ExpiryChoice.Week -> io.hiki.core.accounts.InviteLinkLifetimes.SEVEN_DAYS
    ExpiryChoice.Month -> io.hiki.core.accounts.InviteLinkLifetimes.THIRTY_DAYS
    ExpiryChoice.Pick -> io.hiki.core.accounts.InviteLinkLifetimes.DATE
}

/**
 * A link's Expires choice on its page: the option its creator chose ([lifetime], recorded by the server), else the
 * day it falls on ([expiryChoiceOf]); a link made with "7 days" reads 7 days, not "Pick a date", six days later.
 */
internal fun expiryChoiceOf(lifetime: String?, expiresAt: Long, now: Long): ExpiryChoice = when (lifetime) {
    io.hiki.core.accounts.InviteLinkLifetimes.ONE_DAY -> ExpiryChoice.OneDay
    io.hiki.core.accounts.InviteLinkLifetimes.SEVEN_DAYS -> ExpiryChoice.Week
    io.hiki.core.accounts.InviteLinkLifetimes.THIRTY_DAYS -> ExpiryChoice.Month
    io.hiki.core.accounts.InviteLinkLifetimes.DATE -> ExpiryChoice.Pick
    else -> expiryChoiceOf(expiresAt, now)
}

/** The uses as a choice: 1, 10, 50, else Custom. */
internal fun maxUsesChoiceOf(maxUses: Int): MaxUsesChoice = MaxUsesChoice.entries.firstOrNull { it.uses == maxUses } ?: MaxUsesChoice.Custom

/** "Editor · Reviewers" (the role, then the groups); a link without a role: "No role · Family" (ui-agents.md §1). */
internal fun inviteLinkTitle(link: InviteLinkSummary): String =
    (listOfNotNull("Guests".takeIf { link.account == InviteLinkAccounts.GUEST }, roleLabel(link.role)) + link.groups.map { it.name }).joinToString(" · ")

/** "3 of 10 used · until 1 December · by Jan". */
internal fun inviteLinkSupport(link: InviteLinkSummary, now: Long): String = listOfNotNull(
    "${link.useCount} of ${link.maxUses} used",
    if (link.status == InviteLinkStatuses.EXPIRED) "expired ${dayAndMonth(link.expiresAt, civilDate(now).first)}" else "until ${dayAndMonth(link.expiresAt, civilDate(now).first)}",
    link.createdByName?.let { "by ${firstName(it)}" },
).joinToString(" · ")

/** "On 24 November". */
internal fun expiryLine(expiresAt: Long, now: Long): String = "On ${dayAndMonth(expiresAt, civilDate(now).first)}"

/** True when [link] can't be used now (all uses taken). */
internal fun isUsedUp(link: InviteLinkSummary): Boolean = link.status == InviteLinkStatuses.USED_UP || link.useCount >= link.maxUses

/**
 * The New invite link form (§1.5). [role] null is "Groups only"; [groupIds] the workspace groups people join;
 * [customUses] the Custom field's text; [pickedDay] the picked date's epoch day.
 */
@Stable
class NewInviteLinkForm(personal: Boolean) {
    var role: String? by mutableStateOf(if (personal) null else "editor")
    var groupIds: Set<String> by mutableStateOf(emptySet())
    var maxUses: MaxUsesChoice by mutableStateOf(MaxUsesChoice.Ten)
    var customUses: String by mutableStateOf("")
    var expiry: ExpiryChoice by mutableStateOf(ExpiryChoice.Week)
    var pickedDay: Long? by mutableStateOf(null)
    /**
     * Member | Guest (2026-12-01, replacing "Also add them to <organization>"): Member joins the organization and the
     * workspace; Guest makes new accounts guest accounts (at most Editor, removed after [removeAfterDays]).
     */
    var account: String by mutableStateOf(InviteLinkAccounts.MEMBER)
        private set

    /** Guest links: the new account is removed this many days after joining (null: never; default 90, as invites). */
    var removeAfterDays: Int? by mutableStateOf(90)
    var allowNewAccounts: Boolean by mutableStateOf(false)

    /** True for a Guest link. */
    val guest: Boolean get() = account == InviteLinkAccounts.GUEST

    /** Member | Guest: a guest is at most an Editor, so Admin becomes Editor. */
    fun chooseAccount(choice: String) {
        account = choice
        if (choice == InviteLinkAccounts.GUEST && role == "admin") role = "editor"
    }

    /** May add agents for the people who join (M9.3; Admin links always give it). */
    var mayAddAgents: Boolean by mutableStateOf(false)

    /** The uses, or null when Custom isn't 1–1,000. */
    val uses: Int?
        get() = maxUses.uses ?: customUses.trim().toIntOrNull()?.takeIf { it in InviteLinkLimits.MIN_USES..InviteLinkLimits.MAX_USES }

    /** The error inside the Custom field, if any. */
    val usesError: String?
        get() = if (maxUses == MaxUsesChoice.Custom && customUses.isNotBlank() && uses == null) "1 to 1,000" else null

    /** When it expires (epoch milliseconds), or null when the picked date is missing or more than 30 days ahead. */
    fun expiresAt(now: Long): Long? = expiryOf(expiry, pickedDay, now)
}

/** The expiry of a choice: [days] from [now], or the end of the picked day; null beyond 30 days or in the past. */
internal fun expiryOf(choice: ExpiryChoice, pickedDay: Long?, now: Long): Long? {
    val limit = now + InviteLinkLimits.MAX_LIFETIME_DAYS * DAY_MILLIS
    return when (val days = choice.days) {
        null -> pickedDay?.let { day -> minOf((day + 1) * DAY_MILLIS - 1, limit).takeIf { it > now && day * DAY_MILLIS <= limit } }
        else -> now + days * DAY_MILLIS
    }
}

/** The invite links of [parent]'s workspace. */
@Stable
class InviteLinksState internal constructor(private val parent: MembersGroupsState) {
    private val backend: InviteLinksBackend get() = parent.backend

    var response: InviteLinksResponse? by mutableStateOf(null)
        private set

    var loadError: String? by mutableStateOf(null)
        private set

    val details = mutableStateMapOf<String, InviteLinkDetail>()

    /** Addresses fetched for Copy and the link's page, by link id (kept in memory only). */
    val addresses = mutableStateMapOf<String, String>()

    /** The form of New invite link (a fresh one each time it opens). */
    var form: NewInviteLinkForm by mutableStateOf(NewInviteLinkForm(parent.personal))
        private set

    /** "Invite link created" after Create link; null while the form shows. */
    var created: InviteLinkCreated? by mutableStateOf(null)
        private set

    var busy: Boolean by mutableStateOf(false)
        private set

    /** The "now" of expiry choices (tests fix it). */
    var now: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() }

    fun load() {
        parent.scope.launch {
            when (val answer = backend.inviteLinks()) {
                is ShareCall.Ok -> {
                    response = answer.value
                    loadError = null
                }
                else -> loadError = parent.failure(answer)
            }
        }
    }

    /** True when people who join through [link] may add agents (an Admin link always). */
    fun mayAddAgents(link: InviteLinkSummary): Boolean = link.role == "admin" || link.mayAddAgents || link.id in parent.agentPermissions.inviteLinks

    /** Does New invite link offer Member | Guest (a shared workspace of an organization)? */
    val accountChoiceShown: Boolean get() = !parent.personal && parent.organization != null

    /** Why Guest is disabled (the guest-invite policy, guest-accounts.md §13's texts), or null when it may be chosen. */
    val guestDisabledReason: String?
        get() = if (response?.mayInviteGuests == true) null
        else io.hiki.app.sharing.guestInviteRefusalText(response?.guestInviteRefusal, response?.guestsPerMember) ?: "You can't invite guests"

    /** "People without an account can create one": a Guest link by the guest-invite policy, else the server setting. */
    fun newAccountsOffered(form: NewInviteLinkForm): Boolean =
        if (accountChoiceShown && form.guest) response?.mayInviteGuests == true else response?.newAccountsAllowed == true

    /** Opens New invite link with a fresh form. */
    fun startNew() {
        form = NewInviteLinkForm(parent.personal)
        created = null
        if (response == null) load()
        parent.openNewInviteLinkPage()
    }

    /** Create link: sends the form; on success the page becomes "Invite link created". */
    fun create() {
        val draft = form
        val uses = draft.uses ?: return
        val expiresAt = draft.expiresAt(now()) ?: return
        if (busy) return
        parent.scope.launch {
            busy = true
            val request = CreateInviteLinkRequest(
                role = draft.role,
                groups = draft.groupIds.toList(),
                // Member | Guest only for shared organization workspaces; Guest only when the server says the caller may.
                account = draft.account.takeIf { accountChoiceShown },
                removeAfterDays = draft.removeAfterDays.takeIf { accountChoiceShown && draft.guest },
                allowNewAccounts = draft.allowNewAccounts && newAccountsOffered(draft),
                maxUses = uses,
                expiresAt = expiresAt,
                lifetime = draft.expiry.lifetime(),
            )
            when (val answer = backend.createInviteLink(request, mayAddAgents = draft.role != "admin" && draft.mayAddAgents)) {
                is ShareCall.Ok -> {
                    created = answer.value
                    addresses[answer.value.link.id] = answer.value.url
                    load()
                }
                is ShareCall.Refused -> parent.say(
                    when (answer.reason) {
                        "tooManyInviteLinks" -> "${parent.workspaceName} has ${InviteLinkLimits.MAX_ACTIVE_PER_SCOPE} active invite links. Revoke one first"
                        "invalidLimits" -> "Uses go from 1 to 1,000 and a link lasts at most 30 days"
                        "newAccountsNotAllowed" -> "This server doesn't let admins invite new users"
                        io.hiki.core.accounts.GuestRefusals.GUEST_CAP -> "Guests are at most Editors"
                        io.hiki.core.accounts.GuestRefusals.MEMBERS_MAY_NOT_INVITE, io.hiki.core.accounts.GuestRefusals.GUEST_LIMIT_REACHED,
                        io.hiki.core.accounts.GuestRefusals.MAY_NOT_INVITE ->
                            io.hiki.app.sharing.guestInviteRefusalText(answer.reason, response?.guestsPerMember) ?: parent.failure(answer)
                        io.hiki.app.groups.NOT_AVAILABLE_YET -> "${parent.serverName} can’t give May add agents through a link yet. Turn it off to create the link"
                        else -> parent.failure(answer)
                    },
                )
                else -> parent.say(parent.failure(answer))
            }
            busy = false
        }
    }

    /** Done on "Invite link created": back to the Invite links tab. */
    fun done() {
        created = null
        parent.tab = MembersTab.InviteLinks
        parent.backToList()
    }

    fun loadLink(linkId: String) {
        parent.scope.launch {
            when (val answer = backend.inviteLink(linkId)) {
                is ShareCall.Ok -> {
                    details[linkId] = answer.value
                    parent.pageErrors.remove(linkId)
                }
                else -> parent.pageErrors[linkId] = if (answer == ShareCall.NotFound) "That invite link is no longer here" else parent.failure(answer)
            }
            if (linkId !in addresses) backend.inviteLinkAddress(linkId).valueOrNull()?.let { addresses[linkId] = it.url }
        }
    }

    /** Copy (the list's `content_copy`, the URL segment's Copy): the address, then "Link copied". */
    fun copy(linkId: String) {
        parent.scope.launch {
            val url = addresses[linkId] ?: backend.inviteLinkAddress(linkId).valueOrNull()?.url?.also { addresses[linkId] = it }
            if (url == null) {
                parent.say("Can't get the link right now. Try again")
            } else {
                parent.copyText(url)
                parent.say("Link copied")
            }
        }
    }

    /** New limits for the next people who join, applied at once (§1.5 "Limits"). */
    fun setLimits(linkId: String, maxUses: Int? = null, expiresAt: Long? = null, lifetime: ExpiryChoice? = null) {
        parent.scope.launch {
            when (val answer = backend.updateInviteLink(linkId, UpdateInviteLinkRequest(maxUses, expiresAt, lifetime?.lifetime()))) {
                is ShareCall.Ok -> {
                    details[linkId] = answer.value
                    load()
                }
                else -> parent.say(parent.failure(answer))
            }
        }
    }

    /** "Allow N more" on a used-up link: N more uses (N its current maximum, at most 1,000 in all). */
    fun allowMore(link: InviteLinkSummary) {
        val more = moreUsesOf(link)
        if (more <= 0) return
        parent.scope.launch {
            when (val answer = backend.updateInviteLink(link.id, UpdateInviteLinkRequest(maxUses = link.maxUses + more))) {
                is ShareCall.Ok -> {
                    details[link.id] = answer.value
                    load()
                    parent.say("$more more people can join with this link")
                }
                else -> parent.say(parent.failure(answer))
            }
        }
    }

    /** Reset link: a new address; the old one stops working at once. */
    fun reset(linkId: String) {
        parent.scope.launch {
            when (val answer = backend.resetInviteLink(linkId)) {
                is ShareCall.Ok -> {
                    addresses[linkId] = answer.value.url
                    parent.say("New link made. The old one no longer works")
                }
                else -> parent.say(parent.failure(answer))
            }
        }
    }

    /** Revoke link, with Undo (people who joined stay), then back to the list. */
    fun revoke(linkId: String) {
        parent.scope.launch {
            when (val answer = backend.revokeInviteLink(linkId)) {
                is ShareCall.Ok -> {
                    parent.tab = MembersTab.InviteLinks
                    parent.backToList()
                    load()
                    if (parent.say("Link revoked. People who joined stay", "Undo")) {
                        backend.restoreInviteLink(linkId).valueOrNull()?.let { details[linkId] = it }
                        load()
                    }
                }
                else -> parent.say(parent.failure(answer))
            }
        }
    }

    /** Who joined → Remove (asked first): takes them out of what the link gave; the use isn't given back. */
    fun askRemoveJoined(linkId: String, userId: String, name: String) {
        parent.dialog = GroupsDialog.Confirm(
            title = "Remove $name?",
            lede = "${firstName(name)} leaves ${parent.workspaceName} and the groups this link added them to. Removing someone here doesn’t give the use back.",
            confirmLabel = "Remove",
            destructive = true,
            previews = false,
            action = {
                when (val answer = backend.removeJoined(linkId, userId)) {
                    is ShareCall.Ok -> {
                        details[linkId] = answer.value
                        parent.say("$name was removed")
                    }
                    else -> parent.say(parent.failure(answer))
                }
            },
        )
    }

    companion object {
        /** "Allow 10 more": as many again as the link allows, within 1,000. */
        fun moreUsesOf(link: InviteLinkSummary): Int = minOf(link.maxUses, InviteLinkLimits.MAX_USES - link.maxUses)
    }
}
