package io.hiki.core.sync

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.EntityKind
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import io.hiki.core.operations.RowKey
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The pure feed diff (accounts.md A18, §11.4): unit cases and a property test against a naive model. */
class RowFeedTest {
    private fun page(number: Long) = FeedScope(FeedScopeKind.Page, uuid(number))
    private fun type(number: Long) = FeedScope(FeedScopeKind.Type, uuid(number))
    private fun key(number: Long) = RowKey(EntityKind.Block, uuid(1000 + number))

    @Test
    fun aNewReplicaGetsEveryRowOfEveryScope() {
        val rows = listOf(FeedRowVersion(key(1), page(1), 3), FeedRowVersion(key(2), type(2), 1))
        val diff = computeFeed(emptySet(), setOf(page(1), type(2)), since = 0, rows, emptyList())
        assertEquals(setOf(page(1), type(2)), diff.addedScopes)
        assertEquals(listOf(key(1), key(2)), diff.rows)
        assertTrue(diff.removedScopes.isEmpty() && diff.removedRows.isEmpty())
    }

    @Test
    fun keptScopesSendOnlyRowsWrittenAfterTheCursor() {
        val rows = listOf(FeedRowVersion(key(1), page(1), 3), FeedRowVersion(key(2), page(1), 9))
        val diff = computeFeed(setOf(page(1)), setOf(page(1)), since = 5, rows, emptyList())
        assertEquals(listOf(key(2)), diff.rows)
        assertTrue(diff.addedScopes.isEmpty())
    }

    @Test
    fun anAddedScopeIsBackfilledEvenWithOldRows() {
        val rows = listOf(FeedRowVersion(key(1), page(1), 3), FeedRowVersion(key(2), page(2), 1))
        val diff = computeFeed(setOf(page(1)), setOf(page(1), page(2)), since = 5, rows, emptyList())
        assertEquals(setOf(page(2)), diff.addedScopes)
        assertEquals(listOf(key(2)), diff.rows)
    }

    @Test
    fun aScopeNoLongerHeldIsRemovedAndItsRowsAreNotSent() {
        val rows = listOf(FeedRowVersion(key(1), page(1), 9))
        val diff = computeFeed(setOf(page(1), page(2)), setOf(page(2)), since = 5, rows, emptyList())
        assertEquals(setOf(page(1)), diff.removedScopes)
        assertTrue(diff.rows.isEmpty())
    }

    @Test
    fun aRowThatLeftForAScopeTheReplicaWontHoldIsRemoved() {
        val departures = listOf(
            // Moved from kept page 1 to page 3, which the replica doesn't hold: removed.
            FeedDeparture(key(1), page(1), at = 7, currentScope = page(3)),
            // Moved from page 1 to page 2, which it holds: sent there, nothing removed.
            FeedDeparture(key(2), page(1), at = 8, currentScope = page(2)),
            // Before the cursor: the replica already knows.
            FeedDeparture(key(3), page(1), at = 4, currentScope = page(3)),
        )
        val plan = planFeed(setOf(page(1), page(2)), setOf(page(1), page(2)), since = 5, departures)
        assertEquals(listOf(key(1)), plan.removedRows)
        assertTrue(!plan.changesScopes)
    }

    @Test
    fun scopesFollowAccountsA15() = runTest {
        val pageId = PageId(uuid(1))
        val descriptionPageId = PageId(uuid(2))
        val typeId = TypeId(uuid(3))
        val described = mapOf(descriptionPageId to typeId)
        suspend fun scopeOf(row: io.hiki.core.model.Row) = feedScopeOf(row) { described[it] }
        val position = FractionalIndex("a0")
        assertEquals(FeedScope.page(pageId), scopeOf(Page(pageId, null, position, "p")))
        assertEquals(FeedScope.type(typeId), scopeOf(Page(descriptionPageId, null, position, "", descriptionOf = typeId)))
        assertEquals(FeedScope.page(pageId), scopeOf(Block(BlockId(uuid(4)), pageId, position, "x")))
        assertEquals(FeedScope.type(typeId), scopeOf(Block(BlockId(uuid(5)), descriptionPageId, position, "x")))
        assertEquals(FeedScope.page(pageId), scopeOf(TypeMembership(pageId, typeId)))
        assertEquals(FeedScope.pageValues(pageId), scopeOf(PropertyValueRow(pageId, ValuePath.fromStorageKey("n:x"), PropertyValue.Empty)))
        assertEquals(FeedScope.page(pageId), scopeOf(PropertyValueRow(pageId, ValuePath.fromStorageKey("n:tags"), PropertyValue.ListValue)))
        assertEquals(FeedScope.type(typeId), scopeOf(TypeDefinition(typeId, "T")))
        val property = PropertyDefinition(PropertyId(uuid(6)), typeId, "p", ValueType.Text, position = position)
        assertEquals(FeedScope.type(typeId), scopeOf(property))
    }

    /**
     * Property: applying the diff to a replica that holds exactly the rows of [acked] as of [since] yields exactly the
     * rows of `now` as of the latest state (rows as versions: the replica holds `key → changedAt`).
     */
    @Test
    fun applyingTheDiffGivesTheStateOfNow() {
        repeat(300) { seed ->
            val random = Random(seed)
            val scopes = (1L..6L).map { if (it % 3 == 0L) type(it) else page(it) }
            // History: each row is written several times, sometimes into another scope (a move).
            val current = LinkedHashMap<RowKey, FeedRowVersion>()
            val departures = ArrayList<FeedDeparture>()
            val history = ArrayList<Map<RowKey, FeedRowVersion>>()
            for (sequence in 1L..40L) {
                val rowKey = key(random.nextLong(1, 15))
                val scope = scopes.random(random)
                current[rowKey]?.let { previous ->
                    if (previous.scope != scope) departures += FeedDeparture(rowKey, previous.scope, sequence, scope)
                }
                current[rowKey] = FeedRowVersion(rowKey, scope, sequence)
                history += LinkedHashMap(current)
            }
            val since = random.nextLong(0, 41)
            val acked = scopes.filter { random.nextBoolean() }.toSet()
            val now = scopes.filter { random.nextBoolean() }.toSet()
            val then = if (since == 0L) emptyMap() else history[(since - 1).toInt()]
            val replica = HashMap<RowKey, Long>()
            for ((rowKey, version) in then) if (version.scope in acked) replica[rowKey] = version.changedAt
            // Departures carry the row's scope now, as the server reads them.
            val departuresNow = departures.map { it.copy(currentScope = current[it.key]?.scope) }
            val diff = computeFeed(acked, now, since, current.values.toList(), departuresNow)
            // Apply: removed scopes go (by the replica's knowledge of each row's scope then), removed rows go, rows upsert.
            for ((rowKey, version) in then) if (version.scope in diff.removedScopes) replica.remove(rowKey)
            for (rowKey in diff.removedRows) replica.remove(rowKey)
            for (rowKey in diff.rows) replica[rowKey] = current.getValue(rowKey).changedAt
            val expected = current.values.filter { it.scope in now }.associate { it.key to it.changedAt }
            assertEquals(expected, replica.toMap(), "seed $seed")
        }
    }
}
