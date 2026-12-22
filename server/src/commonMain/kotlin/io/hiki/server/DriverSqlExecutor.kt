package io.hiki.server

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import io.hiki.core.sql.SqlExecutor
import io.hiki.core.sql.SqlRow
import io.hiki.core.sql.SqlValue

/**
 * [SqlExecutor] on a SQLDelight [SqlDriver], so the server runs core's shared SQL (`pages`/`blocks`, docs/operations.md
 * §7). SQLDelight binds parameters from **0**, so `arguments[i]` goes to index `i` (androidx.sqlite's adapter adds 1).
 *
 * The driver is blocking; these suspend functions never actually suspend. They run on whichever thread calls them, and
 * SQLDelight routes statements to the connection of that thread's open transaction, if any. The caller decides the
 * thread: the single writer thread for writes, the reader dispatcher for reads.
 */
class DriverSqlExecutor(private val driver: SqlDriver) : SqlExecutor {
    override suspend fun execute(sql: String, arguments: List<SqlValue>) {
        executeBlocking(sql, arguments)
    }

    override suspend fun <Result> query(
        sql: String,
        arguments: List<SqlValue>,
        readRow: (SqlRow) -> Result,
    ): List<Result> = queryBlocking(sql, arguments, readRow)

    fun executeBlocking(sql: String, arguments: List<SqlValue> = emptyList()) {
        driver.execute(identifier = null, sql = sql, parameters = arguments.size) { bindAll(arguments) }
    }

    fun <Result> queryBlocking(
        sql: String,
        arguments: List<SqlValue> = emptyList(),
        readRow: (SqlRow) -> Result,
    ): List<Result> = driver.executeQuery(
        identifier = null,
        sql = sql,
        mapper = { cursor ->
            val row = CursorRow(cursor)
            val results = ArrayList<Result>()
            while (cursor.next().value) results.add(readRow(row))
            QueryResult.Value(results)
        },
        parameters = arguments.size,
    ) { bindAll(arguments) }.value

    /** Runs [visit] for every row without collecting them (streaming, e.g. the snapshot). */
    fun forEachRow(sql: String, arguments: List<SqlValue> = emptyList(), visit: (ByteColumnsRow) -> Unit) {
        driver.executeQuery(
            identifier = null,
            sql = sql,
            mapper = { cursor ->
                val row = CursorRow(cursor)
                while (cursor.next().value) visit(row)
                QueryResult.Unit
            },
            parameters = arguments.size,
        ) { bindAll(arguments) }
    }

    private fun SqlPreparedStatement.bindAll(arguments: List<SqlValue>) {
        for ((index, value) in arguments.withIndex()) {
            when (value) {
                is SqlValue.Text -> bindString(index, value.value)
                is SqlValue.Integer -> bindLong(index, value.value)
                SqlValue.Null -> bindString(index, null)
                is SqlValue.Blob -> bindBytes(index, value.value)
            }
        }
    }
}

/** A [SqlRow] that can also return a TEXT column's UTF-8 bytes without decoding them. */
interface ByteColumnsRow : SqlRow {
    fun bytes(column: Int): ByteArray
}

/** The cursor's current row. Columns are numbered from 0, as in [SqlRow]. */
private class CursorRow(private val cursor: SqlCursor) : ByteColumnsRow {
    // getBytes on a TEXT column returns its UTF-8 bytes (sqlite3_column_blob): no String round trip.
    override fun bytes(column: Int): ByteArray = cursor.getBytes(column) ?: throw IllegalStateException("column $column is NULL")

    override fun text(column: Int): String = cursor.getString(column) ?: throw IllegalStateException("column $column is NULL")

    override fun long(column: Int): Long = cursor.getLong(column) ?: throw IllegalStateException("column $column is NULL")

    override fun blob(column: Int): ByteArray = cursor.getBytes(column) ?: throw IllegalStateException("column $column is NULL")

    // SQLite converts any non-NULL value to text, so a NULL string means a NULL column.
    override fun isNull(column: Int): Boolean = cursor.getString(column) == null
}
