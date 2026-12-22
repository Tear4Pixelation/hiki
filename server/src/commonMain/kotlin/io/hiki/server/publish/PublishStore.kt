package io.hiki.server.publish

import io.hiki.server.accounts.AccountsSql
import io.hiki.server.accounts.longOrNull
import io.hiki.core.sql.SqlRow

/** Server and workspace settings of publishing (`server_settings`, `workspace_publish_settings`). */
object PublishSettings {
    /** "Allow publishing" for the whole server; no row: allowed. */
    const val SERVER_ALLOW: String = "publish.allow"
}

/** A site (`publications`). */
internal data class Publication(
    val id: String,
    val workspaceId: String,
    val rootPageId: String?,
    val scope: String,
    val slug: String?,
    val status: String,
    val liveVersionId: String?,
    val listed: Boolean,
    val propertiesShown: Boolean,
    val siteName: String,
    val language: String,
    val createdBy: String,
    val createdAt: Long,
    val updatedAt: Long,
    val unpublishedAt: Long?,
    /** A custom address (docs/publish.md §11); null: `/p/` (then [slug] is the site slug, else the site path). */
    val addressId: String? = null,
    /** Why an unpublished site is offline ([io.hiki.core.publish.OfflineReasons]); null otherwise. */
    val offlineReason: String? = null,
    /** The URL the site had before it went offline. */
    val offlineFrom: String? = null,
)

internal data class PublishedVersion(
    val id: String,
    val publicationId: String,
    val label: String,
    val note: String,
    val createdBy: String,
    val createdAt: Long,
    val pageCount: Int,
    val deletedAt: Long?,
    /** The "Published" iteration of the root page this version saved (docs/iterations.md §12); null: none. */
    val iterationId: String? = null,
)

internal data class PublishedFile(val path: String, val blobHash: String, val contentType: String, val size: Long)

internal data class PublishedPage(
    val pageId: String,
    val slug: String,
    val title: String,
    val parentId: String?,
    val description: String?,
    val firstImage: String?,
    val contentHash: String,
    val file: String,
    val position: Int,
)

/**
 * Publishing's rows in `accounts.db` (schema 12, docs/publish.md §2.2). Every function runs in the caller's
 * transaction ([AccountsDatabase.transaction]); the service decides who may do what.
 */
internal object PublishStore {
    private const val PUBLICATION_COLUMNS = "id, workspace_id, root_page_id, scope, slug, status, live_version_id, listed, " +
        "properties_shown, site_name, language, created_by, created_at, updated_at, unpublished_at, address_id, offline_reason, offline_from"
    private const val VERSION_COLUMNS = "id, publication_id, label, note, created_by, created_at, page_count, deleted_at, iteration_id"
    private const val PAGE_COLUMNS = "page_id, slug, title, parent_id, description, first_image, content_hash, file, position"

    private fun publicationOf(row: SqlRow) = Publication(
        id = row.text(0), workspaceId = row.text(1), rootPageId = row.textOrNull(2), scope = row.text(3), slug = row.textOrNull(4),
        status = row.text(5), liveVersionId = row.textOrNull(6), listed = row.long(7) != 0L, propertiesShown = row.long(8) != 0L,
        siteName = row.text(9), language = row.text(10), createdBy = row.text(11), createdAt = row.long(12), updatedAt = row.long(13),
        unpublishedAt = row.longOrNull(14), addressId = row.textOrNull(15), offlineReason = row.textOrNull(16), offlineFrom = row.textOrNull(17),
    )

    private fun versionOf(row: SqlRow) = PublishedVersion(
        id = row.text(0), publicationId = row.text(1), label = row.text(2), note = row.text(3), createdBy = row.text(4),
        createdAt = row.long(5), pageCount = row.long(6).toInt(), deletedAt = row.longOrNull(7), iterationId = row.textOrNull(8),
    )

    private fun pageOf(row: SqlRow) = PublishedPage(
        pageId = row.text(0), slug = row.text(1), title = row.text(2), parentId = row.textOrNull(3), description = row.textOrNull(4),
        firstImage = row.textOrNull(5), contentHash = row.text(6), file = row.text(7), position = row.long(8).toInt(),
    )

    fun AccountsSql.publication(id: String): Publication? =
        queryOne("SELECT $PUBLICATION_COLUMNS FROM publications WHERE id = ?", id, readRow = ::publicationOf)

    /** The site at [slug] on `/p/`. */
    fun AccountsSql.publicationBySlug(slug: String): Publication? =
        queryOne("SELECT $PUBLICATION_COLUMNS FROM publications WHERE slug = ? AND address_id IS NULL", slug, readRow = ::publicationOf)

    /** The site at [path] on [addressId] (null: `/p/`). */
    fun AccountsSql.publicationAt(addressId: String?, path: String): Publication? =
        if (addressId == null) {
            publicationBySlug(path)
        } else {
            queryOne("SELECT $PUBLICATION_COLUMNS FROM publications WHERE address_id = ? AND slug = ?", addressId, path, readRow = ::publicationOf)
        }

    /** Sites that went offline from an address whose URLs start with [origin] (`https://docs.example.com`, §11.6), still offline. */
    fun AccountsSql.offlineSitesOn(origin: String): List<Publication> = query(
        "SELECT $PUBLICATION_COLUMNS FROM publications WHERE offline_reason IS NOT NULL AND status = 'unpublished' AND slug IS NULL AND offline_from LIKE ? ESCAPE '\\'",
        origin.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "/%", readRow = ::publicationOf,
    )

    /** Every site holding a path on [addressId] (live, or unpublished with its path reserved). */
    fun AccountsSql.publicationsOn(addressId: String): List<Publication> =
        query("SELECT $PUBLICATION_COLUMNS FROM publications WHERE address_id = ? AND slug IS NOT NULL ORDER BY slug", addressId, readRow = ::publicationOf)

    fun AccountsSql.publicationByRoot(workspaceId: String, rootPageId: String?): Publication? =
        queryOne("SELECT $PUBLICATION_COLUMNS FROM publications WHERE workspace_id = ? AND COALESCE(root_page_id, '') = ?", workspaceId, rootPageId ?: "", readRow = ::publicationOf)

    fun AccountsSql.publicationsOf(workspaceId: String): List<Publication> =
        query("SELECT $PUBLICATION_COLUMNS FROM publications WHERE workspace_id = ? ORDER BY created_at", workspaceId, readRow = ::publicationOf)

    /** Listed live sites on `/p/` ([addressId] null) or on one custom address. */
    fun AccountsSql.listedPublications(addressId: String? = null): List<Publication> = query(
        "SELECT $PUBLICATION_COLUMNS FROM publications WHERE listed = 1 AND status = 'live' AND slug IS NOT NULL AND COALESCE(address_id, '') = ? ORDER BY slug",
        addressId ?: "", readRow = ::publicationOf,
    )

    /** The site an earlier slug belonged to (for the 301). */
    fun AccountsSql.retiredSlugOwner(slug: String): String? =
        queryOne("SELECT publication_id FROM publication_slugs WHERE slug = ?", slug) { it.text(0) }

    fun AccountsSql.insertPublication(publication: Publication) = execute(
        "INSERT INTO publications($PUBLICATION_COLUMNS) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        publication.id, publication.workspaceId, publication.rootPageId, publication.scope, publication.slug, publication.status,
        publication.liveVersionId, publication.listed, publication.propertiesShown, publication.siteName, publication.language,
        publication.createdBy, publication.createdAt, publication.updatedAt, publication.unpublishedAt, publication.addressId,
        publication.offlineReason, publication.offlineFrom,
    )

    fun AccountsSql.updatePublication(publication: Publication) = execute(
        "UPDATE publications SET scope = ?, slug = ?, status = ?, live_version_id = ?, listed = ?, properties_shown = ?, site_name = ?, " +
            "language = ?, updated_at = ?, unpublished_at = ?, address_id = ?, offline_reason = ?, offline_from = ? WHERE id = ?",
        publication.scope, publication.slug, publication.status, publication.liveVersionId, publication.listed, publication.propertiesShown,
        publication.siteName, publication.language, publication.updatedAt, publication.unpublishedAt, publication.addressId,
        publication.offlineReason, publication.offlineFrom, publication.id,
    )

    /** Remembers [path] on custom address [addressId] as an earlier address of [publicationId] (301 until taken). */
    fun AccountsSql.retirePath(addressId: String, path: String, publicationId: String, now: Long) = execute(
        "INSERT OR REPLACE INTO slug_history(address_id, path, publication_id, retired_at) VALUES (?, ?, ?, ?)", addressId, path, publicationId, now,
    )

    /** A path taken by a site on [addressId] stops redirecting for its earlier owner. */
    fun AccountsSql.forgetRetiredPath(addressId: String, path: String) =
        execute("DELETE FROM slug_history WHERE address_id = ? AND path = ?", addressId, path)

    /** The earlier site paths on [addressId], longest first: (path, publication id). */
    fun AccountsSql.retiredPaths(addressId: String): List<Pair<String, String>> =
        query("SELECT path, publication_id FROM slug_history WHERE address_id = ? ORDER BY LENGTH(path) DESC", addressId) { it.text(0) to it.text(1) }

    /** Losing an address leaves no redirects behind (§11.6): its whole history goes. */
    fun AccountsSql.forgetAddressHistory(addressId: String) = execute("DELETE FROM slug_history WHERE address_id = ?", addressId)

    /** Remembers [slug] as an earlier address of [publicationId] (replacing an older owner of that earlier slug). */
    fun AccountsSql.retireSlug(slug: String, publicationId: String, now: Long) =
        execute("INSERT OR REPLACE INTO publication_slugs(slug, publication_id, retired_at) VALUES (?, ?, ?)", slug, publicationId, now)

    /** A slug taken by a new site stops redirecting for its earlier owner. */
    fun AccountsSql.forgetRetiredSlug(slug: String) = execute("DELETE FROM publication_slugs WHERE slug = ?", slug)

    /** Frees the slugs of sites unpublished before [cutoff] (their 90 days of reservation are over). */
    fun AccountsSql.releaseExpiredSlugs(cutoff: Long) =
        execute("UPDATE publications SET slug = NULL WHERE status = 'unpublished' AND unpublished_at IS NOT NULL AND unpublished_at < ? AND slug IS NOT NULL", cutoff)

    fun AccountsSql.versionsOf(publicationId: String, includeDeleted: Boolean = false): List<PublishedVersion> = query(
        "SELECT $VERSION_COLUMNS FROM published_versions WHERE publication_id = ?" + (if (includeDeleted) "" else " AND deleted_at IS NULL") +
            " ORDER BY created_at DESC, id DESC",
        publicationId, readRow = ::versionOf,
    )

    fun AccountsSql.version(id: String): PublishedVersion? =
        queryOne("SELECT $VERSION_COLUMNS FROM published_versions WHERE id = ?", id, readRow = ::versionOf)

    fun AccountsSql.versionByLabel(publicationId: String, label: String): PublishedVersion? =
        queryOne("SELECT $VERSION_COLUMNS FROM published_versions WHERE publication_id = ? AND label = ?", publicationId, label, readRow = ::versionOf)

    fun AccountsSql.labelTaken(publicationId: String, label: String): Boolean =
        count("SELECT COUNT(*) FROM published_versions WHERE publication_id = ? AND label = ?", publicationId, label) > 0

    fun AccountsSql.modelJson(versionId: String): String? =
        queryOne("SELECT model_json FROM published_versions WHERE id = ?", versionId) { it.text(0) }

    fun AccountsSql.insertVersion(version: PublishedVersion, modelJson: String, modelHash: String) = execute(
        "INSERT INTO published_versions(id, publication_id, label, note, created_by, created_at, model_json, model_hash, page_count) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
        version.id, version.publicationId, version.label, version.note, version.createdBy, version.createdAt, modelJson, modelHash, version.pageCount,
    )

    fun AccountsSql.setVersionIteration(versionId: String, iterationId: String) =
        execute("UPDATE published_versions SET iteration_id = ? WHERE id = ?", iterationId, versionId)

    fun AccountsSql.setVersionDeleted(versionId: String, deletedAt: Long?) =
        execute("UPDATE published_versions SET deleted_at = ? WHERE id = ?", deletedAt, versionId)

    fun AccountsSql.insertFile(versionId: String, file: PublishedFile) = execute(
        "INSERT OR REPLACE INTO published_files(version_id, path, blob_hash, content_type, size) VALUES (?, ?, ?, ?, ?)",
        versionId, file.path, file.blobHash, file.contentType, file.size,
    )

    fun AccountsSql.file(versionId: String, path: String): PublishedFile? = queryOne(
        "SELECT path, blob_hash, content_type, size FROM published_files WHERE version_id = ? AND path = ?", versionId, path,
    ) { row -> PublishedFile(row.text(0), row.text(1), row.text(2), row.long(3)) }

    fun AccountsSql.filesOf(versionId: String): List<PublishedFile> = query(
        "SELECT path, blob_hash, content_type, size FROM published_files WHERE version_id = ?", versionId,
    ) { row -> PublishedFile(row.text(0), row.text(1), row.text(2), row.long(3)) }

    fun AccountsSql.insertPage(versionId: String, page: PublishedPage) = execute(
        "INSERT INTO published_pages(version_id, $PAGE_COLUMNS) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        versionId, page.pageId, page.slug, page.title, page.parentId, page.description, page.firstImage, page.contentHash, page.file, page.position,
    )

    fun AccountsSql.pagesOf(versionId: String): List<PublishedPage> =
        query("SELECT $PAGE_COLUMNS FROM published_pages WHERE version_id = ? ORDER BY position", versionId, readRow = ::pageOf)

    fun AccountsSql.pageBySlug(versionId: String, slug: String): PublishedPage? =
        queryOne("SELECT $PAGE_COLUMNS FROM published_pages WHERE version_id = ? AND slug = ?", versionId, slug, readRow = ::pageOf)

    /**
     * Remembers that [pageId] had [slug] in the site (for the 301 after a rename). A pinned row (edited by hand) stays
     * pinned while the same page keeps that address.
     */
    fun AccountsSql.rememberPageSlug(publicationId: String, slug: String, pageId: String) = execute(
        "INSERT INTO published_page_slugs(publication_id, slug, page_id) VALUES (?, ?, ?) ON CONFLICT(publication_id, slug) DO UPDATE SET " +
            "pinned = CASE WHEN published_page_slugs.page_id = excluded.page_id THEN published_page_slugs.pinned ELSE 0 END, page_id = excluded.page_id",
        publicationId, slug, pageId,
    )

    /** [pageId]'s address [slug] was edited by hand (11.8.3): pinned; its other addresses are not. */
    fun AccountsSql.pinPageSlug(publicationId: String, slug: String, pageId: String) {
        execute("UPDATE published_page_slugs SET pinned = 0 WHERE publication_id = ? AND page_id = ?", publicationId, pageId)
        execute(
            "INSERT INTO published_page_slugs(publication_id, slug, page_id, pinned) VALUES (?, ?, ?, 1) " +
                "ON CONFLICT(publication_id, slug) DO UPDATE SET page_id = excluded.page_id, pinned = 1",
            publicationId, slug, pageId,
        )
    }

    /** [pageId] follows its title again (11.8.3): none of its addresses in the site is pinned. */
    fun AccountsSql.unpinPageSlugs(publicationId: String, pageId: String) =
        execute("UPDATE published_page_slugs SET pinned = 0 WHERE publication_id = ? AND page_id = ?", publicationId, pageId)

    /** The pinned page addresses of a site: page id to address. */
    fun AccountsSql.pinnedPageSlugs(publicationId: String): Map<String, String> =
        query("SELECT page_id, slug FROM published_page_slugs WHERE publication_id = ? AND pinned = 1", publicationId) { it.text(0) to it.text(1) }.toMap()

    /** A version's page address changed in place (an edit applied at once, 11.8.8). */
    fun AccountsSql.setPageSlug(versionId: String, pageId: String, slug: String, file: String) =
        execute("UPDATE published_pages SET slug = ?, file = ? WHERE version_id = ? AND page_id = ?", slug, file, versionId, pageId)

    fun AccountsSql.pageOfEarlierSlug(publicationId: String, slug: String): String? =
        queryOne("SELECT page_id FROM published_page_slugs WHERE publication_id = ? AND slug = ?", publicationId, slug) { it.text(0) }

    /**
     * `lastmod` of a page: when the first version (not deleted) of the site in which the page had [contentHash] was
     * published, so a republish that didn't change the page doesn't touch its date.
     */
    fun AccountsSql.firstSeen(publicationId: String, pageId: String, contentHash: String): Long? = queryOne(
        "SELECT MIN(v.created_at) FROM published_pages p JOIN published_versions v ON v.id = p.version_id " +
            "WHERE v.publication_id = ? AND v.deleted_at IS NULL AND p.page_id = ? AND p.content_hash = ?",
        publicationId, pageId, contentHash,
    ) { it.longOrNull(0) }

    /** The bytes a version adds: its files' blobs that no other (not deleted) version of the site uses, plus its model. */
    fun AccountsSql.uniqueBytes(publicationId: String, versionId: String): Long {
        val files = count(
            "SELECT COALESCE(SUM(f.size), 0) FROM published_files f WHERE f.version_id = ? AND NOT EXISTS (" +
                "SELECT 1 FROM published_files other JOIN published_versions v ON v.id = other.version_id " +
                "WHERE other.blob_hash = f.blob_hash AND other.version_id <> f.version_id AND v.publication_id = ? AND v.deleted_at IS NULL)",
            versionId, publicationId,
        )
        val model = count("SELECT COALESCE(LENGTH(CAST(model_json AS BLOB)), 0) FROM published_versions WHERE id = ?", versionId)
        return files + model
    }

    /** Every byte the workspace's sites take (each blob once, plus the models), for its storage quota. */
    fun AccountsSql.workspaceBytes(workspaceId: String): Long {
        val blobs = count(
            "SELECT COALESCE(SUM(size), 0) FROM (SELECT f.blob_hash, MAX(f.size) AS size FROM published_files f " +
                "JOIN published_versions v ON v.id = f.version_id JOIN publications p ON p.id = v.publication_id " +
                "WHERE p.workspace_id = ? AND v.deleted_at IS NULL GROUP BY f.blob_hash)",
            workspaceId,
        )
        val models = count(
            "SELECT COALESCE(SUM(LENGTH(CAST(v.model_json AS BLOB))), 0) FROM published_versions v JOIN publications p ON p.id = v.publication_id " +
                "WHERE p.workspace_id = ? AND v.deleted_at IS NULL",
            workspaceId,
        )
        return blobs + models
    }

    /** Every blob any version (of any site, deleted versions too) lists: what `<data>/published/` must hold. */
    fun AccountsSql.referencedBlobs(): Set<String> =
        query("SELECT DISTINCT blob_hash FROM published_files") { it.text(0) }.toSet()

    /** Whether any version (of any site) still lists [blobHash]. */
    fun AccountsSql.blobReferenced(blobHash: String): Boolean =
        count("SELECT COUNT(*) FROM published_files WHERE blob_hash = ?", blobHash) > 0

    /**
     * The workspace's own "Allow publishing": **off unless a workspace Admin turned it on** (decided 2026-11-28), for new
     * and existing workspaces alike (no row = off, so no migration). Off stops new publishes and rollbacks only; sites
     * already published stay served until someone unpublishes them (like the organization switch).
     */
    fun AccountsSql.workspaceAllowsPublishing(workspaceId: String): Boolean =
        queryOne("SELECT allow_publishing FROM workspace_publish_settings WHERE workspace_id = ?", workspaceId) { it.long(0) != 0L } ?: false

    /** Where the workspace last published (11.8.6): an address id, or null for `/p/` (also when never). */
    fun AccountsSql.lastAddressOf(workspaceId: String): String? =
        queryOne("SELECT last_address_id FROM workspace_publish_settings WHERE workspace_id = ?", workspaceId) { it.textOrNull(0) }

    /** Remembers the address of the workspace's latest publish (a new row has publishing off, as no row reads). */
    fun AccountsSql.setLastAddress(workspaceId: String, addressId: String?) = execute(
        "INSERT INTO workspace_publish_settings(workspace_id, allow_publishing, last_address_id) VALUES (?, 0, ?) " +
            "ON CONFLICT(workspace_id) DO UPDATE SET last_address_id = excluded.last_address_id",
        workspaceId, addressId,
    )

    fun AccountsSql.setWorkspaceAllowsPublishing(workspaceId: String, allowed: Boolean) = execute(
        "INSERT INTO workspace_publish_settings(workspace_id, allow_publishing) VALUES (?, ?) " +
            "ON CONFLICT(workspace_id) DO UPDATE SET allow_publishing = excluded.allow_publishing",
        workspaceId, allowed,
    )
}
