package io.hiki.server.checks

import io.hiki.core.access.UserId
import io.hiki.server.accounts.AccountsDatabase
import io.hiki.server.admin.civilFromDays
import io.hiki.server.admin.daysFromCivil
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

/**
 * Link usage counts (docs/scheduler.md §4.1, Q17): **opens per link and ISO week, nothing else** — no IP, no user
 * agent, no viewer identity, no pages viewed. One open is a new anonymous link session, or a signed-in person's first
 * resolve of the link that day (deduplicated in memory only, by a hash that is never stored). Kept 13 weeks.
 */
class LinkUsage(private val database: AccountsDatabase, private val clock: Clock) {
    /** Today's (day, link, person) keys already counted; cleared when the day changes. In memory only. */
    private val countedToday = HashSet<Int>()
    private var countedDay = -1L
    private val countedLock = kotlinx.coroutines.sync.Mutex()

    /** Counts one open of [linkId]; [viewer] (a signed-in person) counts once a day. */
    suspend fun recordOpen(linkId: String, viewer: UserId?) {
        val now = clock.now()
        val day = now.epochSeconds.floorDiv(86_400L)
        if (viewer != null) {
            val key = "$day|$linkId|${viewer.value}".hashCode()
            countedLock.withLock {
                if (countedDay != day) {
                    countedToday.clear()
                    countedDay = day
                }
                if (!countedToday.add(key)) return
            }
        }
        val week = isoWeek(day)
        database.transaction {
            execute(
                "INSERT INTO link_usage(link_id, week, opens) VALUES (?, ?, 1) ON CONFLICT(link_id, week) DO UPDATE SET opens = opens + 1",
                linkId, week,
            )
        }
    }

    /** Opens of [linkIds] in the last [weeks] ISO weeks (this one included), by link. */
    suspend fun opens(linkIds: Collection<String>, weeks: Int): Map<String, Int> {
        if (linkIds.isEmpty()) return emptyMap()
        val today = clock.now().epochSeconds.floorDiv(86_400L)
        val recent = (0 until weeks).map { isoWeek(today - it * 7L) }.toSet()
        val result = HashMap<String, Int>()
        database.transaction {
            for (chunk in linkIds.chunked(400)) {
                val marks = chunk.joinToString(",") { "?" }
                query("SELECT link_id, week, opens FROM link_usage WHERE link_id IN ($marks)", *chunk.toTypedArray()) { row ->
                    if (row.text(1) in recent) result[row.text(0)] = (result[row.text(0)] ?: 0) + row.long(2).toInt()
                }
            }
        }
        return result
    }

    /** Drops counts older than [RETENTION_WEEKS] weeks and those of links that no longer exist (maintenance). */
    suspend fun prune() {
        val today = clock.now().epochSeconds.floorDiv(86_400L)
        val oldest = isoWeek(today - (RETENTION_WEEKS - 1) * 7L)
        database.transaction {
            // ISO week strings compare in order ("2026-W09" < "2026-W49" < "2027-W01").
            execute("DELETE FROM link_usage WHERE week < ?", oldest)
            execute("DELETE FROM link_usage WHERE link_id NOT IN (SELECT id FROM links)")
        }
    }

    companion object {
        const val RETENTION_WEEKS: Int = 13

        /** The ISO 8601 week of epoch day [day]: `2026-W49`. */
        fun isoWeek(day: Long): String {
            val weekday = (day + 3).mod(7L) + 1 // 1 = Monday … 7 = Sunday
            val thursday = day + (4 - weekday)
            val (year, _, _) = civilFromDays(thursday)
            val week = ((thursday - daysFromCivil(year, 1, 1)) / 7 + 1).toInt()
            return "$year-W${week.toString().padStart(2, '0')}"
        }
    }
}
