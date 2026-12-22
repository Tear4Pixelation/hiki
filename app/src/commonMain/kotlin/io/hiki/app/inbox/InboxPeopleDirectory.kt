package io.hiki.app.inbox

import io.hiki.core.notifications.InboxMatching
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One person a workspace lists as a member, as the `@` menu needs it. */
data class DirectoryMember(val userId: String, val name: String, val username: String)

/**
 * The `@` menu's other people (ui-inbox.md "Search": "people with items in your inbox first, then other members"): the
 * members of the workspaces the account is in, from the existing members API (`GET /api/v1/w/{id}/members`, the same
 * list Settings → Members shows), not a new endpoint. Loaded once on the first `@` and kept for [cacheMillis], so
 * typing doesn't call the server per keystroke. Guest-only workspaces ("Shared with me") list no members. The signed-in
 * user ([selfUserId]) is left out.
 */
class InboxPeopleDirectory(
    /** The ids of the account's member workspaces (not "Shared with me"). */
    private val workspaceIds: suspend () -> List<String>,
    /** A workspace's members, or null when it can't be read now (offline, no permission). */
    private val members: suspend (workspaceId: String) -> List<DirectoryMember>?,
    private val selfUserId: () -> String?,
    private val nowMillis: () -> Long,
    private val cacheMillis: Long = 5 * 60_000L,
) {
    private val mutex = Mutex()
    private var cached: List<DirectoryMember> = emptyList()
    private var loadedAt: Long? = null

    /** Members whose name (any part) or username starts with [prefix] (folded); an empty prefix answers everyone. */
    suspend fun people(prefix: String): List<InboxPerson> {
        val everyone = load()
        val folded = InboxMatching.fold(prefix.trim())
        val self = selfUserId()
        return everyone
            .filter { it.userId != self }
            .filter { member ->
                folded.isEmpty() || InboxMatching.fold(member.username).startsWith(folded) ||
                    InboxMatching.fold(member.name).split(' ').any { part -> part.startsWith(folded) }
            }
            .sortedBy { InboxMatching.fold(it.name) }
            .map { InboxPerson(it.userId, it.name, avatarUrl = null, isAgent = false, ownerName = null) }
    }

    private suspend fun load(): List<DirectoryMember> = mutex.withLock {
        val loaded = loadedAt
        if (loaded != null && nowMillis() - loaded < cacheMillis) return cached
        val found = LinkedHashMap<String, DirectoryMember>()
        var anyRead = false
        for (workspaceId in runCatching { workspaceIds() }.getOrDefault(emptyList())) {
            val list = runCatching { members(workspaceId) }.getOrNull() ?: continue
            anyRead = true
            list.forEach { member -> if (member.userId !in found) found[member.userId] = member }
        }
        // Nothing readable (offline): keep the last list and try again next time.
        if (anyRead) {
            cached = found.values.toList()
            loadedAt = nowMillis()
        }
        cached
    }
}
