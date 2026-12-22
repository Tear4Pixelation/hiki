package io.hiki.core.access

import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.operations.Change
import io.hiki.core.operations.FootprintView
import io.hiki.core.operations.Need
import kotlin.time.Instant

/*
 * Offline editing is first-class (the user, 2026-11-16): the device decides locally with its replica of the grants
 * (AccessPolicy with AccessBasis.replica), never waits for an online check, and the server judges each operation on
 * reconnect (A19, A21). When the server refuses an offline change because access changed meanwhile, these functions
 * say why, in a form the UI can explain ("You lost edit access to Plan at 14:02 while you were offline").
 */

/** Why the server refused one of the user's changes. */
enum class RefusedChangeCause {
    /** The page (or type) is no longer visible to the user: removed from the share, link revoked, moved away. */
    AccessLost,

    /** Still visible, but view-only now. */
    BecameViewOnly,

    /** The user can no longer edit the type's definition (schema right or type grant removed). */
    SchemaRightLost,

    /** A workspace right is gone (role lowered, removed from the workspace). */
    WorkspaceRightLost,

    /** Something the change names no longer exists (purged), or never did. */
    ItemMissing,

    /** Refused, but the local replica can't tell which need failed yet (it hasn't received the access change). */
    Unknown,
}

/**
 * A refused change, explained: what it needed, what the user had when they made it and has now, and when access
 * changed. Every field is about the user's own access to things their device already held, so it reveals nothing
 * new.
 */
data class RefusedChangeExplanation(
    val cause: RefusedChangeCause,
    /** The page the failing need is about, if it is a page need. */
    val pageId: PageId? = null,
    /** The type the failing need is about, if it is a schema need. */
    val typeId: TypeId? = null,
    /** The level on [pageId] when the change was made (from the policy it was queued under), if known. */
    val levelWhenMade: AccessLevel? = null,
    /** The level on [pageId] now, as far as the device knows. */
    val levelNow: AccessLevel? = null,
    /** When the access change took effect, if the server said (the access change's time from the feed). */
    val changedAt: Instant? = null,
    /** The need that failed, for logs; never shown verbatim. */
    val need: Need? = null,
)

/**
 * Why the server refused [change] (an offline edit, typically): evaluates its footprint against [now] (the device's
 * policy after it caught up with the server) and, for comparison, [whenMade] (the policy it was queued under, if the
 * device kept it). The first need that [now] fails decides the cause. If [now] meets every need (the device hasn't
 * received the access change yet), the [serverRefusal] decides: NotFound reads as [RefusedChangeCause.AccessLost],
 * ReadOnly as [RefusedChangeCause.BecameViewOnly], with no page named.
 *
 * Example (the app's rejected-changes sheet, A21):
 * ```
 * val why = explainRefusedChange(change, localView, Refusal.ReadOnly, whenMade = queuedPolicy, now = currentPolicy, changedAt = feed.accessChangedAt)
 * when (why.cause) {
 *     RefusedChangeCause.BecameViewOnly -> "“${title(why.pageId)}” became view-only at ${why.changedAt}; your text is kept."
 *     RefusedChangeCause.AccessLost -> "You no longer have access to “${title(why.pageId)}”."
 *     …
 * }
 * ```
 */
suspend fun explainRefusedChange(
    change: Change,
    view: FootprintView,
    serverRefusal: Refusal,
    whenMade: AccessPolicy?,
    now: AccessPolicy,
    changedAt: Instant? = null,
): RefusedChangeExplanation {
    val footprint = change.footprint(view)
    for (need in footprint.needs) {
        val verdict = now.check(need) as? NeedVerdict.Unmet ?: continue
        return when (need) {
            is Need.Page -> RefusedChangeExplanation(
                cause = if (verdict.refusal == Refusal.ReadOnly) RefusedChangeCause.BecameViewOnly else RefusedChangeCause.AccessLost,
                pageId = need.pageId,
                levelWhenMade = whenMade?.level(need.pageId),
                levelNow = now.level(need.pageId),
                changedAt = changedAt,
                need = need,
            )
            // Property values became read-only (or hidden) for a principal without workspace access (A16, 2026-11-21),
            // or a page's types or own properties, which only members change: the page reads as view-only for values.
            is Need.PageValues, is Need.PageShape -> {
                val pageId = if (need is Need.PageValues) need.pageId else (need as Need.PageShape).pageId
                RefusedChangeExplanation(
                    cause = if (verdict.refusal == Refusal.ReadOnly) RefusedChangeCause.BecameViewOnly else RefusedChangeCause.AccessLost,
                    pageId = pageId,
                    levelWhenMade = whenMade?.level(pageId),
                    levelNow = now.level(pageId),
                    changedAt = changedAt,
                    need = need,
                )
            }
            is Need.Schema -> RefusedChangeExplanation(
                cause = if (verdict.refusal == Refusal.ReadOnly) RefusedChangeCause.SchemaRightLost else RefusedChangeCause.AccessLost,
                typeId = need.typeId,
                changedAt = changedAt,
                need = need,
            )
            is Need.Workspace -> RefusedChangeExplanation(RefusedChangeCause.WorkspaceRightLost, changedAt = changedAt, need = need)
            is Need.SavedView -> RefusedChangeExplanation(RefusedChangeCause.AccessLost, changedAt = changedAt, need = need)
            // After a purge (M8.3, A21) the device no longer holds what it lost access to: it reads as missing here.
            // The server's notFound can't say which it was (hidden and missing read the same, A23), so a missing row the
            // server refused as notFound is explained as lost access, the common case; otherwise it is missing.
            is Need.Missing -> RefusedChangeExplanation(
                if (serverRefusal == Refusal.NotFound) RefusedChangeCause.AccessLost else RefusedChangeCause.ItemMissing,
                changedAt = changedAt,
                need = need,
            )
            Need.SystemOnly -> RefusedChangeExplanation(RefusedChangeCause.Unknown, need = need)
            // Comments (docs/comments.md §5): not yours to change, an agent resolving, or an open thread's delete.
            is Need.Author, Need.Person, is Need.AnyOf -> RefusedChangeExplanation(RefusedChangeCause.Unknown, changedAt = changedAt, need = need)
        }
    }
    val cause = when (serverRefusal) {
        Refusal.NotFound -> RefusedChangeCause.AccessLost
        Refusal.ReadOnly -> RefusedChangeCause.BecameViewOnly
        Refusal.SystemOnly, Refusal.Invalid -> RefusedChangeCause.Unknown
    }
    return RefusedChangeExplanation(cause, changedAt = changedAt)
}
