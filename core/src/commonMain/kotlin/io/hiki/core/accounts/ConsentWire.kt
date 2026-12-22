package io.hiki.core.accounts

import kotlinx.serialization.Serializable

/*
 * The user's own consent state (docs/accounts.md §7a GR5; ui-groups.md §5): what they hid and what they have seen.
 * Kept per user in `accounts.db`, never workspace content, never audited, never shown to anyone else.
 *
 * | Route | Answers |
 * |---|---|
 * | `GET /api/v1/me/hidden` | [HiddenResponse] |
 * | `PUT`/`DELETE /api/v1/me/hidden/workspaces/{workspaceId}` | [HiddenResponse] (hide, show) |
 * | `PUT`/`DELETE /api/v1/me/hidden/pages/{workspaceId}/{pageId}` | [HiddenResponse] (pages where the user is a guest only) |
 * | `POST /api/v1/me/seen/workspaces/{workspaceId}`, `POST /api/v1/me/seen/pages/{workspaceId}/{pageId}` | `{applied}` |
 *
 * Each change raises [HiddenResponse.version] and sends `{"me":{"hiddenChanged":<version>}}` to the user's sockets.
 */

/** A workspace the user hid ("Hidden by you" in Browse workspaces). [name] is null if the user no longer reaches it. */
@Serializable
data class HiddenWorkspace(val workspaceId: String, val name: String? = null, val hiddenAt: Long)

/** A page the user hid from Shared with me. */
@Serializable
data class HiddenPage(val workspaceId: String, val pageId: String, val hiddenAt: Long)

/** `GET /api/v1/me/hidden`: the user's hidden workspaces and pages, with the set's [version]. */
@Serializable
data class HiddenResponse(
    val workspaces: List<HiddenWorkspace> = emptyList(),
    val pages: List<HiddenPage> = emptyList(),
    val version: Long = 0,
)

/** Refusal reasons of the consent routes. */
object ConsentRefusals {
    /** Your own personal workspace can't be hidden (ui-groups.md §5.2). */
    const val OWN_WORKSPACE: String = "ownWorkspace"

    /** Only pages where you're a guest can be hidden (members find them in their tree, §5.4). */
    const val NOT_A_GUEST_PAGE: String = "notAGuestPage"
}
