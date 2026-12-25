package io.hiki.app.shell

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import io.hiki.app.search.SearchMetrics
import io.hiki.app.sync.SyncIndicator
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The motion of a workspace switch (roadmap bug "Long Workspace Switch Time when Offline", user's request of
 * 2026-12-01): the shell stays; the sidebar's rows and the page leave ([exit], before the old workspace closes), and
 * the next workspace's rows enter with search's staggered row entry (fade + scale from [SearchMetrics.RowStartScale],
 * [SearchMetrics.RowStaggerMillis] apart; only the first [STAGGERED_ROWS] rows stagger, the rest come with the last of
 * them), first from the target's cached sidebar while its database opens, then from the real tree, continuing the same
 * animation. The page fades in once the workspace is open ([revealContent]). Reduced motion: a plain cross-fade.
 *
 * One per window; the platform calls [exit] and [enter] around closing and opening the session, the shell reads the
 * values in `graphicsLayer` (no recomposition per frame). Before the first switch everything is at rest (fully shown).
 */
class WorkspaceSwitchMotion {
    private val exitProgress = Animatable(1f)
    private val contentAlpha = Animatable(1f)
    private val rowAlpha = List(STAGGERED_ROWS + 1) { Animatable(1f) }
    private val rowScale = List(STAGGERED_ROWS + 1) { Animatable(1f) }

    /**
     * What the open shell last showed beside the page tree, so the shell of the next workspace shows the same from its
     * first frame (user, 2026-12-01: animate only what changes; nothing appears late and pushes rows down).
     */
    class ShellMemory {
        var hasTypes: Boolean = false
        var hasFiles: Boolean = false
        var shareVisible: Boolean = false
        var syncIndicator: SyncIndicator? = null
        var commentsCount: Int? = null
    }

    val memory = ShellMemory()

    /** From [exit] until the next workspace's page is shown ([revealContent]). */
    var isSwitching: Boolean by androidx.compose.runtime.mutableStateOf(false)
        private set

    private var effectsSpec: AnimationSpec<Float>? = null
    private var spatialSpec: AnimationSpec<Float>? = null
    private var reducedMotion = false

    /** The window's motion scheme and reduced-motion setting (the shell binds them while composed). */
    @Composable
    internal fun Bind(reduced: Boolean) {
        val scheme = MaterialTheme.motionScheme
        val effects = scheme.fastEffectsSpec<Float>()
        val spatial = scheme.fastSpatialSpec<Float>()
        SideEffect {
            effectsSpec = effects
            spatialSpec = spatial
            reducedMotion = reduced
        }
    }

    /**
     * The old workspace's rows and page leave (fade, and scale towards the rows' start scale unless motion is
     * reduced); returns once they have. The next workspace's rows wait hidden for [enter].
     */
    suspend fun exit() {
        val effects = effectsSpec ?: return
        isSwitching = true
        coroutineScope {
            (rowAlpha + rowScale).forEach { launch { it.stop() } }
            launch { contentAlpha.animateTo(0f, effects) }
            exitProgress.snapTo(1f)
            exitProgress.animateTo(0f, effects)
        }
        rowAlpha.forEach { it.snapTo(0f) }
        rowScale.forEach { it.snapTo(if (reducedMotion) 1f else SearchMetrics.RowStartScale) }
        exitProgress.snapTo(1f)
    }

    /** The next workspace's rows enter, staggered (search's row entry), whether its database is open yet or not. */
    suspend fun enter() {
        val effects = effectsSpec ?: return
        val spatial = spatialSpec ?: return
        coroutineScope {
            for (index in 0..STAGGERED_ROWS) {
                launch {
                    if (!reducedMotion) delay(SearchMetrics.RowStaggerMillis * index)
                    launch { rowAlpha[index].animateTo(1f, effects) }
                    rowScale[index].animateTo(1f, spatial)
                }
            }
        }
    }

    /** The open workspace's page fades in (after [exit] hid the old one). */
    suspend fun revealContent() {
        try {
            val effects = effectsSpec ?: return contentAlpha.snapTo(1f)
            if (contentAlpha.value < 1f) contentAlpha.animateTo(1f, effects)
        } finally {
            isSwitching = false
        }
    }

    internal val isContentHidden: Boolean get() = contentAlpha.targetValue < 1f

    internal fun rowAlphaOf(index: Int): Float = exitProgress.value * rowAlpha[index.coerceIn(0, STAGGERED_ROWS)].value

    internal fun rowScaleOf(index: Int): Float {
        val exitScale = if (reducedMotion) 1f else SearchMetrics.RowStartScale + (1f - SearchMetrics.RowStartScale) * exitProgress.value
        return exitScale * rowScale[index.coerceIn(0, STAGGERED_ROWS)].value
    }

    internal val pageAlpha: Float get() = contentAlpha.value

    companion object {
        /** Rows after this many come with the last staggered one, so a long sidebar doesn't take ages. */
        const val STAGGERED_ROWS: Int = 12
    }
}

/** The window's [WorkspaceSwitchMotion]; null: no switch motion (previews, tests, a single workspace). */
val LocalWorkspaceSwitchMotion = compositionLocalOf<WorkspaceSwitchMotion?> { null }

/** Placeholder rows the sidebar shows while its tree is empty (a workspace opening without a cached sidebar). */
val LocalSidebarSkeletonRows = compositionLocalOf { 0 }

/** True inside [OpeningShell]: the shell shows what the last open one did beside the tree ([WorkspaceSwitchMotion.memory]). */
internal val LocalOpeningPlaceholder = compositionLocalOf { false }

/**
 * The sidebar trees of the workspaces opened in this window (their top part, [MAX_NODES] pages), so switching back
 * shows the workspace's sidebar while its database opens. In memory only: page titles never outlive the app (a
 * removed account, a hidden or lost workspace leave nothing behind on the device); a workspace not opened yet in
 * this window shows placeholder rows ([LocalSidebarSkeletonRows]).
 */
class WorkspaceSidebarCache {
    /** A workspace's sidebar as last shown: its tree (top part), pinned pages, trash and open page. */
    class Entry(
        val tree: List<io.hiki.app.sidebar.SidebarNode>,
        val pinnedPageIds: List<io.hiki.app.sidebar.PageId>,
        val trash: List<io.hiki.app.sidebar.TrashEntry>,
        val currentPageId: io.hiki.app.sidebar.PageId?,
    )

    private val entries = HashMap<String, Entry>()

    fun read(workspaceKey: String): Entry? = entries[workspaceKey]

    fun write(
        workspaceKey: String,
        tree: List<io.hiki.app.sidebar.SidebarNode>,
        pinnedPageIds: List<io.hiki.app.sidebar.PageId>,
        trash: List<io.hiki.app.sidebar.TrashEntry>,
        currentPageId: io.hiki.app.sidebar.PageId?,
    ) {
        var budget = MAX_NODES
        fun keep(nodes: List<io.hiki.app.sidebar.SidebarNode>): List<io.hiki.app.sidebar.SidebarNode> = buildList {
            for (node in nodes) {
                if (budget <= 0) break
                budget--
                add(node.copy(children = keep(node.children)))
            }
        }
        entries[workspaceKey] = Entry(keep(tree), pinnedPageIds, trash, currentPageId)
    }

    companion object {
        /** Enough for the first screens of any sidebar; the rest arrives with the database a moment later. */
        const val MAX_NODES: Int = 200
    }
}

/** How long after a switch the sync icon ignores short-lived states (user, 2026-12-01). */
internal const val SYNC_SETTLE_WINDOW_MILLIS = 3_000L

/** Within [SYNC_SETTLE_WINDOW_MILLIS] after a switch, a new sync state shows only once it has lasted this long. */
internal const val SYNC_SETTLE_HOLD_MILLIS = 1_000L

/**
 * The sync icon's state through a workspace switch: the last shell's ([WorkspaceSwitchMotion.memory]) until the new
 * session's state has lasted [SYNC_SETTLE_HOLD_MILLIS], for the first [SYNC_SETTLE_WINDOW_MILLIS] after the switch;
 * then [live] as it is. So the icon doesn't blink while the switch animates, and a state that persists (offline, an
 * error) still shows within a second. Outside a switch: [live].
 */
@Composable
internal fun rememberSwitchSettledIndicator(live: SyncIndicator?, motion: WorkspaceSwitchMotion?): SyncIndicator? {
    val held = androidx.compose.runtime.remember { motion?.memory?.syncIndicator?.takeIf { motion.isSwitching } }
    if (held == null || live == null) return live
    var shown by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(held) }
    var settling by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(true) }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        delay(SYNC_SETTLE_WINDOW_MILLIS)
        settling = false
    }
    androidx.compose.runtime.LaunchedEffect(live) {
        if (live != shown) {
            delay(SYNC_SETTLE_HOLD_MILLIS)
            shown = live
        }
    }
    return if (settling) shown else live
}

/** A sidebar row's part of the switch: the [index]th visible row (pinned first, then the tree). */
@Composable
internal fun Modifier.workspaceSwitchRow(index: Int): Modifier {
    val motion = LocalWorkspaceSwitchMotion.current ?: return this
    return graphicsLayer {
        alpha = motion.rowAlphaOf(index)
        val scale = motion.rowScaleOf(index)
        scaleX = scale
        scaleY = scale
        transformOrigin = TransformOrigin(0.5f, 0f)
    }
}

/** The page's part of the switch: it leaves with the rows and fades in once the next workspace is open. */
@Composable
internal fun Modifier.workspaceSwitchPage(): Modifier {
    val motion = LocalWorkspaceSwitchMotion.current ?: return this
    return graphicsLayer { alpha = motion.pageAlpha }
}
