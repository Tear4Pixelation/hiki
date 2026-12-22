package io.hiki.storage

import androidx.sqlite.async.executeSQL
import androidx.sqlite.async.open
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Another connection's brief lock on the file makes the store wait (PRAGMA busy_timeout), not fail at once with
 * SQLITE_BUSY: that failure, thrown on the UI thread, crashed the desktop app (2026-12-14).
 */
class BusyTimeoutTest {
    @Test
    fun aReadWaitsForAnotherConnectionsBriefExclusiveLock(): Unit = runBlocking {
        val directory = newTestDirectory()
        try {
            val store = openTestStore(directory)
            val other = BundledSQLiteDriver().open(File(directory, "client.db").absolutePath)
            // EXCLUSIVE keeps readers out too (the client database uses the default rollback journal).
            other.executeSQL("BEGIN EXCLUSIVE")
            val startedAt = System.nanoTime()
            val releaser = thread {
                Thread.sleep(LOCK_HELD_MILLIS)
                runBlocking { other.executeSQL("COMMIT") }
            }
            store.loadEveryPage()
            val waitedMillis = (System.nanoTime() - startedAt) / 1_000_000
            releaser.join()
            assertTrue(waitedMillis >= LOCK_HELD_MILLIS / 2, "the read should have waited for the lock, took $waitedMillis ms")
            other.close()
            store.close()
        } finally {
            directory.deleteRecursively()
        }
    }

    private companion object {
        const val LOCK_HELD_MILLIS = 300L
    }
}
