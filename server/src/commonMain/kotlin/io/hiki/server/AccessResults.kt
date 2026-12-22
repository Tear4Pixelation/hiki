package io.hiki.server

import io.hiki.core.access.CommandRefusalReason
import io.hiki.core.access.Refusal
import io.hiki.core.sync.FeedVisibility
import io.hiki.core.sync.feedVisibility
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The answer to [SyncService.applyAccessCommand] (docs/accounts.md A13): it took effect, or it was refused with the
 * reason the share dialog explains ([CommandRefusalReason]). A command about a page or type the actor can't see is
 * always [CommandRefusalReason.NotVisible] (read as "not found"), so a refusal never confirms that something hidden
 * exists.
 */
sealed interface AccessCommandResult {
    data object Applied : AccessCommandResult

    data class Refused(val reason: CommandRefusalReason) : AccessCommandResult {
        /** How the JSON API answers it (`notFound`, `readOnly`, `invalid`). */
        val refusal: Refusal get() = reason.refusal
    }
}

/**
 * [FeedVisibility] per principal for the newest access snapshot, computed once per (snapshot tree, principal) and
 * shared by feeds, push answers and notifications. The cache holds one tree at a time: a new snapshot tree replaces it
 * (commits that change nothing resolution reads keep the tree, so the cache survives them).
 */
@OptIn(ExperimentalAtomicApi::class)
internal class VisibilityCache(private val principals: PrincipalDirectory) {
    private class Entry(val tree: AccessIndex?, val visibilities: Map<String, FeedVisibility>)

    private val current = AtomicReference(Entry(null, emptyMap()))

    fun visibilityOf(snapshot: AccessSnapshot, principalKey: String): FeedVisibility {
        val cached = current.load()
        if (cached.tree === snapshot.tree) cached.visibilities[principalKey]?.let { return it }
        val tree = snapshot.tree
        val visibility = feedVisibility(principals.factsOf(principalKey, tree.access, tree.settings), tree, principals.hiddenPagesOf(principalKey))
        while (true) {
            val entry = current.load()
            val next = if (entry.tree === tree) Entry(tree, entry.visibilities + (principalKey to visibility)) else Entry(tree, mapOf(principalKey to visibility))
            if (current.compareAndSet(entry, next)) break
        }
        return visibility
    }
}
