package io.hiki.app.editor.spelling

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.unit.dp
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.settings.DevicePreferences
import io.hiki.app.settings.EditorPreferences
import io.hiki.app.settings.LocalDevicePreferences
import io.hiki.app.shell.AppShell
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.sidebar.PageId
import io.hiki.app.spelling.LocalSpellChecking
import io.hiki.app.spelling.SpellChecking
import io.hiki.app.spelling.SpellEngine
import io.hiki.app.spelling.SpellLanguages
import io.hiki.app.theme.HikiTheme
import io.hiki.app.types.TypesFixture
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId as ModelPageId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/** The whole app shell over a local session, open at a page with the given texts, with a fake spelling engine. */
@OptIn(ExperimentalTestApi::class)
internal class SpellingShellFixture(private val engine: SpellEngine) : AutoCloseable {
    private val fixture = TypesFixture().open()
    private val storage = InMemoryKeyValueStorage()
    private val devicePreferences = DevicePreferences(storage)
    val preferences: EditorPreferences = devicePreferences.editor
    val shortcuts = ShellShortcuts()
    private val pageId = ModelPageId.generate()

    fun open(vararg texts: String) = runBlocking {
        val positions = FractionalIndex.nBetween(null, null, texts.size)
        fixture.store.writer.submit(
            listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Reise nach Kyoto")) +
                texts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), pageId, positions[index], text) },
        )
        fixture.store.awaitIdle()
    }

    fun texts(): List<String> = runBlocking {
        fixture.store.awaitIdle()
        fixture.store.loadBlocks(pageId).sortedBy { it.position }.map { it.text }
    }

    fun show(test: ComposeUiTest, width: Int = 1280, height: Int = 800, isDark: Boolean = false, firstText: String) {
        val session = fixture.session
        session.controller.open(PageId(pageId.value))
        test.setContent {
            val scope = rememberCoroutineScope()
            val spellChecking = remember {
                val languages = SpellLanguages(engine, preferences, storage, scope, listOf("de"))
                SpellChecking(engine, preferences, storage, scope, languages = languages, workDispatcher = Dispatchers.Unconfined)
            }
            HikiTheme(darkTheme = isDark) {
                CompositionLocalProvider(LocalDevicePreferences provides devicePreferences, LocalSpellChecking provides spellChecking) {
                    Box(Modifier.size(width.dp, height.dp).onPreviewKeyEvent(shortcuts::dispatch)) {
                        AppShell(
                            store = session.pageTree,
                            settings = session.settings,
                            actions = session.controller,
                            workspaceName = "My workspace",
                            shortcuts = shortcuts,
                            sync = session.sync,
                            editing = session.editing,
                            search = session.search,
                            searchSettings = session.searchSettings,
                        )
                    }
                }
            }
        }
        test.waitUntil(timeoutMillis = 10_000) { test.onAllNodesWithText(firstText, substring = true).fetchSemanticsNodes().isNotEmpty() }
        settle(test)
    }

    fun settle(test: ComposeUiTest) {
        test.waitForIdle()
        repeat(4) {
            test.mainClock.advanceTimeBy(400)
            test.waitForIdle()
        }
    }

    override fun close() = fixture.close()
}
