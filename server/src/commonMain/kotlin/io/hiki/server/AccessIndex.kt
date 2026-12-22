package io.hiki.server

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessDisclosure
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AccessState
import io.hiki.core.access.AccessTree
import io.hiki.core.access.Subject
import io.hiki.core.access.carriesPropertyAccess
import io.hiki.core.access.mayHoldAgentFlag
import io.hiki.core.access.TypeGrant
import io.hiki.core.access.WorkspaceSettings
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.blockClosureReferences
import io.hiki.core.databases.savedViewReferences
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.Row
import io.hiki.core.model.SavedView
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.embeddedTypeIds
import io.hiki.core.sql.RowSql
import io.hiki.core.sql.SqlValue

/**
 * The server's in-memory access state of one workspace (docs/accounts.md A14, A37): the page tree, live type
 * memberships, the references the schema closure follows, and the access lists, as an [AccessTree] that
 * `resolveAccess`, `resolveAll` and the schema closure read. It holds no content: no titles, no text, no values (only
 * ids and the type ids of database block fields, saved views and embedded instances).
 *
 * The writer keeps one mutable index current with every row it writes ([applyRow]) and every access command it applies
 * ([applyAccess]), journaled so a rejected operation or a failed commit rolls it back ([mark], [rollbackTo]); after
 * each commit it publishes an immutable copy ([freeze]) in an [AccessSnapshot]. Its definitions are those of core's
 * `StateAccessTree` (the oracle the fast-path equivalence tests compare it with), including the [AccessDisclosure]
 * switches.
 */
internal class AccessIndex private constructor(
    private val pages: HashMap<PageId, PageNode>,
    private val types: HashMap<TypeId, Boolean>,
    private val properties: HashMap<PropertyId, PropertyNode>,
    private val propertiesByType: HashMap<TypeId, HashSet<PropertyId>>,
    private val memberships: HashMap<String, MembershipNode>,
    private val membershipsByPage: HashMap<PageId, HashSet<String>>,
    private val blockReferences: HashMap<BlockId, BlockNode>,
    private val blocksByPage: HashMap<PageId, HashSet<BlockId>>,
    private val instances: HashMap<String, InstanceNode>,
    private val instancesByPage: HashMap<PageId, HashSet<String>>,
    private val savedViews: HashMap<SavedViewId, Set<TypeId>>,
    access: AccessState,
    settings: WorkspaceSettings,
) : AccessTree {
    /** A page as resolution needs it: where it hangs, and the type it describes (a description page). */
    data class PageNode(val parentId: PageId?, val descriptionOf: TypeId?)

    data class PropertyNode(val typeId: TypeId, val deleted: Boolean, val embeddedTypes: Set<TypeId>)

    data class MembershipNode(val pageId: PageId, val typeId: TypeId, val deleted: Boolean)

    /** A live database block's references (closure rule 3); blocks without any are not kept. */
    data class BlockNode(val pageId: PageId, val typeIds: Set<TypeId>, val savedViewIds: Set<SavedViewId>)

    data class InstanceNode(val pageId: PageId, val typeId: TypeId)

    /** The access lists, type grants and members (`access_entries`, `type_grants`, `access_members`). */
    var access: AccessState = access
        private set

    var settings: WorkspaceSettings = settings
        private set

    /** Bumped whenever anything resolution reads changes; a policy built at one version is stale at the next. */
    var version: Long = 0
        private set

    private val journal = ArrayList<() -> Unit>()

    /** A point to roll back to (an operation's start, a commit group's start). */
    fun mark(): Int = journal.size

    /** Undoes every change made since [mark] (a rejected operation, a failed transaction). */
    fun rollbackTo(mark: Int) {
        if (journal.size == mark) return
        while (journal.size > mark) journal.removeAt(journal.size - 1).invoke()
        version++
    }

    /** Forgets the journal: everything so far is committed. */
    fun commit() {
        journal.clear()
    }

    private fun <Key, Value> HashMap<Key, Value>.journaledPut(key: Key, value: Value) {
        val had = containsKey(key)
        val previous = put(key, value)
        if (had && previous == value) return
        @Suppress("UNCHECKED_CAST")
        journal += { if (had) put(key, previous as Value) else remove(key) }
        version++
    }

    private fun <Key, Value> HashMap<Key, Value>.journaledRemove(key: Key) {
        if (!containsKey(key)) return
        @Suppress("UNCHECKED_CAST")
        val previous = remove(key) as Value
        journal += { put(key, previous) }
        version++
    }

    private fun <Key, Item> HashMap<Key, HashSet<Item>>.journaledAdd(key: Key, item: Item) {
        val set = getOrPut(key) { HashSet() }
        if (set.add(item)) journal += { get(key)?.remove(item) }
    }

    private fun <Key, Item> HashMap<Key, HashSet<Item>>.journaledRemoveItem(key: Key, item: Item) {
        val set = get(key) ?: return
        if (set.remove(item)) journal += { getOrPut(key) { HashSet() }.add(item) }
    }

    /** Takes [row] (a row as written) into the index. */
    fun applyRow(row: Row) {
        when (row) {
            is Page -> pages.journaledPut(row.id, PageNode(row.parentId, row.descriptionOf))
            is Block -> applyBlock(row)
            is TypeDefinition -> types.journaledPut(row.id, row.deleted)
            is PropertyDefinition -> {
                val previous = properties[row.id]
                if (previous != null && previous.typeId != row.typeId) propertiesByType.journaledRemoveItem(previous.typeId, row.id)
                properties.journaledPut(row.id, PropertyNode(row.typeId, row.deleted, row.valueType.embeddedTypeIds().toSet()))
                propertiesByType.journaledAdd(row.typeId, row.id)
            }
            is TypeMembership -> {
                memberships.journaledPut(row.entityId, MembershipNode(row.pageId, row.typeId, row.deleted))
                membershipsByPage.journaledAdd(row.pageId, row.entityId)
            }
            is PropertyValueRow -> {
                val instance = row.value as? PropertyValue.Instance
                if (instance != null && !row.deleted) {
                    instances.journaledPut(row.entityId, InstanceNode(row.pageId, instance.typeId))
                    instancesByPage.journaledAdd(row.pageId, row.entityId)
                } else if (instances.containsKey(row.entityId)) {
                    instances.journaledRemove(row.entityId)
                    instancesByPage.journaledRemoveItem(row.pageId, row.entityId)
                }
            }
            is PagePreviewOverride -> Unit
            is SavedView -> savedViews.journaledPut(row.id, savedViewReferences(row.config).typeIds)
            // Comments reference nothing access depends on (docs/comments.md §8: access to them is access to the page).
            is io.hiki.core.model.CommentThreadRow, is io.hiki.core.model.CommentRow -> Unit
            // Iterations reference nothing access depends on (docs/iterations.md §13: access to them is access to the page).
            is io.hiki.core.model.PageIterationRow -> Unit
        }
    }

    private fun applyBlock(block: Block) {
        val previous = blockReferences[block.id]
        val references = if (block.deleted) null else blockClosureReferences(block.text).takeIf { !it.isEmpty }
        val node = references?.let { BlockNode(block.pageId, it.typeIds, it.savedViewIds) }
        if (previous == node) return
        if (previous != null) blocksByPage.journaledRemoveItem(previous.pageId, block.id)
        if (node == null) {
            blockReferences.journaledRemove(block.id)
        } else {
            blockReferences.journaledPut(block.id, node)
            blocksByPage.journaledAdd(block.pageId, block.id)
        }
    }

    /** Forgets [row], deleted for real by a purge (`page.purge`): the inverse of [applyRow] for the rows a purge removes. */
    fun removeRow(row: Row) {
        when (row) {
            is Page -> pages.journaledRemove(row.id)
            is Block -> blockReferences[row.id]?.let { previous ->
                blocksByPage.journaledRemoveItem(previous.pageId, row.id)
                blockReferences.journaledRemove(row.id)
            }
            is TypeMembership -> {
                memberships.journaledRemove(row.entityId)
                membershipsByPage.journaledRemoveItem(row.pageId, row.entityId)
            }
            is PropertyValueRow -> if (instances.containsKey(row.entityId)) {
                instances.journaledRemove(row.entityId)
                instancesByPage.journaledRemoveItem(row.pageId, row.entityId)
            }
            is PagePreviewOverride, is TypeDefinition, is PropertyDefinition, is SavedView -> Unit // never purged
            is io.hiki.core.model.CommentThreadRow, is io.hiki.core.model.CommentRow -> Unit // not indexed
            is io.hiki.core.model.PageIterationRow -> Unit // not indexed
        }
    }

    /** A purge's pages lose their access entries with them (A13 "Trash"). */
    fun purgeAccess(pageIds: Collection<PageId>) {
        if (pageIds.isEmpty()) return
        val previous = access
        val next = previous.purging(pageIds)
        if (next == previous) return
        access = next
        journal += { access = previous }
        version++
    }

    /** Replaces the workspace settings (already authorized: "Agents allowed", move-across-workspaces.md decision 4). */
    fun applySettings(next: WorkspaceSettings) {
        val previous = settings
        if (next == previous) return
        settings = next
        journal += { settings = previous }
        version++
    }

    /** Applies an access command (already authorized) to the access lists. */
    fun applyAccess(command: AccessCommand) {
        val previous = access
        val next = previous.applying(command)
        if (next == previous) return
        access = next
        journal += { access = previous }
        version++
    }

    // ---- AccessTree ----

    private fun isLiveType(typeId: TypeId): Boolean {
        val deleted = types[typeId] ?: return false
        return !deleted || AccessDisclosure.DELETED_TYPES_COUNT
    }

    override fun exists(pageId: PageId): Boolean = pageId in pages

    override fun parent(pageId: PageId): PageId? = pages[pageId]?.parentId

    override fun entries(pageId: PageId): Map<Subject, AccessLevel> = access.entriesOf(pageId)

    override fun propertyAccessOf(pageId: PageId, subject: Subject): io.hiki.core.access.PropertyAccess? = access.propertyAccessOf(pageId, subject)

    override fun mayAddAgentsOf(pageId: PageId, subject: Subject): Boolean = access.mayAddAgentsOf(pageId, subject)

    override fun agentGrantOf(agentId: io.hiki.core.access.AgentId): AccessLevel? = access.agentGrants[agentId]

    override fun liveTypesOf(pageId: PageId): Set<TypeId> {
        val ids = membershipsByPage[pageId] ?: return emptySet()
        val live = LinkedHashSet<TypeId>()
        for (entityId in ids) {
            val membership = memberships[entityId] ?: continue
            if (!membership.deleted && isLiveType(membership.typeId)) live += membership.typeId
        }
        return live
    }

    override fun typeGrants(typeId: TypeId): Map<Subject, TypeGrant> =
        if (isLiveType(typeId)) access.typeGrants[typeId].orEmpty() else emptyMap()

    override fun descriptionOf(pageId: PageId): TypeId? = pages[pageId]?.descriptionOf

    override fun pageIds(): Collection<PageId> = pages.keys

    override fun typesWithGrants(): Collection<TypeId> = access.typeGrants.keys.filter(::isLiveType)

    override fun typesNamedOn(pageId: PageId): Set<TypeId> {
        val named = LinkedHashSet<TypeId>()
        blocksByPage[pageId]?.forEach { blockId -> blockReferences[blockId]?.let { named += it.typeIds } }
        if (AccessDisclosure.CLOSURE_INCLUDES_EMBEDDED_INSTANCE_TYPES) {
            instancesByPage[pageId]?.forEach { entityId -> instances[entityId]?.let { named += it.typeId } }
        }
        return named
    }

    override fun savedViewsShownOn(pageId: PageId): Set<SavedViewId> {
        val shown = LinkedHashSet<SavedViewId>()
        blocksByPage[pageId]?.forEach { blockId -> blockReferences[blockId]?.let { shown += it.savedViewIds } }
        return shown
    }

    override fun typesNamedBy(savedViewId: SavedViewId): Set<TypeId> = savedViews[savedViewId].orEmpty()

    override fun valueTypesOf(typeId: TypeId): Set<TypeId> {
        val ids = propertiesByType[typeId] ?: return emptySet()
        val named = LinkedHashSet<TypeId>()
        for (propertyId in ids) {
            val property = properties[propertyId] ?: continue
            if (!property.deleted) named += property.embeddedTypes
        }
        return named
    }

    override fun typeIds(): Collection<TypeId> = types.keys

    override fun savedViewIds(): Collection<SavedViewId> = savedViews.keys

    /** An immutable copy for readers (feeds, notifications); the writer goes on changing this one. */
    fun freeze(): AccessIndex = AccessIndex(
        HashMap(pages), HashMap(types), HashMap(properties), deepCopy(propertiesByType), HashMap(memberships),
        deepCopy(membershipsByPage), HashMap(blockReferences), deepCopy(blocksByPage), HashMap(instances), deepCopy(instancesByPage),
        HashMap(savedViews), access, settings,
    )

    /**
     * Everything resolution can observe, in a canonical text form: what the fast-path equivalence tests compare (an
     * index kept current by row writes must equal one loaded from scratch and the `StateAccessTree` oracle).
     */
    fun describe(): String = buildString {
        for (pageId in pages.keys.sortedBy { it.value }) {
            append("page ").append(pageId).append(" parent=").append(parent(pageId)).append(" describes=").append(descriptionOf(pageId))
            append(" live=").append(liveTypesOf(pageId).map { it.value }.sorted())
            append(" named=").append(typesNamedOn(pageId).map { it.value }.sorted())
            append(" shown=").append(savedViewsShownOn(pageId).map { it.value }.sorted())
            append(" entries=").append(entries(pageId).entries.map { "${SubjectColumns.kind(it.key)}:${SubjectColumns.id(it.key)}=${it.value}" }.sorted())
            append('\n')
        }
        for (typeId in typeIds().sortedBy { it.value }) {
            append("type ").append(typeId).append(" values=").append(valueTypesOf(typeId).map { it.value }.sorted())
            append(" grants=").append(typeGrants(typeId).values.map { "${SubjectColumns.kind(it.subject)}:${SubjectColumns.id(it.subject)}=${it.schema}/${it.pages}" }.sorted())
            append('\n')
        }
        append("granted=").append(typesWithGrants().map { it.value }.sorted()).append('\n')
        for (savedViewId in savedViewIds().sortedBy { it.value }) {
            append("savedView ").append(savedViewId).append(" types=").append(typesNamedBy(savedViewId).map { it.value }.sorted()).append('\n')
        }
        append("members=").append(access.members.entries.map { "${it.key}=${it.value}" }.sorted()).append('\n')
        append("groupRoles=").append(access.groupRoles.entries.map { "${it.key}=${it.value}" }.sorted()).append('\n')
        append("blocked=").append(access.blocked.map { it.value }.sorted()).append('\n')
        append("mayAddAgents=").append(access.mayAddAgents.map { "${SubjectColumns.kind(it)}:${SubjectColumns.id(it)}" }.sorted()).append('\n')
        append("pageAgentAdders=").append(access.pageAgentAdders.flatMap { (pageId, subjects) -> subjects.map { "$pageId/${SubjectColumns.kind(it)}:${SubjectColumns.id(it)}" } }.sorted()).append('\n')
        append("settings=").append(settings).append('\n')
    }

    companion object {
        private fun <Key, Item> deepCopy(map: HashMap<Key, HashSet<Item>>): HashMap<Key, HashSet<Item>> {
            val copy = HashMap<Key, HashSet<Item>>(map.size * 2)
            for ((key, items) in map) if (items.isNotEmpty()) copy[key] = HashSet(items)
            return copy
        }

        fun empty(access: AccessState = AccessState.EMPTY, settings: WorkspaceSettings = WorkspaceSettings()): AccessIndex = AccessIndex(
            HashMap(), HashMap(), HashMap(), HashMap(), HashMap(), HashMap(), HashMap(), HashMap(), HashMap(), HashMap(), HashMap(),
            access, settings,
        )

        /**
         * Builds the index from the workspace file (startup, and the equivalence tests): the content tables' rows as
         * resolution needs them, and the access tables. Reads only what it keeps: database blocks, instance values.
         */
        fun load(executor: DriverSqlExecutor): AccessIndex {
            val access = loadAccessState(executor)
            val settings = AccessSchema.settingsOf(executor.queryBlocking(AccessSchema.SELECT_SETTINGS) { it.text(0) to it.text(1) }.toMap())
            val index = empty(access, settings)
            executor.queryBlocking(RowSql.SELECT_ALL_PAGES, readRow = RowSql::readPage).forEach(index::applyRow)
            executor.queryBlocking(RowSql.SELECT_ALL_TYPES, readRow = RowSql::readType).forEach(index::applyRow)
            executor.queryBlocking(RowSql.SELECT_ALL_PROPERTIES, readRow = RowSql::readProperty).forEach(index::applyRow)
            executor.queryBlocking(RowSql.SELECT_ALL_MEMBERSHIPS, readRow = RowSql::readMembership).forEach(index::applyRow)
            executor.queryBlocking(RowSql.SELECT_ALL_SAVED_VIEWS, readRow = RowSql::readSavedView).forEach(index::applyRow)
            executor.queryBlocking(
                "SELECT ${RowSql.BLOCK_COLUMNS} FROM blocks WHERE deleted = 0 AND text LIKE '```hiki-database%' ORDER BY id",
                readRow = RowSql::readBlock,
            ).forEach(index::applyRow)
            executor.queryBlocking(
                "SELECT ${RowSql.VALUE_COLUMNS} FROM property_values WHERE deleted = 0 AND instance_type_id IS NOT NULL ORDER BY id",
                readRow = RowSql::readValue,
            ).forEach(index::applyRow)
            index.commit()
            index.version = 0
            return index
        }

        fun loadAccessState(executor: DriverSqlExecutor): AccessState {
            val entries = HashMap<PageId, HashMap<Subject, AccessLevel>>()
            val propertyAccess = HashMap<PageId, HashMap<Subject, io.hiki.core.access.PropertyAccess>>()
            val pageAgentAdders = HashMap<PageId, HashSet<Subject>>()
            executor.queryBlocking(AccessSchema.SELECT_ENTRIES) { row ->
                val pageId = PageId(row.text(0))
                val subject = SubjectColumns.subject(row.text(1), row.text(2))
                entries.getOrPut(pageId) { HashMap() }[subject] = accessLevelOf(row.text(3))
                // Schema 15 (A16 "Property access per share"): null or unknown = the subject's default.
                val explicit = if (row.isNull(4)) null else io.hiki.core.access.PropertyAccess.ofWire(row.text(4))
                if (explicit != null && subject.carriesPropertyAccess) propertyAccess.getOrPut(pageId) { HashMap() }[subject] = explicit
                // Schema 24 (accounts.md 17, 2026-11-30): page-level "May add agents", people and groups above None only.
                val level = entries.getValue(pageId).getValue(subject)
                if (row.long(5) != 0L && level > AccessLevel.None && subject.mayHoldAgentFlag()) pageAgentAdders.getOrPut(pageId) { HashSet() } += subject
            }
            val grants = HashMap<TypeId, HashMap<Subject, TypeGrant>>()
            executor.queryBlocking(AccessSchema.SELECT_GRANTS) { row ->
                val typeId = TypeId(row.text(0))
                val subject = SubjectColumns.subject(row.text(1), row.text(2))
                grants.getOrPut(typeId) { HashMap() }[subject] = TypeGrant(typeId, subject, schemaLevelOf(row.text(3)), accessLevelOf(row.text(4)))
            }
            val members = executor.queryBlocking(AccessSchema.SELECT_MEMBERS) { row ->
                io.hiki.core.access.UserId(row.text(0)) to workspaceRoleOf(row.text(1))
            }.toMap()
            val groupRoles = executor.queryBlocking(AccessSchema.SELECT_GROUP_ROLES) { row ->
                io.hiki.core.access.GroupId(row.text(0)) to workspaceRoleOf(row.text(1))
            }.toMap()
            val blocked = executor.queryBlocking(AccessSchema.SELECT_BLOCKS) { row -> io.hiki.core.access.UserId(row.text(0)) }.toSet()
            val agentAdders = executor.queryBlocking(AccessSchema.SELECT_AGENT_ADDERS) { row -> SubjectColumns.subject(row.text(0), row.text(1)) }.toSet()
            val agentGrants = executor.queryBlocking(AccessSchema.SELECT_AGENT_GRANTS) { row ->
                io.hiki.core.access.AgentId(row.text(0)) to accessLevelOf(row.text(1))
            }.toMap()
            return AccessState(
                entries.mapValues { it.value.toMap() }, grants.mapValues { it.value.toMap() }, members, groupRoles, blocked, agentAdders, agentGrants,
                propertyAccess = propertyAccess.mapValues { it.value.toMap() },
                pageAgentAdders = pageAgentAdders.mapValues { it.value.toSet() },
            )
        }
    }
}

/**
 * The access state a reader uses (docs/accounts.md A18 step 1, G28): an immutable [tree] published by the writer with
 * the commit at server sequence [sequence], after the access command numbered [accessVersion] (`access_log`'s largest
 * id). A feed filters with it only if its own SQL read sees exactly the same pair; otherwise it takes the newer
 * snapshot and reads again.
 */
internal class AccessSnapshot(val sequence: Long, val accessVersion: Long, val tree: AccessIndex) {
    override fun toString(): String = "AccessSnapshot(sequence=$sequence, accessVersion=$accessVersion)"
}

/** [AccessSchema.SELECT_BULK_MARK] as a footprint's [io.hiki.core.operations.BulkMarkOrigin] and the recorded count. */
internal class StoredBulkMark(val origin: io.hiki.core.operations.BulkMarkOrigin, val rowCount: Long)

internal fun DriverSqlExecutor.bulkMark(mark: String): StoredBulkMark? =
    queryBlocking(AccessSchema.SELECT_BULK_MARK, listOf(SqlValue.Text(mark))) { row ->
        StoredBulkMark(
            io.hiki.core.operations.BulkMarkOrigin(TypeId(row.text(0)), if (row.isNull(1)) null else PageId(row.text(1))),
            row.long(2),
        )
    }.firstOrNull()
