package io.hiki.core.access

import io.hiki.core.model.PageId
import io.hiki.core.operations.OperationLimits

/*
 * Property access per share (docs/accounts.md A16, decided by the user 2026-11-21): what a principal **without
 * workspace access** may do with a page's property values. Each page entry carries a [PropertyAccess] next to its level
 * (null: the subject's default), inherited with the entry; this file resolves it per page. [AccessPolicy] is the one
 * place callers ask ([AccessPolicy.propertyAccess], [AccessPolicy.canViewPropertyValues],
 * [AccessPolicy.canEditPropertyValues], [AccessPolicy.canEditPageTypes]).
 */

/**
 * True if the principal has **workspace access**: a workspace member (any role), or an agent whose owner is one.
 * Everyone else (guests, link holders, organization members outside the workspace, their agents) is limited by property
 * access and never changes a page's types or own properties.
 */
val PrincipalFacts.hasWorkspaceAccess: Boolean
    get() = agent?.owner?.isMember ?: isMember

/** True if the principal is a member of the organization that owns the workspace (it holds an `OrgMembers` subject). */
val PrincipalFacts.isOrgMember: Boolean get() = subjects.any { it is Subject.OrgMembers }

/**
 * The property access an entry without a stored one gives (A16, 2026-11-21): links → [PropertyAccess.Hidden] here
 * (fail closed; their audience's default is [defaultLinkPropertyAccess], via [PrincipalFacts.linkPropertyDefaults]); everyone
 * in the organization ([Subject.OrgMembers]) → [PropertyAccess.Edit]; a person or group → Edit when the person is a
 * member of the owning organization ([orgMember]), else Read (guests).
 */
fun defaultPropertyAccess(subject: Subject, orgMember: Boolean): PropertyAccess = when (subject) {
    is Subject.Link -> PropertyAccess.Hidden
    is Subject.OrgMembers -> PropertyAccess.Edit
    else -> if (orgMember) PropertyAccess.Edit else PropertyAccess.Read
}

/**
 * [defaultPropertyAccess] for a subject [principal] holds; a link gives its audience's default
 * ([PrincipalFacts.linkPropertyDefaults]), or [PropertyAccess.Hidden] when the facts lack it (fail closed: a path that
 * forgets to fill the map never shows values to Anyone or Signed-in holders).
 */
fun defaultPropertyAccess(subject: Subject, principal: PrincipalFacts): PropertyAccess =
    if (subject is Subject.Link) principal.linkPropertyDefaults[subject.linkId] ?: PropertyAccess.Hidden
    else defaultPropertyAccess(subject, principal.isOrgMember)

/**
 * The property access a link without a stored one gives, by its audience (`LinkAudiences`; A16, decided by the user
 * 2026-11-21): Anyone with the link and Signed-in users → [PropertyAccess.Hidden]; Members of <organization> and Admins
 * of <organization> → [PropertyAccess.Read]. Never Edit. Unknown audiences → Hidden.
 */
fun defaultLinkPropertyAccess(audience: String?): PropertyAccess = when (audience) {
    io.hiki.core.accounts.LinkAudiences.ORG_MEMBERS, io.hiki.core.accounts.LinkAudiences.ADMINS -> PropertyAccess.Read
    else -> PropertyAccess.Hidden
}

/**
 * The property access a [level] allows with [chosen] as the entry's choice: Full → Edit (full access implies it), Edit →
 * [chosen], View or Comment → at most Read, None → Hidden.
 */
fun propertyAccessAt(level: AccessLevel, chosen: PropertyAccess): PropertyAccess = when {
    level >= AccessLevel.Full -> PropertyAccess.Edit
    level >= AccessLevel.Edit -> chosen
    level >= AccessLevel.View -> minOf(chosen, PropertyAccess.Read)
    else -> PropertyAccess.Hidden
}

/** What a level gives a principal with workspace access: values follow the level (members are unaffected). */
fun propertyAccessOfLevel(level: AccessLevel): PropertyAccess = propertyAccessAt(level, PropertyAccess.Edit)

/**
 * The principal's property access on every page of [levels] (its [resolveAll]) at once; pages not listed are
 * [PropertyAccess.Hidden]. Pure.
 *
 * - with workspace access (members, their agents): from the level alone ([propertyAccessOfLevel]);
 * - an agent of a non-member: the lower of its own level's and its owner's property access (the owner cap);
 * - otherwise per page: every subject's nearest entry gives `propertyAccessAt(its level, its stored value or its
 *   subject's default)`, a type grant's pages facet gives its level's ([propertyAccessOfLevel]); the highest wins,
 *   like levels (A13: union). A person-level restriction gives Hidden (the page is hidden anyway). A type
 *   description page follows its level.
 */
fun resolvePropertyAccessAll(facts: PrincipalFacts, tree: AccessTree, levels: AccessMap): Map<PageId, PropertyAccess> {
    if (!facts.resolvable) return emptyMap()
    val result = HashMap<PageId, PropertyAccess>()
    if (facts.hasWorkspaceAccess) {
        for ((pageId, level) in levels.asMap) {
            val access = propertyAccessOfLevel(level)
            if (access > PropertyAccess.Hidden) result[pageId] = access
        }
        return result
    }
    val agent = facts.agent
    if (agent != null) {
        val owner = resolvePropertyAccessAll(agent.owner, tree, resolveAll(agent.owner, tree))
        for ((pageId, level) in levels.asMap) {
            val access = minOf(propertyAccessOfLevel(level), owner[pageId] ?: PropertyAccess.Hidden)
            if (access > PropertyAccess.Hidden) result[pageId] = access
        }
        return result
    }
    val nearest = NearestPropertyAccess(facts, tree)
    for ((pageId, level) in levels.asMap) {
        if (level < AccessLevel.View) continue
        val access = if (tree.descriptionOf(pageId) != null) propertyAccessOfLevel(level) else nearest.combine(pageId, level)
        if (access > PropertyAccess.Hidden) result[pageId] = access
    }
    return result
}

/** One page's property access for [facts] ([resolvePropertyAccessAll] pointwise). */
fun resolvePropertyAccess(facts: PrincipalFacts, pageId: PageId, tree: AccessTree): PropertyAccess {
    val level = resolveAccess(facts, pageId, tree)
    if (level < AccessLevel.View) return PropertyAccess.Hidden
    return resolvePropertyAccessAll(facts, tree, AccessMap(mapOf(pageId to level)))[pageId] ?: PropertyAccess.Hidden
}

/**
 * The nearest entry per subject with its property access, memoized top-down like [NearestEntries], for a principal
 * without workspace access.
 */
private class NearestPropertyAccess(private val facts: PrincipalFacts, private val tree: AccessTree) {
    private class Grant(val level: AccessLevel, val access: PropertyAccess)

    private class Inherited(val grants: Map<Subject, Grant>, val ancestors: Int)

    private val memo = HashMap<PageId, Inherited?>()
    private val top = Inherited(emptyMap(), -1)

    fun combine(pageId: PageId, pageLevel: AccessLevel): PropertyAccess {
        val grants = of(pageId) ?: return PropertyAccess.Hidden
        for (subject in facts.subjects) {
            if (subject is Subject.User && grants[subject]?.level == AccessLevel.None) return PropertyAccess.Hidden
        }
        var result = PropertyAccess.Hidden
        for ((subject, grant) in grants) {
            val access = propertyAccessAt(capFor(subject, grant.level), grant.access)
            if (access > result) result = access
        }
        for (typeId in tree.liveTypesOf(pageId)) {
            val typeGrants = tree.typeGrants(typeId)
            if (typeGrants.isEmpty()) continue
            for (subject in facts.subjects) {
                val grant = typeGrants[subject] ?: continue
                val access = propertyAccessOfLevel(capFor(subject, grant.pages))
                if (access > result) result = access
            }
        }
        return minOf(result, propertyAccessOfLevel(pageLevel))
    }

    private fun of(pageId: PageId): Map<Subject, Grant>? {
        if (!memo.containsKey(pageId)) fill(pageId)
        return memo[pageId]?.grants
    }

    private fun fill(pageId: PageId) {
        val path = ArrayList<PageId>()
        val onPath = HashSet<PageId>()
        var base: Inherited? = top
        var current: PageId? = pageId
        while (current != null) {
            if (memo.containsKey(current)) {
                base = memo[current]
                break
            }
            if (!onPath.add(current)) {
                base = null
                break
            }
            path.add(current)
            val parent = tree.parent(current)
            current = if (parent != null && tree.exists(parent)) parent else null
        }
        for (index in path.indices.reversed()) {
            val page = path[index]
            val inherited = base
            val own = if (inherited == null || inherited.ancestors + 1 > OperationLimits.MAX_TREE_DEPTH) {
                null
            } else {
                val entries = tree.entries(page).filterKeys { it in facts.subjects }
                if (entries.isEmpty()) {
                    Inherited(inherited.grants, inherited.ancestors + 1)
                } else {
                    val grants = HashMap(inherited.grants)
                    for ((subject, level) in entries) {
                        val chosen = tree.propertyAccessOf(page, subject) ?: defaultPropertyAccess(subject, facts)
                        grants[subject] = Grant(level, chosen)
                    }
                    Inherited(grants, inherited.ancestors + 1)
                }
            }
            memo[page] = own
            base = own
        }
    }
}
