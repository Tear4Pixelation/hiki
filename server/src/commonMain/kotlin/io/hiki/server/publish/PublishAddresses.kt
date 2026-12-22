package io.hiki.server.publish

import io.hiki.core.access.OrgId
import io.hiki.core.model.isValidUuid
import io.hiki.core.model.newUuidV7
import io.hiki.core.publish.AddressSiteWire
import io.hiki.core.publish.AddressStates
import io.hiki.core.publish.GrantChangeResponse
import io.hiki.core.publish.GrantableWorkspaceWire
import io.hiki.core.publish.OfflineReasons
import io.hiki.core.publish.OrgAddressWire
import io.hiki.core.publish.OrgAddressesResponse
import io.hiki.core.publish.PublicationStatuses
import io.hiki.core.publish.SiteSlugs
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.AccountsSql
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.audit
import io.hiki.server.accounts.longOrNull
import io.hiki.server.accounts.resolveAllAddresses
import io.hiki.server.publish.AddressStore.address
import io.hiki.server.publish.AddressStore.addressByHost
import io.hiki.server.publish.AddressStore.allAddresses
import io.hiki.server.publish.AddressStore.deleteAddress
import io.hiki.server.publish.AddressStore.deleteGrant
import io.hiki.server.publish.AddressStore.grantOf
import io.hiki.server.publish.AddressStore.insertAddress
import io.hiki.server.publish.AddressStore.setAddressState
import io.hiki.server.publish.AddressStore.setGrant
import io.hiki.server.publish.PublishStore.forgetAddressHistory
import io.hiki.server.publish.PublishStore.publicationsOn
import io.hiki.server.publish.PublishStore.updatePublication
import io.hiki.server.publish.PublishStore.version
import io.hiki.core.sql.SqlRow
import io.ktor.http.Url
import io.hiki.server.accounts.base64Url
import io.hiki.server.accounts.newSecret
import io.hiki.server.crypto.hmacSha256
import io.hiki.server.publish.AddressStore.setHttpsState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A host the server admin added (`publish_addresses`, docs/publish.md §11.3). */
data class PublishAddress(
    val id: String,
    val host: String,
    /** One of [AddressStates]. */
    val state: String,
    val checkedAt: Long?,
    /** A Ready address the daily check found no longer pointing here: since when (it stays served). */
    val warningSince: Long?,
    val addedAt: Long,
    val addedBy: String?,
    /** One of [HttpsStates], or null: not checked (DNS isn't Ready, or this server can't make HTTPS requests). */
    val httpsState: String? = null,
    val httpsCheckedAt: Long? = null,
    /** HTTPS worked for this address before and stopped: since when (null while it works or never did). */
    val httpsFailingSince: Long? = null,
) {
    val ready: Boolean get() = state == AddressStates.READY

    /** Ready, but HTTPS was checked and doesn't work (yet): the admin's warning (never the organization's). */
    val httpsProblem: Boolean get() = ready && httpsState != null && httpsState != HttpsStates.OK
}

/** The one workspace an address is granted to (`publish_address_grants`, §11.4). */
internal data class AddressGrant(val addressId: String, val workspaceId: String, val grantedAt: Long, val grantedBy: String?)

/** `publish_addresses` and `publish_address_grants`; every function runs in the caller's transaction. */
internal object AddressStore {
    private const val ADDRESS_COLUMNS = "id, host, state, checked_at, warning_since, added_at, added_by, https_state, https_checked_at, https_failing_since"

    private fun addressOf(row: SqlRow) = PublishAddress(
        id = row.text(0), host = row.text(1), state = row.text(2), checkedAt = row.longOrNull(3), warningSince = row.longOrNull(4),
        addedAt = row.long(5), addedBy = row.textOrNull(6), httpsState = row.textOrNull(7), httpsCheckedAt = row.longOrNull(8),
        httpsFailingSince = row.longOrNull(9),
    )

    fun AccountsSql.address(id: String): PublishAddress? =
        queryOne("SELECT $ADDRESS_COLUMNS FROM publish_addresses WHERE id = ?", id, readRow = ::addressOf)

    fun AccountsSql.addressByHost(host: String): PublishAddress? =
        queryOne("SELECT $ADDRESS_COLUMNS FROM publish_addresses WHERE host = ?", host, readRow = ::addressOf)

    fun AccountsSql.allAddresses(): List<PublishAddress> =
        query("SELECT $ADDRESS_COLUMNS FROM publish_addresses ORDER BY host", readRow = ::addressOf)

    fun AccountsSql.insertAddress(address: PublishAddress) = execute(
        "INSERT INTO publish_addresses($ADDRESS_COLUMNS) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        address.id, address.host, address.state, address.checkedAt, address.warningSince, address.addedAt, address.addedBy,
        address.httpsState, address.httpsCheckedAt, address.httpsFailingSince,
    )

    fun AccountsSql.setAddressState(id: String, state: String, checkedAt: Long, warningSince: Long?) = execute(
        "UPDATE publish_addresses SET state = ?, checked_at = ?, warning_since = ? WHERE id = ?", state, checkedAt, warningSince, id,
    )

    fun AccountsSql.setHttpsState(id: String, httpsState: String?, checkedAt: Long?, failingSince: Long?) = execute(
        "UPDATE publish_addresses SET https_state = ?, https_checked_at = ?, https_failing_since = ? WHERE id = ?",
        httpsState, checkedAt, failingSince, id,
    )

    fun AccountsSql.deleteAddress(id: String) {
        execute("DELETE FROM publish_address_grants WHERE address_id = ?", id)
        execute("DELETE FROM publish_addresses WHERE id = ?", id)
    }

    fun AccountsSql.grantOf(addressId: String): AddressGrant? = queryOne(
        "SELECT address_id, workspace_id, granted_at, granted_by FROM publish_address_grants WHERE address_id = ?", addressId,
    ) { row -> AddressGrant(row.text(0), row.text(1), row.long(2), row.textOrNull(3)) }

    /** The addresses granted to [workspaceId], by host. */
    fun AccountsSql.addressesGrantedTo(workspaceId: String): List<PublishAddress> = query(
        "SELECT ${ADDRESS_COLUMNS.split(", ").joinToString { "a.$it" }} FROM publish_addresses a JOIN publish_address_grants g ON g.address_id = a.id " +
            "WHERE g.workspace_id = ? ORDER BY a.host",
        workspaceId, readRow = ::addressOf,
    )

    fun AccountsSql.setGrant(addressId: String, workspaceId: String, now: Long, grantedBy: String?) = execute(
        "INSERT OR REPLACE INTO publish_address_grants(address_id, workspace_id, granted_at, granted_by) VALUES (?, ?, ?, ?)",
        addressId, workspaceId, now, grantedBy,
    )

    fun AccountsSql.deleteGrant(addressId: String) = execute("DELETE FROM publish_address_grants WHERE address_id = ?", addressId)
}

/**
 * Whether a host points to this server (§11.3): A/AAAA to the server's own addresses, or a CNAME to its name. Both come
 * down to the same test through the system resolver (a CNAME chain resolves to the target's addresses): the host's
 * addresses meet the addresses of the server's own name ([ownHost]) or [ownAddresses] (`HIKI_PUBLIC_ADDRESSES`, for a
 * server whose name resolves elsewhere, such as behind a tunnel). [resolve] is injectable, so tests never touch DNS.
 */
class AddressDns internal constructor(
    private val ownHost: String,
    private val ownAddresses: Set<String> = emptySet(),
    private val resolve: (String) -> List<String> = ::resolveAllAddresses,
) {
    /** True if [host] resolves to one of this server's addresses. Blocking lookups run on the IO dispatcher. */
    suspend fun pointsHere(host: String): Boolean = lookup(host).pointsHere

    /**
     * What [host] resolves to next to what this server expects (its own name's addresses and [ownAddresses]), for the
     * admin's dialog: a host that resolves elsewhere names both lists (§11.3).
     */
    class Lookup(val hostAddresses: List<String>, val expected: List<String>) {
        val pointsHere: Boolean get() = hostAddresses.any { it in expected }
    }

    suspend fun lookup(host: String): Lookup = withContext(Dispatchers.IO) {
        val hostAddresses = runCatching { resolve(host) }.getOrDefault(emptyList()).map(::normalize).distinct()
        val expected = (runCatching { resolve(ownHost) }.getOrDefault(emptyList()) + ownAddresses).map(::normalize).distinct()
        Lookup(hostAddresses, expected)
    }

    /** The records to create at the DNS provider: a CNAME for a subdomain, A and AAAA for a bare domain (§11.3). */
    fun recordsFor(host: String): List<Triple<String, String, String>> {
        if (host.count { it == '.' } >= 2) return listOf(Triple("CNAME", host, ownHost))
        val own = runCatching { resolve(ownHost) }.getOrDefault(emptyList()) + ownAddresses
        val records = own.distinct().map { address -> Triple(if (':' in address) "AAAA" else "A", host, address) }
        return records.ifEmpty { listOf(Triple("A", host, "the server's IPv4 address")) }
    }

    private fun normalize(address: String): String = address.lowercase().removePrefix("[").removeSuffix("]")
}

/**
 * Custom addresses (docs/publish.md §11.3–§11.6): the server admin adds and removes hosts (DNS-checked; no content),
 * the organization's Owners and Admins grant each to one workspace. Losing an address (withdrawn, handed over,
 * removed) takes that workspace's sites on it **offline, not deleted**: unpublished (410), keeping versions, settings
 * and page addresses, with no redirects left, so the next workspace starts clean.
 */
class AddressService internal constructor(
    private val accounts: Accounts,
    private val dns: AddressDns,
    private val clock: Clock,
    /** The HTTPS check's client (§11.3); null: HTTPS isn't checked (the platform can't make HTTPS requests). */
    private val https: AddressHttpsClient? = null,
    /** How long the HTTPS check waits before its second try when Caddy is fetching the certificate. */
    private val httpsRetryDelay: Duration = 3.seconds,
) {
    private val database get() = accounts.database
    private val publicOrigin = accounts.config.publicOrigin.trimEnd('/')

    /** The server's own host name (never an address). */
    val ownHost: String = Url(accounts.config.publicOrigin).host.lowercase()

    /** The default address as the app names it: the public origin without its scheme, port kept (`localhost:18760/p/`). */
    val defaultAddressLabel: String = publicOrigin.substringAfter("://") + "/p/"

    sealed interface AddOutcome {
        data class Added(val address: PublishAddress) : AddOutcome

        /** [message]: the field's error line ("Only the host, no path."). */
        data class Refused(val message: String) : AddOutcome
    }

    // ---- The server admin (/admin → Publishing → Addresses) ----

    suspend fun addresses(): List<PublishAddress> = database.transaction { allAddresses() }

    suspend fun find(id: String): PublishAddress? = if (isValidUuid(id)) database.transaction { address(id) } else null

    /** What the admin sees of an address: the workspace's name only and the URLs of its sites (no titles, §11.3). */
    class AdminView(val address: PublishAddress, val workspaceName: String?, val siteUrls: List<String>)

    suspend fun adminViews(): List<AdminView> = database.transaction {
        allAddresses().map { address ->
            val grant = grantOf(address.id)
            AdminView(address, grant?.let { workspaceLabel(it.workspaceId) }, publicationsOn(address.id).map { siteUrlOf(address.host, it.slug.orEmpty(), publicOrigin) })
        }
    }

    suspend fun records(host: String) = dns.recordsFor(host)

    /** What [host] resolves to and what this server expects (the dialog of an address whose DNS points elsewhere). */
    suspend fun lookup(host: String): AddressDns.Lookup = dns.lookup(host)

    /**
     * Adds [typed] (host only; §11.3): refuses a path, a port, the server's own name, an IP address, an invalid or
     * duplicate host. The new address is checked at once (Checking DNS → Ready or DNS doesn't point here).
     */
    suspend fun add(typed: String, actor: Actor): AddOutcome {
        val host = hostOf(typed)
        when {
            host.isEmpty() -> return AddOutcome.Refused("Enter a host, like docs.example.com.")
            '@' in host -> return AddOutcome.Refused("Only the host, no user name.")
            '?' in host || '#' in host -> return AddOutcome.Refused("Only the host, no query.")
            '/' in host -> return AddOutcome.Refused("Only the host, no path. Paths are chosen when publishing.")
            ':' in host -> return AddOutcome.Refused("Only the host, no port.")
            host == ownHost -> return AddOutcome.Refused("That’s this server’s own name. Sites there are at $ownHost/p/.")
            !SiteSlugs.isValidHost(host) -> return AddOutcome.Refused("That isn’t a valid host name.")
        }
        val now = clock.now().toEpochMilliseconds()
        val address = PublishAddress(newUuidV7(), host, AddressStates.CHECKING, null, null, now, (actor as? Actor.Person)?.userId?.value)
        val added = database.transaction {
            if (addressByHost(host) != null) return@transaction false
            insertAddress(address)
            audit(actor, "publish.addressAdded", clock.now(), "publishAddress", address.id, detail = mapOf("host" to host))
            true
        }
        if (!added) return AddOutcome.Refused("$host is already added.")
        return AddOutcome.Added(check(address.id, actor) ?: address)
    }

    /**
     * "Check again" (and the first check): Ready when the DNS points here, else DNS doesn't point here. A Ready address
     * that stops pointing here stays Ready with a warning ([PublishAddress.warningSince]): it keeps serving while the
     * certificate works (§11.3).
     */
    suspend fun check(addressId: String, actor: Actor = Actor.System): PublishAddress? {
        val address = find(addressId) ?: return null
        val pointsHere = dns.pointsHere(address.host)
        val now = clock.now().toEpochMilliseconds()
        val (state, warning) = when {
            pointsHere -> AddressStates.READY to null
            address.ready -> AddressStates.READY to (address.warningSince ?: now)
            else -> AddressStates.WRONG to null
        }
        val checked = database.transaction {
            val current = address(addressId) ?: return@transaction null
            setAddressState(addressId, state, now, warning)
            if (state != AddressStates.READY) setHttpsState(addressId, null, null, null)
            if (state != current.state || (warning != null) != (current.warningSince != null)) {
                audit(
                    actor, "publish.addressStateChanged", clock.now(), "publishAddress", addressId,
                    detail = mapOf("host" to current.host, "state" to state, "warning" to (warning != null).toString()),
                )
            }
            address(addressId)
        } ?: return null
        // Only a Ready address gets a certificate, so HTTPS is checked after the Ready state is stored (Caddy asks then).
        if (!checked.ready || https == null) return checked
        return checkHttps(checked, actor)
    }

    // ---- HTTPS (§11.3) ----

    /** How often Caddy asked a certificate for each host (the TLS `ask`): tells "being fetched" from "on-demand TLS is off". */
    private val tlsAsks = HashMap<String, Long>()
    private val tlsAsksLock = Mutex()

    /**
     * HTTPS from this server to `https://<host>/_hiki/address-probe?nonce=…`, which only this Hiki answers correctly
     * ([probeAnswer]). The probe's handshake is what makes Caddy fetch the certificate, so a failed first try is tried
     * once more after [httpsRetryDelay] when Caddy asked meanwhile; if it still fails, the certificate is on its way
     * (or fetching it fails): [HttpsStates.PENDING]. A failed handshake Caddy never asked about: on-demand TLS is off.
     */
    private suspend fun checkHttps(address: PublishAddress, actor: Actor): PublishAddress? {
        val client = https ?: return address
        val asksBefore = tlsAskCount(address.host)
        var result = probeOnce(client, address.host)
        if (result == HttpsStates.MISSING && tlsAskCount(address.host) > asksBefore) {
            delay(httpsRetryDelay)
            result = probeOnce(client, address.host).let { second -> if (second == HttpsStates.MISSING) HttpsStates.PENDING else second }
        }
        val now = clock.now().toEpochMilliseconds()
        return database.transaction {
            val current = address(address.id)?.takeIf { it.ready } ?: return@transaction null
            val failingSince = when {
                result == HttpsStates.OK -> null
                current.httpsFailingSince != null -> current.httpsFailingSince
                current.httpsState == HttpsStates.OK -> now
                else -> null
            }
            setHttpsState(address.id, result, now, failingSince)
            if (result != current.httpsState) {
                audit(actor, "publish.addressHttpsChanged", clock.now(), "publishAddress", address.id, detail = mapOf("host" to current.host, "https" to result))
            }
            address(address.id)
        }
    }

    private suspend fun probeOnce(client: AddressHttpsClient, host: String): String {
        val nonce = newSecret()
        val answer = try {
            client.get("https://$host$ADDRESS_PROBE_PATH?nonce=$nonce")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            HttpsAnswer.NoHttps
        }
        return when (answer) {
            is HttpsAnswer.Answered -> if (answer.status == 200 && answer.body.trim() == proofFor(host, nonce)) HttpsStates.OK else HttpsStates.ELSEWHERE
            HttpsAnswer.NoConnection -> HttpsStates.UNREACHABLE
            HttpsAnswer.NoHttps -> HttpsStates.MISSING
        }
    }

    private suspend fun tlsAskCount(host: String): Long = tlsAsksLock.withLock { tlsAsks[host] ?: 0L }

    /**
     * The probe's answer on a Ready address ([ADDRESS_PROBE_PATH]): an HMAC of the host and [nonce] under a key derived
     * from `server-secret.key`, so only this server answers it. Null for a malformed nonce or an address that isn't Ready.
     */
    suspend fun probeAnswer(host: String, nonce: String?): String? {
        if (nonce == null || nonce.length !in 16..64 || !nonce.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return null
        if (servingAddress(host) == null) return null
        return proofFor(host, nonce)
    }

    private fun proofFor(host: String, nonce: String): String =
        base64Url.encode(hmacSha256(accounts.keys.addressProbes, "$host\n$nonce".encodeToByteArray()))

    /** The daily re-check of every address (a system job). */
    suspend fun checkAll(): Int {
        val all = addresses()
        for (address in all) check(address.id)
        return all.count { find(it.id)?.warningSince != null }
    }

    /** The sites on [addressId] that a removal would take offline (their URLs, for the confirm dialog). */
    suspend fun siteUrlsOn(addressId: String): List<String> = database.transaction {
        val address = address(addressId) ?: return@transaction emptyList()
        publicationsOn(addressId).map { siteUrlOf(address.host, it.slug.orEmpty(), publicOrigin) }
    }

    /** Removes the address: its sites go offline (§11.6), the grant and the redirects go. Returns the offline sites. */
    suspend fun remove(addressId: String, actor: Actor): List<AddressSiteWire>? {
        if (!isValidUuid(addressId)) return null
        return database.transaction {
            val address = address(addressId) ?: return@transaction null
            val offline = takeOffline(address, actor)
            deleteAddress(addressId)
            audit(actor, "publish.addressRemoved", clock.now(), "publishAddress", addressId, detail = mapOf("host" to address.host, "sitesOffline" to offline.size.toString()))
            offline
        }
    }

    // ---- TLS and serving ----

    /** Caddy's on-demand TLS `ask` (§11.3): only Ready addresses get a certificate. */
    suspend fun allowsCertificate(domain: String): Boolean {
        val host = domain.trim().lowercase().removeSuffix(".")
        if (!SiteSlugs.isValidHost(host)) return false
        val allowed = database.transaction { addressByHost(host) }?.ready == true
        // Only added addresses are remembered (the map stays as small as the address list).
        if (allowed) tlsAsksLock.withLock { tlsAsks[host] = (tlsAsks[host] ?: 0L) + 1 }
        return allowed
    }

    /** The Ready address serving [host] (the request's `Host`, port removed), or null. */
    suspend fun servingAddress(host: String): PublishAddress? {
        if (host == ownHost || !SiteSlugs.isValidHost(host)) return null
        return database.transaction { addressByHost(host) }?.takeIf { it.ready }
    }

    /** Whether [host] is an added address at all (Ready or not): such a host is never the app. */
    suspend fun isAddedHost(host: String): Boolean =
        host != ownHost && SiteSlugs.isValidHost(host) && database.transaction { addressByHost(host) } != null

    // ---- The organization (Organization settings → Publishing, Org Owners and Admins) ----

    /** The server's one organization (accounts.md decision 14), or null before setup. */
    suspend fun organizationId(): OrgId? = database.transaction {
        queryOne("SELECT id FROM organizations WHERE deleted_at IS NULL ORDER BY created_at LIMIT 1") { OrgId(it.text(0)) }
    }

    /**
     * The workspaces an address can be granted to: the organization's own and its current members' personal ones
     * (a guest's or a former member's personal workspace isn't the organization's to see).
     */
    private suspend fun grantableWorkspaces(orgId: OrgId): List<io.hiki.server.accounts.RegisteredWorkspace> {
        val memberIds = accounts.organizations.members(orgId).filter { it.role != io.hiki.core.access.OrgRole.Guest }.map { it.user.id.value }.toSet()
        return accounts.workspaces.allRegistered().filter {
            (it.ownerKind == "user" && it.ownerId in memberIds) || (it.ownerKind == "org" && it.ownerId == orgId.value)
        }
    }

    /** The list of the grant page: every address with its grant and sites, the workspaces to grant to. */
    suspend fun orgView(orgId: OrgId, owner: Boolean): OrgAddressesResponse {
        val workspaces = grantableWorkspaces(orgId)
        return database.transaction {
            OrgAddressesResponse(
                addresses = allAddresses().map { orgWireOf(it) },
                workspaces = workspaces.map { GrantableWorkspaceWire(refOf(it.ownerKind, it.ownerId, it.id), workspaceLabel(it.id) ?: it.name, personal = it.ownerKind == "user") }
                    .sortedWith(compareBy({ it.personal }, { it.name.lowercase() })),
                owner = owner,
                addUrl = "$publicOrigin/admin/addresses?dialog=add",
            )
        }
    }

    sealed interface GrantOutcome {
        data class Done(val response: GrantChangeResponse) : GrantOutcome
        data object NotFound : GrantOutcome

        /** [reason]: `notReady` (only Ready addresses are granted). */
        data class NotPossible(val reason: String) : GrantOutcome
    }

    /**
     * Grants [addressId] to [workspaceId] (one workspace at a time, §11.1.4); handing it from another workspace takes
     * that workspace's sites on it offline (§11.6) and answers them. [workspace] is as [orgView] names it (an
     * organization workspace's id, `personal:<userId>` for a member's personal workspace).
     */
    suspend fun grant(orgId: OrgId, addressId: String, workspace: String, actor: Actor.Person): GrantOutcome {
        if (!isValidUuid(addressId)) return GrantOutcome.NotFound
        val workspaceId = grantableWorkspaces(orgId).firstOrNull { refOf(it.ownerKind, it.ownerId, it.id) == workspace }?.id
            ?: return GrantOutcome.NotFound
        return database.transaction {
            val address = address(addressId) ?: return@transaction GrantOutcome.NotFound
            if (!address.ready) return@transaction GrantOutcome.NotPossible("notReady")
            val previous = grantOf(addressId)
            if (previous?.workspaceId == workspaceId) return@transaction GrantOutcome.Done(GrantChangeResponse(orgWireOf(address)))
            val offline = if (previous != null) takeOffline(address, actor) else emptyList()
            setGrant(addressId, workspaceId, clock.now().toEpochMilliseconds(), actor.userId.value)
            audit(
                actor, "publish.addressGranted", clock.now(), "publishAddress", addressId, orgId = orgId.value, workspaceId = workspaceId,
                detail = buildMap {
                    put("host", address.host)
                    previous?.let { put("from", it.workspaceId) }
                    put("sitesOffline", offline.size.toString())
                },
            )
            GrantOutcome.Done(GrantChangeResponse(orgWireOf(address), offline))
        }
    }

    /** Withdraws [addressId]'s grant: the workspace's sites on it go offline (§11.6). */
    suspend fun withdraw(orgId: OrgId, addressId: String, actor: Actor.Person): GrantOutcome {
        if (!isValidUuid(addressId)) return GrantOutcome.NotFound
        return database.transaction {
            val address = address(addressId) ?: return@transaction GrantOutcome.NotFound
            val previous = grantOf(addressId) ?: return@transaction GrantOutcome.Done(GrantChangeResponse(orgWireOf(address)))
            val offline = takeOffline(address, actor)
            deleteGrant(addressId)
            audit(
                actor, "publish.addressWithdrawn", clock.now(), "publishAddress", addressId, orgId = orgId.value, workspaceId = previous.workspaceId,
                detail = mapOf("host" to address.host, "sitesOffline" to offline.size.toString()),
            )
            GrantOutcome.Done(GrantChangeResponse(orgWireOf(address), offline))
        }
    }

    // ---- Shared ----

    private fun AccountsSql.orgWireOf(address: PublishAddress): OrgAddressWire {
        val grant = grantOf(address.id)
        val sites = publicationsOn(address.id).map { siteWireOf(address, it) }
        return OrgAddressWire(
            id = address.id, host = address.host, state = address.state, dnsWarningSince = address.warningSince,
            workspaceId = grant?.let { workspaceRef(it.workspaceId) }, workspaceName = grant?.let { workspaceLabel(it.workspaceId) },
            siteCount = sites.size, sites = sites,
        )
    }

    private fun AccountsSql.siteWireOf(address: PublishAddress, publication: Publication): AddressSiteWire {
        val live = publication.liveVersionId?.let { version(it) }
        return AddressSiteWire(
            publicationId = publication.id, workspaceId = workspaceRef(publication.workspaceId), siteName = publication.siteName,
            address = siteUrlOf(address.host, publication.slug.orEmpty(), publicOrigin), status = publication.status,
            liveVersionLabel = live?.label, publishedAt = live?.createdAt,
        )
    }

    /**
     * Every site on [address] goes offline (§11.6): unpublished, its path released (slug null, no address), the reason
     * and former URL kept for the Publish tab; the address's redirect history goes. Versions, settings and page
     * addresses stay. Returns the sites as they were.
     */
    private fun AccountsSql.takeOffline(address: PublishAddress, actor: Actor): List<AddressSiteWire> {
        val now = clock.now().toEpochMilliseconds()
        val sites = publicationsOn(address.id)
        val wires = sites.map { siteWireOf(address, it) }
        for (publication in sites) {
            updatePublication(
                publication.copy(
                    status = PublicationStatuses.UNPUBLISHED, liveVersionId = null, unpublishedAt = now, updatedAt = now, slug = null,
                    addressId = null, offlineReason = OfflineReasons.ADDRESS_LOST, offlineFrom = siteUrlOf(address.host, publication.slug.orEmpty(), publicOrigin),
                ),
            )
            audit(actor, "publish.siteOffline", clock.now(), "publication", publication.id, workspaceId = publication.workspaceId, detail = mapOf("host" to address.host))
        }
        forgetAddressHistory(address.id)
        execute("UPDATE workspace_publish_settings SET last_address_id = NULL WHERE last_address_id = ?", address.id)
        return wires
    }

    /** A workspace's name for the admin and the grant page; a personal one reads "<owner>’s workspace" (§11.4). */
    /**
     * How the organization's pages name a workspace: an organization workspace by its id, a personal one as
     * `personal:<owner's user id>` (A30: a personal workspace's id stays private, even to the organization's Admins).
     */
    private fun AccountsSql.workspaceRef(workspaceId: String): String {
        val owner = queryOne("SELECT owner_kind, owner_id FROM workspaces WHERE id = ?", workspaceId) { it.text(0) to it.text(1) } ?: return workspaceId
        return if (owner.first == "user") refOf(owner.first, owner.second, workspaceId) else workspaceId
    }

    private fun AccountsSql.workspaceLabel(workspaceId: String): String? {
        val row = queryOne("SELECT name, owner_kind, owner_id FROM workspaces WHERE id = ? AND deleted_at IS NULL", workspaceId) { Triple(it.text(0), it.text(1), it.text(2)) }
            ?: return null
        if (row.second != "user") return row.first
        val owner = queryOne("SELECT display_name FROM users WHERE id = ?", row.third) { it.text(0) } ?: return row.first
        return "$owner’s workspace"
    }

    companion object {
        private const val PERSONAL_PREFIX = "personal:"

        private fun refOf(ownerKind: String, ownerId: String, workspaceId: String): String =
            if (ownerKind == "user") PERSONAL_PREFIX + ownerId else workspaceId

        /** `https://<host>/` or `https://<host>/<path>/`. */
        /** A custom address's site URL: https, or http with the port behind a private http development origin ([io.hiki.core.publish.PublishOrigins]). */
        fun siteUrlOf(host: String, path: String, publicOrigin: String): String = io.hiki.core.publish.PublishOrigins.customSiteUrl(host, path, publicOrigin)

        /**
         * The host in what the admin typed or pasted (§11.3): trimmed and lower case, without `https://`/`http://`, one
         * trailing slash and a trailing dot, so `https://Docs.Example.com/` is `docs.example.com`. A real path, a port,
         * a user name or a query stays in the answer for [add] to refuse.
         */
        fun hostOf(typed: String): String {
            val lowered = typed.trim().lowercase()
            val withoutScheme = when {
                lowered.startsWith("https://") -> lowered.removePrefix("https://")
                lowered.startsWith("http://") -> lowered.removePrefix("http://")
                else -> lowered
            }
            return withoutScheme.removeSuffix("/").removeSuffix(".")
        }
    }
}
