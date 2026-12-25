package io.hiki.app.types

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Dp
import io.hiki.app.ui.snackbar.HikiSnackbars
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId
import kotlinx.coroutines.launch

/** What the content area shows: the open page, the Types overview, a type's screen (hiki/docs/ui-types.md) or Files (ui-files.md). */
sealed interface ContentDestination {
    data object Page : ContentDestination

    data object TypesOverview : ContentDestination

    /** The workspace's files (docs/ui-files.md). */
    data object Files : ContentDestination

    /**
     * [focusName]: a new type, opened with the caret in its empty name. [openProperty]: opened with that property
     * expanded (a page row's "Edit type", the formula popover's "Edit in type …").
     */
    data class Type(val typeId: TypeId, val focusName: Boolean = false, val openProperty: PropertyId? = null) : ContentDestination
}

/** Where the content area is; opening a page (sidebar, search, a link) goes back to [ContentDestination.Page]. */
@Stable
class TypeNavigation {
    var destination: ContentDestination by mutableStateOf(ContentDestination.Page)
        private set

    /** Something else than a page is open (the overview, a type's screen, Files): no page row is selected. */
    val showsTypes: Boolean get() = destination != ContentDestination.Page

    val showsFiles: Boolean get() = destination == ContentDestination.Files

    fun showFiles() {
        destination = ContentDestination.Files
    }

    fun showOverview() {
        destination = ContentDestination.TypesOverview
    }

    fun showType(typeId: TypeId, focusName: Boolean = false, openProperty: PropertyId? = null) {
        destination = ContentDestination.Type(typeId, focusName, openProperty)
    }

    fun showPage() {
        destination = ContentDestination.Page
    }
}

private const val FILES_TITLE = "Files"

/** One part of the breadcrumbs; [onClick] makes it a link ("Types" on a type's screen). */
data class Breadcrumb(val label: String, val onClick: (() -> Unit)? = null)

/** The breadcrumbs of the types' destinations: `Types` on the overview, `Types / Book` on a type's screen. */
fun typeBreadcrumbs(destination: ContentDestination, editing: TypeEditing, navigation: TypeNavigation): List<Breadcrumb> = when (destination) {
    ContentDestination.Page -> emptyList()
    ContentDestination.TypesOverview -> listOf(Breadcrumb(TypeTexts.OVERVIEW_TITLE))
    ContentDestination.Files -> listOf(Breadcrumb(FILES_TITLE))
    is ContentDestination.Type -> listOf(
        Breadcrumb(TypeTexts.OVERVIEW_TITLE, onClick = navigation::showOverview),
        Breadcrumb(editing.registry?.type(destination.typeId)?.name.orEmpty()),
    )
}

/** The title of the compact top app bar: "Types" or the type's name. */
fun typeScreenTitle(destination: ContentDestination, editing: TypeEditing): String? = when (destination) {
    ContentDestination.Page -> null
    ContentDestination.TypesOverview -> TypeTexts.OVERVIEW_TITLE
    ContentDestination.Files -> FILES_TITLE
    is ContentDestination.Type -> editing.registry?.type(destination.typeId)?.name
}

/** Creates a type with its fallback name and opens its screen with the caret in the empty name. */
fun TypeEditing.createAndOpen(navigation: TypeNavigation, scope: kotlinx.coroutines.CoroutineScope) {
    scope.launch { createType()?.let { navigation.showType(it, focusName = true) } }
}

/**
 * The overview or a type's screen in the content area. [header] draws the breadcrumbs above the title where the shell
 * has no top bar for them (compact windows).
 */
@Composable
internal fun TypesContent(
    editing: TypeEditing,
    navigation: TypeNavigation,
    onOpenPage: (PageId) -> Unit,
    horizontalPadding: Dp,
    topPadding: Dp,
    compact: Boolean,
    touch: Boolean,
    /** The description's block editor (T1); null: no session, the description is a read-only placeholder. */
    description: TypeDescriptionHost? = null,
    header: @Composable () -> Unit = {},
) {
    val coroutineScope = rememberCoroutineScope()
    when (val destination = navigation.destination) {
        // Files is drawn by the shell (FilesPage).
        ContentDestination.Page, ContentDestination.Files -> Unit
        ContentDestination.TypesOverview -> TypesOverview(
            editing = editing,
            onOpenType = { navigation.showType(it) },
            onNewType = { editing.createAndOpen(navigation, coroutineScope) },
            horizontalPadding = horizontalPadding,
            topPadding = topPadding,
            compact = compact,
            header = header,
        )
        is ContentDestination.Type -> key(destination.typeId) {
            val screenScope = rememberCoroutineScope()
            val state = remember { editing.screen(destination.typeId, screenScope) }
            LaunchedEffect(destination) { destination.openProperty?.let { state.openPropertyId = it } }
            TypeScreen(
                state = state,
                focusName = destination.focusName,
                onOpenPage = onOpenPage,
                onOpenType = { navigation.showType(it) },
                onGone = navigation::showOverview,
                horizontalPadding = horizontalPadding,
                topPadding = topPadding,
                compact = compact,
                touch = touch,
                description = description,
                header = header,
            )
        }
    }
}

/** Shows the type editor's snackbars through the shell's one host; Undo goes through the shell's history handling. */
@Composable
fun TypeMessages(editing: TypeEditing, snackbars: HikiSnackbars) {
    val coroutineScope = rememberCoroutineScope()
    LaunchedEffect(editing, snackbars) {
        editing.messages.collect { message ->
            // Each in its own coroutine: a newer message replaces the one on screen instead of waiting for it.
            coroutineScope.launch {
                val undo = message.undo
                val acted = snackbars.show(message.text, if (undo != null) "Undo" else null)
                if (acted && undo != null) snackbars.runHistoryStep { editing.undo(undo) }
            }
        }
    }
}
