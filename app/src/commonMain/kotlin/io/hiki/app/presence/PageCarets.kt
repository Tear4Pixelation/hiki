package io.hiki.app.presence

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import io.hiki.core.sync.SocketCaret
import kotlin.time.TimeSource

/** The clock of [RemoteCaret.lastMovedAt] / [RemoteCaret.lastTypedAt]: monotonic milliseconds on this device. */
object CaretClock {
    private val origin = TimeSource.Monotonic.markNow()

    fun nowMillis(): Long = origin.elapsedNow().inWholeMilliseconds
}

/** A request to bring a person's cursor into view and spotlight it ([PageCarets.goTo]). */
data class GoToCursor(val viewerId: String, val serial: Long)

/** A spotlit caret: [viewerId]'s, from [startedAt] ([CaretClock]) for [SPOTLIGHT_MILLIS]. */
data class CaretSpotlight(val viewerId: String, val startedAt: Long) {
    fun isOn(now: Long): Boolean = now - startedAt < SPOTLIGHT_MILLIS

    companion object {
        /** A go-to's spotlight lasts 2 s (ui-rtc-carets.md "The list"). */
        const val SPOTLIGHT_MILLIS: Long = 2_000
    }
}

/**
 * What the shell, the facepile and the editor share about carets on the open page (RTC R4, ui-rtc-carets.md): the
 * carets to draw (joined with presence), the face hovered in the facepile, a go-to request from the list, where each
 * person is (for the list's sublines, from the editor), and where the user's own caret goes ([reportLocal]).
 */
@Stable
class PageCarets {
    /** Others' carets on the page, with their people (the shell sets them). */
    var carets: List<ShownCaret> by mutableStateOf(emptyList())

    /** The presence id of the face hovered in the facepile (desktop): its caret is spotlit while hovered. */
    var hoveredViewer: String? by mutableStateOf(null)

    /** The list's "go to their cursor": the editor scrolls there and spotlights it. */
    var goTo: GoToCursor? by mutableStateOf(null)
        private set

    /** A go-to's spotlight (2 s), set by the editor once it scrolled. */
    var spotlight: CaretSpotlight? by mutableStateOf(null)

    /** Where each person's caret is, by presence id (the editor sets it; the list's sublines read it). */
    var places: Map<String, CaretPlace> by mutableStateOf(emptyMap())

    /** The clock of the carets' receive times ([CaretClock]; tests fix it). */
    var clock: () -> Long = CaretClock::nowMillis

    /** Sends the user's own caret (the shell sets it: only while announced; null clears it). */
    var reportLocal: (SocketCaret?) -> Unit = {}

    private var serial = 0L

    fun requestGoTo(viewerId: String) {
        goTo = GoToCursor(viewerId, ++serial)
    }

    fun goToHandled(request: GoToCursor) {
        if (goTo == request) goTo = null
    }

    /** The caret of [viewerId] the list goes to: their most recently active session. */
    fun caretOf(viewerId: String): ShownCaret? =
        carets.filter { it.person.viewerId == viewerId }.maxByOrNull { maxOf(it.caret.lastMovedAt, it.caret.lastTypedAt ?: Long.MIN_VALUE) }
}

/** The open page's [PageCarets] (null: no RTC presence, e.g. a local workspace or a type description). */
val LocalPageCarets = staticCompositionLocalOf<PageCarets?> { null }
