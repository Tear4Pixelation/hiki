package io.hiki.app.data

import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.operations.Change
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * [HikiSession.close] while the session's readers are busy: commits keep arriving, so the page tree, the type editor,
 * the open page's properties and the database engine are reading the store when the session closes. The session's
 * coroutines stop (and are waited for) before the store closes, so none of them reads a closed store: nothing
 * uncaught ("The store is closed", SQLITE 21) on any thread.
 */
class SessionCloseTest {

    @Test
    fun closingWhileReadersAreBusyLeavesNoUncaughtException() = runBlocking {
        val uncaught = ConcurrentLinkedQueue<Throwable>()
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, failure -> uncaught += failure }
        try {
            repeat(ROUNDS) { closeWhileBusy(uncaught) }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
        assertTrue(uncaught.isEmpty(), "uncaught after close: ${uncaught.joinToString { it.toString() }}")
    }

    private suspend fun closeWhileBusy(uncaught: ConcurrentLinkedQueue<Throwable>) {
        val dataDirectory = Files.createTempDirectory("hiki-session-close-test").toFile()
        val handler = CoroutineExceptionHandler { _, failure -> uncaught += failure }
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + handler)
        val churnScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = openDesktopStore(dataDirectory) as SqliteHikiStore
            val session = HikiSession.open(store, InMemoryKeyValueStorage(), uiScope)
            val firstPage = PageId(session.pageTree.tree.value.first().id.value)
            // The open page: its properties reload on every type commit.
            session.editing.open(firstPage)
            val commits = AtomicInteger()
            val churn = churnScope.launch {
                var round = 0
                while (isActive) {
                    round++
                    // A rename (the page tree and the type screens reload) and a type (the registry, the page's
                    // properties and the database engine reload), from "another device" (not the session's own).
                    val changes = if (round % 2 == 0) {
                        listOf(Change.PageRename(firstPage, "Renamed $round"))
                    } else {
                        listOf(Change.TypeCreate(TypeId.generate(), "Type $round"))
                    }
                    if (runCatching { store.writer.submit(changes) }.isFailure) break
                    commits.incrementAndGet()
                }
            }
            withTimeout(10_000) { while (commits.get() < WARM_UP_COMMITS) delay(1) }
            session.close()
            churn.cancelAndJoin()
            // A reader that outlived the store would fail on its own thread a little later.
            delay(100)
        } finally {
            churnScope.cancel()
            uiScope.cancel()
            dataDirectory.deleteRecursively()
        }
    }

    private companion object {
        const val ROUNDS = 10
        const val WARM_UP_COMMITS = 20
    }
}
