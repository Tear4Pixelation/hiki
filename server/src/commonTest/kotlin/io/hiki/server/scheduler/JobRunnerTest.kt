package io.hiki.server.scheduler

import io.hiki.server.accounts.AccountsHarness
import io.hiki.server.accounts.accountsTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** The scheduler core (docs/scheduler.md §3, §3.5) over a real `accounts.db` with a fake clock. */
class JobRunnerTest {
    private class Recorder : JobHandler {
        val ran = ArrayList<String>()
        var outcome: suspend (ScheduledJob) -> JobOutcome = { JobOutcome.Done() }

        override suspend fun run(job: ScheduledJob, now: Long): JobOutcome {
            ran += job.id
            return outcome(job)
        }
    }

    private fun AccountsHarness.runner(recorder: Recorder): JobRunner =
        JobRunner(accounts.jobs, clock).also { it.register("test", recorder) }

    private fun AccountsHarness.at(offset: kotlin.time.Duration): Long = (clock.now() + offset).toEpochMilliseconds()

    @Test
    fun aJobRunsOnceAtItsTime() = accountsTest {
        val recorder = Recorder()
        val runner = runner(recorder)
        accounts.jobs.schedule(JobSpec("test:1", "test", at(10.minutes)))
        clock.advance(10.minutes - 1.seconds)
        assertEquals(0, runner.runDue())
        clock.advance(1.seconds)
        assertEquals(1, runner.runDue())
        assertEquals(0, runner.runDue())
        assertEquals(listOf("test:1"), recorder.ran)
        val job = accounts.jobs.get("test:1")!!
        assertEquals(JobState.Done, job.state)
        assertEquals(clock.now().toEpochMilliseconds(), job.lastRunAt)
    }

    @Test
    fun schedulingTheSameIdTwiceKeepsOneRowAtTheNewTime() = accountsTest {
        val recorder = Recorder()
        val runner = runner(recorder)
        accounts.jobs.schedule(JobSpec("test:1", "test", at(10.minutes)))
        accounts.jobs.schedule(JobSpec("test:1", "test", at(20.minutes)))
        clock.advance(15.minutes)
        assertEquals(0, runner.runDue())
        clock.advance(5.minutes)
        assertEquals(1, runner.runDue())
        assertEquals(1, accounts.jobs.ofKind("test").size)
    }

    @Test
    fun aCancelledJobNeverRuns() = accountsTest {
        val recorder = Recorder()
        val runner = runner(recorder)
        accounts.jobs.schedule(JobSpec("test:1", "test", at(1.minutes)))
        assertTrue(accounts.jobs.cancel("test:1"))
        clock.advance(1.hours)
        assertEquals(0, runner.runDue())
        assertEquals(JobState.Cancelled, accounts.jobs.get("test:1")!!.state)
    }

    @Test
    fun aCrashedRunIsPickedUpAfterItsLease() = accountsTest {
        val recorder = Recorder()
        accounts.jobs.schedule(JobSpec("test:1", "test", at(1.minutes)))
        clock.advance(1.minutes)
        // The runner claimed the job and died before writing its outcome.
        assertEquals(1, accounts.jobs.claimDue(clock.now().toEpochMilliseconds(), 50, 5.minutes.inWholeMilliseconds).size)
        val restarted = runner(recorder)
        restarted.prepare()
        assertEquals(0, restarted.runDue(), "the lease still holds")
        clock.advance(6.minutes)
        restarted.prepare()
        assertEquals(1, restarted.runDue())
        assertEquals(listOf("test:1"), recorder.ran)
        assertEquals(JobState.Done, accounts.jobs.get("test:1")!!.state)
    }

    @Test
    fun afterDowntimeTheBacklogDrainsOldestFirstInBatches() = accountsTest {
        val recorder = Recorder()
        val runner = runner(recorder)
        val start = clock.now()
        // 120 jobs due over three days, scheduled in a shuffled order.
        val times = (0 until 120).map { index -> index to start + (index * 36).minutes }.shuffled(kotlin.random.Random(7))
        for ((index, time) in times) accounts.jobs.schedule(JobSpec("test:${index.toString().padStart(3, '0')}", "test", time.toEpochMilliseconds()))
        clock.advance(4.days)
        assertEquals(listOf(50, 50, 20), runner.drain())
        assertEquals((0 until 120).map { "test:${it.toString().padStart(3, '0')}" }, recorder.ran)
    }

    @Test
    fun aFailingJobBacksOffAndFailsAfterEightAttempts() = accountsTest {
        val recorder = Recorder().apply { outcome = { JobOutcome.Retry("boom") } }
        val runner = runner(recorder)
        accounts.jobs.schedule(JobSpec("test:1", "test", at(0.minutes)))
        assertEquals(1, runner.runDue())
        val afterFirst = accounts.jobs.get("test:1")!!
        assertEquals(JobState.Pending, afterFirst.state)
        assertEquals(at(1.minutes), afterFirst.runAt, "1 min after the first attempt")
        repeat(7) {
            clock.advance(1.hours)
            assertEquals(1, runner.runDue())
        }
        val failed = accounts.jobs.get("test:1")!!
        assertEquals(JobState.Failed, failed.state)
        assertEquals("boom", failed.lastError)
        assertEquals(8, recorder.ran.size)
        clock.advance(1.days)
        assertEquals(0, runner.runDue())
        assertEquals(1L, accounts.jobs.counts(clock.now().toEpochMilliseconds()).failed)
    }

    @Test
    fun backoffDoublesUpToOneHour() {
        assertEquals(listOf(1L, 2, 4, 8, 16, 32, 60, 60), (1..8).map { ScheduledJobs.backoffMillis(it) / 60_000 })
    }

    @Test
    fun aPeriodicSystemJobRunsOnceAfterAGapAndCountsFromNow() = accountsTest {
        val recorder = Recorder()
        val runner = runner(recorder)
        val utc = { _: Long -> 0 }
        runner.register(SystemJob("check:test", "check", "Test check", Cadence.DailyAt(4, 0, utc), handler = recorder))
        runner.seedSystemJobs()
        // 2026-11-16T10:00Z: the next 04:00 UTC is tomorrow's.
        assertEquals(Instant.parse("2026-11-17T04:00:00Z").toEpochMilliseconds(), accounts.jobs.get("check:test")!!.runAt)
        // Seeding again (a restart) keeps the row's time.
        clock.advance(1.hours)
        runner.seedSystemJobs()
        assertEquals(Instant.parse("2026-11-17T04:00:00Z").toEpochMilliseconds(), accounts.jobs.get("check:test")!!.runAt)
        // Three days down: one run, then the next 04:00 after now.
        clock.current = Instant.parse("2026-11-20T12:30:00Z")
        assertEquals(listOf(1), runner.drain())
        val job = accounts.jobs.get("check:test")!!
        assertEquals(JobState.Pending, job.state)
        assertEquals(Instant.parse("2026-11-21T04:00:00Z").toEpochMilliseconds(), job.runAt)
        assertNull(job.lastError)
    }

    @Test
    fun runNowMakesASystemJobDue() = accountsTest {
        val recorder = Recorder()
        val runner = runner(recorder)
        runner.register(SystemJob("check:test", "check", "Test check", Cadence.Every(1.days), handler = recorder))
        runner.seedSystemJobs()
        assertEquals(0, runner.runDue())
        assertTrue(accounts.jobs.runNow("check:test"))
        assertEquals(1, runner.runDue())
        assertEquals(at(1.days), accounts.jobs.get("check:test")!!.runAt)
    }

    @Test
    fun aJobReArmedWhileRunningRunsAgainAtItsNewTime() = accountsTest {
        val recorder = Recorder()
        val runner = runner(recorder)
        accounts.jobs.schedule(JobSpec("test:1", "test", at(0.minutes)))
        recorder.outcome = {
            // The text moved the reminder while it fired.
            accounts.jobs.schedule(JobSpec("test:1", "test", at(1.hours)))
            JobOutcome.Done()
        }
        assertEquals(1, runner.runDue())
        val job = accounts.jobs.get("test:1")!!
        assertEquals(JobState.Pending, job.state)
        assertEquals(at(1.hours), job.runAt)
    }

    @Test
    fun dailyCadenceUsesTheServerOffset() {
        val berlin = Cadence.DailyAt(4, 0) { 3_600 }
        assertEquals(Instant.parse("2026-11-17T03:00:00Z").toEpochMilliseconds(), berlin.next(Instant.parse("2026-11-16T03:00:00Z")))
        assertEquals(Instant.parse("2026-11-16T03:00:00Z").toEpochMilliseconds(), berlin.next(Instant.parse("2026-11-16T02:59:00Z")))
        assertEquals("Daily 04:00", berlin.label)
    }
}
