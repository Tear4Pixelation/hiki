package io.hiki.server.workspaces

import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.LinkId
import io.hiki.core.access.UserId
import io.hiki.core.accounts.ImportedType
import io.hiki.core.accounts.LinkStatuses
import io.hiki.core.accounts.LinkTargetKinds
import io.hiki.core.accounts.TemplateImportResponse
import io.hiki.core.accounts.TemplatePreviewResponse
import io.hiki.core.accounts.TemplatePreviewType
import io.hiki.core.accounts.TemplateTarget
import io.hiki.core.accounts.WorkspaceRelations
import io.hiki.core.model.DeviceId
import io.hiki.core.model.OperationId
import io.hiki.core.model.TypeId
import io.hiki.core.model.derivedUuid
import io.hiki.core.operations.Operation
import io.hiki.core.operations.OperationLimits
import io.hiki.core.properties.TEMPLATE_FORMAT_VERSION
import io.hiki.core.properties.TemplateBundle
import io.hiki.core.properties.planImportTemplate
import io.hiki.core.sync.PushResult
import io.hiki.server.Principal
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.ShareLink
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Importing type templates (docs/accounts.md A26 "Its definition as a template", ui-share.md §2), hosted mode only.
 *
 * - **Holding a template link** ([heldLink]): it works now (active, not expired or switched off), it is a template link,
 *   its type is live, the caller is in its audience and, with a password, unlocked it in this browser session. A
 *   template link is **never kept** (kept links make their holder a guest of the source workspace, `keepersIn`), so
 *   holding it gives no access to anything in the source workspace: only its bundle.
 * - **What it carries** ([bundleOfLink]): the type and the dependencies its creator chose, limited to the types the type
 *   really uses now (a stale or forged id names nothing). Properties that use any other type are left out.
 * - **Where it may go** ([targets]): the caller's member workspaces where `AccessPolicy.canCreateTypes` holds.
 * - **The import** ([import]): `planImportTemplate` against the target's live type names, pushed as the caller's own
 *   operations through the target's writer, which authorizes every change like any client push (A19).
 *
 * Every refusal that could tell a hidden thing apart is [ImportOutcome.NotFound].
 */
class TemplateImports(
    private val accounts: Accounts,
    private val workspaces: Workspaces,
    private val quotas: StorageQuotas?,
    private val clock: Clock,
) {
    private val writeLocksGuard = Mutex()
    private val writeLocks = HashMap<String, Mutex>()

    /** The template link [linkId] if [user] holds it now (see the class), else null. */
    suspend fun heldLink(user: Principal.User, linkId: LinkId): ShareLink? {
        val roster = accounts.links.current()
        val link = roster.link(linkId) ?: return null
        if (link.target.kind != LinkTargetKinds.TYPE_TEMPLATE) return null
        if (roster.statusOf(link, clock.now()) != LinkStatuses.ACTIVE) return null
        val orgRole = roster.organizationOf(link.workspaceId)?.let { accounts.organizations.roleOf(it, user.userId) }
        if (!roster.audienceMet(link, user.userId, orgRole)) return null
        if (link.hasPassword && !accounts.links.isUnlocked(user.sessionId, link.id)) return null
        return link
    }

    /**
     * The bundle [link] carries now (its type, its chosen dependencies the type still uses, and the description page and
     * self-contained saved views when its creator included them), or null. The creator, a workspace Admin, chose it.
     */
    suspend fun bundleOfLink(link: ShareLink): TemplateBundle? {
        val options = link.templateOptions
        return bundleOfType(link.workspaceId, TypeId(link.target.id), options?.dependencies.orEmpty(), options?.description == true, options?.savedViews == true, viewerKey = null)
    }

    /**
     * The bundle of [typeId] in [workspaceId] with those of [dependencies] that [typeId] uses now, plus its description
     * page ([description]) and its self-contained saved views ([savedViews]); null if the type isn't live (or the
     * workspace can't be opened). With [viewerKey] (the share dialog's "Add to workspace", open to anyone who sees the
     * type, the user 2026-11-24) only what that principal may see goes in: the type itself, dependencies of its schema
     * closure, saved views it can view. Without it, the caller decided (a template link's creator).
     */
    suspend fun bundleOfType(
        workspaceId: String,
        typeId: TypeId,
        dependencies: Collection<String>,
        description: Boolean,
        savedViews: Boolean,
        viewerKey: String?,
    ): TemplateBundle? {
        val use = workspaces.registry.withWorkspace(workspaceId) { open ->
            val policy = viewerKey?.let { key ->
                val tree = open.service.accessSnapshot.tree
                AccessPolicy(open.principals.factsOf(key, tree.access, tree.settings), tree)
            }
            if (policy != null && !policy.canViewSchema(typeId)) return@withWorkspace null
            val used = open.service.templateDependencies(typeId).keys
            val chosen = dependencies.map(::TypeId).filter { it in used && (policy == null || policy.canViewSchema(it)) }
            open.service.templateBundle(listOf(typeId) + chosen, description, savedViews) { savedViewId -> policy == null || policy.canViewSavedView(savedViewId) }
                ?.takeIf { bundle -> bundle.types.firstOrNull()?.type?.id == typeId }
        }
        return (use as? WorkspaceUse.Done)?.value
    }

    /** What the import screen shows of [bundle]: names and counts only. */
    fun previewOf(bundle: TemplateBundle): TemplatePreviewResponse = TemplatePreviewResponse(
        types = bundle.types.map { template ->
            TemplatePreviewType(template.type.name, template.type.icon, template.properties.size, template.properties.count { it.isComputed })
        },
        omittedProperties = bundle.omittedProperties,
        savedViews = bundle.savedViews.mapNotNull { io.hiki.core.databases.parseSavedViewConfig(it)?.name },
        omittedSavedViews = bundle.omittedSavedViews,
        description = bundle.description.isNotEmpty(),
    )

    /** [userId]'s member workspaces where they may create types, in "My workspaces" order. */
    suspend fun targets(userId: UserId): List<TemplateTarget> {
        val key = principalKeyOf(userId)
        return workspaces.listFor(key).workspaces.filter { it.relation == WorkspaceRelations.MEMBER }.mapNotNull { summary ->
            if (!mayCreateTypes(summary.id, key)) return@mapNotNull null
            TemplateTarget(summary.id, summary.name, personal = summary.ownedByMe && summary.ownerKind == "user", organizationName = summary.organizationName)
        }
    }

    private suspend fun mayCreateTypes(workspaceId: String, principalKey: String): Boolean {
        val use = workspaces.registry.withWorkspace(workspaceId) { open ->
            val tree = open.service.accessSnapshot.tree
            AccessPolicy(open.principals.factsOf(principalKey, tree.access, tree.settings), tree).canCreateTypes
        }
        return (use as? WorkspaceUse.Done)?.value == true
    }

    /** What [import] did. */
    sealed interface ImportOutcome {
        data class Done(val response: TemplateImportResponse) : ImportOutcome

        /** The target isn't one of the caller's workspaces (or doesn't exist), or the template is gone. */
        data object NotFound : ImportOutcome

        /** A workspace of theirs where they may not create types. */
        data object NeedsSchemaEdit : ImportOutcome

        /** The target is over its storage quota. */
        data object OverQuota : ImportOutcome

        /** The writer refused a change (a concurrent access change); [partly] if earlier operations went in. */
        data class Refused(val partly: Boolean) : ImportOutcome
    }

    /** Copies [bundle] into [targetWorkspaceId] as [userId]'s operations (one write; see the class). */
    suspend fun import(userId: UserId, bundle: TemplateBundle, targetWorkspaceId: String): ImportOutcome {
        if (bundle.formatVersion > TEMPLATE_FORMAT_VERSION || bundle.types.isEmpty()) return ImportOutcome.NotFound
        val key = principalKeyOf(userId)
        val member = workspaces.listFor(key).workspaces.firstOrNull { it.id == targetWorkspaceId && it.relation == WorkspaceRelations.MEMBER }
            ?: return ImportOutcome.NotFound
        val use = workspaces.registry.withWorkspace(targetWorkspaceId) { open ->
            val tree = open.service.accessSnapshot.tree
            val policy = AccessPolicy(open.principals.factsOf(key, tree.access, tree.settings), tree)
            if (!policy.canCreateTypes) return@withWorkspace ImportOutcome.NeedsSchemaEdit
            // Saved views need the saved-views right in the target; without it the types still go in, the views don't.
            val skippedViews = if (policy.canEditSavedViews) 0 else bundle.savedViews.size
            val admitted = if (skippedViews == 0) bundle else bundle.copy(savedViews = emptyList())
            val plan = planImportTemplate(admitted, open.service.liveTypeNames())
            when (val pushed = push(open, key, userId, plan.changes)) {
                null -> ImportOutcome.Done(
                    TemplateImportResponse(
                        targetWorkspaceId,
                        member.name,
                        plan.createdTypes.map { (typeId, name) -> ImportedType(typeId.value, name) },
                        savedViews = plan.savedViews,
                        savedViewsLeftOut = bundle.omittedSavedViews + skippedViews,
                        description = plan.description,
                    ),
                )
                else -> pushed
            }
        }
        return (use as? WorkspaceUse.Done)?.value ?: ImportOutcome.NotFound
    }

    /** Pushes [changes] as [principalKey]'s operations from the user's import device; null when all went in. */
    private suspend fun push(open: OpenWorkspace, principalKey: String, userId: UserId, changes: List<io.hiki.core.operations.Change>): ImportOutcome? {
        val service = open.service
        val deviceId = DeviceId(derivedUuid("hiki-template-import|${userId.value}"))
        return writeLock("${userId.value}|${open.id}").withLock {
            var nextSequence = service.lastDeviceSequence(deviceId) + 1
            val createdAt = Instant.fromEpochMilliseconds(clock.now().toEpochMilliseconds())
            for ((index, chunk) in changes.chunked(OperationLimits.MAX_CHANGES_PER_OPERATION).withIndex()) {
                var attempts = 0
                while (true) {
                    val operation = Operation(operationId = OperationId.generate(), deviceId = deviceId, deviceSequence = nextSequence, createdAt = createdAt, changes = chunk)
                    if (quotas != null && !quotas.admitsPush(service, listOf(operation))) return@withLock if (index == 0) ImportOutcome.OverQuota else ImportOutcome.Refused(partly = true)
                    when (val result = service.push(listOf(operation), principalKey).single()) {
                        PushResult.Accepted, PushResult.Duplicate -> {
                            nextSequence++
                            break
                        }
                        is PushResult.OutOfOrder -> {
                            if (++attempts > MAX_SEQUENCE_RETRIES) return@withLock ImportOutcome.Refused(partly = index > 0)
                            nextSequence = result.expectedDeviceSequence
                        }
                        is PushResult.Rejected -> return@withLock ImportOutcome.Refused(partly = index > 0)
                    }
                }
            }
            null
        }
    }

    private suspend fun writeLock(key: String): Mutex = writeLocksGuard.withLock {
        if (writeLocks.size > MAX_IDLE_LOCKS) writeLocks.entries.removeAll { !it.value.isLocked }
        writeLocks.getOrPut(key) { Mutex() }
    }

    private companion object {
        const val MAX_SEQUENCE_RETRIES = 3
        const val MAX_IDLE_LOCKS = 1_000

        fun principalKeyOf(userId: UserId): String = "u:${userId.value}"
    }
}
