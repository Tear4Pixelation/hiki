package io.hiki.app.publish

import io.hiki.app.sharing.ShareCall
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A [PublishBackend] resolved on first use ([resolver]: `HikiAccountBackend.publishBackend`, which needs the account's
 * runtime). Where it resolves to null (no accounts on the server) the tab reads `Off("localOnly")` and every other call
 * not found.
 */
class LazyPublishBackend(override val workspaceId: String, private val resolver: suspend () -> PublishBackend?) : PublishBackend {
    private val mutex = Mutex()
    private var resolved: PublishBackend? = null
    private var tried = false

    suspend fun resolve(): PublishBackend? = mutex.withLock {
        if (!tried) {
            resolved = resolver()
            tried = resolved != null
        }
        resolved
    }

    private suspend fun <Value> on(call: suspend (PublishBackend) -> ShareCall<Value>): ShareCall<Value> =
        resolve()?.let { call(it) } ?: ShareCall.NotFound

    override suspend fun publishTab(pageId: String): ShareCall<PublishTab> {
        val backend = resolve() ?: return ShareCall.Ok(
            PublishTab(
                availability = PublishAvailability.Off("localOnly"), role = PublishRole.ReadOnly, host = "", scopePageCounts = emptyMap(),
                publication = null, coveredBy = null, versions = emptyList(), changes = emptyList(), suggestedLabel = "v1.0",
                suggestedSlug = "", suggestedSiteName = "", defaultLanguage = "en",
            ),
        )
        return backend.publishTab(pageId)
    }

    override suspend fun preflight(pageId: String, scope: PublishScope) = on { it.preflight(pageId, scope) }
    override suspend fun checkSlug(slug: String, publicationId: String?) = on { it.checkSlug(slug, publicationId) }
    override suspend fun publish(request: PublishRequest) = on { it.publish(request) }
    override suspend fun pageDiff(publicationId: String, pageId: String) = on { it.pageDiff(publicationId, pageId) }
    override suspend fun setListed(publicationId: String, listed: Boolean) = on { it.setListed(publicationId, listed) }
    override suspend fun makeLive(publicationId: String, versionId: String) = on { it.makeLive(publicationId, versionId) }
    override suspend fun unpublish(publicationId: String) = on { it.unpublish(publicationId) }
    override suspend fun deleteVersion(publicationId: String, versionId: String) = on { it.deleteVersion(publicationId, versionId) }
    override suspend fun restoreVersion(publicationId: String, versionId: String) = on { it.restoreVersion(publicationId, versionId) }
    override suspend fun addresses() = on { it.addresses() }
    override suspend fun checkSitePath(addressId: String?, path: String, publicationId: String?) = on { it.checkSitePath(addressId, path, publicationId) }
    override suspend fun publicSites() = on { it.publicSites() }
    override suspend fun sitePages(publicationId: String) = on { it.sitePages(publicationId) }
    override suspend fun setPageAddress(publicationId: String, pageId: String, address: String?) = on { it.setPageAddress(publicationId, pageId, address) }
}
