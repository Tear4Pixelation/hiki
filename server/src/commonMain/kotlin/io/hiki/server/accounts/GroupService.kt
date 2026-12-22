package io.hiki.server.accounts

import io.hiki.core.access.GroupId
import io.hiki.core.access.GroupScope
import io.hiki.core.access.OrgId
import io.hiki.core.access.UserId
import io.hiki.core.accounts.GroupMemberSources
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Who changes a group's members (accounts.md §7a GR9): a person in Hiki, or an identity provider through its claims at
 * sign-in or through SCIM. [GroupService] is the one entry point for membership writes; it refuses `User` writes on a
 * group linked to a provider (`ssoManaged`) and provider writes on any other group.
 */
sealed interface GroupActor {
    /** A manager or admin in Hiki (the API, the admin pages; the invite links' group parts on behalf of their creator). */
    data class User(val userId: UserId, val sessionId: String? = null) : GroupActor

    /** The claims of an SSO sign-in through provider [providerId] (`org_identity_providers.id`). */
    data class Sso(val providerId: String) : GroupActor

    /** SCIM provisioning by provider [providerId] (later; the same rules as [Sso]). */
    data class Scim(val providerId: String) : GroupActor
}

/** One row of `org_identity_providers` as the seam needs it: its organization, display name and claim mapping. */
data class IdentityProvider(val id: String, val orgId: OrgId, val name: String, val groupMapping: Map<String, GroupId>)

/**
 * **The SSO and SCIM seam of groups** (accounts.md §7a GR9, M8.7 GR-M7): every membership write of a group goes
 * through here with a [GroupActor].
 *
 * - A group **linked** to a provider (`groups.sso_*`): its members are the provider's: `User` writes are refused
 *   [WriteResult.SsoManaged] (the read-only UI shows `sync_lock` and the provider's name); only that provider's
 *   [GroupActor.Sso] / [GroupActor.Scim] write them (`source = sso`). Who it reaches (entries, roles, type grants) stays
 *   editable in Hiki.
 * - Any other group: `User` writes as before (manual or invite); provider writes are refused [WriteResult.NotLinked].
 * - [reconcileClaims]: at an SSO sign-in the provider's mapping (claim value → group) makes the user's memberships of
 *   that provider's linked groups exactly the claimed ones, in one pass (adds and removes, each audited). SSO itself is
 *   not built: nothing calls it outside tests yet, and no provider rows exist until it is.
 *
 * Audit events are [GroupDirectory]'s (`group.memberAdded` / `group.memberRemoved` with `source`/`reason` `sso`).
 */
class GroupService internal constructor(private val accounts: Accounts) {
    private val directory: GroupDirectory get() = accounts.groups
    private val mappingJson = Json { ignoreUnknownKeys = true }

    /** The answer of a membership write. */
    sealed interface WriteResult {
        data object Done : WriteResult
        data object NotFound : WriteResult

        /** A `User` write on a group whose members come from a provider (GR9). */
        data object SsoManaged : WriteResult

        /** A provider write on a group not linked to that provider. */
        data object NotLinked : WriteResult

        /** The group is full (GR11's soft limit). */
        data object Full : WriteResult
    }

    /** Null if [actor] may change [group]'s members (the actor rule of GR9), else the refusal. */
    private fun refusalFor(group: StoredGroup, actor: GroupActor): WriteResult? {
        val link = group.record.sso
        return when (actor) {
            is GroupActor.User -> if (link != null) WriteResult.SsoManaged else null
            is GroupActor.Sso -> if (link == null || link.providerId != actor.providerId || link.via != SSO_VIA_CLAIM) WriteResult.NotLinked else null
            is GroupActor.Scim -> if (link == null || link.providerId != actor.providerId || link.via != SSO_VIA_SCIM) WriteResult.NotLinked else null
        }
    }

    private fun auditActor(actor: GroupActor): Actor = when (actor) {
        is GroupActor.User -> Actor.Person(actor.userId, actor.sessionId)
        is GroupActor.Sso, is GroupActor.Scim -> Actor.System
    }

    private fun organizationOf(group: StoredGroup): OrgId? = (group.scope as? GroupScope.Org)?.orgId

    /** Adds [userId] to [groupId] for [actor] ([source]: `manual` for people, `sso` for providers; [sourceId] the link or provider). */
    suspend fun addMember(groupId: GroupId, userId: UserId, actor: GroupActor, source: String = GroupMemberSources.MANUAL, sourceId: String? = null, orgId: OrgId? = null): WriteResult {
        val group = directory.ensureLoaded().group(groupId) ?: return WriteResult.NotFound
        refusalFor(group, actor)?.let { return it }
        val effectiveSource = if (actor is GroupActor.User) source else GroupMemberSources.SSO
        val effectiveSourceId = if (actor is GroupActor.User) sourceId else (actor as? GroupActor.Sso)?.providerId ?: (actor as? GroupActor.Scim)?.providerId
        val added = directory.addMember(groupId, userId, effectiveSource, effectiveSourceId, auditActor(actor), orgId ?: organizationOf(group))
        return if (added) WriteResult.Done else WriteResult.Full
    }

    /** Removes [userId] from [groupId] for [actor]; [reason] `manual`, `sso`, `invite`. */
    suspend fun removeMember(groupId: GroupId, userId: UserId, actor: GroupActor, reason: String = "manual", orgId: OrgId? = null): WriteResult {
        val group = directory.ensureLoaded().group(groupId) ?: return WriteResult.NotFound
        refusalFor(group, actor)?.let { return it }
        val effectiveReason = if (actor is GroupActor.User) reason else "sso"
        return if (directory.removeMember(groupId, userId, effectiveReason, auditActor(actor), orgId ?: organizationOf(group))) WriteResult.Done else WriteResult.NotFound
    }

    // ---- Identity providers (A7) ----

    /** Every identity provider of [orgId] with its claim mapping (empty until SSO exists). */
    suspend fun providersOf(orgId: OrgId): List<IdentityProvider> = accounts.database.transaction {
        query("SELECT id, org_id, name, group_mapping_json FROM org_identity_providers WHERE org_id = ? ORDER BY name", orgId.value) { row ->
            IdentityProvider(row.text(0), OrgId(row.text(1)), row.text(2), mappingOf(row.text(3)))
        }
    }

    /** One provider, or null. */
    suspend fun provider(providerId: String): IdentityProvider? = accounts.database.transaction {
        queryOne("SELECT id, org_id, name, group_mapping_json FROM org_identity_providers WHERE id = ?", providerId) { row ->
            IdentityProvider(row.text(0), OrgId(row.text(1)), row.text(2), mappingOf(row.text(3)))
        }
    }

    /**
     * Registers an identity provider of [orgId] (the seam for SSO's setup, later; tests use it now) with its claim
     * [mapping]; audited `org.identityProviderAdded` (ids only). Returns its id.
     */
    suspend fun registerProvider(orgId: OrgId, kind: String, name: String, mapping: Map<String, GroupId>, actor: Actor): String {
        val providerId = io.hiki.core.model.newUuidV7()
        val now = accounts.clock.now()
        val mappingText = JsonObject(mapping.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value.value) }).toString()
        accounts.database.transaction {
            execute(
                "INSERT INTO org_identity_providers(id, org_id, kind, name, group_mapping_json, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                providerId, orgId.value, kind, name, mappingText, now.millis(),
            )
            audit(actor, "org.identityProviderAdded", now, "identityProvider", providerId, orgId = orgId.value, detail = mapOf("kind" to kind))
        }
        return providerId
    }

    /**
     * Links [groupId] to [providerId]'s group [externalId] ([via] `claim` or `scim`): from then on its members are the
     * provider's (GR9). Audited `group.ssoLinked`. False if the group or the provider is unknown, or they belong to
     * different organizations.
     */
    suspend fun link(groupId: GroupId, providerId: String, externalId: String, via: String, actor: Actor): Boolean {
        val group = directory.ensureLoaded().group(groupId) ?: return false
        val provider = provider(providerId) ?: return false
        if (group.scope != GroupScope.Org(provider.orgId) || (via != SSO_VIA_CLAIM && via != SSO_VIA_SCIM)) return false
        val now = accounts.clock.now()
        accounts.database.transaction {
            execute("UPDATE groups SET sso_provider_id = ?, sso_external_id = ?, sso_via = ?, sso_synced_at = NULL WHERE id = ?", providerId, externalId, via, groupId.value)
            audit(actor, "group.ssoLinked", now, "group", groupId.value, orgId = provider.orgId.value, detail = mapOf("via" to via))
        }
        directory.reload()
        return true
    }

    /** The display name of provider [providerId] for the `sync_lock` tag ("Okta"), or null. */
    suspend fun providerName(providerId: String): String? = provider(providerId)?.name

    private fun mappingOf(text: String): Map<String, GroupId> = runCatching {
        (mappingJson.parseToJsonElement(text) as JsonObject).mapValues { GroupId(it.value.jsonPrimitive.content) }
    }.getOrDefault(emptyMap())

    /**
     * GR9's claim route: at an SSO sign-in of [userId] through [providerId] with [claims] (the claim values), the user's
     * memberships of the provider's linked groups become exactly the mapped ones. Returns the groups that changed (the
     * caller sends `GroupsChanged` for them).
     */
    suspend fun reconcileClaims(providerId: String, userId: UserId, claims: Set<String>): Set<GroupId> {
        val provider = provider(providerId) ?: return emptySet()
        val roster = directory.ensureLoaded()
        val linked = roster.all().filter { it.record.sso?.providerId == providerId && it.record.sso?.via == SSO_VIA_CLAIM }.map { it.id }.toSet()
        val wanted = claims.mapNotNull { provider.groupMapping[it] }.filter { it in linked }.toSet()
        val changed = LinkedHashSet<GroupId>()
        val actor = GroupActor.Sso(providerId)
        for (groupId in linked) {
            val isIn = userId in roster.membersOf(groupId)
            when {
                groupId in wanted && !isIn -> if (addMember(groupId, userId, actor) == WriteResult.Done) changed += groupId
                groupId !in wanted && isIn -> if (removeMember(groupId, userId, actor) == WriteResult.Done) changed += groupId
            }
        }
        return changed
    }

    companion object {
        /** `groups.sso_via` of a group fed by sign-in claims. */
        const val SSO_VIA_CLAIM: String = "claim"

        /** `groups.sso_via` of a group fed by SCIM. */
        const val SSO_VIA_SCIM: String = "scim"
    }
}
