package io.hiki.core.operations

import io.hiki.core.access.AccessFixtures
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.AccessState
import io.hiki.core.access.FootprintVerdict
import io.hiki.core.access.NaiveAccess
import io.hiki.core.access.NeedVerdict
import io.hiki.core.access.PrincipalFacts
import io.hiki.core.access.SchemaLevel
import io.hiki.core.access.StateAccessTree
import io.hiki.core.access.TypeGrant
import io.hiki.core.access.WorkspaceCapability
import io.hiki.core.access.randomPrincipal
import io.hiki.core.model.Block
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.Row
import io.hiki.core.model.SavedView
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The footprint fuzz of docs/accounts.md A19 (4): [RandomChanges] against in-memory states with random access lists,
 * type grants and principals. Per applied change:
 *
 * - **not too weak**: whenever the footprint is met, every row the change wrote is writable by the author according to
 *   a naive oracle (the naive resolution of A14 plus the row rules of A19), and the production row audit agrees with
 *   the oracle on every change;
 * - **not too strict**: every write-level need of the footprint (Edit on a page, Schema Edit, a workspace capability)
 *   is justified by a row the change actually wrote; and whenever the oracle says every written row is writable, the
 *   footprint's page-level needs (Edit on a page, top-level placement) are met. Schema and saved-view needs are
 *   deliberately stricter than the rows (a schema change needs schema rights even if every container it touched is
 *   editable), and View-level needs are reads, which no row write shows.
 */
class FootprintFuzzTest {
    private val seeds = 0 until 120
    private val stepsPerSeed = 60
    private val principalsPerChange = 4

    @Test
    fun footprintsAreNeitherTooWeakNorTooStrict() = runTest {
        var checkedWrites = 0
        var metChanges = 0
        var refusedChanges = 0
        for (seed in seeds) {
            val random = Random(seed * 7919 + 1)
            val generator = RandomChanges(seed, textDeviceId = OperationFixtures().deviceId, withEmbeds = true, withCanvas = true)
            val fixtures = OperationFixtures()
            val view = InMemoryStateView()
            val marks = HashMap<String, BulkMarkOrigin>()
            var access = AccessState.EMPTY
            for (step in 0 until stepsPerSeed) {
                if (step % 10 == 0) access = randomAccessState(random, view)
                val change = generator.change(view)
                val footprintView = ReaderFootprintView(view) { marks[it] }
                val footprint = change.footprint(footprintView)
                val origin = bulkMarkOriginOf(change, view)
                val operation = fixtures.operation(listOf(change))
                val result = applyOperation(view, operation, ApplyContext.Local)
                if (result !is ApplyResult.Applied) continue
                val label = "seed $seed step $step ${change.kind} $change"
                if (result.rowWrites.isNotEmpty()) {
                    checkedWrites++
                    checkJustified(footprint, result.rowWrites, view, label)
                    val tree = StateAccessTree(view.snapshot(), access)
                    repeat(principalsPerChange) {
                        val facts = randomPrincipal(random)
                        val policy = AccessPolicy(facts, tree)
                        val met = policy.check(footprint) == FootprintVerdict.Allowed
                        if (met) metChanges++ else refusedChanges++
                        val oracle = naiveAudit(footprint, result.rowWrites, facts, tree, view)
                        val audit = auditRowWrites(footprint, result.rowWrites, policy, view)
                        if (met && oracle.isNotEmpty()) fail("$label: footprint too weak for $facts: $oracle")
                        if (audit.isEmpty() != oracle.isEmpty()) fail("$label: row audit $audit disagrees with the oracle $oracle for $facts")
                        if (oracle.isEmpty()) {
                            for (need in footprint.needs) {
                                val pageLevel = need is Need.Page && need.level >= AccessLevel.Edit ||
                                    need == Need.Workspace(WorkspaceCapability.CreateTopLevel)
                                if (pageLevel && policy.check(need) != NeedVerdict.Met) {
                                    fail("$label: footprint too strict for $facts: $need unmet though every written row is writable")
                                }
                            }
                        }
                    }
                }
                if (origin != null) marks[bulkMarkOf(operation.operationId, 0)] = origin
                view.write(result.rowWrites)
            }
        }
        assertTrue(checkedWrites > seeds.count() * stepsPerSeed / 3, "most changes write rows ($checkedWrites)")
        assertTrue(metChanges > 1_000 && refusedChanges > 1_000, "both outcomes are exercised (met $metChanges, refused $refusedChanges)")
    }

    /** Random entries on existing pages and grants on existing types. */
    private fun randomAccessState(random: Random, view: InMemoryStateView): AccessState {
        val pages = view.allPages.map { it.id }
        val types = view.allTypes.map { it.id }
        val entries = HashMap<PageId, MutableMap<io.hiki.core.access.Subject, AccessLevel>>()
        if (pages.isNotEmpty()) {
            repeat(random.nextInt(0, pages.size + 2)) {
                entries.getOrPut(pages.random(random)) { HashMap() }[AccessFixtures.subjects.random(random)] = AccessLevel.entries.random(random)
            }
        }
        val grants = types.filter { random.nextInt(3) == 0 }.associateWith { typeId ->
            AccessFixtures.subjects.filter { random.nextInt(3) == 0 }.associateWith { subject ->
                TypeGrant(typeId, subject, SchemaLevel.entries.random(random), AccessLevel.entries.random(random))
            }
        }
        // Property access on about half of the entries (A16, 2026-11-21); the others use their subject's default.
        val propertyAccess = entries.mapValues { (_, pageEntries) ->
            pageEntries.keys.filter { random.nextBoolean() }.associateWith { io.hiki.core.access.PropertyAccess.entries.random(random) }
        }.filterValues { it.isNotEmpty() }
        return AccessState(entries.mapValues { it.value.toMap() }, grants, propertyAccess = propertyAccess)
    }

    // ---- The oracle: the row rules of A19 over the naive resolution of A14 ----

    private sealed interface OracleScope {
        data class OnPage(val pageId: PageId) : OracleScope
        data class OnType(val typeId: TypeId) : OracleScope
        data object OnSavedView : OracleScope
    }

    private suspend fun oracleScope(row: Row, view: TreeReader): OracleScope {
        suspend fun onPage(pageId: PageId): OracleScope =
            view.page(pageId)?.descriptionOf?.let { OracleScope.OnType(it) } ?: OracleScope.OnPage(pageId)
        return when (row) {
            is Page -> row.descriptionOf?.let { OracleScope.OnType(it) } ?: OracleScope.OnPage(row.id)
            is Block -> onPage(row.pageId)
            is TypeMembership -> onPage(row.pageId)
            is PropertyValueRow -> onPage(row.pageId)
            is PagePreviewOverride -> onPage(row.pageId)
            is TypeDefinition -> OracleScope.OnType(row.id)
            is PropertyDefinition -> OracleScope.OnType(row.typeId)
            is SavedView -> OracleScope.OnSavedView
            is io.hiki.core.model.CommentThreadRow -> onPage(row.pageId)
            is io.hiki.core.model.CommentRow -> onPage(row.pageId)
            is io.hiki.core.model.PageIterationRow -> onPage(row.pageId)
        }
    }

    private suspend fun naiveAudit(
        footprint: Footprint,
        writes: List<RowWrite>,
        facts: PrincipalFacts,
        tree: StateAccessTree,
        view: TreeReader,
    ): List<String> {
        val problems = ArrayList<String>()
        fun canEdit(pageId: PageId) = NaiveAccess.level(facts, pageId, tree) >= AccessLevel.Edit
        // Values (tags included) and preview overrides also need property access Edit (A16, 2026-11-21).
        fun canEditValues(pageId: PageId) = canEdit(pageId) && NaiveAccess.propertyAccess(facts, pageId, tree) == io.hiki.core.access.PropertyAccess.Edit
        for (write in writes) {
            val after = write.after
            val before = write.before
            if (after is Page && after.descriptionOf == null) {
                val previous = before as Page?
                if (previous == null || previous.parentId != after.parentId || previous.position != after.position) {
                    val parentId = after.parentId
                    val placed = if (parentId == null) NaiveAccess.has(facts, WorkspaceCapability.CreateTopLevel) else canEdit(parentId)
                    if (!placed) problems += "placement of ${after.id} under $parentId"
                }
            }
            for (row in listOfNotNull(before, after).distinct()) {
                val allowed = when (val scope = oracleScope(row, view)) {
                    is OracleScope.OnPage -> if (row is PropertyValueRow || row is PagePreviewOverride) {
                        canEditValues(scope.pageId) || setBasedEffect(footprint, write, facts, tree, view)
                    } else {
                        (after is Page && before == null) || canEdit(scope.pageId) || setBasedEffect(footprint, write, facts, tree, view)
                    }
                    is OracleScope.OnType -> NaiveAccess.canEditSchema(facts, scope.typeId, tree)
                    OracleScope.OnSavedView -> NaiveAccess.has(facts, WorkspaceCapability.EditSavedViews)
                }
                if (!allowed) problems += "${write.entityKind} ${write.entityId}"
            }
        }
        return problems
    }

    private suspend fun setBasedEffect(footprint: Footprint, write: RowWrite, facts: PrincipalFacts, tree: StateAccessTree, view: TreeReader): Boolean {
        val reach = footprint.setBasedReach ?: return false
        val (pageId, path) = when (val row = write.after) {
            is PropertyValueRow -> row.pageId to row.path
            is PagePreviewOverride -> row.pageId to row.path
            else -> return false
        }
        return when (reach) {
            SetBasedReach.AllContainers -> NaiveAccess.has(facts, WorkspaceCapability.EditSchema)
            is SetBasedReach.ContainersOf -> {
                val typeId = reach.typeId
                val instance = PropertyValue.Instance(typeId)
                val onContainer = view.membership(pageId, typeId) != null ||
                    (write.before as? PropertyValueRow)?.value == instance || (write.after as? PropertyValueRow)?.value == instance ||
                    generateSequence(path) { it.parent }.takeWhile { !it.isRoot }.any { view.value(pageId, it)?.value == instance }
                onContainer && NaiveAccess.canEditSchema(facts, typeId, tree)
            }
        }
    }

    /** Every write-level need of [footprint] is justified by a row the change wrote (A19 (4b), see the class doc). */
    private suspend fun checkJustified(footprint: Footprint, writes: List<RowWrite>, view: TreeReader, label: String) {
        val scopes = HashSet<OracleScope>()
        val placedUnder = HashSet<PageId?>()
        var valueRows = false
        for (write in writes) {
            for (row in listOfNotNull(write.before, write.after)) scopes += oracleScope(row, view)
            val after = write.after
            if (after is Page && after.descriptionOf == null) placedUnder += after.parentId
            if (after is PropertyValueRow || after is PagePreviewOverride) valueRows = true
        }
        for (need in footprint.needs) {
            val justified = when (need) {
                is Need.Page -> need.level < AccessLevel.Edit || OracleScope.OnPage(need.pageId) in scopes || need.pageId in placedUnder ||
                    view.page(need.pageId)?.descriptionOf?.let { OracleScope.OnType(it) in scopes } == true
                is Need.Schema -> need.level < SchemaLevel.Edit || OracleScope.OnType(need.typeId) in scopes ||
                    (valueRows && footprint.setBasedReach == SetBasedReach.ContainersOf(need.typeId))
                is Need.Workspace -> when (need.capability) {
                    WorkspaceCapability.CreateTopLevel -> null in placedUnder
                    WorkspaceCapability.EditSchema -> scopes.any { it is OracleScope.OnType } || (valueRows && footprint.setBasedReach == SetBasedReach.AllContainers)
                    WorkspaceCapability.EditSavedViews -> OracleScope.OnSavedView in scopes
                }
                // Property access needs refine an Edit need on the same page, which is checked above (A16, 2026-11-21).
                is Need.PageValues, is Need.PageShape, is Need.SavedView, is Need.Missing, Need.SystemOnly,
                is Need.Author, Need.Person, is Need.AnyOf -> true
            }
            if (!justified) fail("$label: $need is not justified by any written row (footprint too strict): $writes")
        }
    }
}
