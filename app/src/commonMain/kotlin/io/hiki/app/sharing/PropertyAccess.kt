package io.hiki.app.sharing

import io.hiki.core.access.AccessLevel
import io.hiki.core.access.PropertyAccess
import io.hiki.core.accounts.LinkSummary
import io.hiki.core.accounts.ShareSubjectRow
import io.hiki.core.accounts.SubjectKinds

/*
 * Property access for subjects without workspace access to the page (ui-share.md §1.10, approved 2026-11-21,
 * Protiki/property-access/): guests, link holders and organization members outside the workspace get "Can view
 * properties" / "Can edit properties" per share, in the level menu's Properties panel. Workspace members: as before.
 *
 * Wire (accounts.md A16): every row and link carries `propertyAccess` (`hidden` | `read` | `edit`, core
 * [PropertyAccess]; the stored value or the subject's default, resolved by the server), rows `outsideWorkspace` and
 * `fromOrganization`; setting it is the level call with `propertyAccess` added.
 */

/**
 * User decision pending (2026-11-21): whether groups and "Everyone in <organization>" rows without a workspace role get
 * the Properties panel too (the server marks them `outsideWorkspace`). Flip to false to keep it to people and links.
 */
const val PROPERTY_PANEL_FOR_GROUPS: Boolean = true

/** Can view properties. */
val PropertyAccess.canView: Boolean get() = this != PropertyAccess.Hidden

/** Can edit properties (only means something with Can edit). */
val PropertyAccess.canEdit: Boolean get() = this == PropertyAccess.Edit

/** From the two checkboxes: view off is Hidden whatever edit says. */
fun propertyAccessOf(canView: Boolean, canEdit: Boolean): PropertyAccess = when {
    !canView -> PropertyAccess.Hidden
    canEdit -> PropertyAccess.Edit
    else -> PropertyAccess.Read
}

/** The link editor's Properties dropdown: "Can edit", "Can view", "Hidden". */
fun propertyAccessLabel(access: PropertyAccess): String = when (access) {
    PropertyAccess.Edit -> "Can edit"
    PropertyAccess.Read -> "Can view"
    PropertyAccess.Hidden -> "Hidden"
}

/** A row's property access as the dialog shows it; Read when the row carries none. */
val ShareSubjectRow.shownPropertyAccess: PropertyAccess get() = PropertyAccess.ofWire(propertyAccess) ?: PropertyAccess.Read

/** Whether [this] row gets the Properties panel and its restriction text: the server's `outsideWorkspace`. */
val ShareSubjectRow.hasPropertyPanel: Boolean
    get() = outsideWorkspace && (subject.kind == SubjectKinds.USER || PROPERTY_PANEL_FOR_GROUPS)

/** A link's property access here: on a subpage the entry that applies here, else its own. */
val LinkSummary.shownPropertyAccess: PropertyAccess get() = PropertyAccess.ofWire(propertyAccessHere ?: propertyAccess) ?: PropertyAccess.Read

/** What a share leaves out of properties at a level: nothing (Full, No access, all allowed), hidden, or read-only. */
enum class PropertyRestriction { None, Hidden, ReadOnly }

fun propertyRestriction(level: AccessLevel, access: PropertyAccess): PropertyRestriction = when {
    level == AccessLevel.Full || level == AccessLevel.None -> PropertyRestriction.None
    !access.canView -> PropertyRestriction.Hidden
    level == AccessLevel.Edit && !access.canEdit -> PropertyRestriction.ReadOnly
    else -> PropertyRestriction.None
}

/** A row's supporting-line part: "Properties hidden", "Properties read-only", or null. */
fun propertyRestrictionText(level: AccessLevel, access: PropertyAccess): String? = when (propertyRestriction(level, access)) {
    PropertyRestriction.None -> null
    PropertyRestriction.Hidden -> "Properties hidden"
    PropertyRestriction.ReadOnly -> "Properties read-only"
}

/** The level with its restriction, for the picker's level button and snackbars: "Can edit, properties read-only". */
fun accessSummary(level: AccessLevel, access: PropertyAccess?): String {
    val restriction = access?.let { propertyRestrictionText(level, it) }
    return if (restriction == null) levelLabel(level) else "${levelLabel(level)}, ${restriction.lowercase()}"
}

/**
 * The picker's defaults for a new share (decided; the server resolves the same ones for stored entries without a
 * value): guests view only, organization members outside the workspace edit.
 */
object PropertyAccessDefaults {
    val guest: PropertyAccess = PropertyAccess.Read
    val orgMember: PropertyAccess = PropertyAccess.Edit
}
