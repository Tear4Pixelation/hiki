package io.hiki.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.async.prepare
import androidx.sqlite.async.step
import io.hiki.core.sql.SqlExecutor
import io.hiki.core.sql.SqlRow
import io.hiki.core.sql.SqlValue

/**
 * [SqlExecutor] on an androidx.sqlite connection (bundled SQLite on desktop and Android, the Web Worker on web).
 * androidx.sqlite binds parameters from 1, so `arguments[i]` goes to parameter `i + 1`. No locking: [ClientDatabase]
 * serializes access.
 *
 * Prepared statements are kept for reuse (the [STATEMENT_CACHE_SIZE] most recently used, by SQL text; docs/web-load-perf.md):
 * on the web every `prepare`, `step` and `close` is a message to the database worker and back, so a statement run
 * once per row (a workspace's first feed: thousands of rows) cost three round trips per row; a kept statement costs
 * one (`step`; binding and resetting are local). Schema statements and transaction control are never kept. A kept
 * statement is always reset after use, so it holds no read lock between uses; [closeStatements] finalizes them
 * before the connection closes.
 */
internal class AndroidxSqlExecutor(private val connection: SQLiteConnection) : SqlExecutor {
    /** Kept statements by SQL text, least recently used first. */
    private val statements = LinkedHashMap<String, SQLiteStatement>()

    override suspend fun execute(sql: String, arguments: List<SqlValue>) {
        withStatement(sql) { statement ->
            statement.bindAll(arguments)
            statement.step()
        }
    }

    override suspend fun <Result> query(
        sql: String,
        arguments: List<SqlValue>,
        readRow: (SqlRow) -> Result,
    ): List<Result> = withStatement(sql) { statement ->
        statement.bindAll(arguments)
        val row = StatementRow(statement)
        val results = ArrayList<Result>()
        while (statement.step()) results.add(readRow(row))
        results
    }

    /** Finalizes every kept statement (before the connection closes). */
    fun closeStatements() {
        val kept = statements.values.toList()
        statements.clear()
        for (statement in kept) {
            try {
                statement.close()
            } catch (failure: Exception) {
                // The connection is closing anyway.
            }
        }
    }

    private suspend fun <Result> withStatement(sql: String, body: suspend (SQLiteStatement) -> Result): Result {
        if (!isCacheable(sql)) {
            val statement = connection.prepare(sql)
            try {
                return body(statement)
            } finally {
                statement.close()
            }
        }
        val statement = statements.remove(sql) ?: connection.prepare(sql)
        val result = try {
            body(statement)
        } catch (failure: Throwable) {
            // Its state after a failure is unknown: not kept.
            try {
                statement.close()
            } catch (closeFailure: Exception) {
                failure.addSuppressed(closeFailure)
            }
            throw failure
        }
        try {
            statement.reset()
            statement.clearBindings()
        } catch (failure: Exception) {
            statement.close()
            return result
        }
        statements[sql] = statement
        if (statements.size > STATEMENT_CACHE_SIZE) {
            val eldest = statements.keys.first()
            statements.remove(eldest)?.close()
        }
        return result
    }

    private fun SQLiteStatement.bindAll(arguments: List<SqlValue>) {
        for ((argumentIndex, value) in arguments.withIndex()) {
            val parameterIndex = argumentIndex + 1
            when (value) {
                is SqlValue.Text -> bindText(parameterIndex, value.value)
                is SqlValue.Integer -> bindLong(parameterIndex, value.value)
                SqlValue.Null -> bindNull(parameterIndex)
                is SqlValue.Blob -> bindBlob(parameterIndex, value.value)
            }
        }
    }
}

/** The current row of a stepped statement; columns from 0 in both APIs. */
private class StatementRow(private val statement: SQLiteStatement) : SqlRow {
    override fun text(column: Int): String = statement.getText(column)
    override fun long(column: Int): Long = statement.getLong(column)
    override fun isNull(column: Int): Boolean = statement.isNull(column)
    override fun blob(column: Int): ByteArray = statement.getBlob(column)
}

/** How many prepared statements an [AndroidxSqlExecutor] keeps. */
private const val STATEMENT_CACHE_SIZE = 64

/** Statements that change the schema or control transactions run once and are never kept. */
private val UNCACHED_PREFIXES = listOf("CREATE", "DROP", "ALTER", "PRAGMA", "BEGIN", "COMMIT", "END", "ROLLBACK", "SAVEPOINT", "RELEASE", "VACUUM", "ATTACH", "DETACH", "ANALYZE", "REINDEX")

private fun isCacheable(sql: String): Boolean {
    val start = sql.trimStart()
    return UNCACHED_PREFIXES.none { prefix -> start.startsWith(prefix, ignoreCase = true) }
}
