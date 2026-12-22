package io.hiki.app.editor

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId

/**
 * The app's routes to a place on a page: `hiki:page/<pageId>?block=<blockId>` (a block's Copy link), and the Inbox's
 * `?thread=…&comment=…` / `?block=…&mention=…` (InboxController's PageTargetRequest.route). A route in page text is a
 * link; opening it opens the page, scrolls to the place and highlights it for 2 s (the Inbox's path, comments
 * InboxTargets). Never written by the app into Markdown on its own: only where the user pastes one.
 */
object PageRoutes {
    const val PREFIX = "hiki:page/"

    /** A parsed route: the page and what on it. */
    data class Route(val pageId: PageId, val blockId: BlockId? = null, val threadId: String? = null, val commentId: String? = null, val mentionId: String? = null) {
        val hasTarget: Boolean get() = blockId != null || threadId != null || commentId != null || mentionId != null
    }

    private var serial = 0L

    /**
     * Opens [route]: the page through [openPage], then its place through the Inbox's scroll-and-highlight requests
     * (InboxPageTargets; the page's comments layer scrolls to it and highlights it for 2 s).
     */
    fun open(route: Route, openPage: (PageId) -> Unit) {
        openPage(route.pageId)
        if (!route.hasTarget) return
        val target = io.hiki.core.notifications.NotificationTarget(
            threadId = route.threadId,
            commentId = route.commentId,
            blockId = route.blockId?.value,
            mentionId = route.mentionId,
        )
        io.hiki.app.inbox.InboxPageTargets.request(io.hiki.app.inbox.PageTargetRequest(workspaceId = "", pageId = route.pageId.value, target = target, serial = ++serial))
    }

    fun blockRoute(pageId: PageId, blockId: BlockId): String = "$PREFIX${pageId.value}?block=${blockId.value}"

    /** [address] as a route, or null (another address, an empty page id, unknown parameters only). */
    fun parse(address: String): Route? {
        if (!address.startsWith(PREFIX)) return null
        val rest = address.substring(PREFIX.length)
        val pageId = rest.substringBefore('?').takeIf { id -> id.isNotEmpty() && id.all { it.isLetterOrDigit() || it == '-' } } ?: return null
        val parameters = rest.substringAfter('?', "").split('&').filter { it.contains('=') }.associate { it.substringBefore('=') to it.substringAfter('=') }
        val validValue = { value: String -> value.isNotEmpty() && value.none { it.isWhitespace() || it == ')' } }
        return Route(
            pageId = PageId(pageId),
            blockId = parameters["block"]?.takeIf(validValue)?.let(::BlockId),
            threadId = parameters["thread"]?.takeIf(validValue),
            commentId = parameters["comment"]?.takeIf(validValue),
            mentionId = parameters["mention"]?.takeIf(validValue),
        )
    }
}
