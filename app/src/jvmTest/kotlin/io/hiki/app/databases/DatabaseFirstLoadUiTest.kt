package io.hiki.app.databases

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.PageEditor
import io.hiki.app.theme.HikiTheme
import io.hiki.core.databases.SavedViewId
import io.hiki.core.model.SavedView
import io.hiki.core.model.TypeId
import io.hiki.core.operations.Change
import io.hiki.core.properties.TypeRegistry
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A database block's first load misses no commit: one landing while the block reads the schema (or its saved views)
 * for the first time reaches the view. The block subscribes to the store's changes first and loads on the first
 * signal ([io.hiki.app.data.storeChanges]); loading first left the view stale until the next change.
 */
@OptIn(ExperimentalTestApi::class)
class DatabaseFirstLoadUiTest {

    private fun ComposeUiTest.show(fixture: DatabasesFixture) {
        setContent {
            HikiTheme(darkTheme = false) {
                PageEditor(
                    editor = fixture.editor,
                    pageTitle = { "Grades" },
                    onOpenPage = { fixture.opened += it },
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(16.dp),
                    linkablePages = emptyList(),
                    storedTitle = "Grades",
                    modifier = Modifier.size(1200.dp, 1000.dp),
                    header = {},
                )
            }
        }
    }

    @Test
    fun aTypeCreatedDuringTheFirstLoadReachesTheView() = runComposeUiTest {
        val lateType = TypeId.generate()
        val committed = AtomicBoolean(false)
        lateinit var fixtureRef: DatabasesFixture
        val fixture = DatabasesFixture(
            wrapBackend = { inner ->
                object : DatabaseBackend by inner {
                    // The first registry read is the block's first load: a type is created right after it read the
                    // schema, before the load ends.
                    override suspend fun registry(): TypeRegistry {
                        val registry = inner.registry()
                        if (committed.compareAndSet(false, true)) {
                            fixtureRef.store.writer.submit(listOf(Change.TypeCreate(lateType, "Late")))
                            fixtureRef.store.awaitIdle()
                        }
                        return registry
                    }
                }
            },
        ).also { fixtureRef = it }
        fixture.open().use {
            show(fixture)
            waitUntil(timeoutMillis = 10_000) { committed.get() }
            waitUntil(timeoutMillis = 10_000) { fixture.block.registry?.isActive(lateType) == true }
        }
    }

    @Test
    fun savedViewChangesSignalOnceSubscribedAndAgainForAWriteDuringTheFirstLoad() {
        DatabasesFixture().open().use { fixture ->
            val savedViewId = SavedViewId.generate()
            runBlocking {
                val view = fixture.store.loadBlocks(fixture.hostPageId).first { it.id == fixture.blockId }.text
                    .let { io.hiki.core.databases.parseDatabaseBlock(it)!! }
                    .views.getValue(fixture.allSlot).let { it as io.hiki.core.databases.ViewSlot.Local }.view
                var loads = 0
                var seen: Map<SavedViewId, SavedView> = emptyMap()
                withTimeout(10_000) {
                    // As the block does: every signal is a load; the first comes without any write.
                    fixture.backend.savedViewChanges.first {
                        seen = fixture.backend.savedViewRows(listOf(savedViewId))
                        loads++
                        if (loads == 1) {
                            fixture.store.writer.submit(listOf(Change.SavedViewCreate(savedViewId, io.hiki.core.databases.savedViewValue(view.copy(name = "Late")))))
                            fixture.store.awaitIdle()
                        }
                        savedViewId in seen
                    }
                }
                assertTrue(savedViewId in seen)
                assertEquals(2, loads)
            }
        }
    }
}
