package io.hiki.server.scheduler

import io.hiki.core.sql.SqlRow
import io.hiki.server.accounts.AccountsDatabase
import io.hiki.server.accounts.AccountsSql
import io.hiki.server.accounts.longOrNull
import kotlin.time.Clock

/** The runner's state of a job (docs/scheduler.md §3.1). Stored as the lowercase name. */
enum class JobState {
    Pending, Running, Done, Cancelled, Skipped, Failed;

    val wire: String get() = name.lowercase()

    companion object {
        fun fromWire(value: String): JobState = entries.firstOrNull { it.wire == value } ?: Failed
    }
}

/** One row of `scheduled_jobs`. Times are epoch ms UTC. */
data class ScheduledJob(
    /** The idempotency key: `reminder:<ws>:<charId>`, `check:<name>`, … */
    val id: String,
    val kind: String,
    val ownerId: String?,
    val workspaceId: String?,
    val pageId: String?,
    val blockId: String?,
    val runAt: Long,
    val state: JobState,
    /** The subject's own lifecycle where the runner's state isn't enough (a reminder's `upcoming` | `snoozed` | `fired` | `done`). */
    val subjectState: String?,
    val payloadJson: String,
    val attempts: Int,
    val leaseUntil: Long?,
    val lastRunAt: Long?,
    val lastError: String?,
    val createdAt: Long,
    val updatedAt: Long,
)

/** What a new or re-armed job is: [ScheduledJobs.schedule] upserts it by [id]. */
data class JobSpec(
    val id: String,
    val kind: String,
    val runAt: Long,
    val ownerId: String? = null,
    val workspaceId: String? = null,
    val pageId: String? = null,
    val blockId: String? = null,
    val payloadJson: String = "{}",
    val subjectState: String? = null,
)

/** Counts for the admin account's Scheduled jobs page (no titles, no owners: scheduler.md §4.3). */
data class JobCounts(
    val pendingUserJobs: Long,
    val pendingOwners: Long,
    val dueWithinHour: Long,
    val nextDueAt: Long?,
    val failed: Long,
)

/**
 * `scheduled_jobs` in `accounts.db` (docs/scheduler.md §3.1): the one durable table of user jobs (reminders) and system
 * jobs (checks). Every write is keyed by the job id, so a repeated schedule, cancel or outcome is harmless.
 */
class ScheduledJobs(private val database: AccountsDatabase, private val clock: Clock) {
    /** Called after every change that may move the next due time: the runner wakes ([JobRunner.wake]). */
    @kotlin.concurrent.Volatile
    var onChanged: (() -> Unit)? = null

    /**
     * Inserts [spec], or re-arms the job of its id: pending again at [JobSpec.runAt] with zero attempts. A running job
     * keeps its lease (the runner writes its outcome, then sees the new time on its next pass).
     */
    suspend fun schedule(spec: JobSpec) {
        val now = clock.now().toEpochMilliseconds()
        database.transaction { upsert(spec, now) }
        onChanged?.invoke()
    }

    /** [schedule] inside a caller's transaction (the caller calls [changed] after it). */
    fun AccountsSql.upsert(spec: JobSpec, now: Long) {
        execute(
            """INSERT INTO scheduled_jobs(id, kind, owner_id, workspace_id, page_id, block_id, run_at, state, subject_state,
              payload_json, attempts, lease_until, last_run_at, last_error, created_at, updated_at)
              VALUES (?, ?, ?, ?, ?, ?, ?, 'pending', ?, ?, 0, NULL, NULL, NULL, ?, ?)
              ON CONFLICT(id) DO UPDATE SET kind = excluded.kind, owner_id = excluded.owner_id,
                workspace_id = excluded.workspace_id, page_id = excluded.page_id, block_id = excluded.block_id,
                run_at = excluded.run_at, subject_state = excluded.subject_state, payload_json = excluded.payload_json,
                state = CASE WHEN scheduled_jobs.state = 'running' THEN 'running' ELSE 'pending' END,
                attempts = CASE WHEN scheduled_jobs.state = 'running' THEN scheduled_jobs.attempts ELSE 0 END,
                last_error = NULL, updated_at = excluded.updated_at""",
            spec.id, spec.kind, spec.ownerId, spec.workspaceId, spec.pageId, spec.blockId, spec.runAt, spec.subjectState,
            spec.payloadJson, now, now,
        )
    }

    /** Seeds a system job once (`INSERT OR IGNORE`, §3.3): an existing row keeps its time and state. */
    suspend fun seed(spec: JobSpec) {
        val now = clock.now().toEpochMilliseconds()
        val inserted = database.transaction {
            update(
                """INSERT OR IGNORE INTO scheduled_jobs(id, kind, owner_id, workspace_id, page_id, block_id, run_at, state,
                  subject_state, payload_json, attempts, created_at, updated_at) VALUES (?, ?, NULL, NULL, NULL, NULL, ?, 'pending', NULL, ?, 0, ?, ?)""",
                spec.id, spec.kind, spec.runAt, spec.payloadJson, now, now,
            )
        }
        if (inserted > 0) onChanged?.invoke()
    }

    /** Ends the job of [id] (any state but done) as cancelled; true when there was one to cancel. */
    suspend fun cancel(id: String): Boolean {
        val now = clock.now().toEpochMilliseconds()
        val changed = database.transaction {
            update(
                "UPDATE scheduled_jobs SET state = 'cancelled', lease_until = NULL, updated_at = ? WHERE id = ? AND state IN ('pending', 'running', 'skipped', 'failed')",
                now, id,
            )
        }
        if (changed > 0) onChanged?.invoke()
        return changed > 0
    }

    /** Deletes the row of [id] (a cancelled reminder whose chip is gone has nothing left to show). */
    suspend fun delete(id: String) {
        database.transaction { execute("DELETE FROM scheduled_jobs WHERE id = ?", id) }
        onChanged?.invoke()
    }

    suspend fun get(id: String): ScheduledJob? = database.transaction { queryOne("SELECT $COLUMNS FROM scheduled_jobs WHERE id = ?", id, readRow = ::readJob) }

    /** Rows of [kind] (all states), oldest due first. */
    suspend fun ofKind(kind: String): List<ScheduledJob> =
        database.transaction { query("SELECT $COLUMNS FROM scheduled_jobs WHERE kind = ? ORDER BY run_at, id", kind, readRow = ::readJob) }

    /** [ownerId]'s jobs of [kind], oldest due first. */
    suspend fun ofOwner(ownerId: String, kind: String): List<ScheduledJob> = database.transaction {
        query("SELECT $COLUMNS FROM scheduled_jobs WHERE owner_id = ? AND kind = ? ORDER BY run_at, id", ownerId, kind, readRow = ::readJob)
    }

    /** The jobs about pages of [workspaceId] ([pageIds] null: every page). */
    suspend fun ofPages(workspaceId: String, pageIds: Collection<String>?): List<ScheduledJob> = database.transaction {
        if (pageIds == null) {
            query("SELECT $COLUMNS FROM scheduled_jobs WHERE workspace_id = ?", workspaceId, readRow = ::readJob)
        } else {
            pageIds.chunked(500).flatMap { chunk ->
                val marks = chunk.joinToString(",") { "?" }
                query("SELECT $COLUMNS FROM scheduled_jobs WHERE workspace_id = ? AND page_id IN ($marks)", workspaceId, *chunk.toTypedArray(), readRow = ::readJob)
            }
        }
    }

    /**
     * Claims at most [limit] due pending jobs, oldest first, for [leaseMillis]: they become `running` with one more
     * attempt. The runner is the only claimer; the lease only matters after a crash ([recoverExpiredLeases]).
     */
    suspend fun claimDue(now: Long, limit: Int, leaseMillis: Long): List<ScheduledJob> = database.transaction {
        val due = query(
            "SELECT $COLUMNS FROM scheduled_jobs WHERE state = 'pending' AND run_at <= ? ORDER BY run_at, id LIMIT ?",
            now, limit, readRow = ::readJob,
        )
        for (job in due) {
            execute(
                "UPDATE scheduled_jobs SET state = 'running', lease_until = ?, attempts = attempts + 1, updated_at = ? WHERE id = ?",
                now + leaseMillis, now, job.id,
            )
        }
        due.map { it.copy(state = JobState.Running, attempts = it.attempts + 1, leaseUntil = now + leaseMillis) }
    }

    /** Startup (§3.2): jobs a crash left `running` past their lease are pending again. Returns how many. */
    suspend fun recoverExpiredLeases(now: Long): Long = database.transaction {
        update("UPDATE scheduled_jobs SET state = 'pending', lease_until = NULL, updated_at = ? WHERE state = 'running' AND (lease_until IS NULL OR lease_until < ?)", now, now)
    }

    /**
     * Writes the outcome of a claimed job in its own transaction. Only a row still `running` changes: a job cancelled
     * or re-armed while it ran keeps what happened to it meanwhile.
     */
    suspend fun finish(job: ScheduledJob, outcome: JobOutcome, now: Long) {
        database.transaction {
            when (outcome) {
                is JobOutcome.Done -> execute(
                    // Re-armed while it ran (a new time from the text): pending at that time instead.
                    """UPDATE scheduled_jobs SET state = CASE WHEN run_at <> ? THEN 'pending' ELSE 'done' END, lease_until = NULL,
                      last_run_at = ?, last_error = NULL, attempts = CASE WHEN run_at <> ? THEN 0 ELSE attempts END,
                      subject_state = CASE WHEN run_at <> ? THEN subject_state ELSE COALESCE(?, subject_state) END,
                      payload_json = CASE WHEN run_at <> ? THEN payload_json ELSE COALESCE(?, payload_json) END, updated_at = ?
                      WHERE id = ? AND state = 'running'""",
                    job.runAt, now, job.runAt, job.runAt, outcome.subjectState, job.runAt, outcome.payloadJson, now, job.id,
                )
                is JobOutcome.Reschedule -> execute(
                    """UPDATE scheduled_jobs SET state = 'pending', run_at = ?, lease_until = NULL, last_run_at = ?,
                      attempts = 0, last_error = ?, subject_state = COALESCE(?, subject_state),
                      payload_json = COALESCE(?, payload_json), updated_at = ? WHERE id = ? AND state = 'running'""",
                    outcome.at, now, outcome.note, outcome.subjectState, outcome.payloadJson, now, job.id,
                )
                is JobOutcome.Skip -> execute(
                    """UPDATE scheduled_jobs SET state = 'skipped', lease_until = NULL, last_run_at = ?, last_error = ?, updated_at = ?
                      WHERE id = ? AND state = 'running'""",
                    now, outcome.reason, now, job.id,
                )
                is JobOutcome.Retry -> {
                    val failed = job.attempts >= MAX_ATTEMPTS
                    execute(
                        """UPDATE scheduled_jobs SET state = ?, run_at = ?, lease_until = NULL, last_run_at = ?, last_error = ?, updated_at = ?
                          WHERE id = ? AND state = 'running'""",
                        if (failed) JobState.Failed.wire else JobState.Pending.wire, if (failed) job.runAt else now + backoffMillis(job.attempts),
                        now, outcome.error.take(500), now, job.id,
                    )
                }
            }
        }
    }

    /** When a job of [kind] last ran (the admin page's "last delivered"). */
    suspend fun lastRunOf(kind: String): Long? = database.transaction { queryOne("SELECT MAX(last_run_at) FROM scheduled_jobs WHERE kind = ?", kind) { it.longOrNull(0) } }

    /** The earliest due time of a pending job, or null. */
    suspend fun nextDue(): Long? = database.transaction { queryOne("SELECT MIN(run_at) FROM scheduled_jobs WHERE state = 'pending'") { it.longOrNull(0) } }

    /** The pending jobs due at or before [now] (the runner's lag). */
    suspend fun overdueCount(now: Long): Long = database.transaction { count("SELECT COUNT(*) FROM scheduled_jobs WHERE state = 'pending' AND run_at <= ?", now) }

    /** Counts for the admin account; user jobs are those with an owner. */
    suspend fun counts(now: Long): JobCounts = database.transaction {
        JobCounts(
            pendingUserJobs = count("SELECT COUNT(*) FROM scheduled_jobs WHERE owner_id IS NOT NULL AND state IN ('pending', 'running')"),
            pendingOwners = count("SELECT COUNT(DISTINCT owner_id) FROM scheduled_jobs WHERE owner_id IS NOT NULL AND state IN ('pending', 'running')"),
            dueWithinHour = count("SELECT COUNT(*) FROM scheduled_jobs WHERE state = 'pending' AND run_at <= ?", now + 3_600_000),
            nextDueAt = queryOne("SELECT MIN(run_at) FROM scheduled_jobs WHERE state = 'pending'") { it.longOrNull(0) },
            failed = count("SELECT COUNT(*) FROM scheduled_jobs WHERE state = 'failed'"),
        )
    }

    /** Makes a system job due now ("Run now" on the admin page); false when there is no such job. */
    suspend fun runNow(id: String): Boolean {
        val now = clock.now().toEpochMilliseconds()
        val changed = database.transaction {
            update("UPDATE scheduled_jobs SET state = 'pending', run_at = ?, attempts = 0, updated_at = ? WHERE id = ? AND state <> 'running'", now, now, id)
        }
        if (changed > 0) onChanged?.invoke()
        return changed > 0
    }

    /** Tells the runner after writes made with [upsert] in a caller's transaction. */
    fun changed() {
        onChanged?.invoke()
    }

    companion object {
        /** §3.2: after this many attempts a job is `failed`. */
        const val MAX_ATTEMPTS = 8

        internal const val COLUMNS = "id, kind, owner_id, workspace_id, page_id, block_id, run_at, state, subject_state, " +
            "payload_json, attempts, lease_until, last_run_at, last_error, created_at, updated_at"

        /** §3.2: 1 min · 2 · 4 … capped at 1 h, after [attempts] attempts. */
        fun backoffMillis(attempts: Int): Long {
            val minutes = 1L shl (attempts - 1).coerceIn(0, 6)
            return minutes.coerceAtMost(60) * 60_000
        }

        internal fun readJob(row: SqlRow): ScheduledJob = ScheduledJob(
            id = row.text(0), kind = row.text(1), ownerId = row.textOrNull(2), workspaceId = row.textOrNull(3),
            pageId = row.textOrNull(4), blockId = row.textOrNull(5), runAt = row.long(6), state = JobState.fromWire(row.text(7)),
            subjectState = row.textOrNull(8), payloadJson = row.text(9), attempts = row.long(10).toInt(), leaseUntil = row.longOrNull(11),
            lastRunAt = row.longOrNull(12), lastError = row.textOrNull(13), createdAt = row.long(14), updatedAt = row.long(15),
        )
    }
}

/** What a handler made of one run (§3.2). */
sealed interface JobOutcome {
    /** Finished; a subject state and payload to keep (null: unchanged). */
    data class Done(val subjectState: String? = null, val payloadJson: String? = null) : JobOutcome

    /** Pending again at [at] (a periodic job's next run, a snooze, a paused reminder); [note] shows as its last error. */
    data class Reschedule(val at: Long, val note: String? = null, val subjectState: String? = null, val payloadJson: String? = null) : JobOutcome

    /** Ended without doing anything (no access at fire time, …). */
    data class Skip(val reason: String) : JobOutcome

    /** Failed this time: backoff, or `failed` after [ScheduledJobs.MAX_ATTEMPTS]. */
    data class Retry(val error: String) : JobOutcome
}
