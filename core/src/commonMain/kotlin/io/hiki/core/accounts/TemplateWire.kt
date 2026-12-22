package io.hiki.core.accounts

import kotlinx.serialization.Serializable

/*
 * JSON wire types of importing a type template (docs/accounts.md A26 "Its definition as a template", ui-share.md §2):
 * the recipient picks one of their workspaces where they may create types, and the server copies the template there as
 * ordinary operations with new ids, authorized like any of their pushes. Refusals are `notFound` (404: an unknown,
 * revoked or unusable link, a target the caller can't see) or [AccessRefusalBody] `readOnly` + `needsSchemaEdit` (403:
 * a target they see but may not create types in).
 */

/** One workspace a template may be added to: the caller may create types there (role Admin, or Editor where allowed). */
@Serializable
data class TemplateTarget(
    val workspaceId: String,
    val name: String,
    /** The caller's personal workspace. */
    val personal: Boolean = false,
    val organizationName: String? = null,
)

/** `GET /api/v1/templates/targets`: the caller's workspaces where they may create types, by name. */
@Serializable
data class TemplateTargetsResponse(val targets: List<TemplateTarget>)

/**
 * `POST /api/v1/templates/{linkId}/import` (a template link the caller holds) or, from the type share dialog,
 * `POST /api/v1/w/{id}/types/{typeId}/template/import` (workspace Admins, with the dialog's [options]).
 */
@Serializable
data class TemplateImportRequest(
    val workspaceId: String,
    /** The share dialog's choices (only `dependencies` is used today); ignored for a link, which carries its own. */
    val options: TemplateOptions? = null,
)

/** A type the import created: its new id and the name it got ("Book 2" when "Book" existed). */
@Serializable
data class ImportedType(val typeId: String, val name: String)

/** The answer of an import: where it went and the new types, the shared type first. */
@Serializable
data class TemplateImportResponse(
    val workspaceId: String,
    val workspaceName: String,
    val types: List<ImportedType>,
    /** Saved views created with the types (self-contained ones only). */
    val savedViews: Int = 0,
    /** Saved views of the type left out: they use other types, or the target doesn't allow creating saved views. */
    val savedViewsLeftOut: Int = 0,
    /** Whether the type's description page was copied. */
    val description: Boolean = false,
)

/**
 * `GET /api/v1/templates/{linkId}/preview`: what a template link holds, for the import screen. Names and counts only,
 * never ids of the source workspace.
 */
@Serializable
data class TemplatePreviewResponse(
    val types: List<TemplatePreviewType>,
    /** Properties left out because they use types outside the template. */
    val omittedProperties: Int = 0,
    /** Saved views that come with it (self-contained), by name. */
    val savedViews: List<String> = emptyList(),
    /** Saved views of the type left out because they use other types. */
    val omittedSavedViews: Int = 0,
    /** Whether the type's description page comes with it. */
    val description: Boolean = false,
)

/** One type of a template preview. */
@Serializable
data class TemplatePreviewType(val name: String, val icon: String? = null, val propertyCount: Int, val formulaCount: Int)

/** Reasons of template import refusals (with `readOnly`). */
object TemplateRefusals {
    /** The target workspace exists for the caller but they may not create types there. */
    const val NEEDS_SCHEMA_EDIT: String = "needsSchemaEdit"
}
