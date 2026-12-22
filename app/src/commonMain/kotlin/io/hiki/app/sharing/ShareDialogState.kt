package io.hiki.app.sharing

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.PropertyAccess
import io.hiki.core.access.defaultLinkPropertyAccess
import io.hiki.core.accounts.AccessCommandBody
import io.hiki.core.accounts.AccessCommandKinds
import io.hiki.core.accounts.AccessExplanationResponse
import io.hiki.core.accounts.AccessPreviewResponse
import io.hiki.core.accounts.CreateLinkRequest
import io.hiki.core.accounts.LinkAudiences
import io.hiki.core.accounts.LinkSummary
import io.hiki.core.accounts.LinkTargetKinds
import io.hiki.core.accounts.LinkTargetRef
import io.hiki.core.accounts.PeopleResponse
import io.hiki.core.accounts.PersonKinds
import io.hiki.core.accounts.PersonSummary
import io.hiki.core.accounts.ShareDialogResponse
import io.hiki.core.accounts.ShareSubjectRow
import io.hiki.core.accounts.SubjectKinds
import io.hiki.core.accounts.SubjectRef
import io.hiki.core.accounts.UpdateLinkRequest
import io.hiki.core.accounts.ViewAsResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/*
 * The page share dialog's state (hiki/docs/ui-share.md §1): what it shows (the server's ShareDialogResponse), the
 * People | Links view, the picker, the link editor, the small dialog on top, and every change, each applied at once
 * through ShareBackend with the snackbar the spec asks for. No Compose UI here, so jvmTest drives it directly.
 */

/** The page the dialog shares, as the app knows it (the API answers ids only). */
data class SharedPageInfo(
    val pageId: String,
    val title: String,
    /** "Ontic Labs › Projects": the workspace, then the visible ancestors (ui-share.md §1.1 "The page being shared"). */
    val path: String,
    /** The page's icon key (Material Symbols name), or null for the default. */
    val iconKey: String? = null,
)

/** How the dialog reports to the app: snackbars, copying, View as, opening another page's sharing. */
interface ShareDialogHost {
    /** Shows a snackbar; true when its action ([actionLabel], e.g. "Undo") was used. */
    suspend fun showSnackbar(message: String, actionLabel: String? = null): Boolean

    /** Copies [text] (a link's address) to the clipboard. */
    fun copyText(text: String)

    /** View as (§1.8): the dialog closes and the app shows itself as [view]. */
    fun viewAs(view: ViewAsSession)

    /** "Open sharing of Budget" on an inherited link (§1.7). */
    fun openSharingOf(pageId: String) {}

    /**
     * The Publish tab's "Open <site root>" on a page a site covers (2026-12-22): the app goes to [pageId] (the site's
     * root page; the workspace's first page for a whole-workspace site) and shows its Publish tab. Default: its sharing.
     */
    fun openPublishingOf(pageId: String) = openSharingOf(pageId)

    /** Opens a published address (View live, View on the site) in the browser. */
    fun openAddress(address: String) {}

    /** The app can open pages from the dialog (the Publish diff's "Open page"); false hides those buttons. */
    val opensPages: Boolean get() = false

    /** Closes the share dialog and opens [pageId]. */
    fun openPage(pageId: String) {}

    /** Workspace settings → Sharing → Public site can be opened from the dialog (publish.md §11.5). */
    val opensPublicSite: Boolean get() = false

    /** Closes the share dialog and opens Workspace settings → Public site at the site [publicationId]. */
    fun openPublicSite(publicationId: String) {}
}

/** View as (§1.8): what the app renders while viewing as someone, from `ShareBackend.viewAs` (nothing is sent as them). */
data class ViewAsSession(
    val pageId: String,
    /** "Anna Novak", "a viewer in Ontic Labs", "anyone with the link". */
    val name: String,
    /** Their level on [pageId] (wire). */
    val level: String,
    val response: ViewAsResponse,
) {
    /** The page ids they see (within the caller's visibility). */
    val visiblePages: Set<String> get() = response.levels.map { it.pageId }.toSet()

    /** Their level on [pageId], `none` when hidden. */
    fun levelOf(pageId: String): String = response.levels.firstOrNull { it.pageId == pageId }?.level ?: WireLevels.NONE

    /** "Shared with Anna" for guests and links, "Pages" for members (§1.8 "the rail shows only their tree"). */
    val railSection: String get() = if (response.schemaTypes == null) "Pages" else "Shared with ${firstName(name)}"

    /** The banner: "Viewing as **Anna Novak** · can view · 3 pages". */
    val bannerText: String get() = "Viewing as **$name** · ${levelPhrase(level)} · ${if (response.schemaTypes == null) "within what you see" else pagesCount(visiblePages.size)}"
}

/** The two views of the stacked and compact layouts (§1.2). */
/**
 * The dialog's tabs: People and Links (one view each on the stacked card and the phone, side by side on the split card
 * as "People and links") and Publish (docs/publish.md §1), shown when the dialog has a publish backend.
 */
enum class ShareTab { People, Links, Publish }

/** What the dialog shows while loading, loaded, or after a failure. */
sealed interface ShareLoad {
    data object Loading : ShareLoad
    data class Loaded(val response: ShareDialogResponse) : ShareLoad
    data class Failed(val message: String) : ShareLoad
}

/** A person, Everyone in <organization> or a group picked in the picker (§1.3; ui-groups.md §2.1). */
data class PickedSubject(val subject: SubjectRef, val name: String, val username: String?, val kind: String, val memberCount: Int? = null) {
    /** Outside the workspace: becomes a guest (the info segment). */
    val becomesGuest: Boolean get() = kind == PersonKinds.USER
    val isGuest: Boolean get() = kind == PersonKinds.USER || kind == PersonKinds.GUEST
    val isGroup: Boolean get() = kind == PICKED_GROUP_KIND

    /** One of the caller's own agents (M9.6, ui-agents.md §3): shared through `setAgentLevel`, never Full. */
    val isAgent: Boolean get() = kind == PICKED_AGENT_KIND

    /** A person without workspace access (guest, new guest, organization member outside it): property options (§1.10). */
    val outsideWorkspace: Boolean get() = subject.kind == SubjectKinds.USER && (isGuest || kind == PersonKinds.ORG_MEMBER)
}

/** The small dialogs over the card (§1.2a): explanations and confirmations. */
sealed interface ShareSmallDialog {
    /** Why (§1.5): [explanation] null while loading. */
    data class Why(val title: String, val subject: SubjectRef?, val explanation: AccessExplanationResponse?, val note: String?) : ShareSmallDialog

    /**
     * What changes (§1.6): the [preview] of [commands]; [title], [lede], [confirmLabel] ("Restrict", "Limit"). Keep my
     * access sends `setEntry(me, full)` first, then [commands], as ONE apply call (G-SH3).
     */
    data class WhatChanges(
        val title: String,
        val lede: String,
        val confirmLabel: String,
        val commands: List<AccessCommandBody>,
        val preview: AccessPreviewResponse?,
        val successMessage: String,
        val undo: List<AccessCommandBody>?,
    ) : ShareSmallDialog

    /**
     * The server sets a longest link lifetime of [maxDays] and the link would last longer (no expiry, or a later one;
     * §1.7, decided by the user 2026-11-30): "Expire on <[latest]>" saves the link (create, or the existing link's
     * change) expiring then; Cancel leaves it unsaved or unchanged.
     */
    data class LinkLifetimeLimit(val maxDays: Int, val latest: Long) : ShareSmallDialog
}

/** The level menu that is open (one at a time): a row's, the cap's, a link's, or the picker's level. */
sealed interface OpenMenu {
    data class Person(val subject: SubjectRef) : OpenMenu
    data object Members : OpenMenu
    data class Link(val linkId: String) : OpenMenu

    /** A link row's ⋮ (§1.7 "Row menus"). */
    data class LinkMore(val linkId: String) : OpenMenu
    data object PickerLevel : OpenMenu
    data object ViewAs : OpenMenu

    /** A person row's agents dropdown (accounts.md 17, "No agents" / "May add agents"). */
    data class PersonAgents(val subject: SubjectRef) : OpenMenu

    /** The picker's agents dropdown, beside its level. */
    data object PickerAgents : OpenMenu

    /** Invite a guest: the page share's level and agents dropdowns. */
    data object InviteLevel : OpenMenu
    data object InviteAgents : OpenMenu

    /** The link editor's Access: the Properties and Comments dropdowns. */
    data object LinkProperties : OpenMenu
    data object LinkComments : OpenMenu
}

/** The expiry choices of the link editor (§1.7 step 4). */
enum class ExpiryChoice(val days: Int?, val label: String) { Day(1, "1 day"), Week(7, "7 days"), Month(30, "30 days"), Date(null, "Pick a date") }

/**
 * The link editor (§1.7) inside the Links zone: create ([linkId] null), settings of an existing link (changes apply
 * at once), or "Link created" ([createdUrl] set).
 */
class LinkEditorState(existing: LinkSummary?, defaultAudience: String) {
    var linkId: String? by mutableStateOf(existing?.linkId)
    var audience: String by mutableStateOf(existing?.audience ?: defaultAudience)
    var level: String by mutableStateOf(existing?.level ?: WireLevels.VIEW)
    var passwordOn: Boolean by mutableStateOf(existing?.hasPassword ?: false)
    var password: String by mutableStateOf("")
    var repeat: String by mutableStateOf("")
    var showPassword: Boolean by mutableStateOf(false)
    var passwordError: String? by mutableStateOf(null)
    var repeatError: String? by mutableStateOf(null)
    var expiresOn: Boolean by mutableStateOf(existing?.expiresAt != null)
    var expiry: ExpiryChoice by mutableStateOf(if (existing?.expiresAt != null) ExpiryChoice.Date else ExpiryChoice.Week)
    var expiresAt: Long? by mutableStateOf(existing?.expiresAt)
    var showPreview: Boolean by mutableStateOf(existing?.showPreview ?: false)
    var createdUrl: String? by mutableStateOf(null)
    var address: String? by mutableStateOf(null)
    var datePickerOpen: Boolean by mutableStateOf(false)
    var existing: LinkSummary? by mutableStateOf(existing)
    val scroll: ScrollState = ScrollState(0)

    /**
     * Section 3's Can view / Can edit properties (§1.7, decided by the user 2026-11-21): untouched they show the audience's
     * default ([defaultLinkPropertyAccess]: Anyone and Signed-in users hidden, Members and Admins can view) and follow
     * audience changes; once the user changes one, the value is explicit ([chosenPropertyAccess]) and kept. An existing
     * link starts explicit when its property access is stored ([LinkSummary.propertyAccessExplicit]).
     */
    var propertyAccessExplicit: Boolean by mutableStateOf(existing?.propertyAccessExplicit ?: false)
    var chosenPropertyAccess: PropertyAccess by mutableStateOf(PropertyAccess.ofWire(existing?.propertyAccess) ?: PropertyAccess.Hidden)

    /** What the checkboxes show: the explicit value, else the audience's default. */
    val propertyAccess: PropertyAccess get() = if (propertyAccessExplicit) chosenPropertyAccess else defaultLinkPropertyAccess(audience)

    /** The server's answer for this link ([existing] after a change): its property access and whether it is explicit. */
    fun followServer(link: LinkSummary) {
        existing = link
        propertyAccessExplicit = link.propertyAccessExplicit
        chosenPropertyAccess = PropertyAccess.ofWire(link.propertyAccess) ?: chosenPropertyAccess
    }

    /** "New link", the audience ("Anyone"), or "Link created" (§1.7). */
    fun title(organizationName: String?): String = when {
        createdUrl != null -> "Link created"
        linkId != null -> audienceShort(audience, organizationName)
        else -> "New link"
    }

    val creating: Boolean get() = linkId == null && createdUrl == null

    /** The password errors (§1.7: "Use at least 8 characters", "The passwords don't match"); true when valid. */
    fun validatePassword(): Boolean {
        if (!passwordOn) return true
        passwordError = if (password.length < 8) "Use at least 8 characters" else null
        repeatError = if (passwordError == null && repeat != password) "The passwords don't match" else null
        return passwordError == null && repeatError == null
    }
}

/** The picker (§1.3): the field's query and chips, the results, the level, the field's error. */
class PickerState {
    var query: String by mutableStateOf("")
    val picked = mutableStateListOf<PickedSubject>()
    var results: PeopleResponse? by mutableStateOf(null)
    var level: AccessLevel by mutableStateOf(AccessLevel.Edit)
    var levelChosen: Boolean by mutableStateOf(false)

    /** The picked people's property access (§1.10), for those outside the workspace; follows [defaultPropertyAccess] until chosen. */
    var propertyAccess: PropertyAccess by mutableStateOf(PropertyAccess.Edit)
    var propertyAccessChosen: Boolean by mutableStateOf(false)
    var error: String? by mutableStateOf(null)
    var resultsOpen: Boolean by mutableStateOf(false)

    /** Page-level "May add agents" for the picked people and groups (accounts.md 17): off until chosen. */
    var mayAddAgents: Boolean by mutableStateOf(false)
    var agentsChosen: Boolean by mutableStateOf(false)

    /**
     * The typed name no account has, when the caller may invite a guest from here (guest-accounts.md Q2): the picker
     * offers "Invite as guest" instead of the error.
     */
    var unknownName: String? by mutableStateOf(null)

    /** The kind filter (ui-groups.md §2.1): kept while the dialog is open, so [clear] keeps it. */
    var kind: PickerKind by mutableStateOf(PickerKind.All)
    internal var searchJob: Job? = null

    /** Nothing typed and nothing picked. */
    val isEmpty: Boolean get() = query.isEmpty() && picked.isEmpty()

    /**
     * The default level: Can edit for members, Can view as soon as a guest or a group is picked (§1.3; ui-groups.md
     * §2.1: a group is many people).
     */
    fun defaultLevel(): AccessLevel = if (picked.any { it.isGuest || it.isGroup || it.isAgent }) AccessLevel.View else AccessLevel.Edit

    /** Whether anyone picked is outside the workspace: the level menu gets its Properties panel (§1.10). */
    val anyOutsideWorkspace: Boolean get() = picked.any { it.outsideWorkspace }

    /**
     * The default property access (§1.10, decided): guests Can view properties only; organization members outside the
     * workspace both; with both kinds picked the guests' (the more careful one).
     */
    fun defaultPropertyAccess(): PropertyAccess =
        if (picked.any { it.outsideWorkspace && it.isGuest }) PropertyAccessDefaults.guest else PropertyAccessDefaults.orgMember

    /** The level and property access follow the picked people until chosen. */
    internal fun followDefaults() {
        if (!levelChosen) level = defaultLevel()
        if (!propertyAccessChosen) propertyAccess = defaultPropertyAccess()
    }

    fun clear() {
        query = ""
        picked.clear()
        results = null
        error = null
        resultsOpen = false
        levelChosen = false
        level = AccessLevel.Edit
        propertyAccessChosen = false
        propertyAccess = PropertyAccess.Edit
        mayAddAgents = false
        agentsChosen = false
        unknownName = null
    }
}

/**
 * The page share dialog's state for [page], built on [backend] (ui-share.md §1). Create it when the dialog opens and
 * call [load]; the composables read its state and call its actions. [now] is the clock for expiry dates.
 *
 * Example: `val state = ShareDialogState(backend, page, host, scope, titleOf = tree::titleOf).also { it.load() }`.
 */
class ShareDialogState(
    val backend: ShareBackend,
    val page: SharedPageInfo,
    val host: ShareDialogHost,
    private val scope: CoroutineScope,
    /** Names a page id for "via <page>" (null: hidden, "via a parent page"). */
    val titleOf: (String) -> String?,
    /** The server's name for "Anyone with an account on <server>" and "On <server>". */
    val serverName: String = "Ontic cloud",
    private val now: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
    /**
     * Type mode (ui-share.md §2): the type being shared; [page] then carries its name and "Type · 24 pages". Picking
     * people writes type grants (`setTypeGrant`), links target `typePages` or `typeTemplate`.
     */
    val typeId: String? = null,
    /** The workspace's publish API (docs/publish.md §1): the Publish tab; null hides it. */
    publishBackend: io.hiki.app.publish.PublishBackend? = null,
) {
    var load: ShareLoad by mutableStateOf(ShareLoad.Loading)
        private set

    /** The type share dialog's answer (type mode only). */
    var typeResponse: io.hiki.core.accounts.TypeShareDialogResponse? by mutableStateOf(null)
        private set

    /** Type mode: Its pages or As a template (§2 "The choice"). */
    var typeChoice: TypeShareChoice by mutableStateOf(TypeShareChoice.Pages)

    /** Type mode, stacked and compact: the first step (two choice rows) until one is chosen. */
    var typeStepChosen: Boolean by mutableStateOf(false)

    /** Type mode, As a template: what the template includes (G-SH5). */
    var templateDescription: Boolean by mutableStateOf(false)
    var templateSavedViews: Boolean by mutableStateOf(false)
    val templateDependencies = androidx.compose.runtime.mutableStateListOf<String>()

    /** As a template: the saved views that travel with the chosen Types it uses (self-contained ones only, 2026-11-24). */
    val templateViewsIncluded: List<String>
        get() = typeResponse?.templateSavedViews.orEmpty().filter { !it.usesOtherTypes && templateDependencies.containsAll(it.needs) }.map { it.name }

    /** As a template: the type's saved views that don't travel (they use other types, or Types it uses that are off). */
    val templateViewsLeftOut: Int
        get() = typeResponse?.templateSavedViews.orEmpty().size - templateViewsIncluded.size

    /**
     * Type mode, As a template, Add to workspace (§2): the caller's workspaces where they may create types; null until
     * loaded or when the server has none to offer (the control is then hidden).
     */
    var templateTargets: List<io.hiki.core.accounts.TemplateTarget>? by mutableStateOf(null)
        private set

    /** The workspace Add to workspace copies into (its menu's selection). */
    var templateTarget: io.hiki.core.accounts.TemplateTarget? by mutableStateOf(null)

    /** While the copy is being made (the button shows progress and can't be pressed twice). */
    var templateImporting: Boolean by mutableStateOf(false)
        private set
    private var tabState: ShareTab by mutableStateOf(ShareTab.People)

    /** The tab shown; setting People or Links also makes it the one "People and links" returns to. */
    var tab: ShareTab
        get() = tabState
        set(value) {
            if (value != ShareTab.Publish) lastShareTab = value
            tabState = value
        }

    /** The Publish tab (null without a publish backend, and for types). */
    val publish: SharePublishState? = publishBackend?.takeIf { typeId == null }?.let {
        SharePublishState(it, page.pageId, page.title, host, scope, now, workspaceName = { response?.members?.workspaceName })
    }

    /** The view "People and links" (split card) returns to. */
    var lastShareTab: ShareTab by mutableStateOf(ShareTab.People)
        private set

    /** Switches tabs; Publish loads its tab the first time (and is ignored without a publish backend). */
    fun selectTab(value: ShareTab) {
        if (value == ShareTab.Publish) (publish ?: return).ensureLoaded()
        tab = value
    }
    val picker = PickerState()
    var linkEditor: LinkEditorState? by mutableStateOf(null)
        private set

    /** Which way the link editor slid last (shared axis X): true into the editor, false back to the list. */
    var editorForward: Boolean by mutableStateOf(true)
        private set
    var smallDialog: ShareSmallDialog? by mutableStateOf(null)
    var openMenu: OpenMenu? by mutableStateOf(null)

    /** The Links zone's error banner ("A page can have at most 10 links"). */
    var linksError: String? by mutableStateOf(null)

    /** The dialog's clock (expiry dates, an agent's "last used 2 hours ago"). */
    internal fun nowMillis(): Long = now()

    /** The page's agents (M9.6, ui-agents.md §3): Add agent, New agent, agent rows, the Agents row. */
    val agents: ShareAgentsState = ShareAgentsState(this, scope)

    /** "Invite a new guest" (guest-accounts.md Q2, decided 2026-11-30): the invite view in the People zone. */
    val guestInvites: ShareGuestInvites = ShareGuestInvites(this, scope)

    /**
     * Page-level "May add agents" dropdowns show (accounts.md 17; the user's alternative A, 2026-11-30): with the share
     * right (`canSetAgentFlags`), where agents exist, on a page (not a type).
     */
    val agentFlagsShown: Boolean get() = response?.canSetAgentFlags == true && agents.available && typeId == null

    /** The picker's agents dropdown: [agentFlagsShown] and a person or group picked (agents and Everyone can't hold it). */
    val pickerAgentsShown: Boolean
        get() = agentFlagsShown && picker.picked.any { it.isGroup || (it.subject.kind == SubjectKinds.USER && !it.isAgent) }

    /** Each view keeps its scroll position while the dialog is open (§1.2). */
    val peopleScroll = ScrollState(0)
    val linksScroll = ScrollState(0)

    val response: ShareDialogResponse? get() = (load as? ShareLoad.Loaded)?.response
    val readOnly: Boolean get() = response?.canShare == false

    /**
     * TEMPORARY-for-review (no mockup): a caller without Full who may add their own agents here (owners add them to
     * pages they can edit, M9.4) gets the picker for agents only: the Agent button, its chips, level and Share; the
     * people field doesn't take names.
     */
    val agentsOnly: Boolean get() = readOnly && agents.canAddHere

    /** The picker (and New agent) shows: callers with Full, and [agentsOnly] callers. */
    val pickerShown: Boolean get() = !readOnly || agentsOnly
    val organizationName: String? get() = response?.organizationName

    /** A page of a personal workspace (M9.2): no "Everyone in …" row, no Admins row, its own path line. */
    val personal: Boolean get() = response?.let(::isPersonalWorkspace) == true

    /**
     * Do the picker's invite entries show (guest-accounts.md §13: the joined Invite button, the suggestions' invite
     * row)? On a page share, for callers who take names, whenever the server says either that they may invite a guest
     * from here or why not (guests off for the workspace: neither, so no entry).
     */
    val inviteEntryShown: Boolean
        get() = typeId == null && !agentsOnly && response?.let { it.mayInviteGuests || it.guestInviteRefusal != null } == true

    /** Why the invite entries are disabled (§13 item 5), or null when the caller may invite a guest from here. */
    val inviteDisabledReason: String?
        get() = if (response?.mayInviteGuests == true) null
        else guestInviteRefusalText(response?.guestInviteRefusal, response?.guestsPerMember) ?: "You can't invite guests"

    /** Opens the invite view (§13): [typed] prefills the username when it is a valid one; nothing while disabled. */
    fun openGuestInvite(typed: String = "") {
        if (!inviteEntryShown || inviteDisabledReason != null) return
        picker.resultsOpen = false
        guestInvites.open(typed)
    }

    /** Loads (or reloads) the dialog from the server; the rows refresh after every change. */
    fun load() {
        scope.launch {
            reload()
            agents.reload()
        }
    }

    private suspend fun reload() {
        if (typeId != null) {
            load = when (val call = backend.typeShareDialog(typeId)) {
                is ShareCall.Ok -> {
                    val firstLoad = typeResponse == null
                    typeResponse = call.value
                    if (firstLoad) {
                        templateDependencies.addAll(call.value.dependsOn.take(1).map { it.typeId })
                        // Both travel by default when there is something to carry (the user, 2026-11-24).
                        templateDescription = call.value.hasDescription
                        templateSavedViews = call.value.templateSavedViews.any { !it.usesOtherTypes }
                    }
                    ShareLoad.Loaded(call.value.asShareDialog())
                }
                else -> if (load is ShareLoad.Loaded && call is ShareCall.Offline) load else ShareLoad.Failed(call.failureText() ?: "")
            }
            return
        }
        load = when (val call = backend.shareDialog(page.pageId)) {
            is ShareCall.Ok -> ShareLoad.Loaded(call.value)
            else -> if (load is ShareLoad.Loaded && call is ShareCall.Offline) load else ShareLoad.Failed(call.failureText() ?: "")
        }
        if (opensOnGuestInvite && load is ShareLoad.Loaded) {
            opensOnGuestInvite = false
            openGuestInvite()
        }
    }

    /**
     * "Share: Invite a guest" (guest-accounts.md §13 item 4): once loaded, the dialog opens straight on the invite view
     * with an empty username (when the caller may invite from here; else on the picker, whose entries say why not).
     */
    var opensOnGuestInvite: Boolean = false

    // -----------------------------------------------------------------------------------------------------------------
    // Applying changes (A13: applied at once; snackbars; Undo for lowering)

    private fun setEntry(subject: SubjectRef, level: String?, propertyAccess: PropertyAccess? = null, mayAddAgents: Boolean? = null): AccessCommandBody =
        AccessCommandBody(AccessCommandKinds.SET_ENTRY, subject, pageId = page.pageId, level = level, propertyAccess = propertyAccess?.wireName, mayAddAgents = mayAddAgents)

    /**
     * A person's agents dropdown picked [on] (accounts.md 17): `setEntry` with the row's level and the flag (an inherited
     * row becomes "changed here", keeping its property access), applied at once; taking it away offers Undo.
     */
    fun setPersonAgents(row: ShareSubjectRow, on: Boolean) {
        openMenu = null
        if ((row.mayAddAgents == true) == on) return
        val inheritedOnly = row.source.inherited && !row.changedHere
        val keptAccess = if (inheritedOnly && row.hasPropertyPanel) row.shownPropertyAccess else null
        val command = setEntry(row.subject, row.level, keptAccess, mayAddAgents = on)
        val undo = listOf(if (inheritedOnly) setEntry(row.subject, null) else setEntry(row.subject, row.level, mayAddAgents = !on))
        val first = firstName(row.name)
        val message = if (on) "$first can add their agents here" else "$first can no longer add agents here"
        scope.launch { applyNow(listOf(command), message, undo.takeIf { !on }) }
    }

    /** The picker's agents dropdown picked [on]. */
    fun choosePickerAgents(on: Boolean) {
        openMenu = null
        picker.mayAddAgents = on
        picker.agentsChosen = true
    }

    /**
     * Applies [commands] as one; on success reloads and shows [message] (with Undo running [undo] when given). A
     * refusal shows its reason. Returns whether it applied.
     */
    private suspend fun applyNow(commands: List<AccessCommandBody>, message: String?, undo: List<AccessCommandBody>?): Boolean {
        val call = backend.apply(commands)
        if (call !is ShareCall.Ok) {
            reload()
            host.showSnackbar(call.failureText() ?: "")
            return false
        }
        reload()
        if (message != null) {
            val undone = host.showSnackbar(message, if (undo != null) "Undo" else null)
            if (undone && undo != null) {
                val undoCall = backend.apply(undo)
                reload()
                if (undoCall !is ShareCall.Ok) host.showSnackbar(undoCall.failureText() ?: "")
            }
        }
        return true
    }

    /** Whether a change of [subject] needs What changes first (§1.6): it takes access from more than one person. */
    private fun needsPreview(subject: SubjectRef): Boolean = subject.kind != SubjectKinds.USER && subject.kind != SubjectKinds.LINK

    /**
     * A person's (or Everyone in <organization>'s) level menu picked [level] (null: Remove, back to inherited or role).
     * Lowering one person applies at once with Undo; Everyone in <organization> and groups preview first (§1.6).
     */
    fun setPersonLevel(row: ShareSubjectRow, level: AccessLevel?, keepMenuOpen: Boolean = false) {
        // People outside the workspace keep the menu open on a level: its Properties panel follows (§1.10).
        if (!keepMenuOpen || level == null || level == AccessLevel.None) openMenu = null
        val before = levelOfWire(row.level)
        val after = level ?: row.inheritedLevel?.let(::levelOfWire) ?: AccessLevel.None
        val inheritedOnly = row.source.inherited && !row.changedHere
        // A "changed here" override of an inherited row carries the property access too (A16); own entries keep theirs.
        val keptAccess = if (inheritedOnly && level != null && row.hasPropertyPanel) row.shownPropertyAccess else null
        val command = setEntry(row.subject, level?.wire(), keptAccess)
        // The inverse: back to the own entry as it was, or no own entry if it was inherited.
        val undo = listOf(if (inheritedOnly) setEntry(row.subject, null) else setEntry(row.subject, row.level, PropertyAccess.ofWire(row.propertyAccess)))
        val name = row.name
        if (after < before && needsPreview(row.subject)) {
            openMenu = null
            openPreview(
                commands = listOf(command),
                title = "Restrict $name?",
                lede = "$name will have ${levelPhrase(after.wire())} on **${page.title}**${subpagesSuffix()}.",
                confirmLabel = "Restrict",
                successMessage = "Restricted $name",
                undo = undo,
            )
            return
        }
        val message = when {
            level == null -> "Removed $name"
            after == AccessLevel.None -> "$name has no access here"
            after > before -> "$name can now ${verbOf(after)}"
            else -> "$name can now ${verbOf(after)}"
        }
        scope.launch { applyNow(listOf(command), message, undo.takeIf { after < before || level == null }) }
    }

    /**
     * Can view / Can edit properties of a subject outside the workspace (§1.10): `setEntry` with the row's level and
     * [access] (on an inherited row: a "changed here" override with both), applied at once; the menu stays open.
     * "Anna Novak: Can edit, properties read-only", with Undo when it takes something away.
     */
    fun setPersonPropertyAccess(row: ShareSubjectRow, access: PropertyAccess) {
        val before = row.shownPropertyAccess
        if (before == access) return
        val inheritedOnly = row.source.inherited && !row.changedHere
        val command = setEntry(row.subject, row.level, access)
        val undo = listOf(if (inheritedOnly) setEntry(row.subject, null) else setEntry(row.subject, row.level, before))
        val message = "${row.name}: ${accessSummary(levelOfWire(row.level), access)}"
        scope.launch { applyNow(listOf(command), message, undo.takeIf { access < before }) }
    }

    /** Restore <level> via <page>: removes the own entry here (§1.4, `SetEntry(page, subject, null)`). */
    fun restore(row: ShareSubjectRow) {
        openMenu = null
        val inherited = row.inheritedLevel ?: return
        val lowers = levelOfWire(inherited) < levelOfWire(row.level)
        scope.launch {
            applyNow(
                listOf(setEntry(row.subject, null)),
                "${row.name}: ${levelLabel(inherited)} ${viaPhrase(row.inheritedSource, titleOf)}",
                if (lowers) listOf(setEntry(row.subject, row.level)) else null,
            )
        }
    }

    /** The members cap menu picked [cap] (null: By role). Lowering always goes through What changes (§1.4). */
    fun setMembersCap(cap: AccessLevel?) {
        openMenu = null
        val members = response?.members ?: return
        val current = members.cap?.let(::levelOfWire)
        if (cap == current) return
        val command = setEntry(SubjectRef(SubjectKinds.WORKSPACE_MEMBERS), cap?.wire())
        val undo = listOf(setEntry(SubjectRef(SubjectKinds.WORKSPACE_MEMBERS), members.cap.takeIf { !(members.source?.inherited ?: false) || members.changedHere }))
        val lowering = (cap ?: AccessLevel.Full) < (current ?: AccessLevel.Full)
        if (!lowering) {
            scope.launch { applyNow(listOf(command), "Everyone in ${members.workspaceName}: ${capLabel(cap?.wire())}", null) }
            return
        }
        val (title, lede, confirm) = when (cap) {
            AccessLevel.None -> Triple(
                "Restrict Everyone in ${members.workspaceName}?",
                "Only the people and links listed will have access to **${page.title}**${subpagesSuffix()}.",
                "Restrict",
            )
            AccessLevel.View, AccessLevel.Comment -> Triple(
                "Let members only view?",
                "Members of ${members.workspaceName} can then at most view **${page.title}**${subpagesSuffix()}.",
                "Limit",
            )
            else -> Triple(
                "Stop members from sharing?",
                "Members of ${members.workspaceName} can then at most edit **${page.title}**${subpagesSuffix()}.",
                "Limit",
            )
        }
        openPreview(listOf(command), title, lede, confirm, "Everyone in ${members.workspaceName}: ${capLabel(cap?.wire())}", undo)
    }

    private fun subpagesSuffix(): String = when (val subpages = (response?.subtreePages ?: 1) - 1) {
        in Int.MIN_VALUE..0 -> ""
        1 -> " and its subpage"
        else -> " and its $subpages subpages"
    }

    private fun verbOf(level: AccessLevel): String = when (level) {
        AccessLevel.Full -> "edit and share"
        AccessLevel.Edit -> "edit"
        AccessLevel.Comment -> "comment"
        AccessLevel.View -> "view"
        AccessLevel.None -> "not open it"
    }

    private fun openPreview(commands: List<AccessCommandBody>, title: String, lede: String, confirmLabel: String, successMessage: String, undo: List<AccessCommandBody>?) {
        val dialog = ShareSmallDialog.WhatChanges(title, lede, confirmLabel, commands, null, successMessage, undo)
        smallDialog = dialog
        scope.launch {
            when (val call = backend.preview(commands)) {
                is ShareCall.Ok -> if (smallDialog == dialog) smallDialog = dialog.copy(preview = call.value)
                else -> {
                    if (smallDialog == dialog) smallDialog = null
                    host.showSnackbar(call.failureText() ?: "")
                }
            }
        }
    }

    /**
     * Confirms the open What changes. [keepMyAccess] sends `setEntry(page, User(me), full)` first and the restriction
     * after it, as ONE `apply` call with two commands (G-SH3: no window in between).
     */
    fun confirmWhatChanges(keepMyAccess: Boolean) {
        val dialog = smallDialog as? ShareSmallDialog.WhatChanges ?: return
        val you = response?.you
        val commands = if (keepMyAccess && you != null) listOf(setEntry(SubjectRef(SubjectKinds.USER, you.userId), WireLevels.FULL)) + dialog.commands else dialog.commands
        smallDialog = null
        scope.launch { applyNow(commands, dialog.successMessage, dialog.undo?.let { undo -> if (keepMyAccess && you != null) undo + setEntry(SubjectRef(SubjectKinds.USER, you.userId), null) else undo }) }
    }

    /** A type grant command (§2): [schema] `view` / `edit` (Can change the type), [pages] the level on every page. */
    internal fun typeGrantCommand(subject: SubjectRef, schema: String, pages: String): AccessCommandBody =
        AccessCommandBody(AccessCommandKinds.SET_TYPE_GRANT, subject, typeId = typeId, schema = schema, pages = pages)

    /** Applies type grant [commands] at once with [message] (and Undo running [undo]). */
    internal fun applyTypeGrant(commands: List<AccessCommandBody>, message: String, undo: List<AccessCommandBody>?) {
        scope.launch { applyNow(commands, message, undo) }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Why (§1.5)

    /** Opens the why dialog of [subject] (null: your own row), with [title] and the [note] under the reasons. */
    fun openWhy(subject: SubjectRef?, title: String, note: String? = null) {
        val dialog = ShareSmallDialog.Why(title, subject, null, note)
        smallDialog = dialog
        scope.launch {
            when (val call = backend.explain(page.pageId, subject)) {
                is ShareCall.Ok -> if (smallDialog == dialog) smallDialog = dialog.copy(explanation = call.value)
                else -> {
                    if (smallDialog == dialog) smallDialog = null
                    host.showSnackbar(call.failureText() ?: "")
                }
            }
        }
    }

    fun closeSmallDialog() {
        smallDialog = null
    }

    // -----------------------------------------------------------------------------------------------------------------
    // The picker (§1.3)

    /** The field's text changed: clears the error and searches (debounced 150 ms; an empty query shows nothing). */
    fun onQueryChange(text: String) {
        picker.query = text
        picker.error = null
        picker.unknownName = null
        picker.searchJob?.cancel()
        if (text.isBlank()) {
            picker.results = null
            picker.resultsOpen = false
            return
        }
        // guest-accounts.md §13: an email address isn't a username, so no search; the invite row shows at once.
        if (isEmailAddress(text) && inviteEntryShown) {
            picker.results = null
            picker.resultsOpen = true
            return
        }
        picker.searchJob = scope.launch {
            delay(150)
            when (val call = backend.people(text)) {
                is ShareCall.Ok -> {
                    picker.results = call.value
                    picker.resultsOpen = true
                }
                else -> picker.error = call.failureText()
            }
        }
    }

    /** The results to show for the current query: members first (prefix), then the exact username outside. */
    fun pickerMembers(): List<PersonSummary> = picker.results?.people.orEmpty()
        .filter { it.kind != PersonKinds.USER && picker.picked.none { picked -> picked.subject.id == it.userId } }

    fun pickerOutside(): List<PersonSummary> = picker.results?.people.orEmpty()
        .filter { it.kind == PersonKinds.USER && picker.picked.none { picked -> picked.subject.id == it.userId } }

    /** The groups to offer (usable here, from the server; ui-groups.md §2.1), without those already picked. */
    fun pickerGroups(): List<io.hiki.core.accounts.GroupSummary> = picker.results?.groups.orEmpty()
        .filter { group -> picker.picked.none { picked -> picked.subject.kind == SubjectKinds.GROUP && picked.subject.id == group.id } }

    /** Picks [group] as a chip ("Engineering"); the default level becomes Can view. */
    fun pickGroup(group: io.hiki.core.accounts.GroupSummary) {
        picker.picked += PickedSubject(SubjectRef(SubjectKinds.GROUP, group.id), group.name, null, PICKED_GROUP_KIND, group.memberCount)
        afterPick()
    }

    /** The groups whose members are shown under their row (ui-groups.md §2.2). */
    val expandedGroups = androidx.compose.runtime.mutableStateListOf<String>()

    fun toggleGroup(groupId: String) {
        if (!expandedGroups.remove(groupId)) expandedGroups += groupId
    }

    /** "Open <group>" in a group's menu: set by the host when Settings can show the group (Members & Groups). */
    var onOpenGroup: ((String) -> Unit)? by mutableStateOf(null)

    /** The Publish tab's "Publishing is off" (workspace switch): set by the host when Settings can show "Allow publishing". */
    var onOpenPublishingSetting: (() -> Unit)? by mutableStateOf(null)

    /** Picks [person] as a chip; the default level follows (§1.3: Can view once a guest is picked). */
    fun pick(person: PersonSummary) {
        if (person.kind == PersonKinds.USER && picker.results?.guestsAllowed == false) {
            picker.error = "Guests are off for ${organizationName ?: response?.members?.workspaceName ?: "this workspace"}"
            return
        }
        picker.picked += PickedSubject(SubjectRef(SubjectKinds.USER, person.userId), person.name, person.username, person.kind)
        afterPick()
    }

    /** Picks "Everyone in <organization>". */
    fun pickEveryone() {
        val everyone = picker.results?.everyone ?: return
        picker.picked += PickedSubject(SubjectRef(SubjectKinds.ORG_MEMBERS, everyone.orgId), "Everyone in ${everyone.name}", null, PersonKinds.ORG_MEMBER)
        afterPick()
    }

    private fun afterPick() {
        picker.query = ""
        picker.results = null
        picker.resultsOpen = false
        picker.followDefaults()
    }

    /** Enter in the field: picks the first match, or looks up the exact username ("No account @sam.r on Ontic cloud"). */
    fun submitQuery() {
        val text = picker.query.trim()
        if (text.isEmpty()) return
        picker.searchJob?.cancel()
        scope.launch {
            val results = (backend.people(text) as? ShareCall.Ok)?.value
            picker.results = results
            val first = results?.people?.firstOrNull { picker.picked.none { picked -> picked.subject.id == it.userId } }
            when {
                first != null -> pick(first)
                results?.everyone != null -> pickEveryone()
                // guest-accounts.md Q2: someone who may invite guests from here gets "Invite as guest" instead.
                response?.mayInviteGuests == true && typeId == null && picker.picked.isEmpty() -> {
                    picker.unknownName = text.removePrefix("@")
                    picker.resultsOpen = false
                }
                else -> {
                    val why = guestInviteRefusalText(response?.guestInviteRefusal, response?.guestsPerMember)
                    picker.error = "No account @${text.removePrefix("@")} on $serverName" + (why?.let { ". $it" } ?: "")
                    picker.resultsOpen = false
                }
            }
        }
    }

    /** Backspace in the empty input removes the last chip. */
    fun removeLastPicked() {
        if (picker.query.isEmpty() && picker.picked.isNotEmpty()) unpick(picker.picked.last())
    }

    fun unpick(subject: PickedSubject) {
        picker.picked.remove(subject)
        picker.followDefaults()
    }

    fun choosePickerLevel(level: AccessLevel) {
        // With people outside the workspace picked the menu stays open: its Properties panel follows (§1.10).
        if (!picker.anyOutsideWorkspace) openMenu = null
        picker.level = level
        picker.levelChosen = true
    }

    /** The picker's Can view / Can edit properties (§1.10); the menu stays open. */
    fun choosePickerPropertyAccess(access: PropertyAccess) {
        picker.propertyAccess = access
        picker.propertyAccessChosen = true
    }

    /** The picker's agents choice for [picked]: only when chosen, and only for people and groups (missing keeps it). */
    private fun agentsFlagOf(picked: PickedSubject): Boolean? =
        picker.mayAddAgents.takeIf { picker.agentsChosen && pickerAgentsShown && (picked.isGroup || picked.subject.kind == SubjectKinds.USER) }

    /** Share: one command per picked subject, applied as one; "Shared with Mira Kovač. They'll see it in Shared with me". */
    fun sharePicked() {
        val all = picker.picked.toList()
        if (all.isEmpty()) return
        // M9.6: picked agents go through the agents call (never Full); people and groups as one apply.
        val pickedAgents = all.filter { it.isAgent }
        val picked = all.filterNot { it.isAgent }
        val level = picker.level
        if (picked.isEmpty()) {
            scope.launch {
                val failure = agents.sharePicked(pickedAgents, level)
                if (failure != null) {
                    host.showSnackbar(failure)
                    return@launch
                }
                picker.clear()
                val agentLevel = minOf(level, AccessLevel.Edit)
                host.showSnackbar(
                    if (pickedAgents.size == 1) "Shared ${page.title} with ${pickedAgents[0].name}. It can ${if (agentLevel == AccessLevel.Edit) "edit" else "read"} it through MCP now"
                    else "Shared with ${joinNames(pickedAgents.map { it.name })}. They have access now",
                )
            }
            return
        }
        val commands = picked.map { picked ->
            when {
                typeId != null -> typeGrantCommand(picked.subject, schema = "view", pages = level.wire())
                // §1.10: what the level button showed for people outside the workspace; accounts.md 17: the agents choice.
                picked.outsideWorkspace -> setEntry(picked.subject, level.wire(), picker.propertyAccess, agentsFlagOf(picked))
                else -> setEntry(picked.subject, level.wire(), mayAddAgents = agentsFlagOf(picked))
            }
        }
        val names = when (all.size) {
            1 -> all[0].name
            2 -> "${all[0].name} and ${all[1].name}"
            else -> "${all[0].name} and ${all.size - 1} others"
        }
        val groupsPicked = picked.any { it.isGroup }
        scope.launch {
            val call = backend.apply(commands)
            val agentFailure = if (call is ShareCall.Ok && pickedAgents.isNotEmpty()) agents.sharePicked(pickedAgents, level) else null
            if (agentFailure != null) {
                reload()
                host.showSnackbar(agentFailure)
            } else if (call is ShareCall.Ok) {
                picker.clear()
                reload()
                // ui-groups.md §2.1: no invitation, ever, for a group.
                host.showSnackbar(if (groupsPicked) "Shared with $names. Nobody gets an invitation; they have access now." else "Shared with $names. They'll see it in Shared with me")
            } else {
                val refusal = (call as? ShareCall.Refused)?.reason
                if (refusal == "guestsNotAllowed") picker.error = "Guests are off for ${organizationName ?: "this workspace"}" else host.showSnackbar(call.failureText() ?: "")
            }
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Links (§1.7)

    /** Create link: the editor slides in inside the Links zone (compact: the whole screen); the 11th shows the banner. */
    fun openNewLink() {
        val response = response ?: return
        val own = response.links.count { !it.inherited }
        if (own >= (response.linkRules?.maxLinksPerPage ?: StubShareBackend.MAX_LINKS)) {
            linksError = "A page can have at most ${response.linkRules?.maxLinksPerPage ?: StubShareBackend.MAX_LINKS} links"
            return
        }
        linksError = null
        editorForward = true
        tab = ShareTab.Links
        linkEditor = LinkEditorState(null, response.linkRules?.defaultAudience ?: LinkAudiences.SIGNED_IN)
    }

    /** Link settings of [link]: the editor with its current settings; the address is fetched (alternative A, G-SH1). */
    fun openLinkSettings(link: LinkSummary) {
        openMenu = null
        val response = response ?: return
        editorForward = true
        tab = ShareTab.Links
        val editor = LinkEditorState(link, response.linkRules?.defaultAudience ?: LinkAudiences.SIGNED_IN)
        linkEditor = editor
        if (link.hasAddress && !link.inherited) {
            scope.launch { (backend.linkAddress(link.linkId) as? ShareCall.Ok)?.let { editor.address = it.value.url } }
        }
    }

    /** Back from the link editor to the list (shared axis X backwards). */
    fun closeLinkEditor() {
        editorForward = false
        linkEditor = null
    }

    /** Create link (FilledTonal): validates the password, creates, then shows "Link created" with the URL on top. */
    fun createLink() {
        val editor = linkEditor ?: return
        if (!editor.validatePassword()) return
        val expiresAt = if (editor.expiresOn) expiryOf(editor) else null
        if (promptLifetimeLimit(expiresAt)) return
        val request = CreateLinkRequest(
            target = when {
                typeId == null -> LinkTargetRef(LinkTargetKinds.PAGE, page.pageId)
                typeChoice == TypeShareChoice.Template -> LinkTargetRef(LinkTargetKinds.TYPE_TEMPLATE, typeId)
                else -> LinkTargetRef(LinkTargetKinds.TYPE_PAGES, typeId)
            },
            templateOptions = if (typeId != null && typeChoice == TypeShareChoice.Template) {
                io.hiki.core.accounts.TemplateOptions(templateDescription, templateSavedViews, templateDependencies.toList())
            } else {
                null
            },
            audience = editor.audience,
            level = editor.level,
            password = editor.password.takeIf { editor.passwordOn },
            expiresAt = expiresAt,
            showPreview = editor.showPreview && editor.audience == LinkAudiences.ANYONE,
            // Only when the user changed the checkboxes: untouched, the link follows its audience's default (A16).
            propertyAccess = editor.propertyAccess.wireName.takeIf { editor.propertyAccessExplicit && typeId == null },
        )
        scope.launch {
            when (val call = backend.createLink(request)) {
                is ShareCall.Ok -> {
                    editor.createdUrl = call.value.url
                    editor.address = call.value.url
                    editor.followServer(call.value.link)
                    editor.linkId = call.value.link.linkId
                    reload()
                    host.showSnackbar("Link created")
                }
                is ShareCall.Refused -> when (call.reason) {
                    "tooManyLinks" -> {
                        linksError = refusalText(call.reason)
                        closeLinkEditor()
                    }
                    "passwordTooShort" -> editor.passwordError = refusalText(call.reason)
                    "expiryTooLate" -> lifetimeLimitRefused(call)
                    else -> host.showSnackbar(call.failureText() ?: "")
                }
                else -> host.showSnackbar(call.failureText() ?: "")
            }
        }
    }

    /**
     * As a template: a new template link's editor (Signed-in users by default, the reference's template editor). Also
     * what Create link does after Cancel or Done closed the editor.
     */
    fun openTemplateLinkEditor() {
        openNewLink()
        linkEditor?.audience = LinkAudiences.SIGNED_IN
    }

    /** Loads Add to workspace's targets once; the default is the first one other than this workspace. */
    fun loadTemplateTargets() {
        if (templateTargets != null || typeId == null) return
        scope.launch {
            val targets = (backend.templateTargets() as? ShareCall.Ok)?.value?.targets ?: return@launch
            templateTargets = targets
            if (templateTarget == null) templateTarget = targets.firstOrNull { it.workspaceId != backend.workspaceId } ?: targets.firstOrNull()
        }
    }

    /**
     * Add to workspace: copies the type (with the chosen Types it uses, its description page and self-contained saved
     * views when switched on) into [templateTarget]; a snackbar says where. Open to anyone who sees the type (2026-11-24).
     */
    fun addTemplateToWorkspace() {
        val typeId = typeId ?: return
        val target = templateTarget ?: return
        if (templateImporting) return
        templateImporting = true
        scope.launch {
            val request = io.hiki.core.accounts.TemplateImportRequest(
                target.workspaceId,
                io.hiki.core.accounts.TemplateOptions(templateDescription, templateSavedViews, templateDependencies.toList()),
            )
            val call = backend.importTypeTemplate(typeId, request)
            templateImporting = false
            when (call) {
                is ShareCall.Ok -> {
                    val created = call.value.types.firstOrNull()?.name ?: page.title
                    val others = call.value.types.size - 1
                    host.showSnackbar("Added $created${if (others > 0) " and ${typesCount(others)}" else ""} to ${call.value.workspaceName}")
                }
                ShareCall.NotFound -> host.showSnackbar("That workspace isn't available anymore")
                is ShareCall.Refused -> host.showSnackbar(
                    when (call.reason) {
                        io.hiki.core.accounts.TemplateRefusals.NEEDS_SCHEMA_EDIT -> "You can't add types to ${target.name}"
                        "overQuota" -> "${target.name} is full. Its admins can free space"
                        else -> call.failureText() ?: "Couldn't add it. Try again"
                    },
                )
                else -> host.showSnackbar(call.failureText() ?: "Couldn't add it. Try again")
            }
        }
    }

    /** The expiry the editor's choice means: now + 1, 7 or 30 days, or the picked date. */
    fun expiryOf(editor: LinkEditorState): Long? = when (val days = editor.expiry.days) {
        null -> editor.expiresAt
        else -> now() + days * 86_400_000L
    }

    /** An existing link's setting changed in the editor: applied at once (§1.7 "none for an existing link"). */
    fun updateExistingLink(request: UpdateLinkRequest, message: String? = null) {
        val editor = linkEditor ?: return
        val linkId = editor.linkId ?: return
        if (editor.createdUrl != null && editor.existing == null) return
        scope.launch {
            when (val call = backend.updateLink(linkId, request)) {
                is ShareCall.Ok -> {
                    editor.followServer(call.value)
                    reload()
                    if (message != null) host.showSnackbar(message)
                }
                is ShareCall.Refused if call.reason == "expiryTooLate" -> lifetimeLimitRefused(call)
                else -> {
                    reload()
                    host.showSnackbar(call.failureText() ?: "")
                }
            }
        }
    }

    /** The editor's audience radio picked [audience] (existing links: "Saved. People without the new audience lose access at once"). */
    fun chooseAudience(audience: String) {
        val editor = linkEditor ?: return
        if (editor.audience == audience) return
        editor.audience = audience
        if (audience != LinkAudiences.ANYONE) editor.showPreview = false
        if (!editor.creating && editor.createdUrl == null) updateExistingLink(UpdateLinkRequest(audience = audience), "Saved. People without the new audience lose access at once")
    }

    /**
     * The editor's Can view / Can edit properties changed to [access] (§1.7 section 3): the value becomes explicit and
     * stays through later audience changes; an existing link applies it at once.
     */
    fun chooseLinkPropertyAccess(access: PropertyAccess) {
        val editor = linkEditor ?: return
        editor.chosenPropertyAccess = access
        editor.propertyAccessExplicit = true
        if (!editor.creating && editor.createdUrl == null) updateExistingLink(UpdateLinkRequest(propertyAccess = access.wireName))
    }

    fun chooseLinkLevel(level: String) {
        val editor = linkEditor ?: return
        if (editor.level == level) return
        editor.level = level
        if (!editor.creating && editor.createdUrl == null) updateExistingLink(UpdateLinkRequest(level = level))
    }

    fun togglePassword(on: Boolean) {
        val editor = linkEditor ?: return
        editor.passwordOn = on
        editor.passwordError = null
        editor.repeatError = null
        if (!on) {
            editor.password = ""
            editor.repeat = ""
            if (!editor.creating && editor.createdUrl == null && editor.existing?.hasPassword == true) updateExistingLink(UpdateLinkRequest(removePassword = true), "Password removed")
        }
    }

    /** An existing link's new password, sent once both fields are valid (Enter in Repeat password). */
    fun submitPassword() {
        val editor = linkEditor ?: return
        if (editor.creating || !editor.validatePassword()) return
        updateExistingLink(UpdateLinkRequest(password = editor.password), "Password set. Holders enter it again")
    }

    fun toggleExpiry(on: Boolean) {
        val editor = linkEditor ?: return
        // An existing link can't lose its expiry on a server with a longest lifetime: the prompt offers the latest date.
        if (!on && !editor.creating && editor.createdUrl == null && promptLifetimeLimit(null)) return
        editor.expiresOn = on
        if (!editor.creating && editor.createdUrl == null) {
            if (on) updateExistingLink(UpdateLinkRequest(expiresAt = expiryOf(editor))) else updateExistingLink(UpdateLinkRequest(clearExpiry = true))
        }
    }

    fun chooseExpiry(choice: ExpiryChoice) {
        val editor = linkEditor ?: return
        val days = choice.days
        if (days != null && !editor.creating && editor.createdUrl == null && promptLifetimeLimit(now() + days * 86_400_000L)) return
        editor.expiry = choice
        if (choice == ExpiryChoice.Date) {
            editor.datePickerOpen = true
            return
        }
        editor.expiresAt = expiryOf(editor)
        if (!editor.creating && editor.createdUrl == null) updateExistingLink(UpdateLinkRequest(expiresAt = editor.expiresAt))
    }

    /** The date picker confirmed [epochMillis] (bounded by the server's longest link lifetime). */
    fun pickExpiryDate(epochMillis: Long) {
        val editor = linkEditor ?: return
        editor.datePickerOpen = false
        editor.expiry = ExpiryChoice.Date
        editor.expiresAt = epochMillis
        if (!editor.creating && editor.createdUrl == null) updateExistingLink(UpdateLinkRequest(expiresAt = epochMillis))
    }

    /** The latest date the picker allows: now + the server's longest lifetime (null: no limit). */
    fun latestExpiry(): Long? = response?.linkRules?.maxLifetimeDays?.let { now() + it * 86_400_000L }

    /**
     * Opens [ShareSmallDialog.LinkLifetimeLimit] when the server's longest lifetime (known from the dialog's link rules)
     * refuses [expiresAt] (null: no expiry). Returns whether it opened; the caller then saves nothing.
     */
    internal fun promptLifetimeLimit(expiresAt: Long?): Boolean {
        val maxDays = response?.linkRules?.maxLifetimeDays ?: return false
        val latest = now() + maxDays * 86_400_000L
        if (expiresAt != null && expiresAt <= latest) return false
        smallDialog = ShareSmallDialog.LinkLifetimeLimit(maxDays, latest)
        return true
    }

    /**
     * The server refused an expiry as too late although the dialog didn't know its limit (set since it loaded): reload
     * the rules, then the same prompt; without a limit after all, the refusal's text.
     */
    private suspend fun lifetimeLimitRefused(call: ShareCall.Refused) {
        reload()
        if (!promptLifetimeLimit(null)) host.showSnackbar(call.failureText() ?: "")
    }

    /** "Expire on <date>": the open link editor saves (or changes) its link expiring on the latest allowed date. */
    fun confirmLifetimeLimit() {
        val prompt = smallDialog as? ShareSmallDialog.LinkLifetimeLimit ?: return
        smallDialog = null
        val editor = linkEditor ?: return
        editor.expiresOn = true
        editor.expiry = ExpiryChoice.Date
        editor.expiresAt = prompt.latest
        if (editor.creating) createLink() else updateExistingLink(UpdateLinkRequest(expiresAt = prompt.latest))
    }

    fun togglePreview(on: Boolean) {
        val editor = linkEditor ?: return
        editor.showPreview = on
        if (!editor.creating && editor.createdUrl == null) updateExistingLink(UpdateLinkRequest(showPreview = on))
    }

    /** A link row's level menu (own links): Can edit / Can view, applied at once (lowering with Undo). */
    fun setLinkLevel(link: LinkSummary, level: String, keepMenuOpen: Boolean = false) {
        // Link holders are outside the workspace: the menu stays open on a level, its Properties panel follows (§1.10).
        if (!keepMenuOpen) openMenu = null
        if (link.inherited) {
            // Overriding an inherited link here writes `Link(id) → level` on this page, with its property access (A16).
            val command = setEntry(SubjectRef(SubjectKinds.LINK, link.linkId), level, link.shownPropertyAccess)
            scope.launch { applyNow(listOf(command), "${audienceShort(link.audience, organizationName)}: ${levelLabel(level)} here", listOf(setEntry(SubjectRef(SubjectKinds.LINK, link.linkId), null))) }
            return
        }
        if (level == link.level) return
        val lowering = levelOfWire(level) < levelOfWire(link.level)
        scope.launch {
            val call = backend.updateLink(link.linkId, UpdateLinkRequest(level = level))
            reload()
            if (call !is ShareCall.Ok) {
                host.showSnackbar(call.failureText() ?: "")
                return@launch
            }
            val undone = host.showSnackbar("${audienceShort(link.audience, organizationName)}: ${levelLabel(level)}", if (lowering) "Undo" else null)
            if (undone) {
                backend.updateLink(link.linkId, UpdateLinkRequest(level = link.level))
                reload()
            }
        }
    }

    /**
     * A link's Can view / Can edit properties (§1.10), applied at once; the menu stays open. Own links: `updateLink`
     * (the level is kept); an inherited link: an override here with its level here. "Anyone: Can edit, properties
     * read-only", with Undo when it takes something away.
     */
    fun setLinkPropertyAccess(link: LinkSummary, access: PropertyAccess) {
        val before = link.shownPropertyAccess
        if (before == access) return
        val message = "${audienceShort(link.audience, organizationName)}: ${accessSummary(levelOfWire(linkLevelHere(link)), access)}"
        val lowers = access < before
        if (link.inherited) {
            val subject = SubjectRef(SubjectKinds.LINK, link.linkId)
            scope.launch { applyNow(listOf(setEntry(subject, linkLevelHere(link), access)), message, listOf(setEntry(subject, linkLevelHere(link), before)).takeIf { lowers }) }
            return
        }
        scope.launch {
            val call = backend.updateLink(link.linkId, UpdateLinkRequest(propertyAccess = access.wireName))
            reload()
            if (call !is ShareCall.Ok) {
                host.showSnackbar(call.failureText() ?: "")
                return@launch
            }
            val undone = host.showSnackbar(message, if (lowers) "Undo" else null)
            if (undone) {
                backend.updateLink(link.linkId, UpdateLinkRequest(propertyAccess = before.wireName))
                reload()
            }
        }
    }

    /** Exclude from this link (`Link(id) → None` here), with Undo; Include again removes it. */
    fun setLinkExcluded(link: LinkSummary, excluded: Boolean) {
        openMenu = null
        val subject = SubjectRef(SubjectKinds.LINK, link.linkId)
        scope.launch {
            if (excluded) {
                applyNow(listOf(setEntry(subject, WireLevels.NONE)), "Excluded ${page.title} from this link", listOf(setEntry(subject, null)))
            } else {
                applyNow(listOf(setEntry(subject, null)), "Included again", null)
            }
        }
    }

    /** Copy link at any time (alternative A, G-SH1). */
    fun copyLink(link: LinkSummary) {
        openMenu = null
        scope.launch {
            when (val call = backend.linkAddress(link.linkId)) {
                is ShareCall.Ok -> {
                    host.copyText(call.value.url)
                    host.showSnackbar("Link copied")
                }
                else -> host.showSnackbar(call.failureText() ?: "")
            }
        }
    }

    /** Copy the editor's URL segment. */
    fun copyEditorAddress() {
        val url = linkEditor?.address ?: return
        host.copyText(url)
        scope.launch { host.showSnackbar("Link copied") }
    }

    /** Reset link: a new address at once, with Undo (§1.7). Undo can't bring the old address back, so it isn't offered. */
    fun resetLink(link: LinkSummary) {
        openMenu = null
        scope.launch {
            when (val call = backend.resetLink(link.linkId)) {
                is ShareCall.Ok -> {
                    linkEditor?.takeIf { it.linkId == link.linkId }?.address = call.value.url
                    reload()
                    host.showSnackbar("Link reset. The old address stopped working")
                }
                else -> host.showSnackbar(call.failureText() ?: "")
            }
        }
    }

    /** Revoke: stops working at once, with Undo (the link comes back; its anonymous sessions stay signed out). */
    fun revokeLink(link: LinkSummary) {
        openMenu = null
        if (linkEditor?.linkId == link.linkId) closeLinkEditor()
        scope.launch {
            when (val call = backend.revokeLink(link.linkId)) {
                is ShareCall.Ok -> {
                    reload()
                    if (host.showSnackbar("Link revoked", "Undo")) {
                        backend.restoreLink(link.linkId)
                        reload()
                    }
                }
                else -> host.showSnackbar(call.failureText() ?: "")
            }
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // View as (§1.8)

    /** Who View as offers: the people with access, a viewer in the workspace, each link. */
    fun viewAsOptions(): List<ViewAsOption> {
        val response = response ?: return emptyList()
        val people = response.people.filter { it.subject.kind == SubjectKinds.USER && levelOfWire(it.level) > AccessLevel.None }.map { row ->
            ViewAsOption("user:${row.subject.id}", row.name, "${if (row.guest) "Guest" else "Member"} · ${levelPhrase(row.level)}", ViewAsKind.Person)
        }
        // ui-groups.md §2.6 (G-GR3): each group, computed with the group as the only extra subject.
        val groups = response.people.filter { it.subject.kind == SubjectKinds.GROUP && it.subject.id != null && levelOfWire(it.level) > AccessLevel.None }.map { row ->
            ViewAsOption("group:${row.subject.id}", row.name, "As a member of the group", ViewAsKind.Group)
        }
        // A personal workspace has no viewers (pages only, ui-agents.md §3).
        val viewer = ViewAsOption("role:viewer", "A viewer in ${response.members.workspaceName}", "Everyone in ${response.members.workspaceName}", ViewAsKind.Workspace).takeIf { !isPersonalWorkspace(response) }
        val links = response.links.filter { !it.excludedHere }.map { link ->
            ViewAsOption(
                "link:${link.linkId}",
                audienceLong(link.audience, response.organizationName),
                listOfNotNull(levelLabel(linkLevelHere(link)), "password".takeIf { link.hasPassword }).joinToString(" · "),
                ViewAsKind.Link,
                link.audience,
            )
        }
        return people + groups + listOfNotNull(viewer) + links
    }

    /** Picks a View as subject: asks the server what they see (within the caller's visibility) and hands it to the app. */
    fun viewAs(option: ViewAsOption) {
        openMenu = null
        scope.launch {
            when (val call = backend.viewAs(page.pageId, option.subject)) {
                is ShareCall.Ok -> {
                    val levels = call.value
                    val level = levels.levels.firstOrNull { it.pageId == page.pageId }?.level ?: WireLevels.NONE
                    host.viewAs(ViewAsSession(page.pageId, if (option.kind == ViewAsKind.Person || option.kind == ViewAsKind.Group) option.name else call.value.name, level, levels))
                }
                else -> host.showSnackbar(call.failureText() ?: "")
            }
        }
    }
}

/** What a View as entry is: a person, a group (as a member of it), the workspace's viewer baseline, or a link. */
enum class ViewAsKind { Person, Group, Workspace, Link }

/** One entry of the View as menu ("Anna Novak · Guest · can view"). [subject] is the API's `user:…`, `group:…`, `role:viewer`, `link:…`. */
data class ViewAsOption(val subject: String, val name: String, val description: String, val kind: ViewAsKind, val audience: String? = null)

/** Type mode (§2): share a live view of the type's pages, or the type as a template to copy. */
enum class TypeShareChoice { Pages, Template }

/** The type dialog's answer in the shape the shared parts (picker, links, link editor) read. */
fun io.hiki.core.accounts.TypeShareDialogResponse.asShareDialog(): ShareDialogResponse = ShareDialogResponse(
    workspaceId = workspaceId,
    pageId = typeId,
    canShare = canShare,
    you = you,
    adminsLabel = you.organizationName?.let { "Admins via $it" } ?: "Owner",
    organizationName = you.organizationName,
    // The type dialog's answer names no kind: a workspace without an organization is a personal one (M9.1: one
    // server, one organization).
    workspaceKind = if (you.organizationName == null) io.hiki.core.accounts.WorkspaceKinds.PERSONAL else io.hiki.core.accounts.WorkspaceKinds.SHARED,
    members = io.hiki.core.accounts.ShareMembersRow(workspaceName = workspaceName, memberCount = 0),
    people = emptyList(),
    links = links,
    linkRules = linkRules,
    guestsAllowed = guestsAllowed,
)

/** "Who sees every Budget line": a grant's level changed (menu group "Every Budget line page"); lowering with Undo. */
fun ShareDialogState.setGrantLevel(row: io.hiki.core.accounts.TypeShareRow, level: AccessLevel) {
    openMenu = null
    val schema = if (row.canChangeType) "edit" else "view"
    val lowering = level < levelOfWire(row.pages)
    applyTypeGrant(
        listOf(typeGrantCommand(row.subject, schema, level.wire())),
        "${row.name} can now ${if (level >= AccessLevel.Edit) "edit" else "view"} every ${page.title}",
        if (lowering) listOf(typeGrantCommand(row.subject, schema, row.pages)) else null,
    )
}

/** The checkable "Can change the type" (the schema facet, §2): `SetTypeGrant(type, subject, schema = Edit, pages)`. */
fun ShareDialogState.toggleCanChangeType(row: io.hiki.core.accounts.TypeShareRow) {
    openMenu = null
    val changes = !row.canChangeType
    applyTypeGrant(
        listOf(typeGrantCommand(row.subject, if (changes) "edit" else "view", row.pages)),
        if (changes) "${row.name} can change the type" else "${row.name} can no longer change the type",
        if (!changes) listOf(typeGrantCommand(row.subject, "edit", row.pages)) else null,
    )
}

/** Remove: both facets None removes the grant, with Undo. */
fun ShareDialogState.removeGrant(row: io.hiki.core.accounts.TypeShareRow) {
    openMenu = null
    applyTypeGrant(
        listOf(typeGrantCommand(row.subject, "none", "none")),
        "Removed ${row.name}",
        listOf(typeGrantCommand(row.subject, if (row.canChangeType) "edit" else "view", row.pages)),
    )
}
