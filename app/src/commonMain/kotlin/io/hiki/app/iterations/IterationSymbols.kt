package io.hiki.app.iterations

import androidx.compose.ui.graphics.vector.ImageVector
import io.hiki.app.icons.FontSymbols

/** The Iterations UI's Material Symbols (Rounded, 20 dp; docs/ui-iterations.md). */
internal object IterationSymbols {
    val History: ImageVector get() = FontSymbols.History
    val Commit: ImageVector get() = FontSymbols.Commit
    val Compare: ImageVector get() = FontSymbols.Compare
    val Difference: ImageVector get() = FontSymbols.Difference
    val Restore: ImageVector get() = FontSymbols.SettingsBackupRestore
    val Now: ImageVector get() = FontSymbols.EditNote
    val Waiting: ImageVector get() = FontSymbols.Schedule
    val Agent: ImageVector get() = FontSymbols.SmartToy
    val Published: ImageVector get() = FontSymbols.Public
    val CloudOff: ImageVector get() = FontSymbols.CloudOff
    val CloudDone: ImageVector get() = FontSymbols.CloudDone
    val Info: ImageVector get() = FontSymbols.Info
    val UnfoldMore: ImageVector get() = FontSymbols.UnfoldMore
    val ArrowBack: ImageVector get() = FontSymbols.ArrowBack
    val ArrowForward: ImageVector get() = FontSymbols.ArrowForward
    val MoreVert: ImageVector get() = FontSymbols.MoreVert
    val Close: ImageVector get() = FontSymbols.Close
    val ContentCopy: ImageVector get() = FontSymbols.ContentCopy
    val Edit: ImageVector get() = FontSymbols.Edit
    val Delete: ImageVector get() = FontSymbols.Delete
    val Keep: ImageVector get() = FontSymbols.BookmarkAdd
    val Unkeep: ImageVector get() = FontSymbols.BookmarkRemove
    val Open: ImageVector get() = FontSymbols.Visibility
    val OpenRow: ImageVector get() = FontSymbols.OpenInNew
    val Table: ImageVector get() = FontSymbols.Table
    val Tune: ImageVector get() = FontSymbols.Tune
    val Error: ImageVector get() = FontSymbols.ErrorOutline

    // Property and column kinds.
    val KindText: ImageVector get() = FontSymbols.Notes
    val KindSelect: ImageVector get() = FontSymbols.ArrowDropDownCircle
    val KindPerson: ImageVector get() = FontSymbols.Person
    val KindDate: ImageVector get() = FontSymbols.CalendarToday
    val KindNumber: ImageVector get() = FontSymbols.Tag
    val KindCheckbox: ImageVector get() = FontSymbols.CheckBox
    val KindFormula: ImageVector get() = FontSymbols.Function
    val KindRelation: ImageVector get() = FontSymbols.NorthEast
    val KindLink: ImageVector get() = FontSymbols.Link

    /** The glyph of a property's kind name at that time ("text", "select", "date", "formula", …). */
    fun kind(name: String): ImageVector = when (name.lowercase()) {
        "select", "multiselect", "multi_select", "status", "tags" -> KindSelect
        "person", "people", "user", "created_by", "edited_by" -> KindPerson
        "date", "datetime", "created", "edited", "created_time", "edited_time" -> KindDate
        "number", "integer", "decimal" -> KindNumber
        "checkbox", "boolean" -> KindCheckbox
        "formula", "rollup" -> KindFormula
        "relation", "page" -> KindRelation
        "url", "link", "email" -> KindLink
        else -> KindText
    }
}
