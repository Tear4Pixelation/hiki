package io.hiki.server.admin

import io.hiki.server.accounts.Html
import io.hiki.server.accounts.html
import io.hiki.server.admin.AdminKit.actionButton
import io.hiki.server.admin.AdminKit.empty
import io.hiki.server.admin.AdminKit.hint
import io.hiki.server.admin.AdminKit.iconLead
import io.hiki.server.admin.AdminKit.list
import io.hiki.server.admin.AdminKit.pageHead
import io.hiki.server.admin.AdminKit.plain
import io.hiki.server.admin.AdminKit.row
import io.hiki.server.admin.AdminKit.section
import io.hiki.server.admin.AdminKit.tag
import io.hiki.server.admin.AdminKit.tile
import io.hiki.server.scheduler.JobCounts
import io.hiki.server.scheduler.JobState
import io.hiki.server.scheduler.RunnerStatus
import io.hiki.server.scheduler.ScheduledJob
import kotlin.time.Instant

/**
 * The admin account's **Server › Scheduled jobs** (docs/scheduler.md §4.3, mockup "Admin account: Scheduled jobs"): the
 * runner's counts as tiles, the system jobs with their last and next run, state, last error and Run now. The admin
 * account never reads content: user jobs appear only as counts, never with titles or owners.
 */
internal object AdminJobs {
    /** One system job's row: its registration ([label], [iconName]) and its row in `scheduled_jobs` (null: not seeded yet). */
    class SystemJobRow(val id: String, val label: String, val iconName: String, val cadence: String, val job: ScheduledJob?, val detail: String? = null, val runnable: Boolean = true)

    const val RUN_NOW_PATH = "/admin/jobs/run"

    /** The runner is "behind" when a due job waited longer than this (S3 in §4.2: more than 1 h behind). */
    const val BEHIND_MILLIS = 3_600_000L

    /** A server check's row (§4.2 S1–S3): what, its icon, whether it's fine, the line under it. */
    class HealthRow(val label: String, val iconName: String, val ok: Boolean, val detail: String)

    fun page(context: AdminPages.Context, counts: JobCounts, status: RunnerStatus, oldestOverdueAt: Long?, systemJobs: List<SystemJobRow>, health: List<HealthRow> = emptyList()): Html = html {
        pageHead("Scheduled jobs", plain("Work the server runs at a set time. Survives restarts; after downtime it catches up once, oldest first."))
        val now = context.now
        element("div", "class" to "tiles spaced") {
            tile("Pending reminders", formatCount(counts.pendingUserJobs), "alarm", support = plain("across ${formatCount(counts.pendingOwners)} ${if (counts.pendingOwners == 1L) "person" else "people"}"))
            tile(
                "Due in the next hour", formatCount(counts.dueWithinHour), "schedule",
                support = plain(counts.nextDueAt?.let { "next ${AdminTimes.moment(Instant.fromEpochMilliseconds(it), now)}" } ?: "nothing scheduled"),
            )
            tile("Failed", formatCount(counts.failed), "error", support = plain(if (counts.failed == 0L) "none" else "see the jobs below"))
            val lateBy = oldestOverdueAt?.let { now.toEpochMilliseconds() - it } ?: 0L
            val runnerValue = when {
                !status.running -> "Stopped"
                lateBy > BEHIND_MILLIS -> "Behind"
                else -> "On time"
            }
            tile("Runner", runnerValue, "sync", support = plain(status.lastPassAt?.let { "woke ${AdminTimes.ago(Instant.fromEpochMilliseconds(it), now)}" } ?: "not run yet"))
        }
        section("System jobs") {
            if (systemJobs.isEmpty()) {
                empty("No system jobs on this server yet.")
            } else {
                list {
                    for (system in systemJobs) {
                        val job = system.job
                        val parts = ArrayList<String>()
                        parts += system.cadence
                        if (system.detail != null) parts += system.detail
                        if (job?.lastRunAt != null) parts += "last run ${AdminTimes.moment(Instant.fromEpochMilliseconds(job.lastRunAt), now)}"
                        if (job != null && job.state == JobState.Pending) parts += "next ${AdminTimes.moment(Instant.fromEpochMilliseconds(job.runAt), now)}"
                        if (job?.lastError != null) parts += job.lastError
                        val stateTag = when (job?.state) {
                            JobState.Failed -> tag("Failed", "e")
                            JobState.Running -> tag("Running", "p")
                            null -> null
                            else -> if (job.lastError != null) tag("Retrying", "w") else null
                        }
                        row(
                            headline = html {
                                text(system.label)
                                if (stateTag != null) append(stateTag)
                            },
                            support = plain(parts.joinToString(" · ")),
                            lead = iconLead(system.iconName),
                            trail = if (system.runnable) actionButton(RUN_NOW_PATH, context.csrf, "Run now", "text", fields = mapOf("job" to system.id), disabled = job?.state == JobState.Running) else null,
                        )
                    }
                }
            }
            hint("Reminders are delivered as they fall due; this page shows only counts, never titles or people.")
        }
        if (health.isNotEmpty()) {
            section("Server health") {
                list {
                    for (check in health) {
                        row(
                            headline = html {
                                text(check.label)
                                append(if (check.ok) tag("OK", "ok") else tag("Needs a look", "w"))
                            },
                            support = plain(check.detail),
                            lead = iconLead(check.iconName),
                        )
                    }
                }
                hint("Warnings also show on the Overview. Backups: none for 2 days, or the last one failed. Storage: the disk fuller than 90 %. Scheduler: a failed job, or more than an hour behind.")
            }
        }
    }
}
