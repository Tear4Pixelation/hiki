package io.hiki.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.async.executeSQL
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Runs [body] in a `BEGIN IMMEDIATE … COMMIT` transaction on this connection.
 *
 * If [body] **or the COMMIT itself** fails, the transaction is rolled back and the original exception is
 * rethrown. A failed COMMIT can leave the transaction open (SQLite keeps it active on `SQLITE_BUSY` and on
 * deferred foreign-key violations); without the rollback every later `BEGIN` on this connection would fail
 * with "cannot start a transaction within a transaction".
 *
 * The rollback runs even if the calling coroutine is cancelled. If the rollback fails too (for example
 * because SQLite already rolled back automatically), its exception is attached as suppressed so the
 * original cause is not hidden.
 *
 * Callers must serialize access to the connection (no nested or concurrent transactions).
 */
internal suspend fun <Result> SQLiteConnection.immediateTransaction(body: suspend () -> Result): Result {
    executeSQL("BEGIN IMMEDIATE")
    try {
        val result = body()
        executeSQL("COMMIT")
        return result
    } catch (failure: Throwable) {
        try {
            withContext(NonCancellable) { executeSQL("ROLLBACK") }
        } catch (rollbackFailure: Throwable) {
            failure.addSuppressed(rollbackFailure)
        }
        throw failure
    }
}
