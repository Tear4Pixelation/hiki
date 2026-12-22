package io.hiki.server.scheduler

import io.hiki.server.admin.daysFromCivil
import io.hiki.server.admin.CivilTime
import io.hiki.server.admin.localUtcOffsetSeconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** Runs one kind of job (docs/scheduler.md §3.2). Must be idempotent: a crash after its effect runs it again. */
fun interface JobHandler {
    suspend fun run(job: ScheduledJob, now: Long): JobOutcome
}

/** When a periodic system job runs again: always computed from **now** after a run, so missed runs coalesce (§3.2). */
sealed interface Cadence {
    fun next(after: Instant): Long

    /** "Daily 04:00", "Every 1 h" (the admin page). */
    val label: String

    /** Daily at [hour]:[minute] server time (§3.4: as the backups). */
    data class DailyAt(val hour: Int, val minute: Int = 0, val offsetSeconds: (Long) -> Int = ::localUtcOffsetSeconds) : Cadence {
        override fun next(after: Instant): Long {
            val offset = offsetSeconds(after.epochSeconds)
            val local = CivilTime.of(after, offset)
            var day = daysFromCivil(local.year, local.month, local.day)
            var candidate = (day * 86_400 + hour * 3_600 + minute * 60 - offset) * 1_000
            if (candidate <= after.toEpochMilliseconds()) {
                day += 1
                candidate = (day * 86_400 + hour * 3_600 + minute * 60 - offsetSeconds(day * 86_400)) * 1_000
            }
            return candidate
        }

        override val label: String get() = "Daily ${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}"
    }

    data class Every(val interval: Duration) : Cadence {
        override fun next(after: Instant): Long = (after + interval).toEpochMilliseconds()

        override val label: String get() = if (interval.inWholeHours >= 1) "Every ${interval.inWholeHours} h" else "Every ${interval.inWholeMinutes} min"
    }
}

/** A system job (§3.3): seeded once at startup, run by [handler], then pending again at its [cadence]'s next time. */
class SystemJob(
    val id: String,
    val kind: String,
    val label: String,
    val cadence: Cadence,
    /** The admin page's leading icon (a Material Symbols name). */
    val iconName: String = "schedule",
    /** A line for the admin page about the job's last result ("6 findings"), without content. */
    val detail: (suspend () -> String?)? = null,
    val handler: JobHandler,
)

/** A kind of user job (reminders) as the admin page lists it: counts only, no Run now. */
class UserJobKind(val kind: String, val label: String, val iconName: String, val description: String)

/** What the admin account's page shows about the runner itself. */
data class RunnerStatus(val running: Boolean, val lastPassAt: Long?, val lastPassJobs: Int, val lateMillis: Long)

/**
 * The one runner (docs/scheduler.md §3.2), the shape of `LinkService.runExpiryScheduler()`: claim at most [batchSize]
 * due jobs oldest first, run each through its kind's handler, write each outcome in its own transaction, then sleep until
 * the next due job (at most [maxSleep]) or a [wake]. After downtime the backlog drains oldest first in batches with
 * [batchPause] between them, never as one burst. Pure common code: the same on the JVM and the native server.
 */
class JobRunner(
    private val jobs: ScheduledJobs,
    private val clock: Clock,
    private val log: (String) -> Unit = {},
    private val batchSize: Int = 50,
    private val batchPause: Duration = 200.milliseconds,
    private val lease: Duration = 5.minutes,
    private val maxSleep: Duration = 1.hours,
) {
    private val handlers = HashMap<String, JobHandler>()
    private val systemJobs = LinkedHashMap<String, SystemJob>()
    private val wakeups = Channel<Unit>(Channel.CONFLATED)

    @kotlin.concurrent.Volatile
    private var lastPassAt: Long? = null

    @kotlin.concurrent.Volatile
    private var lastPassJobs: Int = 0

    @kotlin.concurrent.Volatile
    private var started = false

    init {
        jobs.onChanged = ::wake
    }

    private val userJobKinds = ArrayList<UserJobKind>()

    /** The handler of user jobs of [kind] (reminders); [listed] shows it on the admin page. */
    fun register(kind: String, handler: JobHandler, listed: UserJobKind? = null) {
        handlers[kind] = handler
        if (listed != null) userJobKinds += listed
    }

    val userKinds: List<UserJobKind> get() = userJobKinds.toList()

    /** A system job; seeded by [start] (or [seedSystemJobs] in tests). */
    fun register(job: SystemJob) {
        systemJobs[job.id] = job
    }

    val system: List<SystemJob> get() = systemJobs.values.toList()

    /** Wakes the loop (every schedule, cancel and reschedule calls it through [ScheduledJobs.onChanged]). */
    fun wake() {
        wakeups.trySend(Unit)
    }

    /** Startup (§3.2): leases a crash left behind are released, system jobs seeded. */
    suspend fun prepare() {
        val now = clock.now()
        val recovered = jobs.recoverExpiredLeases(now.toEpochMilliseconds())
        if (recovered > 0) log("scheduler: $recovered jobs left running by a crash are pending again")
        seedSystemJobs()
    }

    suspend fun seedSystemJobs() {
        val now = clock.now()
        for (job in systemJobs.values) jobs.seed(JobSpec(job.id, job.kind, job.cadence.next(now)))
    }

    fun start(scope: CoroutineScope): Job = scope.launch {
        started = true
        runCatching { prepare() }.onFailure { log("scheduler: startup failed: ${it.message}") }
        while (isActive) {
            val handled = runCatching { runDue() }.getOrElse { failure ->
                log("scheduler: pass failed: ${failure.message}")
                0
            }
            // A full batch: more may be due. Pause briefly so a backlog never becomes a burst (§3.2 "Catch-up").
            if (handled >= batchSize) {
                delay(batchPause)
                continue
            }
            val next = runCatching { jobs.nextDue() }.getOrNull()
            val wait = if (next == null) maxSleep else (next - clock.now().toEpochMilliseconds()).milliseconds.coerceIn(Duration.ZERO, maxSleep)
            if (wait > Duration.ZERO) withTimeoutOrNull(wait) { wakeups.receive() }
        }
    }

    /** One pass (tests call it with a moved clock): at most [batchSize] due jobs, oldest first. Returns how many ran. */
    suspend fun runDue(): Int {
        val now = clock.now().toEpochMilliseconds()
        val claimed = jobs.claimDue(now, batchSize, lease.inWholeMilliseconds)
        for (job in claimed) {
            val outcome = runOne(job, now)
            jobs.finish(job, outcome, clock.now().toEpochMilliseconds())
        }
        lastPassAt = now
        lastPassJobs = claimed.size
        return claimed.size
    }

    /** Every due job, in passes of [batchSize] (tests; the loop does the same with pauses). Returns the passes' sizes. */
    suspend fun drain(): List<Int> {
        val passes = ArrayList<Int>()
        while (true) {
            val handled = runDue()
            if (handled == 0) break
            passes += handled
        }
        return passes
    }

    private suspend fun runOne(job: ScheduledJob, now: Long): JobOutcome {
        val system = systemJobs[job.id]
        val handler = system?.handler ?: handlers[job.kind] ?: return JobOutcome.Retry("no handler for kind ${job.kind}")
        val outcome = try {
            handler.run(job, now)
        } catch (failure: kotlinx.coroutines.CancellationException) {
            throw failure
        } catch (failure: Throwable) {
            log("scheduler: ${job.kind} job failed: ${failure.message}")
            JobOutcome.Retry(failure.message ?: failure::class.simpleName ?: "failed")
        }
        if (system == null) return outcome
        // Periodic system jobs run once and compute their next time from now (coalescing missed runs).
        val nextRun = system.cadence.next(clock.now())
        return when (outcome) {
            is JobOutcome.Done -> JobOutcome.Reschedule(nextRun, null, outcome.subjectState, outcome.payloadJson)
            is JobOutcome.Skip -> JobOutcome.Reschedule(nextRun, outcome.reason)
            is JobOutcome.Reschedule, is JobOutcome.Retry -> outcome
        }
    }

    fun status(): RunnerStatus = RunnerStatus(started, lastPassAt, lastPassJobs, 0)
}
