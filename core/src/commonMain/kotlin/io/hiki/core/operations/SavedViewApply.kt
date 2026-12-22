package io.hiki.core.operations

import io.hiki.core.databases.DatabaseJson
import io.hiki.core.databases.DatabaseLimits
import io.hiki.core.databases.InvalidDatabaseValue
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.parseSavedViewConfig
import io.hiki.core.databases.renderSavedViewConfig
import io.hiki.core.databases.validateView
import io.hiki.core.databases.validateViewFieldValue
import io.hiki.core.databases.viewFieldValue
import io.hiki.core.databases.viewWithField
import io.hiki.core.model.SavedView
import io.hiki.core.model.isValidUuid
import kotlinx.serialization.json.JsonElement

/**
 * Applies the saved-view kinds (docs/databases.md D11.2) to the [overlay]. Like `database.set` (D1.3): a value is
 * validated on its own first (`malformed`, the same on every replica); a `savedView.set` on a config this build can't
 * read is an accepted no-op; a write that leaves the row as it was writes nothing. Edits land on deleted saved views
 * too (the trash never rejects).
 */
internal class SavedViewChangeApplier(private val overlay: OverlayView) {
    suspend fun apply(change: Change) {
        when (change) {
            is Change.SavedViewCreate -> create(change)
            is Change.SavedViewSet -> set(change)
            is Change.SavedViewDelete -> setDeleted(change.savedViewId, deleted = true)
            is Change.SavedViewRestore -> setDeleted(change.savedViewId, deleted = false)
            else -> throw IllegalArgumentException("not a saved-view change: ${change.kind}")
        }
    }

    private suspend fun create(change: Change.SavedViewCreate) {
        requireId(change.savedViewId)
        val view = decodeView(change.view)
        val config = renderSavedViewConfig(view)
        if (config.length > DatabaseLimits.MAX_CONFIG_LENGTH) reject(RejectionReason.Malformed, "saved view longer than ${DatabaseLimits.MAX_CONFIG_LENGTH}")
        if (overlay.savedView(change.savedViewId) != null) reject(RejectionReason.AlreadyExists, "saved view ${change.savedViewId}")
        overlay.write(null, SavedView(change.savedViewId, config))
    }

    private suspend fun set(change: Change.SavedViewSet) {
        requireId(change.savedViewId)
        try {
            validateViewFieldValue(change.field, change.value)
        } catch (invalid: InvalidDatabaseValue) {
            reject(RejectionReason.Malformed, invalid.message ?: "bad saved view value")
        }
        val row = existing(change.savedViewId)
        val view = parseSavedViewConfig(row.config) ?: return
        val config = renderSavedViewConfig(viewWithField(view, change.field, change.value))
        if (config.length > DatabaseLimits.MAX_CONFIG_LENGTH) reject(RejectionReason.Malformed, "saved view longer than ${DatabaseLimits.MAX_CONFIG_LENGTH}")
        if (config == row.config) return
        overlay.write(row, row.copy(config = config))
    }

    private suspend fun setDeleted(savedViewId: SavedViewId, deleted: Boolean) {
        requireId(savedViewId)
        val row = existing(savedViewId)
        if (row.deleted == deleted) return
        overlay.write(row, row.copy(deleted = deleted))
    }

    private suspend fun existing(savedViewId: SavedViewId): SavedView =
        overlay.savedView(savedViewId) ?: reject(RejectionReason.NotFound, "saved view $savedViewId")

    private fun requireId(savedViewId: SavedViewId) {
        if (!isValidUuid(savedViewId.value)) reject(RejectionReason.Malformed, "savedViewId is not a UUID")
    }

    private fun decodeView(value: JsonElement): ViewConfig {
        val view = try {
            DatabaseJson.decodeFromJsonElement(ViewConfig.serializer(), value)
        } catch (error: IllegalArgumentException) {
            reject(RejectionReason.Malformed, "bad saved view: ${error.message?.take(200)}")
        }
        validateView(view)?.let { reject(RejectionReason.Malformed, it) }
        return view
    }
}

/** The current value of [field] of the saved view [row], canonical JSON; null when the row can't be read. */
internal fun savedViewFieldState(row: SavedView, field: io.hiki.core.databases.ViewField): FieldValue? =
    parseSavedViewConfig(row.config)?.let { FieldValue(viewFieldValue(it, field)) }

/** A field's value (null inside: a map entry that isn't there). */
internal data class FieldValue(val value: JsonElement?)
