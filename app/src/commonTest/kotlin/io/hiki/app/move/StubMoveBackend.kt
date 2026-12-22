package io.hiki.app.move

import kotlin.time.Clock

/*
 * Tests only: the cross-workspace move API held in memory, with the mockup's world (mockups/move-dialog.html): three
 * other workspaces, each showing one case. The app uses [HttpMoveBackend].
 *
 * - **Ontic Labs** (Editor): agents aren't allowed there → the agents pop-up, then the review.
 * - **Design Team** (Editor, editors can't share) → the share pop-up, then the review.
 * - **Archive** (Admin): no conflicts → the review.
 *
 * Every page of the open workspace uses the type "Book" here, so every review shows the Types choice. Every review also
 * shows "Saved views" (two tabs of the moved tables and Book's "Unread Books"), unless [withSavedViews] is false;
 * Design Team doesn't let the caller add saved views ("Bring copies" disabled).
 */

/** The in-memory [MoveBackend] of the UI tests. [verbOut] Copy plays a member of a shared workspace; [offline] refuses every call. */
class StubMoveBackend(
    private val sourceId: String = SOURCE_ID,
    private val sourcePersonal: Boolean = true,
    private val verbOut: MoveVerb = MoveVerb.Move,
    var offline: Boolean = false,
    /** Fail the next commit with this outcome once (tests: [MoveCall.Changed], [MoveCall.QuotaExceeded]). */
    var failNextCommit: MoveCall<Nothing>? = null,
    private val withSavedViews: Boolean = true,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : MoveBackend {
    /** Calls made, for tests: "targets", "preview:<workspace>", "commit:<workspace>", "undo:<id>", "open:<workspace>/<page>". */
    val calls = mutableListOf<String>()

    /** The verb of the last preview (Copy to… copies whatever the caller's role). */
    /** The choices of the last commit. */
    var lastChoices: MoveChoices? = null
        private set

    var lastVerb: MoveVerb? = null
        private set
    private var agentsAllowedHere = true
    private var nextMove = 1
    private val moved = mutableMapOf<String, String>()

    override suspend fun moveTargets(sourceWorkspaceName: String, rootPageIds: List<String>): MoveTargets {
        calls += "targets"
        return MoveTargets(
            source = MoveWorkspace(sourceId, sourceWorkspaceName, personal = sourcePersonal, role = if (sourcePersonal) "owner" else "editor"),
            others = WORKSPACES,
            verbOut = verbOut,
            online = !offline,
        )
    }

    override suspend fun localPageTags(): Map<String, List<String>> = emptyMap()

    override suspend fun destinations(workspaceId: String): MoveCall<DestinationTree> {
        if (offline) return MoveCall.Offline
        val pages = TREES[workspaceId] ?: return MoveCall.Refused("That workspace isn't available")
        return MoveCall.Done(DestinationTree(pages, canCreateTopLevel = true, recentPageIds = RECENTS[workspaceId].orEmpty()))
    }

    override suspend fun preview(request: MoveRequest): MoveCall<MovePreview> {
        calls += "preview:${request.targetWorkspaceId}"
        lastVerb = request.verb
        if (offline) return MoveCall.Offline
        val target = WORKSPACES.firstOrNull { it.id == request.targetWorkspaceId } ?: return MoveCall.Refused("That workspace isn't available")
        val copy = request.verb == MoveVerb.Copy
        val subject = if (request.rootPageIds.size == 1) "these pages" else "${request.rootPageIds.size} pages"
        val claude = MoveSubject("a-claude", SubjectKind.Agent, "Claude", "Jan’s agent · $subject", "Can edit")
        val researchBot = MoveSubject("a-research", SubjectKind.Agent, "Research bot", "Ana’s agent · Notes on Dune", "Can view")
        val shares = listOf(
            MoveSubject("u-ana", SubjectKind.Person, "Ana Lind", "Member of Ontic", "Can edit"),
            MoveSubject("u-ben", SubjectKind.Person, "Ben Okafor", "Guest", "Can view"),
            MoveSubject("g-eng", SubjectKind.Group, "Engineering", "Ontic group · 12 people", "Can view"),
            MoveSubject("l-1", SubjectKind.Link, "Anyone with the link", "Share link", "Can view"),
        )
        val family = MoveSubject("g-family", SubjectKind.Group, "Family", "A group of your personal workspace: it doesn’t exist in ${target.name}", "Can view")
        val canEditSchema = target.role == "admin"
        val book = TypeResolution(
            typeId = "t-book",
            name = "Book",
            iconKey = "book",
            summary = "2 pages use it · ${target.name} has a type “Book” too",
            options = listOf(
                TypeOption(TypeChoice.UseTheirs, "Values move to ${target.name}’s Book where a property has the same name and kind; “Rating” has no match and becomes a property of each page."),
                TypeOption(
                    TypeChoice.BringCopy,
                    "Adds “Book 2” to ${target.name}’s types, with its 4 properties. Later moves of Books use the same copy.",
                    enabled = canEditSchema,
                    disabledReason = if (canEditSchema) null else "Only people who can edit types in ${target.name} can bring a type",
                ),
                TypeOption(TypeChoice.KeepAsProperties, "The pages stop being Books; every value stays as a property of its page."),
            ),
            default = if (canEditSchema) TypeChoice.BringCopy else TypeChoice.UseTheirs,
            copyName = "Book 2",
        )
        val savedViews = if (!withSavedViews) emptyList() else listOf(
            MoveSavedView("sv-reading-now", "Reading now", SavedViewKind.Board, tabPages = 1, tabPageTitle = "Reading list", typeId = "t-book", typeName = "Book"),
            MoveSavedView("sv-by-author", "By author", SavedViewKind.Table, tabPages = 1, tabPageTitle = "Reading list", otherPages = 2, typeId = "t-book", typeName = "Book"),
            MoveSavedView("sv-unread", "Unread Books", SavedViewKind.Table, typeId = "t-book", typeName = "Book"),
        )
        val preview = MovePreview(
            planToken = "plan-${request.targetWorkspaceId}-${nextMove}",
            summary = if (copy) "A copy of ${subjectText(request.rootPageIds.size)} · the original stays here" else "${subjectText(request.rootPageIds.size)} · links to them keep working",
            agentConflict = if (target.id == ONTIC && !copy) AgentConflict(workspaceDisallows = true, agents = listOf(claude, researchBot)) else null,
            shareConflict = if (target.id == DESIGN && !copy) ShareConflict(shares + family + claude) else null,
            keeps = if (copy) emptyList() else shares,
            workspaceGroups = if (copy) emptyList() else listOf(WorkspaceGroupShare(family, memberCount = 3)),
            agents = if (copy || target.id == ONTIC) emptyList() else listOf(claude.copy(note = "Jan’s agent · never more than you can do")),
            gains = listOf(
                MoveGain(GainKind.Members, "Members of ${target.name}", "By their role, as for every page there", if (target.role == "admin") "Can view" else "Can edit"),
                MoveGain(GainKind.Admins, "Admins of ${target.name}", "Admins can always see and manage every page", "Full access"),
            ),
            types = listOf(book),
            savedViews = savedViews,
            mayCopySavedViews = target.id != DESIGN,
            notes = listOf(
                MoveNote(NoteKind.Database, "The database on these pages shows **Book** pages. The 12 Books elsewhere stay here; in ${target.name} it shows ${target.name}’s Books."),
                MoveNote(NoteKind.Links, if (copy) "The copy gets new pages, so links go on pointing at the originals." else "Links to these pages keep working for everyone who can open them in ${target.name}."),
                MoveNote(NoteKind.Undo, if (copy) "Undo deletes the copy. Ctrl+Z doesn’t." else "Undo moves it back. Ctrl+Z doesn’t: moving between workspaces isn’t part of the page history."),
            ),
        )
        return MoveCall.Done(preview)
    }

    override suspend fun commit(request: MoveRequest, planToken: String, choices: MoveChoices): MoveCall<MoveResult> {
        calls += "commit:${request.targetWorkspaceId}"
        lastChoices = choices
        if (offline) return MoveCall.Offline
        failNextCommit?.let { failure ->
            failNextCommit = null
            return failure
        }
        val target = WORKSPACES.firstOrNull { it.id == request.targetWorkspaceId } ?: return MoveCall.Refused("That workspace isn't available")
        if (target.id == ONTIC && request.verb == MoveVerb.Move && !choices.removeAgents) return MoveCall.Refused("Agents aren’t allowed in ${target.name}")
        if (target.id == DESIGN && request.verb == MoveVerb.Move && !choices.removeShares) return MoveCall.Refused("You can’t share pages in ${target.name}")
        val moveId = "move-${nextMove++}"
        moved[moveId] = target.id
        val typeChoice = choices.types["t-book"] ?: if (target.role == "admin") TypeChoice.BringCopy else TypeChoice.UseTheirs
        return MoveCall.Done(
            MoveResult(
                moveId = moveId,
                verb = request.verb,
                targetWorkspaceId = target.id,
                targetWorkspaceName = target.name,
                rootPageIds = if (request.verb == MoveVerb.Copy) request.rootPageIds.map { "$it-copy" } else request.rootPageIds,
                typeOutcomes = listOf(TypeOutcome("Book", typeChoice)),
                undoUntilEpochMillis = now() + UNDO_WINDOW_MILLIS,
            ),
        )
    }

    override suspend fun undo(moveId: String): MoveCall<Unit> {
        calls += "undo:$moveId"
        if (offline) return MoveCall.Offline
        return if (moved.remove(moveId) != null) MoveCall.Done(Unit) else MoveCall.Refused("It can’t be moved back any more")
    }

    override suspend fun locate(pageId: String): PageLocation? {
        if (offline) return null
        return TREES.entries.firstOrNull { (_, pages) -> pages.any { it.id == pageId } }
            ?.let { (workspaceId, _) -> WORKSPACES.first { it.id == workspaceId }.let { PageLocation(it.id, it.name) } }
            ?: moved.entries.firstOrNull()?.let { (_, workspaceId) -> WORKSPACES.first { it.id == workspaceId }.let { PageLocation(it.id, it.name) } }
    }

    override suspend fun openIn(workspaceId: String, pageId: String) {
        calls += "open:$workspaceId/$pageId"
    }

    override suspend fun workspaceName(workspaceId: String): String? = WORKSPACES.firstOrNull { it.id == workspaceId }?.name

    override suspend fun agentsAllowed(workspaceId: String): Boolean? = if (offline) null else agentsAllowedHere

    override suspend fun setAgentsAllowed(workspaceId: String, allowed: Boolean): MoveCall<Unit> {
        if (offline) return MoveCall.Offline
        agentsAllowedHere = allowed
        return MoveCall.Done(Unit)
    }

    private fun subjectText(rootCount: Int): String = if (rootCount == 1) "This page and its subpages" else "$rootCount pages and their subpages"

    companion object {
        const val SOURCE_ID: String = "w-personal"
        const val ONTIC: String = "w-ontic"
        const val DESIGN: String = "w-design"
        const val ARCHIVE: String = "w-archive"
        const val UNDO_WINDOW_MILLIS: Long = 10 * 60 * 1000L

        val WORKSPACES: List<MoveWorkspace> = listOf(
            MoveWorkspace(ONTIC, "Ontic Labs", personal = false, role = "editor"),
            MoveWorkspace(DESIGN, "Design Team", personal = false, role = "editor"),
            MoveWorkspace(ARCHIVE, "Archive", personal = false, role = "admin"),
        )

        private fun page(id: String, title: String, iconKey: String, tags: List<String>, parentId: String? = null) =
            DestinationPage(id, parentId, title, iconKey, tags)

        val TREES: Map<String, List<DestinationPage>> = mapOf(
            ONTIC to listOf(
                page("eng", "Engineering", "folder", listOf("work")),
                page("specs", "Specs", "description", listOf("work"), "eng"),
                page("rfcs", "RFCs", "description", listOf("work", "ideas"), "eng"),
                page("product", "Product", "folder", listOf("work")),
                page("proad", "Roadmap", "description", listOf("work", "ideas"), "product"),
                page("research", "Research", "science", listOf("reading")),
                page("papers", "Papers", "description", listOf("reading"), "research"),
                page("handbook", "Handbook", "menu_book", emptyList()),
            ),
            DESIGN to listOf(
                page("brand", "Brand", "palette", listOf("work")),
                page("logos", "Logos", "description", listOf("work"), "brand"),
                page("dresearch", "User research", "science", listOf("reading")),
                page("moods", "Moodboards", "collections", listOf("ideas")),
            ),
            ARCHIVE to listOf(
                page("y2024", "2024", "inventory_2", emptyList()),
                page("y2025", "2025", "inventory_2", emptyList()),
                page("y2025b", "Books", "description", listOf("reading"), "y2025"),
            ),
        )

        private val RECENTS: Map<String, List<String>> = mapOf(
            ONTIC to listOf("proad", "eng", "specs"),
            DESIGN to listOf("moods", "brand"),
            ARCHIVE to listOf("y2025"),
        )
    }
}
