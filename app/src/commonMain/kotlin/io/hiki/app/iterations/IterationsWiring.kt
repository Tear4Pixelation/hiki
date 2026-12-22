package io.hiki.app.iterations

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.hiki.app.data.HikiSession
import io.hiki.app.sharing.HostedShellSharing
import io.hiki.app.sharing.ShellSharing
import io.hiki.core.comments.CommentAuthorRef
import io.hiki.storage.SqliteHikiStore
import kotlin.time.Clock

/**
 * The open workspace's iterations for [LocalIterationsBackend] (docs/iterations-api.md): one [StoreIterationsBackend]
 * per session over its local store, saving as the signed-in person of [sharing]'s account (a hosted workspace) or as
 * the local owner. Null without a SQLite store (then no Iterations UI).
 */
@Composable
fun rememberIterationsBackend(session: HikiSession, sharing: ShellSharing?): IterationsBackend? {
    val members = io.hiki.app.images.LocalMemberNames.current
    val override = LocalIterationsBackendOverride.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    return remember(session, sharing, members, override) {
        if (override != null) override(session, scope) else iterationsBackendOf(session, sharing, members::nameOf)
    }
}

/**
 * Tests only: replaces the store's iterations with another backend (the UI tests' `FakeIterationsBackend` and its
 * demo history) around `HikiApp`.
 */
val LocalIterationsBackendOverride =
    androidx.compose.runtime.staticCompositionLocalOf<((HikiSession, kotlinx.coroutines.CoroutineScope) -> IterationsBackend?)?> { null }

/** [rememberIterationsBackend] outside composition (tests, other shells). */
fun iterationsBackendOf(
    session: HikiSession,
    sharing: ShellSharing?,
    memberNames: (suspend (String) -> String?)? = null,
    nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
): IterationsBackend? {
    val store = session.store as? SqliteHikiStore ?: return null
    val hosted = sharing as? HostedShellSharing
    val account = hosted?.accountBackend?.registry?.locate(hosted.accountKey)?.slot?.account
    val me = CommentAuthorRef.Person(account?.userId ?: LOCAL_USER_ID)
    val myName = account?.displayName ?: "You"
    suspend fun nameOf(userId: String): String =
        if (userId == me.userId) myName else memberNames?.takeIf { hosted != null }?.invoke(userId) ?: "Someone"
    return StoreIterationsBackend(
        store = store,
        editing = session.editing,
        author = me,
        authorOf = { author ->
            when (author) {
                is CommentAuthorRef.Person -> IterationAuthor(author.userId, nameOf(author.userId))
                is CommentAuthorRef.Agent -> IterationAuthor(author.agentId, "Agent", isAgent = true, ownerName = nameOf(author.ownerUserId))
                is CommentAuthorRef.Link -> IterationAuthor(author.linkId, author.displayName.ifBlank { "Link holder" })
                CommentAuthorRef.System -> IterationAuthor("system", "Hiki")
            }
        },
        accessPolicy = { session.sync.accessPolicy() },
        fetch = { path -> session.sync.workspaceGet(path) },
        online = { session.sync.isConnected },
        nowMillis = nowMillis,
        // The Now row's database rows from this device's own query engine, so row changes show offline too.
        localRows = { session.iterationFrozenRows() },
    )
}

/** The author id of a local-only workspace's owner (the comments' `CommentIdentity.LOCAL`). */
private const val LOCAL_USER_ID = "local"
