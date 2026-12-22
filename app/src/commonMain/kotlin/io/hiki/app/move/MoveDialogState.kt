package io.hiki.app.move

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Where the dialog is: the destination list, a pop-up over it, or the review (§7, "Pop-ups, then review"). */
enum class MoveStep { List, Conflict, Review }

/** One row of the review's "Saved views": [stays] strikes the headline through (a type's view that doesn't come). */
data class SavedViewRow(val view: MoveSavedView, val supporting: String, val trailing: String, val stays: Boolean)

/** Which pop-up is up (agents first, then shares). */
enum class ConflictKind { Agents, Shares }

/**
 * The Move dialog's state (hiki/docs/move-across-workspaces.md §7). [sourceDestinations] is the open workspace's list
 * (from the local tree); another workspace's list, the preview and the move go through [backend] (null: only this
 * workspace). Choosing in this workspace calls [onMoveHere] (the shell's `page.move`, as today); a finished move or
 * copy calls [onDone].
 *
 * [mode] is the action that opened it (decided 2026-11-25): **Move to…** offers this workspace and, for those who may
 * move pages out (admins, a personal workspace's owner), the others; members see the others disabled with "Use Copy
 * to…". **Copy to…** offers only the other workspaces and starts with none picked: no list until one is.
 */
@Stable
class MoveDialogState(
    private val backend: MoveBackend?,
    private val scope: CoroutineScope,
    val sourceName: String,
    val rootPageIds: List<String>,
    /** The single root's title (null for several roots). */
    val singleTitle: String?,
    private val sourceDestinations: MoveDestinations,
    private val sourceRecents: List<String>,
    private val onMoveHere: (parentId: String?) -> Unit,
    private val onDone: (MoveResult) -> Unit,
    /** Picks that can't move ("1 of 4 is skipped: …", ui-sidebar.md decision 4), shown under the headline. */
    val skipNotice: String? = null,
    /** Move to… or Copy to… (the dialog's action; Copy never targets this workspace). */
    val mode: MoveVerb = MoveVerb.Move,
) {
    val count: Int get() = rootPageIds.size

    /** The picker's content; null while loading (no backend: this workspace only, at once). */
    var targets: MoveTargets? by mutableStateOf(if (backend == null) localOnly() else null)
        private set

    /** The workspace picked in the field; null = this workspace (Copy to…: none picked yet). */
    var selected: MoveWorkspace? by mutableStateOf(null)
        private set

    private var sourceTags: Map<String, List<String>> by mutableStateOf(emptyMap())
    private var otherTree: DestinationTree? by mutableStateOf(null)

    /** Another workspace's list is loading, or failed with [listError]. */
    var listLoading: Boolean by mutableStateOf(false)
        private set
    var listError: String? by mutableStateOf(null)
        private set

    var tags: Set<String> by mutableStateOf(emptySet())
        private set
    var sort: MoveSort by mutableStateOf(MoveSort.Tree)
        private set

    var step: MoveStep by mutableStateOf(MoveStep.List)
        private set

    /** A preview or the move itself is running (the destination rows and Move are disabled). */
    var working: Boolean by mutableStateOf(false)
        private set

    var preview: MovePreview? by mutableStateOf(null)
        private set
    /** The destination picked in the other workspace (null: Top level) and its title for the review's card. */
    var destinationTitle: String by mutableStateOf("Top level")
        private set
    private var destinationId: String? = null

    var choices: MoveChoices by mutableStateOf(MoveChoices())
        private set

    /** The review's error banner (moveChanged, quota, offline, refused). */
    var error: String? by mutableStateOf(null)
        private set

    private var job: Job? = null

    val loaded: Boolean get() = targets != null

    /** The dialog's verb: Copy to… copies, Move to… moves (members can't leave this workspace with it, see [canMoveOut]). */
    val verb: MoveVerb get() = mode

    /** Copy to… with no workspace picked yet: only the field shows. */
    val awaitingWorkspace: Boolean get() = mode == MoveVerb.Copy && selected == null

    /** Move to… may leave this workspace: the server allows moving these pages out (else members copy, via Copy to…). */
    val canMoveOut: Boolean get() = targets?.verbOut == MoveVerb.Move

    /** The other workspaces the menu lists (never the open one). */
    val otherWorkspaces: List<MoveWorkspace>
        get() = targets?.let { loaded -> loaded.others.filter { it.id != loaded.source.id } }.orEmpty()

    /** Whether the menu's other workspaces can be picked: online, and for Move to… only by those who may move out. */
    val othersEnabled: Boolean get() = targets?.online == true && (mode == MoveVerb.Copy || canMoveOut)

    val title: String get() = MoveTexts.dialogTitle(verb, singleTitle, count)

    /** The workspace the field shows; null: Copy to… before a pick (the field shows its label only). */
    val shownWorkspace: MoveWorkspace?
        get() = selected ?: if (mode == MoveVerb.Copy) null else targets?.source ?: MoveWorkspace("", sourceName, personal = false, role = "")

    val conflict: ConflictKind?
        get() {
            val current = preview ?: return null
            return when {
                current.agentConflict != null && !choices.removeAgents -> ConflictKind.Agents
                current.shareConflict != null && !choices.removeShares -> ConflictKind.Shares
                else -> null
            }
        }

    fun load() {
        if (backend == null) return
        scope.launch {
            val loadedTargets = backend.moveTargets(sourceName, rootPageIds)
            sourceTags = runCatching { backend.localPageTags() }.getOrDefault(emptyMap())
            targets = loadedTargets
        }
    }

    /** The current list's pages (this workspace's or the picked one's). */
    val destinations: MoveDestinations
        get() {
            val other = selected
            if (other == null) return if (mode == MoveVerb.Copy) MoveDestinations(emptyList(), topLevel = false) else sourceDestinations.withTags(sourceTags)
            return otherTree?.let(MoveLists::destination) ?: MoveDestinations(emptyList(), topLevel = false)
        }

    val view: MoveListView
        get() = MoveLists.view(destinations, tags, sort, if (selected == null) sourceRecents else otherTree?.recentPageIds.orEmpty())

    val allTags: List<String> get() = MoveLists.allTags(destinations.pages)

    fun selectWorkspace(workspace: MoveWorkspace?) {
        val target = workspace?.takeIf { it.id != targets?.source?.id }
        if (target?.id == selected?.id) return
        // Copy to… never goes back to this workspace; Move to… leaves it only when allowed.
        if (target == null && mode == MoveVerb.Copy) return
        if (target != null && !othersEnabled) return
        job?.cancel()
        selected = target
        tags = emptySet()
        otherTree = null
        listError = null
        resetChoices()
        if (target == null || backend == null) {
            listLoading = false
            return
        }
        listLoading = true
        job = scope.launch {
            when (val call = backend.destinations(target.id)) {
                is MoveCall.Done -> otherTree = call.value
                else -> listError = MoveTexts.failureText(call, target.name)
            }
            listLoading = false
        }
    }

    fun toggleTag(tag: String) {
        tags = if (tags.any { it.equals(tag, ignoreCase = true) }) tags.filterNot { it.equals(tag, ignoreCase = true) }.toSet() else tags + tag
    }

    fun clearTags() {
        tags = emptySet()
    }

    fun chooseSort(option: MoveSort) {
        sort = option
    }

    /** A destination row (null: Top level): in this workspace it moves at once; elsewhere the preview, pop-ups, review. */
    fun choose(parentId: String?, title: String) {
        val target = selected
        if (target == null) {
            if (mode == MoveVerb.Move) onMoveHere(parentId)
            return
        }
        if (backend == null || working) return
        destinationId = parentId
        destinationTitle = title
        resetChoices()
        runPreview(target)
    }

    private fun runPreview(target: MoveWorkspace, changed: Boolean = false) {
        val api = backend ?: return
        working = true
        job = scope.launch {
            val call = api.preview(request(target))
            working = false
            when (call) {
                is MoveCall.Done -> {
                    preview = call.value
                    choices = choices.copy(
                        types = call.value.types.associate { it.typeId to (choices.types[it.typeId] ?: it.default) },
                        groups = call.value.workspaceGroups.associate { it.group.id to (choices.groups[it.group.id] ?: GroupChoice.ShareWithEachPerson) },
                        bringSavedViews = call.value.mayCopySavedViews && choices.bringSavedViews,
                    )
                    error = if (changed) MoveTexts.failureText(MoveCall.Changed, target.name) else null
                    step = if (conflict != null) MoveStep.Conflict else MoveStep.Review
                }
                else -> {
                    error = MoveTexts.failureText(call, target.name)
                    // Without a preview there is nothing to review: the list says it.
                    if (preview == null) listError = error else step = MoveStep.Review
                }
            }
        }
    }

    /** The pop-up's confirm (Remove agents / Remove shares): the next pop-up, or the review. */
    fun confirmConflict() {
        when (conflict) {
            ConflictKind.Agents -> choices = choices.copy(removeAgents = true)
            ConflictKind.Shares -> choices = choices.copy(removeShares = true)
            null -> Unit
        }
        step = if (conflict != null) MoveStep.Conflict else MoveStep.Review
    }

    /** Cancel move: back to the list, nothing changed. */
    fun cancelConflict() {
        resetChoices()
        step = MoveStep.List
    }

    /** The review's back arrow: the list again (the pop-ups' answers are forgotten). */
    fun backToList() {
        resetChoices()
        error = null
        step = MoveStep.List
    }

    fun chooseGroup(groupId: String, choice: GroupChoice) {
        choices = choices.copy(groups = choices.groups + (groupId to choice))
    }

    fun chooseType(typeId: String, choice: TypeChoice) {
        choices = choices.copy(types = choices.types + (typeId to choice))
    }

    /** "Bring copies of saved views" can be turned on: the caller may add saved views in the target. */
    val savedViewsAllowed: Boolean get() = preview?.mayCopySavedViews == true

    /** "Bring copies of saved views" is on (never without [savedViewsAllowed]). */
    val bringSavedViews: Boolean get() = savedViewsAllowed && choices.bringSavedViews

    /** The switch row: turns "Bring copies of saved views" on or off (nothing when it isn't allowed). */
    fun toggleSavedViews() {
        if (!savedViewsAllowed) return
        choices = choices.copy(bringSavedViews = !choices.bringSavedViews)
    }

    /** The current choice for [typeId] (its default until picked); null: not a type of this preview. */
    fun typeChoice(typeId: String?): TypeChoice? {
        val type = preview?.types?.firstOrNull { it.typeId == typeId } ?: return null
        return choices.types[type.typeId] ?: type.default
    }

    /** The review's "Saved views" rows (empty: the section is hidden); they follow the switch and the type choices. */
    val savedViewRows: List<SavedViewRow>
        get() = preview?.savedViews.orEmpty().map { view ->
            val typeComes = typeChoice(view.typeId) != TypeChoice.KeepAsProperties
            SavedViewRow(
                view = view,
                supporting = MoveTexts.savedViewSupporting(view),
                trailing = MoveTexts.savedViewTrailing(view, bringSavedViews, typeComes),
                stays = view.isTypeView && !(bringSavedViews && typeComes),
            )
        }

    /** The supporting text of "Bring copies of saved views". */
    val savedViewsText: String
        get() {
            val current = preview ?: return ""
            val typeViews = current.savedViews.filter { it.isTypeView }.map { view ->
                current.types.firstOrNull { it.typeId == view.typeId }.let { type -> MoveTexts.TypeView(view, typeChoice(view.typeId), type?.copyName, type?.targetTypeName) }
            }
            return MoveTexts.savedViewsText(verb, targets?.source?.name ?: sourceName, selected?.name.orEmpty(), savedViewsAllowed, bringSavedViews, typeViews)
        }

    /** The review's Move / Copy. */
    fun commit() {
        val target = selected ?: return
        val api = backend ?: return
        val plan = preview ?: return
        if (working) return
        working = true
        error = null
        job = scope.launch {
            val call = api.commit(request(target), plan.planToken, choices)
            working = false
            when (call) {
                is MoveCall.Done -> onDone(call.value)
                // 409 moveChanged: preview again and show the review with "Something changed: check again".
                MoveCall.Changed -> runPreview(target, changed = true)
                else -> error = MoveTexts.failureText(call, target.name)
            }
        }
    }

    private fun request(target: MoveWorkspace) = MoveRequest(
        sourceWorkspaceId = targets?.source?.id.orEmpty(),
        rootPageIds = rootPageIds,
        targetWorkspaceId = target.id,
        parentId = destinationId,
        verb = verb,
    )

    private fun resetChoices() {
        preview = null
        choices = MoveChoices()
    }

    private fun localOnly() = MoveTargets(MoveWorkspace("", sourceName, personal = false, role = ""), emptyList(), MoveVerb.Move)

    private fun MoveDestinations.withTags(tags: Map<String, List<String>>): MoveDestinations =
        if (tags.isEmpty()) this else copy(pages = pages.map { page -> page.copy(tags = tags[page.id] ?: page.tags) })
}
