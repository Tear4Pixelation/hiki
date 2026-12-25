package io.hiki.server.publish

import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.OrgId
import io.hiki.core.export.MathKey
import io.hiki.core.export.PublishReview
import io.hiki.core.export.SiteExport
import io.hiki.core.files.FileId
import io.hiki.core.files.FileReferences
import io.hiki.core.files.ImageFormat
import io.hiki.core.markdown.FileLinkSyntax
import io.hiki.core.model.PageId
import io.hiki.core.model.isValidUuid
import io.hiki.core.model.newUuidV7
import io.hiki.core.publish.PublicationStatuses
import io.hiki.core.publish.PublicationWire
import io.hiki.core.publish.PublishAvailabilities
import io.hiki.core.publish.PublishBody
import io.hiki.core.publish.PublishBundle
import io.hiki.core.publish.PublishRefusals
import io.hiki.core.publish.PublishResultResponse
import io.hiki.core.publish.PublishRoles
import io.hiki.core.publish.PublishScopes
import io.hiki.core.publish.PublishStateResponse
import io.hiki.core.publish.PublishedPageWire
import io.hiki.core.publish.PublishedVersionWire
import io.hiki.core.publish.SiteSlugs
import io.hiki.core.publish.SlugCheckResponse
import io.hiki.core.publish.GrantedAddressWire
import io.hiki.core.publish.PathCheckReasons
import io.hiki.core.publish.PathCheckResponse
import io.hiki.core.publish.PathClashWire
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.AccountsSql
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.audit
import io.hiki.server.files.FileStore
import io.hiki.server.publish.AddressStore.address
import io.hiki.server.publish.AddressStore.addressesGrantedTo
import io.hiki.server.publish.AddressStore.grantOf
import io.hiki.server.publish.PublishStore.forgetRetiredPath
import io.hiki.server.publish.PublishStore.lastAddressOf
import io.hiki.server.publish.PublishStore.pinPageSlug
import io.hiki.server.publish.PublishStore.pinnedPageSlugs
import io.hiki.server.publish.PublishStore.unpinPageSlugs
import io.hiki.server.publish.PublishStore.publicationsOn
import io.hiki.server.publish.PublishStore.retirePath
import io.hiki.server.publish.PublishStore.setLastAddress
import io.hiki.server.publish.PublishStore.blobReferenced
import io.hiki.server.publish.PublishStore.filesOf
import io.hiki.server.publish.PublishStore.forgetRetiredSlug
import io.hiki.server.publish.PublishStore.setVersionIteration
import io.hiki.server.publish.PublishStore.insertFile
import io.hiki.server.publish.PublishStore.insertPage
import io.hiki.server.publish.PublishStore.insertPublication
import io.hiki.server.publish.PublishStore.insertVersion
import io.hiki.server.publish.PublishStore.labelTaken
import io.hiki.server.publish.PublishStore.modelJson
import io.hiki.server.publish.PublishStore.pagesOf
import io.hiki.server.publish.PublishStore.publication
import io.hiki.server.publish.PublishStore.publicationByRoot
import io.hiki.server.publish.PublishStore.publicationBySlug
import io.hiki.server.publish.PublishStore.publicationsOf
import io.hiki.server.publish.PublishStore.releaseExpiredSlugs
import io.hiki.server.publish.PublishStore.rememberPageSlug
import io.hiki.server.publish.PublishStore.retireSlug
import io.hiki.server.publish.PublishStore.setVersionDeleted
import io.hiki.server.publish.PublishStore.setWorkspaceAllowsPublishing
import io.hiki.server.publish.PublishStore.uniqueBytes
import io.hiki.server.publish.PublishStore.updatePublication
import io.hiki.server.publish.PublishStore.version
import io.hiki.server.publish.PublishStore.versionsOf
import io.hiki.server.publish.PublishStore.workspaceAllowsPublishing
import io.hiki.server.publish.PublishStore.workspaceBytes
import io.hiki.server.workspaces.OpenWorkspace
import io.hiki.server.workspaces.StorageQuotas
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/** A publish API answer: the value, or a refusal (HTTP [status], `error`, optional `reason`). */
internal sealed interface PublishOutcome<out Value> {
    data class Ok<Value>(val value: Value) : PublishOutcome<Value>

    data class Refused(val status: Int, val error: String, val reason: String? = null) : PublishOutcome<Nothing>

    companion object {
        val NOT_FOUND: Refused = Refused(404, "notFound")

        fun readOnly(reason: String): Refused = Refused(403, "readOnly", reason)

        fun notPossible(reason: String): Refused = Refused(409, "notPossible", reason)

        fun invalid(reason: String): Refused = Refused(400, "invalid", reason)
    }
}

/**
 * Publishing (docs/publish.md): the authenticated side (state, publish, versions, rollback, unpublish, settings) and
 * what the anonymous routes need. **The app gathers, the server renders**: a bundle is checked (the caller has Full on
 * the root, a workspace Admin for the whole workspace; every page is in the scope and visible to the caller; every
 * image is the workspace's), then `SiteExport` writes the HTML and the files are stored as content-hashed blobs.
 */
internal class PublishService(
    private val accounts: Accounts,
    private val blobs: PublishedBlobs,
    private val quotas: StorageQuotas?,
    private val clock: Clock,
) {
    private val database get() = accounts.database
    private val origin = accounts.config.publicOrigin.trimEnd('/')
    val host: String = accounts.config.serverName

    fun siteAddress(slug: String): String = "$origin/p/$slug/"

    fun versionAddress(slug: String, label: String): String = "${siteAddress(slug)}v/${SiteSlugs.labelSegment(label)}/"

    // ---- Who may publish ----

    /** Whether publishing is allowed for [workspaceId] by the server, its organization and the workspace itself. */
    suspend fun availability(workspaceId: String): String {
        val registered = accounts.workspaces.registered(workspaceId)
        val orgId = registered?.takeIf { it.ownerKind == "org" }?.ownerId
        val organization = orgId?.let { accounts.organizations.organization(OrgId(it)) }
        return database.transaction {
            when {
                setting(PublishSettings.SERVER_ALLOW) == "false" -> PublishAvailabilities.SERVER_OFF
                organization != null && !organization.settings.allowPublishing -> PublishAvailabilities.ORGANIZATION_OFF
                !workspaceAllowsPublishing(workspaceId) -> PublishAvailabilities.WORKSPACE_OFF
                else -> PublishAvailabilities.AVAILABLE
            }
        }
    }

    private fun policyOf(open: OpenWorkspace, principalKey: String): AccessPolicy {
        val tree = open.service.accessSnapshot.tree
        return AccessPolicy(open.principals.factsOf(principalKey, tree.access, tree.settings), tree)
    }

    /** May the caller manage [publication] (Full on its root; a workspace Admin for a workspace site)? */
    private fun mayManage(policy: AccessPolicy, publication: Publication): PublishOutcome.Refused? {
        val root = publication.rootPageId
        return when {
            root == null -> if (policy.canAdministerWorkspace) null else PublishOutcome.readOnly(PublishRefusals.NEEDS_ADMIN)
            !policy.canView(PageId(root)) -> PublishOutcome.NOT_FOUND
            !policy.canShare(PageId(root)) -> PublishOutcome.readOnly(PublishRefusals.NEEDS_FULL_ACCESS)
            else -> null
        }
    }

    /** May the caller see [publication] at all (its root page; a workspace site: every member)? */
    private fun maySee(policy: AccessPolicy, publication: Publication): Boolean =
        publication.rootPageId?.let { policy.canView(PageId(it)) } ?: policy.facts.workspaceRole != null

    // ---- State ----

    suspend fun state(open: OpenWorkspace, principalKey: String, pageId: PageId?): PublishOutcome<PublishStateResponse> {
        val policy = policyOf(open, principalKey)
        if (pageId != null && !policy.canView(pageId)) return PublishOutcome.NOT_FOUND
        val availability = availability(open.id)
        val role = when {
            pageId != null && policy.canShare(pageId) && policy.canAdministerWorkspace -> PublishRoles.ADMIN
            pageId != null && policy.canShare(pageId) -> PublishRoles.FULL
            pageId == null && policy.canAdministerWorkspace -> PublishRoles.ADMIN
            else -> PublishRoles.READ_ONLY
        }
        val response = database.transaction {
            val sites = publicationsOf(open.id).filter { maySee(policy, it) }.map { wireOf(it) { pageId -> isValidUuid(pageId) && policy.canView(PageId(pageId)) } }
            val granted = addressesGrantedTo(open.id)
            val lastUsed = lastAddressOf(open.id)?.takeIf { id -> granted.any { it.id == id && it.ready } }
            PublishStateResponse(
                availability, role, host, sites, workspaceAllowsPublishing(open.id),
                addresses = granted.map { GrantedAddressWire(it.id, it.host, it.ready) },
                lastUsedAddressId = lastUsed,
                publicOrigin = origin,
            )
        }
        return PublishOutcome.Ok(response)
    }

    // ---- Addresses (docs/publish.md §11) ----

    /** The site's URL: `https://<host>/p/<slug>/`, or on its custom address `https://<host>/<path>/`. */
    private fun AccountsSql.siteUrlOf(publication: Publication): String {
        val addressId = publication.addressId ?: return siteAddress(publication.slug.orEmpty())
        val address = address(addressId) ?: return siteAddress(publication.slug.orEmpty())
        return AddressService.siteUrlOf(address.host, publication.slug.orEmpty(), origin)
    }

    private fun AccountsSql.servingVersionOf(publication: Publication): String? =
        publication.liveVersionId ?: versionsOf(publication.id).firstOrNull()?.id

    /**
     * May [path] be a site path on [addressId] (null: `/p/`) for site [publicationId] (null: a new one)? On a custom
     * address the path may not equal, contain or sit inside another site's path, nor overlap a page address of the
     * site at the bare host (and a bare-host site's own page addresses may not overlap another site's path), so every
     * URL belongs to exactly one site (§11.2, 11.8.2). [canView]: titles only of pages the caller may see.
     */
    internal fun AccountsSql.sitePathClash(addressId: String?, path: String, publicationId: String?, canView: (String) -> Boolean): PathCheckResponse {
        if (addressId == null) {
            if (!SiteSlugs.isValidSiteSlug(path)) return PathCheckResponse(false, PathCheckReasons.INVALID)
            val owner = publicationBySlug(path)
            return when {
                owner == null || owner.id == publicationId -> PathCheckResponse(true)
                else -> PathCheckResponse(
                    false, if (owner.status == PublicationStatuses.UNPUBLISHED) PathCheckReasons.RESERVED else PathCheckReasons.TAKEN,
                    PathClashWire("site", path, owner.siteName.takeIf { maySeeSite(owner, canView) }),
                )
            }
        }
        if (!SiteSlugs.isValidSitePath(path)) return PathCheckResponse(false, PathCheckReasons.INVALID)
        val own = publicationId?.let { publication(it) }
        for (other in publicationsOn(addressId)) {
            if (other.id == publicationId) continue
            val otherPath = other.slug ?: continue
            val otherName = other.siteName.takeIf { maySeeSite(other, canView) }
            if (otherPath == path) {
                val reason = if (other.status == PublicationStatuses.UNPUBLISHED) PathCheckReasons.RESERVED else PathCheckReasons.TAKEN
                return PathCheckResponse(false, reason, PathClashWire("site", otherPath, otherName))
            }
            if (SiteSlugs.pathsOverlap(otherPath, path)) return PathCheckResponse(false, PathCheckReasons.OVERLAPS_SITE, PathClashWire("site", otherPath, otherName))
            if (otherPath.isEmpty()) {
                val page = servingVersionOf(other)?.let { version -> pagesOf(version).firstOrNull { it.slug.isNotEmpty() && SiteSlugs.pathsOverlap(it.slug, path) } }
                if (page != null) return PathCheckResponse(false, PathCheckReasons.OVERLAPS_PAGE, PathClashWire("page", page.slug, page.title.takeIf { canView(page.pageId) }))
            }
            if (path.isEmpty() && own != null) {
                val page = servingVersionOf(own)?.let { version -> pagesOf(version).firstOrNull { it.slug.isNotEmpty() && SiteSlugs.pathsOverlap(it.slug, otherPath) } }
                if (page != null) return PathCheckResponse(false, PathCheckReasons.OVERLAPS_PAGE, PathClashWire("site", otherPath, otherName))
            }
        }
        return PathCheckResponse(true)
    }

    /** May [address] be the address of [pageId] in [publication] (11.8.8)? Unique in the site, clear of other sites. */
    internal fun AccountsSql.pageAddressClash(publication: Publication, pageId: String, address: String, canView: (String) -> Boolean): PathCheckResponse {
        if (!SiteSlugs.isValidPageAddress(address)) return PathCheckResponse(false, PathCheckReasons.INVALID)
        val versionId = servingVersionOf(publication)
        val taken = versionId?.let { version -> pagesOf(version).firstOrNull { it.slug == address && it.pageId != pageId } }
        if (taken != null) return PathCheckResponse(false, PathCheckReasons.TAKEN, PathClashWire("page", taken.slug, taken.title.takeIf { canView(taken.pageId) }))
        val addressId = publication.addressId
        if (addressId != null && publication.slug == "") {
            for (other in publicationsOn(addressId)) {
                val otherPath = other.slug ?: continue
                if (other.id == publication.id || otherPath.isEmpty()) continue
                if (SiteSlugs.pathsOverlap(otherPath, address)) {
                    return PathCheckResponse(false, PathCheckReasons.OVERLAPS_SITE, PathClashWire("site", otherPath, other.siteName.takeIf { maySeeSite(other, canView) }))
                }
            }
        }
        return PathCheckResponse(true)
    }

    private fun maySeeSite(publication: Publication, canView: (String) -> Boolean): Boolean = publication.rootPageId?.let(canView) ?: true

    /** The other sites' paths on [addressId] (for page addresses of a bare-host site there). */
    private fun AccountsSql.otherSitePaths(addressId: String, publicationId: String?): List<String> =
        publicationsOn(addressId).filter { it.id != publicationId }.mapNotNull { it.slug?.takeIf(String::isNotEmpty) }

    /** `GET …/publish/path-check`: a site path, or (with [pageId]) a page address of [publicationId]. */
    /** Null (404) for anyone who isn't a member of the workspace: a guest never publishes here. */
    suspend fun checkPath(open: OpenWorkspace, principalKey: String, addressId: String?, typedPath: String, publicationId: String?, pageId: String?): PathCheckResponse? {
        val policy = policyOf(open, principalKey)
        if (policy.facts.workspaceRole == null) return null
        val canView = { id: String -> isValidUuid(id) && policy.canView(PageId(id)) }
        val path = if (addressId == null && pageId == null) typedPath.trim() else SiteSlugs.normalizePath(typedPath)
        return database.transaction {
            if (pageId != null) {
                val publication = publicationId?.let { publication(it) }?.takeIf { it.workspaceId == open.id && maySee(policy, it) }
                    ?: return@transaction PathCheckResponse(false, PathCheckReasons.INVALID)
                return@transaction pageAddressClash(publication, pageId, path, canView)
            }
            if (addressId != null && !isGrantedHere(addressId, open.id)) return@transaction PathCheckResponse(false, PathCheckReasons.NOT_GRANTED)
            releaseExpiredSlugs(clock.now().toEpochMilliseconds() - RESERVATION.inWholeMilliseconds)
            sitePathClash(addressId, path, publicationId?.takeIf { id -> publication(id)?.workspaceId == open.id }, canView)
        }
    }

    private fun AccountsSql.isGrantedHere(addressId: String, workspaceId: String): Boolean =
        isValidUuid(addressId) && address(addressId)?.ready == true && grantOf(addressId)?.workspaceId == workspaceId

    /**
     * Puts [publication] on [addressId] (null: `/p/`) at [typedPath] (§11.2): checks the grant and the path, retires the
     * old URL (301 from it, `publication_slugs` on `/p/`, `slug_history` on a custom address) and remembers the address
     * as the workspace's last used. Returns the updated site, or the refusal.
     */
    private fun AccountsSql.moveSite(
        publication: Publication,
        addressId: String?,
        typedPath: String,
        actor: Actor.Person,
        canView: (String) -> Boolean,
    ): Pair<Publication?, PublishOutcome.Refused?> {
        val path = if (addressId == null) typedPath.trim() else SiteSlugs.normalizePath(typedPath)
        if (addressId != null && !isGrantedHere(addressId, publication.workspaceId)) return null to PublishOutcome.notPossible(PublishRefusals.ADDRESS_NOT_GRANTED)
        if (publication.addressId == addressId && publication.slug == path) return publication to null
        val now = clock.now().toEpochMilliseconds()
        releaseExpiredSlugs(now - RESERVATION.inWholeMilliseconds)
        val clash = sitePathClash(addressId, path, publication.id, canView)
        if (!clash.ok) return null to pathRefusal(addressId, clash)
        retireUrlOf(publication, now)
        if (addressId == null) forgetRetiredSlug(path) else forgetRetiredPath(addressId, path)
        val updated = publication.copy(addressId = addressId, slug = path, offlineReason = null, offlineFrom = null, updatedAt = now)
        updatePublication(updated)
        setLastAddress(publication.workspaceId, addressId)
        audit(
            actor, "publish.siteMoved", clock.now(), "publication", publication.id, workspaceId = publication.workspaceId,
            detail = mapOf("from" to (publication.slug?.let { siteUrlOf(publication) } ?: ""), "to" to siteUrlOf(updated)),
        )
        return updated to null
    }

    /** The site's current URL answers 301 to wherever it goes next. */
    private fun AccountsSql.retireUrlOf(publication: Publication, now: Long) {
        val slug = publication.slug ?: return
        val addressId = publication.addressId
        if (addressId == null) retireSlug(slug, publication.id, now) else retirePath(addressId, slug, publication.id, now)
    }

    private fun pathRefusal(addressId: String?, clash: PathCheckResponse): PublishOutcome.Refused = when {
        clash.reason == PathCheckReasons.INVALID -> PublishOutcome.invalid(if (addressId == null) PublishRefusals.SLUG_INVALID else PublishRefusals.PATH_INVALID)
        clash.reason == PathCheckReasons.NOT_GRANTED -> PublishOutcome.notPossible(PublishRefusals.ADDRESS_NOT_GRANTED)
        addressId == null && clash.reason == PathCheckReasons.RESERVED -> PublishOutcome.notPossible(PublishRefusals.SLUG_RESERVED)
        addressId == null -> PublishOutcome.notPossible(PublishRefusals.SLUG_TAKEN)
        else -> PublishOutcome.notPossible(PublishRefusals.PATH_TAKEN)
    }

    /** `PUT {site}/address`: moves a site (Full on its root; a workspace Admin for a workspace site). */
    suspend fun setAddress(open: OpenWorkspace, principalKey: String, actor: Actor.Person, publicationId: String, addressId: String?, sitePath: String): PublishOutcome<PublicationWire> {
        if (availability(open.id) != PublishAvailabilities.AVAILABLE) return PublishOutcome.readOnly(PublishRefusals.PUBLISHING_OFF)
        return managed(open, principalKey, publicationId) { publication, canView ->
            val (moved, refusal) = moveSite(publication, addressId, sitePath, actor, canView)
            refusal ?: PublishOutcome.Ok(wireOf(moved!!, canView))
        }
    }

    /**
     * `PUT {site}/pages/{pageId}/address` (11.8.8): the page's address, edited by hand, applies at once: the serving
     * version is generated again with it (every page links it), the old address answers 301, and it is pinned (it stays
     * when the title changes, 11.8.3). [typed] null unpins it: the address is made from the title again as at publish
     * ([followingTitle]) and applied the same way when it differs; later title changes move it again.
     */
    suspend fun setPageAddress(open: OpenWorkspace, principalKey: String, actor: Actor.Person, publicationId: String, pageId: String, typed: String?): PublishOutcome<PublicationWire> {
        val typedAddress = typed?.let(SiteSlugs::normalizePath)
        var address = typedAddress.orEmpty()
        var target: Triple<Publication, PublishedVersion, Map<String, String>>? = null
        var previousSlug = ""
        val checked = managed(open, principalKey, publicationId) { publication, canView ->
            if (!canView(pageId)) return@managed PublishOutcome.NOT_FOUND
            val versionId = servingVersionOf(publication) ?: return@managed PublishOutcome.NOT_FOUND
            val version = version(versionId) ?: return@managed PublishOutcome.NOT_FOUND
            val pages = pagesOf(versionId)
            val page = pages.firstOrNull { it.pageId == pageId } ?: return@managed PublishOutcome.NOT_FOUND
            if (page.slug.isEmpty()) return@managed PublishOutcome.notPossible(PublishRefusals.PATH_INVALID)
            if (typedAddress == null) address = followingTitle(publication, pages, pageId)
            val clash = pageAddressClash(publication, pageId, address, canView)
            if (!clash.ok) return@managed PublishOutcome.notPossible(if (clash.reason == PathCheckReasons.INVALID) PublishRefusals.PATH_INVALID else PublishRefusals.PATH_TAKEN)
            previousSlug = page.slug
            target = Triple(publication, version, pages.associate { it.pageId to if (it.pageId == pageId) address else it.slug })
            PublishOutcome.Ok(Unit)
        }
        if (checked is PublishOutcome.Refused) return checked
        val (publication, version, slugs) = target!!
        if (previousSlug != address) {
            val model = database.transaction { modelJson(version.id) } ?: return PublishOutcome.NOT_FOUND
            val bundle = runCatching { json.decodeFromString(PublishBundle.serializer(), model) }.getOrNull() ?: return PublishOutcome.NOT_FOUND
            rewrite(open, publication, version, bundle, slugs)
        }
        return managed(open, principalKey, publicationId) { current, canView ->
            rememberPageSlug(current.id, previousSlug, pageId)
            if (typedAddress != null) {
                pinPageSlug(current.id, address, pageId)
            } else {
                unpinPageSlugs(current.id, pageId)
                rememberPageSlug(current.id, address, pageId)
            }
            val detail = if (typedAddress == null) mapOf("page" to pageId, "followsTitle" to "true") else mapOf("page" to pageId)
            audit(actor, "publish.pageAddressChanged", clock.now(), "publication", current.id, workspaceId = open.id, detail = detail)
            PublishOutcome.Ok(wireOf(current, canView))
        }
    }

    /**
     * The address [pageId] gets from its title in [publication] (§11.2), as a publish gives it: flat, below its parent's
     * address when that clashes, `-2` when that clashes too. The site's other pages keep theirs.
     */
    private fun AccountsSql.followingTitle(publication: Publication, pages: List<PublishedPage>, pageId: String): String {
        val otherPaths = publication.addressId?.takeIf { publication.slug == "" }?.let { otherSitePaths(it, publication.id) }.orEmpty()
        val assigned = SiteSlugs.assign(
            pages.map { it.pageId to it.title.ifBlank { "Untitled" } }, publication.rootPageId,
            previous = pages.filter { it.pageId != pageId }.associate { it.pageId to SiteSlugs.Previous(it.slug, it.title, pinned = true) },
            parents = pages.associate { it.pageId to it.parentId },
            blocked = { candidate -> otherPaths.any { SiteSlugs.pathsOverlap(it, candidate) } },
        )
        return assigned.getValue(pageId)
    }

    /** [canView]: the pages the caller may see now; the others' titles and slugs stay out of the answer. */
    private fun io.hiki.server.accounts.AccountsSql.wireOf(publication: Publication, canView: (String) -> Boolean): PublicationWire {
        val versions = versionsOf(publication.id)
        val pagesVersion = publication.liveVersionId ?: versions.firstOrNull()?.id
        val slug = publication.slug.orEmpty()
        val names = versions.mapNotNull { version -> version.createdBy.takeIf(String::isNotEmpty) }.toSet().associateWith { userId ->
            queryOne("SELECT display_name FROM users WHERE id = ?", userId) { it.text(0) }
        }
        val siteUrl = siteUrlOf(publication)
        val customAddress = publication.addressId?.let { address(it) }
        val pins = pinnedPageSlugs(publication.id)
        return PublicationWire(
            id = publication.id,
            workspaceId = publication.workspaceId,
            rootPageId = publication.rootPageId,
            scope = publication.scope,
            slug = slug,
            status = publication.status,
            liveVersionId = publication.liveVersionId,
            listed = publication.listed,
            propertiesShown = publication.propertiesShown,
            siteName = publication.siteName,
            language = publication.language,
            address = siteUrl,
            versions = versions.map { version ->
                PublishedVersionWire(
                    id = version.id,
                    label = version.label,
                    note = version.note,
                    createdBy = version.createdBy,
                    createdByName = names[version.createdBy],
                    createdAt = version.createdAt,
                    pageCount = version.pageCount,
                    address = if (version.id == publication.liveVersionId) siteUrl else "${siteUrl}v/${SiteSlugs.labelSegment(version.label)}/",
                    bytes = uniqueBytes(publication.id, version.id),
                )
            },
            pages = pagesVersion?.let { id ->
                pagesOf(id).filter { canView(it.pageId) }.map { PublishedPageWire(it.pageId, it.slug, it.title, siteUrl + it.slug, pinned = pins[it.pageId] == it.slug && it.slug.isNotEmpty()) }
            }.orEmpty(),
            addressId = publication.addressId,
            host = customAddress?.host ?: host,
            sitePath = slug,
            offlineReason = publication.offlineReason,
            offlineFrom = publication.offlineFrom,
            offlineSince = publication.unpublishedAt?.takeIf { publication.offlineReason != null },
        )
    }

    suspend fun checkSlug(slug: String, publicationId: String?): SlugCheckResponse {
        if (!SiteSlugs.isValidSiteSlug(slug)) return SlugCheckResponse(false, "invalid")
        val now = clock.now().toEpochMilliseconds()
        val owner = database.transaction {
            releaseExpiredSlugs(now - RESERVATION.inWholeMilliseconds)
            publicationBySlug(slug)
        }
        return when {
            owner == null || owner.id == publicationId -> SlugCheckResponse(true)
            owner.status == PublicationStatuses.UNPUBLISHED -> SlugCheckResponse(false, "reserved")
            else -> SlugCheckResponse(false, "taken")
        }
    }

    /** The bundle a version was published from (the app diffs against it); for those who may manage the site. */
    suspend fun model(open: OpenWorkspace, principalKey: String, publicationId: String, versionId: String): PublishOutcome<String> {
        val policy = policyOf(open, principalKey)
        return database.transaction {
            val publication = publication(publicationId)?.takeIf { it.workspaceId == open.id } ?: return@transaction PublishOutcome.NOT_FOUND
            mayManage(policy, publication)?.let { return@transaction it }
            val version = version(versionId)?.takeIf { it.publicationId == publicationId } ?: return@transaction PublishOutcome.NOT_FOUND
            val stored = modelJson(version.id) ?: return@transaction PublishOutcome.NOT_FOUND
            val bundle = runCatching { json.decodeFromString(PublishBundle.serializer(), stored) }.getOrNull() ?: return@transaction PublishOutcome.NOT_FOUND
            PublishOutcome.Ok(json.encodeToString(PublishBundle.serializer(), visiblePart(bundle) { policy.canView(PageId(it)) }))
        }
    }

    /**
     * [bundle] as the caller may read it now: someone else may have published with access to pages the caller can't
     * view (any more). Those pages are left out with everything that is theirs: their text, properties and
     * description, the fallback formulas only they show, and database rows naming them in the other pages' tables.
     * The diffs and the change list then cover exactly the pages the caller can see (the gatherer leaves the others out
     * too, so they don't read as removed).
     */
    internal fun visiblePart(bundle: PublishBundle, canView: (String) -> Boolean): PublishBundle {
        val pages = bundle.pages.filter { isValidUuid(it.id) && canView(it.id) }.map { page ->
            page.copy(
                blocks = page.blocks.map { block ->
                    val database = block.database ?: return@map block
                    val rows = database.rows ?: return@map block
                    if (database.rowPageIds.isEmpty()) return@map block
                    // Header first; a data row goes when its page is one the caller can't view.
                    val kept = rows.drop(1).withIndex().filter { (index, _) ->
                        val rowPage = database.rowPageIds.getOrNull(index)
                        rowPage == null || (isValidUuid(rowPage) && canView(rowPage))
                    }
                    block.copy(
                        database = database.copy(
                            rows = listOf(rows.first()) + kept.map { it.value },
                            rowPageIds = kept.map { database.rowPageIds.getOrNull(it.index) },
                        ),
                    )
                },
            )
        }
        val formulas = PublishReview.checks(pages).formulas
        return bundle.copy(
            pages = pages,
            mathFallbacks = bundle.mathFallbacks.filter { MathKey(it.latex, it.display) in formulas },
        )
    }

    // ---- Publish ----

    /** A bundle's check against the workspace: null if it may be published by the caller, else the refusal. */
    private fun checkBundle(policy: AccessPolicy, bundle: PublishBundle): PublishOutcome.Refused? {
        val badBundle = PublishOutcome.invalid(PublishRefusals.BAD_BUNDLE)
        if (bundle.format != PublishBundle.FORMAT || bundle.scope !in PublishScopes.all) return badBundle
        if (bundle.pages.isEmpty() || bundle.pages.size > PublishBundle.MAX_PAGES) return if (bundle.pages.isEmpty()) badBundle else PublishOutcome.invalid(PublishRefusals.TOO_LARGE)
        if (bundle.siteName.isBlank() || bundle.siteName.length > MAX_SITE_NAME || !LANGUAGE.matches(bundle.language)) return badBundle
        val ids = bundle.pages.map { it.id }
        if (ids.toSet().size != ids.size || ids.any { !isValidUuid(it) }) return badBundle
        val root = bundle.rootPageId
        val tree = policy.tree
        if (bundle.scope == PublishScopes.WORKSPACE) {
            if (root != null) return badBundle
            if (!policy.canAdministerWorkspace) return PublishOutcome.readOnly(PublishRefusals.NEEDS_ADMIN)
        } else {
            if (root == null || bundle.pages.first().id != root || bundle.pages.first().parentId != null) return badBundle
            if (!tree.exists(PageId(root)) || !policy.canView(PageId(root))) return PublishOutcome.NOT_FOUND
            if (!policy.canShare(PageId(root))) return PublishOutcome.readOnly(PublishRefusals.NEEDS_FULL_ACCESS)
            if (bundle.scope == PublishScopes.PAGE && bundle.pages.size != 1) return PublishOutcome.notPossible(PublishRefusals.NOT_IN_SCOPE)
        }
        val included = ids.toSet()
        for (page in bundle.pages) {
            val pageId = PageId(page.id)
            if (!tree.exists(pageId) || !policy.canView(pageId)) return PublishOutcome.notPossible(PublishRefusals.NOT_IN_SCOPE)
            val ancestors = ancestorsOf(tree, pageId)
            if (root != null && page.id != root && root !in ancestors) return PublishOutcome.notPossible(PublishRefusals.NOT_IN_SCOPE)
            val parent = page.parentId
            if (page.id != root && parent != null && (parent !in included || parent !in ancestors)) return badBundle
            if (page.id != root && parent == null && root != null) return badBundle
        }
        return null
    }

    private fun ancestorsOf(tree: io.hiki.core.access.AccessTree, pageId: PageId): List<String> {
        val result = ArrayList<String>()
        var current = tree.parent(pageId)
        while (current != null && result.size < MAX_DEPTH) {
            result += current.value
            current = tree.parent(current)
        }
        return result
    }

    suspend fun publish(open: OpenWorkspace, principalKey: String, actor: Actor.Person, body: PublishBody): PublishOutcome<PublishResultResponse> {
        if (availability(open.id) != PublishAvailabilities.AVAILABLE) return PublishOutcome.readOnly(PublishRefusals.PUBLISHING_OFF)
        val policy = policyOf(open, principalKey)
        checkBundle(policy, body.bundle)?.let { return it }
        val bundle = withFileNames(open, body.bundle)
        val label = body.label.trim()
        if (label.isNotEmpty() && !SiteSlugs.isValidLabel(label)) return PublishOutcome.invalid(PublishRefusals.LABEL_INVALID)
        val addressId = body.addressId
        val sitePath = if (addressId == null) body.slug else SiteSlugs.normalizePath(body.slug)
        if (addressId == null && !SiteSlugs.isValidSiteSlug(sitePath)) return PublishOutcome.invalid(PublishRefusals.SLUG_INVALID)
        if (addressId != null && !SiteSlugs.isValidSitePath(sitePath)) return PublishOutcome.invalid(PublishRefusals.PATH_INVALID)
        val canView = { pageId: String -> isValidUuid(pageId) && policy.canView(PageId(pageId)) }
        val now = clock.now().toEpochMilliseconds()

        // Images: every uploaded file the pages show must be the workspace's and ready.
        val checks = PublishReview.checks(bundle.pages)
        val images = HashMap<FileId, SiteExport.SiteImage>()
        val extraFiles = ArrayList<PublishedFile>()
        if (!copyImages(open, checks.imageIds, images, extraFiles, strict = true)) return PublishOutcome.notPossible(PublishRefusals.NOT_IN_SCOPE)
        // Fallback formulas: PNGs the app rendered (checked to be PNG; never served as anything else).
        val mathImages = HashMap<MathKey, SiteExport.SiteMathImage>()
        for (fallback in bundle.mathFallbacks.take(MAX_FALLBACKS)) {
            val bytes = try {
                Base64.decode(fallback.png)
            } catch (failure: IllegalArgumentException) {
                return PublishOutcome.invalid(PublishRefusals.BAD_BUNDLE)
            }
            if (bytes.size > MAX_FALLBACK_BYTES || !bytes.startsWithPng()) return PublishOutcome.invalid(PublishRefusals.BAD_BUNDLE)
            val hash = blobs.put(bytes)
            val path = "_f/$hash.png"
            extraFiles += PublishedFile(path, hash, "image/png", bytes.size.toLong())
            mathImages[MathKey(fallback.latex, fallback.display)] = SiteExport.SiteMathImage(path, fallback.widthPt, fallback.heightPt, fallback.depthPt)
        }

        val modelJson = json.encodeToString(PublishBundle.serializer(), bundle)
        if (modelJson.length > MAX_MODEL_BYTES) return PublishOutcome.invalid(PublishRefusals.TOO_LARGE)

        // Quota: what this version adds must fit (published versions count toward the workspace's storage).
        if (quotas != null) {
            val quota = quotas.effectiveQuotaOf(open.id)
            if (quota > 0) {
                val usage = quotas.usageOf(open.service)
                val added = extraFiles.sumOf { it.size } + modelJson.length
                if (usage + added > quota) return PublishOutcome.Refused(409, "notPossible", PublishRefusals.OVER_QUOTA)
            }
        }

        val outcome = database.transaction {
            releaseExpiredSlugs(now - RESERVATION.inWholeMilliseconds)
            val existing = publicationByRoot(open.id, bundle.rootPageId)
            if (addressId != null && !isGrantedHere(addressId, open.id)) return@transaction PublishOutcome.notPossible(PublishRefusals.ADDRESS_NOT_GRANTED)
            val clash = sitePathClash(addressId, sitePath, existing?.id, canView)
            // A bare-host site's own page addresses are assigned around the other sites (below), so only real clashes count.
            if (!clash.ok && !(sitePath.isEmpty() && clash.reason == PathCheckReasons.OVERLAPS_PAGE && clash.clash?.kind == "site")) {
                return@transaction pathRefusal(addressId, clash)
            }
            val publicationId = existing?.id ?: newUuidV7()
            val chosenLabel = label.ifEmpty { dateLabel(publicationId, now) }
            if (existing != null && labelTaken(existing.id, chosenLabel)) return@transaction PublishOutcome.notPossible(PublishRefusals.LABEL_TAKEN)

            // Page slugs: kept from the newest version while a page's title is unchanged, or always when pinned (§11.2).
            val previousVersion = existing?.let { versionsOf(it.id).firstOrNull() }
            val pins = existing?.let { pinnedPageSlugs(it.id) }.orEmpty()
            val previous = previousVersion?.let { version ->
                pagesOf(version.id).associate { it.pageId to SiteSlugs.Previous(it.slug, it.title, pinned = pins[it.pageId] == it.slug) }
            }.orEmpty() + pins.filterKeys { it !in (previousVersion?.let { version -> pagesOf(version.id).map { page -> page.pageId } }.orEmpty()) }
                .mapValues { (_, slug) -> SiteSlugs.Previous(slug, "", pinned = true) }
            val otherPaths = if (addressId != null && sitePath.isEmpty()) otherSitePaths(addressId, existing?.id) else emptyList()
            val pageSlugs = SiteSlugs.assign(
                bundle.pages.map { it.id to it.title.ifBlank { "Untitled" } }, bundle.rootPageId, previous,
                parents = bundle.pages.associate { it.id to it.parentId },
                blocked = { candidate -> otherPaths.any { SiteSlugs.pathsOverlap(it, candidate) } },
            )
            val versionId = newUuidV7()
            val output = SiteExport.generate(SiteExport.Input(bundle, pageSlugs, chosenLabel, images, mathImages, MathMl::convert))

            val publication = (existing ?: Publication(
                id = publicationId, workspaceId = open.id, rootPageId = bundle.rootPageId, scope = bundle.scope, slug = sitePath,
                status = PublicationStatuses.LIVE, liveVersionId = null, listed = body.listed, propertiesShown = bundle.propertiesShown,
                siteName = bundle.siteName, language = bundle.language, createdBy = actor.userId.value, createdAt = now, updatedAt = now,
                unpublishedAt = null, addressId = addressId,
            )).copy(
                scope = bundle.scope, slug = sitePath, status = PublicationStatuses.LIVE, liveVersionId = versionId, listed = body.listed,
                propertiesShown = bundle.propertiesShown, siteName = bundle.siteName, language = bundle.language, updatedAt = now, unpublishedAt = null,
                addressId = addressId, offlineReason = null, offlineFrom = null,
            )
            val moved = existing?.slug != null && (existing.slug != sitePath || existing.addressId != addressId)
            if (moved) retireUrlOf(existing!!, now)
            if (existing == null) insertPublication(publication) else updatePublication(publication)
            if (addressId == null) forgetRetiredSlug(sitePath) else forgetRetiredPath(addressId, sitePath)
            setLastAddress(open.id, addressId)
            if (moved) {
                audit(actor, "publish.siteMoved", clock.now(), "publication", publicationId, workspaceId = open.id,
                    detail = mapOf("from" to siteUrlOf(existing!!), "to" to siteUrlOf(publication)))
            }
            insertVersion(
                PublishedVersion(versionId, publicationId, chosenLabel, body.note.take(MAX_NOTE), actor.userId.value, now, output.pages.size, null),
                modelJson, blobs.hashOf(modelJson.encodeToByteArray()),
            )
            for (file in output.files) {
                val hash = blobs.put(file.bytes)
                insertFile(versionId, PublishedFile(file.path, hash, file.contentType, file.bytes.size.toLong()))
            }
            for (file in extraFiles) insertFile(versionId, file)
            output.pages.forEachIndexed { index, page ->
                insertPage(
                    versionId,
                    PublishedPage(page.pageId, page.slug, page.title, page.parentId, page.description, page.firstImage,
                        blobs.hashOf(page.contentKey.encodeToByteArray()), page.file, index),
                )
                if (page.slug.isNotEmpty()) rememberPageSlug(publicationId, page.slug, page.pageId)
            }
            audit(actor, "publish.published", clock.now(), "publication", publicationId, workspaceId = open.id,
                detail = mapOf("version" to versionId, "pages" to output.pages.size.toString(), "scope" to bundle.scope))
            PublishOutcome.Ok(PublishResultResponse(wireOf(publication) { pageId -> isValidUuid(pageId) && policy.canView(PageId(pageId)) }, versionId))
        }
        if (outcome is PublishOutcome.Ok) savePublishedIteration(open, actor, bundle.rootPageId, outcome.value.versionId, now)
        return outcome
    }

    /**
     * docs/iterations.md §12: the version saves a "Published" iteration of its root page (message = the label, body =
     * the note) and points to it. A workspace site (no root page) saves none. Best effort: the site is live either way.
     */
    private suspend fun savePublishedIteration(open: OpenWorkspace, actor: Actor.Person, rootPageId: String?, versionId: String, now: Long) {
        val pageId = rootPageId?.takeIf(::isValidUuid)?.let(::PageId) ?: return
        val version = database.transaction { version(versionId) } ?: return
        val message = io.hiki.core.iterations.IterationLimits.normalizeMessage(version.label) ?: return
        val iterationId = io.hiki.core.iterations.IterationId(newUuidV7())
        val save = io.hiki.core.operations.Change.PageSaveIteration(
            pageId, iterationId, message, io.hiki.core.comments.CommentAuthorRef.Person(actor.userId.value),
            io.hiki.core.iterations.IterationKind.Published, body = version.note.takeIf { it.isNotBlank() },
        )
        val pushed = io.hiki.server.iterations.IterationSystemWrites.push(open.service, open.id, "publish", listOf(save), now)
        if (pushed == io.hiki.server.iterations.IterationSystemWrites.Outcome.Applied) database.transaction { setVersionIteration(versionId, iterationId.value) }
    }

    /**
     * The user's decision (2026-12-11): a deleted published version keeps its iteration, labelled "Unpublished" (an
     * ordinary automatic iteration: 90 days unless kept); restoring the version makes it Published again if it is
     * still there. The version keeps pointing to it either way.
     */
    private suspend fun setPublishedIteration(open: OpenWorkspace, iterationId: String?, published: Boolean) {
        val id = iterationId?.takeIf(::isValidUuid)?.let { io.hiki.core.iterations.IterationId(it) } ?: return
        val row = open.service.readState { view, _ -> view.pageIteration(id) } ?: return
        if (row.deleted || row.kind != io.hiki.core.iterations.IterationKind.Published) return
        val change = io.hiki.core.operations.Change.IterationSetPublished(id, published)
        io.hiki.server.iterations.IterationSystemWrites.push(open.service, open.id, "publish", listOf(change), clock.now().toEpochMilliseconds())
    }

    private fun io.hiki.server.accounts.AccountsSql.dateLabel(publicationId: String, now: Long): String {
        val base = SiteExport.isoDate(now)
        var candidate = base
        var number = 2
        while (labelTaken(publicationId, candidate)) candidate = "$base-${number++}"
        return candidate
    }

    // ---- Managing a site ----

    private suspend fun <Value> managed(
        open: OpenWorkspace,
        principalKey: String,
        publicationId: String,
        block: io.hiki.server.accounts.AccountsSql.(Publication, (String) -> Boolean) -> PublishOutcome<Value>,
    ): PublishOutcome<Value> {
        val policy = policyOf(open, principalKey)
        return database.transaction {
            val publication = publication(publicationId)?.takeIf { it.workspaceId == open.id && maySee(policy, it) }
                ?: return@transaction PublishOutcome.NOT_FOUND
            mayManage(policy, publication)?.let { return@transaction it }
            block(publication) { pageId -> isValidUuid(pageId) && policy.canView(PageId(pageId)) }
        }
    }

    /**
     * "List in search engines". Switching it on widens exposure, so it is refused with `publishingOff` while publishing
     * is off at any level; switching it off (noindex) always works.
     */
    suspend fun setListed(open: OpenWorkspace, principalKey: String, actor: Actor.Person, publicationId: String, listed: Boolean): PublishOutcome<PublicationWire> {
        val publishingOff = listed && availability(open.id) != PublishAvailabilities.AVAILABLE
        return managed(open, principalKey, publicationId) { publication, canView ->
            if (publishingOff && !publication.listed) return@managed PublishOutcome.readOnly(PublishRefusals.PUBLISHING_OFF)
            val updated = publication.copy(listed = listed, updatedAt = clock.now().toEpochMilliseconds())
            updatePublication(updated)
            audit(actor, "publish.listed", clock.now(), "publication", publication.id, workspaceId = open.id, detail = mapOf("listed" to listed.toString()))
            PublishOutcome.Ok(wireOf(updated, canView))
        }
    }

    /** Rollback: [versionId] becomes live (also republishes an unpublished site at the same address). */
    suspend fun makeLive(
        open: OpenWorkspace,
        principalKey: String,
        actor: Actor.Person,
        publicationId: String,
        versionId: String,
        addressId: String? = null,
        sitePath: String? = null,
    ): PublishOutcome<PublicationWire> {
        if (availability(open.id) != PublishAvailabilities.AVAILABLE) return PublishOutcome.readOnly(PublishRefusals.PUBLISHING_OFF)
        return managed(open, principalKey, publicationId) { found, canView ->
            val version = version(versionId)?.takeIf { it.publicationId == found.id && it.deletedAt == null } ?: return@managed PublishOutcome.NOT_FOUND
            // "Publish again" with an address choice (§11.6): the site goes there first.
            val publication = if (sitePath != null) {
                val (moved, refusal) = moveSite(found, addressId, sitePath, actor, canView)
                refusal?.let { return@managed it }
                moved!!
            } else {
                found
            }
            if (publication.slug == null) {
                return@managed PublishOutcome.notPossible(if (publication.offlineReason != null) PublishRefusals.NEEDS_ADDRESS else PublishRefusals.SLUG_TAKEN)
            }
            val updated = publication.copy(liveVersionId = version.id, status = PublicationStatuses.LIVE, unpublishedAt = null, updatedAt = clock.now().toEpochMilliseconds())
            updatePublication(updated)
            audit(actor, "publish.madeLive", clock.now(), "publication", publication.id, workspaceId = open.id, detail = mapOf("version" to version.id))
            PublishOutcome.Ok(wireOf(updated, canView))
        }
    }

    /** Unpublish: every address answers 410 at once; the slug stays reserved for 90 days; the versions are kept. */
    suspend fun unpublish(open: OpenWorkspace, principalKey: String, actor: Actor.Person, publicationId: String): PublishOutcome<PublicationWire> =
        managed(open, principalKey, publicationId) { publication, canView ->
            val now = clock.now().toEpochMilliseconds()
            val updated = publication.copy(status = PublicationStatuses.UNPUBLISHED, liveVersionId = null, unpublishedAt = now, updatedAt = now)
            updatePublication(updated)
            audit(actor, "publish.unpublished", clock.now(), "publication", publication.id, workspaceId = open.id)
            PublishOutcome.Ok(wireOf(updated, canView))
        }

    suspend fun deleteVersion(open: OpenWorkspace, principalKey: String, actor: Actor.Person, publicationId: String, versionId: String): PublishOutcome<PublicationWire> {
        var iterationId: String? = null
        val outcome = managed(open, principalKey, publicationId) { publication, canView ->
            val version = version(versionId)?.takeIf { it.publicationId == publication.id && it.deletedAt == null } ?: return@managed PublishOutcome.NOT_FOUND
            if (version.id == publication.liveVersionId) return@managed PublishOutcome.notPossible(PublishRefusals.LIVE_VERSION)
            setVersionDeleted(version.id, clock.now().toEpochMilliseconds())
            iterationId = version.iterationId
            audit(actor, "publish.versionDeleted", clock.now(), "publication", publication.id, workspaceId = open.id, detail = mapOf("version" to version.id))
            PublishOutcome.Ok(wireOf(publication, canView))
        }
        if (outcome is PublishOutcome.Ok) setPublishedIteration(open, iterationId, published = false)
        return outcome
    }

    suspend fun restoreVersion(open: OpenWorkspace, principalKey: String, actor: Actor.Person, publicationId: String, versionId: String): PublishOutcome<PublicationWire> {
        var iterationId: String? = null
        val outcome = managed(open, principalKey, publicationId) { publication, canView ->
            val version = version(versionId)?.takeIf { it.publicationId == publication.id && it.deletedAt != null } ?: return@managed PublishOutcome.NOT_FOUND
            setVersionDeleted(version.id, null)
            iterationId = version.iterationId
            audit(actor, "publish.versionRestored", clock.now(), "publication", publication.id, workspaceId = open.id, detail = mapOf("version" to version.id))
            PublishOutcome.Ok(wireOf(publication, canView))
        }
        if (outcome is PublishOutcome.Ok) setPublishedIteration(open, iterationId, published = true)
        return outcome
    }

    /** The workspace's "Allow publishing" (workspace Admins). */
    suspend fun setWorkspaceAllowed(open: OpenWorkspace, principalKey: String, actor: Actor.Person, allowed: Boolean): PublishOutcome<Unit> {
        if (!policyOf(open, principalKey).canAdministerWorkspace) return PublishOutcome.readOnly(PublishRefusals.NEEDS_ADMIN)
        database.transaction {
            setWorkspaceAllowsPublishing(open.id, allowed)
            audit(actor, "publish.workspaceSetting", clock.now(), "workspace", open.id, workspaceId = open.id, detail = mapOf("allowPublishing" to allowed.toString()))
        }
        return PublishOutcome.Ok(Unit)
    }

    /** The bytes the workspace's published versions take (for its storage quota). */
    suspend fun bytesOf(workspaceId: String): Long = database.transaction { workspaceBytes(workspaceId) }

    /**
     * A page was purged (accounts.md A21): every version of the workspace's sites that contains it is generated again
     * from its bundle without it (decided by the user 2026-11-27), so the page leaves the old versions too.
     */
    suspend fun purgePages(open: OpenWorkspace, pageIds: Set<String>) {
        if (pageIds.isEmpty()) return
        val affected = database.transaction {
            publicationsOf(open.id).flatMap { publication ->
                versionsOf(publication.id, includeDeleted = true).map { publication to it }
            }.mapNotNull { (publication, version) ->
                val model = modelJson(version.id) ?: return@mapNotNull null
                val bundle = runCatching { json.decodeFromString(PublishBundle.serializer(), model) }.getOrNull() ?: return@mapNotNull null
                if (bundle.pages.none { it.id in pageIds }) null else Triple(publication, version, bundle)
            }
        }
        for ((publication, version, bundle) in affected) {
            val remaining = removePages(bundle, pageIds)
            rewrite(open, publication, version, remaining)
        }
    }

    /** [bundle] without [pageIds] and their subpages (a purged root leaves an empty bundle). */
    private fun removePages(bundle: PublishBundle, pageIds: Set<String>): PublishBundle {
        val removed = HashSet(pageIds)
        var changed = true
        while (changed) {
            changed = false
            for (page in bundle.pages) if (page.id !in removed && page.parentId in removed) changed = removed.add(page.id) || changed
        }
        return bundle.copy(pages = bundle.pages.filter { it.id !in removed })
    }

    /**
     * Generates [version] again from [bundle] (same label; the same page slugs, or [explicitSlugs] for an edited page
     * address) and swaps its files and pages.
     */
    private suspend fun rewrite(open: OpenWorkspace, publication: Publication, version: PublishedVersion, bundle: PublishBundle, explicitSlugs: Map<String, String>? = null) {
        val oldFiles = database.transaction { filesOf(version.id) }
        val previousPages = database.transaction { pagesOf(version.id) }
        val images = HashMap<FileId, SiteExport.SiteImage>()
        val imageFiles = ArrayList<PublishedFile>()
        // Images still in the workspace are copied again (the same blobs); a purged one shows its alt text.
        copyImages(open, PublishReview.checks(bundle.pages).imageIds, images, imageFiles, strict = false)
        val mathImages = bundle.mathFallbacks.mapNotNull { fallback ->
            val bytes = runCatching { Base64.decode(fallback.png) }.getOrNull() ?: return@mapNotNull null
            MathKey(fallback.latex, fallback.display) to SiteExport.SiteMathImage("_f/${blobs.hashOf(bytes)}.png", fallback.widthPt, fallback.heightPt, fallback.depthPt)
        }.toMap()
        val slugs = explicitSlugs ?: SiteSlugs.assign(
            bundle.pages.map { it.id to it.title.ifBlank { "Untitled" } }, bundle.rootPageId,
            previousPages.associate { it.pageId to SiteSlugs.Previous(it.slug, it.title.ifBlank { "Untitled" }, pinned = true) },
        )
        val output = if (bundle.pages.isEmpty() && bundle.rootPageId != null) null else SiteExport.generate(SiteExport.Input(bundle, slugs, version.label, images, mathImages, MathMl::convert))
        val modelJson = json.encodeToString(PublishBundle.serializer(), bundle)
        database.transaction {
            execute("DELETE FROM published_files WHERE version_id = ?", version.id)
            execute("DELETE FROM published_pages WHERE version_id = ?", version.id)
            execute("UPDATE published_versions SET model_json = ?, model_hash = ?, page_count = ? WHERE id = ?",
                modelJson, blobs.hashOf(modelJson.encodeToByteArray()), output?.pages?.size ?: 0, version.id)
            if (output == null) {
                // The site's root itself was purged: this version shows nothing any more.
                setVersionDeleted(version.id, clock.now().toEpochMilliseconds())
                if (publication.liveVersionId == version.id) {
                    updatePublication(publication.copy(status = PublicationStatuses.UNPUBLISHED, liveVersionId = null, unpublishedAt = clock.now().toEpochMilliseconds()))
                }
            } else {
                for (file in output.files) insertFile(version.id, PublishedFile(file.path, blobs.put(file.bytes), file.contentType, file.bytes.size.toLong()))
                for (file in imageFiles) insertFile(version.id, file)
                val mathPaths = mathImages.values.map { it.path }.toSet()
                for (file in oldFiles) if (file.path in mathPaths) insertFile(version.id, file)
                output.pages.forEachIndexed { index, page ->
                    insertPage(version.id, PublishedPage(page.pageId, page.slug, page.title, page.parentId, page.description, page.firstImage,
                        blobs.hashOf(page.contentKey.encodeToByteArray()), page.file, index))
                }
            }
        }
        // Blobs nobody lists any more (the purged page's HTML and images) are deleted from disk.
        for (file in oldFiles) {
            if (!database.transaction { blobReferenced(file.blobHash) }) blobs.delete(file.blobHash)
        }
    }

    /**
     * Generates [versionId]'s files again from its stored bundle and puts back what went missing from
     * `<data>/published/` (a restore of `accounts.db` without that directory): the HTML, the search index, the
     * fallback formulas, and the images still in the workspace. The version's rows then name the new blobs.
     */
    suspend fun restoreMissing(open: OpenWorkspace, versionId: String) {
        val (version, model, storedPages) = database.transaction {
            val version = version(versionId) ?: return@transaction null
            val model = modelJson(versionId) ?: return@transaction null
            Triple(version, model, pagesOf(versionId))
        } ?: return
        val bundle = runCatching { json.decodeFromString(PublishBundle.serializer(), model) }.getOrNull() ?: return
        val images = HashMap<FileId, SiteExport.SiteImage>()
        val imageFiles = ArrayList<PublishedFile>()
        copyImages(open, PublishReview.checks(bundle.pages).imageIds, images, imageFiles, strict = false)
        val mathImages = HashMap<MathKey, SiteExport.SiteMathImage>()
        for (fallback in bundle.mathFallbacks) {
            val bytes = runCatching { Base64.decode(fallback.png) }.getOrNull() ?: continue
            val hash = blobs.put(bytes)
            mathImages[MathKey(fallback.latex, fallback.display)] = SiteExport.SiteMathImage("_f/$hash.png", fallback.widthPt, fallback.heightPt, fallback.depthPt)
        }
        // The stored slugs, not new ones: the addresses stay what they were.
        val slugs = storedPages.associate { it.pageId to it.slug }
        val output = SiteExport.generate(SiteExport.Input(bundle, slugs, version.label, images, mathImages, MathMl::convert))
        database.transaction {
            for (file in output.files) insertFile(versionId, PublishedFile(file.path, blobs.put(file.bytes), file.contentType, file.bytes.size.toLong()))
            for (file in imageFiles) insertFile(versionId, file)
        }
    }

    /**
     * [bundle] with every file chip's text brought up to the file's current name (docs/files.md §9): only for files the
     * chip's own page shows, so a bundle can't be used to ask for names.
     */
    private suspend fun withFileNames(open: OpenWorkspace, bundle: PublishBundle): PublishBundle {
        val fileStore = FileStore(open.service) { clock.now().toEpochMilliseconds() }
        return bundle.copy(
            pages = bundle.pages.map { page ->
                if (page.blocks.none { FileReferences.idsIn(it.markdown.orEmpty()).isNotEmpty() }) return@map page
                val names = fileStore.filesOf(fileStore.idsOnPage(PageId(page.id))).associate { (file, _) -> file.id to file.name }
                page.copy(blocks = page.blocks.map { block -> block.copy(markdown = block.markdown?.let { FileLinkSyntax.refreshSnapshots(it, names::get) }) })
            },
        )
    }

    /**
     * Copies the workspace's files [fileIds] (originals and smaller variants) into the blob store, filling [images] and
     * [files]. [strict]: a missing or unfinished file fails the whole copy (false); otherwise it is skipped.
     */
    private suspend fun copyImages(
        open: OpenWorkspace,
        fileIds: Set<FileId>,
        images: MutableMap<FileId, SiteExport.SiteImage>,
        files: MutableList<PublishedFile>,
        strict: Boolean,
    ): Boolean {
        val fileStore = FileStore(open.service) { clock.now().toEpochMilliseconds() }
        for (fileId in fileIds) {
            val file = fileStore.file(fileId)
            if (file?.isDeleted == true) continue
            val stored = file?.takeIf { it.isReady }
            // Files that aren't pictures are never published, only their names (docs/files.md §9); a deleted picture is
            // "not available" on the site as in the app, no reason to refuse the page.
            if (stored != null && stored.info == null) continue
            val bytes = stored?.let { fileStore.bytes(it) }
            if (stored == null || bytes == null) {
                if (strict) return false else continue
            }
            val extension = ImageFormat.ofMimeType(stored.mimeType)?.extension ?: "bin"
            val hash = blobs.put(bytes)
            val path = "_f/$hash.$extension"
            files += PublishedFile(path, hash, stored.mimeType, bytes.size.toLong())
            val variants = ArrayList<Pair<String, Int>>()
            for (width in fileStore.variantWidths(fileId)) {
                if (width >= stored.width) continue
                val variant = fileStore.variantFor(fileId, width) ?: continue
                val variantHash = blobs.put(variant.bytes)
                val variantExtension = ImageFormat.ofMimeType(variant.mimeType)?.extension ?: "bin"
                val variantPath = "_f/$variantHash.$variantExtension"
                files += PublishedFile(variantPath, variantHash, variant.mimeType, variant.bytes.size.toLong())
                variants += variantPath to variant.width
            }
            images[fileId] = SiteExport.SiteImage(path, stored.width, stored.height, stored.mimeType, variants)
        }
        return true
    }

    private fun ByteArray.startsWithPng(): Boolean =
        size > 8 && this[0] == 0x89.toByte() && this[1] == 0x50.toByte() && this[2] == 0x4E.toByte() && this[3] == 0x47.toByte()

    companion object {
        /** How long an unpublished site's slug stays reserved. */
        val RESERVATION = 90.days
        const val MAX_SITE_NAME: Int = 200
        const val MAX_NOTE: Int = 2_000
        const val MAX_DEPTH: Int = 1_000
        const val MAX_FALLBACKS: Int = 2_000
        const val MAX_FALLBACK_BYTES: Int = 2_000_000
        const val MAX_MODEL_BYTES: Int = 48_000_000

        /** The largest publish request body. */
        const val MAX_BODY_BYTES: Long = 64L * 1024 * 1024
        private val LANGUAGE = Regex("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8}){0,4}")
        val json: Json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    }
}
