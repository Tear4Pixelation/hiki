package io.hiki.app.sharing

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.theme.HikiTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** A share dialog host for tests: snackbars and copies are recorded; snackbars never use their action. */
class RecordingShareHost : ShareDialogHost {
    val snackbars = mutableListOf<Pair<String, String?>>()
    val copied = mutableListOf<String>()
    val viewedAs = mutableListOf<ViewAsSession>()

    /** When true, every snackbar's action (Undo) is used. */
    var useActions = false

    override suspend fun showSnackbar(message: String, actionLabel: String?): Boolean {
        snackbars += message to actionLabel
        return useActions && actionLabel != null
    }

    override fun copyText(text: String) {
        copied += text
    }

    override fun viewAs(view: ViewAsSession) {
        viewedAs += view
    }
}

/** The mockup's titles by stub page id. */
val stubTitles: Map<String, String> = StubShareBackend.defaultPages().associate { it.pageId to it.title }

/** The Budget page as the dialog's caller sees it. */
val budgetPage = SharedPageInfo(StubShareBackend.BUDGET, "Budget", "Ontic Labs › Projects")

/** A dialog state over a fresh stub; calls run at once (the stub never suspends), so tests read results directly. */
fun stubDialogState(
    backend: StubShareBackend = StubShareBackend(),
    page: SharedPageInfo = budgetPage,
    host: RecordingShareHost = RecordingShareHost(),
): ShareDialogState = ShareDialogState(
    backend = backend,
    page = page,
    host = host,
    scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
    titleOf = stubTitles::get,
    now = { StubShareBackend.NOW },
).also { it.load() }

/** The dialog over a plain app background, with reduced motion (no animations to wait for). */
@Composable
fun ShareDialogForTest(state: ShareDialogState, dark: Boolean) {
    HikiTheme(darkTheme = dark) {
        CompositionLocalProvider(LocalReducedMotion provides true) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer)) {
                ShareDialog(state, onClose = {}, snackbars = remember { SnackbarHostState() })
            }
        }
    }
}

/** The unclipped bounds of [tag] in the root, in dp (1 px = 1 dp in desktop tests). */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.boundsOf(tag: String): Rect = onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot().let {
    Rect(it.left.value, it.top.value, it.right.value, it.bottom.value)
}
