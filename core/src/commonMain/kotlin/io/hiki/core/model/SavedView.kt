package io.hiki.core.model

import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.parseSavedViewConfig
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A saved view (docs/databases.md D11.1): a shared, named [ViewConfig] that database blocks show through
 * `ViewSlot.Saved`, with `this` bound to each block's page. The sixth synced row kind; soft-deleted, never removed.
 *
 * [config] is the view's **canonical JSON** (the same strict codec as a database block's views, D1), kept as text like
 * a block's text: a config a newer Hiki wrote with fields this build doesn't know stays unreadable ([view] null,
 * "Update Hiki") and is never rewritten, so nothing is dropped (proposed 51, applied to saved views). Its name is the
 * view's name.
 */
@Serializable
@SerialName("savedView")
data class SavedView(
    val id: SavedViewId,
    val config: String,
    override val deleted: Boolean = false,
) : Row {
    override val entityKind: EntityKind get() = EntityKind.SavedView
    override val entityId: String get() = id.value

    /** The view, or null when this build can't read [config]. */
    val view: ViewConfig? get() = parseSavedViewConfig(config)
}
