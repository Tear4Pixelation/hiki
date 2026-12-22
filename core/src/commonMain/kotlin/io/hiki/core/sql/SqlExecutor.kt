package io.hiki.core.sql

/**
 * A value bound to a `?` placeholder. The shared SQL ([SharedSchema], [RowSql]) is plain text plus lists of these, so
 * it runs on any SQLite binding.
 */
sealed interface SqlValue {
    data class Text(val value: String) : SqlValue
    data class Integer(val value: Long) : SqlValue
    data object Null : SqlValue

    /** A BLOB (uploaded files, docs/images.md §5). */
    class Blob(val value: ByteArray) : SqlValue {
        override fun equals(other: Any?): Boolean = other is Blob && other.value.contentEquals(value)
        override fun hashCode(): Int = value.contentHashCode()
        override fun toString(): String = "Blob(${value.size} bytes)"
    }

    companion object {
        fun textOrNull(value: String?): SqlValue = if (value == null) Null else Text(value)
        fun boolean(value: Boolean): SqlValue = Integer(if (value) 1 else 0)
    }
}

/** One result row. Columns are numbered from 0, as in both androidx.sqlite and SQLDelight cursors. */
interface SqlRow {
    fun text(column: Int): String
    fun long(column: Int): Long
    fun isNull(column: Int): Boolean

    fun textOrNull(column: Int): String? = if (isNull(column)) null else text(column)
    fun boolean(column: Int): Boolean = long(column) != 0L

    /** A BLOB column's bytes; bindings that don't read blobs say so. */
    fun blob(column: Int): ByteArray = throw UnsupportedOperationException("this SQLite binding reads no BLOBs")
}

/**
 * The adapter boundary between the shared SQL and a concrete SQLite binding (docs/operations.md §7: the client and the
 * server share the `pages`/`blocks` definitions and queries).
 *
 * [arguments] are positional: `arguments[i]` binds to the `i`-th `?`. Adapters translate the index to their API:
 * androidx.sqlite binds parameters from **1** (`bindText(i + 1, …)`), SQLDelight's `SqlPreparedStatement` from **0**
 * (`bindString(i, …)`). Placeholders are always anonymous `?`, never `?NNN` or named, so the translation is that offset.
 *
 * Implementations do no locking and no transaction handling: callers run a whole unit of work (for example one
 * operation) inside one transaction on one connection.
 */
interface SqlExecutor {
    /** Runs a statement that returns no rows (DDL, INSERT, UPDATE, DELETE, PRAGMA assignments). */
    suspend fun execute(sql: String, arguments: List<SqlValue> = emptyList())

    /** Runs a query and maps every row with [readRow]. */
    suspend fun <Result> query(
        sql: String,
        arguments: List<SqlValue> = emptyList(),
        readRow: (SqlRow) -> Result,
    ): List<Result>
}
