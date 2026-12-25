package io.hiki.server.workspaces

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessEntry
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.AccessTree
import io.hiki.core.access.AgentId
import io.hiki.core.access.GroupId
import io.hiki.core.access.LinkId
import io.hiki.core.access.OrgId
import io.hiki.core.access.PropertyAccess
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.resolveAccess
import io.hiki.core.access.resolveAll
import io.hiki.core.accounts.LinkAudiences
import io.hiki.core.accounts.MoveAudienceKinds
import io.hiki.core.accounts.MoveCommitRequest
import io.hiki.core.accounts.MoveConflict
import io.hiki.core.accounts.MoveConflictKinds
import io.hiki.core.accounts.MoveDestination
import io.hiki.core.accounts.MoveDestinationRef
import io.hiki.core.accounts.MoveDestinationsResponse
import io.hiki.core.accounts.MoveErrors
import io.hiki.core.accounts.MoveGain
import io.hiki.core.accounts.MoveLimits
import io.hiki.core.accounts.MoveLoss
import io.hiki.core.accounts.MoveModes
import io.hiki.core.accounts.MoveNotes
import io.hiki.core.accounts.MovePreview
import io.hiki.core.accounts.MovePreviewRequest
import io.hiki.core.accounts.MoveRefusalReasons
import io.hiki.core.accounts.MoveResolutions
import io.hiki.core.accounts.MoveResult
import io.hiki.core.accounts.MoveSubjectSummary
import io.hiki.core.accounts.MoveTarget
import io.hiki.core.accounts.MoveTargetsResponse
import io.hiki.core.accounts.MoveUndoResult
import io.hiki.core.accounts.PageLocation
import io.hiki.core.accounts.SavedViewPlan
import io.hiki.core.accounts.SubjectKinds
import io.hiki.core.accounts.SubjectRef
import io.hiki.core.accounts.TypeChoices
import io.hiki.core.accounts.TypeOption
import io.hiki.core.accounts.TypeOutcome
import io.hiki.core.accounts.TypePlan
import io.hiki.core.accounts.WorkspaceRelations
import io.hiki.core.accounts.WorkspaceSummary
import io.hiki.core.databases.ViewKind
import io.hiki.core.databases.isDatabaseBlockText
import io.hiki.core.files.FileId
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.OperationId
import io.hiki.core.model.PageId
import io.hiki.core.model.isValidUuid
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.derivedUuid
import io.hiki.core.model.newUuidV7
import io.hiki.core.move.MoveAccessPlan
import io.hiki.core.move.MoveExport
import io.hiki.core.move.MoveSavedViewCandidate
import io.hiki.core.move.MoveSavedViewsPlan
import io.hiki.core.move.MoveViewMapping
import io.hiki.core.move.TargetSavedView
import io.hiki.core.move.moveSavedViewCandidates
import io.hiki.core.move.planMoveSavedViews
import io.hiki.core.move.MovePlacement
import io.hiki.core.move.MoveTargetFacts
import io.hiki.core.move.PlacedPage
import io.hiki.core.move.PlannedConflict
import io.hiki.core.move.TypeResolution
import io.hiki.core.move.planBroughtTypes
import io.hiki.core.move.planMoveAccess
import io.hiki.core.move.planMoveContent
import io.hiki.core.move.planRemoval
import io.hiki.core.move.planTypeResolution
import io.hiki.core.operations.Change
import io.hiki.core.operations.Operation
import io.hiki.core.operations.OperationLimits
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.TemplateBundle
import io.hiki.core.sync.PushResult
import io.hiki.server.AccessCommandResult
import io.hiki.server.AccountPrincipals
import io.hiki.server.MoveSchema
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.Actor
import io.hiki.server.crypto.sha256
import io.hiki.core.sql.SqlValue
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Moving and copying pages to another workspace of the same server (docs/move-across-workspaces.md, decisions of
 * 2026-11-24, the API in docs/move-api.md), hosted mode only.
 *
 * **How a move runs** (one at a time per server, [lock]):
 * 1. `prepared` in `accounts.db` (`workspace_moves`);
 * 2. the source freezes the subtree (`SyncService.freezePages`: other pushes and share changes on it wait), then the
 *    plan is made from the frozen state and compared with the preview's token (`moveChanged` if anything differs);
 *    `exported`;
 * 3. the import: the type definitions and the pages' rows are **the mover's own operations** pushed into the target,
 *    from a device derived from the move id, so the target's writer authorizes every change like a client push (A19);
 *    then the carried entries as the mover's access commands (`authorize`), the agents pre-authorized after core's
 *    owner check (`planMoveAccess`); `imported`;
 * 4. links re-pointed (kept) or revoked (removed);
 * 5. the source removes the subtree with the mover's own `page.delete` + `page.purge` (rows, search and departures as
 *    any purge), remembers `moved_out`, unfreezes; `done`.
 *
 * A copy is steps 3 only, with new ids and without links; its undo trashes the copy. Recovery at startup: a move that
 * didn't reach `imported` is rolled back (whatever reached the target is purged), one that did is rolled forward.
 *
 * Every answer is computed for the caller within what they may see: a workspace, page or root they can't see reads
 * 404, byte for byte as one that doesn't exist.
 */
class MoveCoordinator(
    private val accounts: Accounts,
    private val workspaces: Workspaces,
    private val quotas: StorageQuotas?,
    private val clock: Clock,
    private val log: (String) -> Unit = {},
) {
    private val lock = Mutex()
    private val locateCalls = HashMap<String, ArrayDeque<Long>>()
    private val locateGuard = Mutex()

    /** An answer of the move API: a value, a refusal with HTTP [status], or 404. */
    sealed interface Answer<out Value> {
        data class Ok<Value>(val value: Value) : Answer<Value>

        data class Refused(val status: Int, val error: String, val reason: String? = null) : Answer<Nothing>

        data object NotFound : Answer<Nothing>
    }

    /** True if [workspaceId] is in [userId]'s own workspace list (the routes' first check, before any body is read). */
    suspend fun isListed(userId: UserId, workspaceId: String): Boolean =
        workspaces.listFor(principalKeyOf(userId)).workspaces.any { it.id == workspaceId }

    // ---------------------------------------------------------------------------------------------------------------
    // The dropdown

    /** `GET /move-targets` (see [MoveTargetsResponse]). */
    suspend fun targets(userId: UserId, sourceWorkspaceId: String, rootIds: List<String>): Answer<MoveTargetsResponse> {
        val key = principalKeyOf(userId)
        val listed = workspaces.listFor(key).workspaces
        val sourceSummary = listed.firstOrNull { it.id == sourceWorkspaceId } ?: return Answer.NotFound
        val roots = parseRoots(rootIds) ?: return Answer.NotFound
        val use = workspaces.registry.withWorkspace(sourceWorkspaceId) { source ->
            val check = checkSource(source, key, roots, MoveModes.MOVE, undo = false)
            if (check is SourceCheck.Hidden) return@withWorkspace null
            val moveUnavailable = (check as? SourceCheck.Refused)?.reason
            val copyCheck = if (moveUnavailable == MoveRefusalReasons.ADMINS_ONLY_MOVE_OUT) checkSource(source, key, roots, MoveModes.COPY, undo = false) else check
            val copyUnavailable = (copyCheck as? SourceCheck.Refused)?.reason
            val tree = source.service.accessSnapshot.tree
            Triple(moveUnavailable, copyUnavailable, tree.settings.agentsAllowed)
        }
        val (moveUnavailable, copyUnavailable, sourceAgents) = (use as? WorkspaceUse.Done)?.value ?: return Answer.NotFound
        val targets = if (moveUnavailable != null && copyUnavailable != null) emptyList() else eligibleTargets(key, listed, sourceWorkspaceId)
        return Answer.Ok(
            MoveTargetsResponse(
                source = summaryTarget(sourceSummary, canCreateTopLevel = false, agentsAllowed = sourceAgents),
                targets = targets.map { (summary, facts) -> summaryTarget(summary, facts.first, facts.second) },
                moveUnavailable = moveUnavailable,
                copyUnavailable = copyUnavailable,
            ),
        )
    }

    private fun summaryTarget(summary: WorkspaceSummary, canCreateTopLevel: Boolean, agentsAllowed: Boolean) = MoveTarget(
        workspaceId = summary.id,
        name = summary.name,
        personal = isOwnPersonal(summary),
        role = if (isOwnPersonal(summary)) "owner" else summary.role,
        icon = summary.icon,
        organizationName = summary.organizationName,
        canCreateTopLevel = canCreateTopLevel,
        agentsAllowed = agentsAllowed,
    )

    private fun isOwnPersonal(summary: WorkspaceSummary): Boolean = summary.ownedByMe && summary.ownerKind == "user"

    /**
     * Decision 10: the caller's own personal workspace and organization workspaces they are a **member** of (guests
     * through a page share are left out: they couldn't type or shape the moved pages there), where they can add pages
     * somewhere. Never someone else's personal workspace, never the source.
     */
    private suspend fun eligibleTargets(key: String, listed: List<WorkspaceSummary>, sourceWorkspaceId: String): List<Pair<WorkspaceSummary, Pair<Boolean, Boolean>>> =
        listed.filter { it.id != sourceWorkspaceId && eligibleKind(it) }.mapNotNull { summary ->
            val use = workspaces.registry.withWorkspace(summary.id) { target ->
                val tree = target.service.accessSnapshot.tree
                val policy = AccessPolicy(target.principals.factsOf(key, tree.access, tree.settings), tree)
                val topLevel = policy.canCreateTopLevel
                val somewhere = topLevel || resolveAll(policy.facts, tree).let { map -> tree.pageIds().any { map.levelOf(it) >= AccessLevel.Edit && tree.descriptionOf(it) == null } }
                if (somewhere) topLevel to tree.settings.agentsAllowed else null
            }
            (use as? WorkspaceUse.Done)?.value?.let { summary to it }
        }

    private fun eligibleKind(summary: WorkspaceSummary): Boolean =
        isOwnPersonal(summary) || (summary.ownerKind == "org" && summary.relation == WorkspaceRelations.MEMBER)

    private suspend fun eligibleTarget(key: String, targetWorkspaceId: String, sourceWorkspaceId: String): WorkspaceSummary? =
        workspaces.listFor(key).workspaces.firstOrNull { it.id == targetWorkspaceId && it.id != sourceWorkspaceId && eligibleKind(it) }

    // ---------------------------------------------------------------------------------------------------------------
    // The destination list

    /** `GET /w/{target}/moves/destinations`: only for a workspace [targets] would list (else 404). */
    suspend fun destinations(userId: UserId, targetWorkspaceId: String): Answer<MoveDestinationsResponse> {
        val key = principalKeyOf(userId)
        val summary = workspaces.listFor(key).workspaces.firstOrNull { it.id == targetWorkspaceId && eligibleKind(it) } ?: return Answer.NotFound
        val use = workspaces.registry.withWorkspace(summary.id) { target ->
            val tree = target.service.accessSnapshot.tree
            val policy = AccessPolicy(target.principals.factsOf(key, tree.access, tree.settings), tree)
            val levels = resolveAll(policy.facts, tree)
            val pages = target.service.liveTreeOrder()
            val visible = pages.filter { levels.levelOf(it.id) >= AccessLevel.View }.map { it.id }.toSet()
            val tags = target.service.pageTags(visible)
            MoveDestinationsResponse(
                canCreateTopLevel = policy.canCreateTopLevel,
                pages = pages.filter { it.id in visible }.map { page ->
                    MoveDestination(
                        pageId = page.id.value,
                        parentId = page.parentId?.takeIf { it in visible }?.value,
                        title = page.title,
                        tags = tags[page.id].orEmpty(),
                        canAddSubpages = levels.levelOf(page.id) >= AccessLevel.Edit,
                    )
                },
            )
        }
        return (use as? WorkspaceUse.Done)?.value?.let { Answer.Ok(it) } ?: Answer.NotFound
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Preview and commit

    /** `POST /w/{source}/moves/preview`. */
    suspend fun preview(userId: UserId, sourceWorkspaceId: String, request: MovePreviewRequest): Answer<MovePreview> {
        val input = PlanInput(userId, sourceWorkspaceId, request.mode, request.roots, request.destination, emptyMap(), false, false, emptyMap())
        return withPlan(input, MoveLimits.UNDO_WINDOW_MILLIS) { plan -> Answer.Ok(previewOf(plan)) }
    }

    /** `POST /w/{source}/moves`. */
    suspend fun commit(userId: UserId, sourceWorkspaceId: String, request: MoveCommitRequest): Answer<MoveResult> {
        if (!lock.tryLock()) return Answer.Refused(503, MoveErrors.BUSY)
        try {
            val input = PlanInput(
                userId, sourceWorkspaceId, request.mode, request.roots, request.destination,
                request.choices.mapNotNull { choice -> subjectOf(choice.subject)?.let { it to choice.resolution } }.toMap(),
                request.removeAgents, request.removeShares, request.types.associate { TypeId(it.typeId) to it.choice },
                bringSavedViews = request.bringSavedViews,
            )
            return if (request.mode == MoveModes.COPY) runCopy(input, request.planToken) else runMove(input, request.planToken, undoOf = null)
        } finally {
            lock.unlock()
        }
    }

    private data class PlanInput(
        val userId: UserId,
        val sourceWorkspaceId: String,
        val mode: String,
        val roots: List<String>,
        val destination: MoveDestinationRef,
        val choices: Map<Subject, String>,
        val removeAgents: Boolean,
        val removeShares: Boolean,
        val typeOverrides: Map<TypeId, String>,
        /** An undo: the original parent's positions and entries instead of computed ones; no admins-only rule. */
        val undo: UndoInput? = null,
        /** The review's "Bring copies of saved views" (§3.2); without `EditSavedViews` in the target it counts as false. */
        val bringSavedViews: Boolean = true,
    )

    /**
     * [blockTexts]: the moved blocks whose text the move changed (saved views made local, views carried into the
     * target's schema), by their id in the target: (original, written). The undo puts the original back when the
     * block still reads what the move wrote.
     */
    private data class UndoInput(
        val rootPositions: Map<PageId, FractionalIndex>,
        val entries: List<AccessEntry>,
        val blockTexts: Map<BlockId, Pair<String, String>> = emptyMap(),
    )

    /** The saved-view part of a plan (§3.2): what the review lists and what the import does. */
    private class SavedViewsPart(
        val candidates: List<MoveSavedViewCandidate>,
        val typeNames: Map<TypeId, String>,
        val mayCopy: Boolean,
        val plan: MoveSavedViewsPlan,
        /** By target block id: (original text, text the move writes). */
        val rewritten: Map<BlockId, Pair<String, String>>,
        val sourcePolicy: AccessPolicy,
    )

    /** Everything a move or copy does, computed from both workspaces' current state. */
    private class Plan(
        val input: PlanInput,
        val source: OpenWorkspace,
        val target: OpenWorkspace,
        val targetSummary: WorkspaceSummary,
        val export: MoveExport,
        val placement: MovePlacement,
        val access: MoveAccessPlan,
        val resolutions: List<TypeResolution>,
        val bundle: TemplateBundle?,
        val typeChanges: List<Change>,
        val createdTypeNames: Map<TypeId, String>,
        val contentChanges: List<Change>,
        val released: Map<TypeId, List<String>>,
        val sourceEntries: List<AccessEntry>,
        val destinationTitle: String?,
        val rootTitles: List<String>,
        val renumbered: Int,
        val savedViews: SavedViewsPart,
    ) {
        /** The files this import stored in the target that weren't there: an aborted one takes them back. */
        val importedFiles = LinkedHashSet<FileId>()

        /** Every file the moved pages and their iterations show. */
        val movedFiles = LinkedHashSet<FileId>()
        val token: String by lazy { tokenOf(this) }
    }

    /**
     * Opens both workspaces, checks every need and plans. [block] runs with both leased. Refusals: 404 for anything
     * hidden or unknown; 403 `readOnly` + reason; 413 `moveTooLarge`.
     */
    private suspend fun <Value> withPlan(input: PlanInput, @Suppress("UNUSED_PARAMETER") window: Long, block: suspend (Plan) -> Answer<Value>): Answer<Value> {
        val key = principalKeyOf(input.userId)
        if (input.mode != MoveModes.MOVE && input.mode != MoveModes.COPY) return Answer.Refused(400, "invalidRequest")
        val listed = workspaces.listFor(key).workspaces
        if (listed.none { it.id == input.sourceWorkspaceId }) return Answer.NotFound
        val targetSummary = if (input.undo != null) {
            listed.firstOrNull { it.id == input.destination.workspaceId && it.id != input.sourceWorkspaceId }
        } else {
            eligibleTarget(key, input.destination.workspaceId, input.sourceWorkspaceId)
        } ?: return Answer.NotFound
        val roots = parseRoots(input.roots) ?: return Answer.NotFound
        val use = workspaces.registry.withWorkspace(input.sourceWorkspaceId) { source ->
            when (val check = checkSource(source, key, roots, input.mode, input.undo != null)) {
                SourceCheck.Hidden -> return@withWorkspace Answer.NotFound
                is SourceCheck.Refused -> return@withWorkspace Answer.Refused(403, "readOnly", check.reason)
                SourceCheck.Ok -> Unit
            }
            val inner = workspaces.registry.withWorkspace(targetSummary.id) { target ->
                when (val plan = plan(input, key, source, target, targetSummary, roots)) {
                    is Answer.Ok -> block(plan.value)
                    is Answer.Refused -> plan
                    Answer.NotFound -> Answer.NotFound
                }
            }
            (inner as? WorkspaceUse.Done)?.value ?: Answer.NotFound
        }
        return (use as? WorkspaceUse.Done)?.value ?: Answer.NotFound
    }

    private sealed interface SourceCheck {
        data object Ok : SourceCheck

        data object Hidden : SourceCheck

        data class Refused(val reason: String) : SourceCheck
    }

    /**
     * The source's needs (§4.2 and decisions 2, 3): every root visible (else hidden: 404); not trashed, not a description
     * page, not inside another root; **Full on every page of every subtree**, hidden subpages included, with the same
     * words whether a subpage is visible or not; a move out of a shared workspace (or someone else's personal one) needs
     * its Admins, unless it is the undo of the caller's own move.
     */
    private suspend fun checkSource(source: OpenWorkspace, key: String, roots: List<PageId>, mode: String, undo: Boolean): SourceCheck {
        val tree = source.service.accessSnapshot.tree
        val policy = AccessPolicy(source.principals.factsOf(key, tree.access, tree.settings), tree)
        if (policy.facts.agent != null) return SourceCheck.Hidden
        if (roots.any { !policy.canView(it) }) return SourceCheck.Hidden
        val facts = source.service.pageFacts(roots)
        if (roots.any { root -> tree.descriptionOf(root) != null || facts[root]?.second != false || ancestorsOf(tree, root).any { it in roots } }) {
            return SourceCheck.Refused(MoveRefusalReasons.NOT_MOVABLE)
        }
        if (ancestorsTrashed(source, tree, roots)) return SourceCheck.Refused(MoveRefusalReasons.NOT_MOVABLE)
        val children = childrenOf(tree)
        for (root in roots) {
            if (subtreeOf(root, children).any { policy.level(it) < AccessLevel.Full }) return SourceCheck.Refused(MoveRefusalReasons.NEEDS_FULL_ACCESS)
        }
        if (mode == MoveModes.MOVE && !undo && !policy.canAdministerWorkspace) return SourceCheck.Refused(MoveRefusalReasons.ADMINS_ONLY_MOVE_OUT)
        return SourceCheck.Ok
    }

    private suspend fun ancestorsTrashed(source: OpenWorkspace, tree: AccessTree, roots: List<PageId>): Boolean {
        val ancestors = roots.flatMap { ancestorsOf(tree, it) }.distinct()
        if (ancestors.isEmpty()) return false
        return source.service.pageFacts(ancestors).values.any { it.second }
    }

    private suspend fun plan(input: PlanInput, key: String, source: OpenWorkspace, target: OpenWorkspace, targetSummary: WorkspaceSummary, roots: List<PageId>): Answer<Plan> {
        val sourceTree = source.service.accessSnapshot.tree
        val targetTree = target.service.accessSnapshot.tree
        val mover = target.principals.factsOf(key, targetTree.access, targetTree.settings)
        val targetPolicy = AccessPolicy(mover, targetTree)
        val copy = input.mode == MoveModes.COPY

        // The destination: hidden reads 404, visible but closed "cannotAddHere".
        val parentId = input.destination.parentId?.let(::PageId)
        if (parentId != null) {
            if (!targetPolicy.canView(parentId) || targetTree.descriptionOf(parentId) != null) return Answer.NotFound
            if (target.service.pageFacts(listOf(parentId))[parentId]?.second != false) return Answer.NotFound
            if (!targetPolicy.canEdit(parentId)) return Answer.Refused(403, "readOnly", MoveRefusalReasons.CANNOT_ADD_HERE)
        } else if (!targetPolicy.canCreateTopLevel) {
            return Answer.Refused(403, "readOnly", MoveRefusalReasons.CANNOT_ADD_HERE)
        }

        val export = source.service.exportSubtrees(roots)
        if (export.pages.size > MoveLimits.MAX_PAGES || export.bytes > MoveLimits.MAX_BYTES) return Answer.Refused(413, MoveErrors.MOVE_TOO_LARGE)

        // Ids (decisions 1 and 3): the same unless they clash in the target; a copy gets new ones.
        val (pageClashes, blockClashes) = if (copy) emptySet<PageId>() to emptySet() else target.service.existingIds(export.pages.map { it.id }, export.blocks.map { it.id })
        val pageIds = export.pages.associate { page -> page.id to if (copy || page.id in pageClashes) PageId(newUuidV7()) else page.id }
        val blockIds = export.blocks.associate { block -> block.id to if (copy || block.id in blockClashes) BlockId(newUuidV7()) else block.id }
        val rootPositions = input.undo?.rootPositions?.takeIf { positions -> roots.all { it in positions } }
            ?: positionsAfter(target, parentId, input.destination.afterPageId?.let(::PageId), roots.size, targetPolicy).let { positions -> roots.zip(positions).toMap() }
        val placement = MovePlacement(parentId, rootPositions, pageIds, blockIds)

        // Access (§4): the source entries of every moved page, by their ids in the target. A copy leaves links behind.
        val sourceEntries = input.undo?.entries ?: export.pages.flatMap { page ->
            sourceTree.entries(page.id).map { (subject, level) ->
                AccessEntry(page.id, subject, level, sourceTree.propertyAccessOf(page.id, subject), sourceTree.mayAddAgentsOf(page.id, subject))
            }
        }
        val carried = sourceEntries.filter { !(copy && it.subject is Subject.Link) }.map { it.copy(pageId = pageIds[it.pageId] ?: it.pageId) }
        val placed = export.pages.map { page ->
            PlacedPage(pageIds.getValue(page.id), if (page.id in roots) parentId else page.parentId?.let { pageIds[it] ?: it })
        }
        val facts = targetFacts(source, target, targetSummary)
        val firstPass = planMoveAccess(targetTree, placed, carried, mover, facts, input.choices)
        val choices = if (input.removeAgents || input.removeShares || input.undo != null) {
            input.choices + firstPass.conflicts.filter { conflict ->
                input.undo != null ||
                    (input.removeAgents && conflict.kind in AGENT_KINDS) ||
                    (input.removeShares && conflict.kind in SHARE_KINDS)
            }.associate { it.subject to MoveResolutions.REMOVE }
        } else {
            input.choices
        }
        val access = if (choices == input.choices) firstPass else planMoveAccess(targetTree, placed, carried, mover, facts, choices)

        // Types (decision 6), closed over value types.
        val propertyIds = export.values.flatMap { row -> row.path.segments.filterIsInstance<PathSegment.Property>().map { it.propertyId } }.toSet()
        val definitions = source.service.propertyDefinitions(propertyIds)
        val used = export.usedTypeIds(definitions.mapValues { it.value.typeId })
        val closure = LinkedHashSet(used)
        var frontier: Collection<TypeId> = used
        while (frontier.isNotEmpty()) {
            frontier = frontier.flatMap { source.service.templateDependencies(it).keys }.filter { closure.add(it) }
        }
        val bundle = if (closure.isEmpty()) null else source.service.templateBundle(closure)
        val properties: Map<PropertyId, PropertyDefinition> = definitions + bundle?.types.orEmpty().flatMap { it.properties }.associateBy { it.id }
        val usedChoices = export.values.mapNotNull { (it.value as? PropertyValue.Select)?.choiceId }.toSet()
        val targetBundle = target.service.templateBundle(targetTree.typeIds())
        val resolutions = if (bundle == null) emptyList() else planTypeResolution(
            bundle, propertyIds, usedChoices, targetBundle?.types.orEmpty(), targetTree.typeIds().toSet(), targetPolicy.canCreateTypes, input.typeOverrides,
        )
        val (typeChanges, created) = if (bundle == null) emptyList<Change>() to emptyMap() else planBroughtTypes(bundle, resolutions, target.service.liveTypeNames())

        // Saved views (§3.2): copies with the same ids, or local views; every view carried into the target's ids.
        val restored = input.undo?.blockTexts.orEmpty()
        val blocks = export.blocks.map { block -> restored[block.id]?.takeIf { (_, written) -> written == block.text }?.let { (original, _) -> block.copy(text = original) } ?: block }
        val sourcePolicy = AccessPolicy(source.principals.factsOf(key, sourceTree.access, sourceTree.settings), sourceTree)
        val savedViews = planSavedViews(input, source, target, sourcePolicy, targetPolicy, blocks, bundle, resolutions, created)
        val texts = savedViews.plan.blockTexts
        val carriedExport = if (blocks == export.blocks && texts.isEmpty()) export else export.copy(blocks = blocks.map { block -> texts[block.id]?.let { block.copy(text = it) } ?: block })
        val content = planMoveContent(carriedExport, placement, resolutions.associateBy { it.typeId }, properties)
        val written = content.changes.filterIsInstance<Change.BlockCreate>().associate { it.blockId to it.text }
        val originals = export.blocks.associate { it.id to it.text }
        val rewritten = carriedExport.blocks.filter { it.text != originals[it.id] }.mapNotNull { block ->
            val targetId = placement.blockIds[block.id] ?: block.id
            written[targetId]?.let { targetId to (originals.getValue(block.id) to it) }
        }.toMap()

        val destinationTitle = parentId?.let { target.service.pageFacts(listOf(it))[it]?.first }
        val rootTitles = roots.map { root -> export.pages.firstOrNull { it.id == root }?.title.orEmpty() }
        return Answer.Ok(
            Plan(
                input, source, target, targetSummary, export, placement, access, resolutions, bundle, typeChanges, created,
                content.changes, content.released, sourceEntries, destinationTitle, rootTitles, pageClashes.size,
                SavedViewsPart(savedViews.candidates, savedViews.typeNames, savedViews.mayCopy, savedViews.plan, rewritten, sourcePolicy),
            ),
        )
    }

    /**
     * The saved views of a move (§3.2, [moveSavedViewCandidates] and [planMoveSavedViews]): the tab views of [blocks]
     * and the views of the closure's types the mover can see in the source, copied when [PlanInput.bringSavedViews] and
     * the mover may add saved views in the target, else tabs made local. Nothing is read when the move has neither
     * database blocks nor types.
     */
    private suspend fun planSavedViews(
        input: PlanInput,
        source: OpenWorkspace,
        target: OpenWorkspace,
        sourcePolicy: AccessPolicy,
        targetPolicy: AccessPolicy,
        blocks: List<io.hiki.core.model.Block>,
        bundle: TemplateBundle?,
        resolutions: List<TypeResolution>,
        created: Map<TypeId, String>,
    ): SavedViewsPart {
        val mayCopy = targetPolicy.canEditSavedViews
        val empty = MoveSavedViewsPlan(emptyMap(), emptyList(), 0, 0, 0, 0)
        if (bundle == null && blocks.none { !it.deleted && isDatabaseBlockText(it.text) }) {
            return SavedViewsPart(emptyList(), emptyMap(), mayCopy, empty, emptyMap(), sourcePolicy)
        }
        val sourceSchema = source.service.liveSchema()
        val sourceViews = source.service.savedViewRows()
        val candidates = moveSavedViewCandidates(blocks, sourceViews, sourcePolicy::canViewSavedView, sourceSchema, bundle, resolutions.map { it.typeId })
        val targetViews = if (candidates.isEmpty()) emptyMap() else target.service.savedViewRows()
        val mapping = MoveViewMapping.of(sourceSchema, target.service.liveSchema(), resolutions.associateBy { it.typeId }, bundle, created)
        val choices = resolutions.associate { it.typeId to it.choice }
        val plan = planMoveSavedViews(
            blocks, candidates, mapping,
            copy = mayCopy && input.bringSavedViews,
            typeComes = { typeId -> choices[typeId].let { it != null && it != TypeChoices.KEEP_AS_PROPERTIES } },
            target = { id ->
                val row = targetViews[id]
                when {
                    row == null -> TargetSavedView.Absent
                    row.deleted || !targetPolicy.canViewSavedView(id) -> TargetSavedView.Unusable
                    else -> TargetSavedView.Live
                }
            },
            targetMayShow = targetPolicy::canViewSavedView,
        )
        val typeNames = candidates.mapNotNull { it.typeId }.distinct().mapNotNull { id -> sourceSchema.type(id)?.let { id to it.name } }.toMap()
        return SavedViewsPart(candidates, typeNames, mayCopy, plan, emptyMap(), sourcePolicy)
    }

    /** [count] positions after [afterPageId] among [parentId]'s children (first when null or not a visible child). */
    private suspend fun positionsAfter(target: OpenWorkspace, parentId: PageId?, afterPageId: PageId?, count: Int, policy: AccessPolicy): List<FractionalIndex> {
        val children = target.service.childPositions(parentId)
        val index = afterPageId?.takeIf { policy.canView(it) }?.let { after -> children.indexOfFirst { it.first == after } } ?: -1
        val before = if (index >= 0) children[index].second else null
        val next = children.getOrNull(index + 1)?.second
        return FractionalIndex.nBetween(before, next, count)
    }

    private suspend fun targetFacts(source: OpenWorkspace, target: OpenWorkspace, targetSummary: WorkspaceSummary): MoveTargetFacts {
        val principals = target.principals as? AccountPrincipals
        val sourcePrincipals = source.principals as? AccountPrincipals
        val tree = target.service.accessSnapshot.tree
        val orgId: OrgId? = principals?.organization
        val guestsAllowed = orgId == null || accounts.organizations.organization(orgId)?.settings?.allowGuests == true
        val groups = accounts.groups.current()
        val usable = principals?.let { groups.usableIn(it.workspaceOwner, target.id, it.personalOrgGroups).map { group -> group.id }.toSet() }.orEmpty()
        val roster = accounts.links.current()
        return MoveTargetFacts(
            personal = targetSummary.ownerKind == "user",
            userAllowed = { userId -> guestsAllowed || principals?.orgRoleOf(userId)?.isMember == true },
            groupUsable = { groupId -> groupId in usable },
            groupMembers = { groupId -> groups.membersOf(groupId).toList() },
            linkAllowed = { linkId ->
                val link = roster.link(linkId)
                when (link?.audience) {
                    null -> false
                    LinkAudiences.ANYONE -> roster.publicLinksAllowed(orgId)
                    LinkAudiences.ORG_MEMBERS -> orgId != null && roster.organizationOf(link.workspaceId) == orgId
                    else -> true
                }
            },
            agentOwner = { agentId -> (sourcePrincipals ?: principals)?.agent(agentId)?.ownerUserId },
            ownerFacts = { userId -> target.principals.factsOf(principalKeyOf(userId), tree.access, tree.settings) },
            ownerMayAddAgents = { userId -> principals?.mayAddAgents(userId, tree.access) == true },
        )
    }

    // ---------------------------------------------------------------------------------------------------------------
    // The preview's words

    private suspend fun previewOf(plan: Plan): MovePreview {
        val copy = plan.input.mode == MoveModes.COPY
        val keeps = plan.access.carried.groupBy { it.subject }.map { (subject, commands) -> summaryOf(plan, subject, commands.maxOf { it.level ?: AccessLevel.None }) }
        val agents = plan.access.agents.groupBy { it.subject }.map { (subject, commands) -> summaryOf(plan, subject, commands.maxOf { it.level ?: AccessLevel.None }) }
        val conflicts = plan.access.conflicts.map { conflict ->
            MoveConflict(conflict.kind, summaryOf(plan, conflict.subject, conflict.level), conflict.reason, conflict.pageIds.size, conflict.resolutions, conflict.memberCount)
        }
        val targetTree = plan.target.service.accessSnapshot.tree
        val sourceTree = plan.source.service.accessSnapshot.tree
        val gains = if (plan.targetSummary.ownerKind == "org") listOf(MoveGain(MoveAudienceKinds.TARGET_ADMINS), MoveGain(MoveAudienceKinds.TARGET_MEMBERS)) else emptyList()
        val loses = if (copy) emptyList() else buildList {
            val members = sourceTree.access.members.size
            if (plan.source.principals.let { it as? AccountPrincipals }?.organization != null && members > 0) add(MoveLoss(MoveAudienceKinds.SOURCE_MEMBERS, members))
            val grantHolders = plan.resolutions.flatMap { sourceTree.typeGrants(it.typeId).filterValues { grant -> grant.pages > AccessLevel.None }.keys }.toSet().size
            if (grantHolders > 0) add(MoveLoss(MoveAudienceKinds.TYPE_GRANT_HOLDERS, grantHolders))
        }
        val membershipCounts = plan.export.memberships.groupingBy { it.typeId }.eachCount()
        val types = plan.resolutions.map { resolution ->
            val theirs = plan.target.service.typeNames(targetTree.typeIds()).values.firstOrNull { it.equals(resolution.name, ignoreCase = true) }
            TypePlan(
                typeId = resolution.typeId.value,
                name = resolution.name,
                icon = plan.bundle?.types?.firstOrNull { it.type.id == resolution.typeId }?.type?.icon,
                pageCount = membershipCounts[resolution.typeId] ?: 0,
                choice = resolution.defaultChoice,
                options = resolution.options.map { (choice, reason) -> TypeOption(choice, reason) },
                targetTypeName = theirs,
                copyName = plan.createdTypeNames[resolution.typeId] ?: if (theirs != null) "${resolution.name} 2" else resolution.name,
                propertyCount = plan.bundle?.types?.firstOrNull { it.type.id == resolution.typeId }?.properties?.size ?: 0,
                unmatchedProperties = resolution.unmatched,
                lossy = resolution.lossy,
            )
        }
        val notes = buildList {
            if (copy) add(MoveNotes.COPY_NEW_IDS) else {
                add(MoveNotes.LINKS_FORWARD)
                add(MoveNotes.UNDO_NOT_CTRL_Z)
            }
            if (plan.access.conflicts.any { it.kind == MoveConflictKinds.WORKSPACE_GROUP }) add(MoveNotes.GROUP_EXPANDED)
            if (plan.export.blocks.any { it.text.contains("```database") || it.text.contains("pages(") }) add(MoveNotes.DATABASE_QUERIES_RERESOLVE)
        }
        return MovePreview(
            planToken = plan.token,
            mode = plan.input.mode,
            pageCount = plan.export.pages.size,
            rootTitles = plan.rootTitles,
            targetName = plan.targetSummary.name,
            destinationTitle = plan.destinationTitle,
            agentsAllowedInTarget = targetTree.settings.agentsAllowed,
            conflicts = conflicts,
            keeps = keeps,
            agents = agents,
            gains = gains,
            loses = loses,
            types = types,
            savedViewsBecomeLocal = plan.savedViews.candidates.count { it.isTab },
            savedViews = savedViewPlansOf(plan),
            mayCopySavedViews = plan.savedViews.mayCopy,
            notes = notes,
            bytes = neededBytes(plan),
        )
    }

    /** The review's "Saved views": tab views, then type views; other pages counted among those the mover can see in the source. */
    private suspend fun savedViewPlansOf(plan: Plan): List<SavedViewPlan> {
        val part = plan.savedViews
        if (part.candidates.isEmpty()) return emptyList()
        val moved = plan.export.pageIds
        val uses = plan.source.service.savedViewPages(part.candidates.map { it.id })
        val titles = plan.export.pages.associate { it.id to it.title }
        return part.candidates.map { candidate ->
            SavedViewPlan(
                savedViewId = candidate.id.value,
                name = candidate.view.name,
                kind = if (candidate.view.kind == ViewKind.Board) "board" else "table",
                tabPages = candidate.tabPageIds.size,
                tabPageTitle = candidate.tabPageIds.firstOrNull()?.let { titles[it] },
                otherPages = uses[candidate.id].orEmpty().count { it !in moved && part.sourcePolicy.canView(it) },
                typeId = candidate.typeId?.value,
                typeName = candidate.typeId?.let { part.typeNames[it] },
            )
        }
    }

    /** A subject as the share dialog shows it to the mover (who has Full on every moved page, so sees every entry). */
    private suspend fun summaryOf(plan: Plan, subject: Subject, level: AccessLevel): MoveSubjectSummary {
        val (name, detail) = when (subject) {
            is Subject.User -> (accounts.user(subject.userId)?.shownName ?: "Unknown user") to null
            is Subject.Group -> (accounts.groups.current().group(subject.groupId)?.record?.name ?: "Group") to "Group"
            is Subject.Link -> "Link" to (accounts.links.current().link(subject.linkId)?.audience)
            is Subject.OrgMembers -> (plan.source.principals as? AccountPrincipals)?.organization?.let { "Everyone in the organization" }.orEmpty().ifEmpty { "Everyone in the organization" } to null
            Subject.WorkspaceMembers -> "Workspace members" to null
            is Subject.Agent -> {
                val record = (plan.source.principals as? AccountPrincipals)?.agent(subject.agentId)
                val owner = record?.ownerUserId?.let { accounts.user(it)?.displayName }
                (record?.name ?: "Agent") to owner?.let { "$it’s agent" }
            }
            Subject.Agents -> "Agents" to null
        }
        return MoveSubjectSummary(refOf(subject), name, detail, level.name.lowercase())
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Copy

    private suspend fun runCopy(input: PlanInput, token: String): Answer<MoveResult> = withPlan(input, 0) { plan ->
        if (plan.token != token) return@withPlan Answer.Refused(409, MoveErrors.MOVE_CHANGED)
        if (plan.access.unresolved) return@withPlan Answer.Refused(409, MoveErrors.CONFLICTS_UNRESOLVED)
        quotaRefusal(plan)?.let { return@withPlan it }
        val moveId = newUuidV7()
        val now = clock.now().toEpochMilliseconds()
        val record = recordOf(plan, moveId, undoUntil = now + MoveLimits.UNDO_WINDOW_MILLIS)
        insertRecord(moveId, plan, "prepared", record)
        val key = principalKeyOf(input.userId)
        if (!importInto(plan, moveId, key)) {
            rollbackTarget(plan.target, key, moveId, record.targetRoots.map(::PageId))
            removeMovedFiles(moveId, plan.target, plan.importedFiles, holder = null)
            setState(moveId, "aborted")
            return@withPlan Answer.Refused(409, MoveErrors.MOVE_CHANGED)
        }
        setState(moveId, "done")
        audit(plan, moveId, "page.copiedIn", plan.target.id, plan.source.id)
        Answer.Ok(resultOf(plan, moveId, record))
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Move

    /**
     * The move saga (see the class). [token] null for an undo (the plan is the reversal's, nothing to compare); [undoOf]
     * the move it reverses.
     */
    private suspend fun runMove(input: PlanInput, token: String?, undoOf: String?): Answer<MoveResult> {
        val key = principalKeyOf(input.userId)
        val roots = parseRoots(input.roots) ?: return Answer.NotFound
        val moveId = newUuidV7()
        val importDevice = deviceOf(moveId, "import")
        val sourceDevice = deviceOf(moveId, "source")
        // Freeze first, so the plan is made from a state nobody else changes until the commit.
        val frozen = LinkedHashSet<PageId>()
        val freezeUse = workspaces.registry.withWorkspace(input.sourceWorkspaceId) { source ->
            when (checkSource(source, key, roots, input.mode, input.undo != null)) {
                SourceCheck.Ok -> Unit
                else -> return@withWorkspace false
            }
            repeat(3) {
                val pages = source.service.exportSubtrees(roots).pages.map { it.id }.filter { it !in frozen }
                if (pages.isEmpty()) return@withWorkspace true
                source.service.freezePages(pages, setOf(sourceDevice))
                frozen += pages
            }
            true
        }
        if ((freezeUse as? WorkspaceUse.Done)?.value != true) {
            unfreeze(input.sourceWorkspaceId, frozen)
            return withPlan(input, 0) { Answer.Refused(409, MoveErrors.MOVE_CHANGED) }
        }
        try {
            return withPlan(input, 0) { plan ->
                if (token != null && plan.token != token) return@withPlan Answer.Refused(409, MoveErrors.MOVE_CHANGED)
                if (plan.access.unresolved) return@withPlan Answer.Refused(409, MoveErrors.CONFLICTS_UNRESOLVED)
                if (plan.export.pages.any { it.id !in frozen }) return@withPlan Answer.Refused(409, MoveErrors.MOVE_CHANGED)
                quotaRefusal(plan)?.let { return@withPlan it }
                val now = clock.now().toEpochMilliseconds()
                val record = recordOf(plan, moveId, undoUntil = now + MoveLimits.UNDO_WINDOW_MILLIS)
                insertRecord(moveId, plan, "exported", record, undoOf)
                if (!importInto(plan, moveId, key)) {
                    rollbackTarget(plan.target, key, moveId, record.targetRoots.map(::PageId))
                    removeMovedFiles(moveId, plan.target, plan.importedFiles, holder = null)
                    setState(moveId, "aborted")
                    return@withPlan Answer.Refused(409, MoveErrors.MOVE_CHANGED)
                }
                setState(moveId, "imported")
                // Links: kept ones now name the target (same token, same URL); removed ones stop working.
                val actor = Actor.Person(input.userId, null)
                val keptLinks = plan.access.carried.mapNotNull { (it.subject as? Subject.Link)?.linkId }.distinct()
                accounts.links.repoint(keptLinks, plan.source.id, plan.target.id, plan.placement.pageIds.filter { (from, to) -> from != to }.map { (from, to) -> from.value to to.value }.toMap())
                // docs/scheduler.md §2.7: reminders on the moved pages follow their chips into the target.
                var targetBlocks: Map<String, io.hiki.core.model.Block>? = null
                accounts.reminders.moved(
                    plan.source.id, plan.target.id,
                    plan.export.pages.associate { page -> page.id.value to (plan.placement.pageIds[page.id] ?: page.id).value },
                    plan.placement.blockIds.map { (from, to) -> from.value to to.value }.toMap(),
                ) { blockId ->
                    val blocks = targetBlocks ?: plan.target.service.exportSubtrees(record.targetRoots.map(::PageId)).blocks.associateBy { it.id.value }.also { targetBlocks = it }
                    io.hiki.server.scheduler.reminderDatesOf(blocks[blockId])
                }
                plan.access.removed.mapNotNull { (it.subject as? Subject.Link)?.linkId }.distinct().forEach { accounts.links.revoke(it, actor) }
                finishSource(plan.source, key, moveId, plan.export, plan.target.id, sourceDevice)
                removeMovedFiles(moveId, plan.source, plan.movedFiles, holder = plan.target)
                setState(moveId, "done")
                audit(plan, moveId, "page.movedOut", plan.source.id, plan.target.id)
                audit(plan, moveId, "page.movedIn", plan.target.id, plan.source.id)
                plan.access.removed.filter { it.subject !is Subject.Link }.forEach { entry ->
                    auditRemoved(plan, entry)
                }
                Answer.Ok(resultOf(plan, moveId, record))
            }
        } finally {
            unfreeze(input.sourceWorkspaceId, frozen)
        }
    }

    /** Step 5: the source's own removal of the moved pages (the mover's `page.delete` + `page.purge`), and `moved_out`. */
    private suspend fun finishSource(source: OpenWorkspace, key: String, moveId: String, export: MoveExport, targetId: String, device: DeviceId) {
        // `moved_out` first: the removal's access snapshot re-checks open sockets at once, and their `lost` notice names
        // the target (§2.8) only if the row is already there. It is read only for pages that are gone here.
        val now = clock.now().toEpochMilliseconds()
        source.service.runOnWriter { executor ->
            for (page in export.pages) {
                executor.executeBlocking(MoveSchema.UPSERT_MOVED_OUT, listOf(SqlValue.Text(page.id.value), SqlValue.Text(moveId), SqlValue.Text(targetId), SqlValue.Integer(now)))
            }
            executor.executeBlocking(MoveSchema.PRUNE_MOVED_OUT, listOf(SqlValue.Integer(now - MoveSchema.KEEP_MILLIS)))
        }
        val (trash, purges) = planRemoval(export)
        val operations = listOf(trash) + purges.chunked(OperationLimits.MAX_CHANGES_PER_OPERATION)
        if (!pushAll(source, key, moveId, "source", device, operations)) log("move $moveId: the source refused its removal; recovery retries it")
    }

    private suspend fun unfreeze(workspaceId: String, pages: Collection<PageId>) {
        if (pages.isEmpty()) return
        workspaces.registry.withWorkspace(workspaceId) { it.service.unfreezePages(pages) }
    }

    /** Step 3: the types, the rows, then the entries; false (nothing more done) on the first refusal. */
    private suspend fun importInto(plan: Plan, moveId: String, key: String): Boolean {
        val device = deviceOf(moveId, "import")
        // Files (docs/files.md §4): those the pages show come along first (same ids), so the pages never arrive pointing
        // at nothing. The source keeps its copy until the move went through ([removeMovedFiles]).
        val firstPageOf = HashMap<FileId, PageId>()
        for (block in plan.export.blocks) for (id in io.hiki.core.files.FileReferences.idsIn(block.text)) if (id !in firstPageOf) firstPageOf[id] = block.pageId
        for (id in referencedFiles(plan.export)) importFile(plan, key, id, firstPageOf[id])
        // Types, then the saved views (their fields name the types; the blocks' tabs name them), then the pages.
        val chunks = (plan.typeChanges + plan.savedViews.plan.changes + plan.contentChanges).chunked(OperationLimits.MAX_CHANGES_PER_OPERATION)
        if (!pushAll(plan.target, key, moveId, "import", device, chunks)) return false
        // docs/comments.md §4.2: the pages' comment threads come along, as the server's own operations (they keep their
        // authors and times, which the mover couldn't write).
        val comments = io.hiki.core.move.planMoveComments(plan.export, plan.placement).chunked(OperationLimits.MAX_CHANGES_PER_OPERATION)
        if (!pushComments(plan.target, moveId, comments)) return false
        // docs/iterations.md §14: the pages' iterations come along with their snapshots.
        pushIterations(plan, moveId, key)
        if (plan.access.carried.isNotEmpty() && workspaces.applyAccessCommands(plan.target, key, plan.access.carried) != AccessCommandResult.Applied) return false
        for (agent in plan.access.agents) {
            if (workspaces.applyAgentGrant(plan.target, key, agent) != AccessCommandResult.Applied) return false
        }
        return true
    }

    /**
     * Copies file [id] into the target, one at a time (up to 20 MB each). A move keeps the uploader, a copy is the
     * copier's. Its page there is the one it was uploaded on if that moved too, else [shownOn] (both source ids).
     */
    private suspend fun importFile(plan: Plan, key: String, id: FileId, shownOn: PageId?) {
        plan.movedFiles += id
        val pageIds = plan.placement.pageIds
        plan.importedFiles += filesOf(plan.target).import(
            filesOf(plan.source).export(listOf(id)), copiedBy = if (plan.input.mode == MoveModes.COPY) key else null,
        ) { file -> file.homePageId?.let { pageIds[it] } ?: shownOn?.let { pageIds[it] } ?: pageIds.values.first() }
    }

    private fun filesOf(workspace: OpenWorkspace) = io.hiki.server.files.FileStore(workspace.service) { clock.now().toEpochMilliseconds() }

    /** Drops [ids] from [from] where nothing there names them any more, once [holder] (null: anybody) stores them too. */
    private suspend fun removeMovedFiles(moveId: String, from: OpenWorkspace, ids: Collection<FileId>, holder: OpenWorkspace?) {
        try {
            val held = if (holder == null) ids else filesOf(holder).filesOf(ids).filter { (file, _) -> file.isReady || file.isDeleted }.map { (file, _) -> file.id }
            filesOf(from).removeMoved(held)
        } catch (failure: kotlinx.coroutines.CancellationException) {
            throw failure
        } catch (failure: Exception) {
            log("move $moveId: files left behind in ${from.id} couldn't be removed")
        }
    }

    /**
     * The moved pages' live iterations, oldest first, as the target's system saves carrying their snapshots (rewritten
     * to the target's ids), original times, authors, Keep and "Moved from *source*". A move keeps the iterations' ids;
     * a copy derives new ones. The source's copies go with its pages (purge releases their objects). An iteration the
     * target refuses is logged, never a reason to undo the move.
     */
    private suspend fun pushIterations(plan: Plan, moveId: String, key: String) {
        val pageIds = plan.export.pages.map { it.id }
        val moved = plan.source.service.readState { view, executor ->
            val store = io.hiki.server.iterations.IterationStore(executor)
            pageIds.flatMap { pageId -> view.pageIterationsOfPage(pageId).filter { !it.deleted && it.captured } }
                .sortedWith(compareBy<io.hiki.core.model.PageIterationRow> { it.atSequence }.thenBy { it.createdAt })
                .mapNotNull { row -> store.snapshot(row)?.let { row to it } }
        }
        if (moved.isEmpty()) return
        // Files only old iterations still show come along too (the pages' own were copied first).
        val extraFiles = moved.flatMapTo(LinkedHashSet()) { (_, snapshot) -> snapshot.blocks.flatMap { io.hiki.core.files.FileReferences.idsIn(it.text) } } - referencedFiles(plan.export)
        if (extraFiles.isNotEmpty()) {
            for (id in extraFiles) {
                val shownOn = moved.first { (_, snapshot) -> snapshot.blocks.any { io.hiki.core.files.FileReferences.references(it.text, id) } }.first.pageId
                try {
                    importFile(plan, key, id, shownOn)
                } catch (failure: kotlinx.coroutines.CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    log("move $moveId: an iteration's file couldn't be copied")
                }
            }
        }
        val copy = plan.input.mode != io.hiki.core.accounts.MoveModes.MOVE
        val sourceName = accounts.workspaces.registered(plan.source.id)?.name ?: ""
        val ids = moved.associate { (row, _) ->
            row.id to if (copy) io.hiki.core.iterations.IterationId(derivedUuid("hiki-move|$moveId|iteration|${row.id.value}")) else row.id
        }
        val now = clock.now().toEpochMilliseconds()
        for ((row, snapshot) in moved) {
            val id = ids.getValue(row.id)
            val remapped = io.hiki.core.iterations.IterationMove.remap(snapshot, plan.placement.pageIds, plan.placement.blockIds)
            val save = Change.PageSaveIteration(
                pageId = plan.placement.pageIds[row.pageId] ?: row.pageId, iterationId = id, message = row.message, author = row.author,
                iterationKind = row.kind, body = row.body, restoredFrom = row.restoredFrom?.let { ids[it] ?: it },
                importedAt = row.createdAt, movedFrom = sourceName.ifBlank { null }, keep = row.keep,
            )
            plan.target.service.stageIterationImport(id, remapped)
            val pushed = io.hiki.server.iterations.IterationSystemWrites.push(plan.target.service, plan.target.id, "move|$moveId", listOf(save), now)
            plan.target.service.stageIterationImport(id, null)
            if (pushed != io.hiki.server.iterations.IterationSystemWrites.Outcome.Applied) log("move $moveId: iteration ${row.id.value} refused in the target")
        }
    }

    /** Pushes the moved comments ([chunks]) as the target's system operations, with ids derived from the move. */
    private suspend fun pushComments(workspace: OpenWorkspace, moveId: String, chunks: List<List<Change>>): Boolean {
        if (chunks.isEmpty()) return true
        val service = workspace.service
        val device = deviceOf(moveId, "comments")
        val createdAt = Instant.fromEpochMilliseconds(clock.now().toEpochMilliseconds())
        var sequence = service.lastDeviceSequence(device) + 1
        for ((index, chunk) in chunks.withIndex()) {
            val operation = Operation(
                operationId = OperationId(derivedUuid("hiki-move|$moveId|comments|$index")),
                deviceId = device,
                deviceSequence = sequence,
                createdAt = createdAt,
                changes = chunk,
            )
            when (val result = service.pushAsSystem(listOf(operation)).single()) {
                PushResult.Accepted, PushResult.Duplicate -> sequence++
                is PushResult.Rejected -> {
                    // The pages arrived; a comment that can't be recreated is logged, never a reason to undo the move.
                    log("move $moveId comments: operation $index refused ${result.reason}")
                    sequence++
                }
                is PushResult.OutOfOrder -> {
                    log("move $moveId comments: out of order")
                    return false
                }
            }
        }
        return true
    }

    /** Pushes [chunks] as [key]'s operations from [device] with ids derived from the move: a repeat is a duplicate. */
    private suspend fun pushAll(workspace: OpenWorkspace, key: String, moveId: String, stage: String, device: DeviceId, chunks: List<List<Change>>): Boolean {
        val service = workspace.service
        val createdAt = Instant.fromEpochMilliseconds(clock.now().toEpochMilliseconds())
        var sequence = service.lastDeviceSequence(device) + 1
        for ((index, chunk) in chunks.withIndex()) {
            if (chunk.isEmpty()) continue
            val operation = Operation(
                operationId = OperationId(derivedUuid("hiki-move|$moveId|$stage|$index")),
                deviceId = device,
                deviceSequence = sequence,
                createdAt = createdAt,
                changes = chunk,
            )
            when (val result = service.push(listOf(operation), key).single()) {
                PushResult.Accepted, PushResult.Duplicate -> sequence++
                is PushResult.Rejected -> {
                    log("move $moveId $stage: operation $index refused ${result.reason}")
                    return false
                }
                is PushResult.OutOfOrder -> {
                    sequence = result.expectedDeviceSequence
                    return pushAll(workspace, key, moveId, stage, device, chunks.drop(index))
                }
            }
        }
        return true
    }

    /** Takes back whatever an aborted import put into the target: its roots go to the trash and are purged. */
    private suspend fun rollbackTarget(target: OpenWorkspace, key: String, moveId: String, roots: List<PageId>) {
        val existing = target.service.pageFacts(roots).keys.toList()
        if (existing.isEmpty()) return
        val export = target.service.exportSubtrees(existing)
        val (trash, purges) = planRemoval(export)
        val pushed = pushAll(target, key, moveId, "rollback", deviceOf(moveId, "rollback"), listOf(trash) + purges.chunked(OperationLimits.MAX_CHANGES_PER_OPERATION))
        if (!pushed) log("move $moveId: rollback in the target was refused; ${existing.size} roots stay there")
    }

    private suspend fun quotaRefusal(plan: Plan): Answer.Refused? {
        val quotas = quotas ?: return null
        val quota = quotas.effectiveQuotaOf(plan.target.id)
        if (quota <= 0L) return null
        val usage = quotas.usageOf(plan.target.service)
        val needed = neededBytes(plan)
        return if (usage + needed > quota) Answer.Refused(413, MoveErrors.QUOTA_EXCEEDED, (usage + needed - quota).toString()) else null
    }

    /**
     * What the move adds to the target's storage: the pages, their files at original size (docs/files.md §4) and
     * their iterations (docs/iterations.md §14). The preview's `bytes` and the commit's quota check both use this.
     */
    private suspend fun neededBytes(plan: Plan): Long {
        val fileIds = referencedFiles(plan.export)
        val fileBytes = if (fileIds.isEmpty()) 0L else {
            filesOf(plan.source).filesOf(fileIds).sumOf { (file, _) -> if (file.isReady) file.byteSize else 0L }
        }
        return plan.export.bytes + fileBytes + iterationBytes(plan)
    }

    /** The stored bytes of the moving pages' live iterations (docs/iterations.md §14: they come along). */
    private suspend fun iterationBytes(plan: Plan): Long = plan.source.service.readState { view, _ ->
        plan.export.pages.sumOf { page -> view.pageIterationsOfPage(page.id).filter { !it.deleted && it.captured }.sumOf { it.uniqueBytes } }
    }

    /** Every file the exported blocks reference (`hiki:file/…`), trashed blocks included. */
    private fun referencedFiles(export: MoveExport): Set<FileId> =
        export.blocks.flatMapTo(LinkedHashSet()) { io.hiki.core.files.FileReferences.idsIn(it.text) }

    private fun resultOf(plan: Plan, moveId: String, record: MoveRecord) = MoveResult(
        moveId = moveId,
        mode = plan.input.mode,
        targetWorkspaceId = plan.target.id,
        targetWorkspaceName = plan.targetSummary.name,
        rootIds = record.targetRoots,
        pageCount = plan.export.pages.size,
        types = plan.resolutions.map { resolution ->
            TypeOutcome(
                typeId = resolution.typeId.value,
                name = resolution.name,
                outcome = resolution.choice,
                targetTypeId = resolution.targetTypeId?.value,
                targetTypeName = resolution.targetTypeName ?: plan.createdTypeNames[resolution.typeId] ?: if (resolution.choice == TypeChoices.BRING_COPY) resolution.name else null,
                releasedProperties = plan.released[resolution.typeId].orEmpty(),
            )
        },
        removed = plan.access.removed.groupingBy { kindOfRemoved(it) }.eachCount(),
        renumberedPages = plan.renumbered,
        undoUntil = record.undoUntil,
        savedViewsCopied = plan.savedViews.plan.copied,
        savedViewsMadeLocal = plan.savedViews.plan.madeLocal,
    )

    private fun kindOfRemoved(entry: AccessEntry): String = when (entry.subject) {
        is Subject.Agent -> MoveConflictKinds.AGENT
        Subject.Agents -> MoveConflictKinds.AGENTS_ROW
        is Subject.Link -> MoveConflictKinds.LINK
        Subject.WorkspaceMembers -> MoveConflictKinds.MEMBERS_CAP
        is Subject.Group -> MoveConflictKinds.WORKSPACE_GROUP
        else -> MoveConflictKinds.CANNOT_SHARE
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Undo

    /** `POST /moves/{id}/undo` (see [MoveUndoResult]). */
    suspend fun undo(userId: UserId, moveId: String): Answer<MoveUndoResult> {
        val row = loadRecord(moveId) ?: return Answer.NotFound
        if (row.actor != userId.value || row.state != "done") return Answer.NotFound
        val record = row.record
        if (clock.now().toEpochMilliseconds() > (record.undoUntil ?: 0L)) return Answer.Refused(409, MoveErrors.UNDO_EXPIRED)
        if (!lock.tryLock()) return Answer.Refused(503, MoveErrors.BUSY)
        try {
            val key = principalKeyOf(userId)
            if (row.mode == MoveModes.COPY) {
                val use = workspaces.registry.withWorkspace(row.targetId) { target ->
                    val roots = record.targetRoots.map(::PageId)
                    val ok = pushAll(target, key, moveId, "undo", deviceOf(moveId, "undo"), listOf(roots.map { Change.PageDelete(it) }))
                    if (ok) Answer.Ok(MoveUndoResult(row.sourceId, record.roots, restored = 0)) else Answer.Refused(409, MoveErrors.UNDO_EXPIRED)
                }
                val answer = (use as? WorkspaceUse.Done)?.value ?: Answer.NotFound
                if (answer is Answer.Ok) setState(moveId, "undone")
                return answer
            }
            // A move goes back as a move: the reversal of the caller's own action (no admins-only rule), to the old
            // parent and positions, with the original entries; whatever can't be set any more isn't restored.
            val reverseIds = record.pageIds.entries.associate { (from, to) -> PageId(to) to PageId(from) }
            val entries = record.entries.mapNotNull { stored ->
                val subject = subjectOf(SubjectRef(stored.kind, stored.id)) ?: return@mapNotNull null
                val pageId = PageId(record.pageIds[stored.pageId] ?: stored.pageId)
                AccessEntry(pageId, subject, AccessLevel.valueOf(stored.level), stored.propertyAccess?.let { PropertyAccess.ofWire(it) }, stored.mayAddAgents)
            }
            val input = PlanInput(
                userId, row.targetId, MoveModes.MOVE, record.targetRoots,
                MoveDestinationRef(row.sourceId, record.parentId), emptyMap(), removeAgents = true, removeShares = true, typeOverrides = emptyMap(),
                undo = UndoInput(
                    record.rootPositions.entries.associate { (root, position) -> PageId(record.pageIds[root] ?: root) to FractionalIndex(position) },
                    entries,
                    record.blockTexts.entries.associate { (blockId, texts) -> BlockId(blockId) to (texts.original to texts.written) },
                ),
            )
            return when (val answer = runMove(input, token = null, undoOf = moveId)) {
                is Answer.Ok -> {
                    setState(moveId, "undone")
                    // Links the move revoked come back (the move's own removal, within the window).
                    record.removedLinks.forEach { accounts.links.restore(LinkId(it), Actor.Person(userId, null)) }
                    val notRestored = answer.value.removed.values.sum()
                    Answer.Ok(MoveUndoResult(row.sourceId, answer.value.rootIds.map { reverseIds[PageId(it)]?.value ?: it }, restored = record.entries.size - notRestored, notRestored = notRestored))
                }
                is Answer.Refused -> if (answer.error == MoveErrors.BUSY) answer else Answer.Refused(409, MoveErrors.UNDO_EXPIRED)
                Answer.NotFound -> Answer.Refused(409, MoveErrors.UNDO_EXPIRED)
            }
        } finally {
            lock.unlock()
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Link forwarding

    /**
     * `GET /pages/{id}/location`: the caller's workspace where they can view [pageId] (the one it moved to first), else
     * null, the same for hidden and missing. At most [LOCATE_PER_MINUTE] calls a minute per user (null beyond).
     */
    suspend fun location(userId: UserId, pageId: PageId): PageLocation? {
        if (!admitLocate(userId)) return null
        val key = principalKeyOf(userId)
        val listed = workspaces.listFor(key).workspaces
        for (summary in listed) {
            val use = workspaces.registry.withWorkspace(summary.id) { open ->
                val tree = open.service.accessSnapshot.tree
                if (!tree.exists(pageId) || tree.descriptionOf(pageId) != null) return@withWorkspace false
                resolveAccess(open.principals.factsOf(key, tree.access, tree.settings), pageId, tree) >= AccessLevel.View
            }
            if ((use as? WorkspaceUse.Done)?.value == true) return PageLocation(summary.id, summary.name)
        }
        return null
    }

    private suspend fun admitLocate(userId: UserId): Boolean {
        val now = clock.now().toEpochMilliseconds()
        locateGuard.lock()
        try {
            val calls = locateCalls.getOrPut(userId.value) { ArrayDeque() }
            while (calls.isNotEmpty() && calls.first() < now - 60_000) calls.removeFirst()
            if (calls.size >= LOCATE_PER_MINUTE) return false
            calls.addLast(now)
            return true
        } finally {
            locateGuard.unlock()
        }
    }

    /**
     * The `moved` rejection's detail (§2.6): the target workspace of [pageId], which left [sourceWorkspaceId], **only**
     * if [userId] can view it there now; null otherwise (the push keeps its plain `notFound`).
     */
    suspend fun movedTargetFor(userId: UserId, sourceWorkspaceId: String, pageId: PageId): String? {
        val moved = workspaces.registry.withWorkspace(sourceWorkspaceId) { it.service.movedOut(pageId) }
        val (targetId, _) = (moved as? WorkspaceUse.Done)?.value ?: return null
        val key = principalKeyOf(userId)
        if (workspaces.listFor(key).workspaces.none { it.id == targetId }) return null
        val visible = workspaces.registry.withWorkspace(targetId) { open ->
            val tree = open.service.accessSnapshot.tree
            tree.exists(pageId) && resolveAccess(open.principals.factsOf(key, tree.access, tree.settings), pageId, tree) >= AccessLevel.View
        }
        return targetId.takeIf { (visible as? WorkspaceUse.Done)?.value == true }
    }

    /** [movedTargetFor] for a socket's principal: only a signed-in user's key (`u:<id>`) can get a target. */
    suspend fun movedTargetForPrincipal(principalKey: String, sourceWorkspaceId: String, pageId: String): String? {
        val userId = principalKey.removePrefix("u:").takeIf { principalKey.startsWith("u:") && isValidUuid(it) } ?: return null
        if (!isValidUuid(pageId)) return null
        return movedTargetFor(UserId(userId), sourceWorkspaceId, PageId(pageId))
    }

    /**
     * The feed's `remove` targets (§2.5): of [moved] (page id → target, from the source's `moved_out`), those [userId]
     * can view in their target now. One open per target workspace.
     */
    suspend fun movedTargetsFor(userId: UserId, moved: Map<String, String>): Map<String, String> {
        if (moved.isEmpty()) return emptyMap()
        val key = principalKeyOf(userId)
        val listed = workspaces.listFor(key).workspaces.map { it.id }.toSet()
        val result = HashMap<String, String>()
        for ((targetId, pages) in moved.entries.groupBy({ it.value }, { it.key })) {
            if (targetId !in listed) continue
            val visible = workspaces.registry.withWorkspace(targetId) { open ->
                val tree = open.service.accessSnapshot.tree
                val facts = open.principals.factsOf(key, tree.access, tree.settings)
                pages.filter { page -> PageId(page).let { tree.exists(it) && resolveAccess(facts, it, tree) >= AccessLevel.View } }
            }
            (visible as? WorkspaceUse.Done)?.value?.forEach { result[it] = targetId }
        }
        return result
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Recovery

    /**
     * Startup (beside `reconcileAll`): a move that didn't reach `imported` is rolled back (what reached the target is
     * purged), one that did is rolled forward (the source's removal again; its operations are duplicates if they went
     * in). Never leaves a page frozen (the freeze is in memory) or lost.
     */
    suspend fun recover() {
        val pending = accounts.database.transaction {
            query("SELECT id FROM workspace_moves WHERE state IN ('prepared', 'exported', 'imported')") { it.text(0) }
        }
        for (moveId in pending) {
            val row = loadRecord(moveId) ?: continue
            val key = principalKeyOf(UserId(row.actor))
            if (row.state == "imported") {
                val pages = row.record.pageIds.keys.map(::PageId)
                // What moved: the target's files whose page came with it.
                val movedFiles = ((workspaces.registry.withWorkspace(row.targetId) { target -> filesOf(target).homedOn(row.record.pageIds.values.map(::PageId)) }) as? WorkspaceUse.Done)?.value.orEmpty()
                workspaces.registry.withWorkspace(row.sourceId) { source ->
                    val existing = source.service.pageFacts(pages).keys
                    if (existing.isNotEmpty()) {
                        val export = source.service.exportSubtrees(row.record.roots.map(::PageId).filter { it in existing })
                        finishSource(source, key, moveId, export, row.targetId, deviceOf(moveId, "source"))
                    }
                    workspaces.registry.withWorkspace(row.targetId) { target -> removeMovedFiles(moveId, source, movedFiles, holder = target) }
                }
                setState(moveId, "done")
                log("move $moveId rolled forward")
            } else {
                workspaces.registry.withWorkspace(row.targetId) { target ->
                    rollbackTarget(target, key, moveId, row.record.targetRoots.map(::PageId))
                    removeMovedFiles(moveId, target, filesOf(target).homedOn(row.record.pageIds.values.map(::PageId)), holder = null)
                }
                setState(moveId, "aborted")
                log("move $moveId rolled back")
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // The record (accounts.db `workspace_moves`)

    @Serializable
    internal data class StoredEntry(
        val pageId: String,
        val kind: String,
        val id: String? = null,
        val level: String,
        val propertyAccess: String? = null,
        /** Page-level "May add agents" (accounts.md 17, 2026-11-30); absent in records written before it. */
        val mayAddAgents: Boolean = false,
    )

    @Serializable
    internal data class MoveRecord(
        val roots: List<String>,
        /** Source id → target id of every moved page. */
        val pageIds: Map<String, String>,
        val targetRoots: List<String>,
        val parentId: String? = null,
        val rootPositions: Map<String, String> = emptyMap(),
        val entries: List<StoredEntry> = emptyList(),
        val removedLinks: List<String> = emptyList(),
        val undoUntil: Long? = null,
        /** Target block id → the block's text before the move and the text the move wrote (§3.2; the undo restores it). */
        val blockTexts: Map<String, StoredBlockText> = emptyMap(),
    )

    @Serializable
    internal data class StoredBlockText(val original: String, val written: String)

    private class RecordRow(val id: String, val sourceId: String, val targetId: String, val mode: String, val actor: String, val state: String, val record: MoveRecord)

    private fun recordOf(plan: Plan, moveId: String, undoUntil: Long): MoveRecord {
        val roots = parseRoots(plan.input.roots).orEmpty()
        val sourceParents = plan.export.pages.associate { it.id to it }
        return MoveRecord(
            roots = roots.map { it.value },
            pageIds = plan.placement.pageIds.entries.associate { (from, to) -> from.value to to.value },
            targetRoots = roots.map { (plan.placement.pageIds[it] ?: it).value },
            parentId = roots.firstOrNull()?.let { sourceParents[it]?.parentId?.value },
            rootPositions = roots.mapNotNull { root -> sourceParents[root]?.let { root.value to it.position.key } }.toMap(),
            entries = plan.sourceEntries.map { entry ->
                val ref = refOf(entry.subject)
                StoredEntry(entry.pageId.value, ref.kind, ref.id, entry.level.name, entry.propertyAccess?.wireName, entry.mayAddAgents)
            },
            removedLinks = plan.access.removed.mapNotNull { (it.subject as? Subject.Link)?.linkId?.value },
            undoUntil = undoUntil,
            blockTexts = plan.savedViews.rewritten.entries.associate { (blockId, texts) -> blockId.value to StoredBlockText(texts.first, texts.second) },
        )
    }

    private suspend fun insertRecord(moveId: String, plan: Plan, state: String, record: MoveRecord, undoOf: String? = null) {
        val now = clock.now().toEpochMilliseconds()
        accounts.database.transaction {
            execute(
                "INSERT INTO workspace_moves(id, source_id, target_id, mode, actor_user_id, state, record_json, undo_of, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                moveId, plan.source.id, plan.target.id, plan.input.mode, plan.input.userId.value, state, RECORD_JSON.encodeToString(MoveRecord.serializer(), record), undoOf, now,
            )
        }
    }

    private suspend fun setState(moveId: String, state: String) {
        val now = clock.now().toEpochMilliseconds()
        accounts.database.transaction {
            execute("UPDATE workspace_moves SET state = ?, finished_at = ? WHERE id = ?", state, if (state in FINAL_STATES) now else null, moveId)
        }
    }

    private suspend fun loadRecord(moveId: String): RecordRow? = accounts.database.transaction {
        queryOne("SELECT id, source_id, target_id, mode, actor_user_id, state, record_json FROM workspace_moves WHERE id = ?", moveId) { row ->
            RecordRow(row.text(0), row.text(1), row.text(2), row.text(3), row.text(4), row.text(5), RECORD_JSON.decodeFromString(MoveRecord.serializer(), row.text(6)))
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Audit (§5.4): ids and counts only, never titles.

    private suspend fun audit(plan: Plan, moveId: String, action: String, workspaceId: String, otherWorkspaceId: String) {
        val open = if (workspaceId == plan.source.id) plan.source else plan.target
        val orgId = (open.principals as? AccountPrincipals)?.organization
        val detail = mapOf(
            "move" to moveId,
            "mode" to plan.input.mode,
            "pages" to plan.export.pages.size.toString(),
            "otherWorkspace" to otherWorkspaceId,
            "removed" to plan.access.removed.size.toString(),
        )
        val actor = Actor.Person(plan.input.userId, null)
        val root = plan.input.roots.firstOrNull().orEmpty()
        if (orgId != null) {
            accounts.organizations.audit(orgId, actor, action, "page", root, workspaceId, detail)
        } else {
            accounts.agents.audit(actor, action, "page", root, workspaceId, null, detail)
        }
    }

    private suspend fun auditRemoved(plan: Plan, entry: AccessEntry) {
        val orgId = (plan.source.principals as? AccountPrincipals)?.organization ?: return
        val ref = refOf(entry.subject)
        accounts.organizations.audit(
            orgId, Actor.Person(plan.input.userId, null), "page.accessRevoked", "page", entry.pageId.value, plan.source.id,
            mapOf("subject" to listOfNotNull(ref.kind, ref.id).joinToString(":"), "from" to entry.level.name.lowercase(), "to" to "inherited", "reason" to "move"),
        )
    }

    // ---------------------------------------------------------------------------------------------------------------

    companion object {
        /** Link forwarding's rate limit per user (§3.3, A4). */
        const val LOCATE_PER_MINUTE: Int = 60

        private val AGENT_KINDS = setOf(MoveConflictKinds.AGENT, MoveConflictKinds.AGENTS_ROW)
        private val SHARE_KINDS = setOf(MoveConflictKinds.CANNOT_SHARE, MoveConflictKinds.GUESTS_OFF, MoveConflictKinds.LINK, MoveConflictKinds.MEMBERS_CAP)
        private val FINAL_STATES = setOf("done", "aborted", "undone")
        private val RECORD_JSON = Json { ignoreUnknownKeys = true }

        fun principalKeyOf(userId: UserId): String = "u:${userId.value}"

        private fun deviceOf(moveId: String, stage: String): DeviceId = DeviceId(derivedUuid("hiki-move|$moveId|$stage"))

        private val UUID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

        /** The roots as page ids; null for none, too many, a duplicate or anything that isn't a lowercase UUID. */
        private fun parseRoots(rootIds: List<String>): List<PageId>? {
            if (rootIds.isEmpty() || rootIds.size > 100 || rootIds.toSet().size != rootIds.size) return null
            if (rootIds.any { !UUID.matches(it) }) return null
            return rootIds.map(::PageId)
        }

        private fun ancestorsOf(tree: AccessTree, pageId: PageId): List<PageId> {
            val ancestors = ArrayList<PageId>()
            var current = tree.parent(pageId)
            while (current != null && ancestors.size < 256) {
                ancestors += current
                current = tree.parent(current)
            }
            return ancestors
        }

        private fun childrenOf(tree: AccessTree): Map<PageId, List<PageId>> =
            tree.pageIds().filter { tree.exists(it) }.groupBy { tree.parent(it) }.mapNotNull { (parent, children) -> parent?.let { it to children } }.toMap()

        private fun subtreeOf(root: PageId, children: Map<PageId, List<PageId>>): List<PageId> {
            val pages = ArrayList<PageId>()
            val queue = ArrayDeque(listOf(root))
            while (queue.isNotEmpty()) {
                val page = queue.removeFirst()
                pages += page
                queue += children[page].orEmpty()
            }
            return pages
        }

        internal fun refOf(subject: Subject): SubjectRef = when (subject) {
            is Subject.User -> SubjectRef(SubjectKinds.USER, subject.userId.value)
            is Subject.Link -> SubjectRef(SubjectKinds.LINK, subject.linkId.value)
            is Subject.OrgMembers -> SubjectRef(SubjectKinds.ORG_MEMBERS, subject.orgId.value)
            Subject.WorkspaceMembers -> SubjectRef(SubjectKinds.WORKSPACE_MEMBERS)
            is Subject.Group -> SubjectRef(SubjectKinds.GROUP, subject.groupId.value)
            is Subject.Agent -> SubjectRef(SubjectKinds.AGENT, subject.agentId.value)
            Subject.Agents -> SubjectRef(SubjectKinds.AGENTS)
        }

        internal fun subjectOf(ref: SubjectRef): Subject? = when (ref.kind) {
            SubjectKinds.USER -> ref.id?.let { Subject.User(UserId(it)) }
            SubjectKinds.LINK -> ref.id?.let { Subject.Link(LinkId(it)) }
            SubjectKinds.ORG_MEMBERS -> ref.id?.let { Subject.OrgMembers(OrgId(it)) }
            SubjectKinds.WORKSPACE_MEMBERS -> Subject.WorkspaceMembers
            SubjectKinds.GROUP -> ref.id?.let { Subject.Group(GroupId(it)) }
            SubjectKinds.AGENT -> ref.id?.let { Subject.Agent(AgentId(it)) }
            SubjectKinds.AGENTS -> Subject.Agents
            else -> null
        }

        /**
         * The preview's token: a digest of what the mover was shown (the conflicts, the type choices, what comes along)
         * and of the request. The commit plans again from the state at that moment; a different digest is `moveChanged`.
         */
        private fun tokenOf(plan: Plan): String {
            // By source ids: a copy's new ids differ on every plan, and the digest must not.
            val sourceIdOf = plan.placement.pageIds.entries.associate { (from, to) -> to to from }
            fun AccessCommand.SetEntry.stable() = "${(sourceIdOf[pageId] ?: pageId).value}${refOf(subject)}$level"
            val text = buildString {
                append(plan.input.mode).append('|').append(plan.input.userId.value).append('|').append(plan.source.id).append('|').append(plan.target.id)
                append('|').append(plan.input.destination.parentId).append('|').append(plan.input.roots.joinToString(","))
                append('|').append(plan.export.pages.joinToString(",") { it.id.value })
                plan.access.conflicts.sortedBy { it.kind + refOf(it.subject) }.forEach { conflict: PlannedConflict ->
                    append("|c:").append(conflict.kind).append(refOf(conflict.subject)).append(conflict.level).append(conflict.reason).append(conflict.pageIds.size)
                }
                plan.access.removed.forEach { append("|r:").append(refOf(it.subject)) }
                plan.access.carried.forEach { append("|k:").append(it.stable()) }
                plan.access.agents.forEach { append("|a:").append(it.stable()) }
                plan.resolutions.forEach { append("|t:").append(it.typeId.value).append(it.defaultChoice).append(it.options) }
                append("|v:").append(plan.savedViews.mayCopy)
                plan.savedViews.candidates.forEach { append("|v:").append(it.id.value).append(it.tabPageIds.size).append(it.typeId?.value) }
            }
            return sha256(text.encodeToByteArray()).joinToString("") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') }
        }
    }
}
