package io.hiki.storage

import io.hiki.core.sql.SqlExecutor
import io.hiki.core.sql.SqlValue

/**
 * Many rows into one table with few statements (docs/web-load-perf.md): [insertSql] is a one-row
 * `INSERT … VALUES (?, …, ?)`, and the rows go in statements of up to [MAX_PARAMETERS] parameters each
 * (`VALUES (…), (…), …`). SQLite applies the rows of one statement in order, each with the statement's conflict
 * clause, so the effect is the same as one statement per row; on the web it is one message to the database worker per
 * statement instead of one per row.
 */
internal suspend fun SqlExecutor.insertRows(insertSql: String, rows: List<List<SqlValue>>) {
    if (rows.isEmpty()) return
    val valuesAt = insertSql.lastIndexOf("VALUES")
    val columns = rows.first().size
    // Only a plain `VALUES (?, …)` at the end (nothing after it, such as an upsert clause): else one row at a time.
    val values = if (valuesAt < 0) "" else insertSql.substring(valuesAt + "VALUES".length).trim()
    if (columns == 0 || !SINGLE_ROW_VALUES.matches(values) || values.count { it == '?' } != columns) {
        for (arguments in rows) execute(insertSql, arguments)
        return
    }
    val prefix = insertSql.substring(0, valuesAt) + "VALUES "
    val group = "(" + List(columns) { "?" }.joinToString(", ") + ")"
    val rowsPerStatement = (MAX_PARAMETERS / columns).coerceAtLeast(1)
    var start = 0
    while (start < rows.size) {
        val chunk = rows.subList(start, minOf(rows.size, start + rowsPerStatement))
        require(chunk.all { it.size == columns }) { "every row needs $columns values" }
        val sql = if (chunk.size == 1) insertSql else prefix + List(chunk.size) { group }.joinToString(", ")
        execute(sql, chunk.flatten())
        start += chunk.size
    }
}

/** At most this many `?` per statement: SQLite's oldest default limit (999), so every build accepts it. */
private const val MAX_PARAMETERS = 999

private val SINGLE_ROW_VALUES = Regex("""^\(\s*\?(\s*,\s*\?)*\s*\)$""")

/**
 * Collects rows for several tables and inserts each table's rows with [insertRows] at [flush], in the order they were
 * added. Only for statements whose effects don't depend on each other across tables (the feed's staging tables):
 * rows of one table keep their order, rows of different tables may be written in another order than added.
 */
internal class RowInserts(private val executor: SqlExecutor) {
    private val rowsBySql = LinkedHashMap<String, ArrayList<List<SqlValue>>>()

    fun add(insertSql: String, arguments: List<SqlValue>) {
        rowsBySql.getOrPut(insertSql) { ArrayList() } += arguments
    }

    suspend fun flush() {
        for ((sql, rows) in rowsBySql) executor.insertRows(sql, rows)
        rowsBySql.clear()
    }
}
