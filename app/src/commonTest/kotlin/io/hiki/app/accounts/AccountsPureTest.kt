package io.hiki.app.accounts

import io.hiki.core.accounts.SessionEndReasons
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.sync.SessionSync
import io.hiki.app.sync.SyncIndicator
import io.hiki.app.sync.SyncTarget
import io.hiki.storage.BlockedReason
import io.hiki.storage.SyncCredentials
import io.hiki.storage.SyncPhase
import io.hiki.storage.SyncStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pure parts of M8.4b's accounts: PKCE, database names, addresses, signed-out reasons, the registry. */
class AccountsPureTest {
    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    @Test
    fun sha256MatchesTheFipsVectors() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", hex(Sha256.digest(ByteArray(0))))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hex(Sha256.digest("abc".encodeToByteArray())))
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            hex(Sha256.digest("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray())),
        )
        // The 56-byte message above needs a second padding block; one million "a" (FIPS 180-2 B.3) many blocks.
        assertEquals("cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0", hex(Sha256.digest(ByteArray(1_000_000) { 'a'.code.toByte() })))
    }

    @Test
    fun pkceChallengeMatchesRfc7636AppendixB() {
        // RFC 7636 Appendix B: the verifier from these 32 octets, and its S256 challenge.
        val octets = intArrayOf(
            116, 24, 223, 180, 151, 153, 224, 37, 79, 250, 96, 125, 216, 173, 187, 186,
            22, 212, 37, 77, 105, 214, 191, 240, 91, 88, 5, 88, 83, 132, 141, 121,
        ).map { it.toByte() }.toByteArray()
        val pkce = Pkce.create(octets)
        assertEquals("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk", pkce.verifier)
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", pkce.challenge)
        assertEquals(43, pkce.challenge.length)
        assertEquals("Pkce(…)", pkce.toString())
        assertFailsWith<IllegalArgumentException> { Pkce.create(ByteArray(16)) }
    }

    @Test
    fun signInUrlCarriesOnlyTheChallengeEncoded() {
        val url = BrowserSignIn.signInUrl("https://hiki.example.com/", "CHALLENGE", "http://127.0.0.1:5000/callback", "Hiki on jan's laptop", "state-1", "jan")
        assertEquals(
            "https://hiki.example.com/login/app?challenge=CHALLENGE&redirect=http%3A%2F%2F127.0.0.1%3A5000%2Fcallback" +
                "&device=Hiki%20on%20jan%27s%20laptop&state=state-1&login_hint=jan",
            url,
        )
    }

    @Test
    fun databaseNamesArePerServerAndWorkspaceAndSafe() {
        assertEquals("client-local-0190a1b2-c3d4.db", ClientDatabaseNames.of("local", "0190a1b2-c3d4"))
        assertTrue(ClientDatabaseNames.belongsTo("client-abc-ws1.db", "abc"))
        assertFalse(ClientDatabaseNames.belongsTo("client-abcd-ws1.db", "abc"))
        assertFailsWith<IllegalArgumentException> { ClientDatabaseNames.of("local", "../escape") }
        assertFailsWith<IllegalArgumentException> { ClientDatabaseNames.of("a/b", "ws") }
    }

    @Test
    fun serverAddressesAreNormalized() {
        assertEquals(Triple("https://hiki.example.com", "hiki.example.com", true), HikiAccountBackend.parseServerAddress(" hiki.example.com/some/path "))
        assertEquals(Triple("http://hiki.home.arpa:8080", "hiki.home.arpa", false), HikiAccountBackend.parseServerAddress("http://hiki.home.arpa:8080"))
        assertEquals(Triple("https://h.example:8443", "h.example", true), HikiAccountBackend.parseServerAddress("HTTPS://H.Example:8443"))
        assertNull(HikiAccountBackend.parseServerAddress(""))
        assertNull(HikiAccountBackend.parseServerAddress("ftp://example.com"))
        assertNull(HikiAccountBackend.parseServerAddress("two words"))
    }

    @Test
    fun plainHttpIsOnlyForPrivateAddresses() {
        listOf("192.168.1.20", "10.0.0.1", "172.20.1.1", "100.100.1.1", "127.0.0.1", "localhost", "nas.local", "hiki.home.arpa").forEach {
            assertTrue(HikiAccountBackend.isPrivateHost(it), it)
        }
        listOf("8.8.8.8", "172.32.0.1", "100.128.0.1", "hiki.example.com", "192.169.0.1").forEach {
            assertFalse(HikiAccountBackend.isPrivateHost(it), it)
        }
    }

    @Test
    fun sessionEndReasonsMapToSignedOutStates() {
        assertEquals(SignedOutReason.RevokedByUser, SignedOutReason.of(SessionEndReasons.REVOKED_BY_USER))
        assertEquals(SignedOutReason.PossibleTheft, SignedOutReason.of(SessionEndReasons.POSSIBLE_THEFT))
        // M9.7: the server's admin account is refused like a signed-out account, with its own sentence.
        assertEquals(SignedOutReason.AdminAccountOnly, SignedOutReason.of(SessionEndReasons.ADMIN_ACCOUNT_ONLY))
        assertEquals("This account only administers the server. Sign in with your own account.", SignedOutReason.AdminAccountOnly.text())
        assertEquals(SignedOutReason.Disabled, SignedOutReason.of(SessionEndReasons.DISABLED))
        assertEquals(SignedOutReason.Expired, SignedOutReason.of(SessionEndReasons.EXPIRED))
        assertEquals(SignedOutReason.PasswordChanged, SignedOutReason.of(SessionEndReasons.PASSWORD_CHANGED))
        assertEquals(SignedOutReason.RevokedByAdmin, SignedOutReason.of(SessionEndReasons.REVOKED_BY_ADMIN))
        assertEquals(SignedOutReason.Unknown, SignedOutReason.of(null))
        assertEquals("You were signed out from Firefox on Linux.", SignedOutReason.RevokedByUser.text("Firefox on Linux"))
        assertFalse(SignedOutState("k", "Hiki", SignedOutReason.Disabled, null, null, "jan").canSignIn)
        assertTrue(SignedOutState("k", "Hiki", SignedOutReason.Expired, null, null, "jan").canSignIn)
    }

    @Test
    fun aSessionThatEndedShowsSyncStoppedWithItsReasonAndSignIn() {
        val target = SyncTarget("https://hiki.example.com", SyncCredentials.Bearer("unused"))
        val revoked = SessionSync.detailsFor(
            SyncStatus(phase = SyncPhase.Blocked(BlockedReason.SessionEnded(SessionEndReasons.REVOKED_BY_USER, 1, "Firefox on Linux")), pendingOperations = 3),
            target,
        )
        assertEquals(SyncIndicator.Problem, revoked.indicator)
        assertEquals(3, revoked.pendingChanges)
        assertTrue(revoked.canSignIn)
        assertTrue(revoked.problem!!.startsWith("You were signed out from Firefox on Linux."))
        val disabled = SessionSync.detailsFor(SyncStatus(phase = SyncPhase.Blocked(BlockedReason.SessionEnded(SessionEndReasons.DISABLED))), target)
        assertFalse(disabled.canSignIn)
    }

    @Test
    fun theRegistryPersistsWithoutTokensAndSurvivesGarbage() {
        val storage = InMemoryKeyValueStorage()
        val registry = AccountRegistry(storage)
        registry.putServer(
            RegisteredServer(
                "abc", "https://hiki.example.com", ServerKinds.HOSTED, "Hiki at home",
                slots = listOf(
                    RegisteredAccountSlot(
                        "abc", RegisteredAccount("u1", "jan", "Jan", "User"),
                        workspaces = listOf(RegisteredWorkspace("ws1", "Personal", "member", "admin", true, "user", "client-abc-ws1.db")),
                    ),
                ),
            ),
        )
        val reloaded = AccountRegistry(storage)
        assertEquals(registry.state.value, reloaded.state.value)
        assertEquals("member", reloaded.locate("abc")!!.slot.workspaces.single().relation)
        assertFalse("token" in storage.read(AccountRegistry.KEY)!!.lowercase())
        assertEquals(AccountRegistryState(), AccountRegistry(InMemoryKeyValueStorage(mapOf(AccountRegistry.KEY to "{not json"))).state.value)
    }

    /** Web tabs share one localStorage (docs/operations.md §5.4): an update starts from the stored registry. */
    @Test
    fun twoWebTabsUpdatingTheRegistryKeepEachOthersChanges() {
        val storage = InMemoryKeyValueStorage()
        val firstTab = AccountRegistry(storage)
        val secondTab = AccountRegistry(storage)
        firstTab.putServer(RegisteredServer("abc", "https://hiki.example.com", ServerKinds.HOSTED, "Hiki at home"))
        secondTab.putServer(RegisteredServer("def", "https://other.example.com", ServerKinds.HOSTED, "Other"))
        assertEquals(listOf("abc", "def"), AccountRegistry(storage).state.value.servers.map { it.serverKey })
        assertEquals(listOf("abc", "def"), secondTab.state.value.servers.map { it.serverKey })
        firstTab.removeServer("def")
        assertEquals(listOf("abc"), AccountRegistry(storage).state.value.servers.map { it.serverKey })
    }

    /**
     * M8.4b's one-account registry (account, signed-out record, workspaces and last workspace on the server) is read
     * into the server's first account slot, keyed by the server key: its token file and database names stay valid, and
     * the old fields are never written again.
     */
    @Test
    fun theOneAccountRegistryOfM84bMovesIntoTheFirstAccount() {
        val legacy = """{"servers":[{"serverKey":"abc","origin":"https://hiki.example.com","kind":"hosted","name":"Hiki at home","mode":"hosted",""" +
            """"account":{"userId":"u1","username":"jan","displayName":"Jan","serverRole":"User"},""" +
            """"signedOut":{"reason":"expired","noticedAt":5},""" +
            """"workspaces":[{"id":"ws1","name":"Personal","relation":"member","role":"admin","ownedByMe":true,"ownerKind":"user","databaseName":"client-abc-ws1.db"}],""" +
            """"lastOpenedWorkspaceId":"ws1"},""" +
            """{"serverKey":"local","origin":"http://127.0.0.1:18741","kind":"embedded"}],"lastOpenedServerKey":"abc"}"""
        val storage = InMemoryKeyValueStorage(mapOf(AccountRegistry.KEY to legacy))
        val registry = AccountRegistry(storage)
        val hosted = registry.server("abc")!!
        val slot = hosted.slots.single()
        assertEquals("abc", slot.accountKey)
        assertEquals("jan", slot.account?.username)
        assertEquals("expired", slot.signedOut?.reason)
        assertEquals("client-abc-ws1.db", slot.workspaces.single().databaseName)
        assertEquals("ws1", slot.lastOpenedWorkspaceId)
        assertNull(hosted.legacyAccount)
        // A server without accounts gets its one empty account too.
        assertEquals(listOf("local"), registry.server("local")!!.slots.map { it.accountKey })
        // A server key still names its first account; written back, the old fields are gone.
        assertEquals("abc", registry.locate("abc")!!.accountKey)
        registry.update { it.copy(lastOpenedAccountKey = "abc") }
        val written = storage.read(AccountRegistry.KEY)!!
        assertFalse("\"account\":{" in written.substringBefore("\"slots\""), written)
        assertEquals(registry.state.value, AccountRegistry(storage).state.value)
    }

    @Test
    fun databaseNamesKeepTheFirstAccountsNamesAndSeparateOtherAccounts() {
        assertEquals("client-abc-ws1.db", ClientDatabaseNames.of("abc", "abc", "ws1"))
        assertEquals("client-abc-m2q7-ws1.db", ClientDatabaseNames.of("abc", "m2q7", "ws1"))
        assertTrue(ClientDatabaseNames.belongsTo("client-abc-m2q7-ws1.db", "abc"))
        assertFailsWith<IllegalArgumentException> { ClientDatabaseNames.of("abc", "../x", "ws1") }
    }

    /** [AccountSwitcher.of]: server → account → sections, the active account, "Add account" for hosted servers only. */
    @Test
    fun theSwitcherIsGroupedByServerThenAccount() {
        fun row(serverKey: String, accountKey: String, kind: ServerKind, username: String?) = ServerSummary(
            serverKey, kind, "https://$serverKey.example", "$serverKey.example", serverKey.uppercase(),
            username?.let { AccountSummary("id-$it", it, it, false) }, null, 1, accountKey,
        )
        val rows = listOf(
            row("local", "local", ServerKind.Embedded, null),
            row("home", "home", ServerKind.Hosted, "jan"),
            row("home", "k2", ServerKind.Hosted, "maria"),
            row("work", "work", ServerKind.Hosted, "jan"),
        )
        val sections = rows.map { summary ->
            SwitcherSection.of(summary, listOf(WorkspaceEntry(summary.serverKey, "ws-${summary.accountKey}", "Notes", false, "admin", true, "user", false, accountKey = summary.accountKey)))
        }
        val grouped = AccountSwitcher.of(sections, activeAccountKey = "k2", capabilities = AccountCapabilities())
        assertEquals(listOf("local", "home", "work"), grouped.servers.map { it.serverKey })
        assertEquals(listOf("jan", "maria"), grouped.servers[1].accounts.map { it.summary.account?.username })
        assertEquals("k2", grouped.activeAccount?.accountKey)
        assertEquals(listOf(false, true, true), grouped.servers.map { it.canAddAccount })
        assertTrue(grouped.canAddServer)
        assertEquals("ws-k2", grouped.servers[1].accounts[1].section.personal.single().id)
        val web = AccountSwitcher.of(sections.take(2), activeAccountKey = "home", capabilities = AccountCapabilities.homeServerOnly)
        assertFalse(web.canAddServer)
        assertTrue(web.servers.none { it.canAddAccount })
    }

    @Test
    fun theSlotSweepKeepsShownAndParkedDatabasesOnly() {
        fun workspace(id: String, hidden: Boolean = false) =
            RegisteredWorkspace(id = id, name = id, relation = "member", databaseName = ClientDatabaseNames.of("web", id), hidden = hidden)
        val state = AccountRegistryState(
            servers = listOf(
                RegisteredServer(
                    serverKey = "web",
                    origin = "https://hiki.example.com",
                    kind = ServerKinds.WEB,
                    slots = listOf(
                        RegisteredAccountSlot("web", workspaces = listOf(workspace("shown"), workspace("hidden", hidden = true))),
                        RegisteredAccountSlot("m2q7", parkedUserId = "user-2", parkedWorkspaces = listOf(ParkedWorkspace("parked", "client-web-m2q7-parked.db"))),
                    ),
                ),
                // M8.4b's format: its workspaces count once moved into a slot.
                RegisteredServer(serverKey = "k3x9", origin = "https://other.example.com", kind = ServerKinds.WEB, legacyWorkspaces = listOf(workspace("legacy"))),
            ),
        )
        assertEquals(setOf("client-web-shown.db", "client-web-m2q7-parked.db", "client-web-legacy.db"), state.databasesInUse())
        assertTrue(ClientDatabaseNames.isWorkspaceDatabase("client-web-hidden.db"))
        assertFalse(ClientDatabaseNames.isWorkspaceDatabase(ClientDatabaseNames.LEGACY_WEB_NAME), "the legacy database is never swept")
        assertFalse(ClientDatabaseNames.isWorkspaceDatabase("client-web-shown.db-journal"))
    }

    @Test
    fun onlyUpdateRequiredAsksTheWebAppToUpdateItself() {
        assertTrue(SessionSync.requiresAppUpdate(SyncStatus(phase = SyncPhase.Blocked(BlockedReason.UpdateRequired))))
        assertFalse(SessionSync.requiresAppUpdate(SyncStatus(phase = SyncPhase.Blocked(BlockedReason.ServerTooOld))))
        assertFalse(SessionSync.requiresAppUpdate(SyncStatus()))
    }
}
