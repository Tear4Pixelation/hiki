package io.hiki.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteException
import androidx.sqlite.async.executeSQL
import androidx.sqlite.async.open
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.hiki.core.sql.SqlValue
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** docs/web-load-perf.md: multi-row inserts and kept statements behave like one statement per row. */
class MultiRowInsertTest {
    private suspend fun openConnection(): SQLiteConnection {
        val connection = BundledSQLiteDriver().open(":memory:")
        connection.executeSQL("CREATE TABLE items(id TEXT PRIMARY KEY, label TEXT NOT NULL, weight INTEGER)")
        return connection
    }

    private fun row(id: String, label: String, weight: Long?): List<SqlValue> =
        listOf(SqlValue.Text(id), SqlValue.Text(label), weight?.let { SqlValue.Integer(it) } ?: SqlValue.Null)

    private suspend fun contents(executor: AndroidxSqlExecutor): List<String> =
        executor.query("SELECT id, label, weight FROM items ORDER BY id") { "${it.text(0)}=${it.text(1)}/${if (it.isNull(2)) "-" else it.long(2)}" }

    @Test
    fun manyRowsInChunksEqualOneStatementPerRow() = runTest {
        val connection = openConnection()
        val executor = AndroidxSqlExecutor(connection)
        // 1,000 rows of 3 values: 333 per statement, so four statements, the last a short one.
        val rows = (0 until 1000).map { index -> row("id%04d".format(index), "label $index", if (index % 7 == 0) null else index.toLong()) }
        executor.insertRows("INSERT OR REPLACE INTO items(id, label, weight) VALUES (?, ?, ?)", rows)
        val stored = contents(executor)
        assertEquals(1000, stored.size)
        assertEquals("id0000=label 0/-", stored.first())
        assertEquals("id0999=label 999/999", stored.last())
        executor.closeStatements()
        connection.close()
    }

    @Test
    fun laterDuplicatesReplaceEarlierOnesAsInSequence() = runTest {
        val connection = openConnection()
        val executor = AndroidxSqlExecutor(connection)
        executor.insertRows(
            "INSERT OR REPLACE INTO items(id, label, weight) VALUES (?, ?, ?)",
            listOf(row("a", "first", 1), row("b", "only", 2), row("a", "second", 3)),
        )
        assertEquals(listOf("a=second/3", "b=only/2"), contents(executor))
        executor.closeStatements()
        connection.close()
    }

    @Test
    fun anUpsertClauseFallsBackToOneRowAtATime() = runTest {
        val connection = openConnection()
        val executor = AndroidxSqlExecutor(connection)
        val upsert = "INSERT INTO items(id, label, weight) VALUES (?, ?, ?) ON CONFLICT(id) DO UPDATE SET weight = weight + excluded.weight"
        executor.insertRows(upsert, listOf(row("a", "x", 1), row("a", "x", 2), row("a", "x", 4)))
        assertEquals(listOf("a=x/7"), contents(executor))
        executor.closeStatements()
        connection.close()
    }

    @Test
    fun rowInsertsKeepTheOrderWithinATable() = runTest {
        val connection = openConnection()
        connection.executeSQL("CREATE TABLE others(id TEXT PRIMARY KEY, label TEXT NOT NULL)")
        val executor = AndroidxSqlExecutor(connection)
        val inserts = RowInserts(executor)
        inserts.add("INSERT OR REPLACE INTO items(id, label, weight) VALUES (?, ?, ?)", row("a", "first", 1))
        inserts.add("INSERT OR REPLACE INTO others(id, label) VALUES (?, ?)", listOf(SqlValue.Text("o"), SqlValue.Text("other")))
        inserts.add("INSERT OR REPLACE INTO items(id, label, weight) VALUES (?, ?, ?)", row("a", "second", 2))
        inserts.flush()
        assertEquals(listOf("a=second/2"), contents(executor))
        assertEquals(listOf("other"), executor.query("SELECT label FROM others") { it.text(0) })
        executor.closeStatements()
        connection.close()
    }

    @Test
    fun aKeptStatementIsResetSoItsTableCanBeDroppedAndAFailedOneIsNotKept() = runTest {
        val connection = openConnection()
        val executor = AndroidxSqlExecutor(connection)
        executor.execute("INSERT INTO items(id, label, weight) VALUES (?, ?, ?)", row("a", "one", 1))
        executor.execute("INSERT INTO items(id, label, weight) VALUES (?, ?, ?)", row("b", "two", 2))
        // A query stopped early (its reader throws) leaves no open read behind.
        assertFailsWith<IllegalStateException> { executor.query("SELECT id FROM items") { error("stop") } }
        assertFailsWith<SQLiteException> { executor.execute("INSERT INTO items(id, label, weight) VALUES (?, ?, ?)", row("a", "dup", 3)) }
        executor.execute("INSERT INTO items(id, label, weight) VALUES (?, ?, ?)", row("c", "three", 3))
        assertEquals(listOf("a=one/1", "b=two/2", "c=three/3"), contents(executor))
        // Kept, reset statements don't block a schema change.
        executor.execute("DROP TABLE items")
        executor.execute("CREATE TABLE items(id TEXT PRIMARY KEY, label TEXT NOT NULL, weight INTEGER)")
        executor.execute("INSERT INTO items(id, label, weight) VALUES (?, ?, ?)", row("z", "after", 9))
        assertEquals(listOf("z=after/9"), contents(executor))
        executor.closeStatements()
        connection.close()
    }
}
