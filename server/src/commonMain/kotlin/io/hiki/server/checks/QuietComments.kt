package io.hiki.server.checks

import io.hiki.core.access.UserId
import io.hiki.core.checks.CheckFacts
import io.hiki.core.checks.CheckNames
import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.sql.RowSql
import io.hiki.server.accounts.Accounts
import io.hiki.server.workspaces.WorkspaceRegistry
import kotlin.time.Duration.Companion.days

/**
 * C6, the quiet-threads digest (docs/scheduler.md §4.2, Q14: **off by default**): weekly, each person who started open
 * threads with no activity for the threshold gets one Inbox item, "3 open threads on 2 pages have been quiet for a
 * month". Reads only the threads' and comments' times and authors, never their text.
 */
internal class QuietComments(private val accounts: Accounts, private val registry: WorkspaceRegistry) {
    suspend fun candidates(now: Long): List<CheckCandidate> {
        val orgId = accounts.organizations.current().serverOrganizationId?.value
        val rule = accounts.checks.settingsOf(orgId).quietComments
        if (!rule.on) return emptyList()
        val quietBefore = now - rule.days.days.inWholeMilliseconds
        // Starter → (threads, pages).
        val byStarter = HashMap<String, Pair<Int, MutableSet<String>>>()
        for (workspace in accounts.workspaces.allRegistered()) {
            registry.withWorkspace(workspace.id) { open ->
                open.service.runOnReader { executor ->
                    val threads = executor.queryBlocking("SELECT id, page_id, block_id, data FROM comment_threads WHERE deleted = 0") { row -> RowSql.readCommentThread(row) }
                        .filter { it.resolvedAt == null && !it.deleted }
                    if (threads.isEmpty()) return@runOnReader
                    val latest = HashMap<String, Long>()
                    executor.queryBlocking("SELECT id, thread_id, page_id, data FROM comments WHERE deleted = 0") { row -> RowSql.readComment(row) }
                        .forEach { comment -> latest[comment.threadId.value] = maxOf(latest[comment.threadId.value] ?: 0, comment.editedAt ?: comment.createdAt) }
                    for (thread in threads) {
                        val lastActivity = maxOf(thread.createdAt, latest[thread.id.value] ?: 0)
                        if (lastActivity > quietBefore) continue
                        val starter = (thread.createdBy as? CommentAuthorRef.Person)?.userId ?: continue
                        val (count, pages) = byStarter[starter] ?: (0 to HashSet())
                        pages += "${workspace.id}/${thread.pageId.value}"
                        byStarter[starter] = (count + 1) to pages
                    }
                }
            }
        }
        return byStarter.map { (starter, counts) ->
            val (threads, pages) = counts
            CheckCandidate(
                subjectId = starter, orgId = orgId, workspaceId = null, pageId = null, kind = NotificationKind.CommentDigest,
                facts = CheckFacts(
                    CheckNames.QUIET_COMMENTS, starter, thresholdDays = rule.days, creatorId = starter,
                    subjectName = "$threads open ${if (threads == 1) "thread" else "threads"} on ${pages.size} ${if (pages.size == 1) "page" else "pages"} quiet for ${rule.days} days",
                ),
                creator = UserId(starter),
            )
        }
    }
}
