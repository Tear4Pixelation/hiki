package io.hiki.server.access

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.PrincipalFacts
import io.hiki.core.access.SchemaLevel
import io.hiki.core.access.StateAccessTree
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.databases.ColumnConfig
import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.planCreateSavedView
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.model.BlockId
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.operations.Change
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.FeedScopeKind
import io.hiki.core.sync.savedViewScope
import io.hiki.server.LOCAL_OWNER_PRINCIPAL
import io.hiki.server.LocalPrincipals
import io.hiki.server.createBlock
import io.hiki.server.createPage
import io.hiki.server.sync.replicaState

/**
 * A workspace on a real server with a unique **canary** in every row kind and field (docs/accounts.md A35 suite 2):
 * titles, block text (plain, inline formula, database block config), own and typed values, own property names, tag
 * values, type and property names, select choices, preview names, icons, formula source, description pages, saved
 * view names and queries; plus the ids of hidden rows. Each canary is recorded with its scope; [mayContain] says, with
 * core's independently tested resolution (`AccessPolicy` over `StateAccessTree`, the M8.1 oracle), whether a principal
 * may see a scope right now.
 *
 * Shape (every principal kind of [LeakPrincipals] has something it may and may not see):
 * ```
 * open            (members)                        TVisible on shared, TValue via TVisible's instance property
 * hidden          (members capped None)            THidden on hidden2, database block on hidden → THidden, SVHidden
 *   hidden2
 *   shared        guest View/Edit, link, shared-link   database block → TVisible, SVVisible
 *     sharedChild   password link Edit
 *     private       guest View: None
 * ```
 */
internal class CanaryServerWorkspace(private val server: AccessTestServer) {
    /** Every canary (and hidden id) with the scope it belongs to. */
    val canaries = LinkedHashMap<String, FeedScope>()
    private var counter = 0

    fun next(where: String, scope: FeedScope): String = "CANARY${++counter}x${where}Z".also { canaries[it] = scope }

    /** A canary that is a valid symbol name (type icons: `[a-z0-9_]`). */
    fun nextSymbol(where: String, scope: FeedScope): String = "canary${++counter}_${where.lowercase()}_z".also { canaries[it] = scope }

    val open = PageId.generate()
    val hidden = PageId.generate()
    val hidden2 = PageId.generate()
    val shared = PageId.generate()
    val sharedChild = PageId.generate()
    val private = PageId.generate()
    val moved = PageId.generate()

    /** A hidden page a visible block links to (its id is in the link text, G7; its title must never travel). */
    val linkTarget = PageId.generate()

    /** A hidden page without types, granted and revoked during the test. */
    val grantTarget = PageId.generate()
    val visibleType = TypeId.generate()
    val hiddenType = TypeId.generate()
    val valueType = TypeId.generate()
    val visibleView = SavedViewId.generate()
    val hiddenView = SavedViewId.generate()
    val hiddenBlocks = ArrayList<BlockId>()
    private val position = FractionalIndex("a0")

    private fun page(pageId: PageId) = FeedScope.page(pageId)

    private fun type(typeId: TypeId) = FeedScope.type(typeId)

    suspend fun build() {
        for (pageId in listOf(open, hidden, hidden2, shared, sharedChild, private, moved, grantTarget)) canaries[pageId.value] = page(pageId)
        server.ownerCommits(
            createPage(open, next("title", page(open))),
            createPage(hidden, next("title", page(hidden))),
            createPage(hidden2, next("title", page(hidden2)), parentId = hidden),
            createPage(shared, next("title", page(shared)), parentId = hidden),
            createPage(sharedChild, next("title", page(sharedChild)), parentId = shared),
            createPage(private, next("title", page(private)), parentId = shared),
            createPage(moved, next("title", page(moved)), parentId = open),
            createPage(linkTarget, next("linkedTitle", page(linkTarget)), parentId = hidden),
            createPage(grantTarget, next("title", page(grantTarget)), parentId = hidden),
        )
        for (pageId in listOf(open, hidden, hidden2, shared, sharedChild, private, moved, grantTarget)) {
            val blockId = BlockId.generate()
            if (pageId in listOf(hidden, hidden2)) {
                hiddenBlocks += blockId
                canaries[blockId.value] = page(pageId)
            }
            server.ownerCommits(
                createBlock(blockId, pageId, next("block", page(pageId))),
                createBlock(BlockId.generate(), pageId, "Inline {= \"${next("inlineFormula", page(pageId))}\" }", key = "a1"),
                Change.ValueSet(pageId, ValuePath.of(PathSegment.Name(next("ownName", page(pageId)))), PropertyValue.Text(next("ownValue", page(pageId)))),
                Change.ValueSet(pageId, ValuePath.of(PathSegment.Name("topic")), PropertyValue.Tag(next("tag", page(pageId)))),
            )
        }
        for (typeId in listOf(valueType, visibleType, hiddenType)) defineType(typeId)
        server.ownerCommits(
            Change.PropertyCreate(PropertyId.generate(), visibleType, next("instanceProperty", type(visibleType)), ValueType.TypeRef(valueType), position = position),
        )
        server.ownerCommits(Change.PageAddType(shared, visibleType), Change.PageAddType(hidden2, hiddenType))
        typedValues(shared, visibleType)
        typedValues(hidden2, hiddenType)
        savedView(visibleView, visibleType)
        savedView(hiddenView, hiddenType)
        databaseBlock(shared, visibleType, visibleView)
        databaseBlock(hidden, hiddenType, hiddenView)
        // A link from a visible page to a hidden one: the label is the author's text; the target's title never travels (A23).
        server.ownerCommits(createBlock(BlockId.generate(), shared, "See [the plan](hiki:page/${linkTarget.value}) for details", key = "a3"))
        // And a formula naming it: its result is computed on the device over what it holds ("–", Unavailable page).
        server.ownerCommits(createBlock(BlockId.generate(), shared, "Plan: {= page(\"${linkTarget.value}\") }", key = "a4"))
    }

    val propertiesOf = HashMap<TypeId, PropertyId>()

    private suspend fun defineType(typeId: TypeId) {
        val scope = type(typeId)
        val text = PropertyId.generate()
        propertiesOf[typeId] = text
        server.ownerCommits(
            Change.TypeCreate(typeId, next("typeName", scope)),
            Change.TypeSetIcon(typeId, nextSymbol("icon", scope)),
            Change.PropertyCreate(text, typeId, next("propertyName", scope), ValueType.Text, position = position),
            Change.PropertySetPreviewName(text, next("previewName", scope)),
            Change.PropertyCreate(
                PropertyId.generate(), typeId, next("selectName", scope),
                ValueType.Select(listOf(SelectChoice(ChoiceId.generate(), next("choice", scope)))), position = FractionalIndex("a1"),
            ),
        )
        val computed = PropertyId.generate()
        server.ownerCommits(Change.PropertyCreate(computed, typeId, next("computedName", scope), ValueType.Computed, position = FractionalIndex("a2")))
        server.ownerCommits(Change.PropertySetFormula(computed, StoredCode("\"${next("formula", scope)}\"")))
        val description = descriptionPageIdOf(typeId)
        canaries[description.value] = scope
        server.ownerCommits(
            Change.TypeCreateDescription(typeId, description),
            createBlock(BlockId.generate(), description, next("description", scope)),
        )
    }

    private suspend fun typedValues(pageId: PageId, typeId: TypeId) {
        server.ownerCommits(Change.ValueSet(pageId, ValuePath.of(PathSegment.Property(propertiesOf.getValue(typeId))), PropertyValue.Text(next("typedValue", page(pageId)))))
    }

    private suspend fun savedView(savedViewId: SavedViewId, typeId: TypeId) {
        val scope = savedViewScope(savedViewId)
        val column = FieldRef.Property(typeId, listOf(propertiesOf.getValue(typeId))).fieldKey
        server.ownerCommits(
            planCreateSavedView(
                savedViewId,
                ViewConfig(next("savedViewName", scope), query = StoredCode("pages(\"${next("savedViewQuery", scope)}\")"), columns = mapOf(column to ColumnConfig(position, 120))),
            ),
        )
    }

    private suspend fun databaseBlock(pageId: PageId, typeId: TypeId, savedViewId: SavedViewId) {
        val column = FieldRef.Property(typeId, listOf(propertiesOf.getValue(typeId))).fieldKey
        val config = DatabaseConfig(
            views = mapOf(
                ViewSlotId.generate() to ViewSlot.Local(position, view = ViewConfig(next("localView", page(pageId)), columns = mapOf(column to ColumnConfig(position, 120)))),
                ViewSlotId.generate() to ViewSlot.Saved(FractionalIndex("a1"), savedViewId = savedViewId),
            ),
        )
        val blockId = BlockId.generate()
        if (pageId == hidden) {
            hiddenBlocks += blockId
            canaries[blockId.value] = page(pageId)
        }
        server.ownerCommits(createBlock(blockId, pageId, renderDatabaseBlock(config), key = "a2"))
    }

    /** The grants of [LeakPrincipals]. */
    suspend fun shareWithEveryone() {
        server.grant(LeakPrincipals.restrictedMembership)
        server.share(hidden, Subject.WorkspaceMembers, AccessLevel.None)
        server.share(shared, LeakPrincipals.user(LeakPrincipals.GUEST_VIEW), AccessLevel.View)
        server.share(private, LeakPrincipals.user(LeakPrincipals.GUEST_VIEW), AccessLevel.None)
        server.share(shared, LeakPrincipals.user(LeakPrincipals.GUEST_EDIT), AccessLevel.Edit)
        server.share(shared, LeakPrincipals.link(LeakPrincipals.LINK_HOLDER), AccessLevel.View)
        server.share(sharedChild, LeakPrincipals.link(LeakPrincipals.PASSWORD_LINK_HOLDER), AccessLevel.Edit)
        server.share(shared, LeakPrincipals.sharedLink, AccessLevel.View)
    }

    /**
     * Whether [principalKey] may see [scope] now, by the M8.1 oracle over the server's whole state: core's
     * `AccessPolicy` on a `StateAccessTree` of every row (the owner's full feed) and the access lists.
     */
    suspend fun oracle(principalKey: String, service: io.hiki.server.SyncService = server.service, ownerKey: String = OWNER): (FeedScope) -> Boolean {
        val access = service.accessSnapshot.tree.access
        val facts: PrincipalFacts = LocalPrincipals { userId ->
            if (userId == UserId(AccessTestServer.SIGNED_IN_LINK_USER)) setOf(io.hiki.core.access.LinkId(AccessTestServer.SHARED_LINK)) else emptySet()
        }.factsOf(principalKey, access, io.hiki.core.access.WorkspaceSettings())
        return oracleForFacts(facts, service, ownerKey)
    }

    /**
     * The oracle of [oracle] for explicit [facts] (M8.5: a link holder `{Link(id)}`, a signed-in user with a kept link
     * `{User(u), Link(id)}`), over the server's whole state as [ownerKey] reads it.
     */
    suspend fun oracleForFacts(facts: PrincipalFacts, service: io.hiki.server.SyncService = server.service, ownerKey: String = OWNER): (FeedScope) -> Boolean {
        val state = service.replicaState(ownerKey)
        val view = InMemoryStateView(state.pages, state.blocks, state.types + state.properties + state.memberships + state.values + state.previews + state.savedViews)
        val access = service.accessSnapshot.tree.access
        val tree = StateAccessTree(view.snapshot(), access)
        val policy = AccessPolicy(facts, tree)
        return { scope ->
            when (scope.kind) {
                FeedScopeKind.Page -> policy.canView(PageId(scope.id)) && tree.descriptionOf(PageId(scope.id)) == null
                FeedScopeKind.Type -> policy.canViewSchema(TypeId(scope.id))
                FeedScopeKind.SavedView -> policy.canViewSavedView(SavedViewId(scope.id))
                FeedScopeKind.PageValues -> policy.canViewPropertyValues(PageId(scope.id)) && tree.descriptionOf(PageId(scope.id)) == null
            }
        }
    }

    /**
     * Scopes [principalKey] must never see in this workspace, written down by hand (independent of all resolution code,
     * so a mutation of core's resolution, which the oracle shares, is still caught): the hidden subtree's root and the
     * link target for everyone but the owner; for principals who aren't members, also the hidden type and saved view,
     * and the members' part of the tree.
     */
    fun neverVisible(principalKey: String): Set<FeedScope> {
        if (principalKey == OWNER) return emptySet()
        val never = linkedSetOf(page(hidden), page(linkTarget), page(hidden2))
        if (principalKey == LeakPrincipals.RESTRICTED_MEMBER) return never + setOf(page(shared), page(sharedChild), page(private))
        never += setOf(type(hiddenType), savedViewScope(hiddenView), page(open))
        if (principalKey in setOf(LeakPrincipals.OTHER_ORGANIZATION_ADMIN, LeakPrincipals.SERVER_ADMIN)) {
            never += setOf(page(shared), page(sharedChild), page(private), type(visibleType), type(valueType), savedViewScope(visibleView))
        }
        if (principalKey == LeakPrincipals.GUEST_VIEW) never += page(private)
        return never
    }

    /** The canaries in [bytes] of scopes [mayContain] doesn't allow: each one is a leak. */
    fun leaks(bytes: String, mayContain: (FeedScope) -> Boolean): List<String> =
        canaries.filter { (canary, scope) -> !mayContain(scope) && bytes.contains(canary) }.map { (canary, scope) ->
            "$canary ($scope) in: " + bytes.lineSequence().first { canary in it }.take(400)
        }

    companion object {
        /** The owner, for comparisons. */
        const val OWNER: String = LOCAL_OWNER_PRINCIPAL
    }
}
