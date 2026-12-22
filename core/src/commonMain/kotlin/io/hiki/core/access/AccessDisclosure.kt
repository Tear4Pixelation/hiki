package io.hiki.core.access

/**
 * The switches for product questions the user hasn't confirmed yet (docs/accounts.md gaps G22–G25 and M8.3's own
 * choices). Each is set to the variant that **reveals less** (the user's top rule: a client never receives data it
 * shouldn't be able to view); flipping one is a one-line change here, and the tests named in each KDoc say what moves.
 *
 * They are `const`: there is one answer per build, the server and every client agree on it, and nothing at runtime can
 * widen what is disclosed.
 */
object AccessDisclosure {
    /**
     * **G22.** Whether a guest's schema closure (A16) includes the types of live embedded instances among the values of
     * pages they can see (an own value `instance(U)` on a visible page), in addition to closure rule 4 (types named by
     * the value types of properties). `false` reveals less: the guest sees the value row (it is part of the page) but
     * not `U`'s definition unless another rule reaches it; the app draws such a value without its type's columns.
     * Tests: `AccessDisclosureTest`.
     */
    const val CLOSURE_INCLUDES_EMBEDDED_INSTANCE_TYPES: Boolean = false

    /**
     * **G23.** Whether a membership or type grant of a **deleted** type still counts (closure rule 1, the pages facet of
     * type grants). `false` (as built in M8.1) reveals less: a deleted type grants nothing and pulls nothing into a
     * closure; restoring the type restores both.
     */
    const val DELETED_TYPES_COUNT: Boolean = false

    /**
     * **G24.** Whether a link subject's type grant may carry schema Edit. `false` caps a link's schema facet at View, like
     * its page levels are capped at Edit (links can't carry Full): an anonymous link holder never changes definitions.
     */
    const val LINKS_MAY_EDIT_SCHEMA: Boolean = false

    /**
     * **G25.** Whether the deleted view slots of a database block on a visible page count for the guest's schema
     * closure (rule 3) and the saved views shown on the page. `false` reveals less: only live slots count; restoring a
     * slot brings its types and saved view back with the next feed.
     */
    const val CLOSURE_COUNTS_DELETED_SLOTS: Boolean = false

    /**
     * **M8.3: who is `complete`** (the feed header's `complete`, A18; the closed-world note A23; rejection details A19
     * (35)). `true`: only workspace Admins, who see everything by role whatever the access lists say. Computing
     * "sees every page and type right now" instead would flip when someone restricts a page, so the flag itself would
     * tell a member that something was hidden from them (A23: the note "never depends on whether something was cut").
     */
    const val COMPLETE_MEANS_ADMIN: Boolean = true

    /**
     * **M8.3: detached roots (A15, proposed (27)).** Whether the feed tells a device that a visible page's parent is
     * hidden (a `detachedRoot` flag) rather than only projecting `parentId = null`. `false` reveals less: a detached
     * root reads exactly like a top-level page, so a guest can't tell "shared from inside something" from "shared top
     * level". The client column `pages.detached_root` (§11.2) is not built while this is false.
     */
    const val SEND_DETACHED_ROOT_FLAG: Boolean = false
}
