package io.hiki.server

import io.hiki.server.accounts.AccountsTuning
import io.hiki.server.accounts.metadataFetchUnavailableReason
import io.hiki.server.accounts.platformClientMetadataTransport
import io.hiki.server.favicons.platformFaviconTransport
import io.hiki.server.accounts.runAdminCli
import io.ktor.server.application.ServerReady
import kotlinx.coroutines.runBlocking
import kotlin.system.exitProcess

/**
 * `hiki-server [--url …]` runs the server; `hiki-server admin <command>` runs an admin command on the same data
 * directory (accounts.md A6, [runAdminCli]) and exits; `set-url` and `healthcheck` do their one thing and exit;
 * `--help`, `--version` and unknown arguments print and exit ([parseCommandLine]).
 */
fun main(arguments: Array<String>) {
    // Help, the version and unknown arguments exit here, before any data directory is read or created.
    val invocation = parseCommandLine(arguments.toList(), allowInsecure = environmentVariable("HIKI_ALLOW_INSECURE") == "1")
    val options = when (invocation) {
        is Invocation.Exit -> {
            println(invocation.text)
            exitProcess(invocation.exitCode)
        }
        is Invocation.Admin -> {
            val config = configOrExit(invocation.options)
            val exitCode = runBlocking { runAdminCli(invocation.arguments, config) { println(it) } }
            exitProcess(exitCode)
        }
        is Invocation.SetUrl -> exitProcess(changeStoredUrl(invocation.url, invocation.options) { println(it) })
        is Invocation.HealthCheck -> {
            val healthy = runBlocking { checkHealth(configOrExit(invocation.options)) }
            exitProcess(if (healthy) EXIT_OK else EXIT_UNHEALTHY)
        }
        is Invocation.Serve -> invocation.options
    }
    tuneRuntime()
    val config = configOrExit(options)
    // The first --url (and --port, --host) is stored in the data directory; a different --url is refused.
    val settingsUpdate = updateStoredSettings(readStoredSettings(config.dataDirectory), options)
    if (settingsUpdate is SettingsUpdate.Refused) {
        println(settingsUpdate.message)
        exitProcess(EXIT_USAGE)
    }
    // A taken port (another Hiki server) is one clear line and exit code 1, before anything is set up or printed.
    runBlocking { listenProblem(config.host, config.port) }?.let { problem ->
        println(problem)
        exitProcess(EXIT_CANNOT_LISTEN)
    }
    if (settingsUpdate is SettingsUpdate.Store) writeStoredSettings(config.dataDirectory, settingsUpdate.settings)
    // Paths only: the token itself is never printed or logged (docs/operations.md §8).
    val mode = if (config.publicOrigin != null) "hosted at ${config.publicOrigin}" else "local, token in $TOKEN_FILE_NAME there"
    println("Hiki server: http://${config.host}:${config.port}, data in ${config.dataDirectory}, $mode" +
        (config.webDirectory?.let { ", web app from $it" } ?: ""))
    try {
        // M9.8: Client ID Metadata Documents where this platform can fetch them (pinned, accounts/ClientMetadataFetcher).
        val metadataTransport = if (config.publicOrigin != null) platformClientMetadataTransport() else null
        if (config.publicOrigin != null && metadataTransport == null) {
            println("OAuth: client metadata documents are off (${metadataFetchUnavailableReason()}); clients register instead.")
        }
        // docs/links.md §3: the favicon proxy fetches with the same pinned transport (hosted mode only; HIKI_FAVICONS=off stops it).
        val faviconTransport = if (config.publicOrigin != null && config.favicons) platformFaviconTransport() else null
        // docs/publish.md §11.3: the HTTPS check of custom addresses (hosted mode only).
        val addressHttps = if (config.publicOrigin != null) io.hiki.server.publish.platformAddressHttpsClient() else null
        val tuning = AccountsTuning(clientMetadataTransport = metadataTransport, faviconTransport = faviconTransport, addressHttps = addressHttps)
        val server = hikiEngine(config.host, config.port) { hikiModule(config, tuning = tuning) }
        // Raised once the module (migrations, the pre-update backup) has run and the listener is bound: only now does
        // systemd (Type=notify, Quadlet Notify=true) count the start as done, so an exit before it is a failed start.
        server.monitor.subscribe(ServerReady) { notifyServiceReady("Serving on http://${config.host}:${config.port}") }
        server.start(wait = true)
    } catch (failure: Throwable) {
        // The port was taken between the check and the start (the JVM server throws here).
        if (!isAddressInUse(failure)) throw failure
        println(portInUseMessage(config.port))
        exitProcess(EXIT_CANNOT_LISTEN)
    }
}

/** The configuration, or the reason it is invalid (an http:// URL on a public host, a relative path) and exit 2. */
private fun configOrExit(options: ServerOptions): ServerConfig = try {
    ServerConfig.fromEnvironment(options)
} catch (invalid: IllegalArgumentException) {
    println("hiki-server: ${invalid.message}")
    exitProcess(EXIT_USAGE)
}

/** `hiki-server`'s exit code when it can't listen on its address (the port is taken, or the host isn't this machine's). */
private const val EXIT_CANNOT_LISTEN = 1

/** `hiki-server healthcheck`'s exit code when the server doesn't answer 200. */
private const val EXIT_UNHEALTHY = 1
