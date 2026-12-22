package io.hiki.app.accounts

import io.hiki.app.data.KeyValueStorage
import io.hiki.core.accounts.WorkspaceMetadata
import io.hiki.core.accounts.WorkspaceSummary
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** How the app talks to a server ([RegisteredServer.kind]). */
object ServerKinds {
    /** The desktop's in-process server (local mode, its access token from the data directory). */
    const val EMBEDDED = "embedded"

    /** A local-mode server configured with an address and access token (`sync.properties`). */
    const val LOCAL = "local"

    /** A hosted server: an app session from the browser sign-in (A36). */
    const val HOSTED = "hosted"

    /** The server that serves the web app: its HttpOnly cookie session (no token in the app). */
    const val WEB = "web"
}

/** The signed-in account of a server (from `/me`), kept for the settings and for "Sign in as @jan" after a sign-out. */
@Serializable
data class RegisteredAccount(
    val userId: String,
    val username: String,
    val displayName: String,
    val serverRole: String,
    /** guest-accounts.md §10: `member` or `guest` (`MeResponse.accountType`); stored JSON without it reads as a member. */
    val accountType: String = io.hiki.core.accounts.AccountTypes.MEMBER,
    /** Who invited a guest account (the "No access yet" page), or null. */
    val invitedBy: String? = null,
    /** False for a guest account without a page share that allows its agents (Settings → Agents hides). */
    val mayHaveAgents: Boolean = true,
    /** Organization Owners and Admins may invite guests (Add people → Invite). */
    val mayInviteGuests: Boolean = false,
    /** `MeResponse.guestInviteRefusal` and `guestsPerMember` (guest-accounts.md §13: the palette's disabled entry). */
    val guestInviteRefusal: String? = null,
    val guestsPerMember: Int? = null,
    /** `MeResponse.peopleInviteRefusal` (§13: "People: Invite someone" for Owners and Admins). */
    val peopleInviteRefusal: String? = null,
)

/** Why the server's session ended (A3), kept until signing in again: the signed-out banner shows it after a restart. */
@Serializable
data class SignedOutRecord(
    /** `SessionEndReasons` value, or null (signed out on this device, or no reason given). */
    val reason: String? = null,
    val endedAt: Long? = null,
    val endedByDevice: String? = null,
    /** When this device noticed it (epoch milliseconds). */
    val noticedAt: Long,
)

/**
 * One workspace of the account on this device: the server's [WorkspaceSummary] fields (relation `member` or `guest`
 * kept, A27) and the local database that holds it ([databaseName]; the legacy file for a migrated-in-place one).
 */
@Serializable
data class RegisteredWorkspace(
    val id: String,
    val name: String,
    /** `member` or `guest`. */
    val relation: String,
    val role: String? = null,
    val ownedByMe: Boolean = false,
    val ownerKind: String = "user",
    val databaseName: String,
    /** The organization of an organization workspace (M8.6); null for personal ones. */
    val organizationId: String? = null,
    val organizationName: String? = null,
    /** The icon's server-relative URL and hash (members and guests); null: initials. */
    val iconUrl: String? = null,
    val iconHash: String? = null,
    /** §7a GR5 "New" (`WorkspaceSummary.isNew`): reached without the user's own action and not yet seen. */
    val isNew: Boolean = false,
    /** §7a GR5: the user hid it (on any device): out of the switcher, not synced; Browse lists it under "Hidden by you". */
    val hidden: Boolean = false,
    /** When this device learned it is hidden (epoch milliseconds; "hidden today"); null when not hidden. */
    val hiddenAt: Long? = null,
    /** The groups that brought it ("because you're in Engineering"); kept while [noticePending]. */
    val reachedVia: List<io.hiki.core.accounts.GroupRef> = emptyList(),
    /**
     * The "New" banner (ui-groups.md §5.1 A) still waits for Hide or Got it: set when a New workspace is opened (which
     * clears [isNew] on the server), cleared by either button. Local to this device.
     */
    val noticePending: Boolean = false,
)

/**
 * **One account on one server on this device** (multi-account, the user's decision of 2026-11-17): its own token
 * (stored under [accountKey] in the platform's token store), its own workspaces and their local databases
 * (`client-<serverKey>[-<accountKey>]-<workspaceId>.db`, [ClientDatabaseNames.of]), its own sign-in state.
 *
 * Servers without accounts (the desktop's built-in server, a `sync.properties` server) have exactly one slot with
 * [account] null; a hosted server that was added but never signed in has one empty slot too. The first slot of a
 * server has `accountKey == serverKey`, so everything M8.4b stored under the server key (the token file, the database
 * names) belongs to it unchanged.
 */
@Serializable
data class RegisteredAccountSlot(
    /** Stable local key: the token store's key and part of the database names (generated; file-name safe). */
    val accountKey: String,
    /** Null: no account (local mode), or never signed in. */
    val account: RegisteredAccount? = null,
    /** Non-null while signed out (the session ended, or signed out on this device). */
    val signedOut: SignedOutRecord? = null,
    val workspaces: List<RegisteredWorkspace> = emptyList(),
    val lastOpenedWorkspaceId: String? = null,
    /** The account's organizations (M8.6; `GET /workspaces` `organizations`), kept for the switcher offline. */
    val organizations: List<RegisteredOrganization> = emptyList(),
    /** The organization directory (M8.6): Open workspaces to join and Closed ones the account isn't in. */
    val directory: List<DirectoryWorkspace> = emptyList(),
    /**
     * **A web account parked after it was signed out** (the privacy fix of 2026-11-17): the browser may be used by
     * someone else next, so its names (account, workspaces, organizations, directory) are gone from browser storage
     * and only what finds its local databases again is kept: the user's opaque id (to recognise them at their next
     * sign-in) and each workspace's id and database name ([parkedWorkspaces]). Null for every other slot.
     */
    val parkedUserId: String? = null,
    val parkedWorkspaces: List<ParkedWorkspace> = emptyList(),
) {
    /** True for a parked web account (no names here; hidden from the switcher and the account lists). */
    val isParked: Boolean get() = parkedUserId != null && account == null
}

/** A parked web account's workspace: its id and local database, nothing that names it. */
@Serializable
data class ParkedWorkspace(val id: String, val databaseName: String)


/** One organization of an account (M8.6): [myRole] `owner`, `admin`, `member`; what it may do there. */
@Serializable
data class RegisteredOrganization(
    val id: String,
    val name: String,
    val myRole: String,
    val canCreateWorkspaces: Boolean = false,
    val administers: Boolean = false,
    /** Server-relative path of its administration pages (`/admin/o/{id}`), for Owners and Admins. */
    val adminUrl: String? = null,
)

/** An organization workspace the account isn't in (M8.6): [joinable] (Open) or not (Closed: "Ask an admin"). */
@Serializable
data class DirectoryWorkspace(
    val id: String,
    val name: String,
    val organizationId: String,
    val joinable: Boolean,
    /** `open` or `closed`. */
    val orgAccess: String,
)

/** A server this device knows (Settings → Servers and accounts), with its accounts on this device ([slots]). */
@Serializable
data class RegisteredServer(
    /** Stable local key: the database files' `<serverKey>` (generated; never the host name, so file names reveal nothing). */
    val serverKey: String,
    /** `https://hiki.example.com` (scheme and host, no path). */
    val origin: String,
    /** [ServerKinds]. */
    val kind: String,
    /** The server's name from `/health` ("Hiki at home"), or null (then the host is shown). */
    val name: String? = null,
    /** The server's `/health` mode (`local` or `hosted`), when known. */
    val mode: String? = null,
    /** The accounts on this device, in the order added (never empty once [AccountRegistry] has normalized it). */
    val slots: List<RegisteredAccountSlot> = emptyList(),
    /** M8.4b's single account (read once, then moved into [slots]; never written). */
    @SerialName("account") val legacyAccount: RegisteredAccount? = null,
    /** M8.4b's single signed-out record (moved into [slots]). */
    @SerialName("signedOut") val legacySignedOut: SignedOutRecord? = null,
    /** M8.4b's workspaces (moved into [slots]). */
    @SerialName("workspaces") val legacyWorkspaces: List<RegisteredWorkspace>? = null,
    /** M8.4b's last opened workspace (moved into [slots]). */
    @SerialName("lastOpenedWorkspaceId") val legacyLastOpenedWorkspaceId: String? = null,
) {
    /** The slot of [accountKey], or null. */
    fun slot(accountKey: String): RegisteredAccountSlot? = slots.firstOrNull { it.accountKey == accountKey }

    /** The first slot (the server's own key; the account M8.4b knew). */
    val primarySlot: RegisteredAccountSlot? get() = slots.firstOrNull()

    /** This server in the current format: M8.4b's single account moved into a slot keyed by the server key. */
    fun normalized(): RegisteredServer {
        val hasLegacy = legacyAccount != null || legacySignedOut != null || !legacyWorkspaces.isNullOrEmpty() || legacyLastOpenedWorkspaceId != null
        if (slots.isNotEmpty() && !hasLegacy) return this
        val legacySlot = RegisteredAccountSlot(serverKey, legacyAccount, legacySignedOut, legacyWorkspaces.orEmpty(), legacyLastOpenedWorkspaceId)
        val merged = if (slots.isEmpty()) listOf(legacySlot) else if (hasLegacy && slot(serverKey) == null) listOf(legacySlot) + slots else slots
        return copy(slots = merged, legacyAccount = null, legacySignedOut = null, legacyWorkspaces = null, legacyLastOpenedWorkspaceId = null)
    }
}

/** The whole registry. */
@Serializable
data class AccountRegistryState(
    val servers: List<RegisteredServer> = emptyList(),
    /** The server whose workspace was open last (reopened at start). */
    val lastOpenedServerKey: String? = null,
    /** The account whose workspace was open last (null in M8.4b's format: the server's first account). */
    val lastOpenedAccountKey: String? = null,
    /**
     * Account keys whose local data was removed (sign out with "remove", remove account): never handed out again, so
     * the next account on this device never gets the database names of the one before (security review S1
     * follow-up: on the web another user opened the removed account's leftover copy in a second tab slot).
     */
    val retiredAccountKeys: List<String> = emptyList(),
    /**
     * Database names of removed accounts. The web's sweep deletes copies of these left in other tab slots even with
     * unsynced work in them (their account chose "remove"); other unreferenced copies only when nothing is unsynced.
     */
    val removedDatabaseNames: List<String> = emptyList(),
)

/** Where an account lives: its server and its slot. */
data class AccountLocation(val server: RegisteredServer, val slot: RegisteredAccountSlot) {
    val serverKey: String get() = server.serverKey
    val accountKey: String get() = slot.accountKey
}

/**
 * The app's small accounts registry (A27): servers, **the accounts on each server** ([RegisteredAccountSlot]: the
 * signed-in user, the user's workspaces with their relation, the last opened workspace), the last opened account.
 * Kept as one JSON value in the app's settings store ([KeyValueStorage]: the desktop's properties file, Android's
 * SharedPreferences, the web's localStorage). **No tokens here**: they live in the platform's token store. Unreadable
 * contents start an empty registry (the databases stay on disk). M8.4b's one-account format is read and moved into
 * slots ([RegisteredServer.normalized]) at load.
 */
class AccountRegistry(
    private val storage: KeyValueStorage,
    /** Fresh account keys ([withoutRetiredKeys]). */
    private val newKey: () -> String = HikiAccountBackend::randomServerKey,
) {
    private val mutableState = MutableStateFlow(load())

    val state: StateFlow<AccountRegistryState> = mutableState.asStateFlow()

    /** Called synchronously after every change (the backend derives its observable summaries from it). */
    var onChange: ((AccountRegistryState) -> Unit)? = null

    fun server(serverKey: String): RegisteredServer? = mutableState.value.servers.firstOrNull { it.serverKey == serverKey }

    fun serverByOrigin(origin: String): RegisteredServer? = mutableState.value.servers.firstOrNull { it.origin.equals(origin, ignoreCase = true) }

    /**
     * The account [key] names: a slot with that account key, else (a server key, as M8.4b's callers pass) that server's
     * first slot. Null if neither exists.
     */
    fun locate(key: String): AccountLocation? {
        for (server in mutableState.value.servers) server.slot(key)?.let { return AccountLocation(server, it) }
        val server = server(key) ?: return null
        return server.primarySlot?.let { AccountLocation(server, it) }
    }

    /**
     * Applies [transform] to the **stored** registry and persists the result. Reading it again first matters on the web,
     * where up to four tabs share one localStorage (docs/operations.md §5.4): a tab's in-memory copy may be older than
     * another tab's last write, which a transform of the copy would silently undo.
     */
    fun update(transform: (AccountRegistryState) -> AccountRegistryState) {
        val previous = mutableState.value
        val stored = load()
        val updated = withoutRetiredKeys(transform(stored))
        if (updated == previous && updated == stored) return
        mutableState.value = updated
        if (updated != stored) storage.write(KEY, json.encodeToString(AccountRegistryState.serializer(), updated))
        if (updated != previous) onChange?.invoke(updated)
    }

    /** Replaces (or adds) the server with [server]'s key; a server without slots gets its first, empty one. */
    fun putServer(server: RegisteredServer) = update { current ->
        val complete = server.normalized()
        val others = current.servers.filter { it.serverKey != complete.serverKey }
        val index = current.servers.indexOfFirst { it.serverKey == complete.serverKey }
        val servers = if (index < 0) others + complete else others.toMutableList().apply { add(index, complete) }
        current.copy(servers = servers)
    }

    /** Changes one server, if it exists. */
    fun updateServer(serverKey: String, transform: (RegisteredServer) -> RegisteredServer) = update { current ->
        current.copy(servers = current.servers.map { if (it.serverKey == serverKey) transform(it).normalized() else it })
    }

    /** Changes the slot [key] names ([locate]), if it exists. */
    fun updateSlot(key: String, transform: (RegisteredAccountSlot) -> RegisteredAccountSlot) {
        val location = locate(key) ?: return
        updateServer(location.serverKey) { server ->
            server.copy(slots = server.slots.map { if (it.accountKey == location.accountKey) transform(it) else it })
        }
    }

    /** Adds [slot] to [serverKey] (or replaces the slot with its key). */
    fun putSlot(serverKey: String, slot: RegisteredAccountSlot) = updateServer(serverKey) { server ->
        val index = server.slots.indexOfFirst { it.accountKey == slot.accountKey }
        server.copy(slots = if (index < 0) server.slots + slot else server.slots.toMutableList().apply { set(index, slot) })
    }

    /**
     * The account [accountKey]'s local data is gone: its slot is replaced, in place, by an empty one keyed
     * [replacementKey] (keeping only the signed-out record, so the server still reads "signed out"); [accountKey]
     * joins [AccountRegistryState.retiredAccountKeys] and [databaseNames] [AccountRegistryState.removedDatabaseNames].
     */
    fun retireSlot(accountKey: String, replacementKey: String, databaseNames: Collection<String>) = update { current ->
        current.copy(
            servers = current.servers.map { server ->
                server.copy(slots = server.slots.map { slot ->
                    if (slot.accountKey == accountKey) RegisteredAccountSlot(replacementKey, signedOut = slot.signedOut) else slot
                })
            },
            lastOpenedAccountKey = current.lastOpenedAccountKey?.let { if (it == accountKey) replacementKey else it },
            retiredAccountKeys = (current.retiredAccountKeys + accountKey).distinct(),
            removedDatabaseNames = (current.removedDatabaseNames + databaseNames).distinct().takeLast(MAX_REMOVED_DATABASE_NAMES),
        )
    }

    /** Removes the slot of [accountKey] (and the last-opened marks pointing at it). The server stays. */
    fun removeSlot(accountKey: String) = update { current ->
        current.copy(
            servers = current.servers.map { server -> server.copy(slots = server.slots.filter { it.accountKey != accountKey }) },
            lastOpenedAccountKey = current.lastOpenedAccountKey?.takeIf { it != accountKey },
        )
    }

    fun removeServer(serverKey: String) = update { current ->
        val removedAccounts = server(serverKey)?.slots?.mapTo(HashSet()) { it.accountKey }.orEmpty()
        current.copy(
            servers = current.servers.filter { it.serverKey != serverKey },
            lastOpenedServerKey = current.lastOpenedServerKey?.takeIf { it != serverKey },
            lastOpenedAccountKey = current.lastOpenedAccountKey?.takeIf { it !in removedAccounts },
        )
    }

    /**
     * A retired key is never in use again: an empty slot that got one (a server added again under its fixed key, whose
     * first slot is keyed by it, [RegisteredServer.normalized]) is keyed anew.
     */
    private fun withoutRetiredKeys(state: AccountRegistryState): AccountRegistryState {
        if (state.retiredAccountKeys.isEmpty()) return state
        val retired = state.retiredAccountKeys.toSet()
        val used = HashSet(retired).apply { for (server in state.servers) { add(server.serverKey); server.slots.mapTo(this) { it.accountKey } } }
        var changed = false
        val servers = state.servers.map { server ->
            if (server.slots.none { it.accountKey in retired }) return@map server
            server.copy(slots = server.slots.map { slot ->
                if (slot.accountKey !in retired || slot.account != null || slot.workspaces.isNotEmpty() || slot.parkedWorkspaces.isNotEmpty()) return@map slot
                changed = true
                var key = newKey()
                while (key in used) key = newKey()
                used += key
                slot.copy(accountKey = key)
            })
        }
        return if (changed) state.copy(servers = servers) else state
    }

    private fun load(): AccountRegistryState {
        val text = storage.read(KEY) ?: return AccountRegistryState()
        val decoded = try {
            json.decodeFromString(AccountRegistryState.serializer(), text)
        } catch (failure: SerializationException) {
            return AccountRegistryState()
        } catch (failure: IllegalArgumentException) {
            return AccountRegistryState()
        }
        return decoded.copy(servers = decoded.servers.map { it.normalized() })
    }

    companion object {
        /** The settings key of the registry. */
        const val KEY = "accounts.registry"

        /** [AccountRegistryState.removedDatabaseNames] keeps the newest this many. */
        const val MAX_REMOVED_DATABASE_NAMES = 500

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            // M8.4b's moved-away fields are null after normalizing: never written again.
            explicitNulls = false
        }

        /** The registry entry of a server's [WorkspaceSummary], keeping a database name already assigned. */
        fun workspaceOf(summary: WorkspaceSummary, serverKey: String, existing: RegisteredWorkspace?): RegisteredWorkspace =
            workspaceOf(summary, serverKey, serverKey, existing)

        /**
         * The registry entry of [summary] for the account [accountKey] of [serverKey], keeping a database name already
         * assigned (else `client-<serverKey>[-<accountKey>]-<workspaceId>.db`).
         */
        fun workspaceOf(summary: WorkspaceSummary, serverKey: String, accountKey: String, existing: RegisteredWorkspace?): RegisteredWorkspace = RegisteredWorkspace(
            id = summary.id,
            name = summary.name,
            relation = summary.relation,
            role = summary.role,
            ownedByMe = summary.ownedByMe,
            ownerKind = summary.ownerKind,
            databaseName = existing?.databaseName ?: ClientDatabaseNames.of(serverKey, accountKey, summary.id),
            organizationId = summary.organizationId,
            organizationName = summary.organizationName,
            iconUrl = summary.icon?.url,
            iconHash = summary.icon?.hash,
            isNew = summary.isNew,
            hidden = summary.hidden,
            hiddenAt = if (summary.hidden) existing?.hiddenAt ?: kotlin.time.Clock.System.now().toEpochMilliseconds() else null,
            // The server names the groups only while it is New; the pending banner keeps them.
            reachedVia = summary.reachedVia.ifEmpty { existing?.reachedVia?.takeIf { existing.noticePending }.orEmpty() },
            noticePending = existing?.noticePending == true && !summary.hidden,
        )

        /** [workspace] updated from `GET /w/{id}` ([WorkspaceMetadata]). */
        fun withMetadata(workspace: RegisteredWorkspace, metadata: WorkspaceMetadata): RegisteredWorkspace = workspace.copy(
            name = metadata.name,
            relation = metadata.relation,
            role = metadata.role,
            ownedByMe = metadata.ownedByMe,
            ownerKind = metadata.ownerKind,
            organizationId = metadata.organizationId,
            organizationName = metadata.organizationName,
            iconUrl = metadata.icon?.url,
            iconHash = metadata.icon?.hash,
        )
    }
}
