package io.hiki.core.access

import io.hiki.core.databases.SavedViewId
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import kotlin.random.Random

/** An [AccessTree] given as plain maps: the test fixture of docs/accounts.md A14. */
data class FixtureAccessTree(
    /** Every existing page and its parent (which may be missing, or form a cycle, in corrupt fixtures). */
    val parents: Map<PageId, PageId?>,
    val entryMap: Map<PageId, Map<Subject, AccessLevel>> = emptyMap(),
    val liveTypes: Map<PageId, Set<TypeId>> = emptyMap(),
    val grants: Map<TypeId, Map<Subject, TypeGrant>> = emptyMap(),
    val descriptions: Map<PageId, TypeId> = emptyMap(),
    val namedOnPage: Map<PageId, Set<TypeId>> = emptyMap(),
    val savedViewsOnPage: Map<PageId, Set<SavedViewId>> = emptyMap(),
    val savedViewTypes: Map<SavedViewId, Set<TypeId>> = emptyMap(),
    val propertyTypes: Map<TypeId, Set<TypeId>> = emptyMap(),
    /** Entries' stored property access (A16, 2026-11-21); missing: the subject's default. */
    val propertyAccessMap: Map<PageId, Map<Subject, PropertyAccess>> = emptyMap(),
    /** Entries carrying the page-level "May add agents" (accounts.md 17, 2026-11-30). */
    val agentFlags: Map<PageId, Set<Subject>> = emptyMap(),
) : AccessTree {
    override fun propertyAccessOf(pageId: PageId, subject: Subject): PropertyAccess? = propertyAccessMap[pageId]?.get(subject)

    override fun mayAddAgentsOf(pageId: PageId, subject: Subject): Boolean = agentFlags[pageId]?.contains(subject) == true

    override fun exists(pageId: PageId): Boolean = pageId in parents

    override fun parent(pageId: PageId): PageId? = parents[pageId]

    override fun entries(pageId: PageId): Map<Subject, AccessLevel> = entryMap[pageId].orEmpty()

    override fun liveTypesOf(pageId: PageId): Set<TypeId> = liveTypes[pageId].orEmpty()

    override fun typeGrants(typeId: TypeId): Map<Subject, TypeGrant> = grants[typeId].orEmpty()

    override fun descriptionOf(pageId: PageId): TypeId? = descriptions[pageId]

    override fun pageIds(): Collection<PageId> = parents.keys

    override fun typesWithGrants(): Collection<TypeId> = grants.keys

    override fun typesNamedOn(pageId: PageId): Set<TypeId> = namedOnPage[pageId].orEmpty()

    override fun savedViewsShownOn(pageId: PageId): Set<SavedViewId> = savedViewsOnPage[pageId].orEmpty()

    override fun typesNamedBy(savedViewId: SavedViewId): Set<TypeId> = savedViewTypes[savedViewId].orEmpty()

    override fun valueTypesOf(typeId: TypeId): Set<TypeId> = propertyTypes[typeId].orEmpty()

    override fun typeIds(): Collection<TypeId> = (
        liveTypes.values.flatten() + grants.keys + descriptions.values + namedOnPage.values.flatten() +
            savedViewTypes.values.flatten() + propertyTypes.keys + propertyTypes.values.flatten()
        ).distinct()

    override fun savedViewIds(): Collection<SavedViewId> = (savedViewTypes.keys + savedViewsOnPage.values.flatten()).distinct()

    fun withEntry(pageId: PageId, subject: Subject, level: AccessLevel?): FixtureAccessTree {
        val own = entries(pageId).toMutableMap()
        if (level == null) own.remove(subject) else own[subject] = level
        return copy(entryMap = entryMap + (pageId to own.toMap()))
    }

    fun withParent(pageId: PageId, parentId: PageId?): FixtureAccessTree = copy(parents = parents + (pageId to parentId))
}

object AccessFixtures {
    fun page(number: Int): PageId = PageId("00000000-0000-7000-8000-" + number.toString(16).padStart(12, '0'))

    fun type(number: Int): TypeId = TypeId("00000000-0000-7000-9000-" + number.toString(16).padStart(12, '0'))

    fun savedView(number: Int): SavedViewId = SavedViewId("00000000-0000-7000-a000-" + number.toString(16).padStart(12, '0'))

    val ana = Subject.User(UserId("ana"))
    val ben = Subject.User(UserId("ben"))
    val cleo = Subject.User(UserId("cleo"))
    val link = Subject.Link(LinkId("link-1"))
    val otherLink = Subject.Link(LinkId("link-2"))
    val org = Subject.OrgMembers(OrgId("org-1"))
    val group = Subject.Group(GroupId("group-1"))
    val otherGroup = Subject.Group(GroupId("group-2"))

    /** The nine subjects random fixtures draw from (A14's "≤ 8 subjects", plus a second group for §7a). */
    val subjects: List<Subject> = listOf(ana, ben, cleo, link, otherLink, org, group, otherGroup, Subject.WorkspaceMembers)

    fun member(role: WorkspaceRole, vararg extra: Subject, settings: WorkspaceSettings = WorkspaceSettings()) =
        PrincipalFacts(setOf(ana, Subject.WorkspaceMembers) + extra, role, settings)

    fun guest(vararg subjects: Subject) = PrincipalFacts(subjects.toSet(), workspaceRole = null)
}

/**
 * A random access tree: up to [maxPages] pages, random entries over [AccessFixtures.subjects], types, type grants,
 * trashed pages are just pages (trash doesn't change access). With [corrupt], some parents point to later pages
 * (cycles) or to missing pages. With [descriptions], a few pages describe types.
 */
fun randomAccessTree(random: Random, maxPages: Int, corrupt: Boolean = false, descriptions: Boolean = false): FixtureAccessTree {
    val pageCount = random.nextInt(1, maxPages + 1)
    val pages = List(pageCount) { AccessFixtures.page(it + 1) }
    val types = List(4) { AccessFixtures.type(it + 1) }
    val parents = LinkedHashMap<PageId, PageId?>()
    for ((index, pageId) in pages.withIndex()) {
        parents[pageId] = when {
            corrupt && random.nextInt(20) == 0 -> pages[random.nextInt(pages.size)] // may be later: a cycle
            corrupt && random.nextInt(30) == 0 -> AccessFixtures.page(10_000 + index) // missing parent
            index == 0 || random.nextInt(5) == 0 -> null
            else -> pages[random.nextInt(index)]
        }
    }
    val entries = HashMap<PageId, MutableMap<Subject, AccessLevel>>()
    repeat(random.nextInt(0, pageCount * 2 + 1)) {
        val pageId = pages[random.nextInt(pages.size)]
        val subject = AccessFixtures.subjects[random.nextInt(AccessFixtures.subjects.size)]
        entries.getOrPut(pageId) { HashMap() }[subject] = AccessLevel.entries[random.nextInt(AccessLevel.entries.size)]
    }
    val liveTypes = pages.filter { random.nextInt(4) == 0 }.associateWith { types.filter { random.nextInt(3) == 0 }.toSet() }
    val grants = types.filter { random.nextBoolean() }.associateWith { typeId ->
        AccessFixtures.subjects.filter { random.nextInt(4) == 0 }.associateWith { subject ->
            TypeGrant(typeId, subject, SchemaLevel.entries[random.nextInt(3)], AccessLevel.entries[random.nextInt(AccessLevel.entries.size)])
        }
    }.filterValues { it.isNotEmpty() }
    val describedPages = if (descriptions) {
        types.filter { random.nextInt(3) == 0 }.associateBy { AccessFixtures.page(20_000 + it.value.takeLast(2).toInt(16)) }
    } else {
        emptyMap()
    }
    for (pageId in describedPages.keys) parents[pageId] = null
    val named = pages.filter { random.nextInt(6) == 0 }.associateWith { setOf(types[random.nextInt(types.size)]) }
    val propertyTypes = types.filter { random.nextInt(3) == 0 }.associateWith { setOf(types[random.nextInt(types.size)]) }
    return FixtureAccessTree(
        parents = parents,
        entryMap = entries.mapValues { it.value.toMap() },
        liveTypes = liveTypes,
        grants = grants,
        descriptions = describedPages,
        namedOnPage = named,
        propertyTypes = propertyTypes,
    )
}

fun randomPrincipal(random: Random): PrincipalFacts {
    val role = if (random.nextInt(3) == 0) null else WorkspaceRole.entries[random.nextInt(WorkspaceRole.entries.size)]
    val subjects = AccessFixtures.subjects.filter { it != Subject.WorkspaceMembers && random.nextInt(3) == 0 }.toMutableSet()
    if (role != null) subjects += Subject.WorkspaceMembers
    return PrincipalFacts(
        subjects = subjects,
        workspaceRole = role,
        settings = WorkspaceSettings(editorsMayShare = random.nextBoolean(), editorsMayEditSchema = random.nextBoolean()),
        active = random.nextInt(20) != 0,
        // §7a GR13: blocked principals, Admins included (the injected state mutation 12 needs).
        blocked = if (random.nextInt(15) == 0) BlockedBy.Workspace else null,
        // A16 (2026-11-21): held links' audience defaults, sometimes missing (fail closed).
        linkPropertyDefaults = subjects.filterIsInstance<Subject.Link>().filter { random.nextInt(3) != 0 }
            .associate { it.linkId to PropertyAccess.entries[random.nextInt(PropertyAccess.entries.size)] },
    )
}

/**
 * The deliberately naive reference implementation of docs/accounts.md A14 and A16: every ancestor listed, every
 * subject and type enumerated, nothing cached or shared with the production code.
 */
object NaiveAccess {
    private const val MAX_ANCESTORS = 256

    /** The page and its ancestors, nearest first; null if there are more than [MAX_ANCESTORS] ancestors (or a cycle). */
    fun chain(pageId: PageId, tree: AccessTree): List<PageId>? {
        val chain = mutableListOf(pageId)
        while (true) {
            val parent = tree.parent(chain.last())
            if (parent == null || !tree.exists(parent)) return chain
            if (chain.size - 1 >= MAX_ANCESTORS) return null
            chain.add(parent)
        }
    }

    fun level(facts: PrincipalFacts, pageId: PageId, tree: AccessTree): AccessLevel {
        if (!facts.active || !tree.exists(pageId)) return AccessLevel.None
        if (facts.blocked != null) return AccessLevel.None // GR13 step 1: before the description page and Admin
        val describedType = tree.descriptionOf(pageId)
        if (describedType != null) {
            return when (schema(facts, describedType, tree)) {
                SchemaLevel.None -> AccessLevel.None
                SchemaLevel.View -> AccessLevel.View
                SchemaLevel.Edit -> AccessLevel.Edit
            }
        }
        if (facts.workspaceRole == WorkspaceRole.Admin) return AccessLevel.Full
        val chain = chain(pageId, tree) ?: return AccessLevel.None
        fun nearest(subject: Subject): AccessLevel? = chain.firstNotNullOfOrNull { tree.entries(it)[subject] }
        // GR13 step 4 (GR12 q6, decided): a person's own "No access" beats every route of theirs.
        if (facts.subjects.any { it is Subject.User && nearest(it) == AccessLevel.None }) return AccessLevel.None
        fun linkCap(subject: Subject, level: AccessLevel) =
            if (subject is Subject.Link && level == AccessLevel.Full) AccessLevel.Edit else level
        val candidates = mutableListOf<AccessLevel>()
        val role = facts.workspaceRole
        if (role != null) {
            val baseline = when (role) {
                WorkspaceRole.Admin -> AccessLevel.Full
                WorkspaceRole.Editor -> if (facts.settings.editorsMayShare) AccessLevel.Full else AccessLevel.Edit
                WorkspaceRole.Commenter -> AccessLevel.Comment
                WorkspaceRole.Viewer -> AccessLevel.View
            }
            val cap = nearest(Subject.WorkspaceMembers)
            candidates += if (cap == null) baseline else minOf(cap, baseline)
        }
        for (subject in facts.subjects) {
            if (subject == Subject.WorkspaceMembers) continue
            nearest(subject)?.let { candidates += linkCap(subject, it) }
        }
        for (typeId in tree.liveTypesOf(pageId)) {
            for (subject in facts.subjects) {
                tree.typeGrants(typeId)[subject]?.let { candidates += linkCap(subject, it.pages) }
            }
        }
        return candidates.maxOrNull() ?: AccessLevel.None
    }

    /**
     * The property access (A16 "Property access per share", 2026-11-21), naively: members follow their level; others
     * take the highest over every subject's nearest entry (its level's allowance of its stored value or default) and
     * every type grant's pages facet, at most their level's. Not for agents.
     */
    fun propertyAccess(facts: PrincipalFacts, pageId: PageId, tree: AccessTree): PropertyAccess {
        val level = level(facts, pageId, tree)
        fun ofLevel(of: AccessLevel) = when {
            of >= AccessLevel.Edit -> PropertyAccess.Edit
            of >= AccessLevel.View -> PropertyAccess.Read
            else -> PropertyAccess.Hidden
        }
        if (level < AccessLevel.View) return PropertyAccess.Hidden
        if (facts.workspaceRole != null || tree.descriptionOf(pageId) != null) return ofLevel(level)
        val chain = chain(pageId, tree) ?: return PropertyAccess.Hidden
        val orgMember = facts.subjects.any { it is Subject.OrgMembers }
        var best = PropertyAccess.Hidden
        for (subject in facts.subjects) {
            val holder = chain.firstOrNull { subject in tree.entries(it) } ?: continue
            var entryLevel = tree.entries(holder).getValue(subject)
            if (subject is Subject.Link && entryLevel == AccessLevel.Full) entryLevel = AccessLevel.Edit
            val chosen = tree.propertyAccessOf(holder, subject) ?: when (subject) {
                // The link's audience default from the facts; missing: Hidden (fail closed).
                is Subject.Link -> facts.linkPropertyDefaults[subject.linkId] ?: PropertyAccess.Hidden
                is Subject.OrgMembers -> PropertyAccess.Edit
                else -> if (orgMember) PropertyAccess.Edit else PropertyAccess.Read
            }
            val allowed = when {
                entryLevel == AccessLevel.Full -> PropertyAccess.Edit
                entryLevel == AccessLevel.Edit -> chosen
                entryLevel >= AccessLevel.View -> minOf(chosen, PropertyAccess.Read)
                else -> PropertyAccess.Hidden
            }
            best = maxOf(best, allowed)
        }
        for (typeId in tree.liveTypesOf(pageId)) {
            for (subject in facts.subjects) {
                tree.typeGrants(typeId)[subject]?.let { best = maxOf(best, ofLevel(it.pages)) }
            }
        }
        return minOf(best, ofLevel(level))
    }

    fun ordinaryVisiblePages(facts: PrincipalFacts, tree: AccessTree): List<PageId> =
        tree.pageIds().filter { tree.descriptionOf(it) == null && level(facts, it, tree) >= AccessLevel.View }

    fun closure(facts: PrincipalFacts, tree: AccessTree): Set<TypeId> {
        if (!facts.active || facts.blocked != null) return emptySet()
        val result = HashSet<TypeId>()
        for (pageId in ordinaryVisiblePages(facts, tree)) {
            result += tree.liveTypesOf(pageId)
            result += tree.typesNamedOn(pageId)
            for (savedViewId in tree.savedViewsShownOn(pageId)) result += tree.typesNamedBy(savedViewId)
        }
        for (typeId in tree.typesWithGrants()) {
            for (subject in facts.subjects) {
                val grant = tree.typeGrants(typeId)[subject] ?: continue
                if (grant.schema != SchemaLevel.None || grant.pages != AccessLevel.None) result += typeId
            }
        }
        while (true) {
            val more = result.flatMap { tree.valueTypesOf(it) }.filter { it !in result }
            if (more.isEmpty()) return result
            result += more
        }
    }

    fun schema(facts: PrincipalFacts, typeId: TypeId, tree: AccessTree): SchemaLevel {
        if (!facts.active || facts.blocked != null) return SchemaLevel.None
        val role = facts.workspaceRole
        if (role == WorkspaceRole.Admin || (role == WorkspaceRole.Editor && facts.settings.editorsMayEditSchema)) return SchemaLevel.Edit
        // G24 (AccessDisclosure.LINKS_MAY_EDIT_SCHEMA): a link's schema facet counts at most as View.
        val granted = facts.subjects.mapNotNull { subject ->
            val schema = tree.typeGrants(typeId)[subject]?.schema ?: return@mapNotNull null
            if (subject is Subject.Link && !AccessDisclosure.LINKS_MAY_EDIT_SCHEMA) minOf(schema, SchemaLevel.View) else schema
        }.maxOrNull() ?: SchemaLevel.None
        if (granted == SchemaLevel.Edit) return SchemaLevel.Edit
        if (role != null) return SchemaLevel.View
        if (typeId in closure(facts, tree)) return SchemaLevel.View
        return granted
    }

    fun canEditSchema(facts: PrincipalFacts, typeId: TypeId, tree: AccessTree): Boolean = schema(facts, typeId, tree) == SchemaLevel.Edit

    fun has(facts: PrincipalFacts, capability: WorkspaceCapability): Boolean {
        if (!facts.active || facts.blocked != null) return false
        val role = facts.workspaceRole
        return when (capability) {
            WorkspaceCapability.CreateTopLevel, WorkspaceCapability.EditSavedViews -> role == WorkspaceRole.Admin || role == WorkspaceRole.Editor
            WorkspaceCapability.EditSchema -> role == WorkspaceRole.Admin || (role == WorkspaceRole.Editor && facts.settings.editorsMayEditSchema)
        }
    }
}
