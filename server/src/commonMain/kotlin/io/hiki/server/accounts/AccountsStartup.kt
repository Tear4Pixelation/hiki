package io.hiki.server.accounts

import io.hiki.server.ADMIN_USAGE
import io.hiki.server.EXIT_OK
import io.hiki.server.EXIT_USAGE
import io.hiki.server.ServerConfig
import io.hiki.server.TOKEN_FILE_NAME
import io.hiki.server.loadOrCreateServerSecret
import io.hiki.server.prepareDataDirectory
import io.hiki.server.crypto.Argon2Cost
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.time.Clock

/** Test knobs of hosted mode: a cheaper Argon2id and a controllable clock. Production uses the defaults. */
data class AccountsTuning(
    val passwordCost: Argon2Cost = Argon2Cost.DEFAULT,
    val clock: Clock = Clock.System,
    /** Runs the daily backup schedule (A33); tests that don't test it turn it off so no backup starts in the middle. */
    val backupSchedule: Boolean = true,
    /** Runs the job runner's loop (docs/scheduler.md §3.2); tests that drive it with `runDue()` turn it off. */
    val jobRunner: Boolean = true,
    /**
     * M9.8: the Client ID Metadata Document fetch (null: CIMD off and not advertised, clients use DCR). `hiki-server`
     * passes the platform's ([platformClientMetadataTransport]); tests set a fake where they need one.
     */
    val clientMetadataTransport: ClientMetadataTransport? = null,
    /**
     * The favicon proxy's fetch (docs/links.md §3; null: favicons off, the route answers 503). `hiki-server` passes the
     * platform's ([io.hiki.server.favicons.platformFaviconTransport]) unless `HIKI_FAVICONS=off`; tests set a fake.
     */
    val faviconTransport: io.hiki.server.favicons.FaviconTransport? = null,
    /**
     * docs/publish.md §11.3: the DNS lookup of the custom address check (a host → its addresses). Null: the system
     * resolver; tests set a fake so they never touch the network.
     */
    val addressResolver: ((String) -> List<String>)? = null,
    /**
     * docs/publish.md §11.3: the HTTPS check of a Ready custom address. Null: HTTPS isn't checked. `hiki-server` passes
     * the platform's ([io.hiki.server.publish.platformAddressHttpsClient]); tests set a fake.
     */
    val addressHttps: io.hiki.server.publish.AddressHttpsClient? = null,
)

/** The renamed access token once hosted mode has an admin (A12 (22)). */
const val OLD_TOKEN_FILE_NAME = "server-token.old"

/**
 * Hosted startup and the Local→Hosted migration (accounts.md A12), run once before the routes:
 *
 * 1. Open (create) `accounts.db`; `server-secret.key` already exists (the cursors' key, A18).
 * 2. **The workspace keeps its id.** The workspace an M7 server held ([migratedWorkspaceId]: moved from `hiki-server.db`
 *    to `workspaces/<id>.db` by `migrateLegacyWorkspace` before this runs, M8.4b) becomes the first admin's personal
 *    workspace when setup completes (A12 (21)): a `workspaces` row and a `workspace_index` row with the same id. A fresh
 *    server has none ([migratedWorkspaceId] null); the first admin's personal workspace is then created on first use.
 * 3. Until an admin exists, every API answers 503 `setupRequired` and a new first-admin setup link is printed through
 *    [announce] at every start (an earlier unused one stops working: "used or replaced", ui-login.md §1).
 * 4. Once an admin exists, `server-token` is renamed `server-token.old` and is never accepted again (A12 (22)).
 * 5. Once an admin exists, the server has its one organization (accounts.md item 14): created now if it has none.
 */
internal suspend fun startHostedAccounts(
    config: ServerConfig,
    migratedWorkspaceId: String?,
    announce: (String) -> Unit,
    tuning: AccountsTuning = AccountsTuning(),
): Accounts {
    val publicOrigin = requireNotNull(config.publicOrigin) { "hosted mode needs HIKI_PUBLIC_ORIGIN" }
    prepareDataDirectory(config.dataDirectory)
    val accounts = Accounts.open(
        config.dataDirectory,
        AccountsConfig(publicOrigin, config.trustedProxies, tuning.passwordCost),
        loadOrCreateServerSecret(config.dataDirectory),
        tuning.clock,
    )
    val tokenFile = Path(config.dataDirectory, TOKEN_FILE_NAME)
    accounts.migratedWorkspaceId = migratedWorkspaceId
    accounts.upgradedFromLocal = SystemFileSystem.exists(tokenFile)
    accounts.serverIcon = ServerIconStore(config.dataDirectory)
    accounts.onFirstAdmin = { retireAccessToken(config.dataDirectory) }
    accounts.oauth.clients.transport = tuning.clientMetadataTransport
    if (accounts.isSetupRequired()) {
        val link = accounts.enrolment.newFirstAdminSetupLink(Actor.System)
        if (link != null) {
            announce(setupLinkBlock("$publicOrigin${link.path}"))
        }
    } else {
        retireAccessToken(config.dataDirectory)
        // Item 14: one server is one organization. A server set up before it gets its organization now.
        val organizations = accounts.organizations.ensureServerOrganization(accounts.admin.serverName())
        if (organizations > 1) {
            announce("Warning: this server has $organizations organizations; the oldest is the server's organization. The others are ignored.")
        }
    }
    return accounts
}

/**
 * The block a hosted server prints at every start until its first admin exists (D5): the setup link alone on its own
 * line, so it can be copied from a terminal, `journalctl` or `docker compose logs` (deploy.md §6 greps for it).
 */
internal fun setupLinkBlock(link: String): String {
    val rule = "-".repeat(72)
    return """
        |$rule
        |Hiki isn't set up yet. Open this link to create the first admin account.
        |It works once; until setup is done, every start prints a new one.
        |
        |    $link
        |
        |$rule
        """.trimMargin()
}

/** Renames `server-token` to `server-token.old` (A12 (22)); nothing if it is already gone. */
internal fun retireAccessToken(dataDirectory: String) {
    val tokenFile = Path(dataDirectory, TOKEN_FILE_NAME)
    if (!SystemFileSystem.exists(tokenFile)) return
    val retired = Path(dataDirectory, OLD_TOKEN_FILE_NAME)
    if (SystemFileSystem.exists(retired)) SystemFileSystem.delete(retired)
    SystemFileSystem.atomicMove(tokenFile, retired)
}

/**
 * `hiki-server admin <command>` (A6): the root of trust for the last admin, on the same data directory as a running
 * server (SQLite locking; the server sees the rows without a restart; revocations reach its session cache within a
 * minute). Every command writes an audit event with actor `cli`. Returns the process exit code.
 *
 * | Command | Does |
 * |---|---|
 * | `setup-link` | a link that creates the admin account (M9.7: a new server's setup, or the transition of a server whose people hold the server role); refused once it exists |
 * | `create-admin` | M9.7: refused with a pointer to `setup-link` (people's accounts don't hold the server role any more) |
 * | `reset-link <username>` | a 24-hour password reset link (A6) |
 * | `reset-2fa <username>` | removes the account's authenticator and recovery codes, signs it out everywhere |
 *
 * Links print with `HIKI_PUBLIC_ORIGIN` when it is set, else as paths.
 */
suspend fun runAdminCli(arguments: List<String>, config: ServerConfig, output: (String) -> Unit): Int {
    val usage = ADMIN_USAGE
    val command = arguments.firstOrNull() ?: run { output(usage); return EXIT_USAGE }
    // Help and unknown commands never touch the data directory.
    if (command == "--help" || command == "-h") {
        output(usage)
        return EXIT_OK
    }
    if (command !in ADMIN_COMMANDS) {
        output(usage)
        return EXIT_USAGE
    }
    prepareDataDirectory(config.dataDirectory)
    val origin = config.publicOrigin
    val accounts = Accounts.open(
        config.dataDirectory,
        AccountsConfig(origin ?: "https://localhost", config.trustedProxies),
        loadOrCreateServerSecret(config.dataDirectory),
    )
    fun linkText(link: IssuedLink) = (origin ?: "") + link.path + if (origin == null) "   (prefix it with the server's public address)" else ""
    try {
        return when (command) {
            "setup-link" -> {
                val link = accounts.enrolment.newFirstAdminSetupLink(Actor.Cli)
                if (link == null) {
                    val admin = accounts.adminAccount()
                    output("This server already has its admin account" + (admin?.let { " @${it.username}" } ?: "") + ". For a new password: hiki-server admin reset-link <username>")
                    1
                } else {
                    output("Setup link for the admin account (works once; earlier setup links stop working): ${linkText(link)}")
                    0
                }
            }
            "create-admin" -> {
                // M9.7 (accounts.md item 19): one admin account runs the server; people's accounts don't hold the role.
                output("Server administration has its own account now. Create it with: hiki-server admin setup-link")
                1
            }
            "reset-link", "reset-2fa" -> {
                val username = arguments.getOrNull(1) ?: run { output(usage); return EXIT_USAGE }
                // M9.7: the admin account too (its password and 2FA are reset here when it is locked out).
                val user = accounts.accountByUsername(username)?.takeIf { it.status != UserStatus.Deleted }
                if (user == null) {
                    output("No account @$username.")
                    return 1
                }
                if (command == "reset-link") {
                    when (val result = accounts.admin.createResetLink(user.id, Actor.Cli)) {
                        is AdminResult.Done -> {
                            output("Reset link for @${user.username} (24 hours, works once): ${linkText(result.value)}")
                            0
                        }
                        is AdminResult.Failed -> {
                            output("The account @${user.username} is not active.")
                            1
                        }
                    }
                } else {
                    accounts.admin.resetTwoFactor(user.id, Actor.Cli)
                    output("Two-step verification removed for @${user.username}; all of its sessions were signed out.")
                    0
                }
            }
            else -> {
                output(usage)
                EXIT_USAGE
            }
        }
    } finally {
        accounts.close()
    }
}

private val ADMIN_COMMANDS = setOf("setup-link", "create-admin", "reset-link", "reset-2fa")
