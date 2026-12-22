package io.hiki.app.move

import io.hiki.core.accounts.AgentsAllowedSetting
import io.hiki.core.accounts.MoveAgentReasons
import io.hiki.core.accounts.MoveAudienceKinds
import io.hiki.core.accounts.MoveChoice
import io.hiki.core.accounts.MoveCommitRequest
import io.hiki.core.accounts.MoveConflict
import io.hiki.core.accounts.MoveConflictKinds
import io.hiki.core.accounts.MoveDestinationRef
import io.hiki.core.accounts.MoveDestinationsResponse
import io.hiki.core.accounts.MoveErrors
import io.hiki.core.accounts.MoveModes
import io.hiki.core.accounts.MoveNotes
import io.hiki.core.accounts.MovePreviewRequest
import io.hiki.core.accounts.MoveRefusalReasons
import io.hiki.core.accounts.MoveResolutions
import io.hiki.core.accounts.MoveSubjectSummary
import io.hiki.core.accounts.MoveTarget
import io.hiki.core.accounts.MoveTargetsResponse
import io.hiki.core.accounts.MoveUndoResult
import io.hiki.core.accounts.SavedViewPlan
import io.hiki.core.accounts.SubjectKinds
import io.hiki.core.accounts.SubjectRef
import io.hiki.core.accounts.TypeChoiceReasons
import io.hiki.core.accounts.TypeChoiceRequest
import io.hiki.core.accounts.TypeChoices
import io.hiki.core.accounts.TypePlan
import io.hiki.core.sync.SyncApi
import io.hiki.storage.accounts.AccountApiResult
import io.hiki.storage.accounts.AccountHttpApi
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLParameter
import io.ktor.http.encodeURLPathPart
import io.hiki.core.accounts.MoveGain as MoveGainWire
import io.hiki.core.accounts.MovePreview as MovePreviewWire
import io.hiki.core.accounts.MoveResult as MoveResultWire
import io.hiki.core.accounts.PageLocation as PageLocationWire

/**
 * The real [MoveBackend] of the open hosted workspace [workspaceId] (hiki/docs/move-api.md, "Mapping to the UI seam"):
 * the move routes through the account's [AccountHttpApi] (bearer token on desktop and Android, the session cookie on
 * the web). The server words nothing: this class turns the wire's keys into the dialog's lines.
 *
 * - [localTags]: the open workspace's `n:tags` by page id, from the local replica.
 * - [beforeMove]: flushes the session's writes and pushes the outbox, so the preview sees the device's latest edits.
 * - [open]: switches to a workspace and opens a page there (the snackbar's Open, "Open in <workspace>").
 * - [onSignedOut]: the session ended on the server (the usual signed-out path).
 * - [workspaceNames]: a workspace's name from the account's workspace list ("Moved to <workspace>").
 */
class HttpMoveBackend(
    private val workspaceId: String,
    private val api: AccountHttpApi,
    private val localTags: suspend () -> Map<String, List<String>> = { emptyMap() },
    private val beforeMove: suspend () -> Unit = {},
    private val open: suspend (workspaceId: String, pageId: String) -> Unit = { _, _ -> },
    private val onSignedOut: suspend () -> Unit = {},
    private val workspaceNames: suspend (workspaceId: String) -> String? = { null },
) : MoveBackend {
    private val prefix: String get() = SyncApi.PREFIX

    private fun workspacePath(id: String): String = "$prefix/w/${id.encodeURLPathPart()}"

    override suspend fun moveTargets(sourceWorkspaceName: String, rootPageIds: List<String>): MoveTargets {
        val roots = rootPageIds.joinToString(",").encodeURLParameter()
        val path = "$prefix/move-targets?from=${workspaceId.encodeURLParameter()}&roots=$roots"
        val fallbackSource = MoveWorkspace(workspaceId, sourceWorkspaceName, personal = false, role = "")
        return when (val result = api.getJson(path, MoveTargetsResponse.serializer())) {
            is AccountApiResult.Success -> targetsOf(result.value, sourceWorkspaceName)
            is AccountApiResult.Unreachable -> MoveTargets(fallbackSource, emptyList(), MoveVerb.Move, online = false)
            is AccountApiResult.SessionEnded -> {
                onSignedOut()
                MoveTargets(fallbackSource, emptyList(), MoveVerb.Move)
            }
            // 404 (an older server, or the workspace is gone) and other refusals: this workspace only, as before.
            is AccountApiResult.Refused -> MoveTargets(fallbackSource, emptyList(), MoveVerb.Move)
        }
    }

    override suspend fun localPageTags(): Map<String, List<String>> = localTags()

    override suspend fun destinations(workspaceId: String): MoveCall<DestinationTree> =
        call(api.getJson("${workspacePath(workspaceId)}/moves/destinations", MoveDestinationsResponse.serializer())) { response ->
            DestinationTree(
                pages = response.pages.map { page ->
                    DestinationPage(page.pageId, page.parentId, page.title, page.icon, page.tags, page.canAddSubpages)
                },
                canCreateTopLevel = response.canCreateTopLevel,
                // Recents are device-local and only the open workspace's are on this device.
                recentPageIds = emptyList(),
            )
        }

    override suspend fun preview(request: MoveRequest): MoveCall<MovePreview> {
        beforeMove()
        val body = MovePreviewRequest(mode = request.verb.wire, roots = request.rootPageIds, destination = request.destination())
        val result = api.sendJson(HttpMethod.Post, "${workspacePath(workspaceId)}/moves/preview", MovePreviewRequest.serializer(), body, MovePreviewWire.serializer())
        return call(result) { preview -> previewOf(preview, request.verb) }
    }

    override suspend fun commit(request: MoveRequest, planToken: String, choices: MoveChoices): MoveCall<MoveResult> {
        val body = MoveCommitRequest(
            planToken = planToken,
            mode = request.verb.wire,
            roots = request.rootPageIds,
            destination = request.destination(),
            choices = choices.groups.mapNotNull { (subjectId, choice) ->
                val subject = subjectRefOf(subjectId) ?: return@mapNotNull null
                MoveChoice(subject, if (choice == GroupChoice.ShareWithEachPerson) MoveResolutions.SHARE_WITH_EACH else MoveResolutions.REMOVE)
            },
            types = choices.types.map { (typeId, choice) -> TypeChoiceRequest(typeId, choice.wire) },
            removeAgents = choices.removeAgents,
            removeShares = choices.removeShares,
            bringSavedViews = choices.bringSavedViews,
        )
        val result = api.sendJson(HttpMethod.Post, "${workspacePath(workspaceId)}/moves", MoveCommitRequest.serializer(), body, MoveResultWire.serializer())
        return call(result) { moved -> resultOf(moved, request.verb) }
    }

    override suspend fun undo(moveId: String): MoveCall<Unit> =
        call(api.sendJson<Unit, MoveUndoResult>(HttpMethod.Post, "$prefix/moves/${moveId.encodeURLPathPart()}/undo", null, null, MoveUndoResult.serializer())) { }

    override suspend fun locate(pageId: String): PageLocation? =
        when (val result = api.getJson("$prefix/pages/${pageId.encodeURLPathPart()}/location", PageLocationWire.serializer())) {
            is AccountApiResult.Success -> PageLocation(result.value.workspaceId, result.value.workspaceName)
            is AccountApiResult.SessionEnded -> {
                onSignedOut()
                null
            }
            else -> null
        }

    override suspend fun openIn(workspaceId: String, pageId: String) = open(workspaceId, pageId)

    override suspend fun workspaceName(workspaceId: String): String? = workspaceNames(workspaceId)

    override suspend fun agentsAllowed(workspaceId: String): Boolean? =
        when (val result = api.getJson("${workspacePath(workspaceId)}/settings/agents", AgentsAllowedSetting.serializer())) {
            is AccountApiResult.Success -> result.value.allowed
            is AccountApiResult.SessionEnded -> {
                onSignedOut()
                null
            }
            else -> null
        }

    override suspend fun setAgentsAllowed(workspaceId: String, allowed: Boolean): MoveCall<Unit> = call(
        api.sendJson(HttpMethod.Put, "${workspacePath(workspaceId)}/settings/agents", AgentsAllowedSetting.serializer(), AgentsAllowedSetting(allowed), AgentsAllowedSetting.serializer()),
    ) { }

    private fun MoveRequest.destination() = MoveDestinationRef(workspaceId = targetWorkspaceId, parentId = parentId)

    /** A call's answer as the dialog's [MoveCall] (move-api.md "Errors"). */
    private suspend fun <Wire, Value> call(result: AccountApiResult<Wire>, transform: (Wire) -> Value): MoveCall<Value> = when (result) {
        is AccountApiResult.Success -> MoveCall.Done(transform(result.value))
        is AccountApiResult.Unreachable -> MoveCall.Offline
        is AccountApiResult.SessionEnded -> {
            onSignedOut()
            MoveCall.Refused("You’re signed out. Sign in again to move pages")
        }
        is AccountApiResult.Refused -> refusal(result)
    }

    companion object {
        /** Wire `mode`. */
        internal val MoveVerb.wire: String get() = if (this == MoveVerb.Move) MoveModes.MOVE else MoveModes.COPY

        internal val TypeChoice.wire: String
            get() = when (this) {
                TypeChoice.UseTheirs -> TypeChoices.USE_THEIRS
                TypeChoice.BringCopy -> TypeChoices.BRING_COPY
                TypeChoice.KeepAsProperties -> TypeChoices.KEEP_AS_PROPERTIES
            }

        internal fun typeChoiceOf(wire: String): TypeChoice = when (wire) {
            TypeChoices.USE_THEIRS -> TypeChoice.UseTheirs
            TypeChoices.BRING_COPY -> TypeChoice.BringCopy
            else -> TypeChoice.KeepAsProperties
        }

        /** A refusal in the dialog's words. */
        internal fun refusal(result: AccountApiResult.Refused): MoveCall<Nothing> = when {
            result.error == MoveErrors.MOVE_CHANGED -> MoveCall.Changed
            // A client bug (a conflict without a choice): previewing again shows the conflicts afresh.
            result.error == MoveErrors.CONFLICTS_UNRESOLVED -> MoveCall.Changed
            result.error == MoveErrors.QUOTA_EXCEEDED -> MoveCall.QuotaExceeded(result.bytes?.let(::sizeText))
            result.error == MoveErrors.MOVE_TOO_LARGE -> MoveCall.Refused("Move fewer pages at once")
            result.error == MoveErrors.UNDO_EXPIRED -> MoveCall.Refused("Can’t undo any more")
            result.error == MoveErrors.BUSY || result.status == 503 -> MoveCall.Refused("Another move is running. Try again in a moment")
            result.status == 429 -> MoveCall.Refused("Too many moves at once. Try again in a minute")
            result.status == 404 -> MoveCall.Refused("That page or workspace isn’t available")
            result.status == 403 -> MoveCall.Refused(refusalReasonText(result.reason))
            else -> MoveCall.Refused("That didn’t work. Try again")
        }

        internal fun refusalReasonText(reason: String?): String = when (reason) {
            MoveRefusalReasons.NEEDS_FULL_ACCESS -> "You need full access to these pages and all their subpages"
            MoveRefusalReasons.ADMINS_ONLY_MOVE_OUT -> "Only admins of this workspace can move pages out. You can copy them instead"
            MoveRefusalReasons.CANNOT_ADD_HERE -> "You can’t add pages there"
            MoveRefusalReasons.NOT_MOVABLE -> "These pages can’t be moved"
            "needsWorkspaceAdmin" -> "Only admins of this workspace can change this"
            else -> "You can’t do that here"
        }

        /** "3.2 MB". */
        internal fun sizeText(bytes: Long): String = when {
            bytes >= 1024L * 1024 * 1024 -> "${tenths(bytes, 1024L * 1024 * 1024)} GB"
            bytes >= 1024L * 1024 -> "${tenths(bytes, 1024L * 1024)} MB"
            bytes >= 1024L -> "${tenths(bytes, 1024L)} KB"
            else -> "$bytes bytes"
        }

        private fun tenths(bytes: Long, unit: Long): String {
            val tenthsOfUnit = (bytes * 10 + unit - 1) / unit
            return if (tenthsOfUnit % 10 == 0L) "${tenthsOfUnit / 10}" else "${tenthsOfUnit / 10}.${tenthsOfUnit % 10}"
        }

        // ---- move-targets

        internal fun targetsOf(response: MoveTargetsResponse, sourceWorkspaceName: String): MoveTargets {
            val verb = when {
                response.moveUnavailable == null -> MoveVerb.Move
                response.copyUnavailable == null -> MoveVerb.Copy
                else -> null
            }
            return MoveTargets(
                source = workspaceOf(response.source).copy(name = response.source.name.ifBlank { sourceWorkspaceName }),
                others = if (verb == null) emptyList() else response.targets.map(::workspaceOf),
                verbOut = verb ?: MoveVerb.Move,
                unavailableReason = if (verb == null) unavailableText(response.moveUnavailable) else null,
            )
        }

        private fun workspaceOf(target: MoveTarget) = MoveWorkspace(
            id = target.workspaceId,
            name = target.name,
            personal = target.personal,
            role = target.role ?: if (target.personal) "owner" else "editor",
        )

        private fun unavailableText(reason: String?): String = when (reason) {
            MoveRefusalReasons.NEEDS_FULL_ACCESS -> "Only people with full access to these pages and their subpages can move them to another workspace."
            MoveRefusalReasons.NOT_MOVABLE -> "These pages can’t go to another workspace."
            else -> "These pages can’t go to another workspace."
        }

        // ---- subjects

        /** The UI's subject id: the wire's kind and id, so a choice finds its [SubjectRef] again. */
        internal fun subjectIdOf(subject: SubjectRef): String = "${subject.kind}:${subject.id.orEmpty()}"

        internal fun subjectRefOf(subjectId: String): SubjectRef? {
            val separator = subjectId.indexOf(':')
            if (separator <= 0) return null
            val id = subjectId.substring(separator + 1)
            return SubjectRef(subjectId.substring(0, separator), id.ifEmpty { null })
        }

        private fun kindOf(subject: SubjectRef): SubjectKind = when (subject.kind) {
            SubjectKinds.USER -> SubjectKind.Person
            SubjectKinds.LINK -> SubjectKind.Link
            SubjectKinds.AGENT, SubjectKinds.AGENTS -> SubjectKind.Agent
            else -> SubjectKind.Group
        }

        internal fun levelText(level: String): String = when (level) {
            "full" -> "Full access"
            "edit" -> "Can edit"
            "view" -> "Can view"
            else -> "No access"
        }

        private fun subjectOf(summary: MoveSubjectSummary, note: String? = null) = MoveSubject(
            id = subjectIdOf(summary.subject),
            kind = kindOf(summary.subject),
            name = summary.name,
            note = note ?: summary.detail.orEmpty(),
            level = levelText(summary.level),
        )

        private fun pagesText(pageCount: Int): String = when (pageCount) {
            1 -> "1 page"
            else -> "$pageCount pages"
        }

        private fun agentReasonText(reason: String?, targetName: String): String? = when (reason) {
            MoveAgentReasons.AGENTS_OFF -> "Agents aren’t allowed in $targetName"
            MoveAgentReasons.OWNER_MAY_NOT_ADD -> "Its owner can’t add agents in $targetName"
            MoveAgentReasons.AGENTS_ROW_NONE -> "Agents have no access there"
            MoveAgentReasons.ABOVE_OWNER -> "It would have more access than its owner there"
            MoveAgentReasons.OWNER_NO_ACCESS -> "Its owner has no access there"
            else -> null
        }

        private fun conflictNote(conflict: MoveConflict, targetName: String): String = listOfNotNull(
            conflict.subject.detail,
            agentReasonText(conflict.reason, targetName) ?: when (conflict.kind) {
                MoveConflictKinds.GUESTS_OFF -> "$targetName doesn’t allow guests"
                MoveConflictKinds.WORKSPACE_GROUP -> "A group that doesn’t exist in $targetName"
                else -> null
            },
            pagesText(conflict.pageCount),
        ).joinToString(" · ")

        // ---- preview

        internal fun previewOf(preview: MovePreviewWire, verb: MoveVerb): MovePreview {
            val target = preview.targetName
            val agentConflicts = preview.conflicts.filter { it.kind == MoveConflictKinds.AGENT || it.kind == MoveConflictKinds.AGENTS_ROW }
            val shareKinds = setOf(MoveConflictKinds.CANNOT_SHARE, MoveConflictKinds.GUESTS_OFF, MoveConflictKinds.LINK, MoveConflictKinds.MEMBERS_CAP)
            val shareConflicts = preview.conflicts.filter { it.kind in shareKinds }
            val groups = preview.conflicts.filter { it.kind == MoveConflictKinds.WORKSPACE_GROUP }
            return MovePreview(
                planToken = preview.planToken,
                summary = summaryText(preview, verb),
                agentConflict = agentConflicts.takeIf { it.isNotEmpty() }?.let { conflicts ->
                    AgentConflict(!preview.agentsAllowedInTarget, conflicts.map { subjectOf(it.subject, conflictNote(it, target)) })
                },
                shareConflict = shareConflicts.takeIf { it.isNotEmpty() }?.let { conflicts ->
                    ShareConflict(conflicts.map { subjectOf(it.subject, conflictNote(it, target)) })
                },
                keeps = preview.keeps.map { subjectOf(it) },
                workspaceGroups = groups.map { conflict ->
                    WorkspaceGroupShare(subjectOf(conflict.subject, conflictNote(conflict, target)), conflict.memberCount ?: 0)
                },
                agents = preview.agents.map { subjectOf(it) },
                gains = preview.gains.mapNotNull { gainOf(it, target) },
                types = preview.types.map { typeOf(it, target) },
                savedViews = preview.savedViews.map(::savedViewOf),
                mayCopySavedViews = preview.mayCopySavedViews,
                notes = preview.notes.mapNotNull { noteOf(it, target, verb) } + lossNotes(preview),
            )
        }

        private fun summaryText(preview: MovePreviewWire, verb: MoveVerb): String {
            val roots = preview.rootTitles
            val subject = if (roots.size == 1) {
                val title = "“${roots.single().ifBlank { "Untitled" }}”"
                when (val subpages = preview.pageCount - 1) {
                    0 -> title
                    1 -> "$title and its subpage"
                    else -> "$title and its $subpages subpages"
                }
            } else {
                "${preview.pageCount} pages"
            }
            return if (verb == MoveVerb.Copy) "A copy of $subject · the original stays here" else "$subject · links to them keep working"
        }

        private fun gainOf(gain: MoveGainWire, target: String): MoveGain? = when (gain.kind) {
            MoveAudienceKinds.TARGET_MEMBERS -> MoveGain(
                GainKind.Members,
                "Members of $target" + (gain.count?.let { " ($it)" } ?: ""),
                "By their role, as for every page there",
                gain.level?.let(::levelText) ?: "Can view",
            )
            MoveAudienceKinds.TARGET_ADMINS -> MoveGain(GainKind.Admins, "Admins of $target", "Admins can always see and manage every page", "Full access")
            else -> null
        }

        private fun typeOf(plan: TypePlan, target: String): TypeResolution {
            val uses = if (plan.pageCount == 1) "1 page uses it" else "${plan.pageCount} pages use it"
            val theirs = plan.targetTypeName?.let { " · $target has a type “$it” too" }.orEmpty()
            return TypeResolution(
                typeId = plan.typeId,
                name = plan.name,
                iconKey = plan.icon,
                summary = uses + theirs,
                options = plan.options.map { option ->
                    val choice = typeChoiceOf(option.choice)
                    TypeOption(
                        choice = choice,
                        explanation = typeExplanation(choice, plan, target),
                        enabled = option.unavailable == null,
                        disabledReason = when (option.unavailable) {
                            null -> null
                            TypeChoiceReasons.NEEDS_SCHEMA_EDIT -> "Only people who can edit types in $target can bring a type"
                            TypeChoiceReasons.NO_SUCH_TYPE -> "$target has no type “${plan.name}”"
                            else -> "Not available here"
                        },
                    )
                },
                default = typeChoiceOf(plan.choice),
                copyName = plan.copyName,
                targetTypeName = plan.targetTypeName,
            )
        }

        private fun savedViewOf(plan: SavedViewPlan) = MoveSavedView(
            id = plan.savedViewId,
            name = plan.name,
            kind = if (plan.kind == "board") SavedViewKind.Board else SavedViewKind.Table,
            tabPages = plan.tabPages,
            tabPageTitle = plan.tabPageTitle,
            otherPages = plan.otherPages,
            typeId = plan.typeId,
            typeName = plan.typeName,
        )

        private fun typeExplanation(choice: TypeChoice, plan: TypePlan, target: String): String = when (choice) {
            TypeChoice.UseTheirs -> {
                val theirs = plan.targetTypeName ?: plan.name
                val unmatched = plan.unmatchedProperties
                val head = "Values move to $target’s $theirs where a property has the same name and kind"
                when (unmatched.size) {
                    0 -> "$head."
                    1 -> "$head; “${unmatched.single()}” has no match and becomes a property of each page."
                    else -> "$head; ${unmatched.joinToString(", ") { "“$it”" }} have no match and become properties of each page."
                }
            }
            TypeChoice.BringCopy -> {
                val properties = if (plan.propertyCount == 1) "its 1 property" else "its ${plan.propertyCount} properties"
                "Adds “${plan.copyName ?: plan.name}” to $target’s types, with $properties."
            }
            TypeChoice.KeepAsProperties -> "The pages stop being “${plan.name}” pages; every value stays as a property of its page."
        }

        private fun noteOf(key: String, target: String, verb: MoveVerb): MoveNote? = when (key) {
            MoveNotes.DATABASE_QUERIES_RERESOLVE -> MoveNote(NoteKind.Database, "Databases on these pages show pages of their types from **$target** once they’re there.")
            MoveNotes.LINKS_FORWARD -> MoveNote(NoteKind.Links, "Links to these pages keep working for everyone who can open them in $target.")
            MoveNotes.UNDO_NOT_CTRL_Z -> MoveNote(
                NoteKind.Undo,
                if (verb == MoveVerb.Copy) "Undo deletes the copy. Ctrl+Z doesn’t." else "Undo moves it back. Ctrl+Z doesn’t: moving between workspaces isn’t part of the page history.",
            )
            MoveNotes.GROUP_EXPANDED -> MoveNote(NoteKind.Info, "Groups are shared with each person: later changes to a group won’t apply to these pages.")
            MoveNotes.COPY_NEW_IDS -> MoveNote(NoteKind.Links, "The copy gets new pages, so links go on pointing at the originals.")
            else -> null
        }

        /** Who loses access, as counts (the review has no list of its own for them). */
        private fun lossNotes(preview: MovePreviewWire): List<MoveNote> {
            val lines = preview.loses.filter { it.count > 0 }.mapNotNull { loss ->
                val people = if (loss.count == 1) "1 person" else "${loss.count} people"
                when (loss.kind) {
                    MoveAudienceKinds.SOURCE_MEMBERS -> "**$people** who see these pages through this workspace lose access."
                    MoveAudienceKinds.TYPE_GRANT_HOLDERS -> "**$people** who see them through a type lose access."
                    MoveAudienceKinds.WORKSPACE_AGENTS -> "**${if (loss.count == 1) "1 agent" else "${loss.count} agents"}** with access to this whole workspace lose access."
                    else -> null
                }
            }
            // The review's "Saved views" says it when the server lists them; this line is for a server that doesn't.
            val views = preview.savedViewsBecomeLocal.takeIf { it > 0 && preview.savedViews.isEmpty() }?.let { count ->
                "${if (count == 1) "1 saved view" else "$count saved views"} become views of their database only."
            }
            return (lines + listOfNotNull(views)).map { MoveNote(NoteKind.Info, it) }
        }

        // ---- result

        internal fun resultOf(result: MoveResultWire, verb: MoveVerb): MoveResult = MoveResult(
            moveId = result.moveId,
            verb = if (result.mode == MoveModes.COPY) MoveVerb.Copy else if (result.mode == MoveModes.MOVE) MoveVerb.Move else verb,
            targetWorkspaceId = result.targetWorkspaceId,
            targetWorkspaceName = result.targetWorkspaceName,
            rootPageIds = result.rootIds,
            typeOutcomes = result.types.map { TypeOutcome(it.name, typeChoiceOf(it.outcome)) },
            // No undo offered: the window has already ended.
            undoUntilEpochMillis = result.undoUntil ?: 0L,
        )
    }
}
