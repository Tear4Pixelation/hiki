package io.hiki.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteException
import androidx.sqlite.async.executeSQL
import androidx.sqlite.async.open
import androidx.sqlite.async.prepare
import androidx.sqlite.async.step
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TransactionsTest {
    private suspend fun openConnection(): SQLiteConnection {
        val connection = BundledSQLiteDriver().open(":memory:")
        connection.executeSQL("PRAGMA foreign_keys = ON")
        connection.executeSQL("CREATE TABLE parent(id INTEGER PRIMARY KEY)")
        // A deferred foreign key is only checked at COMMIT, so a violation makes the COMMIT fail
        // and SQLite keeps the transaction open.
        connection.executeSQL(
            "CREATE TABLE child(id INTEGER PRIMARY KEY, " +
                "parent_id INTEGER NOT NULL REFERENCES parent(id) DEFERRABLE INITIALLY DEFERRED)",
        )
        return connection
    }

    private suspend fun SQLiteConnection.countRows(table: String): Long {
        val statement = prepare("SELECT count(*) FROM $table")
        try {
            statement.step()
            return statement.getLong(0)
        } finally {
            statement.close()
        }
    }

    @Test
    fun failedCommitRollsBackAndConnectionStaysUsable() = runTest {
        val connection = openConnection()
        assertFailsWith<SQLiteException> {
            connection.immediateTransaction { connection.executeSQL("INSERT INTO child(id, parent_id) VALUES (1, 42)") }
        }
        assertEquals(0, connection.countRows("child"))

        // Before the fix the failed COMMIT left the transaction open and this BEGIN failed.
        connection.immediateTransaction {
            connection.executeSQL("INSERT INTO parent(id) VALUES (42)")
            connection.executeSQL("INSERT INTO child(id, parent_id) VALUES (1, 42)")
        }
        assertEquals(1, connection.countRows("child"))
        connection.close()
    }

    @Test
    fun failureInBodyRollsBackAndRethrowsOriginalException() = runTest {
        val connection = openConnection()
        val failure = assertFailsWith<IllegalStateException> {
            connection.immediateTransaction {
                connection.executeSQL("INSERT INTO parent(id) VALUES (1)")
                error("body failed")
            }
        }
        assertEquals("body failed", failure.message)
        assertEquals(0, connection.countRows("parent"))
        connection.close()
    }
}
