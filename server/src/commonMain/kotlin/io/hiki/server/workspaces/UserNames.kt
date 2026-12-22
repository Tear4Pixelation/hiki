package io.hiki.server.workspaces

import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.accounts.UserNamesResponse
import io.hiki.core.model.isValidUuid
import io.hiki.core.sync.FeedScopeKind
import io.hiki.server.LocalPrincipals
import io.hiki.server.accounts.Accounts
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * `GET /api/v1/w/{id}/names?ids=…` (guest-accounts.md §8, the app gap "Someone"): the shown names
 * ([io.hiki.server.accounts.ShownNames]: "Name (deleted)", "Former user" once erased) of people the caller has a reason
 * to know **in this workspace**. Never a directory by id (security review A6): an id is answered only if it is
 *
 * - a person in a **structured** field of a comment or thread on a page the caller can view: author, thread creator,
 *   resolver, deleter, reactor (never ids written in a comment's text, which anyone who may comment could forge);
 * - for **members** of the workspace (who see its members list anyway): a member, a person with a page share here, or the
 *   author of edits here (`devices.author_id`);
 * - the caller.
 *
 * Everything else is left out, exactly like an unknown id. Names only: no usernames. At most [UserNamesResponse.MAX_IDS] ids.
 */
internal class UserNames(private val accounts: Accounts) {
    suspend fun namesFor(open: OpenWorkspace, principalKey: String, requested: List<String>): UserNamesResponse {
        val ids = requested.filter(::isValidUuid).distinct().take(UserNamesResponse.MAX_IDS).toSet()
        if (ids.isEmpty()) return UserNamesResponse()
        val visibility = open.service.visibilityOf(principalKey)
        val visiblePages = visibility.levels.keys.filter { it.kind == FeedScopeKind.Page }.mapTo(HashSet()) { it.id }
        val related = HashSet<String>()
        Workspaces.userIdOf(principalKey)?.let { related += it.value }
        // Comment and thread people on visible pages, from structured fields only.
        val rows = open.service.runOnReader { executor ->
            executor.queryBlocking("SELECT page_id, data FROM comments UNION ALL SELECT page_id, data FROM comment_threads") { it.text(0) to it.text(1) }
        }
        for ((pageId, data) in rows) {
            if (pageId !in visiblePages) continue
            val element = runCatching { Json.parseToJsonElement(data) }.getOrNull() ?: continue
            collectPeople(element, related)
        }
        if (visibility.role != null) {
            val access = open.service.accessSnapshot.tree.access
            access.members.keys.forEach { related += it.value }
            access.entries.values.forEach { perPage -> perPage.keys.forEach { subject -> (subject as? Subject.User)?.let { related += it.userId.value } } }
            val authors = open.service.runOnReader { executor ->
                executor.queryBlocking("SELECT DISTINCT author_id FROM devices WHERE author_id IS NOT NULL") { it.text(0) }
            }
            authors.forEach { key -> if (key.startsWith(LocalPrincipals.USER_PREFIX)) related += key.removePrefix(LocalPrincipals.USER_PREFIX) }
        }
        val names = LinkedHashMap<String, String>()
        for (id in ids) {
            if (id !in related) continue
            val user = accounts.user(UserId(id))?.takeIf { !it.isAdminAccount } ?: continue
            names[id] = user.shownName
        }
        return UserNamesResponse(names)
    }

    /** User ids in a comment row's structured fields: `userId` / `ownerUserId` of author refs, reactions' `userIds`. */
    private fun collectPeople(element: JsonElement, into: MutableSet<String>) {
        when (element) {
            is JsonObject -> for ((key, value) in element) {
                when {
                    key == BODY -> Unit
                    (key == "userId" || key == "ownerUserId") && value is JsonPrimitive && value.isString -> into += value.content
                    key == "userIds" && value is JsonArray -> value.forEach { if (it is JsonPrimitive && it.isString) into += it.content }
                    else -> collectPeople(value, into)
                }
            }
            is JsonArray -> element.forEach { collectPeople(it, into) }
            else -> Unit
        }
    }

    private companion object {
        /** A comment's Markdown: free text, so ids in it (mentions) never count. */
        const val BODY = "body"
    }
}
