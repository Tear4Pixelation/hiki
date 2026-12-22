package io.hiki.server.sync

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Leak suite 3, `FilteredSyncSimulation` (docs/accounts.md A35; the gate of M8.3): the convergence simulation with
 * several principals. Random multi-principal histories with grants, revokes, restrictions, type grants, role changes,
 * moves across permission boundaries, bulk changes, renames (with the server's follow-ups), offline phases, lost and
 * cut-off messages, client and server restarts and compaction. After **every** sync of a device without pending work,
 * and for every device at quiescence, its replica equals exactly the projection of the server state its principal may
 * see (decided by core's resolution over the whole state); nothing committed is lost (it is in the log or kept as
 * refused on its device); the log replays; the row audit never trips.
 *
 * Seeds: `-Phiki.filtered.seeds=N` (default 200) from `-Phiki.filtered.firstSeed=S` (default 1); the
 * `:server:filteredSyncSimulation` task runs 5,000. A failure names its seed.
 */
class FilteredSyncSimulationTest {
    @Test
    fun everyReplicaHoldsExactlyWhatItsPrincipalMaySee() {
        val seedCount = System.getProperty("hiki.filtered.seeds")?.toInt() ?: 200
        val firstSeed = System.getProperty("hiki.filtered.firstSeed")?.toInt() ?: 1
        val statistics = SimulationStatistics()
        for (seed in firstSeed until firstSeed + seedCount) {
            try {
                runBlocking { kotlinx.coroutines.withTimeout(120_000) { Simulation(seed, statistics, filtered = true).run() } }
            } catch (failure: Throwable) {
                throw AssertionError("Filtered sync simulation failed for seed $seed (rerun with -Phiki.filtered.firstSeed=$seed " +
                    "-Phiki.filtered.seeds=1): ${failure.message}", failure)
            }
        }
        println("Filtered sync simulation: $seedCount seeds from $firstSeed; $statistics")
        assertTrue(statistics.accessCommands > seedCount, "access changed (${statistics.accessCommands})")
        assertTrue(statistics.projectionChecks > seedCount, "replicas were checked after syncs (${statistics.projectionChecks})")
    }
}
