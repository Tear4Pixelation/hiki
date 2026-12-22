package io.hiki.app.images

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import io.hiki.app.accounts.AccountBackend
import io.hiki.app.accounts.AccountCallResult
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The names of the open workspace's people by user id, for "Lena is uploading this image" (docs/images.md): the
 * workspace's members (and guests, where the caller may see them) from the account's members API, asked for once, the
 * first time a name is needed. Null for someone who isn't listed (the block then says "Someone").
 */
fun interface MemberNames {
    suspend fun nameOf(userId: String): String?
}

/** Provided over the open workspace ([io.hiki.app.identity.AccountsRoot]); none: every uploader is "Someone". */
val LocalMemberNames = staticCompositionLocalOf<MemberNames> { MemberNames { null } }

/** The [MemberNames] of [workspaceId] in [accountKey]'s account, through [backend]; none while no workspace is open. */
@Composable
fun rememberMemberNames(backend: AccountBackend, accountKey: String?, workspaceId: String?): MemberNames = remember(backend, accountKey, workspaceId) {
    if (accountKey == null || workspaceId == null) return@remember MemberNames { null }
    val lock = Mutex()
    var names: Map<String, String>? = null
    MemberNames { userId ->
        val known = lock.withLock {
            names ?: when (val result = backend.members(accountKey, workspaceId)) {
                is AccountCallResult.Done -> buildMap {
                    result.value.guests.forEach { guest -> put(guest.userId, guest.name.ifBlank { guest.username }) }
                    result.value.members.forEach { member -> put(member.userId, member.name.ifBlank { member.username }) }
                }.also { names = it }
                // Offline or refused: asked again next time.
                else -> emptyMap()
            }
        }
        known[userId]
    }
}
