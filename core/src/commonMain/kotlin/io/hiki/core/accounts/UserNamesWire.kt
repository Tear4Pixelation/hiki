package io.hiki.core.accounts

import kotlinx.serialization.Serializable

/**
 * `GET /api/v1/w/{id}/names?ids=<id>,<id>…` (guest-accounts.md §8, the app gap): the shown names of people who wrote
 * something the caller can see in the workspace (comment authors, resolvers, reactors, people @mentioned in them) but who aren't in its members
 * list: guests, people since removed, deleted accounts ("Name (deleted)", or "Former user" after Also erase the name).
 * At most [MAX_IDS] ids; ids the caller has no reason to know are left out (no directory by id). Proposed by the UI
 * branch; until the server answers it, the app falls back to the members list and "Someone".
 */
@Serializable
data class UserNamesResponse(val names: Map<String, String> = emptyMap()) {
    companion object {
        const val MAX_IDS: Int = 100
    }
}
