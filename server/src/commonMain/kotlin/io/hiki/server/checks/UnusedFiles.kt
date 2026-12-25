package io.hiki.server.checks

import io.hiki.core.access.UserId
import io.hiki.core.checks.CheckActions
import io.hiki.core.checks.CheckFacts
import io.hiki.core.checks.CheckNames
import io.hiki.core.files.FileAccess
import io.hiki.core.files.FileId
import io.hiki.core.files.FileRules
import io.hiki.core.notifications.NotificationKind
import io.hiki.server.LocalPrincipals
import io.hiki.server.accounts.Accounts
import io.hiki.server.files.FileChange
import io.hiki.server.files.FileStore
import io.hiki.server.files.isUnused
import io.hiki.server.notifications.InboxFiles
import io.hiki.server.notifications.InboxRecipient
import io.hiki.server.notifications.InboxWorkspaceFiles
import io.hiki.server.workspaces.WorkspaceOpening
import io.hiki.server.workspaces.WorkspaceUse
import io.hiki.server.workspaces.Workspaces
import kotlin.time.Clock

/**
 * The `files-unused` check (docs/files.md §5): daily, every file that has been on no page for
 * [FileRules.UNUSED_AFTER_DAYS] days gives **its uploader** one Inbox item with Delete, Keep and Show in Files. The days
 * are fixed, not an organization's setting, and nobody else is told or sees the findings: a file's name is content, and
 * an organization's Owners and Admins needn't have access to the workspace. Files of agents, link holders and removed
 * accounts are only on the Files page's warning.
 *
 * Whether the item may show is decided again at every read ([resolve]) and every action ([act]).
 */
internal class UnusedFiles(private val accounts: Accounts, private val workspaces: Workspaces, private val clock: Clock) : InboxFiles {
    private val now: () -> Long = { clock.now().toEpochMilliseconds() }

    suspend fun candidates(now: Long): List<CheckCandidate> {
        val found = ArrayList<CheckCandidate>()
        for (workspace in accounts.workspaces.allRegistered()) {
            val use = workspaces.registry.withWorkspace(workspace.id) { open ->
                val store = FileStore(open.service, this.now)
                store.track()
                for (facts in store.listFacts()) {
                    if (!facts.isUnused(now)) continue
                    val uploader = facts.file.uploaderUserId?.let(::UserId) ?: continue
                    if (workspaces.isBlockedIn(workspace.id, uploader)) continue
                    if (!FileAccess.mayDelete(open.service.gateFor(LocalPrincipals.userKey(uploader.value)).fileUse(facts))) continue
                    val subject = CheckNames.fileSubject(workspace.id, facts.file.id.value)
                    found += CheckCandidate(
                        subjectId = subject, orgId = null, workspaceId = workspace.id, pageId = null, kind = NotificationKind.FileCheck,
                        facts = CheckFacts(
                            CheckNames.FILES_UNUSED, subject, createdAt = facts.file.createdAt, lastUsedAt = facts.file.unusedSince(now),
                            subjectName = facts.file.listedName, thresholdDays = FileRules.UNUSED_AFTER_DAYS, creatorId = uploader.value,
                        ),
                        creator = uploader,
                    )
                }
            }
            if (use is WorkspaceUse.Busy) {
                // Not looked at today: what was found before stands, or its items would leave and come back as new ones.
                accounts.checks.findings(CheckNames.FILES_UNUSED).filter { it.workspaceId == workspace.id }.mapTo(found) { finding ->
                    CheckCandidate(finding.subjectId, null, workspace.id, null, NotificationKind.FileCheck, finding.facts, finding.facts.creatorId?.let(::UserId))
                }
            }
        }
        return found
    }

    /** Delete or Keep from the Inbox by [userId], with the rights and the file's use as they are now. */
    suspend fun act(finding: Finding, action: String, userId: UserId): Boolean {
        val workspaceId = finding.subjectId.substringBefore('/')
        val id = FileId.parse(finding.subjectId.substringAfter('/')) ?: return false
        val principalKey = LocalPrincipals.userKey(userId.value)
        val opening = workspaces.open(principalKey, workspaceId)
        if (opening !is WorkspaceOpening.Opened) return false
        return opening.lease.use { lease ->
            val store = FileStore(lease.workspace.service, now)
            when (action) {
                CheckActions.KEEP -> store.keep(id, principalKey) is FileChange.Done
                // The item says "on no page": if that changed since, deleting would take it off a page unasked.
                CheckActions.DELETE -> {
                    val change = store.delete(id, principalKey, onlyUnused = true)
                    if (change is FileChange.Done) workspaces.onFilesChanged(lease.workspace, change.facts)
                    change is FileChange.Done
                }
                else -> false
            }
        }
    }

    override suspend fun resolve(viewer: InboxRecipient, workspaceId: String, fileIds: Set<String>): InboxWorkspaceFiles? {
        if (fileIds.isEmpty() || workspaces.isBlockedIn(workspaceId, viewer.personId)) return null
        val opening = workspaces.registry.acquire(workspaceId)
        if (opening !is WorkspaceOpening.Opened) return null
        return opening.lease.use { lease ->
            val store = FileStore(lease.workspace.service, now)
            val gate = lease.workspace.service.gateFor(viewer.principalKey)
            val names = store.filesOf(fileIds.mapNotNull(FileId::parse)).map { (file, _) -> store.facts(file) }
                .filter { it.isUnused(now()) && FileAccess.mayDelete(gate.fileUse(it)) }
                .associate { it.file.id.value to it.file.listedName }
            InboxWorkspaceFiles(gate, names)
        }
    }
}
